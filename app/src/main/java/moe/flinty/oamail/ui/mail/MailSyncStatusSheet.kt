package moe.flinty.oamail.ui.mail

import android.content.res.Resources
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.ZoneId
import moe.flinty.oamail.R
import moe.flinty.oamail.mail.RemotePullPhase
import moe.flinty.oamail.mail.RemotePullProgress
import moe.flinty.oamail.ui.formatFullTime
import moe.flinty.oamail.ui.settings.SettingCategory
import moe.flinty.oamail.ui.settings.iconColors
import moe.flinty.oamail.ui.settings.isDarkSettingsScheme

internal data class SyncBadgeColors(
    val container: Color,
    val content: Color,
)

/**
 * Pixel Expressive semantic badge palette for [MailSyncStatus], derived from [ColorScheme] luminance
 * so in-app light/dark overrides remain consistent and high-contrast.
 */
internal fun syncStatusBadgeColors(status: MailSyncStatus, scheme: ColorScheme): SyncBadgeColors {
    val dark = isDarkSettingsScheme(scheme)
    return when (status) {
        is MailSyncStatus.Syncing -> SyncBadgeColors(
            container = scheme.primaryContainer,
            content = scheme.onPrimaryContainer,
        )
        is MailSyncStatus.Synced -> if (status.recent) {
            val green = SettingCategory.PREFETCH.iconColors(darkTheme = dark)
            SyncBadgeColors(container = green.container, content = green.content)
        } else {
            SyncBadgeColors(
                container = scheme.surfaceContainerHighest,
                content = scheme.onSurfaceVariant,
            )
        }
        is MailSyncStatus.PartialFailure,
        is MailSyncStatus.Offline -> {
            val amber = SettingCategory.STORAGE.iconColors(darkTheme = dark)
            SyncBadgeColors(container = amber.container, content = amber.content)
        }
        is MailSyncStatus.AuthRequired,
        is MailSyncStatus.Error -> SyncBadgeColors(
            container = scheme.errorContainer,
            content = scheme.onErrorContainer,
        )
    }
}

/** Formats the last successful sync timestamp as relative copy (or full date after 24 hours). */
internal fun formatRelativeSyncTime(
    resources: Resources,
    syncedAtMillis: Long?,
    nowMillis: Long = System.currentTimeMillis(),
    zone: ZoneId = ZoneId.systemDefault(),
): String {
    if (syncedAtMillis == null || syncedAtMillis <= 0L) {
        return resources.getString(R.string.sync_time_never)
    }
    val elapsedMillis = (nowMillis - syncedAtMillis).coerceAtLeast(0L)
    val elapsedMinutes = elapsedMillis / 60_000L
    val elapsedHours = elapsedMillis / 3_600_000L
    return when {
        elapsedMinutes < 1L -> resources.getString(R.string.sync_time_just_now)
        elapsedMinutes < 60L -> resources.getString(R.string.sync_time_minutes_ago, elapsedMinutes.toInt())
        elapsedHours < 24L -> resources.getString(R.string.sync_time_hours_ago, elapsedHours.toInt())
        else -> formatFullTime(Instant.ofEpochMilli(syncedAtMillis), zone)
            ?: resources.getString(R.string.sync_time_never)
    }
}

@DrawableRes
private fun syncStatusIconRes(status: MailSyncStatus): Int = when (status) {
    is MailSyncStatus.Syncing -> R.drawable.ic_cloud_sync
    is MailSyncStatus.Synced -> R.drawable.ic_cloud_done
    is MailSyncStatus.Offline -> R.drawable.ic_cloud_off
    is MailSyncStatus.PartialFailure,
    is MailSyncStatus.AuthRequired,
    is MailSyncStatus.Error -> R.drawable.ic_cloud_alert
}

@StringRes
internal fun syncStatusTitleRes(status: MailSyncStatus): Int = when (status) {
    is MailSyncStatus.Syncing -> if (status.remotePull != null) {
        R.string.sync_status_pulling_remote
    } else {
        R.string.sync_status_syncing
    }
    is MailSyncStatus.Synced -> R.string.sync_status_synced
    is MailSyncStatus.PartialFailure -> R.string.sync_status_partial_failure
    is MailSyncStatus.Offline -> R.string.sync_status_offline
    is MailSyncStatus.AuthRequired -> R.string.sync_status_auth_required
    is MailSyncStatus.Error -> R.string.sync_status_error
}

@Composable
private fun remotePullDetailText(progress: RemotePullProgress): String = when (progress.phase) {
    RemotePullPhase.LOADING_SOURCES -> stringResource(R.string.sync_detail_pull_loading_sources)
    RemotePullPhase.TRIGGERING_SOURCES -> if (progress.targetCount > 0) {
        stringResource(R.string.sync_detail_pull_triggering_count, progress.targetCount)
    } else {
        stringResource(R.string.sync_detail_pull_triggering)
    }
    RemotePullPhase.WAITING_REMOTE_SYNC -> if (progress.targetCount > 0) {
        stringResource(
            R.string.sync_detail_pull_waiting_count,
            progress.completedCount,
            progress.targetCount,
        )
    } else {
        stringResource(R.string.sync_detail_pull_waiting)
    }
    RemotePullPhase.REFRESHING_MAILS -> stringResource(R.string.sync_detail_pull_refreshing)
}

private fun syncStatusContentKey(status: MailSyncStatus): String = when (status) {
    is MailSyncStatus.Syncing -> "syncing"
    is MailSyncStatus.Synced -> if (status.recent) "synced-recent" else "synced-idle"
    is MailSyncStatus.PartialFailure -> "partial"
    is MailSyncStatus.Offline -> "offline"
    is MailSyncStatus.AuthRequired -> "auth"
    is MailSyncStatus.Error -> "error"
}

/** Compact Google Photos-style top-right sync status icon button (`48dp` touch target). */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun MailSyncStatusButton(
    status: MailSyncStatus,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val motionScheme = MaterialTheme.motionScheme
    val targetColors = syncStatusBadgeColors(status, MaterialTheme.colorScheme)
    val containerColor by animateColorAsState(
        targetValue = targetColors.container,
        animationSpec = motionScheme.fastEffectsSpec(),
        label = "sync-badge-container",
    )
    val contentColor by animateColorAsState(
        targetValue = targetColors.content,
        animationSpec = motionScheme.fastEffectsSpec(),
        label = "sync-badge-content",
    )
    val buttonDesc = stringResource(R.string.sync_status_button_desc)
    val statusStateDesc = stringResource(syncStatusTitleRes(status))

    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .size(48.dp)
            .clip(CircleShape)
            .clickable(role = Role.Button, onClick = onClick)
            .testTag("mail-sync-status-button")
            .semantics(mergeDescendants = true) {
                role = Role.Button
                contentDescription = buttonDesc
                stateDescription = statusStateDesc
            },
    ) {
        Surface(
            shape = CircleShape,
            color = containerColor,
            modifier = Modifier.size(38.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                AnimatedContent(
                    targetState = status,
                    contentKey = ::syncStatusContentKey,
                    transitionSpec = {
                        (fadeIn(motionScheme.fastEffectsSpec()) +
                            scaleIn(motionScheme.fastSpatialSpec(), initialScale = 0.85f))
                            .togetherWith(fadeOut(motionScheme.fastEffectsSpec()))
                    },
                    label = "sync-badge-icon",
                ) { current ->
                    Icon(
                        painter = painterResource(syncStatusIconRes(current)),
                        contentDescription = null,
                        tint = contentColor,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }
        AnimatedVisibility(
            visible = status is MailSyncStatus.Syncing,
            enter = fadeIn(motionScheme.fastEffectsSpec()),
            exit = fadeOut(motionScheme.fastEffectsSpec()),
        ) {
            CircularProgressIndicator(
                modifier = Modifier.size(42.dp),
                strokeWidth = 2.dp,
                color = contentColor,
                trackColor = Color.Transparent,
            )
        }
    }
}

/** Compact modal sheet summarizing current sync status, last sync time, redacted failure detail, and actions. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun MailSyncStatusSheet(
    status: MailSyncStatus,
    onSyncNow: () -> Unit,
    onRetryFailedSources: () -> Unit,
    onOpenConnectionSettings: () -> Unit,
    onDismiss: () -> Unit,
    onPullNewEmails: () -> Unit = {},
    isDemoMode: Boolean = false,
    onExitDemo: (() -> Unit)? = null,
) {
    val resources = LocalResources.current
    val badgeColors = syncStatusBadgeColors(status, MaterialTheme.colorScheme)
    val title = if (isDemoMode) {
        stringResource(R.string.demo_sync_title)
    } else {
        stringResource(syncStatusTitleRes(status))
    }
    val lastSyncedText = if (isDemoMode) {
        stringResource(R.string.demo_sync_subtitle)
    } else {
        stringResource(
            R.string.sync_last_time_label,
            formatRelativeSyncTime(resources, status.lastSyncedAtMillis),
        )
    }
    val detailText = if (isDemoMode) {
        stringResource(R.string.demo_sync_detail)
    } else {
        when (status) {
            is MailSyncStatus.Syncing -> status.remotePull?.let { remotePullDetailText(it) }
                ?: stringResource(R.string.sync_detail_syncing)
            is MailSyncStatus.Synced -> stringResource(R.string.sync_detail_synced)
            is MailSyncStatus.PartialFailure -> stringResource(R.string.sync_detail_partial_failure, status.failedCount)
            is MailSyncStatus.Offline -> stringResource(R.string.sync_detail_offline)
            is MailSyncStatus.AuthRequired -> stringResource(R.string.sync_detail_auth_required)
            is MailSyncStatus.Error -> stringResource(status.error.messageRes)
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .navigationBarsPadding()
                .testTag("mail-sync-status-sheet"),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Surface(
                    shape = CircleShape,
                    color = badgeColors.container,
                    modifier = Modifier.size(44.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            painter = painterResource(syncStatusIconRes(status)),
                            contentDescription = null,
                            tint = badgeColors.content,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleLarge,
                        modifier = Modifier.semantics { heading() },
                    )
                    Text(
                        text = lastSyncedText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = detailText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(14.dp),
                )
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (isDemoMode) {
                    if (onExitDemo != null) {
                        Button(
                            onClick = {
                                onDismiss()
                                onExitDemo()
                            },
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp),
                        ) {
                            Text(stringResource(R.string.demo_settings_exit_connect))
                        }
                    }
                } else {
                    when (status) {
                        is MailSyncStatus.PartialFailure -> {
                            Button(
                                onClick = {
                                    onRetryFailedSources()
                                    onDismiss()
                                },
                                shapes = ButtonDefaults.shapes(),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp),
                            ) {
                                Text(stringResource(R.string.sync_action_retry_failed_sources))
                            }
                            OutlinedButton(
                                onClick = {
                                    onSyncNow()
                                    onDismiss()
                                },
                                shapes = ButtonDefaults.shapes(),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp),
                            ) {
                                Text(stringResource(R.string.sync_action_resync_all))
                            }
                            PullNewMailActionBlock(
                                onClick = {
                                    onDismiss()
                                    onPullNewEmails()
                                },
                            )
                        }
                        is MailSyncStatus.AuthRequired -> {
                            Button(
                                onClick = {
                                    onDismiss()
                                    onOpenConnectionSettings()
                                },
                                shapes = ButtonDefaults.shapes(),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp),
                            ) {
                                Text(stringResource(R.string.sync_action_open_connection_settings))
                            }
                            OutlinedButton(
                                onClick = {
                                    onSyncNow()
                                    onDismiss()
                                },
                                shapes = ButtonDefaults.shapes(),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp),
                            ) {
                                Text(stringResource(R.string.action_retry))
                            }
                        }
                        is MailSyncStatus.Syncing -> {
                            Button(
                                onClick = {},
                                enabled = false,
                                shapes = ButtonDefaults.shapes(),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp),
                            ) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    stringResource(
                                        if (status.remotePull != null) {
                                            R.string.sync_action_pulling_new_mail
                                        } else {
                                            R.string.sync_action_syncing
                                        },
                                    ),
                                )
                            }
                        }
                        is MailSyncStatus.Synced,
                        is MailSyncStatus.Offline,
                        is MailSyncStatus.Error -> {
                            Button(
                                onClick = {
                                    onSyncNow()
                                    onDismiss()
                                },
                                shapes = ButtonDefaults.shapes(),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp),
                            ) {
                                Text(stringResource(R.string.sync_action_sync_now))
                            }
                            PullNewMailActionBlock(
                                onClick = {
                                    onDismiss()
                                    onPullNewEmails()
                                },
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun PullNewMailActionBlock(
    onClick: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        FilledTonalButton(
            onClick = onClick,
            shapes = ButtonDefaults.shapes(),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .testTag("mail-sync-pull-new-button"),
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_cloud_sync),
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.sync_action_pull_new_mail))
        }
        Text(
            text = stringResource(R.string.sync_action_pull_new_mail_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
    }
}
