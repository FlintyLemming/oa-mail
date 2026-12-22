package moe.flinty.oamail.mail

import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AttachmentPresence
import moe.flinty.oamail.core.MailKey

data class SourceSummary(
    val id: String,
    val name: String,
    val provider: String? = null,
    val status: String? = null,
    val mergedIntoId: String? = null,
    val lastSyncStartedAt: String? = null,
    val lastSyncFinishedAt: String? = null,
)

enum class RemotePullPhase {
    LOADING_SOURCES,
    TRIGGERING_SOURCES,
    WAITING_REMOTE_SYNC,
    REFRESHING_MAILS,
}

data class RemotePullProgress(
    val phase: RemotePullPhase,
    val targetCount: Int = 0,
    val triggeredCount: Int = 0,
    val completedCount: Int = 0,
)

enum class RemotePullStatus {
    COMPLETED,
    COMPLETED_PARTIAL,
    TIMED_OUT_REFRESHED,
    NO_ELIGIBLE_SOURCES,
    PERMISSION_DENIED,
    RATE_LIMITED,
    AUTH_REQUIRED,
    OFFLINE,
    FAILED,
}

data class RemotePullResult(
    val status: RemotePullStatus,
    val triggeredCount: Int = 0,
    val alreadySyncingCount: Int = 0,
    val completedCount: Int = 0,
    val failedTriggerCount: Int = 0,
    val skippedCount: Int = 0,
    val localRefreshSucceeded: Boolean = false,
    val localPartialSources: Int = 0,
    val failure: AppFailure? = null,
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
