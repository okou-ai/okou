package ai.okou.android.artifacts

import ai.okou.android.ContentReadFailure
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.LocalOkouDarkMode
import ai.okou.android.OkouConfirmationDialog
import ai.okou.android.OkouFormFieldSupport
import ai.okou.android.R
import ai.okou.android.chat.TrustedPlatformUrls
import ai.okou.android.chat.parseMailtoUri
import ai.okou.android.okouFormInputStyle
import ai.okou.android.openMailLink
import ai.okou.android.openWebLink
import ai.okou.android.rememberContentReadSkeleton
import ai.okou.android.rememberDestinationActivated
import ai.okou.android.rememberPreparationSkeleton
import ai.okou.android.rememberSystemAnimationScale
import ai.okou.android.showFeedbackResult
import ai.okou.android.state.rememberImageViewerExpanded
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.ext.SdkExtensions
import android.view.ContextThemeWrapper
import android.view.View
import android.view.ViewGroup
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.clearText
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextFieldLabelPosition
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.RememberObserver
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.pdf.ExperimentalPdfApi
import androidx.pdf.PdfDocument
import androidx.pdf.PdfPasswordException
import androidx.pdf.SandboxedPdfLoader
import androidx.pdf.compose.PdfViewer
import androidx.pdf.compose.rememberPdfViewerState
import androidx.pdf.view.PdfView
import java.io.Closeable
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl

private const val PdfSkeletonAspectRatio = 3f / 4f
private const val PdfZoomLockFactor = 1.02f
private const val PdfMinZoom = 0.5f
private const val PdfMaxZoom = 25.0f

internal fun pdfFitToWidthZoom(
    viewportWidthPx: Int,
    pageWidthPt: Int,
    minZoom: Float = PdfMinZoom,
    maxZoom: Float = PdfMaxZoom,
): Float? {
    if (viewportWidthPx <= 0 || pageWidthPt <= 0) return null
    return (viewportWidthPx.toFloat() / pageWidthPt.toFloat()).coerceIn(minZoom, maxZoom)
}

internal fun pdfZoomLocksPaging(
    zoom: Float,
    viewportWidthPx: Int,
    pageWidthPt: Int,
    minZoom: Float = PdfMinZoom,
    maxZoom: Float = PdfMaxZoom,
): Boolean {
    val fitZoom = pdfFitToWidthZoom(viewportWidthPx, pageWidthPt, minZoom, maxZoom) ?: return false
    return zoom > fitZoom * PdfZoomLockFactor
}

private class PinnedPdfSource(val source: ArtifactPdfFile) : RememberObserver {
    private val pin: Closeable? = source.pin()

    val pinned: ArtifactPdfFile?
        get() = source.takeIf { pin != null }

    override fun onRemembered() = Unit

    override fun onForgotten() {
        pin?.close()
    }

    override fun onAbandoned() {
        pin?.close()
    }
}

internal fun interface PdfDocumentOpener {
    suspend fun open(context: Context, uri: Uri, password: String?): PdfDocument
}

private val SandboxedPdfDocumentOpener = PdfDocumentOpener { context, uri, password ->
    SandboxedPdfLoader(context.applicationContext, Dispatchers.IO).openDocument(uri, password)
}

internal val LocalPdfDocumentOpener =
    staticCompositionLocalOf<PdfDocumentOpener> {
        SandboxedPdfDocumentOpener
    }

internal fun supportsPdfPasswordUnlock(
    sdkInt: Int = Build.VERSION.SDK_INT,
    sExtensionVersion: () -> Int = {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            SdkExtensions.getExtensionVersion(Build.VERSION_CODES.S)
        } else {
            0
        }
    },
): Boolean = sdkInt >= 35 || (sdkInt >= Build.VERSION_CODES.R && sExtensionVersion() >= 13)

internal val LocalPdfPasswordUnlockSupported = staticCompositionLocalOf {
    supportsPdfPasswordUnlock()
}

internal sealed interface PdfExternalLink {
    val displayDestination: String

    data class Web(val url: HttpUrl) : PdfExternalLink {
        override val displayDestination: String
            get() = url.toString()
    }

    data class Mail(val uri: String, val recipient: String) : PdfExternalLink {
        override val displayDestination: String
            get() = recipient.ifBlank { uri.removePrefix("mailto:") }
    }
}

internal fun validatePdfExternalLink(uri: Uri): PdfExternalLink? {
    val raw = uri.toString().trim()
    if (raw.isEmpty()) return null
    if (raw.startsWith("mailto:", ignoreCase = true)) {
        val parsed = parseMailtoUri(raw) ?: return null
        val recipient = parsed.removePrefix("mailto:").substringBefore('?')
        return PdfExternalLink.Mail(parsed, recipient)
    }
    val parsed = TrustedPlatformUrls.parseHttpUrl(raw) ?: return null
    return PdfExternalLink.Web(parsed.url)
}

internal fun interface PdfExternalLinkLauncher {
    fun launch(context: Context, link: PdfExternalLink): Boolean
}

internal val LocalPdfExternalLinkLauncher =
    staticCompositionLocalOf<PdfExternalLinkLauncher> {
        PdfExternalLinkLauncher { context, link ->
            when (link) {
                is PdfExternalLink.Web -> openWebLink(context, link.url)
                is PdfExternalLink.Mail -> openMailLink(context, link.uri)
            }
        }
    }

private sealed interface PdfDocumentLoadState {
    data object Loading : PdfDocumentLoadState

    class Ready(val document: PdfDocument) : PdfDocumentLoadState

    data class PasswordRequired(
        val wrongAttempt: Boolean,
        val promptOpen: Boolean,
        val submitting: Boolean = false,
    ) : PdfDocumentLoadState

    data object PasswordUnsupported : PdfDocumentLoadState

    data object LocalUnavailable : PdfDocumentLoadState

    data object OpenFailed : PdfDocumentLoadState
}

private data class PdfOpenRequest(
    val id: Int,
    val passwordAttempt: Boolean,
)

@Composable
internal fun ArtifactPdfViewer(
    preview: ArtifactPreviewState,
    model: ArtifactCatalogModel,
    wide: Boolean,
    @StringRes backLabel: Int,
    onBack: () -> Unit,
    saveEnabled: Boolean,
    onSave: (() -> Unit)?,
    saveResult: ArtifactSaveResult?,
    onShare: (() -> Unit)?,
    sharing: Boolean,
    shareSnackbar: SnackbarHostState,
    links: ArtifactLinkActions?,
    onSource: (() -> Unit)?,
    restoreSourceFocus: Boolean,
    onSourceFocusRestored: () -> Unit,
    scopeTitle: String?,
    startupLoading: Boolean? = null,
    startupBackFocus: ArtifactPreviewBackFocus? = null,
) {
    var expanded by rememberImageViewerExpanded()
    val animationScale = rememberSystemAnimationScale()
    ImageViewerSurface(
        wide,
        expanded,
        { expanded = it },
        onBack,
        toolbar = { fullWindow, toggle ->
            ImageViewerToolbar(
                backLabel,
                onBack,
                wide,
                fullWindow,
                toggle,
                saveEnabled,
                onSave,
                onShare,
                onSource,
                links,
                restoreSourceFocus,
                onSourceFocusRestored,
                scopeTitle = scopeTitle,
                imageActions = false,
                wideDetailInset = false,
                startupBackFocus = startupBackFocus,
            )
        },
    ) { modifier ->
        PdfViewerPage(
            preview = preview,
            model = model,
            description = preview.item?.title,
            modifier = modifier,
            active = true,
            animationScale = animationScale,
            preserveEntryFocus = { restoreSourceFocus || startupBackFocus?.isFocused == true },
            onViewportFocusRestored =
                onSourceFocusRestored.takeIf {
                    restoreSourceFocus &&
                        preview.hasReadResult &&
                        onSave == null &&
                        onSource == null &&
                        links == null
                },
            saveResult = saveResult,
            shareSnackbar = shareSnackbar,
            sharing = sharing,
            startupLoading = startupLoading,
        )
    }
}

@Composable
internal fun ArtifactPdfStartupPlaceholder(loading: Boolean, modifier: Modifier) {
    BoxWithConstraints(
        modifier.background(MaterialTheme.colorScheme.surface),
        contentAlignment = Alignment.Center,
    ) {
        if (loading) {
            ViewerLoadingSkeleton(
                ratio = PdfSkeletonAspectRatio,
                animationScale = rememberSystemAnimationScale(),
                announce = LocalDestinationInteractive.current,
                loadingLabel = R.string.artifact_pdf_loading,
                tag = "artifact_pdf_loading_skeleton",
            )
        }
    }
}

@OptIn(ExperimentalPdfApi::class)
@Composable
internal fun PdfViewerPage(
    preview: ArtifactPreviewState?,
    model: ArtifactCatalogModel?,
    description: String?,
    modifier: Modifier,
    active: Boolean = true,
    animationScale: Float = rememberSystemAnimationScale(),
    localFile: File? = null,
    unavailableLocal: Boolean = false,
    pagingActions: List<CustomAccessibilityAction> = emptyList(),
    focusForPaging: Boolean = pagingActions.isNotEmpty(),
    preserveEntryFocus: () -> Boolean = { false },
    onViewportFocusRestored: (() -> Unit)? = null,
    saveResult: ArtifactSaveResult? = null,
    shareSnackbar: SnackbarHostState? = null,
    sharing: Boolean = false,
    startupLoading: Boolean? = null,
    onLocalFileFailed: (() -> Unit)? = null,
    onLockPagingChanged: (Boolean) -> Unit = {},
) {
    val context = LocalContext.current
    val dark = LocalOkouDarkMode.current
    val scope = rememberCoroutineScope()
    val opener = LocalPdfDocumentOpener.current
    val passwordUnlockSupported = LocalPdfPasswordUnlockSupported.current
    val linkLauncher = LocalPdfExternalLinkLauncher.current
    val snackbar = shareSnackbar ?: remember { SnackbarHostState() }
    val browserUnavailable = stringResource(R.string.browser_unavailable)
    val mailAppUnavailable = stringResource(R.string.mail_app_unavailable)
    val linkUnsupported = stringResource(R.string.artifact_pdf_link_unsupported)
    val currentOnLocalFileFailed by rememberUpdatedState(onLocalFileFailed)
    val currentOnLockPagingChanged by rememberUpdatedState(onLockPagingChanged)

    val unavailable = unavailableLocal || preview?.problem.isImageUnavailable
    val destinationActivated = rememberDestinationActivated()
    val shouldOpen = active && destinationActivated
    val sourceFile = (preview?.content as? ArtifactContent.Pdf)?.source.takeUnless { unavailable }
    val pinnedSource = remember(sourceFile) { sourceFile?.let(::PinnedPdfSource) }?.pinned
    var localFailed by remember(localFile) { mutableStateOf(false) }
    val activeLocal = localFile?.takeUnless { unavailable || localFailed }
    val activeFile = (activeLocal ?: pinnedSource?.file).takeUnless { unavailable }
    val usingLocal = activeLocal != null && activeFile === activeLocal
    val documentKey: Any? =
        when {
            !shouldOpen || activeFile == null -> null
            usingLocal -> activeFile.path
            pinnedSource != null -> pinnedSource
            else -> null
        }

    var nextOpenRequestId by remember(documentKey, opener) { mutableStateOf(0) }
    var openRequest by
        remember(documentKey, opener) {
            mutableStateOf<PdfOpenRequest?>(PdfOpenRequest(0, passwordAttempt = false))
        }
    val pendingPassword = remember(documentKey, opener) { AtomicReference<String?>(null) }
    var loadState by
        remember(documentKey, opener) {
            mutableStateOf<PdfDocumentLoadState>(PdfDocumentLoadState.Loading)
        }
    val documentHolder = remember(documentKey, opener) { AtomicReference<PdfDocument?>(null) }
    val disposed = remember(documentKey, opener) { AtomicBoolean(false) }
    var pendingExternalLink by remember(documentKey) { mutableStateOf<PdfExternalLink?>(null) }

    // Remembered before PdfViewer so PdfView detaches before document.close() runs on dispose.
    DisposableEffect(documentKey, opener) {
        onDispose {
            disposed.set(true)
            documentHolder.getAndSet(null)?.close()
        }
    }

    LaunchedEffect(documentKey, opener, openRequest, passwordUnlockSupported) {
        val request = openRequest ?: return@LaunchedEffect
        val file = activeFile
        val password = pendingPassword.getAndSet(null)
        if (file == null || !shouldOpen) {
            documentHolder.getAndSet(null)?.close()
            loadState = PdfDocumentLoadState.Loading
            return@LaunchedEffect
        }
        if (!request.passwordAttempt) {
            loadState = PdfDocumentLoadState.Loading
        }
        val readable = withContext(Dispatchers.IO) { file.isFile && file.canRead() }
        if (!readable) {
            if (usingLocal && (model != null || preview != null)) {
                localFailed = true
                currentOnLocalFileFailed?.invoke()
                    ?: preview?.let { model?.fallbackFromLocalPdf(it.id) }
            } else if (preview == null && model == null) {
                loadState = PdfDocumentLoadState.LocalUnavailable
            } else {
                if (pinnedSource != null && preview != null) {
                    model?.discardUnreadablePdf(preview.id, pinnedSource)
                }
                loadState = PdfDocumentLoadState.OpenFailed
            }
            return@LaunchedEffect
        }
        var opened: PdfDocument? = null
        try {
            opened = opener.open(context, Uri.fromFile(file), password)
            ensureActive()
            documentHolder.getAndSet(opened)?.close()
            if (disposed.get()) {
                documentHolder.getAndSet(null)?.close()
                opened = null
                return@LaunchedEffect
            }
            loadState = PdfDocumentLoadState.Ready(opened)
            opened = null
        } catch (cancelled: CancellationException) {
            opened?.close()
            throw cancelled
        } catch (_: PdfPasswordException) {
            opened?.close()
            loadState =
                if (passwordUnlockSupported) {
                    PdfDocumentLoadState.PasswordRequired(
                        wrongAttempt = request.passwordAttempt,
                        promptOpen = true,
                        submitting = false,
                    )
                } else {
                    PdfDocumentLoadState.PasswordUnsupported
                }
        } catch (_: Exception) {
            opened?.close()
            if (usingLocal && (model != null || preview != null)) {
                localFailed = true
                currentOnLocalFileFailed?.invoke()
                    ?: preview?.let { model?.fallbackFromLocalPdf(it.id) }
            } else {
                if (pinnedSource != null && preview != null) {
                    model?.discardUnreadablePdf(preview.id, pinnedSource)
                }
                loadState = PdfDocumentLoadState.OpenFailed
            }
        }
    }

    val failureLabel =
        when {
            unavailableLocal || loadState is PdfDocumentLoadState.LocalUnavailable ->
                R.string.artifact_pdf_unavailable
            unavailable -> preview?.problem?.pdfProblemLabel()
            activeFile == null &&
                preview?.content != null &&
                preview.content !is ArtifactContent.Pdf &&
                preview.content !is ArtifactContent.PreparedPdf &&
                preview.content !is ArtifactContent.LocalPdf ->
                R.string.artifact_preview_unsupported
            activeFile == null && preview?.problem != null -> preview.problem.pdfProblemLabel()
            activeFile == null && sourceFile != null -> R.string.artifact_pdf_open_failed
            preview == null && model == null && activeFile == null ->
                R.string.artifact_pdf_unavailable
            loadState is PdfDocumentLoadState.PasswordUnsupported ->
                R.string.artifact_pdf_password_unsupported
            loadState is PdfDocumentLoadState.OpenFailed -> R.string.artifact_pdf_open_failed
            else -> null
        }

    val adjacent = !active
    val showEarlySkeleton = remember { adjacent }
    val waitingForContent =
        !adjacent && failureLabel == null && loadState is PdfDocumentLoadState.Loading
    val contentLoading =
        when {
            startupLoading != null -> waitingForContent && startupLoading
            model == null || usingLocal ->
                rememberPreparationSkeleton(
                    preparing = waitingForContent,
                    preparationScope = localFile,
                )
            else -> rememberContentReadSkeleton(preview?.readStartedAt.takeIf { waitingForContent })
        }
    val showSkeleton =
        failureLabel == null &&
            loadState is PdfDocumentLoadState.Loading &&
            (contentLoading || adjacent || showEarlySkeleton)

    val needsViewportFocus = focusForPaging || onViewportFocusRestored != null
    val pagingModifier =
        if (needsViewportFocus) {
            val focus = remember { FocusRequester() }
            val label =
                description?.takeIf { it.isNotBlank() } ?: stringResource(R.string.artifact_pdf)
            val focusOnEntry: (() -> Boolean)? =
                if (!focusForPaging || remember(adjacent) { preserveEntryFocus() }) null
                else ({ !preserveEntryFocus() })
            if (focusOnEntry != null) {
                LaunchedWhenInteractive(focus) {
                    if (focusOnEntry()) focus.requestFocus()
                }
            }
            if (onViewportFocusRestored != null) {
                LaunchedWhenInteractive(focus) {
                    if (focus.requestFocus()) onViewportFocusRestored()
                }
            }
            Modifier.focusRequester(focus).focusable().semantics {
                contentDescription = label
                if (pagingActions.isNotEmpty()) customActions = pagingActions
            }
        } else Modifier

    val readyDocument = (loadState as? PdfDocumentLoadState.Ready)?.document
    val passwordDialogState =
        (loadState as? PdfDocumentLoadState.PasswordRequired)?.takeIf { it.promptOpen }
    val modalOpen = passwordDialogState != null || pendingExternalLink != null

    DisposableEffect(active) {
        if (!active) currentOnLockPagingChanged(false)
        onDispose { currentOnLockPagingChanged(false) }
    }
    LaunchedEffect(active, modalOpen, readyDocument) {
        if (!active) {
            currentOnLockPagingChanged(false)
        } else if (readyDocument == null) {
            currentOnLockPagingChanged(modalOpen)
        }
    }

    BoxWithConstraints(
        modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
            .clipToBounds()
            .then(pagingModifier)
            .testTag("artifact_preview_surface"),
        contentAlignment = Alignment.Center,
    ) {
        val viewportWidthPx = constraints.maxWidth
        when {
            failureLabel != null -> ContentReadFailure(failureLabel, Modifier.fillMaxSize())
            readyDocument != null -> {
                val pdfContext =
                    remember(context, dark) {
                        ContextThemeWrapper(
                            context,
                            if (dark) R.style.Theme_Okou_PdfViewer_Dark
                            else R.style.Theme_Okou_PdfViewer_Light,
                        )
                    }
                val hostView = LocalView.current
                key(readyDocument, dark) {
                    val pdfState = rememberPdfViewerState()
                    val currentViewportWidthPx by rememberUpdatedState(viewportWidthPx)
                    var visiblePageWidthPt by remember(readyDocument) { mutableStateOf(0) }
                    LaunchedEffect(
                        readyDocument,
                        pdfState.firstVisiblePage,
                        pdfState.visiblePagesCount,
                    ) {
                        val pageCount = readyDocument.pageCount
                        if (pageCount <= 0) {
                            visiblePageWidthPt = 0
                            return@LaunchedEffect
                        }
                        val start = pdfState.firstVisiblePage.coerceIn(0, pageCount - 1)
                        val count = pdfState.visiblePagesCount.coerceAtLeast(1)
                        val endExclusive = (start + count).coerceAtMost(pageCount)
                        val widest =
                            try {
                                var maxWidth = 0
                                for (page in start until endExclusive) {
                                    maxWidth =
                                        maxOf(maxWidth, readyDocument.getPageInfo(page).width)
                                }
                                maxWidth
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                0
                            }
                        if (widest > 0) visiblePageWidthPt = widest
                    }
                    LaunchedEffect(pdfState, active, modalOpen) {
                        snapshotFlow {
                            active &&
                                (modalOpen ||
                                    pdfZoomLocksPaging(
                                        zoom = pdfState.zoom,
                                        viewportWidthPx = currentViewportWidthPx,
                                        pageWidthPt = visiblePageWidthPt,
                                    ) ||
                                    pdfState.currentSelection != null)
                        }
                            .distinctUntilChanged()
                            .collect { locked -> currentOnLockPagingChanged(locked) }
                    }
                    CompositionLocalProvider(LocalContext provides pdfContext) {
                        PdfViewer(
                            pdfDocument = readyDocument,
                            state = pdfState,
                            modifier = Modifier.fillMaxSize().testTag("artifact_pdf_surface"),
                            isFormFillingEnabled = false,
                            isImageSelectionEnabled = false,
                            minZoom = PdfMinZoom,
                            maxZoom = PdfMaxZoom,
                            onUrlLinkClicked = { uri ->
                                val validated = validatePdfExternalLink(uri)
                                if (validated != null) {
                                    pendingExternalLink = validated
                                } else {
                                    scope.launch { snackbar.showFeedbackResult(linkUnsupported) }
                                }
                                true
                            },
                        )
                    }
                    // PdfView only mounts after async open completes, so its per-page Parcelable
                    // state can never restore across recreation and otherwise grows with page
                    // count.
                    DisposableEffect(readyDocument, dark, hostView) {
                        disablePdfViewStateSaving(hostView)
                        onDispose {}
                    }
                }
            }
            loadState is PdfDocumentLoadState.PasswordRequired -> {
                val required = loadState as PdfDocumentLoadState.PasswordRequired
                if (!required.promptOpen) {
                    Column(
                        Modifier.fillMaxSize().padding(horizontal = 24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Text(
                            stringResource(R.string.artifact_pdf_password_locked),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                            style = MaterialTheme.typography.bodyLarge,
                        )
                        Spacer(Modifier.height(12.dp))
                        FilledTonalButton(
                            onClick = { loadState = required.copy(promptOpen = true) },
                            modifier =
                                Modifier.heightIn(min = 48.dp)
                                    .testTag("artifact_pdf_unlock_button"),
                        ) {
                            Text(stringResource(R.string.artifact_pdf_password_unlock))
                        }
                    }
                }
            }
            showSkeleton -> {
                ViewerLoadingSkeleton(
                    ratio = PdfSkeletonAspectRatio,
                    animationScale = if (adjacent) 0f else animationScale,
                    announce = contentLoading && destinationActivated,
                    loadingLabel = R.string.artifact_pdf_loading,
                    tag = "artifact_pdf_loading_skeleton",
                )
            }
        }

        val feedback =
            if (sharing) R.string.artifact_share_preparing
            else
                when (saveResult) {
                    ArtifactSaveResult.Saving -> R.string.artifact_saving
                    ArtifactSaveResult.Denied -> R.string.artifact_save_denied
                    ArtifactSaveResult.Failed -> R.string.artifact_save_failed
                    ArtifactSaveResult.Saved,
                    null ->
                        if (failureLabel == null && readyDocument != null) {
                            preview?.problem?.pdfProblemLabel()
                                ?: R.string.artifact_preview_only.takeIf {
                                    preview?.access?.previewOnly == true
                                }
                        } else null
                }
        Column(
            Modifier.align(Alignment.BottomCenter),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (feedback != null) {
                Surface(
                    modifier = Modifier.padding(16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                    shape = RoundedCornerShape(4.dp),
                ) {
                    Text(
                        stringResource(feedback),
                        Modifier.padding(horizontal = 12.dp, vertical = 8.dp).semantics {
                            liveRegion = LiveRegionMode.Polite
                        },
                        textAlign = TextAlign.Center,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
            ArtifactActionFeedback(snackbar)
        }
    }

    if (passwordDialogState != null) {
        PdfPasswordDialog(
            wrongAttempt = passwordDialogState.wrongAttempt,
            submitting = passwordDialogState.submitting,
            onClearError = {
                val current = loadState as? PdfDocumentLoadState.PasswordRequired
                if (current != null && current.wrongAttempt && !current.submitting) {
                    loadState = current.copy(wrongAttempt = false)
                }
            },
            onDismiss = {
                pendingPassword.set(null)
                openRequest = null
                loadState =
                    PdfDocumentLoadState.PasswordRequired(
                        wrongAttempt = false,
                        promptOpen = false,
                        submitting = false,
                    )
            },
            onSubmit = { submitted ->
                pendingPassword.set(submitted)
                loadState =
                    PdfDocumentLoadState.PasswordRequired(
                        wrongAttempt = false,
                        promptOpen = true,
                        submitting = true,
                    )
                nextOpenRequestId += 1
                openRequest = PdfOpenRequest(id = nextOpenRequestId, passwordAttempt = true)
            },
        )
    }

    pendingExternalLink?.let { link ->
        OkouConfirmationDialog(
            title = stringResource(R.string.artifact_pdf_link_title),
            confirm = stringResource(R.string.artifact_pdf_link_open),
            onDismiss = { pendingExternalLink = null },
            onConfirm = {
                pendingExternalLink = null
                if (!linkLauncher.launch(context, link)) {
                    val failure =
                        when (link) {
                            is PdfExternalLink.Web -> browserUnavailable
                            is PdfExternalLink.Mail -> mailAppUnavailable
                        }
                    scope.launch { snackbar.showFeedbackResult(failure) }
                }
            },
        ) {
            Text(link.displayDestination)
        }
    }
}

@Composable
private fun PdfPasswordDialog(
    wrongAttempt: Boolean,
    submitting: Boolean,
    onClearError: () -> Unit,
    onDismiss: () -> Unit,
    onSubmit: (String) -> Unit,
) {
    val state = remember { TextFieldState() }
    var shown by remember { mutableStateOf(false) }
    val currentOnClearError by rememberUpdatedState(onClearError)
    LaunchedEffect(submitting) { if (submitting) shown = false }
    LaunchedEffect(state.text.isNotEmpty(), wrongAttempt) {
        if (wrongAttempt && state.text.isNotEmpty()) currentOnClearError()
    }
    DisposableEffect(Unit) { onDispose { state.clearText() } }
    val errorText =
        if (wrongAttempt) stringResource(R.string.artifact_pdf_password_incorrect) else null
    val enabled = !submitting
    val visible = enabled && shown
    fun submit() {
        if (submitting) return
        val value = state.text.toString()
        if (value.isEmpty()) return
        state.clearText()
        shown = false
        onSubmit(value)
    }
    OkouConfirmationDialog(
        title = stringResource(R.string.artifact_pdf_password_title),
        confirm = stringResource(R.string.artifact_pdf_password_unlock),
        onDismiss = {
            state.clearText()
            shown = false
            onDismiss()
        },
        onConfirm = ::submit,
        confirmEnabled = enabled && state.text.isNotEmpty(),
        confirmPending = submitting,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.artifact_pdf_password_message))
            OutlinedSecureTextField(
                state = state,
                modifier =
                    Modifier.fillMaxWidth()
                        .semantics { errorText?.let { error(it) } }
                        .testTag("artifact_pdf_password_input"),
                enabled = enabled,
                textStyle = okouFormInputStyle(),
                labelPosition = TextFieldLabelPosition.Above(),
                label = { Text(stringResource(R.string.artifact_pdf_password_label)) },
                isError = errorText != null,
                supportingText = {
                    OkouFormFieldSupport(errorText, MaterialTheme.colorScheme.error)
                },
                textObfuscationMode =
                    if (visible) TextObfuscationMode.Visible else TextObfuscationMode.Hidden,
                keyboardOptions =
                    KeyboardOptions(
                        keyboardType = KeyboardType.Password,
                        autoCorrectEnabled = false,
                        imeAction = ImeAction.Done,
                    ),
                onKeyboardAction = { submit() },
                trailingIcon = {
                    IconButton(onClick = { shown = !shown }, enabled = enabled) {
                        Icon(
                            painterResource(
                                if (visible) R.drawable.ic_visibility_off
                                else R.drawable.ic_visibility,
                            ),
                            stringResource(
                                if (visible) R.string.browser_input_hide_password
                                else R.string.browser_input_show_password,
                            ),
                        )
                    }
                },
            )
        }
    }
}

@StringRes
private fun ArtifactProblem.pdfProblemLabel(): Int =
    when (this) {
        ArtifactProblem.Denied -> R.string.artifact_access_denied
        ArtifactProblem.Missing -> R.string.artifact_pdf_unavailable
        ArtifactProblem.Unsupported -> R.string.artifact_preview_unsupported
        ArtifactProblem.Temporary,
        ArtifactProblem.Unavailable,
        ArtifactProblem.OriginalUnavailable -> R.string.artifact_pdf_load_failed
    }

private fun disablePdfViewStateSaving(view: View) {
    if (view is PdfView) {
        view.isSaveEnabled = false
        view.isSaveFromParentEnabled = false
        return
    }
    if (view is ViewGroup) {
        for (index in 0 until view.childCount) {
            disablePdfViewStateSaving(view.getChildAt(index))
        }
    }
}
