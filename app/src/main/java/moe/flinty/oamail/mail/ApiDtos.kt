package moe.flinty.oamail.mail

import java.time.Instant
import moe.flinty.oamail.core.AttachmentPresence
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.MailKey

data class ProfileDto(
    val id: String,
)

data class SourceDto(
    val id: String,
    val name: String,
    val provider: String? = null,
    val status: String? = null,
    val mergedIntoId: String? = null,
    val lastSyncStartedAt: String? = null,
    val lastSyncFinishedAt: String? = null,
) {
    fun toSummary(): SourceSummary = SourceSummary(
        id = id,
        name = name,
        provider = provider?.takeIf(String::isNotBlank),
        status = status?.takeIf(String::isNotBlank),
        mergedIntoId = mergedIntoId?.takeIf(String::isNotBlank),
        lastSyncStartedAt = lastSyncStartedAt?.takeIf(String::isNotBlank),
        lastSyncFinishedAt = lastSyncFinishedAt?.takeIf(String::isNotBlank),
    )
}

data class RecipientDto(
    val email: String?,
    val name: String?,
)

data class ArchivedEmailListItemDto(
    val id: String,
    val ingestionSourceId: String,
    val subject: String?,
    val senderEmail: String?,
    val senderName: String?,
    val recipients: List<RecipientDto>,
    val sentAt: String?,
    val archivedAt: String?,
    val sizeBytes: Long?,
    val storagePath: String?,
    val hasAttachments: Boolean?,
) {
    fun toSummary(identity: IdentityKey): MailSummary = MailSummary(
        key = MailKey(identity, id),
        sourceId = ingestionSourceId,
        subject = subject,
        senderAddress = senderEmail,
        senderName = senderName,
        recipients = recipients.mapNotNull { it.email?.takeIf(String::isNotBlank) },
        sentAt = parseServerInstant(sentAt),
        archivedAt = parseServerInstant(archivedAt),
        sizeBytes = sizeBytes,
        storagePath = storagePath?.takeIf(String::isNotBlank),
        attachments = hasAttachments.toAttachmentPresence(),
        completeness = MetadataCompleteness.LIST,
    )
}

data class ArchivePageDto(
    val items: List<ArchivedEmailListItemDto>,
    val total: Long,
    val page: Int,
    val limit: Int,
) {
    fun toArchivePage(identity: IdentityKey): ArchivePage = ArchivePage(
        items = items.map { it.toSummary(identity) },
        total = total,
        page = page,
        limit = limit,
    )
}

data class SearchHitDto(
    val id: String,
    val ingestionSourceId: String,
    val userEmail: String?,
    val from: String?,
    val fromName: String?,
    val to: List<String>,
    val cc: List<String>,
    val bcc: List<String>,
    val subject: String?,
    val timestamp: Long?,
    val hasAttachments: Boolean?,
) {
    fun toSummary(identity: IdentityKey): MailSummary = MailSummary(
        key = MailKey(identity, id),
        sourceId = ingestionSourceId,
        subject = subject,
        senderAddress = from,
        senderName = fromName,
        recipients = buildList(to.size + cc.size + bcc.size) {
            to.filterTo(this, String::isNotBlank)
            cc.filterTo(this, String::isNotBlank)
            bcc.filterTo(this, String::isNotBlank)
        },
        sentAt = timestamp?.let { millis -> runCatching { Instant.ofEpochMilli(millis) }.getOrNull() },
        archivedAt = null,
        sizeBytes = null,
        storagePath = null,
        attachments = hasAttachments.toAttachmentPresence(),
        completeness = MetadataCompleteness.SEARCH,
    )
}

data class SearchPageDto(
    val hits: List<SearchHitDto>,
    val total: Long,
    val page: Int,
    val limit: Int,
    val totalPages: Long,
    val processingTimeMs: Double,
) {
    fun toSearchPage(identity: IdentityKey): SearchPage = SearchPage(
        items = hits.map { it.toSummary(identity) },
        estimatedTotal = total,
        page = page,
        limit = limit,
    )
}

data class FacetsDto(
    val values: List<String>,
)

internal fun Boolean?.toAttachmentPresence(): AttachmentPresence = when (this) {
    true -> AttachmentPresence.YES
    false -> AttachmentPresence.NO
    null -> AttachmentPresence.UNKNOWN
}
