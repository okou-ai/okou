package ai.okou.android.artifacts

import ai.okou.android.*
import ai.okou.android.web.*
import android.net.Uri
import android.os.*
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.SemanticsMatcher as Matcher
import androidx.pdf.*
import androidx.pdf.content.ExternalLink
import androidx.pdf.view.PdfView
import java.io.*
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class)
@Config(qualifiers = "en-rUS-w412dp-h892dp-mdpi")
internal class ArtifactPdfViewerTest : ArtifactPreviewFixture() {
    @get:Rule val temporary = TemporaryFolder()

    private fun pdfHandle(name: String, content: String = "%PDF-1.7", pages: Int = 2) =
        temporary.tempPdf(name, content).let {
            it to FakePdfDocumentHandle(Uri.fromFile(it), pages)
        }

    private fun localSource(file: File) = ViewerMediaSource.Local(LocalFileState.Ready(file))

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
                if (authenticatedWebOpener != null)
                    add(LocalAuthenticatedWebOpener provides authenticatedWebOpener)
            }
            val body: @Composable () -> Unit = {
                CompositionLocalProvider(*locals.toTypedArray()) {
                    if (visible())
                        PdfViewerPage(
                            source(),
                            description,
                            Modifier.fillMaxSize(),
                            onLockPagingChanged = onLockPaging,
                            chrome = chrome(),
                        )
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
        val _ = text(text).performClick()
    }

    private fun assertNoText(vararg texts: String) = texts.forEach { text(it).assertDoesNotExist() }

    private fun assertNoTag(tag: String) = tag(tag).assertDoesNotExist()

    private fun submitPassword(password: String, clear: Boolean = false) {
        val input = tag("artifact_pdf_password_input")
        if (clear) input.performTextClearance()
        input.performTextInput(password)
        clickText("Unlock")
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

    private fun confirmLink(
        listener: PdfView.LinkClickListener,
        uri: String,
        prompt: String = "Open link?",
    ) {
        clickExternalLink(listener, uri)
        waitForText(prompt)
        clickText("Open")
    }

    private fun clickExternalLink(listener: PdfView.LinkClickListener, uri: String) =
        assertTrue(compose.runOnIdle { listener.onLinkClicked(ExternalLink(Uri.parse(uri))) })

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
        val interactive = mutableStateOf(true)
        showPdf(
            { localSource(file) },
            "Locked PDF",
            opener = { _, pw ->
                if (pw == "secret") handle.document else throw PdfPasswordException("Locked")
            },
            unlock = true,
            interactive = interactive::value,
        )

        waitForText("Password required")
        clickText("Cancel")
        waitForText("This PDF is password-protected")
        val card = text("This PDF is password-protected")
        card
            .assertIsDisplayed()
            .assert(Matcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))

        updateAndSettle { interactive.value = false }
        card.assert(Matcher.keyNotDefined(SemanticsProperties.LiveRegion))
        updateAndSettle { interactive.value = true }
        tag("artifact_pdf_unlock_button").performClick()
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
    fun externalLinkDialogReportsUnsafeLinksAndUnavailableHandlers() {
        openReadyPdf(
            "links.pdf",
            launcher = { false },
            chrome = { ViewerPageChrome(shareSnackbar = remember { SnackbarHostState() }) },
        )
        val listener = requireLinkListener()

        confirmLink(listener, "mailto:support@example.com", "support@example.com")
        waitForText("Couldn’t open an email app.")

        clickExternalLink(listener, "javascript:alert(1)")
        waitForText("Couldn’t open this link.")
        assertNoText("Open link?")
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
        text("Password required").assertIsDisplayed()
        assertNoTag("artifact_pdf_loading_skeleton")
        text("Unlock").assertIsNotEnabled()

        wrongGate.completeExceptionally(PdfPasswordException("Wrong"))
        waitForText("Incorrect password. Try again.")

        tag("artifact_pdf_password_input").performTextInput("slow-pass")
        compose.waitForIdle()
        assertNoText("Incorrect password. Try again.")
        text("Unlock").assertIsEnabled()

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
            text("This PDF is password-protected").assertIsDisplayed()
        } finally {
            cancelGate.cancel()
        }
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
                started.signalAndAwait { gate.await() }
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
    fun externalLinkErrorRoutesThroughChromeOnFeedbackWhenProvided() {
        val notices = mutableListOf<CopyFeedbackNotice>()
        openReadyPdf(
            "links-callback.pdf",
            chrome = { ViewerPageChrome(onFeedback = { notices.add(it) }) },
        )
        val listener = requireLinkListener()
        clickExternalLink(listener, "javascript:alert(1)")
        compose.waitForIdle()
        val notice = notices.single()
        assertTrue(notice.isError)
        assertEquals("Couldn’t open this link.", compose.activity.getString(notice.message))
    }
}
