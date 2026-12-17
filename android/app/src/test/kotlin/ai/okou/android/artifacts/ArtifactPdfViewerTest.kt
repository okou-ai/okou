package ai.okou.android.artifacts

import ai.okou.android.ChatListApiFixture
import ai.okou.android.CopyFeedbackNotice
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.state.SavedStatePolicy
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Bundle
import android.os.Parcelable
import android.text.TextPaint
import android.util.Size
import android.util.SparseArray
import android.view.Display
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.SnackbarHostState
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
import androidx.pdf.RenderParams
import androidx.pdf.view.PdfView
import androidx.test.platform.app.InstrumentationRegistry
import java.io.Closeable
import java.io.IOException
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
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
import org.robolectric.annotation.Config

internal class FakePdfDocumentHandle(
    uri: Uri = Uri.parse("file:///tmp/sample.pdf"),
    pageCount: Int = 2,
) {
    val closed = AtomicBoolean(false)
    val closeCount = AtomicInteger(0)

    val document: PdfDocument =
        Proxy.newProxyInstance(
            PdfDocument::class.java.classLoader,
            arrayOf(PdfDocument::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "getUri" -> uri
                "getPageCount" -> pageCount
                "getLinearizationStatus" -> PdfDocument.LINEARIZATION_STATUS_NOT_LINEARIZED
                "getRenderParams" -> RenderParams(RenderParams.RENDER_MODE_FOR_DISPLAY)
                "getFormType" -> PdfDocument.PDF_FORM_TYPE_NONE
                "getPageInfo" ->
                    PdfDocument.PageInfo(pageNum = args!![0] as Int, height = 800, width = 600)
                "getPageInfos" ->
                    (args!![0] as IntRange).map { page ->
                        PdfDocument.PageInfo(pageNum = page, height = 800, width = 600)
                    }
                "getPageLinks" -> PdfDocument.PdfPageLinks(emptyList(), emptyList())
                "getPageContent",
                "getSelectionBounds",
                "getSelectAllSelectionBounds",
                "getTopPageObjectAtPosition" -> null
                "getAnnotationsForPage",
                "getPageObjects",
                "getFormWidgetInfos" -> emptyList<Any>()
                "searchDocument" -> SparseArray<Any>()
                "getPageBitmapSource" -> {
                    val page = args!![0] as Int
                    object : PdfDocument.BitmapSource {
                        override val pageNumber: Int = page

                        override suspend fun getBitmap(
                            scaledPageSizePx: Size,
                            tileRegion: Rect?,
                        ): Bitmap =
                            Bitmap.createBitmap(
                                scaledPageSizePx.width.coerceAtLeast(1),
                                scaledPageSizePx.height.coerceAtLeast(1),
                                Bitmap.Config.ARGB_8888,
                            )

                        override fun close() = Unit
                    }
                }
                "addOnPdfContentInvalidatedListener",
                "removeOnPdfContentInvalidatedListener",
                "addOnEditAppliedListener",
                "removeOnEditAppliedListener" -> Unit
                "close" -> {
                    closed.set(true)
                    closeCount.incrementAndGet()
                    Unit
                }
                "equals" -> proxy === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "FakePdfDocument($uri)"
                else ->
                    when {
                        method.name.startsWith("isFeatureSupported") -> false
                        method.returnType == Boolean::class.javaPrimitiveType -> false
                        method.returnType == Int::class.javaPrimitiveType -> 0
                        else -> null
                    }
            }
        } as PdfDocument
}

internal fun attachRobolectricDisplay(activity: Activity) {
    val display =
        checkNotNull(activity.getSystemService(DisplayManager::class.java))
            .getDisplay(Display.DEFAULT_DISPLAY)
    var current: Context? = activity
    while (current is ContextWrapper) {
        current = current.baseContext
    }
    val contextImpl = current ?: return
    val displayField = contextImpl.javaClass.getDeclaredField("mDisplay")
    displayField.isAccessible = true
    displayField.set(contextImpl, display)
    val contextTypeField =
        contextImpl.javaClass.declaredFields.firstOrNull { it.name == "mContextType" }
    if (contextTypeField != null) {
        contextTypeField.isAccessible = true
        contextTypeField.setInt(contextImpl, 2)
    }
}

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    application = TestOkouApplication::class,
    qualifiers = "en-rUS-w412dp-h892dp-mdpi",
)
internal class ArtifactPdfViewerTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun rendersReadyPdfAndClosesDocumentOnDispose() {
        val pdfFile = temporary.newFile("sample.pdf").apply { writeText("%PDF-1.7") }
        val handle = FakePdfDocumentHandle(Uri.fromFile(pdfFile))
        val visible = mutableStateOf(true)
        val opener = PdfDocumentOpener { _, _, _ -> handle.document }

        attachRobolectricDisplay(compose.activity)
        compose.setContent {
            CompositionLocalProvider(LocalPdfDocumentOpener provides opener) {
                OkouTheme {
                    if (visible.value) {
                        PdfViewerPage(
                            source = ViewerMediaSource.Local(LocalFileState.Ready(pdfFile)),
                            description = "Sample PDF",
                            modifier = Modifier.fillMaxSize(),
                            active = true,
                        )
                    }
                }
            }
        }

        compose.waitUntilExactlyOneExists(hasTestTag("artifact_pdf_surface"), 5_000)
        assertFalse(handle.closed.get())

        compose.runOnIdle { visible.value = false }
        compose.waitForIdle()
        assertTrue("Expected PdfDocument.close() on dispose", handle.closed.get())
    }

    @Test
    fun passwordProtectedPdfShowsInlineWrongPasswordErrorThenUnlocks() {
        val pdfFile = temporary.newFile("locked.pdf").apply { writeText("%PDF-locked") }
        val handle = FakePdfDocumentHandle(Uri.fromFile(pdfFile))
        val attempts = mutableListOf<String?>()
        val lockStates = mutableListOf<Boolean>()
        val opener = PdfDocumentOpener { _, _, password ->
            attempts.add(password)
            if (password == "open-sesame") handle.document
            else throw PdfPasswordException("Password required")
        }

        attachRobolectricDisplay(compose.activity)
        compose.setContent {
            CompositionLocalProvider(
                LocalPdfDocumentOpener provides opener,
                LocalPdfPasswordUnlockSupported provides true,
            ) {
                OkouTheme {
                    PdfViewerPage(
                        source = ViewerMediaSource.Local(LocalFileState.Ready(pdfFile)),
                        description = "Locked PDF",
                        modifier = Modifier.fillMaxSize(),
                        active = true,
                        onLockPagingChanged = { lockStates.add(it) },
                    )
                }
            }
        }

        compose.waitUntilExactlyOneExists(hasText("Password required"), 5_000)
        assertTrue(lockStates.lastOrNull() == true)

        // Toggle password visibility to confirm button is interactive.
        compose.onNodeWithContentDescription("Show password").performClick()
        compose.onNodeWithContentDescription("Hide password").assertIsDisplayed()

        // Submit wrong password -> inline error appears.
        compose.onNodeWithTag("artifact_pdf_password_input").performTextInput("wrong-pass")
        compose.onNodeWithText("Unlock").performClick()
        compose.waitUntilExactlyOneExists(hasText("Incorrect password. Try again."), 5_000)

        // Submit correct password -> document opens and dialog dismisses.
        compose.onNodeWithTag("artifact_pdf_password_input").performTextClearance()
        compose.onNodeWithTag("artifact_pdf_password_input").performTextInput("open-sesame")
        compose.onNodeWithText("Unlock").performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_pdf_surface"), 5_000)
        compose.onNodeWithText("Password required").assertDoesNotExist()
        assertEquals(listOf(null, "wrong-pass", "open-sesame"), attempts)
    }

    @Test
    fun cancellingPasswordDialogShowsLockedFallbackAndReopensOnUnlock() {
        val pdfFile = temporary.newFile("locked-cancel.pdf").apply { writeText("%PDF-locked") }
        val handle = FakePdfDocumentHandle(Uri.fromFile(pdfFile))
        val opener = PdfDocumentOpener { _, _, password ->
            if (password == "secret") handle.document else throw PdfPasswordException("Locked")
        }

        attachRobolectricDisplay(compose.activity)
        compose.setContent {
            CompositionLocalProvider(
                LocalPdfDocumentOpener provides opener,
                LocalPdfPasswordUnlockSupported provides true,
            ) {
                OkouTheme {
                    PdfViewerPage(
                        source = ViewerMediaSource.Local(LocalFileState.Ready(pdfFile)),
                        description = "Locked PDF",
                        modifier = Modifier.fillMaxSize(),
                        active = true,
                    )
                }
            }
        }

        compose.waitUntilExactlyOneExists(hasText("Password required"), 5_000)
        compose.onNodeWithText("Cancel").performClick()
        compose.waitUntilExactlyOneExists(hasText("This PDF is password-protected"), 5_000)
        compose.onNodeWithTag("artifact_pdf_unlock_button").performClick()
        compose.waitUntilExactlyOneExists(hasText("Password required"), 5_000)
        compose.onNodeWithTag("artifact_pdf_password_input").performTextInput("secret")
        compose.onNodeWithText("Unlock").performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_pdf_surface"), 5_000)
    }

    @Test
    fun unsupportedPasswordDeviceShowsNonRetryableMessageWithoutPrompt() {
        val pdfFile = temporary.newFile("locked-old-api.pdf").apply { writeText("%PDF-locked") }
        val opener = PdfDocumentOpener { _, _, _ -> throw PdfPasswordException("Unsupported") }

        compose.setContent {
            CompositionLocalProvider(
                LocalPdfDocumentOpener provides opener,
                LocalPdfPasswordUnlockSupported provides false,
            ) {
                OkouTheme {
                    PdfViewerPage(
                        source = ViewerMediaSource.Local(LocalFileState.Ready(pdfFile)),
                        description = "Old API PDF",
                        modifier = Modifier.fillMaxSize(),
                        active = true,
                    )
                }
            }
        }

        compose.waitUntilExactlyOneExists(
            hasText("Password-protected PDFs aren’t supported on this device"),
            5_000,
        )
        compose.onNodeWithText("Password required").assertDoesNotExist()
        compose.onNodeWithText("Unlock").assertDoesNotExist()
        compose.onNodeWithText("Retry").assertDoesNotExist()
    }

    @Test
    fun corruptPdfShowsOpenFailedWithoutRetryButton() {
        val pdfFile = temporary.newFile("corrupt.pdf").apply { writeText("not-a-pdf") }
        val opener = PdfDocumentOpener { _, _, _ -> throw IOException("Corrupt PDF") }

        compose.setContent {
            CompositionLocalProvider(LocalPdfDocumentOpener provides opener) {
                OkouTheme {
                    PdfViewerPage(
                        source = ViewerMediaSource.Local(LocalFileState.Ready(pdfFile)),
                        description = "Corrupt PDF",
                        modifier = Modifier.fillMaxSize(),
                        active = true,
                    )
                }
            }
        }

        compose.waitUntilExactlyOneExists(hasText("Couldn’t open PDF"), 5_000)
        compose.onNodeWithText("Retry").assertDoesNotExist()
    }

    @Test
    fun accessDeniedAndUnavailableShowCenteredFailureWithoutRetryButton() {
        val item = ArtifactItem("pdf-denied", "Private.pdf", ArtifactKind.Pdf, null)
        val previewState =
            mutableStateOf(
                ArtifactPreviewState(
                    id = item.id,
                    item = item,
                    problem = ArtifactProblem.Denied,
                ),
            )
        val localFile = mutableStateOf<LocalFileState?>(null)

        compose.setContent {
            OkouTheme {
                PdfViewerPage(
                    source =
                        localFile.value?.let(ViewerMediaSource::Local)
                            ?: ViewerMediaSource.Artifact(previewState.value, model = null),
                    description = item.title,
                    modifier = Modifier.fillMaxSize(),
                    active = true,
                )
            }
        }

        compose.waitUntilExactlyOneExists(
            hasText("You don’t have access to this artifact"),
            5_000,
        )
        compose.onNodeWithText("Retry").assertDoesNotExist()

        compose.runOnIdle { localFile.value = LocalFileState.Unavailable }
        compose.waitUntilExactlyOneExists(hasText("PDF unavailable"), 5_000)
        compose.onNodeWithText("Retry").assertDoesNotExist()
    }

    @Test
    fun externalLinkDialogConfirmsLaunchesAndHandlesUnsafeOrUnavailableHandlers() {
        val pdfFile = temporary.newFile("links.pdf").apply { writeText("%PDF-links") }
        val handle = FakePdfDocumentHandle(Uri.fromFile(pdfFile))
        val opener = PdfDocumentOpener { _, _, _ -> handle.document }
        val launched = mutableListOf<PdfExternalLink>()
        var launchSucceeds = true
        val launcher = PdfExternalLinkLauncher { _, link ->
            launched.add(link)
            launchSucceeds
        }

        attachRobolectricDisplay(compose.activity)
        compose.setContent {
            CompositionLocalProvider(
                LocalPdfDocumentOpener provides opener,
                LocalPdfExternalLinkLauncher provides launcher,
            ) {
                OkouTheme {
                    PdfViewerPage(
                        source = ViewerMediaSource.Local(LocalFileState.Ready(pdfFile)),
                        description = "Links PDF",
                        modifier = Modifier.fillMaxSize(),
                        active = true,
                        chrome = ViewerPageChrome(shareSnackbar = remember { SnackbarHostState() }),
                    )
                }
            }
        }

        compose.waitUntilExactlyOneExists(hasTestTag("artifact_pdf_surface"), 5_000)
        val pdfView =
            checkNotNull(
                compose.runOnIdle { findPdfView(compose.activity.window.decorView) },
                { "Expected PdfView in hierarchy" },
            )
        val listener =
            checkNotNull(
                compose.runOnIdle { readLinkClickListener(pdfView) },
                { "Expected LinkClickListener attached by PdfViewer" },
            )

        // 1. Safe HTTPS link opens confirmation dialog; Cancel does not launch.
        assertTrue(
            compose.runOnIdle {
                listener.onLinkClicked(
                    androidx.pdf.content.ExternalLink(Uri.parse("https://example.com/guide")),
                )
            },
        )
        compose.waitUntilExactlyOneExists(hasText("Open link?"), 5_000)
        compose.onNodeWithText("https://example.com/guide").assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
        compose.waitForIdle()
        assertTrue(launched.isEmpty())

        // 2. Confirm launches HTTPS link via launcher.
        assertTrue(
            compose.runOnIdle {
                listener.onLinkClicked(
                    androidx.pdf.content.ExternalLink(Uri.parse("https://example.com/guide")),
                )
            },
        )
        compose.waitUntilExactlyOneExists(hasText("Open link?"), 5_000)
        compose.onNodeWithText("Open").performClick()
        compose.waitForIdle()
        assertEquals(1, launched.size)
        assertTrue(launched.single() is PdfExternalLink.Web)

        // 3. Mailto link with unavailable mail app displays Snackbar feedback.
        launchSucceeds = false
        assertTrue(
            compose.runOnIdle {
                listener.onLinkClicked(
                    androidx.pdf.content.ExternalLink(Uri.parse("mailto:support@example.com")),
                )
            },
        )
        compose.waitUntilExactlyOneExists(hasText("support@example.com"), 5_000)
        compose.onNodeWithText("Open").performClick()
        compose.waitUntilExactlyOneExists(hasText("Couldn’t open an email app."), 5_000)

        // 4. Unsafe scheme is intercepted without opening dialog and reports unsupported link.
        assertTrue(
            compose.runOnIdle {
                listener.onLinkClicked(
                    androidx.pdf.content.ExternalLink(Uri.parse("javascript:alert(1)")),
                )
            },
        )
        compose.waitUntilExactlyOneExists(hasText("Couldn’t open this link."), 5_000)
        compose.onNodeWithText("Open link?").assertDoesNotExist()
    }

    @Test
    fun missingLocalPdfInLocalOnlyViewerShowsUnavailableImmediately() {
        val missing = java.io.File(temporary.root, "deleted-draft.pdf")
        assertFalse(missing.exists())
        attachRobolectricDisplay(compose.activity)
        compose.setContent {
            OkouTheme {
                PdfViewerPage(
                    source = ViewerMediaSource.Local(LocalFileState.Ready(missing)),
                    description = "Deleted draft",
                    modifier = Modifier.fillMaxSize(),
                    active = true,
                )
            }
        }

        compose.waitUntilExactlyOneExists(hasText("PDF unavailable"), 5_000)
        compose.onNodeWithTag("artifact_pdf_loading_skeleton").assertDoesNotExist()
    }

    @Test
    fun predictiveBackUnderlayDefersOpeningUntilInteractiveAndKeepsOpenPdfAliveOnExit() {
        val pdfFile = temporary.newFile("predictive.pdf").apply { writeText("%PDF-1.7") }
        val handle = FakePdfDocumentHandle(Uri.fromFile(pdfFile))
        val openCalls = AtomicInteger(0)
        val interactive = mutableStateOf(false)
        val opener = PdfDocumentOpener { _, _, _ ->
            openCalls.incrementAndGet()
            handle.document
        }

        attachRobolectricDisplay(compose.activity)
        compose.setContent {
            CompositionLocalProvider(
                LocalDestinationInteractive provides interactive.value,
                LocalPdfDocumentOpener provides opener,
            ) {
                OkouTheme {
                    PdfViewerPage(
                        source = ViewerMediaSource.Local(LocalFileState.Ready(pdfFile)),
                        description = "Predictive Back PDF",
                        modifier = Modifier.fillMaxSize(),
                        active = true,
                    )
                }
            }
        }

        compose.waitForIdle()
        assertEquals(
            "Expected underlay not to open PDF before becoming interactive",
            0,
            openCalls.get(),
        )
        compose.onNodeWithTag("artifact_pdf_surface").assertDoesNotExist()

        compose.runOnIdle { interactive.value = true }
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_pdf_surface"), 5_000)
        assertEquals(1, openCalls.get())
        assertFalse(handle.closed.get())

        // Leaving via predictive back flips interactivity false but keeps the open PDF live.
        compose.runOnIdle { interactive.value = false }
        compose.waitForIdle()
        compose.onNodeWithTag("artifact_pdf_surface").assertIsDisplayed()
        assertFalse(handle.closed.get())
    }

    @Test
    fun fitToWidthZoomAboveOneDoesNotLockPagingUntilZoomedPastFit() {
        // 1080px phone viewing a 612pt PDF has fit-to-width zoom ~= 1.76f (> 1.0f).
        val fitPhone = checkNotNull(pdfFitToWidthZoom(viewportWidthPx = 1080, pageWidthPt = 612))
        assertTrue(fitPhone > 1.7f)
        assertFalse(
            pdfZoomLocksPaging(zoom = fitPhone, viewportWidthPx = 1080, pageWidthPt = 612),
        )
        assertTrue(
            pdfZoomLocksPaging(zoom = fitPhone * 1.15f, viewportWidthPx = 1080, pageWidthPt = 612),
        )

        // 412px viewport viewing a 600pt PDF has fit-to-width zoom ~= 0.69f (< 1.0f).
        val fitCompact = checkNotNull(pdfFitToWidthZoom(viewportWidthPx = 412, pageWidthPt = 600))
        assertFalse(
            pdfZoomLocksPaging(zoom = fitCompact, viewportWidthPx = 412, pageWidthPt = 600),
        )
        assertTrue(
            pdfZoomLocksPaging(zoom = 1.0f, viewportWidthPx = 412, pageWidthPt = 600),
        )

        // Unknown page dimensions never lock horizontal paging.
        assertFalse(pdfZoomLocksPaging(zoom = 2.0f, viewportWidthPx = 1080, pageWidthPt = 0))
    }

    @Test
    fun passwordSubmitKeepsDialogMountedDuringVerificationAndCancelsOnDismiss() {
        val pdfFile = temporary.newFile("locked-async.pdf").apply { writeText("%PDF-locked") }
        val lateHandle = FakePdfDocumentHandle(Uri.fromFile(pdfFile))
        var wrongAttemptGate: CompletableDeferred<PdfDocument>? = null
        val cancelAttemptGate = CompletableDeferred<PdfDocument>()
        val cancelAttemptStarted = CompletableDeferred<Unit>()
        val opener = PdfDocumentOpener { _, _, password ->
            when (password) {
                null -> throw PdfPasswordException("Password required")
                "wrong-pass" -> checkNotNull(wrongAttemptGate).await()
                "slow-pass" -> {
                    cancelAttemptStarted.complete(Unit)
                    withContext(NonCancellable) { cancelAttemptGate.await() }
                }
                else -> lateHandle.document
            }
        }

        attachRobolectricDisplay(compose.activity)
        compose.setContent {
            CompositionLocalProvider(
                LocalPdfDocumentOpener provides opener,
                LocalPdfPasswordUnlockSupported provides true,
            ) {
                OkouTheme {
                    PdfViewerPage(
                        source = ViewerMediaSource.Local(LocalFileState.Ready(pdfFile)),
                        description = "Async Locked PDF",
                        modifier = Modifier.fillMaxSize(),
                        active = true,
                    )
                }
            }
        }

        compose.waitUntilExactlyOneExists(hasText("Password required"), 5_000)

        // Submit wrong password while opener suspends -> dialog stays mounted with no skeleton.
        wrongAttemptGate = CompletableDeferred()
        compose.onNodeWithTag("artifact_pdf_password_input").performTextInput("wrong-pass")
        compose.onNodeWithText("Unlock").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Password required").assertIsDisplayed()
        compose.onNodeWithTag("artifact_pdf_loading_skeleton").assertDoesNotExist()
        compose.onNodeWithText("Unlock").assertIsNotEnabled()

        // Wrong password resolves -> inline error appears inside the still-mounted dialog.
        wrongAttemptGate.completeExceptionally(PdfPasswordException("Wrong"))
        compose.waitUntilExactlyOneExists(hasText("Incorrect password. Try again."), 5_000)

        // Typing a new password clears the stale inline error and re-enables Unlock.
        compose.onNodeWithTag("artifact_pdf_password_input").performTextInput("slow-pass")
        compose.waitForIdle()
        compose.onNodeWithText("Incorrect password. Try again.").assertDoesNotExist()
        compose.onNodeWithText("Unlock").assertIsEnabled()

        // Submit and dismiss while verification is still in flight -> cancels & closes late doc.
        try {
            compose.onNodeWithText("Unlock").performClick()
            compose.waitUntil(5_000) { cancelAttemptStarted.isCompleted }
            compose.onNodeWithText("Cancel").performClick()
            compose.waitUntilExactlyOneExists(hasText("This PDF is password-protected"), 5_000)

            cancelAttemptGate.complete(lateHandle.document)
            compose.waitUntil(5_000) { lateHandle.closed.get() }
            compose.waitForIdle()
            assertTrue(
                "Expected late PdfDocument closed when dismissed during unlock",
                lateHandle.closed.get(),
            )
            compose.onNodeWithTag("artifact_pdf_surface").assertDoesNotExist()
            compose.onNodeWithText("This PDF is password-protected").assertIsDisplayed()
        } finally {
            cancelAttemptGate.cancel()
        }
    }

    @Test
    fun missingLocalFileFallsBackToRemoteProblemAndFreshGenerationRecoversFromOpenFailed() {
        val missing = java.io.File(temporary.root, "swept-local.pdf")
        val item = ArtifactItem("pdf-remote-1", "Report.pdf", ArtifactKind.Pdf, null)
        val previewState =
            mutableStateOf(
                ArtifactPreviewState(
                    id = item.id,
                    item = item,
                    problem = ArtifactProblem.Temporary,
                ),
            )
        val localState = mutableStateOf<java.io.File?>(missing)
        val cachedFile = temporary.newFile("remote-recovered.pdf").apply { writeText("%PDF-1.7") }
        val recoveredHandle = FakePdfDocumentHandle(Uri.fromFile(cachedFile))
        var failOpen = true
        val opener = PdfDocumentOpener { _, _, _ ->
            if (failOpen) throw IOException("Corrupt v1") else recoveredHandle.document
        }

        attachRobolectricDisplay(compose.activity)
        compose.setContent {
            CompositionLocalProvider(LocalPdfDocumentOpener provides opener) {
                OkouTheme {
                    PdfViewerPage(
                        source =
                            ViewerMediaSource.Artifact(
                                previewState.value,
                                model = null,
                                localFile = localState.value,
                            ),
                        description = item.title,
                        modifier = Modifier.fillMaxSize(),
                        active = true,
                    )
                }
            }
        }

        // Missing local file + remote temporary failure -> shows remote load failure (not corrupt).
        compose.waitUntilExactlyOneExists(hasText("Couldn’t load PDF"), 5_000)

        // Corrupt remote file generation 1 -> shows Couldn't open PDF.
        compose.runOnIdle {
            localState.value = null
            previewState.value =
                ArtifactPreviewState(
                    id = item.id,
                    item = item,
                    content =
                        ArtifactContent.Pdf(
                            ArtifactPdfFile(
                                file = cachedFile,
                                cacheKey = "k-1",
                                pin = { Closeable {} },
                                discardUnreadable = {},
                            ),
                        ),
                )
        }
        compose.waitUntilExactlyOneExists(hasText("Couldn’t open PDF"), 5_000)

        // Freshly downloaded generation 2 at the same path & cacheKey recovers cleanly.
        failOpen = false
        compose.runOnIdle {
            previewState.value =
                ArtifactPreviewState(
                    id = item.id,
                    item = item,
                    content =
                        ArtifactContent.Pdf(
                            ArtifactPdfFile(
                                file = cachedFile,
                                cacheKey = "k-1",
                                pin = { Closeable {} },
                                discardUnreadable = {},
                            ),
                        ),
                )
        }
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_pdf_surface"), 5_000)
    }

    @Test
    fun unpinnablePdfAndNonPdfContentReportTerminalErrorsInsteadOfSpinning() {
        val cachedFile = temporary.newFile("evicted-handle.pdf").apply { writeText("%PDF-1.7") }
        val item = ArtifactItem("pdf-terminal-1", "Report.pdf", ArtifactKind.Pdf, null)
        val previewState =
            mutableStateOf(
                ArtifactPreviewState(
                    id = item.id,
                    item = item,
                    content =
                        ArtifactContent.Pdf(
                            ArtifactPdfFile(
                                file = cachedFile,
                                cacheKey = "k-evicted",
                                pin = { null },
                                discardUnreadable = {},
                            ),
                        ),
                ),
            )

        attachRobolectricDisplay(compose.activity)
        compose.setContent {
            OkouTheme {
                PdfViewerPage(
                    source = ViewerMediaSource.Artifact(previewState.value, model = null),
                    description = item.title,
                    modifier = Modifier.fillMaxSize(),
                    active = true,
                )
            }
        }

        compose.waitUntilExactlyOneExists(hasText("Couldn’t open PDF"), 5_000)
        compose.onNodeWithTag("artifact_pdf_loading_skeleton").assertDoesNotExist()

        compose.runOnIdle {
            previewState.value =
                ArtifactPreviewState(
                    id = item.id,
                    item = item,
                    content = ArtifactContent.Text("Not a PDF"),
                )
        }
        compose.waitUntilExactlyOneExists(
            hasText("No preview is available for this file"),
            5_000,
        )
        compose.onNodeWithTag("artifact_pdf_loading_skeleton").assertDoesNotExist()
    }

    @Test
    fun documentResolvedRightBeforeDisposeIsClosedWithoutLeak() {
        val pdfFile = temporary.newFile("race-dispose.pdf").apply { writeText("%PDF-1.7") }
        val handle = FakePdfDocumentHandle(Uri.fromFile(pdfFile))
        val gate = CompletableDeferred<PdfDocument>()
        val openStarted = CompletableDeferred<Unit>()
        val mounted = mutableStateOf(true)
        val opener = PdfDocumentOpener { _, _, _ ->
            openStarted.complete(Unit)
            gate.await()
        }

        attachRobolectricDisplay(compose.activity)
        compose.setContent {
            CompositionLocalProvider(LocalPdfDocumentOpener provides opener) {
                OkouTheme {
                    if (mounted.value) {
                        PdfViewerPage(
                            source = ViewerMediaSource.Local(LocalFileState.Ready(pdfFile)),
                            description = "Dispose Race PDF",
                            modifier = Modifier.fillMaxSize(),
                            active = true,
                        )
                    }
                }
            }
        }

        compose.waitUntil(5_000) { openStarted.isCompleted }
        compose.runOnIdle {
            gate.complete(handle.document)
            mounted.value = false
        }
        compose.waitForIdle()
        assertTrue(
            "Expected PdfDocument closed when disposed immediately after open completes",
            handle.closed.get(),
        )
    }

    @Test
    fun missingOrCorruptLocalFileBeforeRemotePreviewLoadsFallsBackToRemotePdf() {
        ChatListApiFixture().use { api ->
            val owners = ViewModelStore()
            val model = ArtifactCatalogModel(api.service.artifacts) { throw it }
            owners.put("catalog", model)
            try {
                val missingChecked = CompletableDeferred<Unit>()
                val missingLocal =
                    object : java.io.File(temporary.root, "swept-before-preview.pdf") {
                        override fun isFile(): Boolean {
                            missingChecked.complete(Unit)
                            return false
                        }
                    }
                val corruptLocal =
                    temporary.newFile("corrupt-before-preview.pdf").apply {
                        writeText("corrupt-local")
                    }
                val corruptAttempted = CompletableDeferred<Unit>()
                val remotePdf =
                    temporary.newFile("healthy-remote.pdf").apply { writeText("%PDF-1.7 remote") }
                val remoteHandle = FakePdfDocumentHandle(Uri.fromFile(remotePdf))
                val item = ArtifactItem("pdf-fallback-1", "Sent.pdf", ArtifactKind.Pdf, null)
                val previewState = mutableStateOf<ArtifactPreviewState?>(null)
                val localState = mutableStateOf<java.io.File?>(missingLocal)
                val opener = PdfDocumentOpener { _, uri, _ ->
                    if (uri == Uri.fromFile(remotePdf)) {
                        remoteHandle.document
                    } else {
                        corruptAttempted.complete(Unit)
                        throw IOException("Unreadable local copy")
                    }
                }

                attachRobolectricDisplay(compose.activity)
                compose.setContent {
                    CompositionLocalProvider(LocalPdfDocumentOpener provides opener) {
                        OkouTheme {
                            PdfViewerPage(
                                source =
                                    ViewerMediaSource.Artifact(
                                        previewState.value,
                                        model,
                                        localFile = localState.value,
                                    ),
                                description = item.title,
                                modifier = Modifier.fillMaxSize(),
                                active = true,
                            )
                        }
                    }
                }

                // Missing local file on frame 1 (before preview loads) must not latch OpenFailed.
                compose.waitUntil(5_000) { missingChecked.isCompleted }
                compose.waitForIdle()
                compose.onNodeWithText("Couldn’t open PDF").assertDoesNotExist()

                compose.runOnIdle {
                    previewState.value =
                        ArtifactPreviewState(
                            id = item.id,
                            item = item,
                            content =
                                ArtifactContent.Pdf(
                                    ArtifactPdfFile(
                                        file = remotePdf,
                                        cacheKey = "k-remote-1",
                                        pin = { Closeable {} },
                                        discardUnreadable = {},
                                    ),
                                ),
                        )
                }
                compose.waitUntilExactlyOneExists(hasTestTag("artifact_pdf_surface"), 5_000)

                // Corrupt local file on frame 1 (before preview loads) must also fall back cleanly.
                compose.runOnIdle {
                    previewState.value = null
                    localState.value = corruptLocal
                }
                compose.waitForIdle()
                compose.waitUntil(5_000) { corruptAttempted.isCompleted }
                compose.waitForIdle()
                compose.onNodeWithText("Couldn’t open PDF").assertDoesNotExist()

                compose.runOnIdle {
                    previewState.value =
                        ArtifactPreviewState(
                            id = item.id,
                            item = item,
                            content =
                                ArtifactContent.Pdf(
                                    ArtifactPdfFile(
                                        file = remotePdf,
                                        cacheKey = "k-remote-2",
                                        pin = { Closeable {} },
                                        discardUnreadable = {},
                                    ),
                                ),
                        )
                }
                compose.waitUntilExactlyOneExists(hasTestTag("artifact_pdf_surface"), 5_000)
            } finally {
                owners.clear()
            }
        }
    }

    @Test
    fun material3PdfThemeResolvesFastScrollDrawablesAndTracksDarkModeWithoutClosingDocument() {
        val pdfFile = temporary.newFile("themed.pdf").apply { writeText("%PDF-1.7") }
        val handle = FakePdfDocumentHandle(Uri.fromFile(pdfFile))
        val darkMode = mutableStateOf(false)
        val opener = PdfDocumentOpener { _, _, _ -> handle.document }

        attachRobolectricDisplay(compose.activity)
        compose.setContent {
            CompositionLocalProvider(LocalPdfDocumentOpener provides opener) {
                OkouTheme(dark = darkMode.value) {
                    PdfViewerPage(
                        source = ViewerMediaSource.Local(LocalFileState.Ready(pdfFile)),
                        description = "Themed PDF",
                        modifier = Modifier.fillMaxSize(),
                        active = true,
                    )
                }
            }
        }

        compose.waitUntilExactlyOneExists(hasTestTag("artifact_pdf_surface"), 5_000)
        val lightPdfView =
            checkNotNull(compose.runOnIdle { findPdfView(compose.activity.window.decorView) })
        val lightIndicatorBg =
            lightPdfView.fastScrollPageIndicatorBackgroundDrawable as GradientDrawable
        assertNotNull(lightIndicatorBg.color)
        assertFalse(lightIndicatorBg.canApplyTheme())
        assertFalse(lightPdfView.fastScrollVerticalThumbDrawable.canApplyTheme())
        val lightIndicatorFill = checkNotNull(lightIndicatorBg.color).defaultColor
        val lightTextColor =
            checkNotNull(compose.runOnIdle { readFastScrollTextColor(lightPdfView) })

        compose.runOnIdle { darkMode.value = true }
        compose.waitForIdle()
        assertFalse("Expected PdfDocument to stay open on theme toggle", handle.closed.get())
        val darkPdfView =
            checkNotNull(compose.runOnIdle { findPdfView(compose.activity.window.decorView) })
        val darkIndicatorBg =
            darkPdfView.fastScrollPageIndicatorBackgroundDrawable as GradientDrawable
        assertNotNull(darkIndicatorBg.color)
        assertFalse(darkIndicatorBg.canApplyTheme())
        assertFalse(darkPdfView.fastScrollVerticalThumbDrawable.canApplyTheme())
        val darkIndicatorFill = checkNotNull(darkIndicatorBg.color).defaultColor
        val darkTextColor = checkNotNull(compose.runOnIdle { readFastScrollTextColor(darkPdfView) })

        assertNotEquals(lightIndicatorFill, darkIndicatorFill)
        assertNotEquals(lightTextColor, darkTextColor)
        assertNotEquals(Color.BLACK, darkTextColor)
    }

    @Test
    fun largePdfDisablesPdfViewSavedStateAndStaysWithinActivityBudget() {
        val pdfFile = temporary.newFile("large.pdf").apply { writeText("%PDF-1.7") }
        val handle = FakePdfDocumentHandle(Uri.fromFile(pdfFile), pageCount = 2_500)
        val opener = PdfDocumentOpener { _, _, _ -> handle.document }

        attachRobolectricDisplay(compose.activity)
        compose.setContent {
            CompositionLocalProvider(LocalPdfDocumentOpener provides opener) {
                OkouTheme {
                    PdfViewerPage(
                        source = ViewerMediaSource.Local(LocalFileState.Ready(pdfFile)),
                        description = "Large PDF",
                        modifier = Modifier.fillMaxSize(),
                        active = true,
                    )
                }
            }
        }

        compose.waitUntilExactlyOneExists(hasTestTag("artifact_pdf_surface"), 5_000)
        val pdfView =
            checkNotNull(compose.runOnIdle { findPdfView(compose.activity.window.decorView) })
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
        val pdfFile = temporary.newFile("links-callback.pdf").apply { writeText("%PDF-links") }
        val handle = FakePdfDocumentHandle(Uri.fromFile(pdfFile))
        val opener = PdfDocumentOpener { _, _, _ -> handle.document }
        val notices = mutableListOf<CopyFeedbackNotice>()
        val launcher = PdfExternalLinkLauncher { _, _ -> false }

        attachRobolectricDisplay(compose.activity)
        compose.setContent {
            CompositionLocalProvider(
                LocalPdfDocumentOpener provides opener,
                LocalPdfExternalLinkLauncher provides launcher,
            ) {
                OkouTheme {
                    PdfViewerPage(
                        source = ViewerMediaSource.Local(LocalFileState.Ready(pdfFile)),
                        description = "Callback Links PDF",
                        modifier = Modifier.fillMaxSize(),
                        active = true,
                        chrome = ViewerPageChrome(onFeedback = { notices.add(it) }),
                    )
                }
            }
        }

        compose.waitUntilExactlyOneExists(hasTestTag("artifact_pdf_surface"), 5_000)
        val pdfView =
            checkNotNull(compose.runOnIdle { findPdfView(compose.activity.window.decorView) })
        val listener = checkNotNull(compose.runOnIdle { readLinkClickListener(pdfView) })

        assertTrue(
            compose.runOnIdle {
                listener.onLinkClicked(
                    androidx.pdf.content.ExternalLink(Uri.parse("javascript:alert(1)")),
                )
            },
        )
        compose.waitForIdle()
        assertEquals(1, notices.size)
        assertTrue(notices.last().isError)
        assertEquals("Couldn’t open this link.", compose.activity.getString(notices.last().message))
        compose.onNodeWithText("Open link?").assertDoesNotExist()

        assertTrue(
            compose.runOnIdle {
                listener.onLinkClicked(
                    androidx.pdf.content.ExternalLink(Uri.parse("mailto:support@example.com")),
                )
            },
        )
        compose.waitUntilExactlyOneExists(hasText("support@example.com"), 5_000)
        compose.onNodeWithText("Open").performClick()
        compose.waitForIdle()
        assertEquals(2, notices.size)
        assertTrue(notices.last().isError)
        assertEquals(
            "Couldn’t open an email app.",
            compose.activity.getString(notices.last().message),
        )
    }

    @Test
    fun missingProblemShowsSourceUnavailableAndLockedCardAnnouncesPolitely() {
        val item = ArtifactItem("pdf-missing", "Missing.pdf", ArtifactKind.Pdf, null)
        val lockedFile = temporary.newFile("locked-polite.pdf").apply { writeText("%PDF-locked") }
        val opener = PdfDocumentOpener { _, _, _ -> throw PdfPasswordException("Locked") }
        val sourceState =
            mutableStateOf<ViewerMediaSource>(
                ViewerMediaSource.Artifact(
                    ArtifactPreviewState(
                        id = item.id,
                        item = item,
                        problem = ArtifactProblem.Missing,
                    ),
                    model = null,
                ),
            )
        val interactiveState = mutableStateOf(true)

        attachRobolectricDisplay(compose.activity)
        compose.setContent {
            CompositionLocalProvider(
                LocalDestinationInteractive provides interactiveState.value,
                LocalPdfDocumentOpener provides opener,
                LocalPdfPasswordUnlockSupported provides true,
            ) {
                OkouTheme {
                    PdfViewerPage(
                        source = sourceState.value,
                        description = item.title,
                        modifier = Modifier.fillMaxSize(),
                        active = true,
                    )
                }
            }
        }

        compose.waitUntilExactlyOneExists(hasText("Source unavailable"), 5_000)
        compose.onNodeWithText("Retry").assertDoesNotExist()

        compose.runOnIdle {
            sourceState.value = ViewerMediaSource.Local(LocalFileState.Ready(lockedFile))
        }
        compose.waitUntilExactlyOneExists(hasText("Password required"), 5_000)
        compose.onNodeWithText("Cancel").performClick()
        compose.waitUntilExactlyOneExists(hasText("This PDF is password-protected"), 5_000)
        compose
            .onNodeWithText("This PDF is password-protected")
            .assertIsDisplayed()
            .assert(
                SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite),
            )

        compose.runOnIdle { interactiveState.value = false }
        compose.waitForIdle()
        compose
            .onNodeWithText("This PDF is password-protected")
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.LiveRegion))
    }

    private fun findPdfView(view: View): PdfView? {
        if (view is PdfView) return view
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                findPdfView(view.getChildAt(index))?.let {
                    return it
                }
            }
        }
        return null
    }

    private fun readLinkClickListener(view: PdfView): PdfView.LinkClickListener? {
        val field =
            PdfView::class.java.declaredFields.firstOrNull {
                PdfView.LinkClickListener::class.java.isAssignableFrom(it.type)
            } ?: return null
        field.isAccessible = true
        return field.get(view) as? PdfView.LinkClickListener
    }

    private fun readFastScrollTextColor(view: PdfView): Int? {
        val scroller = view.fastScroller ?: return null
        val drawer =
            scroller.javaClass.declaredFields
                .firstOrNull { it.name == "fastScrollDrawer" }
                ?.apply { isAccessible = true }
                ?.get(scroller) ?: return null
        val paint =
            drawer.javaClass.declaredFields
                .firstOrNull { TextPaint::class.java.isAssignableFrom(it.type) }
                ?.apply { isAccessible = true }
                ?.get(drawer) as? TextPaint ?: return null
        return paint.color
    }
}
