package moe.flinty.oamail.ui.settings

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import moe.flinty.oamail.R
import moe.flinty.oamail.ui.AppNavigationState
import moe.flinty.oamail.ui.SessionScope

/** Exact-address allow list; revoking also cancels in-flight image requests for that sender. */
@Composable
fun ImagePermissionsRoute(
    scope: SessionScope,
    @Suppress("UNUSED_PARAMETER") owner: ViewModelStoreOwner,
    navigation: AppNavigationState,
) {
    val store = scope.services.imagePermissionStore
    val allowed by remember(store) { store.allowed }.collectAsStateWithLifecycle(initialValue = emptySet())
    val coroutines = rememberCoroutineScope()
    ImagePermissionsScreen(
        senders = allowed.sorted(),
        onRevoke = { sender -> coroutines.launch { runCatching { store.revoke(sender) } } },
        onBack = { navigation.back() },
    )
}

@Composable
fun ImagePermissionsScreen(senders: List<String>, onRevoke: (String) -> Unit, onBack: () -> Unit) {
    SettingsPage(R.string.settings_item_images, onBack, events = null) {
        Text(
            stringResource(R.string.images_list_explain),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(bottom = 12.dp),
        )
        val motionScheme = MaterialTheme.motionScheme
        AnimatedContent(
            targetState = senders.isEmpty(),
            transitionSpec = {
                fadeIn(animationSpec = motionScheme.defaultEffectsSpec())
                    .togetherWith(fadeOut(animationSpec = motionScheme.fastEffectsSpec()))
                    .using(SizeTransform(clip = false))
            },
            label = "image-permissions-empty",
        ) { empty ->
            if (empty) {
                Text(stringResource(R.string.images_list_empty), style = MaterialTheme.typography.bodyMedium)
            } else {
                SettingsGroup {
                    senders.forEachIndexed { index, sender ->
                        SegmentedListItem(
                            shapes = settingsGroupShapes(index, senders.size),
                            colors = settingsRowColors(),
                            contentPadding = PaddingValues(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                            modifier = Modifier.fillMaxWidth(),
                            trailingContent = {
                                TextButton(
                                    onClick = { onRevoke(sender) },
                                    shapes = ButtonDefaults.shapes(),
                                ) { Text(stringResource(R.string.images_revoke)) }
                            },
                        ) {
                            Text(sender, style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                }
            }
        }
    }
}
