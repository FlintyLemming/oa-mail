package moe.flinty.oamail.ui.mail

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import moe.flinty.oamail.R
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.ReadStatus
import moe.flinty.oamail.mail.MailSummary
import moe.flinty.oamail.mail.SearchQuery
import moe.flinty.oamail.mail.SearchRepository
import moe.flinty.oamail.mail.SearchScope
import moe.flinty.oamail.mail.SearchSort
import moe.flinty.oamail.mail.SourceSummary
import moe.flinty.oamail.mail.hasRealCriteria
import moe.flinty.oamail.state.ReadFacts
import moe.flinty.oamail.state.ReadStateStore
import moe.flinty.oamail.state.normalizeSenderAddress
import moe.flinty.oamail.ui.UiError
import moe.flinty.oamail.ui.toUiError

enum class SuggestionField(val facet: String) { MAILBOX("mailboxes"), FROM("from") }

/** Editable search form; dates are UTC calendar days exactly as the server filters them. */
data class SearchForm(
    val keywords: String = "",
    val sources: Set<String> = emptySet(),
    val mailbox: String = "",
    val from: String = "",
    val dateFrom: LocalDate? = null,
    val dateTo: LocalDate? = null,
    val hasAttachments: Boolean? = null,
    val sort: SearchSort = SearchSort.DATE_DESC,
)

data class SearchUiState(
    val query: SearchForm = SearchForm(),
    val scope: SearchScope = SearchScope.ONLINE,
    val results: List<MailSummary> = emptyList(),
    val estimatedTotal: Long = 0,
    val searched: Boolean = false,
    val endReached: Boolean = true,
    val suggestions: List<String> = emptyList(),
    val suggestionField: SuggestionField? = null,
    val loading: Boolean = false,
    val error: UiError? = null,
    /** Local validation problem of the form itself (shown next to the submit button). */
    val formError: Int? = null,
    /** Online search is not permitted for this token; browsing and local search remain usable. */
    val onlineDenied: Boolean = false,
    val sources: List<SourceSummary> = emptyList(),
    /** Increments after every explicit submit finishes (success or failure) so the screen can reveal the outcome. */
    val submissions: Int = 0,
)

class MailSearchViewModel(
    private val searchRepository: SearchRepository,
    private val readStateStore: ReadStateStore?,
    private val loadSources: suspend () -> List<SourceSummary>,
    initialForm: SearchForm = SearchForm(),
    private val sharedOnlineDenied: MutableStateFlow<Boolean>? = null,
) : ViewModel() {
    private val stateFlow = MutableStateFlow(
        SearchUiState(
            query = initialForm,
            onlineDenied = sharedOnlineDenied?.value == true,
        ),
    )
    val state: StateFlow<SearchUiState> = stateFlow.asStateFlow()

    private var searchJob: Job? = null
    private var suggestionJob: Job? = null
    private var lastQuery: SearchQuery? = null

    init {
        viewModelScope.launch {
            val sources = runCatching { loadSources() }.getOrDefault(emptyList())
            stateFlow.update { it.copy(sources = sources) }
        }
        if (sharedOnlineDenied != null) {
            viewModelScope.launch {
                sharedOnlineDenied.collect { denied ->
                    stateFlow.update { current ->
                        if (current.onlineDenied == denied) current else current.copy(onlineDenied = denied)
                    }
                }
            }
        }
    }

    fun update(form: SearchForm) {
        stateFlow.update { it.copy(query = form, formError = null) }
    }

    /** Explicit submit; never fires for an empty form or a sort-only form. */
    fun search() = submit(SearchScope.ONLINE)

    /** Explicit, labelled fallback to the on-device cache. */
    fun searchLocal() = submit(SearchScope.LOCAL_CACHE)

    fun loadMore() {
        val current = stateFlow.value
        val previous = lastQuery ?: return
        if (current.loading || current.endReached) return
        run(previous.copy(page = previous.page + 1), current.scope, append = true)
    }

    fun updateSuggestions(field: SuggestionField, text: String) {
        suggestionJob?.cancel()
        val trimmed = text.trim()
        if (trimmed.length < 2 || stateFlow.value.onlineDenied) {
            stateFlow.update { it.copy(suggestions = emptyList(), suggestionField = null) }
            return
        }
        suggestionJob = viewModelScope.launch {
            delay(SUGGESTION_DEBOUNCE_MILLIS)
            val suggestions = try {
                searchRepository.facets(field.facet, trimmed).take(8)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                emptyList()
            }
            stateFlow.update { it.copy(suggestions = suggestions, suggestionField = field) }
        }
    }

    fun clearSuggestions() {
        suggestionJob?.cancel()
        stateFlow.update { it.copy(suggestions = emptyList(), suggestionField = null) }
    }

    fun observeReadStatus(mail: MailSummary): Flow<ReadStatus> =
        readStateStore?.observe(mail.key, ReadFacts(mail.sentAt, mail.archivedAt)) ?: flowOf(ReadStatus.UNKNOWN)

    private fun submit(scope: SearchScope) {
        val query = when (val built = buildQuery(stateFlow.value.query)) {
            is BuiltQuery.Invalid -> {
                stateFlow.update { it.copy(formError = built.messageRes) }
                return
            }
            is BuiltQuery.Valid -> built.query
        }
        run(query, scope, append = false)
    }

    private fun run(query: SearchQuery, scope: SearchScope, append: Boolean) {
        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            stateFlow.update { it.copy(loading = true, error = null, formError = null) }
            try {
                val result = searchRepository.search(query, scope)
                lastQuery = query
                stateFlow.update { current ->
                    val merged = if (append && current.scope == result.scope) {
                        val seen = current.results.mapTo(HashSet()) { it.key.id }
                        current.results + result.page.items.filter { seen.add(it.key.id) }
                    } else {
                        result.page.items
                    }
                    current.copy(
                        scope = result.scope,
                        results = merged,
                        estimatedTotal = result.page.estimatedTotal,
                        searched = true,
                        endReached = result.page.items.size < query.limit,
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                // Keep whatever is already shown (and its scope label); never relabel local as online.
                val denied = scope == SearchScope.ONLINE &&
                    (failure as? AppFailureException)?.failure == AppFailure.CapabilityDenied
                if (denied) {
                    sharedOnlineDenied?.value = true
                }
                stateFlow.update {
                    it.copy(
                        error = if (denied) UiError(R.string.search_online_denied, AppFailure.CapabilityDenied) else failure.toUiError(),
                        onlineDenied = it.onlineDenied || denied,
                    )
                }
            } finally {
                stateFlow.update {
                    it.copy(loading = false, submissions = if (append) it.submissions else it.submissions + 1)
                }
            }
        }
    }

    private sealed interface BuiltQuery {
        data class Valid(val query: SearchQuery) : BuiltQuery
        data class Invalid(val messageRes: Int) : BuiltQuery
    }

    private fun buildQuery(form: SearchForm): BuiltQuery {
        val mailbox = form.mailbox.trim().takeIf { it.isNotEmpty() }?.let { raw ->
            runCatching { normalizeSenderAddress(raw) }.getOrNull() ?: return BuiltQuery.Invalid(R.string.search_invalid_mailbox)
        }
        val from = form.from.trim().takeIf { it.isNotEmpty() }?.let { raw ->
            runCatching { normalizeSenderAddress(raw) }.getOrNull() ?: return BuiltQuery.Invalid(R.string.search_invalid_from)
        }
        if (form.dateFrom != null && form.dateTo != null && form.dateFrom.isAfter(form.dateTo)) {
            return BuiltQuery.Invalid(R.string.search_invalid_dates)
        }
        val query = SearchQuery(
            keywords = form.keywords.trim(),
            sources = form.sources,
            mailboxes = setOfNotNull(mailbox),
            from = setOfNotNull(from),
            dateFrom = form.dateFrom,
            dateTo = form.dateTo,
            hasAttachments = form.hasAttachments,
            sort = form.sort,
            page = 1,
            limit = PAGE_SIZE,
        )
        if (!query.hasRealCriteria()) return BuiltQuery.Invalid(R.string.search_needs_criteria)
        return BuiltQuery.Valid(query)
    }

    private companion object {
        const val PAGE_SIZE = 50
    }
}
