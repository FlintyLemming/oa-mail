package moe.flinty.oamail.mail

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.flinty.oamail.cache.DefaultCacheManager
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.SessionStamp

enum class SearchScope {
    ONLINE,
    LOCAL_CACHE,
}

data class SearchResult(
    val page: SearchPage,
    val scope: SearchScope,
)

interface SearchRepository {
    suspend fun search(query: SearchQuery, scope: SearchScope): SearchResult
    suspend fun facets(field: String, query: String): List<String>
}

class DefaultSearchRepository(
    private val api: OpenArchiverApi,
    private val currentStamp: () -> SessionStamp,
    private val enrichFromCache: suspend (SessionStamp, List<MailSummary>) -> List<MailSummary>,
    private val persistHits: suspend (SessionStamp, List<MailSummary>) -> Unit,
    private val searchLocal: suspend (SessionStamp, SearchQuery) -> SearchPage,
) : SearchRepository {
    constructor(
        api: OpenArchiverApi,
        currentStamp: () -> SessionStamp,
        cacheManagerFor: suspend (IdentityKey) -> DefaultCacheManager,
        clockMillis: () -> Long = System::currentTimeMillis,
    ) : this(
        api = api,
        currentStamp = currentStamp,
        enrichFromCache = { stamp, hits ->
            if (hits.isEmpty()) {
                hits
            } else {
                val manager = cacheManagerFor(stamp.identity)
                val cachedById = manager.readExistingCache(stamp) { db ->
                    withContext(Dispatchers.IO) {
                        val ids = hits.map { it.key.id }.distinct()
                        val map = HashMap<String, MailSummary>(ids.size)
                        for (chunk in ids.chunked(50)) {
                            db.mailDao().findByIds(chunk).forEach { entity ->
                                map[entity.id] = entity.toMailSummary(stamp.identity)
                            }
                        }
                        map
                    }
                }.orEmpty()
                hits.map { hit ->
                    val existing = cachedById[hit.key.id]
                    if (existing != null) mergeMetadata(existing, hit) else hit
                }
            }
        },
        persistHits = { stamp, hits ->
            val manager = cacheManagerFor(stamp.identity)
            persistMailSummariesBestEffort(manager, stamp, queriedSourceId = null, items = hits, nowMillis = clockMillis())
        },
        searchLocal = { stamp, query ->
            val manager = cacheManagerFor(stamp.identity)
            manager.readExistingCache(stamp) { db ->
                LocalSearch(stamp.identity).search(db, query, cachedOnly = false)
            } ?: SearchPage(
                items = emptyList(),
                estimatedTotal = 0L,
                page = query.page,
                limit = query.limit,
            )
        },
    )

    override suspend fun search(query: SearchQuery, scope: SearchScope): SearchResult {
        require(query.hasRealCriteria()) { "Search requires keywords or at least one filter" }
        val stamp = currentStamp()
        return when (scope) {
            SearchScope.ONLINE -> {
                // Never swallow online errors to silently return LOCAL_CACHE labeled as ONLINE.
                val remote = api.search(stamp, query)
                val enriched = enrichFromCache(stamp, remote.items)
                persistHits(stamp, remote.items)
                SearchResult(
                    page = remote.copy(items = enriched),
                    scope = SearchScope.ONLINE,
                )
            }
            SearchScope.LOCAL_CACHE -> {
                val local = searchLocal(stamp, query)
                SearchResult(
                    page = local,
                    scope = SearchScope.LOCAL_CACHE,
                )
            }
        }
    }

    override suspend fun facets(field: String, query: String): List<String> {
        val stamp = currentStamp()
        return api.facets(stamp, field, query)
    }
}
