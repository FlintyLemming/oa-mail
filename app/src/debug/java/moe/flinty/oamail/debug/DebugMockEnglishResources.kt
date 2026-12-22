package moe.flinty.oamail.debug

import android.content.res.ColorStateList
import android.content.res.Configuration
import android.content.res.Resources
import android.content.res.TypedArray
import android.content.res.XmlResourceParser
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.Build
import android.util.AttributeSet
import android.util.DisplayMetrics
import android.util.TypedValue
import java.io.InputStream
import java.time.Month
import java.time.format.TextStyle
import java.util.Locale
import moe.flinty.oamail.R

/**
 * Debug-only [Resources] wrapper supplying idiomatic English UI strings for [DebugMockActivity]
 * without altering production resources or instrumentation test string expectations.
 */
@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
internal class DebugMockEnglishResources(
    private val delegate: Resources,
) : Resources(delegate.assets, delegate.displayMetrics, delegate.configuration) {

    override fun getText(id: Int): CharSequence =
        ENGLISH_STRINGS[id] ?: delegate.getText(id)

    override fun getText(id: Int, def: CharSequence?): CharSequence? =
        ENGLISH_STRINGS[id] ?: delegate.getText(id, def)

    override fun getString(id: Int): String =
        ENGLISH_STRINGS[id] ?: delegate.getString(id)

    override fun getString(id: Int, vararg formatArgs: Any?): String {
        if (id == R.string.time_month_day && formatArgs.size >= 2) {
            val month = (formatArgs[0] as? Number)?.toInt()
            val day = (formatArgs[1] as? Number)?.toInt()
            if (month != null && month in 1..12 && day != null) {
                val monthName = Month.of(month).getDisplayName(TextStyle.SHORT, Locale.US)
                return "$monthName $day"
            }
        }
        val template = ENGLISH_STRINGS[id] ?: return delegate.getString(id, *formatArgs)
        return String.format(Locale.US, template, *formatArgs)
    }

    override fun getQuantityText(id: Int, quantity: Int): CharSequence {
        if (id == R.plurals.images_allowed_count) {
            return if (quantity == 1) "%1\$d sender" else "%1\$d senders"
        }
        return delegate.getQuantityText(id, quantity)
    }

    override fun getQuantityString(id: Int, quantity: Int): String {
        if (id == R.plurals.images_allowed_count) {
            return if (quantity == 1) "%1\$d sender" else "%1\$d senders"
        }
        return delegate.getQuantityString(id, quantity)
    }

    override fun getQuantityString(id: Int, quantity: Int, vararg formatArgs: Any?): String {
        if (id == R.plurals.images_allowed_count) {
            val template = if (quantity == 1) "%1\$d sender" else "%1\$d senders"
            return String.format(Locale.US, template, *formatArgs)
        }
        return delegate.getQuantityString(id, quantity, *formatArgs)
    }

    override fun getValue(id: Int, outValue: TypedValue?, resolveRefs: Boolean) =
        delegate.getValue(id, outValue, resolveRefs)

    override fun getValueForDensity(id: Int, density: Int, outValue: TypedValue?, resolveRefs: Boolean) =
        delegate.getValueForDensity(id, density, outValue, resolveRefs)

    override fun getValue(name: String?, outValue: TypedValue?, resolveRefs: Boolean) =
        delegate.getValue(name, outValue, resolveRefs)

    override fun getDrawable(id: Int): Drawable = delegate.getDrawable(id)

    override fun getDrawable(id: Int, theme: Theme?): Drawable = delegate.getDrawable(id, theme)

    override fun getDrawableForDensity(id: Int, density: Int): Drawable? =
        delegate.getDrawableForDensity(id, density)

    override fun getDrawableForDensity(id: Int, density: Int, theme: Theme?): Drawable? =
        delegate.getDrawableForDensity(id, density, theme)

    override fun getXml(id: Int): XmlResourceParser = delegate.getXml(id)

    override fun getLayout(id: Int): XmlResourceParser = delegate.getLayout(id)

    override fun getAnimation(id: Int): XmlResourceParser = delegate.getAnimation(id)

    override fun getColor(id: Int): Int = delegate.getColor(id)

    override fun getColor(id: Int, theme: Theme?): Int = delegate.getColor(id, theme)

    override fun getColorStateList(id: Int): ColorStateList = delegate.getColorStateList(id)

    override fun getColorStateList(id: Int, theme: Theme?): ColorStateList =
        delegate.getColorStateList(id, theme)

    override fun getBoolean(id: Int): Boolean = delegate.getBoolean(id)

    override fun getInteger(id: Int): Int = delegate.getInteger(id)

    override fun getDimension(id: Int): Float = delegate.getDimension(id)

    override fun getDimensionPixelOffset(id: Int): Int = delegate.getDimensionPixelOffset(id)

    override fun getDimensionPixelSize(id: Int): Int = delegate.getDimensionPixelSize(id)

    override fun getFont(id: Int): Typeface =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) delegate.getFont(id) else Typeface.DEFAULT

    override fun getIntArray(id: Int): IntArray = delegate.getIntArray(id)

    override fun getStringArray(id: Int): Array<String> = delegate.getStringArray(id)

    override fun getTextArray(id: Int): Array<CharSequence> = delegate.getTextArray(id)

    override fun obtainTypedArray(id: Int): TypedArray = delegate.obtainTypedArray(id)

    override fun obtainAttributes(set: AttributeSet?, attrs: IntArray?): TypedArray =
        delegate.obtainAttributes(set, attrs)

    override fun openRawResource(id: Int): InputStream = delegate.openRawResource(id)

    override fun openRawResource(id: Int, value: TypedValue?): InputStream =
        delegate.openRawResource(id, value)

    override fun getIdentifier(name: String?, defType: String?, defPackage: String?): Int =
        delegate.getIdentifier(name, defType, defPackage)

    override fun getResourceName(resid: Int): String = delegate.getResourceName(resid)

    override fun getResourcePackageName(resid: Int): String = delegate.getResourcePackageName(resid)

    override fun getResourceTypeName(resid: Int): String = delegate.getResourceTypeName(resid)

    override fun getResourceEntryName(resid: Int): String = delegate.getResourceEntryName(resid)

    override fun getDisplayMetrics(): DisplayMetrics = delegate.displayMetrics

    override fun getConfiguration(): Configuration = delegate.configuration

    companion object {
        private val ENGLISH_STRINGS: Map<Int, String> = mapOf(
            R.string.app_name to "OA Mail Preview",

            // Shell
            R.string.nav_mail to "Mail",
            R.string.nav_settings to "Settings",
            R.string.app_restoring to "Opening saved connection…",
            R.string.app_identity_transition to "Switching identity; previous local data will no longer be shown…",
            R.string.app_startup_failed to "Unable to open saved connection",
            R.string.key_unavailable_title to "Encrypted local data cannot be decrypted",
            R.string.key_unavailable_body to "The device key is unavailable or local data is corrupted. Saved credentials, cached mail, read records, and image permissions cannot be recovered. Local connection data will only be reset after your confirmation.",
            R.string.key_unavailable_reset to "Reset local connection data",
            R.string.key_unavailable_confirm_title to "Confirm reset?",
            R.string.key_unavailable_confirm_body to "This will permanently delete unreadable credentials, mail cache, and local user state. Server archives are not affected.",
            R.string.key_unavailable_confirm_action to "Reset",

            // Common actions
            R.string.action_ok to "OK",
            R.string.action_cancel to "Cancel",
            R.string.action_retry to "Retry",
            R.string.action_back to "Back",
            R.string.action_undo to "Undo",
            R.string.action_save to "Save",
            R.string.action_next to "Next",
            R.string.action_apply to "Apply",
            R.string.action_clear to "Clear",
            R.string.action_continue to "Continue",
            R.string.list_separator to ", ",

            // Errors
            R.string.error_network to "Network unavailable or connection timed out. Please try again later.",
            R.string.error_server_tls to "Server certificate is untrusted or hostname does not match. OA Mail does not allow bypassing TLS verification.",
            R.string.error_client_tls to "TLS handshake failed. The gateway may have rejected the client certificate; this does not mean the API token is invalid.",
            R.string.error_authentication to "API token is invalid or expired. Update it in Server connection; cached mail remains readable offline.",
            R.string.error_capability_denied to "Current token does not have permission for this action.",
            R.string.error_resource_unconfirmed to "Server did not return this resource; availability cannot be confirmed.",
            R.string.error_gateway to "Request rejected by the gateway (not OpenArchiver). Check your reverse proxy settings.",
            R.string.error_redirect to "Server requested a redirect. Update the server URL and test again.",
            R.string.error_rate_limited to "Too many requests. Please try again shortly.",
            R.string.error_server to "Temporary server error. Please try again later.",
            R.string.error_limit to "Content exceeded safety limits and processing was stopped.",
            R.string.error_limit_cache_budget to "Not enough remaining cache budget. Increase the cache limit in Storage.",
            R.string.error_corrupt to "Content is corrupted and could not be parsed.",
            R.string.error_storage to "Insufficient device storage or write failed.",
            R.string.error_key_unavailable to "Device key is unavailable; encrypted data cannot be recovered.",
            R.string.error_stale_session to "Connection state changed. Please retry.",
            R.string.error_stale_verification to "Connection draft changed. Test the connection again before saving.",
            R.string.error_busy to "Saving or switching connection, please wait.",
            R.string.error_confirmation_required to "Confirmation is required before continuing.",
            R.string.error_invalid_input to "Invalid input. Please check and try again.",
            R.string.error_unknown to "Action failed. Please try again.",
            R.string.error_no_browser to "No browser app found to open this link.",

            // Connection wizard
            R.string.connection_title_wizard to "Connect to OpenArchiver",
            R.string.connection_title_edit to "Server connection",
            R.string.connection_address_label to "HTTPS URL",
            R.string.connection_address_hint to "Enter site URL, e.g. https://archive.example/. Uses /api/v1 under that site and preserves subpaths.",
            R.string.connection_token_label to "API Token (X-API-Key)",
            R.string.connection_token_saved to "Saved in this draft; leave blank to keep",
            R.string.connection_token_show to "Show token (auto-hides after 30s)",
            R.string.connection_token_hide to "Hide token",
            R.string.connection_token_required to "Enter an API token (required for new connections or changed URLs)",
            R.string.connection_mtls_label to "Use client certificate (mTLS)",
            R.string.connection_mtls_hint to "Enable only if your gateway requires mTLS; server TLS still verifies against system CAs",
            R.string.connection_mtls_needs_certificate to "mTLS is enabled. Import a client certificate first.",
            R.string.connection_cert_import to "Import certificate",
            R.string.connection_cert_replace to "Replace certificate",
            R.string.connection_audit_notice to "Testing reads your user profile, ingestion sources, one email, and runs a dated search probe, which may record READ / SEARCH audit entries on the server.",
            R.string.connection_test to "Test connection",
            R.string.connection_commit to "Save connection",
            R.string.connection_commit_failed to "Failed to save connection",
            R.string.connection_cannot_commit to "Missing permission to list sources or read mail; connection cannot be saved.",
            R.string.connection_search_denied_note to "Online search permission is missing; you can still browse sources and read cached mail.",
            R.string.connection_identity_title to "Switch to another identity?",
            R.string.connection_identity_body to "This connection belongs to a different instance or user (User ID: %1\$s). Continuing permanently deletes cached mail, read records, image permissions, and credentials for the current identity.",
            R.string.connection_identity_confirm to "Clear & switch",
            R.string.stage_tls to "TLS & certificate",
            R.string.stage_identity to "Identity (/users/profile)",
            R.string.stage_sources to "Ingestion sources",
            R.string.stage_reading to "Message reading",
            R.string.stage_search to "Online search",
            R.string.stage_passed to "Passed",
            R.string.stage_failed to "Failed",
            R.string.stage_denied to "Denied",
            R.string.stage_unverified_short to "Unverified",
            R.string.stage_skipped to "Skipped",
            R.string.stage_unverified to "This capability could not be verified.",
            R.string.stage_no_mail to "No messages available to verify per-message read access.",

            // Demo mode
            R.string.demo_entry_title to "Explore without a server",
            R.string.demo_entry_helper to "Try OA Mail offline using built-in sample archive data. No credentials are saved and no network calls are made.",
            R.string.demo_entry_action to "Try Demo Mode",
            R.string.demo_banner_label to "Demo Mode · Sample offline archive",
            R.string.demo_exit_action to "Exit Demo",
            R.string.demo_sync_title to "Demo Mode (Offline)",
            R.string.demo_sync_subtitle to "Built-in sample archive",
            R.string.demo_sync_detail to "You are exploring built-in offline sample emails. No network connection or server credentials are used.",
            R.string.demo_settings_title to "Demo Mode",
            R.string.demo_settings_body to "You are browsing offline sample data. Any changes made here stay in memory and are cleared when you exit.",
            R.string.demo_settings_connection_note to "Demo Mode uses built-in offline sample archive data. Exit Demo Mode to connect your own OpenArchiver server.",
            R.string.demo_settings_exit_connect to "Exit Demo & Connect Server",
            R.string.demo_attachment_preview_badge to "Offline sample attachment preview",
            R.string.demo_export_unavailable to "Export is unavailable in Demo Mode. Exit demo to connect a real OpenArchiver server.",

            // Certificate
            R.string.cert_import_title to "Import client certificate",
            R.string.cert_import_body to "Select a .p12 / .pfx file containing a private key. The certificate and key are stored encrypted in app-private storage using Android Keystore; the original file is not modified or deleted.",
            R.string.cert_pick_file to "Choose .p12 / .pfx file",
            R.string.cert_no_file to "No file selected",
            R.string.cert_file_selected to "Selected: %1\$s",
            R.string.cert_file_unnamed to "Untitled file",
            R.string.cert_password_label to "Certificate password",
            R.string.cert_password_hint to "Used only for this import and never saved",
            R.string.cert_import_action to "Import",
            R.string.cert_choose_alias to "Multiple private keys found. Select the certificate to use:",
            R.string.cert_use_selected to "Use selected certificate",
            R.string.cert_none to "No client certificate configured",
            R.string.cert_subject to "Subject: %1\$s",
            R.string.cert_issuer to "Issuer: %1\$s",
            R.string.cert_validity to "Valid: %1\$s to %2\$s",
            R.string.cert_error_wrong_password to "Incorrect certificate password or integrity check failed. Existing settings were not changed.",
            R.string.cert_error_no_private_key to "No private key found. Certificate-only files cannot be used for mTLS.",
            R.string.cert_error_expired to "Client certificate has expired.",
            R.string.cert_error_not_yet_valid to "Client certificate is not yet valid.",
            R.string.cert_error_corrupt to "Unrecognized PKCS#12 file.",
            R.string.cert_error_unsuitable to "Private key or certificate chain is unsuitable for client authentication.",
            R.string.cert_error_alias to "Select an available private key entry.",
            R.string.cert_error_too_large to "Certificate file exceeds the 16 MB limit.",
            R.string.cert_error_read to "Unable to read the selected file. Please choose it again.",

            // Mail list
            R.string.mail_title_all to "All Mail",
            R.string.mail_title_sources to "Selected sources",
            R.string.mail_title_mailbox to "Filtered by mailbox",
            R.string.mail_search_entry to "Search mail",
            R.string.mail_advanced_search to "Advanced search",
            R.string.mail_search_clear to "Clear search",
            R.string.mail_filter_sources_count to "%1\$d sources",
            R.string.mail_filter_state_inactive to "No filters",
            R.string.mail_filter_state_active to "Filtered: %1\$s",
            R.string.mail_offline_hint to "Offline — showing local cache",
            R.string.mail_partial_sources to "%1\$d source(s) failed to load; list may be incomplete",
            R.string.mail_load_more_error to "Failed to load more messages",
            R.string.mail_empty to "No messages in this view",
            R.string.mail_empty_cached to "No locally cached message bodies (server archive may not be empty)",
            R.string.mail_empty_error to "Unable to load mail list right now",

            // Sync status
            R.string.sync_status_button_desc to "Sync status",
            R.string.sync_status_syncing to "Syncing latest mail…",
            R.string.sync_status_synced to "Up to date",
            R.string.sync_status_partial_failure to "Some sources failed to sync",
            R.string.sync_status_offline to "Cannot reach server",
            R.string.sync_status_auth_required to "Authentication expired",
            R.string.sync_status_error to "Sync issue",
            R.string.sync_last_time_label to "Last synced: %1\$s",
            R.string.sync_time_never to "Not yet synced",
            R.string.sync_time_just_now to "Just now",
            R.string.sync_time_minutes_ago to "%1\$d min ago",
            R.string.sync_time_hours_ago to "%1\$d hr ago",
            R.string.sync_detail_syncing to "Fetching latest messages from server. Cached emails remain readable.",
            R.string.sync_detail_synced to "All visible ingestion sources are up to date.",
            R.string.sync_detail_partial_failure to "%1\$d source(s) could not be loaded; showing locally cached mail.",
            R.string.sync_detail_offline to "Unable to reach the server. Cached emails can be read offline and sync will retry automatically when back online.",
            R.string.sync_detail_auth_required to "API token is invalid or expired. Update it in Server connection; cached mail remains readable offline.",
            R.string.sync_action_sync_now to "Sync now",
            R.string.sync_action_syncing to "Syncing…",
            R.string.sync_action_retry_failed_sources to "Retry failed sources",
            R.string.sync_action_resync_all to "Resync all",
            R.string.sync_action_open_connection_settings to "Open connection settings",
            R.string.sync_status_pulling_remote to "Fetching new mail",
            R.string.sync_action_pull_new_mail to "Fetch new mail",
            R.string.sync_action_pulling_new_mail to "Fetching new mail…",
            R.string.sync_action_pull_new_mail_hint to "Ask the server to pull latest mail from mailboxes now (faster verification codes).",
            R.string.sync_detail_pull_loading_sources to "Checking active mailboxes on the server…",
            R.string.sync_detail_pull_triggering to "Requesting the server to pull latest mail from mailboxes…",
            R.string.sync_detail_pull_triggering_count to "Requesting the server to pull mail from %1\$d mailbox(es)…",
            R.string.sync_detail_pull_waiting to "Waiting for server mailbox sync…",
            R.string.sync_detail_pull_waiting_count to "Waiting for server mailbox sync (%1\$d/%2\$d)…",
            R.string.sync_detail_pull_refreshing to "Refreshing newly arrived mail into the app…",
            R.string.sync_pull_completed to "Pulled %1\$d source(s) and refreshed mail",
            R.string.sync_pull_completed_refreshed to "Mail list refreshed",
            R.string.sync_pull_completed_refresh_failed to "Server sync finished, but refreshing the list failed",
            R.string.sync_pull_partial to "Pulled %1\$d source(s); %2\$d could not be triggered",
            R.string.sync_pull_timed_out_refreshed to "Server is still syncing mailboxes; refreshed current list",
            R.string.sync_pull_timed_out_refresh_failed to "Server is still syncing mailboxes; try refreshing again shortly",
            R.string.sync_pull_no_eligible_refreshed to "No active mailboxes to pull remotely; refreshed local list",
            R.string.sync_pull_no_eligible to "No active mailboxes available for remote pull",
            R.string.sync_pull_error_permission_denied to "Current token lacks permission to trigger remote sync (sync:ingestion).",
            R.string.sync_pull_error_rate_limited to "Too many sync requests. Please try again shortly.",
            R.string.sync_pull_error_offline to "Cannot reach server to fetch new mail.",

            // Inline quick search
            R.string.quick_search_scope_online to "Server search · ~%1\$d results",
            R.string.quick_search_scope_local to "Local cache only · %1\$d results",
            R.string.quick_search_reason_offline to "Offline — switched to local cache results",
            R.string.quick_search_reason_online_denied to "Current token lacks online search permission",
            R.string.quick_search_reason_user_selected to "Switched to local cache results",
            R.string.quick_search_switch_to_local to "Search local cache",
            R.string.quick_search_switch_to_online to "Search server",
            R.string.quick_search_filter_hint to "Active filters applied",
            R.string.quick_search_error_local_action to "Search local cache only",
            R.string.mail_unknown_sender to "(Unknown sender)",
            R.string.mail_no_subject to "(No subject)",
            R.string.mail_has_attachment to "Has attachment",
            R.string.mail_attachment_unknown to "Attachment info pending",
            R.string.mail_state_unread to "Unread",
            R.string.mail_state_read to "Read",
            R.string.mail_state_unknown to "Read state pending",
            R.string.mail_action_mark_read to "Mark as read",
            R.string.mail_action_mark_unread to "Mark as unread",
            R.string.mail_action_open to "Open email",
            R.string.mail_swipe_read to "Read",
            R.string.mail_swipe_unread to "Unread",
            R.string.mail_marked_read to "Marked as read",
            R.string.mail_marked_unread to "Marked as unread",
            R.string.mail_undo_expired to "Undo expired: this message was opened since then",
            R.string.mail_selection_count to "%1\$d selected",
            R.string.mail_selection_close to "Exit selection",
            R.string.mail_action_select to "Select",
            R.string.mail_action_deselect to "Deselect",
            R.string.mail_action_select_all to "Select all",
            R.string.mail_action_deselect_all to "Deselect all",
            R.string.mail_selection_mark_read to "Mark read",
            R.string.mail_selection_mark_unread to "Mark unread",
            R.string.mail_action_mark_all_read to "Mark all as read",
            R.string.mail_action_mark_all_unread to "Mark all as unread",
            R.string.mail_selection_more to "More batch actions",
            R.string.mail_action_delete to "Delete",
            R.string.mail_state_selected to "Selected",
            R.string.mail_state_not_selected to "Not selected",
            R.string.mail_batch_marked_read to "Marked %1\$d emails as read",
            R.string.mail_batch_marked_unread to "Marked %1\$d emails as unread",
            R.string.mail_batch_undo_partial to "Restored %1\$d emails; others were opened since then",
            R.string.mail_batch_undo_expired to "Undo expired: selected emails were modified since then",
            R.string.mail_delete_confirm_title to "Permanently delete %1\$d emails?",
            R.string.mail_delete_confirm_body to "This will permanently delete the selected emails from the OpenArchiver server and local cache. This action cannot be undone. Server deletion must be enabled and your token must have delete permission.",
            R.string.mail_delete_confirm_action to "Delete permanently",
            R.string.mail_batch_deleted to "Permanently deleted %1\$d emails",
            R.string.mail_batch_delete_partial to "Deleted %1\$d, %2\$d failed: %3\$s",
            R.string.mail_batch_delete_failed to "Delete failed: %1\$s",
            R.string.mail_delete_error_disabled to "Server deletion is disabled or message is protected",
            R.string.mail_delete_error_forbidden to "Token lacks delete permission or message is under Legal Hold",
            R.string.mail_delete_error_auth to "API token is invalid or expired; update it in Server connection",
            R.string.mail_delete_error_network to "Offline or network error; please try again",
            R.string.mail_delete_error_server to "Temporary server error; please try again",
            R.string.mail_delete_error_other to "Server rejected the delete request; please try again",
            R.string.time_unknown to "Unknown time",
            R.string.time_month_day to "%1\$d/%2\$d",
            R.string.time_year_month_day to "%1\$d/%2\$d/%3\$d",

            // Filters
            R.string.filter_title to "Filter",
            R.string.filter_sources to "Sources",
            R.string.filter_sources_all_hint to "Shows all visible sources when none are selected",
            R.string.filter_sources_some_hint to "Shows only messages from selected sources",
            R.string.filter_mailbox to "Mailbox",
            R.string.filter_mailbox_hint to "Enter a full email address; suggestions below are not a complete directory",
            R.string.filter_mailbox_invalid to "Invalid email address",
            R.string.filter_suggestions to "Suggestions",
            R.string.filter_apply to "Apply",
            R.string.filter_clear to "Clear filters",

            // Search
            R.string.search_title to "Search mail",
            R.string.search_keywords to "Keywords",
            R.string.search_mailbox to "Mailbox (To or From)",
            R.string.search_from to "Sender",
            R.string.search_from_hint to "Full sender address; suggestions are for reference",
            R.string.search_dates_utc to "Filter by UTC date",
            R.string.search_date_from to "From: %1\$s",
            R.string.search_date_to to "To: %1\$s",
            R.string.search_date_unset to "Any",
            R.string.search_clear_dates to "Clear dates",
            R.string.search_attachments to "Attachments",
            R.string.search_attachments_any to "Any",
            R.string.search_attachments_yes to "With attachments",
            R.string.search_attachments_no to "No attachments",
            R.string.search_sort to "Sort by",
            R.string.search_sort_desc to "Newest first",
            R.string.search_sort_asc to "Oldest first",
            R.string.search_sort_relevance to "Relevance",
            R.string.search_submit to "Search",
            R.string.search_local to "Search local cache",
            R.string.search_local_instead to "Search local cache instead",
            R.string.search_needs_criteria to "Enter keywords or choose at least one filter",
            R.string.search_invalid_mailbox to "Invalid mailbox address",
            R.string.search_invalid_from to "Invalid sender address",
            R.string.search_invalid_dates to "Start date cannot be after end date",
            R.string.search_online_denied to "Current token lacks online search permission. You can still browse sources or search local cache.",
            R.string.search_scope_online to "Server archive · ~%1\$d results",
            R.string.search_scope_local to "Local cache only · %1\$d results",
            R.string.search_empty_online to "No matching emails in server archive",
            R.string.search_empty_local to "No matching emails in local cache (server archive may still contain matches)",

            // Detail
            R.string.detail_more to "More options",
            R.string.detail_save_eml to "Save archived EML",
            R.string.detail_save_eml_body to "Saves the server-archived EML file. Separately stored attachments may not be included. Exported plaintext files are no longer protected by OA Mail encryption or automatic cleanup.",
            R.string.detail_not_cached to "Message body not cached",
            R.string.detail_not_cached_body to "Offline — only list metadata is cached locally. Reconnect to read; opening now does not mark this email as read.",
            R.string.detail_failed to "Unable to display message body",
            R.string.detail_empty_body to "(This message has no body)",
            R.string.detail_show_recipients to "Show recipients",
            R.string.detail_hide_recipients to "Hide recipients",
            R.string.detail_to to "To: %1\$s",
            R.string.detail_cc to "Cc: %1\$s",
            R.string.detail_bcc to "Bcc: %1\$s",
            R.string.detail_attachments to "Attachments (%1\$d)",
            R.string.images_blocked to "External images blocked",
            R.string.images_https_only to "Only HTTPS images load after you allow them; HTTP images are always blocked.",
            R.string.images_show_once to "Show once",
            R.string.images_allow_sender to "Always allow this sender",
            R.string.images_no_unique_sender to "No unique sender identified; images can only be shown once.",
            R.string.image_consent_title to "Always show images from this sender?",
            R.string.image_consent_address_label to "Exact address only:",
            R.string.image_consent_body to "Loading remote images reveals your IP address, open time, and reading activity to image hosts. Sender addresses can be forged. Permissions apply only to this instance and user, and can be revoked in Settings → Appearance & reading → External image permissions.",
            R.string.image_consent_confirm to "Always allow",
            R.string.attachment_open to "Open %1\$s",
            R.string.attachment_save to "Save %1\$s",
            R.string.attachment_type_unknown to "Unknown type",
            R.string.attachment_alternatives to "%1\$d parts from the same source; expand to choose",
            R.string.attachment_origin_remote to "Server attachment",
            R.string.attachment_origin_embedded to "Embedded MIME part",
            R.string.attachment_export_title to "Save as plaintext file?",
            R.string.attachment_export_body to "The file will be saved to the location you choose via the system picker. Exported plaintext copies are no longer protected by OA Mail encryption or automatic cleanup.",
            R.string.attachment_export_confirm to "Choose location",
            R.string.attachment_saved to "Saved",
            R.string.attachment_save_cancelled to "Save cancelled",
            R.string.attachment_save_failed to "Save failed; attempted to remove incomplete file",
            R.string.attachment_too_large_title to "Attachment exceeds cache limit",
            R.string.attachment_too_large_body to "This attachment is larger than your current cache limit. Increase the limit or save directly to a file without caching a local copy.",
            R.string.attachment_raise_limit to "Increase cache limit",
            R.string.attachment_save_to_file to "Save to file",
            R.string.attachment_no_viewer_title to "No app can open this file type",
            R.string.attachment_no_viewer_body to "No installed app supports this file type. You can still save it to a file.",
            R.string.state_expanded to "Expanded",
            R.string.state_collapsed to "Collapsed",

            // Settings
            R.string.settings_search_hint to "Search settings",
            R.string.settings_search_empty to "No matching settings",
            R.string.settings_connection to "Server connection",
            R.string.settings_connection_desc to "HTTPS URL, token, test & remove",
            R.string.settings_certificate to "Client certificate",
            R.string.settings_certificate_desc to "mTLS, import or replace certificate, validity",
            R.string.settings_storage to "Storage",
            R.string.settings_storage_desc to "Cache usage, limit & cleanup",
            R.string.settings_prefetch to "Auto prefetch",
            R.string.settings_prefetch_desc to "Lookback window, count, size limit & network",
            R.string.settings_appearance to "Appearance & reading",
            R.string.settings_appearance_desc to "Theme, dynamic color, density, external images",
            R.string.settings_privacy_policy to "Privacy Policy",
            R.string.settings_privacy_policy_desc to "How OA Mail handles local data and connections",
            R.string.settings_certificate_until to "Valid until %1\$s",
            R.string.settings_storage_summary to "Used %1\$s / Limit %2\$s",
            R.string.settings_prefetch_on to "On · Last %1\$d days, up to %2\$d emails",
            R.string.settings_prefetch_off to "Off",
            R.string.settings_user_id to "User ID",
            R.string.settings_edit_connection to "Edit connection",
            R.string.settings_edit_connection_desc to "Update URL or token; changes stay in a draft until verified",
            R.string.settings_remove_explain to "Removing this connection clears its local credentials, certificate, mail cache, read records, and image permissions.",
            R.string.settings_certificate_explain to "The certificate chain is never added to the server trust store. Rotating certificates for the same user identity keeps all read records and cached mail.",
            R.string.remove_confirm_title to "Remove connection?",
            R.string.remove_confirm_body to "Removes this connection and its local credentials, client certificate, mail cache, read records, and external image permissions. Server archives are not affected.",
            R.string.remove_final_title to "Confirm removal",
            R.string.remove_final_body to "This action cannot be undone. Remove now?",
            R.string.remove_final_action to "Remove",
            R.string.settings_item_address to "HTTPS URL",
            R.string.settings_item_address_desc to "OpenArchiver site address",
            R.string.settings_item_token to "API Token",
            R.string.settings_item_token_desc to "Update X-API-Key",
            R.string.settings_item_test to "Connection test",
            R.string.settings_item_test_desc to "Verify TLS, identity & permissions",
            R.string.settings_item_remove to "Remove connection",
            R.string.settings_item_remove_desc to "Clear local credentials, cache & user state",
            R.string.settings_item_mtls to "mTLS toggle",
            R.string.settings_item_mtls_desc to "Enable or disable client certificate in connection settings and retest",
            R.string.settings_item_cert_replace to "Import or replace certificate",
            R.string.settings_item_cert_replace_desc to "Choose a new .p12 / .pfx file",
            R.string.settings_item_cache_limit to "Cache limit",
            R.string.settings_item_cache_limit_desc to "Maximum disk space for cached mail",
            R.string.settings_item_clear_attachments to "Clear attachment cache",
            R.string.settings_item_clear_attachments_desc to "Delete standalone downloaded attachments",
            R.string.settings_item_clear_all to "Clear all mail cache",
            R.string.settings_item_clear_all_desc to "Keeps connection, read records & image permissions",
            R.string.settings_item_prefetch_enabled to "Auto prefetch",
            R.string.settings_item_prefetch_enabled_desc to "Download recent message bodies in the background",
            R.string.settings_item_prefetch_days to "Recent days",
            R.string.settings_item_prefetch_days_desc to "Only prefetch mail within this many days",
            R.string.settings_item_prefetch_count to "Max emails",
            R.string.settings_item_prefetch_count_desc to "Newest candidate emails across the instance",
            R.string.settings_item_prefetch_size to "Per-email limit (MB)",
            R.string.settings_item_prefetch_size_desc to "Skip emails larger than this size",
            R.string.settings_item_prefetch_network to "Network condition",
            R.string.settings_item_prefetch_network_desc to "Wi-Fi only or allow mobile data",
            R.string.settings_item_prefetch_interval to "Background interval (min)",
            R.string.settings_item_prefetch_interval_desc to "Approximate interval between background runs",
            R.string.settings_item_theme to "Theme",
            R.string.settings_item_theme_desc to "Follow system, light, or dark",
            R.string.settings_item_dynamic_color to "Dynamic color",
            R.string.settings_item_dynamic_color_desc to "Use wallpaper palette",
            R.string.settings_item_density to "Reading density",
            R.string.settings_item_density_desc to "Compact or comfortable list layout",
            R.string.settings_item_images to "External image permissions",
            R.string.settings_item_images_desc to "Manage senders always allowed to load images",
            R.string.theme_system to "Follow system",
            R.string.theme_light to "Light",
            R.string.theme_dark to "Dark",
            R.string.density_compact to "Compact",
            R.string.density_comfortable to "Comfortable",
            R.string.dynamic_color_hint to "Uses wallpaper colors on Android 12+",
            R.string.dynamic_color_unsupported to "Dynamic color is not supported on this Android version",
            R.string.images_list_explain to "Matched strictly by normalized email address, with no domain-wide wildcards. Revoking cancels in-flight image loads immediately.",
            R.string.images_list_empty to "No senders are always allowed yet.",
            R.string.images_revoke to "Revoke",
            R.string.images_revoked to "Revoked image permission for sender",

            // Storage
            R.string.storage_loading to "Loading…",
            R.string.storage_used to "Used %1\$s / Limit %2\$s",
            R.string.storage_database to "Cache database (with index & WAL): %1\$s",
            R.string.storage_content to "Mail content files: %1\$s",
            R.string.storage_temporary to "Temporary data: %1\$s",
            R.string.storage_units_note to "Measured by actual disk usage; 1 MB = 1,048,576 bytes.",
            R.string.storage_user_state_note to "Credentials, read records, image permissions, and settings are stored separately and are not deleted when clearing cache.",
            R.string.storage_limit_value to "%1\$d MB",
            R.string.storage_limit_input to "New limit (MB)",
            R.string.storage_limit_input_hint to "Positive integer; 1 MB = 1,048,576 bytes",
            R.string.storage_limit_confirm_title to "Update cache limit?",
            R.string.storage_limit_reconfirm_title to "Cache changed — please confirm again",
            R.string.storage_limit_confirm_body to "Set limit to %1\$d MB. About %2\$s MB of cached content will be reclaimed and active downloads will be cancelled.",
            R.string.storage_limit_applied to "Cache limit updated",
            R.string.storage_limit_needs_close to "Open content cannot be evicted right now. Close it and try again.",
            R.string.storage_limit_insufficient to "Unable to meet the new limit; cache limit was not changed.",
            R.string.storage_clear_attachments_body to "Deletes standalone cached attachments. Parts embedded inside retained MIME messages can only be reclaimed by clearing those messages.",
            R.string.storage_clear_all_body to "Deletes all cached mail databases and content files and cancels active downloads. Connection, read records, and image permissions are preserved.",
            R.string.storage_attachments_cleared to "Freed %1\$s MB; %2\$s MB remains embedded in retained MIME messages.",
            R.string.storage_all_cleared to "Cleared all mail cache",

            // Input validation
            R.string.input_empty to "Enter a value",
            R.string.input_not_integer to "Enter a whole number",
            R.string.input_not_positive to "Must be an integer greater than 0",
            R.string.input_overflow to "Value is too large",
            R.string.input_below_minimum to "Below minimum allowed value",
            R.string.input_interval_minimum to "Background interval must be at least 15 minutes (Android minimum)",
            R.string.input_cache_minimum to "Cache limit must be at least 2 MB",
            R.string.input_exceeds_budget to "Per-email limit cannot exceed the prefetch budget (80% of cache limit)",
            R.string.input_exceeds_budget_cache to "80% of the new cache limit is smaller than the per-email prefetch limit",

            // Prefetch
            R.string.prefetch_enabled_hint to "Download recent email bodies in the background for offline reading",
            R.string.prefetch_days_hint to "By message timestamp; default 7 days",
            R.string.prefetch_count_hint to "Newest candidates across the instance, not per mailbox; default 100",
            R.string.prefetch_size_hint to "Measured by archived MIME bytes; default 5 MB",
            R.string.prefetch_interval_hint to "Default ~30 min; Android may defer runs under Doze or battery saver",
            R.string.prefetch_wifi_only to "Prefetch on Wi-Fi only",
            R.string.prefetch_wifi_only_hint to "Requires unmetered Wi-Fi; turn off to allow mobile data",
            R.string.prefetch_saved to "Prefetch settings saved",
            R.string.prefetch_status_title to "Latest run",
            R.string.prefetch_last_success to "Last success: %1\$s",
            R.string.prefetch_never to "Never",
            R.string.prefetch_counts to "Completed %1\$d · Skipped %2\$d · Failed %3\$d",
            R.string.prefetch_paused to "Paused: %1\$s",
            R.string.prefetch_audit_note to "Prefetch reads message details and creates READ audit entries on the server, without marking messages as read. Retained MIME archives may include embedded attachments in size and cache budgets. Standalone attachments and external images are never prefetched.",
            R.string.pause_disabled to "Auto prefetch is off",
            R.string.pause_network to "Network condition not met",
            R.string.pause_battery to "Low battery",
            R.string.pause_storage to "Low device storage",
            R.string.pause_budget to "Cache budget full",
            R.string.pause_authentication to "Authentication expired",
            R.string.pause_certificate to "Certificate or TLS error",
            R.string.pause_partial_sources to "Some sources failed to load",
            R.string.pause_settings_changed to "Settings updated; waiting for next run",
            R.string.pause_none to "None",

            // Sizes
            R.string.size_unknown to "Unknown size",
            R.string.size_mb to "%1\$.1f MB",
            R.string.size_kb to "%1\$.1f KB",
            R.string.size_bytes to "%1\$d B",
        )
    }
}
