package moe.flinty.oamail.mail

import java.time.Instant

data class ListQuery(
    val sourceIds: Set<String> = emptySet(),
    val mailbox: String? = null,
    val cachedOnly: Boolean = false,
)

data class MailWindow(
    val items: List<MailSummary>,
    val failedSources: Set<String>,
    val endReached: Boolean,
    val orderingComplete: Boolean,
)

val newestFirst: Comparator<MailSummary> =
    compareByDescending<MailSummary> { it.sentAt ?: Instant.MIN }
        .thenBy { it.key.id }
