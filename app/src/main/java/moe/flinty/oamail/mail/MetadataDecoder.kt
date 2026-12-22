package moe.flinty.oamail.mail

import com.squareup.moshi.JsonDataException
import com.squareup.moshi.JsonEncodingException
import com.squareup.moshi.JsonReader
import java.io.EOFException
import java.io.InputStream
import moe.flinty.oamail.core.IdentityKey
import okio.Source
import okio.buffer
import okio.source

class MetadataDecoder(
    private val identity: IdentityKey,
) {
    fun profile(input: InputStream): ProfileDto = profile(input.source())

    fun profile(
        source: Source,
        checkActive: () -> Unit = {},
        wrapTransportIo: Boolean = false,
    ): ProfileDto = parse(source, checkActive, wrapTransportIo) { json ->
        var id: String? = null
        json.obj { field ->
            when (field) {
                "id" -> {
                    requireJson(id == null)
                    id = json.requiredId()
                }
                else -> json.skip()
            }
        }
        ProfileDto(id = id ?: corruptJson())
    }

    fun sources(input: InputStream): List<SourceSummary> = sources(input.source())

    fun sources(
        source: Source,
        checkActive: () -> Unit = {},
        wrapTransportIo: Boolean = false,
    ): List<SourceSummary> = parse(source, checkActive, wrapTransportIo) { json ->
        val items = mutableListOf<SourceSummary>()
        json.array {
            var id: String? = null
            var name: String? = null
            var providerSeen = false
            var provider: String? = null
            var statusSeen = false
            var status: String? = null
            var mergedIntoIdSeen = false
            var mergedIntoId: String? = null
            var lastSyncStartedAtSeen = false
            var lastSyncStartedAt: String? = null
            var lastSyncFinishedAtSeen = false
            var lastSyncFinishedAt: String? = null
            json.obj { field ->
                when (field) {
                    "id" -> {
                        requireJson(id == null)
                        id = json.requiredId()
                    }
                    "name" -> {
                        requireJson(name == null)
                        name = json.string()
                    }
                    "provider" -> {
                        requireJson(!providerSeen)
                        providerSeen = true
                        provider = json.nullableString()
                    }
                    "status" -> {
                        requireJson(!statusSeen)
                        statusSeen = true
                        status = json.nullableString()
                    }
                    "mergedIntoId" -> {
                        requireJson(!mergedIntoIdSeen)
                        mergedIntoIdSeen = true
                        mergedIntoId = json.nullableString()
                    }
                    "lastSyncStartedAt" -> {
                        requireJson(!lastSyncStartedAtSeen)
                        lastSyncStartedAtSeen = true
                        lastSyncStartedAt = json.nullableString()
                    }
                    "lastSyncFinishedAt" -> {
                        requireJson(!lastSyncFinishedAtSeen)
                        lastSyncFinishedAtSeen = true
                        lastSyncFinishedAt = json.nullableString()
                    }
                    else -> json.skip()
                }
            }
            items += SourceDto(
                id = id ?: corruptJson(),
                name = name ?: corruptJson(),
                provider = provider,
                status = status,
                mergedIntoId = mergedIntoId,
                lastSyncStartedAt = lastSyncStartedAt,
                lastSyncFinishedAt = lastSyncFinishedAt,
            ).toSummary()
        }
        items
    }

    fun page(input: InputStream): ArchivePage = page(input.source())

    fun page(
        source: Source,
        checkActive: () -> Unit = {},
        wrapTransportIo: Boolean = false,
    ): ArchivePage = parse(source, checkActive, wrapTransportIo) { json ->
        var items: List<ArchivedEmailListItemDto>? = null
        var total: Long? = null
        var page: Int? = null
        var limit: Int? = null
        json.obj { field ->
            when (field) {
                "items" -> {
                    requireJson(items == null)
                    val parsed = mutableListOf<ArchivedEmailListItemDto>()
                    json.array {
                        parsed += parseArchiveItem(json)
                    }
                    items = parsed
                }
                "total" -> {
                    requireJson(total == null)
                    total = json.nonNegativeLong()
                }
                "page" -> {
                    requireJson(page == null)
                    page = json.positiveInt()
                }
                "limit" -> {
                    requireJson(limit == null)
                    limit = json.positiveInt()
                }
                else -> json.skip()
            }
        }
        ArchivePageDto(
            items = items ?: corruptJson(),
            total = total ?: corruptJson(),
            page = page ?: corruptJson(),
            limit = limit ?: corruptJson(),
        ).toArchivePage(identity)
    }

    fun search(input: InputStream): SearchPage = search(input.source())

    fun search(
        source: Source,
        checkActive: () -> Unit = {},
        wrapTransportIo: Boolean = false,
    ): SearchPage = parse(source, checkActive, wrapTransportIo) { json ->
        var hits: List<SearchHitDto>? = null
        var total: Long? = null
        var page: Int? = null
        var limit: Int? = null
        var totalPages: Long? = null
        var processingTimeMs: Double? = null
        json.obj { field ->
            when (field) {
                "hits" -> {
                    requireJson(hits == null)
                    val parsed = mutableListOf<SearchHitDto>()
                    json.array {
                        parsed += parseSearchHit(json)
                    }
                    hits = parsed
                }
                "total" -> {
                    requireJson(total == null)
                    total = json.nonNegativeLong()
                }
                "page" -> {
                    requireJson(page == null)
                    page = json.positiveInt()
                }
                "limit" -> {
                    requireJson(limit == null)
                    limit = json.positiveInt()
                }
                "totalPages" -> {
                    requireJson(totalPages == null)
                    totalPages = json.nonNegativeLong()
                }
                "processingTimeMs" -> {
                    requireJson(processingTimeMs == null)
                    processingTimeMs = json.nonNegativeDouble()
                }
                else -> json.skip()
            }
        }
        SearchPageDto(
            hits = hits ?: corruptJson(),
            total = total ?: corruptJson(),
            page = page ?: corruptJson(),
            limit = limit ?: corruptJson(),
            totalPages = totalPages ?: corruptJson(),
            processingTimeMs = processingTimeMs ?: corruptJson(),
        ).toSearchPage(identity)
    }

    fun facets(input: InputStream): List<String> = facets(input.source())

    fun facets(
        source: Source,
        checkActive: () -> Unit = {},
        wrapTransportIo: Boolean = false,
    ): List<String> = parse(source, checkActive, wrapTransportIo) { json ->
        var values: List<String>? = null
        json.obj { field ->
            when (field) {
                "values" -> {
                    requireJson(values == null)
                    val collected = mutableListOf<String>()
                    json.array {
                        val value = json.string()
                        if (collected.size < MAX_FACET_VALUES) {
                            collected += value
                        }
                    }
                    values = collected
                }
                else -> json.skip()
            }
        }
        FacetsDto(values = values ?: corruptJson()).values
    }

    private fun parseArchiveItem(json: BoundedJsonParser): ArchivedEmailListItemDto {
        var id: String? = null
        var ingestionSourceId: String? = null
        var subjectSeen = false
        var subject: String? = null
        var senderEmailSeen = false
        var senderEmail: String? = null
        var senderNameSeen = false
        var senderName: String? = null
        var recipientsSeen = false
        var recipients: List<RecipientDto> = emptyList()
        var sentAtSeen = false
        var sentAt: String? = null
        var archivedAtSeen = false
        var archivedAt: String? = null
        var sizeBytesSeen = false
        var sizeBytes: Long? = null
        var storagePathSeen = false
        var storagePath: String? = null
        var hasAttachmentsSeen = false
        var hasAttachments: Boolean? = null

        json.obj { field ->
            when (field) {
                "id" -> {
                    requireJson(id == null)
                    id = json.requiredId()
                }
                "ingestionSourceId" -> {
                    requireJson(ingestionSourceId == null)
                    ingestionSourceId = json.requiredId()
                }
                "subject" -> {
                    requireJson(!subjectSeen)
                    subjectSeen = true
                    subject = json.nullableString()
                }
                "senderEmail" -> {
                    requireJson(!senderEmailSeen)
                    senderEmailSeen = true
                    senderEmail = json.nullableString()
                }
                "senderName" -> {
                    requireJson(!senderNameSeen)
                    senderNameSeen = true
                    senderName = json.nullableString()
                }
                "recipients" -> {
                    requireJson(!recipientsSeen)
                    recipientsSeen = true
                    recipients = json.nullableRecipients()
                }
                "sentAt" -> {
                    requireJson(!sentAtSeen)
                    sentAtSeen = true
                    sentAt = json.nullableString()
                }
                "archivedAt" -> {
                    requireJson(!archivedAtSeen)
                    archivedAtSeen = true
                    archivedAt = json.nullableString()
                }
                "sizeBytes" -> {
                    requireJson(!sizeBytesSeen)
                    sizeBytesSeen = true
                    sizeBytes = json.nullableNonNegativeLong()
                }
                "storagePath" -> {
                    requireJson(!storagePathSeen)
                    storagePathSeen = true
                    storagePath = json.nullableString()
                }
                "hasAttachments" -> {
                    requireJson(!hasAttachmentsSeen)
                    hasAttachmentsSeen = true
                    hasAttachments = json.nullableBoolean()
                }
                else -> json.skip()
            }
        }
        return ArchivedEmailListItemDto(
            id = id ?: corruptJson(),
            ingestionSourceId = ingestionSourceId ?: corruptJson(),
            subject = subject,
            senderEmail = senderEmail,
            senderName = senderName,
            recipients = recipients,
            sentAt = sentAt,
            archivedAt = archivedAt,
            sizeBytes = sizeBytes,
            storagePath = storagePath,
            hasAttachments = hasAttachments,
        )
    }

    private fun parseSearchHit(json: BoundedJsonParser): SearchHitDto {
        var id: String? = null
        var ingestionSourceId: String? = null
        var userEmailSeen = false
        var userEmail: String? = null
        var fromSeen = false
        var from: String? = null
        var fromNameSeen = false
        var fromName: String? = null
        var toSeen = false
        var to: List<String> = emptyList()
        var ccSeen = false
        var cc: List<String> = emptyList()
        var bccSeen = false
        var bcc: List<String> = emptyList()
        var subjectSeen = false
        var subject: String? = null
        var timestampSeen = false
        var timestamp: Long? = null
        var hasAttachmentsSeen = false
        var hasAttachments: Boolean? = null

        json.obj { field ->
            when (field) {
                "id" -> {
                    requireJson(id == null)
                    id = json.requiredId()
                }
                "ingestionSourceId" -> {
                    requireJson(ingestionSourceId == null)
                    ingestionSourceId = json.requiredId()
                }
                "userEmail" -> {
                    requireJson(!userEmailSeen)
                    userEmailSeen = true
                    userEmail = json.nullableString()
                }
                "from" -> {
                    requireJson(!fromSeen)
                    fromSeen = true
                    from = json.nullableString()
                }
                "fromName" -> {
                    requireJson(!fromNameSeen)
                    fromNameSeen = true
                    fromName = json.nullableString()
                }
                "to" -> {
                    requireJson(!toSeen)
                    toSeen = true
                    to = json.nullableStringList()
                }
                "cc" -> {
                    requireJson(!ccSeen)
                    ccSeen = true
                    cc = json.nullableStringList()
                }
                "bcc" -> {
                    requireJson(!bccSeen)
                    bccSeen = true
                    bcc = json.nullableStringList()
                }
                "subject" -> {
                    requireJson(!subjectSeen)
                    subjectSeen = true
                    subject = json.nullableString()
                }
                "timestamp" -> {
                    requireJson(!timestampSeen)
                    timestampSeen = true
                    timestamp = json.nullableSignedLong()
                }
                "hasAttachments" -> {
                    requireJson(!hasAttachmentsSeen)
                    hasAttachmentsSeen = true
                    hasAttachments = json.nullableBoolean()
                }
                // Deliberately stream-skip extracted body and attachments[].content without
                // turning search hits into download URLs or inferring AttachmentPresence.NO.
                else -> json.skip()
            }
        }
        return SearchHitDto(
            id = id ?: corruptJson(),
            ingestionSourceId = ingestionSourceId ?: corruptJson(),
            userEmail = userEmail,
            from = from,
            fromName = fromName,
            to = to,
            cc = cc,
            bcc = bcc,
            subject = subject,
            timestamp = timestamp,
            hasAttachments = hasAttachments,
        )
    }

    private fun <T> parse(
        source: Source,
        checkActive: () -> Unit,
        wrapTransportIo: Boolean,
        block: (BoundedJsonParser) -> T,
    ): T {
        val budgetSource = JsonTokenBudgetSource(
            delegate = source,
            maxBytes = SMALL_JSON_MAX_BYTES,
            maxStringBytes = MAX_JSON_STRING_BYTES,
            maxUnquotedTokenBytes = MAX_JSON_UNQUOTED_TOKEN_BYTES,
            checkActive = checkActive,
            wrapTransportIo = wrapTransportIo,
        )
        return try {
            JsonReader.of(budgetSource.buffer()).use { reader ->
                val parser = BoundedJsonParser(reader, checkActive, MAX_JSON_NESTING_DEPTH)
                val result = block(parser)
                parser.endDocument()
                result
            }
        } catch (_: JsonDataException) {
            corruptJson()
        } catch (_: JsonEncodingException) {
            corruptJson()
        } catch (_: EOFException) {
            corruptJson()
        }
    }

    private companion object {
        const val MAX_FACET_VALUES = 10
    }
}
