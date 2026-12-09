package moe.flinty.oamail.mail

import java.time.LocalDate
import java.util.Locale
import moe.flinty.oamail.connection.normalizeApiBase
import moe.flinty.oamail.state.normalizeSenderAddress
import okhttp3.HttpUrl

enum class SearchSort {
    RELEVANCE,
    DATE_DESC,
    DATE_ASC,
}

data class SearchQuery(
    val keywords: String = "",
    val sources: Set<String> = emptySet(),
    val mailboxes: Set<String> = emptySet(),
    val from: Set<String> = emptySet(),
    val dateFrom: LocalDate? = null,
    val dateTo: LocalDate? = null,
    val hasAttachments: Boolean? = null,
    val sort: SearchSort = SearchSort.DATE_DESC,
    val page: Int = 1,
    val limit: Int = 50,
)

private const val MAX_SEARCH_LIMIT = 100
private val UUID_REGEX =
    Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

fun SearchQuery.hasRealCriteria(): Boolean =
    keywords.isNotBlank() ||
        sources.isNotEmpty() ||
        mailboxes.isNotEmpty() ||
        from.isNotEmpty() ||
        dateFrom != null ||
        dateTo != null ||
        hasAttachments != null

fun SearchQuery.toUrl(base: HttpUrl): HttpUrl {
    val normalizedBase = normalizeApiBase(base.toString())
    require(normalizedBase == base) { "API base URL must already be normalized" }
    require(hasRealCriteria()) { "Search requires keywords or at least one filter" }
    require(page >= 1) { "Search page must be at least 1" }
    require(limit in 1..MAX_SEARCH_LIMIT) { "Search limit must be in 1..$MAX_SEARCH_LIMIT" }
    if (dateFrom != null && dateTo != null) {
        require(!dateFrom.isAfter(dateTo)) { "dateFrom must not be after dateTo" }
    }

    val validatedSources = sources.map { sourceId ->
        val trimmed = sourceId.trim()
        require(UUID_REGEX.matches(trimmed)) { "Invalid source UUID" }
        trimmed
    }
    val validatedMailboxes = mailboxes.map { normalizeSenderAddress(it.trim()) }
    val validatedFrom = from.map { normalizeSenderAddress(it.trim()) }
    val trimmedKeywords = keywords.trim()

    return base.newBuilder().apply {
        addPathSegment("search")
        if (trimmedKeywords.isNotEmpty()) {
            addQueryParameter("keywords", trimmedKeywords)
        }
        if (validatedSources.isNotEmpty()) {
            addQueryParameter("sources", validatedSources.joinToString(","))
        }
        if (validatedMailboxes.isNotEmpty()) {
            addQueryParameter("mailboxes", validatedMailboxes.joinToString(","))
        }
        if (validatedFrom.isNotEmpty()) {
            addQueryParameter("from", validatedFrom.joinToString(","))
        }
        dateFrom?.let { addQueryParameter("dateFrom", it.toString()) }
        dateTo?.let { addQueryParameter("dateTo", it.toString()) }
        hasAttachments?.let { addQueryParameter("hasAttachments", it.toString()) }
        addQueryParameter(
            "sort",
            when (sort) {
                SearchSort.RELEVANCE -> "relevance"
                SearchSort.DATE_DESC -> "date_desc"
                SearchSort.DATE_ASC -> "date_asc"
            },
        )
        addQueryParameter("page", page.toString())
        addQueryParameter("limit", limit.toString())
    }.build()
}

fun foldSearchText(value: String): String = value.lowercase(Locale.ROOT)
