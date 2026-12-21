package ai.okou.android.artifacts

import ai.okou.android.CopyFeedbackNotice
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouTheme
import ai.okou.android.state.SavedStatePolicy
import ai.okou.android.web.AuthenticatedWebOpener
import ai.okou.android.web.LocalAuthenticatedWebOpener
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Parcelable
import android.text.TextPaint
import androidx.activity.ComponentActivity
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.core.os.BundleCompat
import androidx.lifecycle.ViewModelStore
import androidx.pdf.PdfDocument
import androidx.pdf.PdfPasswordException
import androidx.pdf.content.ExternalLink
import androidx.pdf.view.PdfView
import androidx.test.platform.app.InstrumentationRegistry
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.lang.reflect.Field
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    application = ArtifactsTestApplication::class,
    qualifiers = "en-rUS-w412dp-h892dp-mdpi",
)
internal class ArtifactPdfViewerTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()

    private fun pdfHandle(name: String, content: String = "%PDF-1.7", pages: Int = 2) =
        temporary.tempPdf(name, content).let {
            it to FakePdfDocumentHandle(Uri.fromFile(it), pages)
        }

    private fun localSource(file: File) = ViewerMediaSource.Local(LocalFileState.Ready(file))

    private fun pdfItem(id: String, title: String) = ArtifactItem(id, title, ArtifactKind.Pdf, null)

    private fun problemState(item: ArtifactItem, problem: ArtifactProblem) =
        ArtifactPreviewState(item.id, item = item, problem = problem)

    private fun pdfPreview(
        item: ArtifactItem,
        file: File,
        key: String,
        pin: () -> Closeable? = { Closeable {} },
    ) =
        ArtifactPreviewState(
            item.id,
            item = item,
            content = ArtifactContent.Pdf(ArtifactPdfFile(file, key, pin, discardUnreadable = {})),
        )

    private fun showPdf(
        source: () -> ViewerMediaSource,
        description: String,
        opener: (suspend (Uri, String?) -> PdfDocument)? = null,
        unlock: Boolean? = null,
        launcher: ((PdfExternalLink) -> Boolean)? = null,
        authenticatedWebOpener: AuthenticatedWebOpener? = null,
        interactive: (() -> Boolean)? = null,
        dark: (() -> Boolean)? = null,
        visible: () -> Boolean = { true },
        onLockPaging: (Boolean) -> Unit = {},
        chrome: @Composable () -> ViewerPageChrome = { ViewerPageChrome() },
        attachDisplay: Boolean = true,
    ) {
        if (attachDisplay) attachRobolectricDisplay(compose.activity)
        val documentOpener = opener?.let { fn -> PdfDocumentOpener { _, u, p -> fn(u, p) } }
        val linkLauncher = launcher?.let { fn -> PdfExternalLinkLauncher { _, link -> fn(link) } }
        compose.setContent {
            val locals = buildList {
                if (interactive != null) add(LocalDestinationInteractive provides interactive())
                if (documentOpener != null) add(LocalPdfDocumentOpener provides documentOpener)
                if (unlock != null) add(LocalPdfPasswordUnlockSupported provides unlock)
                if (linkLauncher != null) add(LocalPdfExternalLinkLauncher provides linkLauncher)
                if (authenticatedWebOpener != null) {
                    add(LocalAuthenticatedWebOpener provides authenticatedWebOpener)
                }
            }
            val body: @Composable () -> Unit = {
                CompositionLocalProvider(*locals.toTypedArray()) {
                    if (visible()) {
                        PdfViewerPage(
                            source(),
                            description,
                            Modifier.fillMaxSize(),
                            active = true,
                            onLockPagingChanged = onLockPaging,
                            chrome = chrome(),
                        )
                    }
                }
            }
            if (dark != null) OkouTheme(dark = dark(), content = body)
            else OkouTheme(content = body)
        }
    }

    private fun openReadyPdf(
        name: String,
        content: String = "%PDF-1.7",
        pages: Int = 2,
        launcher: ((PdfExternalLink) -> Boolean)? = null,
        authenticatedWebOpener: AuthenticatedWebOpener? = null,
        dark: (() -> Boolean)? = null,
        visible: () -> Boolean = { true },
        chrome: @Composable () -> ViewerPageChrome = { ViewerPageChrome() },
    ): FakePdfDocumentHandle {
        val (file, handle) = pdfHandle(name, content, pages)
        showPdf(
            { localSource(file) },
            name,
            opener = { _, _ -> handle.document },
            launcher = launcher,
            authenticatedWebOpener = authenticatedWebOpener,
            dark = dark,
            visible = visible,
            chrome = chrome,
        )
        waitForSurface()
        return handle
    }

    private fun waitUntil(condition: () -> Boolean) = compose.waitUntil(5_000, condition)

    private fun waitForText(text: String) = compose.waitUntilExactlyOneExists(hasText(text), 5_000)

    private fun waitForSurface() =
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_pdf_surface"), 5_000)

    private fun clickText(text: String) {
        val _ = compose.onNodeWithText(text).performClick()
    }

    private fun assertNoText(vararg texts: String) = texts.forEach {
        compose.onNodeWithText(it).assertDoesNotExist()
    }

    private fun assertNoTag(tag: String) = compose.onNodeWithTag(tag).assertDoesNotExist()

    private fun submitPassword(password: String, clear: Boolean = false) {
        val input = compose.onNodeWithTag("artifact_pdf_password_input")
        if (clear) input.performTextClearance()
        input.performTextInput(password)
        clickText("Unlock")
    }

    private fun requirePdfView(): PdfView =
        checkNotNull(compose.runOnIdle { findPdfView(compose.activity.window.decorView) }) {
            "Expected PdfView in hierarchy"
        }

    private fun requireLinkListener(): PdfView.LinkClickListener =
        checkNotNull(
            compose.runOnIdle {
                val pdfView =
                    checkNotNull(findPdfView(compose.activity.window.decorView)) {
                        "Expected PdfView in hierarchy"
                    }
                readField(pdfView) {
                    PdfView.LinkClickListener::class.java.isAssignableFrom(it.type)
                }
                    as? PdfView.LinkClickListener
            },
        ) {
            "Expected LinkClickListener attached by PdfViewer"
        }

    private fun clickExternalLink(listener: PdfView.LinkClickListener, uri: String) =
        assertTrue(compose.runOnIdle { listener.onLinkClicked(ExternalLink(Uri.parse(uri))) })

    @Test
    fun rendersReadyPdfAndClosesDocumentOnDispose() {
        val visible = mutableStateOf(true)
        val handle = openReadyPdf("sample.pdf", visible = { visible.value })
        assertFalse(handle.closed.get())
        compose.runOnIdle { visible.value = false }
        compose.waitForIdle()
        assertTrue("Expected PdfDocument.close() on dispose", handle.closed.get())
    }

    @Test
    fun passwordProtectedPdfShowsInlineWrongPasswordErrorThenUnlocks() {
        val (file, handle) = pdfHandle("locked.pdf", "%PDF-locked")
        val attempts = mutableListOf<String?>()
        val lockStates = mutableListOf<Boolean>()
        showPdf(
            { localSource(file) },
            "Locked PDF",
            opener = { _, pw ->
                attempts.add(pw)
                if (pw == "open-sesame") handle.document else throw PdfPasswordException("Required")
            },
            unlock = true,
            onLockPaging = { lockStates.add(it) },
        )

        waitForText("Password required")
        assertTrue(lockStates.lastOrNull() == true)
        compose.onNodeWithContentDescription("Show password").performClick()
        compose.onNodeWithContentDescription("Hide password").assertIsDisplayed()

        submitPassword("wrong-pass")
        waitForText("Incorrect password. Try again.")

        submitPassword("open-sesame", clear = true)
        waitForSurface()
        assertNoText("Password required")
        assertEquals(listOf(null, "wrong-pass", "open-sesame"), attempts)
    }

    @Test
    fun cancellingPasswordDialogShowsLockedFallbackAndReopensOnUnlock() {
        val (file, handle) = pdfHandle("locked-cancel.pdf", "%PDF-locked")
        showPdf(
            { localSource(file) },
            "Locked PDF",
            opener = { _, pw ->
                if (pw == "secret") handle.document else throw PdfPasswordException("Locked")
            },
            unlock = true,
        )

        waitForText("Password required")
        clickText("Cancel")
        waitForText("This PDF is password-protected")
        compose.onNodeWithTag("artifact_pdf_unlock_button").performClick()
        waitForText("Password required")
        submitPassword("secret")
        waitForSurface()
    }

    @Test
    fun unsupportedPasswordDeviceShowsNonRetryableMessageWithoutPrompt() {
        val file = temporary.tempPdf("locked-old-api.pdf", "%PDF-locked")
        showPdf(
            { localSource(file) },
            "Old API PDF",
            opener = { _, _ -> throw PdfPasswordException("Unsupported") },
            unlock = false,
            attachDisplay = false,
        )
        waitForText("Password-protected PDFs aren’t supported on this device")
        assertNoText("Password required", "Unlock", "Retry")
    }

    @Test
    fun corruptPdfShowsOpenFailedWithoutRetryButton() {
        val file = temporary.tempPdf("corrupt.pdf", "not-a-pdf")
        showPdf(
            { localSource(file) },
            "Corrupt PDF",
            opener = { _, _ -> throw IOException("Corrupt PDF") },
            attachDisplay = false,
        )
        waitForText("Couldn’t open PDF")
        assertNoText("Retry")
    }

    @Test
    fun accessDeniedAndUnavailableShowCenteredFailureWithoutRetryButton() {
        val item = pdfItem("pdf-denied", "Private.pdf")
        val preview = mutableStateOf(problemState(item, ArtifactProblem.Denied))
        val local = mutableStateOf<LocalFileState?>(null)
        showPdf(
            {
                local.value?.let(ViewerMediaSource::Local)
                    ?: ViewerMediaSource.Artifact(preview.value, null)
            },
            item.title,
            attachDisplay = false,
        )
        waitForText("You don’t have access to this artifact")
        assertNoText("Retry")
        compose.runOnIdle { local.value = LocalFileState.Unavailable }
        waitForText("PDF unavailable")
        assertNoText("Retry")
    }

    @Test
    fun externalLinkDialogConfirmsLaunchesAndHandlesUnsafeOrUnavailableHandlers() {
        val launched = mutableListOf<PdfExternalLink>()
        var launchSucceeds = true
        val _ =
            openReadyPdf(
                "links.pdf",
                "%PDF-links",
                launcher = { link ->
                    launched.add(link)
                    launchSucceeds
                },
                chrome = { ViewerPageChrome(shareSnackbar = remember { SnackbarHostState() }) },
            )
        val listener = requireLinkListener()

        clickExternalLink(listener, "https://example.com/guide")
        waitForText("Open link?")
        compose.onNodeWithText("https://example.com/guide").assertIsDisplayed()
        clickText("Cancel")
        compose.waitForIdle()
        assertTrue(launched.isEmpty())

        clickExternalLink(listener, "https://example.com/guide")
        waitForText("Open link?")
        clickText("Open")
        compose.waitForIdle()
        assertEquals(1, launched.size)
        assertTrue(launched.single() is PdfExternalLink.Web)

        launchSucceeds = false
        clickExternalLink(listener, "mailto:support@example.com")
        waitForText("support@example.com")
        clickText("Open")
        waitForText("Couldn’t open an email app.")

        clickExternalLink(listener, "javascript:alert(1)")
        waitForText("Couldn’t open this link.")
        assertNoText("Open link?")
    }

    @Test
    fun confirmedFirstPartyLinkRoutesThroughAuthenticatedWebOpenerAndThirdPartyUsesCustomTabs() {
        val openedInApp = mutableListOf<Pair<HttpUrl, String>>()
        val opener =
            AuthenticatedWebOpener(
                canOpen = { it.host == "app.okou.ai" },
                open = { target, title -> openedInApp += target to title },
            )
        openReadyPdf(
            "routing.pdf",
            authenticatedWebOpener = opener,
            chrome = { ViewerPageChrome(shareSnackbar = remember { SnackbarHostState() }) },
        )
        val listener = requireLinkListener()
        val activity = shadowOf(compose.activity)

        clickExternalLink(listener, "https://app.okou.ai/settings/billing")
        waitForText("Open link?")
        clickText("Open")
        compose.waitForIdle()
        assertEquals(listOf("https://app.okou.ai/settings/billing".toHttpUrl() to ""), openedInApp)
        assertNull(activity.nextStartedActivity)

        clickExternalLink(listener, "https://example.com/guide")
        waitForText("Open link?")
        clickText("Open")
        compose.waitForIdle()
        val intent = checkNotNull(activity.nextStartedActivity)
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals("https://example.com/guide", intent.dataString)
        assertTrue(intent.hasExtra(CustomTabsIntent.EXTRA_SESSION))
    }

    @Test
    fun missingLocalPdfInLocalOnlyViewerShowsUnavailableImmediately() {
        val missing = File(temporary.root, "deleted-draft.pdf")
        assertFalse(missing.exists())
        showPdf({ localSource(missing) }, "Deleted draft")
        waitForText("PDF unavailable")
        assertNoTag("artifact_pdf_loading_skeleton")
    }

    @Test
    fun predictiveBackUnderlayDefersOpeningUntilInteractiveAndKeepsOpenPdfAliveOnExit() {
        val (file, handle) = pdfHandle("predictive.pdf")
        val openCalls = AtomicInteger(0)
        val interactive = mutableStateOf(false)
        showPdf(
            { localSource(file) },
            "Predictive Back PDF",
            opener = { _, _ ->
                openCalls.incrementAndGet()
                handle.document
            },
            interactive = { interactive.value },
        )

        compose.waitForIdle()
        assertEquals("Expected underlay not to open PDF before interactive", 0, openCalls.get())
        assertNoTag("artifact_pdf_surface")

        compose.runOnIdle { interactive.value = true }
        waitForSurface()
        assertEquals(1, openCalls.get())
        assertFalse(handle.closed.get())

        compose.runOnIdle { interactive.value = false }
        compose.waitForIdle()
        compose.onNodeWithTag("artifact_pdf_surface").assertIsDisplayed()
        assertFalse(handle.closed.get())
    }

    @Test
    fun fitToWidthZoomAboveOneDoesNotLockPagingUntilZoomedPastFit() {
        val fitPhone = checkNotNull(pdfFitToWidthZoom(1080, 612))
        assertTrue(fitPhone > 1.7f)
        assertFalse(pdfZoomLocksPaging(fitPhone, 1080, 612))
        assertTrue(pdfZoomLocksPaging(fitPhone * 1.15f, 1080, 612))

        val fitCompact = checkNotNull(pdfFitToWidthZoom(412, 600))
        assertFalse(pdfZoomLocksPaging(fitCompact, 412, 600))
        assertTrue(pdfZoomLocksPaging(1.0f, 412, 600))
        assertFalse(pdfZoomLocksPaging(2.0f, 1080, 0))
    }

    @Test
    fun passwordSubmitKeepsDialogMountedDuringVerificationAndCancelsOnDismiss() {
        val (file, lateHandle) = pdfHandle("locked-async.pdf", "%PDF-locked")
        var wrongGate: CompletableDeferred<PdfDocument>? = null
        val cancelGate = CompletableDeferred<PdfDocument>()
        val cancelStarted = CompletableDeferred<Unit>()
        showPdf(
            { localSource(file) },
            "Async Locked PDF",
            opener = { _, pw ->
                when (pw) {
                    null -> throw PdfPasswordException("Password required")
                    "wrong-pass" -> checkNotNull(wrongGate).await()
                    "slow-pass" -> {
                        cancelStarted.complete(Unit)
                        withContext(NonCancellable) { cancelGate.await() }
                    }
                    else -> lateHandle.document
                }
            },
            unlock = true,
        )

        waitForText("Password required")
        wrongGate = CompletableDeferred()
        submitPassword("wrong-pass")
        compose.waitForIdle()
        compose.onNodeWithText("Password required").assertIsDisplayed()
        assertNoTag("artifact_pdf_loading_skeleton")
        compose.onNodeWithText("Unlock").assertIsNotEnabled()

        wrongGate.completeExceptionally(PdfPasswordException("Wrong"))
        waitForText("Incorrect password. Try again.")

        compose.onNodeWithTag("artifact_pdf_password_input").performTextInput("slow-pass")
        compose.waitForIdle()
        assertNoText("Incorrect password. Try again.")
        compose.onNodeWithText("Unlock").assertIsEnabled()

        try {
            clickText("Unlock")
            waitUntil { cancelStarted.isCompleted }
            clickText("Cancel")
            waitForText("This PDF is password-protected")

            cancelGate.complete(lateHandle.document)
            waitUntil { lateHandle.closed.get() }
            compose.waitForIdle()
            assertTrue("Expected late PdfDocument closed on dismiss", lateHandle.closed.get())
            assertNoTag("artifact_pdf_surface")
            compose.onNodeWithText("This PDF is password-protected").assertIsDisplayed()
        } finally {
            cancelGate.cancel()
        }
    }

    @Test
    fun missingLocalFileFallsBackToRemoteProblemAndFreshGenerationRecoversFromOpenFailed() {
        val missing = File(temporary.root, "swept-local.pdf")
        val item = pdfItem("pdf-remote-1", "Report.pdf")
        val preview = mutableStateOf(problemState(item, ArtifactProblem.Temporary))
        val local = mutableStateOf<File?>(missing)
        val (cachedFile, handle) = pdfHandle("remote-recovered.pdf")
        var failOpen = true
        showPdf(
            { ViewerMediaSource.Artifact(preview.value, model = null, localFile = local.value) },
            item.title,
            opener = { _, _ -> if (failOpen) throw IOException("Corrupt v1") else handle.document },
        )

        waitForText("Couldn’t load PDF")
        compose.runOnIdle {
            local.value = null
            preview.value = pdfPreview(item, cachedFile, "k-1")
        }
        waitForText("Couldn’t open PDF")

        failOpen = false
        compose.runOnIdle { preview.value = pdfPreview(item, cachedFile, "k-1") }
        waitForSurface()
    }

    @Test
    fun unpinnablePdfAndNonPdfContentReportTerminalErrorsInsteadOfSpinning() {
        val cachedFile = temporary.tempPdf("evicted-handle.pdf")
        val item = pdfItem("pdf-terminal-1", "Report.pdf")
        val preview = mutableStateOf(pdfPreview(item, cachedFile, "k-evicted") { null })
        showPdf({ ViewerMediaSource.Artifact(preview.value, model = null) }, item.title)

        waitForText("Couldn’t open PDF")
        assertNoTag("artifact_pdf_loading_skeleton")

        compose.runOnIdle {
            preview.value =
                ArtifactPreviewState(
                    item.id,
                    item = item,
                    content = ArtifactContent.Text("Not a PDF"),
                )
        }
        waitForText("No preview is available for this file")
        assertNoTag("artifact_pdf_loading_skeleton")
    }

    @Test
    fun documentResolvedRightBeforeDisposeIsClosedWithoutLeak() {
        val (file, handle) = pdfHandle("race-dispose.pdf")
        val gate = CompletableDeferred<PdfDocument>()
        val started = CompletableDeferred<Unit>()
        val mounted = mutableStateOf(true)
        showPdf(
            { localSource(file) },
            "Dispose Race PDF",
            opener = { _, _ ->
                started.complete(Unit)
                gate.await()
            },
            visible = { mounted.value },
        )

        waitUntil { started.isCompleted }
        compose.runOnIdle {
            gate.complete(handle.document)
            mounted.value = false
        }
        compose.waitForIdle()
        assertTrue("Expected PdfDocument closed on immediate dispose", handle.closed.get())
    }

    @Test
    fun missingOrCorruptLocalFileBeforeRemotePreviewLoadsFallsBackToRemotePdf() {
        ArtifactsTestApi().use { api ->
            val owners = ViewModelStore()
            val model = ArtifactCatalogModel(api.artifacts) { throw it }
            owners.put("catalog", model)
            try {
                val missingChecked = CompletableDeferred<Unit>()
                val missingLocal =
                    object : File(temporary.root, "swept-before-preview.pdf") {
                        override fun isFile(): Boolean {
                            missingChecked.complete(Unit)
                            return false
                        }
                    }
                val corruptLocal = temporary.tempPdf("corrupt-before-preview.pdf", "corrupt-local")
                val corruptAttempted = CompletableDeferred<Unit>()
                val (remotePdf, remoteHandle) = pdfHandle("healthy-remote.pdf", "%PDF-1.7 remote")
                val item = pdfItem("pdf-fallback-1", "Sent.pdf")
                val preview = mutableStateOf<ArtifactPreviewState?>(null)
                val local = mutableStateOf<File?>(missingLocal)
                showPdf(
                    { ViewerMediaSource.Artifact(preview.value, model, localFile = local.value) },
                    item.title,
                    opener = { uri, _ ->
                        if (uri == Uri.fromFile(remotePdf)) remoteHandle.document
                        else {
                            corruptAttempted.complete(Unit)
                            throw IOException("Unreadable local copy")
                        }
                    },
                )

                waitUntil { missingChecked.isCompleted }
                compose.waitForIdle()
                assertNoText("Couldn’t open PDF")
                compose.runOnIdle { preview.value = pdfPreview(item, remotePdf, "k-remote-1") }
                waitForSurface()

                compose.runOnIdle {
                    preview.value = null
                    local.value = corruptLocal
                }
                compose.waitForIdle()
                waitUntil { corruptAttempted.isCompleted }
                compose.waitForIdle()
                assertNoText("Couldn’t open PDF")
                compose.runOnIdle { preview.value = pdfPreview(item, remotePdf, "k-remote-2") }
                waitForSurface()
            } finally {
                owners.clear()
            }
        }
    }

    @Test
    fun material3PdfThemeResolvesFastScrollDrawablesAndTracksDarkModeWithoutClosingDocument() {
        val darkMode = mutableStateOf(false)
        val handle = openReadyPdf("themed.pdf", dark = { darkMode.value })

        fun resolvedColors(): Pair<Int, Int> {
            val view = requirePdfView()
            val bg = view.fastScrollPageIndicatorBackgroundDrawable as GradientDrawable
            assertNotNull(bg.color)
            assertFalse(bg.canApplyTheme())
            assertFalse(view.fastScrollVerticalThumbDrawable.canApplyTheme())
            return checkNotNull(bg.color).defaultColor to
                checkNotNull(compose.runOnIdle { readFastScrollTextColor(view) })
        }

        val (lightFill, lightText) = resolvedColors()
        compose.runOnIdle { darkMode.value = true }
        compose.waitForIdle()
        assertFalse("Expected PdfDocument to stay open on theme toggle", handle.closed.get())
        val (darkFill, darkText) = resolvedColors()
        assertNotEquals(lightFill, darkFill)
        assertNotEquals(lightText, darkText)
        assertNotEquals(Color.BLACK, darkText)
    }

    @Test
    fun largePdfDisablesPdfViewSavedStateAndStaysWithinActivityBudget() {
        val _ = openReadyPdf("large.pdf", pages = 2_500)
        val pdfView = requirePdfView()
        assertFalse(pdfView.isSaveEnabled)
        assertFalse(pdfView.isSaveFromParentEnabled)

        val savedState = Bundle()
        compose.runOnIdle {
            InstrumentationRegistry.getInstrumentation()
                .callActivityOnSaveInstanceState(compose.activity, savedState)
        }
        SavedStatePolicy.verify(savedState)
        val hierarchy = savedState.getBundle("android:viewHierarchyState")
        val views = hierarchy?.let {
            BundleCompat.getSparseParcelableArray(it, "android:views", Parcelable::class.java)
        }
        assertNull(views?.get(pdfView.id))
    }

    @Test
    fun externalLinkErrorRoutesThroughChromeOnFeedbackWhenProvided() {
        val notices = mutableListOf<CopyFeedbackNotice>()
        val _ =
            openReadyPdf(
                "links-callback.pdf",
                "%PDF-links",
                launcher = { false },
                chrome = { ViewerPageChrome(onFeedback = { notices.add(it) }) },
            )
        fun assertLastError(count: Int, message: String) {
            assertEquals(count, notices.size)
            assertTrue(notices.last().isError)
            assertEquals(message, compose.activity.getString(notices.last().message))
        }
        val listener = requireLinkListener()
        clickExternalLink(listener, "javascript:alert(1)")
        compose.waitForIdle()
        assertLastError(1, "Couldn’t open this link.")
        assertNoText("Open link?")

        clickExternalLink(listener, "mailto:support@example.com")
        waitForText("support@example.com")
        clickText("Open")
        compose.waitForIdle()
        assertLastError(2, "Couldn’t open an email app.")
    }

    @Test
    fun missingProblemShowsSourceUnavailableAndLockedCardAnnouncesPolitely() {
        val item = pdfItem("pdf-missing", "Missing.pdf")
        val lockedFile = temporary.tempPdf("locked-polite.pdf", "%PDF-locked")
        val sourceState =
            mutableStateOf<ViewerMediaSource>(
                ViewerMediaSource.Artifact(
                    problemState(item, ArtifactProblem.Missing),
                    model = null,
                ),
            )
        val interactive = mutableStateOf(true)
        showPdf(
            { sourceState.value },
            item.title,
            opener = { _, _ -> throw PdfPasswordException("Locked") },
            unlock = true,
            interactive = { interactive.value },
        )

        waitForText("Source unavailable")
        assertNoText("Retry")

        compose.runOnIdle { sourceState.value = localSource(lockedFile) }
        waitForText("Password required")
        clickText("Cancel")
        waitForText("This PDF is password-protected")
        val card = compose.onNodeWithText("This PDF is password-protected")
        card
            .assertIsDisplayed()
            .assert(
                SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite),
            )

        compose.runOnIdle { interactive.value = false }
        compose.waitForIdle()
        card.assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.LiveRegion))
    }

    private fun readField(target: Any, match: (Field) -> Boolean): Any? =
        target.javaClass.declaredFields
            .firstOrNull(match)
            ?.apply { isAccessible = true }
            ?.get(target)

    private fun readFastScrollTextColor(view: PdfView): Int? {
        val scroller = view.fastScroller ?: return null
        val drawer = readField(scroller) { it.name == "fastScrollDrawer" } ?: return null
        val paint =
            readField(drawer) { TextPaint::class.java.isAssignableFrom(it.type) } as? TextPaint
                ?: return null
        return paint.color
    }
}
