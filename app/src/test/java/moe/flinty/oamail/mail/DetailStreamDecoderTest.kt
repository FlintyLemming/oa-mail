package moe.flinty.oamail.mail

import java.time.Instant
import moe.flinty.oamail.cache.KIB
import moe.flinty.oamail.cache.MIB
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.AttachmentPresence
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.MailKey
import okio.Buffer
import okio.Sink
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class DetailStreamDecoderTest {
    private val identity = IdentityKey("https://archive.example/api/v1/", "u1")

    @Test
    fun responseLimitUsesDecodedJsonBudget() {
        assertEquals(32L * MIB, detailResponseLimit(5L * MIB))
        assertEquals(2L * MIB, detailResponseLimit(0L))
        assertEquals(6L * 1024L + 2L * MIB, detailResponseLimit(1024L))
        assertThrows(IllegalArgumentException::class.java) {
            detailResponseLimit(-1L)
        }
        assertThrows(ArithmeticException::class.java) {
            detailResponseLimit(Long.MAX_VALUE)
        }
    }

    @Test
    fun decodeBufferByteStrictlyValidates0To255Range() {
        assertEquals(0.toByte(), decodeBufferByte("0"))
        assertEquals(65.toByte(), decodeBufferByte("65"))
        assertEquals(127.toByte(), decodeBufferByte("127"))
        assertEquals(128.toByte(), decodeBufferByte("128"))
        assertEquals(255.toByte(), decodeBufferByte("255"))

        val invalidTokens = listOf(
            "256",
            "-1",
            "-0",
            "+1",
            "00",
            "01",
            "007",
            "1.5",
            "1.0",
            "1e2",
            "",
            " 65",
            "65 ",
            "null",
            "\"65\"",
            "true",
            "9999999999999999999999999",
        )
        for (token in invalidTokens) {
            val error = assertThrows(InvalidBufferException::class.java) {
                decodeBufferByte(token)
            }
            assertNull(error.cause)
            if (token.length >= 2) {
                assertFalse("Exception must never echo raw token", error.message.orEmpty().contains(token))
            }
        }
    }

    @Test
    fun bufferByteCannotWrapAround() {
        val input = Buffer().writeUtf8("""{"id":"m1","raw":{"type":"Buffer","data":[256]}}""")
        assertThrows(InvalidBufferException::class.java) {
            DetailStreamDecoder(identity).decode(input, Buffer(), ContentLimits(5, 1024))
        }
    }

    @Test
    fun rejectsMalformedBufferElementsDuplicateKeysAndTruncatedJson() {
        val secret = "TOP_SECRET_PAYLOAD_MARKER"
        val invalidBufferCases = listOf(
            """{"id":"m1","ingestionSourceId":"s1","subject":"$secret","raw":{"type":"Buffer","data":[-1]}}""",
            """{"id":"m1","ingestionSourceId":"s1","raw":{"type":"Buffer","data":[1.5]}}""",
            """{"id":"m1","ingestionSourceId":"s1","raw":{"type":"Buffer","data":[null]}}""",
            """{"id":"m1","ingestionSourceId":"s1","raw":{"type":"Buffer","data":["65"]}}""",
            """{"id":"m1","ingestionSourceId":"s1","raw":{"type":"Buffer","data":[true]}}""",
            """{"id":"m1","ingestionSourceId":"s1","raw":{"type":"Buffer","data":[01]}}""",
            """{"id":"m1","ingestionSourceId":"s1","raw":{"type":"Buffer","data":[65]},"raw":{"type":"Buffer","data":[66]}}""",
            """{"id":"m1","ingestionSourceId":"s1","raw":{"type":"Buffer","type":"Buffer","data":[65]}}""",
            """{"id":"m1","ingestionSourceId":"s1","raw":{"type":"Buffer","data":[65],"data":[66]}}""",
            """{"id":"m1","ingestionSourceId":"s1","raw":{"type":"String","data":[65]}}""",
            """{"id":"m1","ingestionSourceId":"s1","raw":{"type":null,"data":[65]}}""",
            """{"id":"m1","ingestionSourceId":"s1","raw":{"data":[65]}}""",
            """{"id":"m1","ingestionSourceId":"s1","raw":{"type":"Buffer"}}""",
            """{"id":"m1","ingestionSourceId":"s1","raw":null}""",
            """{"id":"m1","ingestionSourceId":"s1","raw":[65,66]}""",
            """{"id":"m1","ingestionSourceId":"s1"}""",
            """{"id":"m1","ingestionSourceId":"s1","raw":{"type":"Buffer","data":[65,66}""",
            """{"id":"m1","ingestionSourceId":"s1","raw":{"type":"Buffer","data":[65,66]""",
        )
        for (payload in invalidBufferCases) {
            val error = assertThrows(InvalidBufferException::class.java) {
                DetailStreamDecoder(identity).decode(
                    Buffer().writeUtf8(payload),
                    Buffer(),
                    ContentLimits(1024, 8192),
                )
            }
            assertNull(error.cause)
            assertFalse(error.stackTraceToString().contains(secret))
        }
    }

    @Test
    fun truncatedOuterJsonAndMissingRequiredIdsFailCleanly() {
        val corruptCases = listOf(
            """{"id":"m1","ingestionSourceId":"s1","raw":{"type":"Buffer","data":[65,66]}""",
            """{"id":"m1","ingestionSourceId":"s1","raw":{"type":"Buffer","data":[65,66]}} {}""",
            """{"ingestionSourceId":"s1","raw":{"type":"Buffer","data":[65]}}""",
            """{"id":"m1","raw":{"type":"Buffer","data":[65]}}""",
            """{"id":"   ","ingestionSourceId":"s1","raw":{"type":"Buffer","data":[65]}}""",
            """{"id":"m1","ingestionSourceId":"s1","raw":{"type":"Buffer","data":[65]},"attachments":[{"id":"","filename":"a.txt","storagePath":"p"}]}""",
            """{"id":"m1","ingestionSourceId":"s1","raw":{"type":"Buffer","data":[65]},"attachments":[{"id":"a1","filename":"a.txt","storagePath":" "}]}""",
        )
        for (payload in corruptCases) {
            val thrown = assertThrows(Exception::class.java) {
                DetailStreamDecoder(identity).decode(
                    Buffer().writeUtf8(payload),
                    Buffer(),
                    ContentLimits(1024, 8192),
                )
            }
            when (thrown) {
                is AppFailureException -> assertEquals(AppFailure.CorruptContent, thrown.failure)
                is InvalidBufferException -> Unit // Truncated raw object is also rejected cleanly.
                else -> throw AssertionError("Expected CorruptContent or InvalidBufferException, got $thrown")
            }
        }
    }

    @Test
    fun supportsDataBeforeTypeAndArbitraryTopLevelFieldOrder() {
        val payload = """
            {
              "raw": {
                "data": [72, 101, 108, 108, 111],
                "type": "Buffer"
              },
              "attachments": [
                {
                  "storagePath": "att/2026/a1.pdf",
                  "sizeBytes": 1234,
                  "mimeType": "application/pdf",
                  "filename": "report.pdf",
                  "id": "att-1"
                }
              ],
              "hasAttachments": true,
              "storagePath": "2026/12/m1.eml",
              "sizeBytes": 5,
              "archivedAt": "2026-12-08T10:16:00Z",
              "sentAt": "2026-12-08T10:15:30Z",
              "recipients": [{"name": "Reader", "email": "reader@example.test"}],
              "senderName": "Sender",
              "senderEmail": "sender@example.test",
              "subject": "Arbitrary Order",
              "thread": [{"id": "t1", "subject": "ignored"}],
              "ingestionSource": {"id": "s1", "name": "Inbox"},
              "ingestionSourceId": "s1",
              "id": "m1"
            }
        """.trimIndent()
        val sink = Buffer()
        val decoded = DetailStreamDecoder(identity).decode(
            Buffer().writeUtf8(payload),
            sink,
            ContentLimits(mimeBytes = 5, responseBytes = 8192),
        )
        assertEquals("Hello", sink.readUtf8())
        assertEquals(5L, decoded.mimeBytes)
        assertEquals(MailKey(identity, "m1"), decoded.summary.key)
        assertEquals("s1", decoded.summary.sourceId)
        assertEquals("Arbitrary Order", decoded.summary.subject)
        assertEquals("sender@example.test", decoded.summary.senderAddress)
        assertEquals("Sender", decoded.summary.senderName)
        assertEquals(listOf("reader@example.test"), decoded.summary.recipients)
        assertEquals(Instant.parse("2026-12-08T10:15:30Z"), decoded.summary.sentAt)
        assertEquals(Instant.parse("2026-12-08T10:16:00Z"), decoded.summary.archivedAt)
        assertEquals(5L, decoded.summary.sizeBytes)
        assertEquals("2026/12/m1.eml", decoded.summary.storagePath)
        assertEquals(AttachmentPresence.YES, decoded.summary.attachments)
        assertEquals(MetadataCompleteness.DETAIL, decoded.summary.completeness)
        assertEquals(
            listOf(
                RemoteAttachment(
                    id = "att-1",
                    filename = "report.pdf",
                    mimeType = "application/pdf",
                    sizeBytes = 1234L,
                    storagePath = "att/2026/a1.pdf",
                ),
            ),
            decoded.attachments,
        )

        // data before invalid type must fail even though data bytes were valid.
        val badTypeAfterData = """{"id":"m1","ingestionSourceId":"s1","raw":{"data":[65,66],"type":"NotBuffer"}}"""
        assertThrows(InvalidBufferException::class.java) {
            DetailStreamDecoder(identity).decode(
                Buffer().writeUtf8(badTypeAfterData),
                Buffer(),
                ContentLimits(1024, 4096),
            )
        }
    }

    @Test
    fun enforcesExactMimeAndResponseLimitsRegardlessOfDeclaredSizeBytes() {
        // Exact MIME limit succeeds; limit + 1 fails and never writes the overflowing byte.
        val exactMimeJson = """{"id":"m1","ingestionSourceId":"s1","sizeBytes":1,"raw":{"type":"Buffer","data":[1,2,3,4,5]}}"""
        val exactSink = Buffer()
        val exact = DetailStreamDecoder(identity).decode(
            Buffer().writeUtf8(exactMimeJson),
            exactSink,
            ContentLimits(mimeBytes = 5, responseBytes = exactMimeJson.toByteArray().size.toLong()),
        )
        assertEquals(5L, exact.mimeBytes)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5), exactSink.readByteArray())

        // Response limit + 1 fails.
        val overResponseError = assertThrows(AppFailureException::class.java) {
            DetailStreamDecoder(identity).decode(
                Buffer().writeUtf8("$exactMimeJson "),
                Buffer(),
                ContentLimits(mimeBytes = 5, responseBytes = exactMimeJson.toByteArray().size.toLong()),
            )
        }
        assertEquals(AppFailure.Limit, overResponseError.failure)

        // Declared sizeBytes = 1 is ignored when actual streamed MIME has 6 bytes vs limit 5.
        val overMimeJson = """{"id":"m1","ingestionSourceId":"s1","sizeBytes":1,"raw":{"type":"Buffer","data":[1,2,3,4,5,6]}}"""
        val overMimeSink = Buffer()
        val overMimeError = assertThrows(AppFailureException::class.java) {
            DetailStreamDecoder(identity).decode(
                Buffer().writeUtf8(overMimeJson),
                overMimeSink,
                ContentLimits(mimeBytes = 5, responseBytes = 4096),
            )
        }
        assertEquals(AppFailure.Limit, overMimeError.failure)
        assertEquals(0L, overMimeSink.size)

        // Zero MIME limit allows empty buffer and rejects 1 byte.
        val emptyMime = """{"id":"m1","ingestionSourceId":"s1","raw":{"type":"Buffer","data":[]}}"""
        assertEquals(
            0L,
            DetailStreamDecoder(identity).decode(Buffer().writeUtf8(emptyMime), Buffer(), ContentLimits(0, 1024)).mimeBytes,
        )
        val oneByteError = assertThrows(AppFailureException::class.java) {
            DetailStreamDecoder(identity).decode(
                Buffer().writeUtf8("""{"id":"m1","ingestionSourceId":"s1","raw":{"type":"Buffer","data":[0]}}"""),
                Buffer(),
                ContentLimits(0, 1024),
            )
        }
        assertEquals(AppFailure.Limit, oneByteError.failure)
    }

    @Test
    fun boundsMetadataStringsNestingDepthAttachmentsAndHugeNumberTokens() {
        val exactString = "a".repeat(64 * KIB.toInt())
        val validStringPayload = """{"id":"m1","ingestionSourceId":"s1","subject":"$exactString","raw":{"type":"Buffer","data":[65]}}"""
        assertEquals(
            exactString,
            DetailStreamDecoder(identity).decode(
                Buffer().writeUtf8(validStringPayload),
                Buffer(),
                ContentLimits(16, 256 * KIB),
            ).summary.subject,
        )

        val overStringPayload = """{"id":"m1","ingestionSourceId":"s1","subject":"${exactString}b","raw":{"type":"Buffer","data":[65]}}"""
        val stringError = assertThrows(AppFailureException::class.java) {
            DetailStreamDecoder(identity).decode(
                Buffer().writeUtf8(overStringPayload),
                Buffer(),
                ContentLimits(16, 256 * KIB),
            )
        }
        assertEquals(AppFailure.Limit, stringError.failure)

        // Nesting depth 32 allowed, 33 rejected.
        val depth32 = """{"id":"m1","ingestionSourceId":"s1","raw":{"type":"Buffer","data":[65]},"extra":${"[".repeat(31)}0${"]".repeat(31)}}"""
        assertEquals(
            1L,
            DetailStreamDecoder(identity).decode(Buffer().writeUtf8(depth32), Buffer(), ContentLimits(16, 4096)).mimeBytes,
        )
        val depth33 = """{"id":"m1","ingestionSourceId":"s1","raw":{"type":"Buffer","data":[65]},"extra":${"[".repeat(32)}0${"]".repeat(32)}}"""
        assertEquals(
            AppFailure.Limit,
            assertThrows(AppFailureException::class.java) {
                DetailStreamDecoder(identity).decode(Buffer().writeUtf8(depth33), Buffer(), ContentLimits(16, 4096))
            }.failure,
        )

        // Attachment count 512 allowed, 513 rejected.
        fun attachmentsJson(count: Int): String = buildString {
            append("""{"id":"m1","ingestionSourceId":"s1","raw":{"type":"Buffer","data":[65]},"attachments":[""")
            for (i in 0 until count) {
                if (i > 0) append(',')
                append("""{"id":"a$i","filename":"f$i.bin","storagePath":"p/$i"}""")
            }
            append("]}")
        }
        assertEquals(
            512,
            DetailStreamDecoder(identity).decode(
                Buffer().writeUtf8(attachmentsJson(512)),
                Buffer(),
                ContentLimits(16, 2 * MIB),
            ).attachments.size,
        )
        assertEquals(
            AppFailure.Limit,
            assertThrows(AppFailureException::class.java) {
                DetailStreamDecoder(identity).decode(
                    Buffer().writeUtf8(attachmentsJson(513)),
                    Buffer(),
                    ContentLimits(16, 2 * MIB),
                )
            }.failure,
        )

        // Giant unquoted number token in raw.data is rejected before materialization.
        val hugeNumberToken = """{"id":"m1","ingestionSourceId":"s1","raw":{"type":"Buffer","data":[1${"0".repeat(10_000)}]}}"""
        assertEquals(
            AppFailure.Limit,
            assertThrows(AppFailureException::class.java) {
                DetailStreamDecoder(identity).decode(
                    Buffer().writeUtf8(hugeNumberToken),
                    Buffer(),
                    ContentLimits(16, 64 * KIB),
                )
            }.failure,
        )
    }

    @Test
    fun streamsFiveMiBBufferInBoundedMemoryWithoutMaterializingArray() {
        val fiveMiB = 5L * MIB
        val streamingInput = StreamingBufferJsonSource(fiveMiB).buffer()
        val verifyingSink = PatternVerifyingSink()

        val decoded = DetailStreamDecoder(identity).decode(
            streamingInput,
            verifyingSink,
            ContentLimits(mimeBytes = fiveMiB, responseBytes = detailResponseLimit(fiveMiB)),
        )
        assertEquals(fiveMiB, decoded.mimeBytes)
        assertEquals(fiveMiB, verifyingSink.bytesVerified)
        assertEquals("m-stream", decoded.summary.key.id)

        // 5 MiB + 1 byte must abort immediately at the MIME ceiling.
        val overSink = PatternVerifyingSink()
        val overError = assertThrows(AppFailureException::class.java) {
            DetailStreamDecoder(identity).decode(
                StreamingBufferJsonSource(fiveMiB + 1L).buffer(),
                overSink,
                ContentLimits(mimeBytes = fiveMiB, responseBytes = detailResponseLimit(fiveMiB)),
            )
        }
        assertEquals(AppFailure.Limit, overError.failure)
        assertFalse(overSink.bytesVerified > fiveMiB)
    }

    /**
     * Generates a valid OpenArchiver detail JSON payload containing [totalBytes] items in
     * `raw.data` on the fly with O(1) memory, avoiding large String/List allocations in tests.
     */
    private class StreamingBufferJsonSource(private val totalBytes: Long) : Source {
        private val prefix = """{"id":"m-stream","ingestionSourceId":"s1","raw":{"type":"Buffer","data":[""".toByteArray()
        private val suffix = """]}}""".toByteArray()
        private var stage = 0 // 0 = prefix, 1 = items, 2 = suffix, 3 = eof
        private var prefixPos = 0
        private var itemIndex = 0L
        private var suffixPos = 0
        private val pending = Buffer()

        override fun read(sink: Buffer, byteCount: Long): Long {
            if (byteCount == 0L) return 0L
            while (pending.size < byteCount && stage < 3) {
                when (stage) {
                    0 -> {
                        val rem = prefix.size - prefixPos
                        if (rem > 0) {
                            pending.write(prefix, prefixPos, rem)
                            prefixPos = prefix.size
                        }
                        stage = 1
                    }
                    1 -> {
                        if (itemIndex >= totalBytes) {
                            stage = 2
                        } else {
                            val batchEnd = minOf(totalBytes, itemIndex + 4096L)
                            val sb = StringBuilder(16384)
                            while (itemIndex < batchEnd) {
                                if (itemIndex > 0L) sb.append(',')
                                sb.append((itemIndex and 0xFFL).toInt())
                                itemIndex++
                            }
                            pending.writeUtf8(sb.toString())
                        }
                    }
                    2 -> {
                        val rem = suffix.size - suffixPos
                        if (rem > 0) {
                            pending.write(suffix, suffixPos, rem)
                            suffixPos = suffix.size
                        }
                        stage = 3
                    }
                }
            }
            if (pending.size == 0L) return -1L
            val toEmit = minOf(byteCount, pending.size)
            sink.write(pending, toEmit)
            return toEmit
        }

        override fun timeout(): Timeout = Timeout.NONE
        override fun close() = Unit
    }

    private class PatternVerifyingSink : Sink {
        var bytesVerified: Long = 0L
            private set
        private val scratch = ByteArray(8192)

        override fun write(source: Buffer, byteCount: Long) {
            var remaining = byteCount
            while (remaining > 0L) {
                val chunk = minOf(remaining, scratch.size.toLong()).toInt()
                val read = source.read(scratch, 0, chunk)
                if (read <= 0) break
                for (i in 0 until read) {
                    val expected = (bytesVerified and 0xFFL).toByte()
                    if (scratch[i] != expected) {
                        throw AssertionError("Byte mismatch at offset $bytesVerified")
                    }
                    bytesVerified++
                }
                remaining -= read
            }
        }

        override fun flush() = Unit
        override fun timeout(): Timeout = Timeout.NONE
        override fun close() = Unit
    }
}
