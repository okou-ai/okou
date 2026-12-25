package ai.okou.android.artifacts

import ai.okou.android.CopyFeedbackNotice
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.LocalOkouDarkMode
import ai.okou.android.OkouConfirmationDialog
import ai.okou.android.OkouOutlinedSecureTextField
import ai.okou.android.chat.TrustedPlatformUrls
import ai.okou.android.chat.parseMailtoUri
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.artifacts.R
import ai.okou.android.openMailLink
import ai.okou.android.openWebLink
import ai.okou.android.pageBottomInset
import ai.okou.android.rememberContentReadSkeleton
import ai.okou.android.rememberDestinationActivated
import ai.okou.android.rememberPreparationSkeleton
import ai.okou.android.rememberSystemAnimationScale
import ai.okou.android.showFeedbackFailure
import ai.okou.android.web.LocalAuthenticatedWebOpener
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.ext.SdkExtensions
import android.view.ContextThemeWrapper
import android.view.View
import android.view.ViewGroup
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.clearText
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.RememberObserver
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.pdf.ExperimentalPdfApi
import androidx.pdf.PdfDocument
import androidx.pdf.PdfPasswordException
import androidx.pdf.SandboxedPdfLoader
import androidx.pdf.compose.PdfViewer
import androidx.pdf.compose.rememberPdfViewerState
import androidx.pdf.view.PdfView
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl

private const val PdfZoomLockFactor = 1.02f
private const val PdfMinZoom = 0.5f
private const val PdfMaxZoom = 25.0f

fun pdfFitToWidthZoom(
    viewportWidthPx: Int,
    pageWidthPt: Int,
    minZoom: Float = PdfMinZoom,
    maxZoom: Float = PdfMaxZoom,
): Float? {
    if (viewportWidthPx <= 0 || pageWidthPt <= 0) return null
    return (viewportWidthPx.toFloat() / pageWidthPt.toFloat()).coerceIn(minZoom, maxZoom)
}

fun pdfZoomLocksPaging(
    zoom: Float,
    viewportWidthPx: Int,
    pageWidthPt: Int,
    minZoom: Float = PdfMinZoom,
    maxZoom: Float = PdfMaxZoom,
): Boolean {
    val fitZoom = pdfFitToWidthZoom(viewportWidthPx, pageWidthPt, minZoom, maxZoom) ?: return false
    return zoom > fitZoom * PdfZoomLockFactor
}

internal fun pdfVisiblePageRange(
    pageCount: Int,
    firstVisiblePage: Int,
    visiblePagesCount: Int,
): IntRange {
    if (pageCount <= 0) return IntRange.EMPTY
    val start = firstVisiblePage.coerceIn(0, pageCount - 1)
    val count = visiblePagesCount.coerceAtLeast(1)
    val endInclusive =
        (start.toLong() + count.toLong() - 1L).coerceAtMost((pageCount - 1).toLong()).toInt()
    return start..endInclusive
}

internal class PdfPageWidthCache(private val maxEntries: Int = DefaultMaxEntries) {
    init {
        require(maxEntries > 0) { "maxEntries must be positive" }
    }

    private val lock = Any()
    private val widthsByPage = LinkedHashMap<Int, Int>(16, 0.75f, true)

    suspend fun resolveMaxWidth(pages: IntRange, loadPageWidth: suspend (Int) -> Int): Int {
        if (pages.isEmpty()) return 0
        var maxWidth = 0
        for (page in pages) {
            currentCoroutineContext().ensureActive()
            val cached = synchronized(lock) { widthsByPage[page] }
            val width =
                if (cached != null) {
                    cached
                } else {
                    val loaded =
                        try {
                            loadPageWidth(page)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            0
                        }
                    currentCoroutineContext().ensureActive()
                    if (loaded > 0) {
                        synchronized(lock) {
                            widthsByPage[page] = loaded
                            if (widthsByPage.size > maxEntries) {
                                widthsByPage.keys.firstOrNull()?.let { eldest ->
                                    widthsByPage.remove(eldest)
                                }
                            }
                        }
                        loaded
                    } else {
                        0
                    }
                }
            if (width > maxWidth) {
                maxWidth = width
            }
        }
        currentCoroutineContext().ensureActive()
        return maxWidth
    }

    companion object {
        const val DefaultMaxEntries = 128
    }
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

fun interface PdfDocumentOpener {
    suspend fun open(context: Context, uri: Uri, password: String?): PdfDocument
}

private val SandboxedPdfDocumentOpener = PdfDocumentOpener { context, uri, password ->
    SandboxedPdfLoader(context.applicationContext, Dispatchers.IO).openDocument(uri, password)
}

val LocalPdfDocumentOpener =
    staticCompositionLocalOf<PdfDocumentOpener> {
        SandboxedPdfDocumentOpener
    }

private fun defaultSExtensionVersion(): Int =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        SdkExtensions.getExtensionVersion(Build.VERSION_CODES.S)
    } else {
        0
    }

fun supportsPdfPasswordUnlock(
    sdkInt: Int = Build.VERSION.SDK_INT,
    sExtensionVersion: () -> Int = ::defaultSExtensionVersion,
): Boolean = sdkInt >= 35 || (sdkInt >= Build.VERSION_CODES.R && sExtensionVersion() >= 13)

val LocalPdfPasswordUnlockSupported = staticCompositionLocalOf {
    supportsPdfPasswordUnlock()
}

fun supportsPdfTextSearch(
    sdkInt: Int = Build.VERSION.SDK_INT,
    sExtensionVersion: () -> Int = ::defaultSExtensionVersion,
): Boolean = supportsPdfPasswordUnlock(sdkInt, sExtensionVersion)

val LocalPdfTextSearchSupported = staticCompositionLocalOf { supportsPdfTextSearch() }

sealed interface PdfExternalLink {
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

fun validatePdfExternalLink(uri: Uri): PdfExternalLink? {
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

fun interface PdfExternalLinkLauncher {
    fun launch(context: Context, link: PdfExternalLink): Boolean
}

val LocalPdfExternalLinkLauncher = staticCompositionLocalOf<PdfExternalLinkLauncher?> { null }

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

private data class PdfFindState(val query: String, val results: PdfSearchResults)

@OptIn(ExperimentalPdfApi::class)
@Composable
fun PdfViewerPage(
    source: ViewerMediaSource,
    description: String?,
    modifier: Modifier,
    active: Boolean = true,
    animationScale: Float = rememberSystemAnimationScale(),
    pagingFocus: ViewerPagingFocus = ViewerPagingFocus(),
    chrome: ViewerPageChrome = ViewerPageChrome(),
    onLockPagingChanged: (Boolean) -> Unit = {},
    find: PreviewFindController? = null,
    selectionQuote: PdfSelectionQuoteAction? = null,
) {
    val preview = source.preview
    val model = source.model
    val localState = (source as? ViewerMediaSource.Local)?.file
    val context = LocalContext.current
    val resources = LocalResources.current
    val dark = LocalOkouDarkMode.current
    val scope = rememberCoroutineScope()
    val opener = LocalPdfDocumentOpener.current
    val passwordUnlockSupported = LocalPdfPasswordUnlockSupported.current
    val textSearchSupported = LocalPdfTextSearchSupported.current
    val linkLauncher = LocalPdfExternalLinkLauncher.current
    val authenticatedWebOpener = LocalAuthenticatedWebOpener.current
    val snackbar = chrome.shareSnackbar ?: remember { SnackbarHostState() }
    val currentOnFeedback by rememberUpdatedState(chrome.onFeedback)
    fun reportLinkError(@StringRes messageRes: Int) {
        val report = currentOnFeedback
        if (report != null) {
            report(CopyFeedbackNotice(messageRes, isError = true))
        } else {
            scope.launch { snackbar.showFeedbackFailure(resources.getString(messageRes)) }
        }
    }
    val currentOnLockPagingChanged by rememberUpdatedState(onLockPagingChanged)

    val unavailableLocal = localState is LocalFileState.Unavailable
    val loadingLocal = localState is LocalFileState.Loading
    val localReady =
        (localState as? LocalFileState.Ready)?.file
            ?: (source as? ViewerMediaSource.Artifact)?.localFile
    val unavailable = unavailableLocal || preview?.problem.isImageUnavailable
    val destinationActivated = rememberDestinationActivated()
    val shouldOpen = active && destinationActivated
    val sourceFile = (preview?.content as? ArtifactContent.Pdf)?.source.takeUnless { unavailable }
    val pinnedSource = remember(sourceFile) { sourceFile?.let(::PinnedPdfSource) }?.pinned
    var localFailed by remember(localReady) { mutableStateOf(false) }
    val activeLocal = localReady?.takeUnless { unavailable || localFailed }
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
        suspend fun handleOpenFailure(unreadableLocal: Boolean = false) {
            if (usingLocal && source is ViewerMediaSource.Artifact) {
                localFailed = true
                val fallbackId = source.sourceId ?: preview?.id
                if (fallbackId != null) model?.previewStore?.fallbackFromLocalPdf(fallbackId)
            } else if (unreadableLocal && source is ViewerMediaSource.Local) {
                loadState = PdfDocumentLoadState.LocalUnavailable
            } else {
                if (pinnedSource != null && preview != null) {
                    model?.previewStore?.discardUnreadablePdf(preview.id, pinnedSource)
                }
                loadState = PdfDocumentLoadState.OpenFailed
            }
        }
        val readable = withContext(Dispatchers.IO) { file.isFile && file.canRead() }
        if (!readable) {
            handleOpenFailure(unreadableLocal = true)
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
            handleOpenFailure()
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
                MediaR.string.artifact_preview_unsupported
            activeFile == null && preview?.problem != null -> preview.problem.pdfProblemLabel()
            activeFile == null && sourceFile != null -> R.string.artifact_pdf_open_failed
            source is ViewerMediaSource.Local && activeFile == null && !loadingLocal ->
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
    val readStartedAt = rememberRetainedPreviewReadStart(preview, waitingForContent)
    val startupLoading = chrome.startupLoading
    val contentLoading =
        when {
            startupLoading != null -> waitingForContent && startupLoading
            model == null || usingLocal ->
                rememberPreparationSkeleton(
                    preparing = waitingForContent,
                    preparationScope = localReady,
                )
            else -> rememberContentReadSkeleton(readStartedAt)
        }
    val showSkeleton =
        failureLabel == null &&
            loadState is PdfDocumentLoadState.Loading &&
            (contentLoading || adjacent || showEarlySkeleton)

    val needsViewportFocus =
        pagingFocus.focusForPaging || pagingFocus.onViewportFocusRestored != null
    val label =
        description?.takeIf { it.isNotBlank() } ?: stringResource(MediaR.string.artifact_pdf)
    val pagingModifier =
        Modifier.viewportPagingFocus(
            enabled = needsViewportFocus,
            contentDescription = label,
            pagingActions = pagingFocus.actions,
            focusOnEntry =
                rememberEntryFocusPredicate(
                    pagingFocus.focusForPaging,
                    adjacent,
                    pagingFocus.preserveEntryFocus,
                ),
            onFocusRestored = pagingFocus.onViewportFocusRestored,
        )

    val readyDocument = (loadState as? PdfDocumentLoadState.Ready)?.document
    val searchSupported =
        textSearchSupported && readyDocument != null && readyDocument.pageCount > 0
    BindPreviewFindMode(
        find = find,
        enabled = active && searchSupported,
        mode = PreviewFindMode.NavigateMatches,
    )
    val activeFind = find?.takeIf { active && searchSupported && it.isOpen }
    val findOpen = activeFind != null
    val findQuery = activeFind?.debouncedQuery.orEmpty()
    var pdfFindState by
        remember(readyDocument) { mutableStateOf(PdfFindState("", PdfSearchResults.Empty)) }
    LaunchedEffect(readyDocument, activeFind, findQuery) {
        if (activeFind == null || readyDocument == null || findQuery.isBlank()) {
            pdfFindState = PdfFindState("", PdfSearchResults.Empty)
            if (activeFind != null && activeFind.isOpen && activeFind.debouncedQuery.isBlank()) {
                activeFind.updateStatus(PreviewFindStatus.Idle)
            }
            return@LaunchedEffect
        }
        fun isCurrent(): Boolean = activeFind.isOpen && activeFind.debouncedQuery == findQuery
        if (!isCurrent()) return@LaunchedEffect
        pdfFindState = PdfFindState("", PdfSearchResults.Empty)
        activeFind.updateStatus(PreviewFindStatus.Searching)
        val resultsBuilder = PdfSearchResultsBuilder()
        fun publishFinal() {
            if (!isCurrent()) return
            val finalResults = resultsBuilder.snapshot()
            pdfFindState = PdfFindState(findQuery, finalResults)
            val activeIdx =
                if (finalResults.isEmpty()) 0
                else activeFind.activeMatchIndex.coerceIn(0, finalResults.lastIndex)
            activeFind.updateStatus(
                PreviewFindStatus.Matches(
                    activeIndex = activeIdx,
                    count = finalResults.size,
                    searching = false,
                ),
            )
        }
        try {
            for (chunk in pdfSearchChunks(readyDocument.pageCount)) {
                ensureActive()
                if (!isCurrent()) return@LaunchedEffect
                val chunkPages =
                    withContext(Dispatchers.Default) {
                        val chunkResults = readyDocument.searchDocument(findQuery, chunk)
                        collectPdfSearchChunkPages(chunk, chunkResults)
                    }
                ensureActive()
                if (!isCurrent()) return@LaunchedEffect
                if (chunkPages.isNotEmpty()) {
                    val snapshot = resultsBuilder.appendPages(chunkPages)
                    pdfFindState = PdfFindState(findQuery, snapshot)
                    val activeIdx = activeFind.activeMatchIndex.coerceIn(0, snapshot.lastIndex)
                    activeFind.updateStatus(
                        PreviewFindStatus.Matches(
                            activeIndex = activeIdx,
                            count = snapshot.size,
                            searching = true,
                        ),
                    )
                }
            }
            publishFinal()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            publishFinal()
        }
    }
    val pdfResults =
        if (findOpen && pdfFindState.query == findQuery) pdfFindState.results
        else PdfSearchResults.Empty
    val passwordDialogState =
        (loadState as? PdfDocumentLoadState.PasswordRequired)?.takeIf { it.promptOpen }
    val modalOpen = passwordDialogState != null || pendingExternalLink != null

    val currentActive by rememberUpdatedState(active)
    val currentModalOpen by rememberUpdatedState(modalOpen)
    val currentFindOpen by rememberUpdatedState(findOpen)

    DisposableEffect(active) {
        if (!active) currentOnLockPagingChanged(false)
        onDispose { currentOnLockPagingChanged(false) }
    }
    LaunchedEffect(active, modalOpen, findOpen, readyDocument) {
        if (!active) {
            currentOnLockPagingChanged(false)
        } else if (readyDocument == null) {
            currentOnLockPagingChanged(modalOpen || findOpen)
        }
    }

    BoxWithConstraints(
        modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
            .pageBottomInset()
            .clipToBounds()
            .then(pagingModifier)
            .testTag("artifact_preview_surface"),
        contentAlignment = Alignment.Center,
    ) {
        val viewportWidthPx = constraints.maxWidth
        when {
            failureLabel != null ->
                ViewerReadFailure(
                    failureLabel,
                    chrome.recovery.copy(
                        retry =
                            chrome.recovery.retry?.let { readAgain ->
                                {
                                    localFailed = false
                                    nextOpenRequestId += 1
                                    openRequest =
                                        PdfOpenRequest(nextOpenRequestId, passwordAttempt = false)
                                    readAgain()
                                }
                            },
                    ),
                    Modifier.fillMaxSize(),
                    canRetry =
                        preview?.problem.canRetry &&
                            failureLabel != MediaR.string.artifact_preview_unsupported &&
                            loadState !is PdfDocumentLoadState.PasswordUnsupported,
                )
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
                val pageWidthCache = remember(readyDocument) { PdfPageWidthCache() }
                key(readyDocument, dark) {
                    val pdfState = rememberPdfViewerState()
                    val currentViewportWidthPx by rememberUpdatedState(viewportWidthPx)
                    val currentSelectionQuote by rememberUpdatedState(selectionQuote)
                    val visiblePageRange =
                        pdfVisiblePageRange(
                            pageCount = readyDocument.pageCount,
                            firstVisiblePage = pdfState.firstVisiblePage,
                            visiblePagesCount = pdfState.visiblePagesCount,
                        )
                    var visiblePageWidthPt by remember(readyDocument) { mutableIntStateOf(0) }
                    LaunchedEffect(readyDocument, visiblePageRange) {
                        if (visiblePageRange.isEmpty()) {
                            visiblePageWidthPt = 0
                            return@LaunchedEffect
                        }
                        val widest =
                            pageWidthCache.resolveMaxWidth(visiblePageRange) { page ->
                                readyDocument.getPageInfo(page).width
                            }
                        if (widest > 0) visiblePageWidthPt = widest
                    }
                    LaunchedEffect(pdfState) {
                        snapshotFlow {
                            currentActive &&
                                (currentModalOpen ||
                                    currentFindOpen ||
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
                    PreviewPullClaim(active) {
                        pdfState.firstVisiblePage == 0 && pdfState.firstVisiblePageOffset.y >= 0f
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
                            appendContextMenuComponents = {
                                val action = currentSelectionQuote
                                val rawText = pdfSelectedRawText(pdfState.currentSelection)
                                if (action != null && rawText != null && action.canQuote(rawText)) {
                                    item(
                                        key = PdfQuoteMenuKey,
                                        label = action.label,
                                        contentDescription = action.label,
                                    ) {
                                        val liveAction = currentSelectionQuote
                                        val liveText = pdfSelectedRawText(pdfState.currentSelection)
                                        close()
                                        if (
                                            liveAction != null &&
                                                liveText != null &&
                                                liveAction.canQuote(liveText) &&
                                                liveAction.onQuote(liveText)
                                        ) {
                                            pdfState.clearCurrentSelection()
                                        }
                                    }
                                }
                            },
                            onUrlLinkClicked = { uri ->
                                val validated = validatePdfExternalLink(uri)
                                if (validated != null) {
                                    pendingExternalLink = validated
                                } else {
                                    reportLinkError(R.string.artifact_pdf_link_unsupported)
                                }
                                true
                            },
                        )
                    }
                    val activeMatchIndex = activeFind?.activeMatchIndex ?: 0
                    val navigationEpoch = activeFind?.navigationEpoch ?: 0
                    val scopedHighlights =
                        remember(
                            findOpen,
                            pdfResults,
                            activeMatchIndex,
                            pdfState.firstVisiblePage,
                            pdfState.visiblePagesCount,
                            readyDocument.pageCount,
                        ) {
                            if (!findOpen || pdfResults.isEmpty()) {
                                emptyList()
                            } else {
                                buildScopedPdfHighlights(
                                    results = pdfResults,
                                    activeIndex = activeMatchIndex,
                                    firstVisiblePage = pdfState.firstVisiblePage,
                                    visiblePagesCount = pdfState.visiblePagesCount,
                                    pageCount = readyDocument.pageCount,
                                )
                            }
                        }
                    if (readyDocument.pageCount > 0) {
                        LaunchedEffect(pdfState, scopedHighlights) {
                            pdfState.setHighlights(scopedHighlights)
                        }
                        DisposableEffect(pdfState) {
                            onDispose { pdfState.setHighlights(emptyList()) }
                        }
                    }
                    var lastScrolledQuery by remember(pdfState) { mutableStateOf<String?>(null) }
                    var lastScrolledEpoch by remember(pdfState, findQuery) { mutableIntStateOf(-1) }
                    val targetMatch =
                        if (findOpen && pdfResults.isNotEmpty()) {
                            pdfResults.matchAt(activeMatchIndex.coerceIn(0, pdfResults.lastIndex))
                        } else null
                    LaunchedEffect(pdfState, findOpen, findQuery, targetMatch, navigationEpoch) {
                        if (!findOpen || findQuery.isBlank()) {
                            lastScrolledQuery = null
                            return@LaunchedEffect
                        }
                        if (targetMatch == null) {
                            if (lastScrolledQuery != findQuery) lastScrolledQuery = null
                            return@LaunchedEffect
                        }
                        val shouldScrollInitial = lastScrolledQuery != findQuery
                        val shouldScrollNavigation =
                            navigationEpoch > 0 && navigationEpoch != lastScrolledEpoch
                        if (shouldScrollInitial || shouldScrollNavigation) {
                            pdfMatchCenterPoint(targetMatch)?.let { point ->
                                try {
                                    pdfState.scrollToPosition(point)
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (_: Exception) {
                                    // PdfView can cancel scroll if detached mid-frame.
                                }
                            }
                            lastScrolledQuery = findQuery
                            lastScrolledEpoch = navigationEpoch
                        }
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
                val announceLocked = active && LocalDestinationInteractive.current
                if (!required.promptOpen) {
                    // The same quiet empty state as other previews; Unlock only opens the prompt,
                    // so it is an outline action rather than an amber commit.
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        PreviewEmptyState(
                            icon = UiR.drawable.okou_ic_lock,
                            label = stringResource(R.string.artifact_pdf_password_locked),
                            announce = announceLocked,
                        ) {
                            PreviewOutlineButton(
                                label = stringResource(R.string.artifact_pdf_password_unlock),
                                onClick = { loadState = required.copy(promptOpen = true) },
                                modifier = Modifier.testTag("artifact_pdf_unlock_button"),
                            )
                        }
                    }
                }
            }
            showSkeleton -> {
                ViewerLoadingSkeleton(
                    ratio = PdfSkeletonAspectRatio,
                    animationScale = if (adjacent) 0f else animationScale,
                    announce = contentLoading && destinationActivated,
                    loadingLabel = MediaR.string.artifact_pdf_loading,
                    tag = "artifact_pdf_loading_skeleton",
                )
            }
        }

        val feedback =
            resolveViewerActionFeedback(
                sharing = chrome.sharing,
                saveResult = chrome.saveResult,
                fallbackMessage =
                    if (failureLabel == null && readyDocument != null) {
                        preview?.problem?.pdfProblemLabel()
                    } else null,
                opening = chrome.opening,
            )
        ViewerActionFeedbackOverlay(
            feedback = feedback,
            snackbar = snackbar,
            modifier = Modifier.align(Alignment.BottomCenter),
        )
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
            confirm = stringResource(UiR.string.okou_action_open),
            onDismiss = { pendingExternalLink = null },
            onConfirm = {
                pendingExternalLink = null
                val opened =
                    if (linkLauncher != null) {
                        linkLauncher.launch(context, link)
                    } else {
                        when (link) {
                            is PdfExternalLink.Web ->
                                openWebLink(context, link.url, authenticatedWebOpener)
                            is PdfExternalLink.Mail -> openMailLink(context, link.uri)
                        }
                    }
                if (!opened) {
                    reportLinkError(
                        when (link) {
                            is PdfExternalLink.Web -> UiR.string.browser_unavailable
                            is PdfExternalLink.Mail -> UiR.string.mail_app_unavailable
                        },
                    )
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
            OkouOutlinedSecureTextField(
                state = state,
                label = stringResource(UiR.string.okou_label_password),
                modifier = Modifier.testTag("artifact_pdf_password_input"),
                enabled = enabled,
                trailingIcon = {
                    IconButton(onClick = { shown = !shown }, enabled = enabled) {
                        Icon(
                            painterResource(
                                if (visible) UiR.drawable.okou_ic_visibility_off
                                else UiR.drawable.okou_ic_visibility,
                            ),
                            stringResource(
                                if (visible) UiR.string.browser_input_hide_password
                                else UiR.string.browser_input_show_password,
                            ),
                        )
                    }
                },
                supportingText = errorText,
                isError = errorText != null,
                textObfuscationMode =
                    if (visible) TextObfuscationMode.Visible else TextObfuscationMode.Hidden,
                keyboardOptions =
                    KeyboardOptions(
                        keyboardType = KeyboardType.Password,
                        autoCorrectEnabled = false,
                        imeAction = ImeAction.Done,
                    ),
                onKeyboardAction = { submit() },
            )
        }
    }
}

@StringRes
private fun ArtifactProblem.pdfProblemLabel(): Int =
    when (this) {
        ArtifactProblem.Denied -> MediaR.string.artifact_access_denied
        ArtifactProblem.Missing -> MediaR.string.artifact_preview_source_unavailable
        ArtifactProblem.Unsupported -> MediaR.string.artifact_preview_unsupported
        ArtifactProblem.Temporary -> R.string.artifact_pdf_load_failed
        ArtifactProblem.Unavailable -> R.string.artifact_pdf_unavailable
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
