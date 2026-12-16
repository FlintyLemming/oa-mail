package moe.flinty.oamail.reader

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Instant
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import moe.flinty.oamail.cache.CacheObjectKind
import moe.flinty.oamail.cache.CacheTicket
import moe.flinty.oamail.cache.EncryptedObjectStore
import moe.flinty.oamail.cache.KIB
import moe.flinty.oamail.cache.ObjectId
import moe.flinty.oamail.cache.StaleCacheGenerationException
import moe.flinty.oamail.connection.StaleSessionException
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.mail.RemoteAttachment
import org.apache.james.mime4j.codec.DecodeMonitor
import org.apache.james.mime4j.codec.DecoderUtil
import org.apache.james.mime4j.dom.field.ContentTypeField
import org.apache.james.mime4j.field.ContentTypeFieldLenientImpl
import org.apache.james.mime4j.field.DateTimeFieldLenientImpl
import org.apache.james.mime4j.field.address.LenientAddressParser
import org.apache.james.mime4j.io.MaxHeaderLengthLimitException
import org.apache.james.mime4j.io.MaxHeaderLimitException
import org.apache.james.mime4j.io.MaxLineLimitException
import org.apache.james.mime4j.message.DefaultBodyDescriptorBuilder
import org.apache.james.mime4j.message.MaximalBodyDescriptor
import org.apache.james.mime4j.stream.EntityState
import org.apache.james.mime4j.stream.Event
import org.apache.james.mime4j.stream.Field
import org.apache.james.mime4j.stream.MimeConfig
import org.apache.james.mime4j.stream.MimeTokenStream
import org.apache.james.mime4j.stream.RecursionMode
import org.jsoup.Jsoup

class MimeParser internal constructor(
    private val budgetsFactory: () -> MimeBudgets = { MimeBudgets() },
    private val writeObject: suspend (CacheTicket, CacheObjectKind, InputStream) -> ObjectId,
    private val deleteObject: suspend (ObjectId) -> Unit,
    private val parseDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    constructor(
        objectStore: EncryptedObjectStore,
        budgetsFactory: () -> MimeBudgets = { MimeBudgets() },
    ) : this(
        budgetsFactory = budgetsFactory,
        writeObject = { ticket, kind, source -> objectStore.write(ticket, kind, source) },
        deleteObject = { id -> withContext(Dispatchers.IO) { objectStore.deleteIfExists(id) } },
        parseDispatcher = Dispatchers.Default,
    )

    suspend fun parse(
        input: InputStream,
        ticket: CacheTicket,
        remote: List<RemoteAttachment>,
    ): ParsedBody = withContext(parseDispatcher) {
        val budgets = budgetsFactory()
        val stagedObjects = LinkedHashSet<ObjectId>()
        val activeContext = currentCoroutineContext()
        val checkActive: () -> Unit = { activeContext.ensureActive() }

        try {
            parseInternal(
                input = input,
                ticket = ticket,
                remote = remote,
                budgets = budgets,
                stagedObjects = stagedObjects,
                checkActive = checkActive,
            )
        } catch (error: Throwable) {
            withContext(NonCancellable) {
                stagedObjects.forEach { id ->
                    runCatching { deleteObject(id) }
                }
            }
            throw mapParseError(error)
        }
    }

    private suspend fun parseInternal(
        input: InputStream,
        ticket: CacheTicket,
        remote: List<RemoteAttachment>,
        budgets: MimeBudgets,
        stagedObjects: MutableSet<ObjectId>,
        checkActive: () -> Unit,
    ): ParsedBody {
        val maxSingleHeaderInt = budgets.maxSingleHeaderBytes
            .coerceIn(1L, Int.MAX_VALUE.toLong())
            .toInt()
        val config = MimeConfig.custom()
            .setMaxHeaderLen(maxSingleHeaderInt)
            .setMaxLineLen(maxSingleHeaderInt)
            .setMaxHeaderCount(MAX_MIME4J_HEADER_COUNT)
            .setMalformedHeaderStartsBody(false)
            .setStrictParsing(false)
            .build()

        val monitor = object : DecodeMonitor() {
            override fun isListening(): Boolean = true

            override fun warn(error: String?, dropDesc: String?): Boolean =
                error?.contains(Event.MIME_BODY_PREMATURE_END.toString()) == true
        }

        val maxRawInputBytes = computeMaxRawInputBytes(budgets)
        val boundedInput = BoundedRawInputStream(input, maxRawInputBytes, checkActive)
        val stream = MimeTokenStream(config, monitor, DefaultBodyDescriptorBuilder())
        stream.parse(boundedInput)

        val fromList = mutableListOf<Mailbox>()
        val toList = mutableListOf<Mailbox>()
        val ccList = mutableListOf<Mailbox>()
        val bccList = mutableListOf<Mailbox>()
        var subject: String? = null
        var sentAt: Instant? = null

        var inRootMessageHeaders = false
        var rootHeadersCompleted = false
        var currentDepth = 0
        var messageDepth = 0
        var noRecurseActive = false

        val containerStack = ArrayDeque<MultipartFrame>()
        var currentHeaderContentTypeField: ContentTypeField? = null

        var htmlObjectId: ObjectId? = null
        var htmlRawForSearch: String? = null
        var textObjectId: ObjectId? = null
        var plainTextBuilder: StringBuilder? = null
        var plainTextUtf8Bytes = 0L

        val cidEntries = LinkedHashMap<String, CidEntry>()
        val conflictingCids = HashSet<String>()
        val embeddedAttachments = mutableListOf<AttachmentRef.Embedded>()

        var state = stream.state
        while (state != EntityState.T_END_OF_STREAM) {
            checkActive()
            when (state) {
                EntityState.T_START_MESSAGE -> {
                    messageDepth++
                    if (messageDepth > 1) {
                        currentDepth++
                        budgets.enterPart(currentDepth)
                    }
                }

                EntityState.T_END_MESSAGE -> {
                    if (messageDepth > 1) {
                        currentDepth--
                    }
                    messageDepth--
                }

                EntityState.T_START_HEADER -> {
                    inRootMessageHeaders = !rootHeadersCompleted && messageDepth == 1 && containerStack.isEmpty()
                    currentHeaderContentTypeField = null
                }

                EntityState.T_FIELD -> {
                    val field = stream.field
                    val fieldBytes = field.raw?.length()?.toLong()
                        ?: (field.name.length.toLong() + field.body.length.toLong() + 2L)
                    budgets.consumeHeader(fieldBytes)

                    val lowerName = field.name.lowercase(Locale.ROOT)
                    if (lowerName == "content-type") {
                        currentHeaderContentTypeField = (field as? ContentTypeField)
                            ?: runCatching {
                                ContentTypeFieldLenientImpl.PARSER.parse(field, DecodeMonitor.SILENT)
                            }.getOrNull()
                    }

                    if (inRootMessageHeaders) {
                        when (lowerName) {
                            "from" -> fromList += parseAddressHeader(field.body)
                            "to" -> toList += parseAddressHeader(field.body)
                            "cc" -> ccList += parseAddressHeader(field.body)
                            "bcc" -> bccList += parseAddressHeader(field.body)
                            "subject" -> if (subject == null) {
                                subject = decodeHeaderText(field.body)
                            }
                            "date" -> if (sentAt == null) {
                                sentAt = parseDateHeader(field)
                            }
                        }
                    }
                }

                EntityState.T_END_HEADER -> {
                    if (inRootMessageHeaders) {
                        rootHeadersCompleted = true
                        inRootMessageHeaders = false
                    }
                    val parentSubType = containerStack.lastOrNull()?.subType
                    val parsedCt = currentHeaderContentTypeField
                    val effectiveMimeType = parsedCt?.mimeType
                        ?.takeIf { it.isNotBlank() }
                        ?.lowercase(Locale.ROOT)
                        ?: if (parentSubType == "digest") "message/rfc822" else "text/plain"
                    if (effectiveMimeType.startsWith("multipart/") && parsedCt?.boundary.isNullOrBlank()) {
                        throw AppFailureException(AppFailure.CorruptContent)
                    }
                    if (effectiveMimeType == "message/rfc822") {
                        stream.setRecursionMode(RecursionMode.M_NO_RECURSE)
                        noRecurseActive = true
                    }
                }

                EntityState.T_START_MULTIPART -> {
                    currentDepth++
                    budgets.enterPart(currentDepth)
                    val descriptor = stream.bodyDescriptor
                    val subType = descriptor.subType?.lowercase(Locale.ROOT).orEmpty()
                    containerStack.addLast(MultipartFrame(subType))
                }

                EntityState.T_END_MULTIPART -> {
                    val finished = containerStack.removeLastOrNull()
                    if (finished != null && finished.childCount == 0) {
                        throw AppFailureException(AppFailure.CorruptContent)
                    }
                    currentDepth--
                }

                EntityState.T_START_BODYPART -> {
                    containerStack.lastOrNull()?.let { it.childCount++ }
                }

                EntityState.T_END_BODYPART -> {
                    if (noRecurseActive) {
                        stream.setRecursionMode(RecursionMode.M_RECURSE)
                        noRecurseActive = false
                    }
                }

                EntityState.T_BODY -> {
                    budgets.enterPart(currentDepth)
                    val descriptor = stream.bodyDescriptor
                    val partId = buildPartId(containerStack)
                    val mimeType = descriptor.mimeType?.lowercase(Locale.ROOT) ?: "text/plain"
                    val maximal = descriptor as? MaximalBodyDescriptor
                    val explicitCharsetParam = maximal?.contentTypeParameters?.get("charset")
                        ?: currentHeaderContentTypeField?.getParameter("charset")
                    val disposition = maximal?.contentDispositionType?.lowercase(Locale.ROOT)
                    val explicitCid = normalizeContentId(maximal?.contentId)
                    val decodedFilename = extractFilename(maximal)
                    val inMultipartRelated = containerStack.any { it.subType == "related" }
                    val inMultipartAlternative = containerStack.any { it.subType == "alternative" }

                    val partRole = classifyPart(
                        mimeType = mimeType,
                        disposition = disposition,
                        explicitCid = explicitCid,
                        filename = decodedFilename,
                        inMultipartRelated = inMultipartRelated,
                    )

                    when (partRole) {
                        PartRole.HTML_BODY -> {
                            val decoded = decodeTextPartBounded(
                                decodedStream = stream.decodedInputStream,
                                rawCharsetParam = explicitCharsetParam,
                                budgets = budgets,
                                checkActive = checkActive,
                            )
                            if (decoded.text.isNotBlank()) {
                                val shouldReplace = htmlObjectId == null || inMultipartAlternative
                                if (shouldReplace) {
                                    val newId = writeObject(
                                        ticket,
                                        CacheObjectKind.HTML,
                                        ByteArrayInputStream(decoded.utf8Bytes),
                                    )
                                    stagedObjects += newId
                                    val previousHtml = htmlObjectId
                                    if (previousHtml != null) {
                                        stagedObjects.remove(previousHtml)
                                        runCatching { deleteObject(previousHtml) }
                                    }
                                    htmlObjectId = newId
                                    htmlRawForSearch = decoded.text
                                }
                            }
                        }

                        PartRole.PLAIN_BODY -> {
                            val decoded = decodeTextPartBounded(
                                decodedStream = stream.decodedInputStream,
                                rawCharsetParam = explicitCharsetParam,
                                budgets = budgets,
                                checkActive = checkActive,
                            )
                            if (decoded.utf8Bytes.isNotEmpty()) {
                                if (textObjectId == null || inMultipartAlternative) {
                                    val newId = writeObject(
                                        ticket,
                                        CacheObjectKind.TEXT,
                                        ByteArrayInputStream(decoded.utf8Bytes),
                                    )
                                    stagedObjects += newId
                                    val previousText = textObjectId
                                    if (previousText != null) {
                                        stagedObjects.remove(previousText)
                                        runCatching { deleteObject(previousText) }
                                    }
                                    textObjectId = newId
                                    plainTextBuilder = StringBuilder(decoded.text)
                                    plainTextUtf8Bytes = decoded.utf8Bytes.size.toLong()
                                } else {
                                    // Additional unnamed plain part in multipart/mixed (e.g. footer): append within 4 MiB body bound.
                                    val separatorBytes = 1L
                                    val combinedBytes = plainTextUtf8Bytes + separatorBytes + decoded.utf8Bytes.size.toLong()
                                    if (combinedBytes > budgets.maxBodyTextBytes) {
                                        throw MimeLimitException()
                                    }
                                    val builder = plainTextBuilder ?: StringBuilder()
                                    builder.append('\n').append(decoded.text)
                                    val combinedUtf8 = builder.toString().toByteArray(StandardCharsets.UTF_8)
                                    if (combinedUtf8.size.toLong() > budgets.maxBodyTextBytes) {
                                        throw MimeLimitException()
                                    }
                                    val newId = writeObject(
                                        ticket,
                                        CacheObjectKind.TEXT,
                                        ByteArrayInputStream(combinedUtf8),
                                    )
                                    stagedObjects += newId
                                    val previousText = textObjectId
                                    stagedObjects.remove(previousText)
                                    runCatching { deleteObject(previousText) }
                                    textObjectId = newId
                                    plainTextBuilder = builder
                                    plainTextUtf8Bytes = combinedUtf8.size.toLong()
                                }
                            }
                        }

                        PartRole.INLINE_CID -> {
                            val cidKey = explicitCid!!
                            val digest = MessageDigest.getInstance("SHA-256")
                            val countedStream = BudgetedDecodedInputStream(
                                delegate = stream.decodedInputStream,
                                budgets = budgets,
                                digest = digest,
                                checkActive = checkActive,
                            )
                            if (cidKey in conflictingCids) {
                                // Already invalidated by an earlier conflict; still enforce decode budgets while draining.
                                drainStream(countedStream)
                            } else {
                                val cidObjId = writeObject(ticket, CacheObjectKind.CID, countedStream)
                                stagedObjects += cidObjId
                                val hashHex = bytesToHex(digest.digest())
                                val existing = cidEntries[cidKey]
                                if (existing == null) {
                                    cidEntries[cidKey] = CidEntry(
                                        objectId = cidObjId,
                                        mimeType = mimeType,
                                        sha256 = hashHex,
                                    )
                                } else if (existing.sha256 == hashHex && existing.mimeType == mimeType) {
                                    // Identical duplicate CID: keep the first staged object and remove duplicate.
                                    stagedObjects.remove(cidObjId)
                                    runCatching { deleteObject(cidObjId) }
                                } else {
                                    // Conflicting duplicate CID content -> invalid reference; discard BOTH.
                                    conflictingCids += cidKey
                                    cidEntries.remove(cidKey)
                                    stagedObjects.remove(existing.objectId)
                                    stagedObjects.remove(cidObjId)
                                    runCatching { deleteObject(existing.objectId) }
                                    runCatching { deleteObject(cidObjId) }
                                }
                            }
                        }

                        PartRole.EMBEDDED_ATTACHMENT -> {
                            val countedStream = BudgetedDecodedInputStream(
                                delegate = stream.decodedInputStream,
                                budgets = budgets,
                                digest = null,
                                checkActive = checkActive,
                            )
                            val attObjId = writeObject(ticket, CacheObjectKind.ATTACHMENT, countedStream)
                            stagedObjects += attObjId
                            val fallbackName = if (mimeType == "message/rfc822") {
                                "message-$partId.eml"
                            } else {
                                "attachment-$partId"
                            }
                            embeddedAttachments += AttachmentRef.Embedded(
                                partId = partId,
                                objectId = attObjId,
                                filename = decodedFilename ?: fallbackName,
                                mimeType = mimeType.takeIf { it.isNotBlank() },
                                sizeBytes = countedStream.bytesRead,
                            )
                        }
                    }

                    if (noRecurseActive) {
                        stream.setRecursionMode(RecursionMode.M_RECURSE)
                        noRecurseActive = false
                    }
                }

                EntityState.T_PREAMBLE,
                EntityState.T_EPILOGUE,
                EntityState.T_RAW_ENTITY,
                EntityState.T_END_OF_STREAM,
                -> Unit
            }
            state = stream.next()
        }

        val plainSearchText = resolvePlainSearchText(
            plainText = plainTextBuilder?.toString(),
            htmlRaw = htmlRawForSearch,
            maxBodyTextBytes = budgets.maxBodyTextBytes,
        )

        val headers = MailHeaders(
            from = fromList.toList(),
            to = toList.toList(),
            cc = ccList.toList(),
            bcc = bccList.toList(),
            subject = subject,
            sentAt = sentAt,
        )

        val normalizedAttachments = normalizeAttachments(remote, embeddedAttachments)

        return ParsedBody(
            headers = headers,
            html = htmlObjectId,
            text = textObjectId,
            plainSearchText = plainSearchText,
            cid = cidEntries.mapValues { it.value.objectId },
            attachments = normalizedAttachments,
            cidMimeTypes = cidEntries.mapValues { it.value.mimeType },
            stagedObjectIds = stagedObjects.toSet(),
        )
    }

    private fun resolvePlainSearchText(
        plainText: String?,
        htmlRaw: String?,
        maxBodyTextBytes: Long,
    ): String {
        val candidate = when {
            !plainText.isNullOrEmpty() -> plainText
            !htmlRaw.isNullOrBlank() -> extractSearchTextFromHtmlBounded(htmlRaw)
            else -> ""
        }
        val bytes = candidate.toByteArray(StandardCharsets.UTF_8)
        if (bytes.size.toLong() > maxBodyTextBytes) {
            throw MimeLimitException()
        }
        return candidate
    }

    private fun extractSearchTextFromHtmlBounded(html: String): String {
        var tagOpeners = 0
        for (ch in html) {
            if (ch == '<' && ++tagOpeners > MAX_HTML_SEARCH_TAG_OPENERS) {
                return ""
            }
        }
        return runCatching { Jsoup.parse(html, "").body().text() }.getOrDefault("")
    }

    private fun decodeTextPartBounded(
        decodedStream: InputStream,
        rawCharsetParam: String?,
        budgets: MimeBudgets,
        checkActive: () -> Unit,
    ): DecodedTextPart {
        val explicitCharset = rawCharsetParam?.takeIf { it.isNotBlank() }?.let(::resolveExplicitCharset)
        val missingCharset = explicitCharset == null

        if (missingCharset) {
            val rawOut = ByteArrayOutputStream()
            val buf = ByteArray(DECODE_BUFFER_BYTES)
            var rawCount = 0L
            while (true) {
                checkActive()
                val n = decodedStream.read(buf)
                if (n == -1) break
                if (n == 0) continue
                budgets.consumeDecoded(n.toLong())
                rawCount += n.toLong()
                if (rawCount > budgets.maxBodyTextBytes) {
                    throw MimeLimitException()
                }
                rawOut.write(buf, 0, n)
            }
            val rawBytes = rawOut.toByteArray()
            if (rawBytes.isEmpty()) {
                return DecodedTextPart("", ByteArray(0))
            }
            val text = try {
                StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(rawBytes))
                    .toString()
            } catch (_: CharacterCodingException) {
                String(rawBytes, StandardCharsets.ISO_8859_1)
            }
            val utf8Bytes = text.toByteArray(StandardCharsets.UTF_8)
            if (utf8Bytes.size.toLong() > budgets.maxBodyTextBytes) {
                throw MimeLimitException()
            }
            val expansion = utf8Bytes.size.toLong() - rawCount
            if (expansion > 0L) {
                budgets.consumeDecoded(expansion)
            }
            return DecodedTextPart(text, utf8Bytes)
        }

        // Streaming charset decoding with post-charset UTF-8 output accounting.
        val decoder = explicitCharset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE)
        val utf8Encoder = StandardCharsets.UTF_8.newEncoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE)

        val readBuf = ByteArray(DECODE_BUFFER_BYTES)
        var pending = ByteArray(0)
        val charBuf = CharBuffer.allocate(DECODE_BUFFER_BYTES * 2)
        val utf8OutBuf = ByteBuffer.allocate(DECODE_BUFFER_BYTES * 4)
        val resultUtf8 = ByteArrayOutputStream()
        var rawConsumed = 0L
        var utf8Produced = 0L
        var chargedDecoded = 0L

        fun emitCharsToUtf8(chars: CharBuffer, endOfInput: Boolean) {
            chars.flip()
            while (chars.hasRemaining() || endOfInput) {
                utf8OutBuf.clear()
                val res = utf8Encoder.encode(chars, utf8OutBuf, endOfInput)
                utf8OutBuf.flip()
                val produced = utf8OutBuf.remaining()
                if (produced > 0) {
                    utf8Produced += produced.toLong()
                    if (utf8Produced > budgets.maxBodyTextBytes) {
                        throw MimeLimitException()
                    }
                    if (utf8Produced > chargedDecoded) {
                        budgets.consumeDecoded(utf8Produced - chargedDecoded)
                        chargedDecoded = utf8Produced
                    }
                    resultUtf8.write(utf8OutBuf.array(), 0, produced)
                }
                if (res.isUnderflow) break
            }
            if (endOfInput) {
                while (true) {
                    utf8OutBuf.clear()
                    val flushRes = utf8Encoder.flush(utf8OutBuf)
                    utf8OutBuf.flip()
                    val produced = utf8OutBuf.remaining()
                    if (produced > 0) {
                        utf8Produced += produced.toLong()
                        if (utf8Produced > budgets.maxBodyTextBytes) {
                            throw MimeLimitException()
                        }
                        if (utf8Produced > chargedDecoded) {
                            budgets.consumeDecoded(utf8Produced - chargedDecoded)
                            chargedDecoded = utf8Produced
                        }
                        resultUtf8.write(utf8OutBuf.array(), 0, produced)
                    }
                    if (flushRes.isUnderflow) break
                }
            }
            chars.compact()
        }

        while (true) {
            checkActive()
            val n = decodedStream.read(readBuf)
            if (n == -1) break
            if (n == 0) continue
            budgets.consumeDecoded(n.toLong())
            chargedDecoded += n.toLong()
            rawConsumed += n.toLong()
            if (rawConsumed > budgets.maxBodyTextBytes) {
                throw MimeLimitException()
            }

            val combined = if (pending.isEmpty()) {
                ByteBuffer.wrap(readBuf, 0, n)
            } else {
                val merged = ByteArray(pending.size + n)
                System.arraycopy(pending, 0, merged, 0, pending.size)
                System.arraycopy(readBuf, 0, merged, pending.size, n)
                pending = ByteArray(0)
                ByteBuffer.wrap(merged)
            }

            while (true) {
                val res = decoder.decode(combined, charBuf, false)
                emitCharsToUtf8(charBuf, endOfInput = false)
                if (res.isUnderflow) break
            }
            if (combined.hasRemaining()) {
                pending = ByteArray(combined.remaining())
                combined.get(pending)
            }
        }

        val finalInput = ByteBuffer.wrap(pending)
        while (true) {
            val res = decoder.decode(finalInput, charBuf, true)
            emitCharsToUtf8(charBuf, endOfInput = false)
            if (res.isUnderflow) break
        }
        while (true) {
            val res = decoder.flush(charBuf)
            emitCharsToUtf8(charBuf, endOfInput = res.isUnderflow)
            if (res.isUnderflow) break
        }

        val finalUtf8Bytes = resultUtf8.toByteArray()
        return DecodedTextPart(
            text = String(finalUtf8Bytes, StandardCharsets.UTF_8),
            utf8Bytes = finalUtf8Bytes,
        )
    }

    private fun resolveExplicitCharset(rawParam: String): Charset {
        val cleaned = rawParam.trim().trim('"', '\'').trim()
        if (cleaned.isEmpty()) return StandardCharsets.UTF_8
        val mapped = when (cleaned.lowercase(Locale.ROOT)) {
            "utf8", "utf-8" -> "UTF-8"
            "latin1", "latin-1", "iso8859-1", "iso-8859-1", "iso_8859-1" -> "ISO-8859-1"
            "gb2312", "gb_2312", "gb_2312-80", "csgb2312", "x-gbk", "gbk" -> "GBK"
            "gb18030" -> "GB18030"
            "us-ascii", "ascii", "ansi_x3.4-1968" -> "US-ASCII"
            "windows-1252", "cp1252" -> "windows-1252"
            else -> cleaned
        }
        return try {
            if (!Charset.isSupported(mapped)) {
                throw UnsupportedMimeCharsetException()
            }
            Charset.forName(mapped)
        } catch (_: IllegalArgumentException) {
            throw UnsupportedMimeCharsetException()
        }
    }

    private fun classifyPart(
        mimeType: String,
        disposition: String?,
        explicitCid: String?,
        filename: String?,
        inMultipartRelated: Boolean,
    ): PartRole {
        if (mimeType == "message/rfc822") {
            return PartRole.EMBEDDED_ATTACHMENT
        }
        if (disposition == "attachment") {
            return PartRole.EMBEDDED_ATTACHMENT
        }
        if (mimeType == "text/html" && filename == null) {
            return PartRole.HTML_BODY
        }
        if (mimeType == "text/plain" && filename == null) {
            return PartRole.PLAIN_BODY
        }
        if (explicitCid != null && (mimeType.startsWith("image/") || (inMultipartRelated && filename == null))) {
            return PartRole.INLINE_CID
        }
        return PartRole.EMBEDDED_ATTACHMENT
    }

    private fun parseAddressHeader(rawBody: String): List<Mailbox> {
        val addressList = runCatching {
            LenientAddressParser.DEFAULT.parseAddressList(rawBody).flatten()
        }.getOrNull() ?: return emptyList()

        val result = ArrayList<Mailbox>(addressList.size)
        for (item in addressList) {
            val address = item.address?.trim().orEmpty()
            if (address.isEmpty() || '@' !in address) continue
            val decodedName = item.name
                ?.let { decodeHeaderText(it) }
                ?.trim()
                ?.removeSurrounding("\"")
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
            result += Mailbox(address = address, displayName = decodedName)
        }
        return result
    }

    private fun decodeHeaderText(raw: String): String {
        val unfolded = raw.replace("\r\n", " ").replace('\r', ' ').replace('\n', ' ').trim()
        if (unfolded.isEmpty()) return ""
        return runCatching {
            DecoderUtil.decodeEncodedWords(unfolded, DecodeMonitor.SILENT)
        }.getOrDefault(unfolded)
    }

    private fun parseDateHeader(field: Field): Instant? = runCatching {
        DateTimeFieldLenientImpl.PARSER.parse(field, DecodeMonitor.SILENT).date?.toInstant()
    }.getOrNull()

    private fun extractFilename(descriptor: MaximalBodyDescriptor?): String? {
        if (descriptor == null) return null
        val raw = descriptor.contentDispositionFilename
            ?: descriptor.contentTypeParameters?.get("name")
            ?: return null
        val decoded = decodeHeaderText(raw)
        return decoded.takeIf { it.isNotBlank() }
    }

    private fun buildPartId(stack: ArrayDeque<MultipartFrame>): String {
        if (stack.isEmpty()) return "1"
        return stack.joinToString(".") { maxOf(1, it.childCount).toString() }
    }

    private fun drainStream(stream: InputStream) {
        val discard = ByteArray(DECODE_BUFFER_BYTES)
        while (stream.read(discard) != -1) {
            // Drain while enforcing budgets.
        }
    }

    private fun mapParseError(error: Throwable): Throwable {
        if (error is Error) return error
        if (error is CancellationException) return error
        var current: Throwable? = error
        var depth = 0
        while (current != null && depth < 16) {
            when (current) {
                is MimeLimitException,
                is UnsupportedMimeCharsetException,
                is AppFailureException,
                is StaleSessionException,
                is StaleCacheGenerationException,
                -> return current
                is MaxHeaderLengthLimitException,
                is MaxHeaderLimitException,
                is MaxLineLimitException,
                -> return MimeLimitException()
            }
            current = current.cause
            depth++
        }
        return AppFailureException(AppFailure.CorruptContent)
    }

    private fun computeMaxRawInputBytes(budgets: MimeBudgets): Long {
        val scaledDecoded = try {
            Math.multiplyExact(budgets.maxDecodedBytes, 4L)
        } catch (_: ArithmeticException) {
            Long.MAX_VALUE / 2
        }
        val summed = try {
            Math.addExact(budgets.maxTotalHeaderBytes, scaledDecoded)
        } catch (_: ArithmeticException) {
            Long.MAX_VALUE / 2
        }
        return maxOf(MIN_RAW_INPUT_CEILING_BYTES, summed)
    }

    private enum class PartRole {
        HTML_BODY,
        PLAIN_BODY,
        INLINE_CID,
        EMBEDDED_ATTACHMENT,
    }

    private data class MultipartFrame(
        val subType: String,
        var childCount: Int = 0,
    )

    private data class DecodedTextPart(
        val text: String,
        val utf8Bytes: ByteArray,
    )

    private data class CidEntry(
        val objectId: ObjectId,
        val mimeType: String,
        val sha256: String,
    )

    private class BoundedRawInputStream(
        private val delegate: InputStream,
        private val maxBytes: Long,
        private val checkActive: () -> Unit,
    ) : InputStream() {
        private var readTotal = 0L

        override fun read(): Int {
            checkActive()
            val b = delegate.read()
            if (b != -1) {
                if (readTotal >= maxBytes) throw MimeLimitException()
                readTotal++
            }
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            checkActive()
            if (len == 0) return 0
            val count = delegate.read(b, off, len)
            if (count > 0) {
                if (count.toLong() > maxBytes - readTotal) {
                    throw MimeLimitException()
                }
                readTotal += count.toLong()
            }
            return count
        }

        override fun close() {
            // Caller owns input stream lifecycle.
        }
    }

    private class BudgetedDecodedInputStream(
        private val delegate: InputStream,
        private val budgets: MimeBudgets,
        private val digest: MessageDigest?,
        private val checkActive: () -> Unit,
    ) : InputStream() {
        var bytesRead: Long = 0L
            private set

        override fun read(): Int {
            checkActive()
            val value = delegate.read()
            if (value != -1) {
                budgets.consumeDecoded(1L)
                bytesRead++
                digest?.update(value.toByte())
            }
            return value
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            checkActive()
            if (len == 0) return 0
            val count = delegate.read(b, off, len)
            if (count > 0) {
                budgets.consumeDecoded(count.toLong())
                bytesRead += count.toLong()
                digest?.update(b, off, count)
            }
            return count
        }

        override fun close() {
            // Never close the parent MimeTokenStream underlying stream when finishing one part.
        }
    }

    companion object {
        private const val DECODE_BUFFER_BYTES = 8_192
        private const val MAX_MIME4J_HEADER_COUNT = 4_096
        private const val MAX_HTML_SEARCH_TAG_OPENERS = HtmlSanitizer.MAX_RAW_TAG_OPENERS
        private const val MIN_RAW_INPUT_CEILING_BYTES = 256L * KIB
        private val HEX_CHARS = charArrayOf(
            '0', '1', '2', '3', '4', '5', '6', '7',
            '8', '9', 'a', 'b', 'c', 'd', 'e', 'f',
        )

        private data class CandidateKey(
            val normalizedFilename: String,
            val normalizedMimeType: String?,
            val sizeBytes: Long,
        )

        internal fun normalizeAttachments(
            remote: List<RemoteAttachment>,
            embedded: List<AttachmentRef.Embedded>,
        ): List<AttachmentRef> {
            if (remote.isEmpty()) return embedded.toList()
            if (embedded.isEmpty()) return remote.map { AttachmentRef.Remote(it) }

            val remoteByKey = LinkedHashMap<CandidateKey, MutableList<RemoteAttachment>>()
            for (item in remote) {
                val key = candidateKey(item.filename, item.mimeType, item.sizeBytes) ?: continue
                remoteByKey.getOrPut(key) { mutableListOf() }.add(item)
            }

            val embeddedByKey = LinkedHashMap<CandidateKey, MutableList<AttachmentRef.Embedded>>()
            for (item in embedded) {
                val key = candidateKey(item.filename, item.mimeType, item.sizeBytes) ?: continue
                embeddedByKey.getOrPut(key) { mutableListOf() }.add(item)
            }

            val result = ArrayList<AttachmentRef>(remote.size + embedded.size)
            val emittedKeys = HashSet<CandidateKey>()
            val consumedEmbeddedPartIds = HashSet<String>()

            for (item in remote) {
                val key = candidateKey(item.filename, item.mimeType, item.sizeBytes)
                val matchingEmbedded = if (key != null) embeddedByKey[key] else null
                if (key != null && !matchingEmbedded.isNullOrEmpty()) {
                    if (emittedKeys.add(key)) {
                        val matchingRemote = remoteByKey[key].orEmpty()
                        val entries = ArrayList<AttachmentRef>(matchingRemote.size + matchingEmbedded.size)
                        matchingRemote.forEach { entries += AttachmentRef.Remote(it) }
                        matchingEmbedded.forEach {
                            entries += it
                            consumedEmbeddedPartIds += it.partId
                        }
                        result += AttachmentRef.Alternatives(
                            label = item.filename,
                            entries = entries,
                        )
                    }
                } else {
                    result += AttachmentRef.Remote(item)
                }
            }

            for (item in embedded) {
                if (item.partId !in consumedEmbeddedPartIds) {
                    result += item
                }
            }
            return result
        }

        private fun candidateKey(
            filename: String,
            mimeType: String?,
            sizeBytes: Long?,
        ): CandidateKey? {
            if (sizeBytes == null || sizeBytes < 0L) return null
            val normName = normalizeCandidateFilename(filename)
            if (normName.isEmpty()) return null
            return CandidateKey(
                normalizedFilename = normName,
                normalizedMimeType = normalizeCandidateMimeType(mimeType),
                sizeBytes = sizeBytes,
            )
        }

        private fun bytesToHex(bytes: ByteArray): String {
            val chars = CharArray(bytes.size * 2)
            bytes.forEachIndexed { i, b ->
                val v = b.toInt() and 0xFF
                chars[i * 2] = HEX_CHARS[v ushr 4]
                chars[i * 2 + 1] = HEX_CHARS[v and 0x0F]
            }
            return String(chars)
        }
    }
}
