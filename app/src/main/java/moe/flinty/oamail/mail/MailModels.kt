package moe.flinty.oamail.mail

import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import moe.flinty.oamail.core.AttachmentPresence
import moe.flinty.oamail.core.MailKey

data class SourceSummary(
    val id: String,
    val name: String,
)

enum class MetadataCompleteness {
    SEARCH,
    LIST,
    DETAIL,
}

data class MailSummary(
    val key: MailKey,
    val sourceId: String,
    val subject: String?,
    val senderAddress: String?,
    val senderName: String?,
    val recipients: List<String>,
    val sentAt: Instant?,
    val archivedAt: Instant?,
    val sizeBytes: Long?,
    val storagePath: String?,
    val attachments: AttachmentPresence,
    val completeness: MetadataCompleteness,
)

data class ArchivePage(
    val items: List<MailSummary>,
    val total: Long,
    val page: Int,
    val limit: Int,
)

data class SearchPage(
    val items: List<MailSummary>,
    val estimatedTotal: Long,
    val page: Int,
    val limit: Int,
)

private val STRICT_ISO_OFFSET_DATE_TIME: DateTimeFormatter =
    DateTimeFormatter.ISO_OFFSET_DATE_TIME.withResolverStyle(ResolverStyle.STRICT)

fun parseServerInstant(value: String?): Instant? = value?.let { raw ->
    if (raw.isEmpty()) return null
    runCatching {
        OffsetDateTime.parse(raw, STRICT_ISO_OFFSET_DATE_TIME).toInstant()
    }.getOrNull()
}

fun mergeMetadata(old: MailSummary, new: MailSummary): MailSummary {
    require(old.key == new.key) { "Cannot merge metadata for different mail keys" }
    if (new.completeness.ordinal >= old.completeness.ordinal) return new
    return old.copy(
        subject = new.subject ?: old.subject,
        senderAddress = new.senderAddress ?: old.senderAddress,
        senderName = new.senderName ?: old.senderName,
    )
}
