package moe.flinty.oamail.ui.connection

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import moe.flinty.oamail.R
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.ui.AppDependencies
import moe.flinty.oamail.ui.AppLinks
import moe.flinty.oamail.ui.BackIconButton
import moe.flinty.oamail.ui.PredictiveBackHost
import moe.flinty.oamail.ui.SessionController
import moe.flinty.oamail.ui.StandardTransitionDirection
import moe.flinty.oamail.ui.formatFullTime
import moe.flinty.oamail.ui.openExternalUrl
import moe.flinty.oamail.ui.scopedViewModel

private const val TOKEN_REVEAL_MILLIS = 30_000L

@Composable
fun ConnectionEditorRoute(
    dependencies: AppDependencies,
    owner: ViewModelStoreOwner,
    controller: SessionController,
    currentIdentity: IdentityKey?,
    startWithCertificate: Boolean,
    onClose: (() -> Unit)?,
    onEnterDemoMode: (() -> Unit)? = null,
) {
    val viewModel = scopedViewModel(owner, key = "connection-editor") {
        ConnectionViewModel(dependencies.connectionRepository, controller, currentIdentity, startWithCertificate)
    }
    val state by viewModel.state.collectAsStateWithLifecycle()

    // Secrets live only in these short-lived fields: never saved, cleared once handed to the draft.
    var token by remember { mutableStateOf("") }
    var tokenVisible by remember { mutableStateOf(false) }
    var password by remember { mutableStateOf("") }
    val keyboard = LocalSoftwareKeyboardController.current

    LaunchedEffect(viewModel) {
        viewModel.events.collect { event ->
            when (event) {
                ConnectionEvent.TokenConsumed -> {
                    token = ""
                    tokenVisible = false
                }
                ConnectionEvent.CertificateImported -> password = ""
                ConnectionEvent.Committed -> onClose?.invoke()
            }
        }
    }
    LaunchedEffect(tokenVisible) {
        if (tokenVisible) {
            delay(TOKEN_REVEAL_MILLIS)
            tokenVisible = false
        }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        tokenVisible = false
    }
    DisposableEffect(Unit) {
        onDispose {
            token = ""
            password = ""
        }
    }

    val canPredictiveBackToEditor =
        state.showCertificateImport && (!startWithCertificate || state.certificateSummary != null)
    PredictiveBackHost(
        targetState = state.showCertificateImport,
        contentKey = { if (it) "cert" else "editor" },
        enabled = canPredictiveBackToEditor,
        peekTarget = {
            val current = viewModel.state.value
            if (current.showCertificateImport && (!startWithCertificate || current.certificateSummary != null)) {
                false
            } else {
                null
            }
        },
        onCommitBack = {
            password = ""
            viewModel.closeCertificateImport()
            false
        },
        standardDirection = { _, to ->
            if (to) StandardTransitionDirection.PUSH else StandardTransitionDirection.POP
        },
        key = viewModel,
        modifier = Modifier.fillMaxSize(),
    ) { showCert ->
        if (showCert) {
            CertificateImportScreen(
                state = state,
                password = password,
                onPasswordChange = { password = it },
                onImport = { open, alias ->
                    viewModel.importCertificate(open, password.toCharArray(), alias)
                },
                onClose = {
                    password = ""
                    viewModel.closeCertificateImport()
                    if (startWithCertificate && state.certificateSummary == null) onClose?.invoke()
                },
            )
        } else {
            ConnectionScreen(
                state = state,
                token = token,
                onTokenChange = { token = it },
                tokenVisible = tokenVisible,
                onTokenVisibleChange = { tokenVisible = it },
                onAddressChange = viewModel::onAddressChanged,
                onMtlsChange = viewModel::onMtlsChanged,
                onImportCertificate = { viewModel.openCertificateImport(token) },
                onTest = {
                    keyboard?.hide()
                    viewModel.testConnection(token)
                },
                onCommit = viewModel::commit,
                onBack = onClose,
                onEnterDemoMode = if (onClose == null) onEnterDemoMode else null,
            )
        }
    }

    if (state.requiresIdentityConfirmation) {
        AlertDialog(
            onDismissRequest = viewModel::cancelIdentityChange,
            title = { Text(stringResource(R.string.connection_identity_title)) },
            text = { Text(stringResource(R.string.connection_identity_body, state.testedUserId.orEmpty())) },
            confirmButton = {
                TextButton(
                    onClick = viewModel::confirmIdentityChange,
                    shapes = ButtonDefaults.shapes(),
                ) {
                    Text(stringResource(R.string.connection_identity_confirm))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = viewModel::cancelIdentityChange,
                    shapes = ButtonDefaults.shapes(),
                ) { Text(stringResource(R.string.action_cancel)) }
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConnectionScreen(
    state: ConnectionUiState,
    token: String,
    onTokenChange: (String) -> Unit,
    tokenVisible: Boolean,
    onTokenVisibleChange: (Boolean) -> Unit,
    onAddressChange: (String) -> Unit,
    onMtlsChange: (Boolean) -> Unit,
    onImportCertificate: () -> Unit,
    onTest: () -> Unit,
    onCommit: () -> Unit,
    onBack: (() -> Unit)?,
    onEnterDemoMode: (() -> Unit)? = null,
) {
    val motionScheme = MaterialTheme.motionScheme
    val context = LocalContext.current
    val resources = LocalResources.current
    val coroutineScope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            if (onBack != null) {
                TopAppBar(
                    title = { Text(stringResource(R.string.connection_title_edit)) },
                    navigationIcon = {
                        BackIconButton(onClick = onBack)
                    },
                )
            }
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
            if (onBack == null) {
                Text(
                    stringResource(R.string.app_name),
                    style = MaterialTheme.typography.headlineMedium,
                    modifier = Modifier.semantics { heading() },
                )
                Text(stringResource(R.string.connection_title_wizard), style = MaterialTheme.typography.titleMedium)
            }
            OutlinedTextField(
                value = state.address,
                onValueChange = onAddressChange,
                label = { Text(stringResource(R.string.connection_address_label)) },
                supportingText = { Text(stringResource(R.string.connection_address_hint)) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("connection-address"),
            )
            OutlinedTextField(
                value = token,
                onValueChange = onTokenChange,
                label = { Text(stringResource(R.string.connection_token_label)) },
                supportingText = {
                    if (state.tokenPresent) Text(stringResource(R.string.connection_token_saved))
                },
                singleLine = true,
                visualTransformation = if (tokenVisible) VisualTransformation.None else PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                trailingIcon = {
                    IconButton(
                        onClick = { onTokenVisibleChange(!tokenVisible) },
                        shapes = IconButtonDefaults.shapes(),
                    ) {
                        Icon(
                            painterResource(if (tokenVisible) R.drawable.ic_visibility_off else R.drawable.ic_visibility),
                            contentDescription = stringResource(
                                if (tokenVisible) R.string.connection_token_hide else R.string.connection_token_show,
                            ),
                        )
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("connection-token")
                    .onFocusChanged { if (!it.isFocused) onTokenVisibleChange(false) },
            )
            SegmentedListItem(
                onClick = { onMtlsChange(!state.mtlsEnabled) },
                shapes = ListItemDefaults.shapes(
                    shape = RoundedCornerShape(16.dp),
                    pressedShape = RoundedCornerShape(10.dp),
                    selectedShape = RoundedCornerShape(16.dp),
                ),
                enabled = !state.busy,
                colors = ListItemDefaults.segmentedColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                    supportingContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                ),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics {
                        role = Role.Switch
                        toggleableState = ToggleableState(state.mtlsEnabled)
                    },
                supportingContent = {
                    Text(stringResource(R.string.connection_mtls_hint), style = MaterialTheme.typography.bodySmall)
                },
                trailingContent = {
                    Switch(checked = state.mtlsEnabled, onCheckedChange = null, enabled = !state.busy)
                },
            ) {
                Text(stringResource(R.string.connection_mtls_label), style = MaterialTheme.typography.bodyLarge)
            }
            AnimatedVisibility(
                visible = state.mtlsEnabled,
                enter = expandVertically(animationSpec = motionScheme.defaultSpatialSpec()) +
                    fadeIn(animationSpec = motionScheme.defaultEffectsSpec()),
                exit = shrinkVertically(animationSpec = motionScheme.fastSpatialSpec()) +
                    fadeOut(animationSpec = motionScheme.fastEffectsSpec()),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    CertificateCard(state.certificateSummary)
                    FilledTonalButton(
                        onClick = onImportCertificate,
                        shapes = ButtonDefaults.shapes(),
                        enabled = !state.busy,
                    ) {
                        Text(
                            stringResource(
                                if (state.certificateSummary == null) R.string.connection_cert_import else R.string.connection_cert_replace,
                            ),
                        )
                    }
                }
            }
            Text(
                stringResource(R.string.connection_audit_notice),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(
                    onClick = onTest,
                    shapes = ButtonDefaults.shapes(),
                    enabled = !state.busy && state.address.isNotBlank(),
                ) {
                    Text(stringResource(R.string.connection_test))
                }
                if (state.busy) CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
            }
            state.error?.let { error ->
                Text(
                    stringResource(error.messageRes),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            AnimatedVisibility(
                visible = state.testStages.isNotEmpty(),
                enter = expandVertically(animationSpec = motionScheme.defaultSpatialSpec()) +
                    fadeIn(animationSpec = motionScheme.defaultEffectsSpec()),
                exit = shrinkVertically(animationSpec = motionScheme.fastSpatialSpec()) +
                    fadeOut(animationSpec = motionScheme.fastEffectsSpec()),
            ) {
                if (state.testStages.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        TestStageList(state.testStages)
                        if (!state.canCommit && state.testStages.none { it.status == StageStatus.FAILED && it.stage.ordinal <= 1 }) {
                            Text(
                                stringResource(R.string.connection_cannot_commit),
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                        if (state.testStages.any { it.stage == TestStage.SEARCH && it.status == StageStatus.DENIED }) {
                            Text(stringResource(R.string.connection_search_denied_note), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
            Button(
                onClick = onCommit,
                shapes = ButtonDefaults.shapes(),
                enabled = state.canCommit && !state.busy,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.connection_commit))
            }
            if (onEnterDemoMode != null) {
                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                    shape = RoundedCornerShape(20.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            stringResource(R.string.demo_entry_title),
                            style = MaterialTheme.typography.titleSmall,
                        )
                        Text(
                            stringResource(R.string.demo_entry_helper),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        FilledTonalButton(
                            onClick = onEnterDemoMode,
                            enabled = !state.busy,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .testTag("connection-try-demo"),
                        ) {
                            Text(stringResource(R.string.demo_entry_action))
                        }
                    }
                }
            }
            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                TextButton(
                    onClick = {
                        if (!openExternalUrl(context, AppLinks.PRIVACY_POLICY_URL)) {
                            coroutineScope.launch {
                                snackbar.showSnackbar(resources.getString(R.string.error_no_browser))
                            }
                        }
                    },
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("connection-privacy-policy"),
                ) {
                    Text(
                        stringResource(R.string.settings_privacy_policy),
                        style = MaterialTheme.typography.labelLarge,
                    )
                    Spacer(Modifier.width(6.dp))
                    Icon(
                        painterResource(R.drawable.ic_open_in_new),
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
internal fun CertificateCard(
    summary: CertificateUi?,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerHigh,
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = containerColor),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (summary == null) {
                Text(stringResource(R.string.cert_none), style = MaterialTheme.typography.bodyMedium)
            } else {
                Text(stringResource(R.string.cert_subject, summary.subject), style = MaterialTheme.typography.bodyMedium)
                Text(stringResource(R.string.cert_issuer, summary.issuer), style = MaterialTheme.typography.bodySmall)
                Text(
                    stringResource(
                        R.string.cert_validity,
                        formatFullTime(summary.notBefore).orEmpty(),
                        formatFullTime(summary.notAfter).orEmpty(),
                    ),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@Composable
private fun TestStageList(stages: List<TestStageUi>) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(vertical = 8.dp)) {
            stages.forEach { stage ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .padding(horizontal = 16.dp, vertical = 6.dp)
                        .semantics(mergeDescendants = true) {},
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val (icon, tint) = when (stage.status) {
                        StageStatus.PASSED -> R.drawable.ic_check_circle to MaterialTheme.colorScheme.primary
                        StageStatus.FAILED, StageStatus.DENIED -> R.drawable.ic_error to MaterialTheme.colorScheme.error
                        StageStatus.UNVERIFIED -> R.drawable.ic_help to MaterialTheme.colorScheme.tertiary
                        StageStatus.SKIPPED -> R.drawable.ic_remove_circle to MaterialTheme.colorScheme.outline
                    }
                    Icon(painterResource(icon), contentDescription = null, tint = tint)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            "${stringResource(stage.stage.labelRes())} · ${stringResource(stage.status.labelRes())}",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        stage.detailRes?.let {
                            Text(
                                stringResource(it),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun TestStage.labelRes(): Int = when (this) {
    TestStage.TLS -> R.string.stage_tls
    TestStage.IDENTITY -> R.string.stage_identity
    TestStage.SOURCES -> R.string.stage_sources
    TestStage.READING -> R.string.stage_reading
    TestStage.SEARCH -> R.string.stage_search
}

private fun StageStatus.labelRes(): Int = when (this) {
    StageStatus.PASSED -> R.string.stage_passed
    StageStatus.FAILED -> R.string.stage_failed
    StageStatus.DENIED -> R.string.stage_denied
    StageStatus.UNVERIFIED -> R.string.stage_unverified_short
    StageStatus.SKIPPED -> R.string.stage_skipped
}
