package moe.flinty.oamail.mail

import androidx.sqlite.db.SimpleSQLiteQuery
import java.time.ZoneOffset
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.flinty.oamail.cache.CacheBodyState
import moe.flinty.oamail.cache.MailCacheDatabase
import moe.flinty.oamail.core.AttachmentPresence
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.state.normalizeSenderAddress

/**
 * Local cache-scoped search over the active identity's encrypted [MailCacheDatabase].
 *
 * Uses parameterized SQLite `instr(searchFolded, ?)` for literal Chinese substring and
 * Locale.ROOT case-folded Latin matching without FTS English tokenization or LIKE wildcard
 * injection. Unknown fields (`sentAtMillis IS NULL` or `attachmentPresence == UNKNOWN`)
 * never pretend to match date or attachment filters.
 */
class LocalSearch(
    private val identity: IdentityKey,
) {
    suspend fun search(
        database: MailCacheDatabase,
        query: SearchQuery,
        cachedOnly: Boolean = false,
    ): SearchPage {
        require(query.hasRealCriteria()) { "Search requires keywords or at least one filter" }
        require(query.page >= 1) { "Search page must be at least 1" }
        require(query.limit in 1..MAX_LOCAL_LIMIT) { "Search limit must be in 1..$MAX_LOCAL_LIMIT" }
        if (query.dateFrom != null && query.dateTo != null) {
            require(!query.dateFrom.isAfter(query.dateTo)) { "dateFrom must not be after dateTo" }
        }

        val whereClauses = ArrayList<String>()
        val args = ArrayList<Any>()

        val foldedKeyword = foldSearchText(query.keywords.trim())
        if (foldedKeyword.isNotEmpty()) {
            whereClauses += "instr(m.searchFolded, ?) > 0"
            args += foldedKeyword
        }

        if (query.sources.isNotEmpty()) {
            val cleanedSources = query.sources.map { id ->
                id.trim().also { require(it.isNotEmpty()) { "Source ID must not be blank" } }
            }.sorted()
            val placeholders = cleanedSources.joinToString(",") { "?" }
            whereClauses += "(m.sourceId IN ($placeholders) OR EXISTS (" +
                "SELECT 1 FROM mail_source ms WHERE ms.mailId = m.id AND ms.sourceId IN ($placeholders)))"
            args.addAll(cleanedSources)
            args.addAll(cleanedSources)
        }

        if (query.from.isNotEmpty()) {
            val foldedFrom = query.from.map { foldSearchText(normalizeSenderAddress(it.trim())) }.sorted()
            val placeholders = foldedFrom.joinToString(",") { "?" }
            whereClauses += "(m.senderAddress IS NOT NULL AND LOWER(m.senderAddress) IN ($placeholders))"
            args.addAll(foldedFrom)
        }

        if (query.mailboxes.isNotEmpty()) {
            val foldedMailboxes = query.mailboxes.map { foldSearchText(normalizeSenderAddress(it.trim())) }.sorted()
            val orParts = foldedMailboxes.joinToString(" OR ") {
                "(LOWER(m.senderAddress) = ? OR instr(LOWER(m.recipientsJson), ?) > 0)"
            }
            whereClauses += "($orParts)"
            for (addr in foldedMailboxes) {
                args += addr
                args += "\"$addr\""
            }
        }

        query.dateFrom?.let { startDate ->
            val startUtcMillis = startDate.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
            whereClauses += "(m.sentAtMillis IS NOT NULL AND m.sentAtMillis >= ?)"
            args += startUtcMillis
        }

        query.dateTo?.let { endDate ->
            val nextDayUtcMillis = runCatching {
                endDate.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
            }.getOrElse { Long.MAX_VALUE }
            whereClauses += "(m.sentAtMillis IS NOT NULL AND m.sentAtMillis < ?)"
            args += nextDayUtcMillis
        }

        query.hasAttachments?.let { expected ->
            // UNKNOWN must never match either true or false.
            val target = if (expected) AttachmentPresence.YES.name else AttachmentPresence.NO.name
            whereClauses += "m.attachmentPresence = ?"
            args += target
        }

        if (cachedOnly) {
            whereClauses += "m.bodyState = ?"
            args += CacheBodyState.READY.name
        }

        val whereSql = if (whereClauses.isEmpty()) "" else " WHERE " + whereClauses.joinToString(" AND ")
        // Local RELEVANCE does not fabricate server relevance scores; it orders newest-first.
        val orderSql = when (query.sort) {
            SearchSort.DATE_ASC ->
                " ORDER BY CASE WHEN m.sentAtMillis IS NULL THEN 1 ELSE 0 END ASC, m.sentAtMillis ASC, m.id ASC"
            SearchSort.DATE_DESC, SearchSort.RELEVANCE ->
                " ORDER BY CASE WHEN m.sentAtMillis IS NULL THEN 1 ELSE 0 END ASC, m.sentAtMillis DESC, m.id ASC"
        }

        val countSql = "SELECT COUNT(*) FROM mail m$whereSql"
        val offset = (query.page - 1L) * query.limit.toLong()
        val selectSql = "SELECT $MAIL_SUMMARY_PROJECTION FROM mail m$whereSql$orderSql LIMIT ? OFFSET ?"
        val selectArgs = ArrayList<Any>(args.size + 2).apply {
            addAll(args)
            add(query.limit.toLong())
            add(offset)
        }

        return withContext(Dispatchers.IO) {
            val dao = database.mailDao()
            val total = dao.countRaw(SimpleSQLiteQuery(countSql, args.toTypedArray()))
            val items = dao.searchRaw(SimpleSQLiteQuery(selectSql, selectArgs.toTypedArray()))
                .map { it.toMailSummary(identity) }
            SearchPage(
                items = items,
                estimatedTotal = total,
                page = query.page,
                limit = query.limit,
            )
        }
    }

    suspend fun listCached(
        database: MailCacheDatabase,
        query: ListQuery,
        limit: Int,
        offset: Int,
    ): List<MailSummary> = listCachedInternal(
        database = database,
        query = query,
        limit = limit,
        offset = offset,
        readyOnly = true,
    )

    suspend fun listAllCached(
        database: MailCacheDatabase,
        query: ListQuery,
        limit: Int,
        offset: Int,
    ): List<MailSummary> = listCachedInternal(
        database = database,
        query = query,
        limit = limit,
        offset = offset,
        readyOnly = false,
    )

    suspend fun lastSyncedAtMillis(database: MailCacheDatabase): Long? =
        withContext(Dispatchers.IO) {
            database.sourceDao().maxUpdatedAtMillis()
        }

    private suspend fun listCachedInternal(
        database: MailCacheDatabase,
        query: ListQuery,
        limit: Int,
        offset: Int,
        readyOnly: Boolean,
    ): List<MailSummary> {
        require(limit >= 0) { "limit must be non-negative" }
        require(offset >= 0) { "offset must be non-negative" }
        if (limit == 0) return emptyList()

        val whereClauses = ArrayList<String>()
        val args = ArrayList<Any>()
        if (readyOnly) {
            whereClauses += "m.bodyState = ?"
            args += CacheBodyState.READY.name
        }

        if (query.sourceIds.isNotEmpty()) {
            val sortedSources = query.sourceIds.map { it.trim() }.sorted()
            val placeholders = sortedSources.joinToString(",") { "?" }
            whereClauses += "(m.sourceId IN ($placeholders) OR EXISTS (" +
                "SELECT 1 FROM mail_source ms WHERE ms.mailId = m.id AND ms.sourceId IN ($placeholders)))"
            args.addAll(sortedSources)
            args.addAll(sortedSources)
        }

        if (!query.mailbox.isNullOrBlank()) {
            val foldedMailbox = foldSearchText(normalizeSenderAddress(query.mailbox.trim()))
            whereClauses += "(LOWER(m.senderAddress) = ? OR instr(LOWER(m.recipientsJson), ?) > 0)"
            args += foldedMailbox
            args += "\"$foldedMailbox\""
        }

        val whereSql = if (whereClauses.isEmpty()) "" else " WHERE " + whereClauses.joinToString(" AND ")
        val sql = "SELECT $MAIL_SUMMARY_PROJECTION FROM mail m$whereSql " +
            "ORDER BY CASE WHEN m.sentAtMillis IS NULL THEN 1 ELSE 0 END ASC, m.sentAtMillis DESC, m.id ASC " +
            "LIMIT ? OFFSET ?"
        args += limit.toLong()
        args += offset.toLong()

        return withContext(Dispatchers.IO) {
            database.mailDao()
                .searchRaw(SimpleSQLiteQuery(sql, args.toTypedArray()))
                .map { it.toMailSummary(identity) }
        }
    }

    private companion object {
        const val MAX_LOCAL_LIMIT = 100
        const val MAIL_SUMMARY_PROJECTION =
            "m.id, m.sourceId, m.sentAtMillis, m.archivedAtMillis, m.subject, " +
                "m.senderAddress, m.senderName, m.recipientsJson, m.attachmentPresence, " +
                "m.sizeBytes, m.storagePath, m.completeness, m.bodyState, " +
                "'' AS searchText, '' AS searchFolded, " +
                "m.lastAccessMillis, m.openedByUser, m.prefetchedAtMillis"
    }
}
