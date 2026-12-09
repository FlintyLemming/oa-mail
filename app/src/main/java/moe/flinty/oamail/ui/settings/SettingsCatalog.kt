package moe.flinty.oamail.ui.settings

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import java.util.Locale
import moe.flinty.oamail.R
import moe.flinty.oamail.ui.AppRoute

enum class SettingCategory(
    @param:StringRes val titleRes: Int,
    @param:StringRes val descriptionRes: Int,
    @param:DrawableRes val iconRes: Int,
) {
    CONNECTION(R.string.settings_connection, R.string.settings_connection_desc, R.drawable.ic_connection),
    CERTIFICATE(R.string.settings_certificate, R.string.settings_certificate_desc, R.drawable.ic_certificate),
    STORAGE(R.string.settings_storage, R.string.settings_storage_desc, R.drawable.ic_storage),
    PREFETCH(R.string.settings_prefetch, R.string.settings_prefetch_desc, R.drawable.ic_prefetch),
    APPEARANCE(R.string.settings_appearance, R.string.settings_appearance_desc, R.drawable.ic_appearance),
}

data class SettingEntry(
    val category: SettingCategory,
    @param:StringRes val titleRes: Int,
    @param:StringRes val descriptionRes: Int,
    val destination: AppRoute,
)

/**
 * Fixed, local index of setting names and descriptions. Search never looks at mail content,
 * tokens, keys or any server data, and never touches the network.
 */
object SettingsCatalog {
    val entries: List<SettingEntry> = buildList {
        SettingCategory.entries.forEach { category ->
            add(SettingEntry(category, category.titleRes, category.descriptionRes, AppRoute.SettingPage(category)))
        }
        fun item(category: SettingCategory, title: Int, description: Int, destination: AppRoute = AppRoute.SettingPage(category)) =
            add(SettingEntry(category, title, description, destination))
        item(SettingCategory.CONNECTION, R.string.settings_item_address, R.string.settings_item_address_desc)
        item(SettingCategory.CONNECTION, R.string.settings_item_token, R.string.settings_item_token_desc)
        item(SettingCategory.CONNECTION, R.string.settings_item_test, R.string.settings_item_test_desc)
        item(SettingCategory.CONNECTION, R.string.settings_item_remove, R.string.settings_item_remove_desc)
        item(SettingCategory.CERTIFICATE, R.string.settings_item_mtls, R.string.settings_item_mtls_desc)
        item(SettingCategory.CERTIFICATE, R.string.settings_item_cert_replace, R.string.settings_item_cert_replace_desc)
        item(SettingCategory.STORAGE, R.string.settings_item_cache_limit, R.string.settings_item_cache_limit_desc)
        item(SettingCategory.STORAGE, R.string.settings_item_clear_attachments, R.string.settings_item_clear_attachments_desc)
        item(SettingCategory.STORAGE, R.string.settings_item_clear_all, R.string.settings_item_clear_all_desc)
        item(SettingCategory.PREFETCH, R.string.settings_item_prefetch_enabled, R.string.settings_item_prefetch_enabled_desc)
        item(SettingCategory.PREFETCH, R.string.settings_item_prefetch_days, R.string.settings_item_prefetch_days_desc)
        item(SettingCategory.PREFETCH, R.string.settings_item_prefetch_count, R.string.settings_item_prefetch_count_desc)
        item(SettingCategory.PREFETCH, R.string.settings_item_prefetch_size, R.string.settings_item_prefetch_size_desc)
        item(SettingCategory.PREFETCH, R.string.settings_item_prefetch_network, R.string.settings_item_prefetch_network_desc)
        item(SettingCategory.PREFETCH, R.string.settings_item_prefetch_interval, R.string.settings_item_prefetch_interval_desc)
        item(SettingCategory.APPEARANCE, R.string.settings_item_theme, R.string.settings_item_theme_desc)
        item(SettingCategory.APPEARANCE, R.string.settings_item_dynamic_color, R.string.settings_item_dynamic_color_desc)
        item(SettingCategory.APPEARANCE, R.string.settings_item_density, R.string.settings_item_density_desc)
        item(
            SettingCategory.APPEARANCE,
            R.string.settings_item_images,
            R.string.settings_item_images_desc,
            AppRoute.ImagePermissions,
        )
    }

    fun search(query: String, localizedStrings: (Int) -> String): List<SettingEntry> {
        val needle = query.trim().lowercase(Locale.ROOT)
        if (needle.isEmpty()) return emptyList()
        return entries.filter { entry ->
            localizedStrings(entry.titleRes).lowercase(Locale.ROOT).contains(needle) ||
                localizedStrings(entry.descriptionRes).lowercase(Locale.ROOT).contains(needle)
        }
    }
}
