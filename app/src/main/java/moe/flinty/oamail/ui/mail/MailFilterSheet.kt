package moe.flinty.oamail.ui.mail

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import moe.flinty.oamail.R
import moe.flinty.oamail.mail.ListQuery
import moe.flinty.oamail.mail.SourceSummary
import moe.flinty.oamail.state.normalizeSenderAddress
import moe.flinty.oamail.ui.UiError
import moe.flinty.oamail.ui.toUiError

internal const val SUGGESTION_DEBOUNCE_MILLIS = 300L

private val FilterItemPressedShape = RoundedCornerShape(12.dp)

/** Source / mailbox / cached-only filters for the browse list. Mailbox suggestions are hints only. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun MailFilterSheet(
    current: ListQuery,
    loadSources: suspend () -> List<SourceSummary>,
    suggestMailboxes: suspend (String) -> List<String>,
    onApply: (ListQuery) -> Unit,
    onDismiss: () -> Unit,
) {
    val motionScheme = MaterialTheme.motionScheme
    var sources by remember { mutableStateOf<List<SourceSummary>?>(null) }
    var sourcesError by remember { mutableStateOf<UiError?>(null) }
    var selected by remember { mutableStateOf(current.sourceIds) }
    var mailbox by remember { mutableStateOf(current.mailbox.orEmpty()) }
    var mailboxError by remember { mutableStateOf(false) }
    var cachedOnly by remember { mutableStateOf(current.cachedOnly) }
    var suggestions by remember { mutableStateOf<List<String>>(emptyList()) }

    LaunchedEffect(Unit) {
        try {
            sources = loadSources()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            sourcesError = failure.toUiError()
        }
    }
    LaunchedEffect(mailbox) {
        val text = mailbox.trim()
        if (text.length < 2) {
            suggestions = emptyList()
            return@LaunchedEffect
        }
        delay(SUGGESTION_DEBOUNCE_MILLIS)
        suggestions = runCatching { suggestMailboxes(text) }.getOrDefault(emptyList()).take(8)
    }

    val segmentedDefaultShapes = ListItemDefaults.shapes(pressedShape = FilterItemPressedShape)
    val segmentedItemColors = ListItemDefaults.segmentedColors(
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
    )

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            Modifier
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(stringResource(R.string.filter_title), style = MaterialTheme.typography.titleLarge)
            Text(stringResource(R.string.filter_sources), style = MaterialTheme.typography.titleSmall)
            when {
                sources != null -> {
                    val sourceList = sources.orEmpty()
                    Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
                        sourceList.forEachIndexed { index, source ->
                            val checked = source.id in selected
                            SegmentedListItem(
                                checked = checked,
                                onCheckedChange = { on ->
                                    selected = if (on) selected + source.id else selected - source.id
                                },
                                shapes = ListItemDefaults.segmentedShapes(
                                    index = index,
                                    count = sourceList.size,
                                    defaultShapes = segmentedDefaultShapes,
                                ),
                                colors = segmentedItemColors,
                                leadingContent = { Checkbox(checked = checked, onCheckedChange = null) },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(source.name.ifBlank { source.id }, style = MaterialTheme.typography.bodyLarge)
                            }
                        }
                    }
                }
                sourcesError != null -> Text(
                    stringResource(sourcesError!!.messageRes),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
                else -> CircularProgressIndicator(Modifier.padding(8.dp))
            }
            Text(
                stringResource(if (selected.isEmpty()) R.string.filter_sources_all_hint else R.string.filter_sources_some_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = mailbox,
                onValueChange = {
                    mailbox = it
                    mailboxError = false
                },
                label = { Text(stringResource(R.string.filter_mailbox)) },
                supportingText = {
                    Text(stringResource(if (mailboxError) R.string.filter_mailbox_invalid else R.string.filter_mailbox_hint))
                },
                isError = mailboxError,
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, autoCorrectEnabled = false),
                modifier = Modifier.fillMaxWidth(),
            )
            AnimatedVisibility(
                visible = suggestions.isNotEmpty(),
                enter = fadeIn(motionScheme.fastEffectsSpec()) + expandVertically(motionScheme.defaultSpatialSpec()),
                exit = fadeOut(motionScheme.fastEffectsSpec()) + shrinkVertically(motionScheme.defaultSpatialSpec()),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        stringResource(R.string.filter_suggestions),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        suggestions.forEach { suggestion ->
                            AssistChip(onClick = { mailbox = suggestion }, label = { Text(suggestion) })
                        }
                    }
                }
            }
            SegmentedListItem(
                checked = cachedOnly,
                onCheckedChange = { cachedOnly = it },
                shapes = ListItemDefaults.segmentedShapes(
                    index = 0,
                    count = 1,
                    defaultShapes = segmentedDefaultShapes,
                ),
                colors = segmentedItemColors,
                supportingContent = { Text(stringResource(R.string.filter_cached_hint)) },
                trailingContent = { Switch(checked = cachedOnly, onCheckedChange = null) },
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics { role = Role.Switch },
            ) {
                Text(stringResource(R.string.mail_filter_cached_only), style = MaterialTheme.typography.bodyLarge)
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedButton(
                    onClick = { onApply(ListQuery()) },
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.weight(1f),
                ) {
                    Text(stringResource(R.string.filter_clear))
                }
                Button(
                    onClick = {
                        val trimmed = mailbox.trim()
                        val normalized = if (trimmed.isEmpty()) {
                            null
                        } else {
                            runCatching { normalizeSenderAddress(trimmed) }.getOrNull()
                        }
                        if (trimmed.isNotEmpty() && normalized == null) {
                            mailboxError = true
                        } else {
                            onApply(ListQuery(sourceIds = selected, mailbox = normalized, cachedOnly = cachedOnly))
                        }
                    },
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.weight(1f),
                ) {
                    Text(stringResource(R.string.filter_apply))
                }
            }
        }
    }
}
