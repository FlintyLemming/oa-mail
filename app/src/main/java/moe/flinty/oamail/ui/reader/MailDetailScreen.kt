package moe.flinty.oamail.ui.reader

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.view.ContextThemeWrapper
import android.view.ViewGroup
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import moe.flinty.oamail.R
import moe.flinty.oamail.core.MailKey
import moe.flinty.oamail.demo.DemoAttachmentPreview
import moe.flinty.oamail.mail.MailSummary
import moe.flinty.oamail.reader.AttachmentRef
import moe.flinty.oamail.reader.BodyRenderTheme
import moe.flinty.oamail.reader.MailHeaders
import moe.flinty.oamail.reader.Mailbox
import moe.flinty.oamail.reader.SafeBodyWebView
import moe.flinty.oamail.ui.AppDependencies
import moe.flinty.oamail.ui.BackIconButton
import moe.flinty.oamail.ui.AppNavigationState
import moe.flinty.oamail.ui.AppRoute
import moe.flinty.oamail.ui.RootTab
import moe.flinty.oamail.ui.SessionScope
import moe.flinty.oamail.ui.formatBytes
import moe.flinty.oamail.ui.formatFullTime
import moe.flinty.oamail.ui.scopedViewModel
import moe.flinty.oamail.ui.settings.SettingCategory

private const val LOADING_SPINNER_DELAY_MILLIS = 120L
private const val VISUAL_READY_FALLBACK_MILLIS = 1_500L

@Composable
fun MailDetailRoute(
    dependencies: AppDependencies,
    scope: SessionScope,
    owner: ViewModelStoreOwner,
    key: MailKey,
    navigation: AppNavigationState,
) {
    val viewModel = scopedViewModel(owner, key = "mail-detail") {
        MailDetailViewModel(
            key = key,
            initialSummary = scope.summaries[key.id],
            openSession = dependencies::openReadingSession,
            imagePolicy = dependencies.externalImagePolicy,
            imagePermissionStore = scope.services.imagePermissionStore,
            attachmentRepository = dependencies.attachmentRepository,
            attachmentExporter = dependencies.attachmentExporter,
            shareLeaseStore = dependencies.shareLeaseStore,
        )
    }
    MailDetailScreen(
        viewModel = viewModel,
        onBack = { navigation.back() },
        onIncreaseCacheLimit = {
            navigation.push(AppRoute.SettingPage(SettingCategory.STORAGE), tab = RootTab.SETTINGS)
        },
        isDemoMode = dependencies.isDemoMode,
        onLookupDemoAttachment = if (dependencies.isDemoMode) {
            { ref -> dependencies.demoAttachmentPreview(key, ref) }
        } else {
            null
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MailDetailScreen(
    viewModel: MailDetailViewModel,
    onBack: (() -> Unit)? = null,
    onIncreaseCacheLimit: () -> Unit = {},
    isDemoMode: Boolean = false,
    onLookupDemoAttachment: ((AttachmentRef) -> DemoAttachmentPreview?)? = null,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val coroutineScope = rememberCoroutineScope()
    val surfaceColor = MaterialTheme.colorScheme.surface
    val state by viewModel.state.collectAsStateWithLifecycle()
    val busy by viewModel.busyAttachments.collectAsStateWithLifecycle()
    val tooLarge by viewModel.tooLargeForCache.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }

    var pendingSave by remember { mutableStateOf<AttachmentRef?>(null) }
    var confirmSave by remember { mutableStateOf<AttachmentRef?>(null) }
    var confirmEml by rememberSaveable { mutableStateOf(false) }
    var consentFor by rememberSaveable { mutableStateOf<String?>(null) }
    var noViewer by remember { mutableStateOf<AttachmentRef?>(null) }
    var demoAttachmentPreview by remember { mutableStateOf<DemoAttachmentPreview?>(null) }
    var menuOpen by remember { mutableStateOf(false) }

    val saveLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val ref = pendingSave
        pendingSave = null
        if (uri != null && ref != null) viewModel.saveAttachment(ref, uri)
    }
    val emlLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("message/rfc822")) { uri ->
        if (uri != null) viewModel.saveEml(uri)
    }

    LaunchedEffect(viewModel) {
        viewModel.events.collect { event ->
            when (event) {
                is DetailEvent.Message -> snackbar.showSnackbar(resources.getString(event.messageRes))
                is DetailEvent.OpenAttachment -> {
                    val intent = Intent(Intent.ACTION_VIEW)
                        .setDataAndType(event.uri, event.mimeType)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    try {
                        context.startActivity(intent)
                    } catch (_: ActivityNotFoundException) {
                        viewModel.noViewer(event.uri)
                        noViewer = event.ref
                    }
                }
            }
        }
    }
    LifecycleStartEffect(viewModel) {
        viewModel.setVisible(true)
        onStopOrDispose { viewModel.setVisible(false) }
    }

    Scaffold(
        containerColor = surfaceColor,
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = surfaceColor,
                    scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                ),
                title = {},
                navigationIcon = {
                    if (onBack != null) {
                        BackIconButton(onClick = onBack)
                    }
                },
                actions = {
                    if (state is DetailUiState.Ready || state is DetailUiState.Failed) {
                        IconButton(
                            onClick = { menuOpen = true },
                            shapes = IconButtonDefaults.shapes(),
                        ) {
                            Icon(painterResource(R.drawable.ic_more_vert), stringResource(R.string.detail_more))
                        }
                        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.detail_save_eml)) },
                                onClick = {
                                    menuOpen = false
                                    if (isDemoMode) {
                                        coroutineScope.launch {
                                            snackbar.showSnackbar(resources.getString(R.string.demo_export_unavailable))
                                        }
                                    } else {
                                        confirmEml = true
                                    }
                                },
                            )
                        }
                    }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState()),
        ) {
            when (val current = state) {
                is DetailUiState.Loading -> {
                    SummaryHeader(current.summary)
                    var showSpinner by remember { mutableStateOf(false) }
                    LaunchedEffect(Unit) {
                        delay(LOADING_SPINNER_DELAY_MILLIS)
                        showSpinner = true
                    }
                    AnimatedVisibility(
                        visible = showSpinner,
                        enter = fadeIn(MaterialTheme.motionScheme.fastEffectsSpec()),
                        exit = fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()),
                    ) {
                        Box(Modifier.fillMaxWidth().padding(32.dp)) { CircularProgressIndicator() }
                    }
                }
                is DetailUiState.MetadataOnlyOffline -> {
                    SummaryHeader(current.summary)
                    StatusBlock(
                        title = stringResource(R.string.detail_not_cached),
                        body = stringResource(R.string.detail_not_cached_body),
                        onRetry = viewModel::open,
                    )
                }
                is DetailUiState.Failed -> {
                    SummaryHeader(current.summary)
                    StatusBlock(
                        title = stringResource(R.string.detail_failed),
                        body = stringResource(current.error.messageRes),
                        onRetry = viewModel::open,
                    )
                }
                is DetailUiState.Ready -> ReadyContent(
                    state = current,
                    viewModel = viewModel,
                    busy = busy,
                    onShowOnce = viewModel::allowImagesOnce,
                    onAllowSender = { consentFor = current.images.uniqueSender },
                    onOpenAttachment = { ref ->
                        if (isDemoMode) {
                            val preview = onLookupDemoAttachment?.invoke(ref)
                            if (preview != null) {
                                demoAttachmentPreview = preview
                            } else {
                                coroutineScope.launch {
                                    snackbar.showSnackbar(resources.getString(R.string.demo_export_unavailable))
                                }
                            }
                        } else {
                            viewModel.openAttachment(ref)
                        }
                    },
                    onSaveAttachment = { ref ->
                        if (isDemoMode) {
                            coroutineScope.launch {
                                snackbar.showSnackbar(resources.getString(R.string.demo_export_unavailable))
                            }
                        } else {
                            confirmSave = ref
                        }
                    },
                    onExternalLink = { uri ->
                        try {
                            context.startActivity(Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE))
                        } catch (_: ActivityNotFoundException) {
                            // No browser: nothing to hand the link to.
                        }
                    },
                )
            }
            Spacer(Modifier.height(32.dp))
        }
    }

    consentFor?.let { address ->
        ImageConsentDialog(
            address = address,
            onConfirm = {
                consentFor = null
                viewModel.allowSenderConfirmed(address)
            },
            onDismiss = { consentFor = null },
        )
    }
    confirmSave?.let { ref ->
        PlaintextExportDialog(
            body = stringResource(R.string.attachment_export_body),
            onConfirm = {
                confirmSave = null
                pendingSave = ref
                saveLauncher.launch(ref.suggestedName())
            },
            onDismiss = { confirmSave = null },
        )
    }
    if (confirmEml) {
        PlaintextExportDialog(
            body = stringResource(R.string.detail_save_eml_body),
            onConfirm = {
                confirmEml = false
                emlLauncher.launch("mail.eml")
            },
            onDismiss = { confirmEml = false },
        )
    }
    tooLarge?.let { ref ->
        AlertDialog(
            onDismissRequest = viewModel::dismissTooLarge,
            title = { Text(stringResource(R.string.attachment_too_large_title)) },
            text = { Text(stringResource(R.string.attachment_too_large_body)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.dismissTooLarge()
                        confirmSave = ref
                    },
                    shapes = ButtonDefaults.shapes(),
                ) { Text(stringResource(R.string.attachment_save_to_file)) }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        viewModel.dismissTooLarge()
                        onIncreaseCacheLimit()
                    },
                    shapes = ButtonDefaults.shapes(),
                ) { Text(stringResource(R.string.attachment_raise_limit)) }
            },
        )
    }
    noViewer?.let { ref ->
        AlertDialog(
            onDismissRequest = { noViewer = null },
            title = { Text(stringResource(R.string.attachment_no_viewer_title)) },
            text = { Text(stringResource(R.string.attachment_no_viewer_body)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        noViewer = null
                        confirmSave = ref
                    },
                    shapes = ButtonDefaults.shapes(),
                ) { Text(stringResource(R.string.attachment_save_to_file)) }
            },
            dismissButton = {
                TextButton(
                    onClick = { noViewer = null },
                    shapes = ButtonDefaults.shapes(),
                ) { Text(stringResource(R.string.action_cancel)) }
            },
        )
    }
    demoAttachmentPreview?.let { preview ->
        DemoAttachmentPreviewDialog(
            preview = preview,
            onDismiss = { demoAttachmentPreview = null },
        )
    }
}

@Composable
private fun DemoAttachmentPreviewDialog(
    preview: DemoAttachmentPreview,
    onDismiss: () -> Unit,
) {
    val resources = LocalResources.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(preview.filename) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "${preview.mimeType} · ${formatBytes(resources, preview.sizeBytes)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = stringResource(R.string.demo_attachment_preview_badge),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    SelectionContainer {
                        Text(
                            text = preview.content,
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            modifier = Modifier
                                .padding(12.dp)
                                .testTag("demo-attachment-preview-content"),
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = onDismiss,
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(R.string.action_ok))
            }
        },
    )
}

@Composable
private fun ReadyContent(
    state: DetailUiState.Ready,
    viewModel: MailDetailViewModel,
    busy: Set<String>,
    onShowOnce: () -> Unit,
    onAllowSender: () -> Unit,
    onOpenAttachment: (AttachmentRef) -> Unit,
    onSaveAttachment: (AttachmentRef) -> Unit,
    onExternalLink: (Uri) -> Unit,
) {
    HeadersBlock(state.headers, state.summary)
    AnimatedVisibility(
        visible = state.images.hasExternalImages && !state.images.allowed,
        enter = expandVertically(MaterialTheme.motionScheme.fastSpatialSpec()) +
            fadeIn(MaterialTheme.motionScheme.fastEffectsSpec()),
        exit = shrinkVertically(MaterialTheme.motionScheme.fastSpatialSpec()) +
            fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()),
    ) {
        BlockedImagesBanner(
            canAllowSender = state.images.uniqueSender != null,
            onShowOnce = onShowOnce,
            onAllowSender = onAllowSender,
        )
    }
    val session = state.bodySession
    when {
        session != null -> {
            val currentOnExternalLink by rememberUpdatedState(onExternalLink)
            val surfaceColor = MaterialTheme.colorScheme.surface
            val onSurfaceColor = MaterialTheme.colorScheme.onSurface
            val linkColor = MaterialTheme.colorScheme.primary
            val dividerColor = MaterialTheme.colorScheme.outlineVariant
            val isDark = surfaceColor.luminance() < 0.5f
            val renderTheme = remember(surfaceColor, onSurfaceColor, linkColor, dividerColor, isDark) {
                BodyRenderTheme(
                    backgroundColorArgb = surfaceColor.toArgb(),
                    textColorArgb = onSurfaceColor.toArgb(),
                    linkColorArgb = linkColor.toArgb(),
                    isDark = isDark,
                    dividerColorArgb = dividerColor.toArgb(),
                )
            }

            key(state.sessionId, isDark) {
                val visualReadyState = remember(state.sessionId, isDark) { mutableStateOf(false) }
                var lastReloadToken by remember(state.sessionId, isDark) { mutableIntStateOf(state.reloadToken) }
                if (lastReloadToken != state.reloadToken) {
                    lastReloadToken = state.reloadToken
                    visualReadyState.value = false
                }
                val visualReady = visualReadyState.value
                LaunchedEffect(state.sessionId, state.reloadToken, isDark, visualReady) {
                    if (!visualReady) {
                        delay(VISUAL_READY_FALLBACK_MILLIS)
                        visualReadyState.value = true
                    }
                }
                val coverAlpha by animateFloatAsState(
                    targetValue = if (visualReady) 0f else 1f,
                    animationSpec = MaterialTheme.motionScheme.fastEffectsSpec(),
                    label = "mail-body-cover-alpha",
                )

                DisposableEffect(state.sessionId, isDark) {
                    onDispose { viewModel.detachRenderer() }
                }

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clipToBounds(),
                ) {
                    AndroidView(
                        factory = { context ->
                            SafeBodyWebView(
                                context = themedWebViewContext(context, isDark),
                                session = session,
                                onPresented = { viewModel.bodyPresented(state.sessionId) },
                                onExternalLink = { uri -> currentOnExternalLink(uri) },
                                initialRenderTheme = renderTheme,
                                onVisualReady = { visualReadyState.value = true },
                            ).also { webView ->
                                webView.layoutParams = ViewGroup.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.WRAP_CONTENT,
                                )
                                webView.tag = state.reloadToken
                                viewModel.attachRenderer { webView.destroySafely() }
                            }
                        },
                        update = { webView ->
                            val themeChanged = webView.updateRenderTheme(renderTheme)
                            if (webView.tag != state.reloadToken) {
                                webView.tag = state.reloadToken
                                visualReadyState.value = false
                                webView.reloadBody()
                            } else if (themeChanged) {
                                visualReadyState.value = false
                                webView.reloadBody()
                            }
                        },
                        onRelease = { webView ->
                            webView.destroySafely()
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .clipToBounds()
                            .testTag("mail-body-html"),
                    )
                    if (coverAlpha > 0.005f) {
                        Box(
                            modifier = Modifier
                                .matchParentSize()
                                .graphicsLayer { alpha = coverAlpha }
                                .background(surfaceColor),
                        )
                    }
                }
            }
        }
        state.plainText != null -> {
            var reported by remember(state.sessionId) { mutableStateOf(false) }
            SelectionContainer {
                Text(
                    state.plainText,
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                        .testTag("mail-body-text"),
                    onTextLayout = {
                        if (!reported) {
                            reported = true
                            viewModel.bodyPresented(state.sessionId)
                        }
                    },
                )
            }
        }
        else -> {
            var reported by remember(state.sessionId) { mutableStateOf(false) }
            Text(
                stringResource(R.string.detail_empty_body),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(16.dp),
                onTextLayout = {
                    if (!reported) {
                        reported = true
                        viewModel.bodyPresented(state.sessionId)
                    }
                },
            )
        }
    }
    if (state.attachments.isNotEmpty()) {
        HorizontalDivider(Modifier.padding(vertical = 8.dp))
        Text(
            stringResource(R.string.detail_attachments, state.attachments.size),
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
        ) {
            state.attachments.forEachIndexed { index, ref ->
                AttachmentRow(
                    ref = ref,
                    busy = busy,
                    onOpen = onOpenAttachment,
                    onSave = onSaveAttachment,
                    index = index,
                    count = state.attachments.size,
                )
            }
        }
    }
}

private fun themedWebViewContext(context: Context, isDark: Boolean): Context {
    val themeRes = if (isDark) {
        android.R.style.Theme_Material_NoActionBar
    } else {
        android.R.style.Theme_Material_Light_NoActionBar
    }
    return ContextThemeWrapper(context, themeRes).apply {
        val overrideConfig = Configuration(context.resources.configuration).apply {
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                if (isDark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        }
        applyOverrideConfiguration(overrideConfig)
    }
}

@Composable
private fun SummaryHeader(summary: MailSummary?) {
    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            summary?.subject?.takeIf { it.isNotBlank() } ?: stringResource(R.string.mail_no_subject),
            style = MaterialTheme.typography.headlineSmall,
            modifier = Modifier.semantics { heading() },
        )
        val sender = summary?.let { listOfNotNull(it.senderName, it.senderAddress?.let { address -> "<$address>" }) }
            ?.joinToString(" ")
            ?.takeIf { it.isNotBlank() }
        Text(sender ?: stringResource(R.string.mail_unknown_sender), style = MaterialTheme.typography.bodyMedium)
        formatFullTime(summary?.sentAt)?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun HeadersBlock(headers: MailHeaders, summary: MailSummary?) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = MaterialTheme.motionScheme.fastSpatialSpec(),
        label = "recipients-chevron",
    )
    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            headers.subject?.takeIf { it.isNotBlank() } ?: summary?.subject?.takeIf { it.isNotBlank() }
                ?: stringResource(R.string.mail_no_subject),
            style = MaterialTheme.typography.headlineSmall,
            modifier = Modifier.semantics { heading() },
        )
        if (headers.from.isEmpty()) {
            Text(stringResource(R.string.mail_unknown_sender), style = MaterialTheme.typography.bodyMedium)
        } else {
            headers.from.forEach { Text(it.display(), style = MaterialTheme.typography.bodyMedium) }
        }
        formatFullTime(headers.sentAt ?: summary?.sentAt)?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        val hasRecipients = headers.to.isNotEmpty() || headers.cc.isNotEmpty() || headers.bcc.isNotEmpty()
        if (hasRecipients) {
            TextButton(
                onClick = { expanded = !expanded },
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(if (expanded) R.string.detail_hide_recipients else R.string.detail_show_recipients))
                Spacer(Modifier.width(4.dp))
                Icon(
                    painterResource(R.drawable.ic_expand_more),
                    contentDescription = null,
                    modifier = Modifier
                        .size(18.dp)
                        .graphicsLayer { rotationZ = chevronRotation },
                )
            }
            AnimatedVisibility(
                visible = expanded,
                enter = expandVertically(MaterialTheme.motionScheme.fastSpatialSpec()) +
                    fadeIn(MaterialTheme.motionScheme.fastEffectsSpec()),
                exit = shrinkVertically(MaterialTheme.motionScheme.fastSpatialSpec()) +
                    fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    RecipientLine(R.string.detail_to, headers.to)
                    RecipientLine(R.string.detail_cc, headers.cc)
                    RecipientLine(R.string.detail_bcc, headers.bcc)
                }
            }
        }
    }
}

@Composable
private fun RecipientLine(label: Int, boxes: List<Mailbox>) {
    if (boxes.isEmpty()) return
    val separator = stringResource(R.string.list_separator)
    Text(
        stringResource(label, boxes.joinToString(separator) { it.display() }),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

private fun Mailbox.display(): String =
    displayName?.takeIf { it.isNotBlank() }?.let { "$it <$address>" } ?: address

@Composable
private fun StatusBlock(title: String, body: String, onRetry: () -> Unit) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium)
        Text(body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Button(
            onClick = onRetry,
            shapes = ButtonDefaults.shapes(),
        ) { Text(stringResource(R.string.action_retry)) }
    }
}

@Composable
private fun PlaintextExportDialog(body: String, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.attachment_export_title)) },
        text = { Text(body) },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                shapes = ButtonDefaults.shapes(),
            ) { Text(stringResource(R.string.attachment_export_confirm)) }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                shapes = ButtonDefaults.shapes(),
            ) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}

private fun AttachmentRef.suggestedName(): String = when (this) {
    is AttachmentRef.Remote -> reference.filename
    is AttachmentRef.Embedded -> filename
    is AttachmentRef.Alternatives -> label
}.ifBlank { "attachment" }
