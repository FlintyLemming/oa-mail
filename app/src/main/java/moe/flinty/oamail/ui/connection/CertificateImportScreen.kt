package moe.flinty.oamail.ui.connection

import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import java.io.FileNotFoundException
import java.io.InputStream
import moe.flinty.oamail.R
import moe.flinty.oamail.ui.formatFullTime

private val PKCS12_TYPES = arrayOf("application/x-pkcs12", "application/pkcs12", "application/octet-stream", "*/*")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CertificateImportScreen(
    state: ConnectionUiState,
    password: String,
    onPasswordChange: (String) -> Unit,
    onImport: (open: () -> InputStream, alias: String?) -> Unit,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    // The document URI is not a secret; the system grant is temporary (no persistable permission).
    var selected by rememberSaveable { mutableStateOf<Uri?>(null) }
    var chosenAlias by remember(state.aliasChoices) { mutableStateOf<String?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) selected = uri
    }
    val displayName = remember(selected) {
        selected?.let { uri ->
            runCatching {
                context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
            }.getOrNull()
        }
    }
    val open: () -> InputStream = {
        val uri = selected ?: throw FileNotFoundException()
        context.contentResolver.openInputStream(uri) ?: throw FileNotFoundException()
    }

    val motionScheme = MaterialTheme.motionScheme
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.cert_import_title)) },
                navigationIcon = {
                    IconButton(onClick = onClose, shapes = IconButtonDefaults.shapes()) {
                        Icon(painterResource(R.drawable.ic_arrow_back), stringResource(R.string.action_back))
                    }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(stringResource(R.string.cert_import_body), style = MaterialTheme.typography.bodyMedium)
            FilledTonalButton(
                onClick = { picker.launch(PKCS12_TYPES) },
                shapes = ButtonDefaults.shapes(),
                enabled = !state.certificateBusy,
            ) {
                Text(stringResource(R.string.cert_pick_file))
            }
            Text(
                if (selected == null) {
                    stringResource(R.string.cert_no_file)
                } else {
                    stringResource(R.string.cert_file_selected, displayName ?: stringResource(R.string.cert_file_unnamed))
                },
                style = MaterialTheme.typography.bodySmall,
            )
            OutlinedTextField(
                value = password,
                onValueChange = onPasswordChange,
                label = { Text(stringResource(R.string.cert_password_label)) },
                supportingText = { Text(stringResource(R.string.cert_password_hint)) },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                modifier = Modifier.fillMaxWidth(),
            )
            AnimatedVisibility(
                visible = state.aliasChoices.isNotEmpty(),
                enter = expandVertically(animationSpec = motionScheme.defaultSpatialSpec()) +
                    fadeIn(animationSpec = motionScheme.defaultEffectsSpec()),
                exit = shrinkVertically(animationSpec = motionScheme.fastSpatialSpec()) +
                    fadeOut(animationSpec = motionScheme.fastEffectsSpec()),
            ) {
                if (state.aliasChoices.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(R.string.cert_choose_alias), style = MaterialTheme.typography.titleSmall)
                        val baseShapes = ListItemDefaults.shapes(
                            shape = RoundedCornerShape(4.dp),
                            pressedShape = RoundedCornerShape(12.dp),
                            selectedShape = RoundedCornerShape(16.dp),
                        )
                        Column(
                            Modifier.selectableGroup(),
                            verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
                        ) {
                            state.aliasChoices.forEachIndexed { index, option ->
                                val isSelected = chosenAlias == option.alias
                                val segmented = ListItemDefaults.segmentedShapes(
                                    index = index,
                                    count = state.aliasChoices.size,
                                    defaultShapes = baseShapes,
                                )
                                val outer = CornerSize(20.dp)
                                val inner = CornerSize(4.dp)
                                val top = if (index == 0) outer else inner
                                val bottom = if (index == state.aliasChoices.lastIndex) outer else inner
                                val shapes = segmented.copy(
                                    shape = RoundedCornerShape(topStart = top, topEnd = top, bottomEnd = bottom, bottomStart = bottom),
                                    pressedShape = RoundedCornerShape(12.dp),
                                )
                                SegmentedListItem(
                                    selected = isSelected,
                                    onClick = { chosenAlias = option.alias },
                                    shapes = shapes,
                                    colors = ListItemDefaults.segmentedColors(
                                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                                        contentColor = MaterialTheme.colorScheme.onSurface,
                                        supportingContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                        selectedContainerColor = MaterialTheme.colorScheme.secondaryContainer,
                                        selectedContentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                        selectedSupportingContentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                    ),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                                    modifier = Modifier.fillMaxWidth(),
                                    leadingContent = { RadioButton(selected = isSelected, onClick = null) },
                                    supportingContent = {
                                        Text(
                                            stringResource(
                                                R.string.cert_validity,
                                                formatFullTime(option.notBefore).orEmpty(),
                                                formatFullTime(option.notAfter).orEmpty(),
                                            ),
                                            style = MaterialTheme.typography.bodySmall,
                                        )
                                    },
                                ) {
                                    Text(option.subject, style = MaterialTheme.typography.bodyMedium)
                                }
                            }
                        }
                    }
                }
            }
            state.certificateError?.let { error ->
                Text(stringResource(error.messageRes), color = MaterialTheme.colorScheme.error)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                val choosing = state.aliasChoices.isNotEmpty()
                Button(
                    onClick = { onImport(open, if (choosing) chosenAlias else null) },
                    shapes = ButtonDefaults.shapes(),
                    enabled = !state.certificateBusy && selected != null && (!choosing || chosenAlias != null),
                ) {
                    Text(stringResource(if (choosing) R.string.cert_use_selected else R.string.cert_import_action))
                }
                if (state.certificateBusy) CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
            }
        }
    }
}
