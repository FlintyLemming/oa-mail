package moe.flinty.oamail.ui

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import java.util.UUID
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.MailKey
import moe.flinty.oamail.ui.settings.SettingCategory

enum class RootTab { MAIL, SETTINGS }

/** Destinations of the lightweight native back stack. Only non-sensitive IDs are ever saved. */
sealed interface AppRoute {
    data class Root(val tab: RootTab) : AppRoute
    data class MailDetail(val key: MailKey) : AppRoute
    data object MailSearch : AppRoute
    data class SettingPage(val category: SettingCategory) : AppRoute
    data object ImagePermissions : AppRoute
    data object ConnectionEditor : AppRoute
    data object CertificateImport : AppRoute
}

@Immutable
data class BackStackEntry(val id: String, val route: AppRoute)

/** Direction of the latest navigation change, used to pick matching MD3E screen transitions. */
enum class NavTransition { PUSH, POP, TAB_SWITCH }

/** Immutable snapshot observed by `AnimatedContent` so direction and keys stay consistent. */
@Immutable
data class NavigationSnapshot(
    val tab: RootTab,
    val entry: BackStackEntry?,
    val depth: Int,
    val transition: NavTransition,
) {
    val contentKey: String get() = entry?.id ?: "root-${tab.name}"
}

/**
 * Two root tabs, each with its own child stack, so switching tabs never destroys the mail list
 * position or an open detail. Entry IDs scope per-destination ViewModels.
 */
@Stable
class AppNavigationState internal constructor(
    initialTab: RootTab,
    initialStacks: Map<RootTab, List<BackStackEntry>>,
) {
    constructor() : this(RootTab.MAIL, emptyMap())

    var rootTab: RootTab by mutableStateOf(initialTab)
        private set

    var lastTransition: NavTransition by mutableStateOf(NavTransition.TAB_SWITCH)
        private set

    private val stacks: Map<RootTab, SnapshotStateList<BackStackEntry>> = RootTab.entries.associateWith { tab ->
        mutableStateListOf<BackStackEntry>().apply { addAll(initialStacks[tab].orEmpty()) }
    }

    val childStack: List<BackStackEntry> get() = stacks.getValue(rootTab)
    val current: BackStackEntry? get() = childStack.lastOrNull()
    val currentRoute: AppRoute get() = current?.route ?: AppRoute.Root(rootTab)
    val canGoBack: Boolean get() = childStack.isNotEmpty() || rootTab != RootTab.MAIL
    val snapshot: NavigationSnapshot
        get() = NavigationSnapshot(
            tab = rootTab,
            entry = current,
            depth = childStack.size,
            transition = lastTransition,
        )

    fun selectTab(tab: RootTab) {
        if (tab != rootTab) {
            lastTransition = NavTransition.TAB_SWITCH
            rootTab = tab
        }
    }

    fun push(route: AppRoute, tab: RootTab = rootTab) {
        require(route !is AppRoute.Root) { "Root destinations are selected, not pushed" }
        lastTransition = NavTransition.PUSH
        rootTab = tab
        stacks.getValue(tab).add(BackStackEntry(UUID.randomUUID().toString(), route))
    }

    /** Returns the snapshot [back] would transition to without mutating state, or `null` if at root Mail. */
    fun peekBack(): NavigationSnapshot? {
        val stack = stacks.getValue(rootTab)
        if (stack.isNotEmpty()) {
            return NavigationSnapshot(
                tab = rootTab,
                entry = stack.getOrNull(stack.lastIndex - 1),
                depth = stack.size - 1,
                transition = NavTransition.POP,
            )
        }
        if (rootTab != RootTab.MAIL) {
            val mailStack = stacks.getValue(RootTab.MAIL)
            return NavigationSnapshot(
                tab = RootTab.MAIL,
                entry = mailStack.lastOrNull(),
                depth = mailStack.size,
                transition = NavTransition.TAB_SWITCH,
            )
        }
        return null
    }

    /** Pops the current tab's stack, then falls back from Settings to Mail like Android does. */
    fun back(): Boolean {
        val stack = stacks.getValue(rootTab)
        if (stack.isNotEmpty()) {
            lastTransition = NavTransition.POP
            stack.removeAt(stack.lastIndex)
            return true
        }
        if (rootTab != RootTab.MAIL) {
            lastTransition = NavTransition.TAB_SWITCH
            rootTab = RootTab.MAIL
            return true
        }
        return false
    }

    fun popEntry(entryId: String) {
        var removed = false
        stacks.values.forEach { stack ->
            if (stack.removeAll { it.id == entryId }) {
                removed = true
            }
        }
        if (removed) {
            lastTransition = NavTransition.POP
        }
    }

    fun contains(entryId: String): Boolean = stacks.values.any { stack -> stack.any { it.id == entryId } }

    companion object {
        private const val SEP = "\u001F"

        /** Saves tab, entry IDs and non-sensitive route arguments; mail keys are rebound to [identity]. */
        fun saver(identity: IdentityKey): Saver<AppNavigationState, List<String>> = Saver(
            save = { state ->
                buildList {
                    add(state.rootTab.name)
                    state.stacks.forEach { (tab, stack) ->
                        stack.forEach { entry -> encode(tab, entry)?.let(::add) }
                    }
                }
            },
            restore = { saved ->
                val tab = saved.firstOrNull()?.let { name -> RootTab.entries.firstOrNull { it.name == name } }
                    ?: RootTab.MAIL
                val stacks = HashMap<RootTab, MutableList<BackStackEntry>>()
                saved.drop(1).forEach { line ->
                    decode(line, identity)?.let { (entryTab, entry) ->
                        stacks.getOrPut(entryTab) { ArrayList() }.add(entry)
                    }
                }
                AppNavigationState(tab, stacks)
            },
        )

        private fun encode(tab: RootTab, entry: BackStackEntry): String? {
            val (kind, arg) = when (val route = entry.route) {
                is AppRoute.MailDetail -> "detail" to route.key.id
                AppRoute.MailSearch -> "search" to ""
                is AppRoute.SettingPage -> "setting" to route.category.name
                AppRoute.ImagePermissions -> "images" to ""
                AppRoute.ConnectionEditor -> "editor" to ""
                AppRoute.CertificateImport -> "certificate" to ""
                is AppRoute.Root -> return null
            }
            return listOf(tab.name, entry.id, kind, arg).joinToString(SEP)
        }

        private fun decode(line: String, identity: IdentityKey): Pair<RootTab, BackStackEntry>? {
            val parts = line.split(SEP, limit = 4)
            if (parts.size != 4) return null
            val tab = RootTab.entries.firstOrNull { it.name == parts[0] } ?: return null
            val id = parts[1].takeIf { it.isNotBlank() } ?: return null
            val route = when (parts[2]) {
                "detail" -> parts[3].takeIf { it.isNotEmpty() }?.let { AppRoute.MailDetail(MailKey(identity, it)) }
                "search" -> AppRoute.MailSearch
                "setting" -> SettingCategory.entries.firstOrNull { it.name == parts[3] }?.let(AppRoute::SettingPage)
                "images" -> AppRoute.ImagePermissions
                "editor" -> AppRoute.ConnectionEditor
                "certificate" -> AppRoute.CertificateImport
                else -> null
            } ?: return null
            return tab to BackStackEntry(id, route)
        }
    }
}
