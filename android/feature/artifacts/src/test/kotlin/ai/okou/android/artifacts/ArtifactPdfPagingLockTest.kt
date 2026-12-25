package ai.okou.android.artifacts

import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.LocalOkouPagePull
import ai.okou.android.OkouPagePull
import ai.okou.android.OkouTheme
import android.graphics.RectF
import android.net.Uri
import android.util.SparseArray
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.pdf.PdfDocument
import androidx.pdf.PdfRect
import androidx.pdf.selection.Selection
import androidx.pdf.selection.model.TextSelection
import androidx.pdf.view.PdfView
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class)
@Config(qualifiers = "en-rUS-w1080dp-h1920dp-mdpi")
internal class ArtifactPdfPagingLockTest : ArtifactPreviewFixture() {
    @get:Rule val temporary = TemporaryFolder()

    private class RecordingPull : OkouPagePull() {
        val releases = mutableListOf<Boolean>()

        override val canPull: Boolean = true

        override fun pull(progress: Float) = Unit

        override fun release(dismiss: Boolean) {
            releases.add(dismiss)
        }
    }

    private fun pdfHandle(
        name: String,
        widths: List<Int>,
        pageInfoHandler: (Int) -> PdfDocument.PageInfo = { page ->
            PdfDocument.PageInfo(pageNum = page, height = PageHeightPt, width = widths[page])
        },
    ): Pair<File, FakePdfDocumentHandle> {
        val file = temporary.tempPdf(name)
        val handle =
            FakePdfDocumentHandle(
                uri = Uri.fromFile(file),
                pageCount = widths.size,
                pageInfoHandler = pageInfoHandler,
            )
        return file to handle
    }

    private fun dispatchViewport(
        pdfView: PdfView,
        firstVisiblePage: Int,
        visiblePagesCount: Int,
        zoom: Float,
        widths: List<Int>,
        firstPageTopOffset: Float = 0f,
    ) {
        compose.runOnIdle {
            val listeners =
                checkNotNull(
                        readField(pdfView) { it.name == "onViewportChangedListeners" } as? List<*>,
                    )
                    .filterIsInstance<PdfView.OnViewportChangedListener>()
            assertTrue("Expected PdfViewerState viewport observer", listeners.isNotEmpty())
            val locations = SparseArray<RectF>(visiblePagesCount.coerceAtLeast(1))
            var top = firstPageTopOffset
            val endExclusive = (firstVisiblePage + visiblePagesCount).coerceAtMost(widths.size)
            for (page in firstVisiblePage until endExclusive) {
                val pageWidthPx = widths[page] * zoom
                val pageHeightPx = PageHeightPt * zoom
                locations.put(page, RectF(0f, top, pageWidthPx, top + pageHeightPx))
                top += pageHeightPx + 16f
            }
            listeners.forEach { listener ->
                listener.onViewportChanged(firstVisiblePage, visiblePagesCount, locations, zoom)
            }
        }
        compose.waitForIdle()
    }

    private fun dispatchSelection(pdfView: PdfView, selection: Selection?) {
        compose.runOnIdle {
            val listeners =
                checkNotNull(
                        readField(pdfView) { it.name == "onSelectionChangedListeners" } as? List<*>,
                    )
                    .filterIsInstance<PdfView.OnSelectionChangedListener>()
            assertTrue("Expected PdfViewerState selection observer", listeners.isNotEmpty())
            listeners.forEach { it.onSelectionChanged(selection) }
        }
        compose.waitForIdle()
    }

    private fun awaitInitialPdfLayout(
        handle: FakePdfDocumentHandle,
        pageCount: Int,
        minLayoutCalls: Int = pageCount,
        previousPdfView: PdfView? = null,
    ): PdfView {
        val expectedPages = (0 until pageCount).toList()
        var settledView: PdfView? = null
        compose.waitUntil(5_000) {
            compose.runOnIdle {
                val pdfView = findPdfView(compose.activity.window.decorView)
                val pageManager = pdfView?.let {
                    readField(it) { field -> field.name == "pageManager" }
                }
                val pages = pageManager?.let {
                    readField(it) { field -> field.name == "pages" } as? SparseArray<*>
                }
                val ready =
                    pdfView != null &&
                        pdfView !== previousPdfView &&
                        pdfView.pdfDocument === handle.document &&
                        (pages?.size() ?: 0) >= pageCount &&
                        handle.pageInfoRequests.isNotEmpty() &&
                        handle.layoutPageInfoRequests.size >= minLayoutCalls &&
                        handle.layoutPageInfoRequests.containsAll(expectedPages)
                if (ready) settledView = pdfView
                ready
            }
        }
        compose.waitForIdle()
        return checkNotNull(settledView)
    }

    private fun waitForLock(expected: Boolean, lockStates: List<Boolean>) {
        compose.waitUntil(5_000) { compose.runOnIdle { lockStates.lastOrNull() == expected } }
    }

    private fun dragDown(distancePx: Float) {
        tag("artifact_preview").performTouchInput {
            down(Offset(width / 2f, height * 0.2f))
            repeat(10) { moveBy(Offset(0f, distancePx / 10f)) }
            advanceEventTime(200)
            moveBy(Offset.Zero)
            up()
        }
        compose.waitForIdle()
    }

    @Test
    fun scrollReversePinchAndViewportResizeReusePageWidthsAndUpdatePagingLock() {
        attachRobolectricDisplay(compose.activity)
        val widths = listOf(612, 792, 612)
        val (file, handle) = pdfHandle("mixed.pdf", widths)
        val opener = PdfDocumentOpener { _, _, _ -> handle.document }
        val lockStates = mutableListOf<Boolean>()
        var viewportWidth by mutableStateOf(1_080.dp)

        compose.setContent {
            OkouTheme {
                CompositionLocalProvider(
                    LocalDestinationInteractive provides true,
                    LocalPdfDocumentOpener provides opener,
                ) {
                    Box(Modifier.width(viewportWidth).fillMaxHeight()) {
                        PdfViewerPage(
                            source = ViewerMediaSource.Local(LocalFileState.Ready(file)),
                            description = "Mixed width PDF",
                            modifier = Modifier.fillMaxSize(),
                            onLockPagingChanged = { lockStates.add(it) },
                        )
                    }
                }
            }
        }

        compose.waitUntilExactlyOneExists(hasTestTag("artifact_pdf_surface"), 5_000)
        val pdfView = awaitInitialPdfLayout(handle, widths.size)
        waitForLock(false, lockStates)
        assertEquals(listOf(0), handle.pageInfoRequests.toList())

        // Initial visiblePagesCount 0 -> 1 on page 0 keeps normalized range 0..0 without extra
        // lookup.
        dispatchViewport(pdfView, firstVisiblePage = 0, visiblePagesCount = 1, zoom = 1.6f, widths)
        waitForLock(false, lockStates)
        assertEquals(listOf(0), handle.pageInfoRequests.toList())

        // Forward overlapping scroll: [0, 1] -> [1] -> [1, 2] -> [2].
        dispatchViewport(pdfView, firstVisiblePage = 0, visiblePagesCount = 2, zoom = 1.6f, widths)
        waitForLock(true, lockStates)
        assertEquals(listOf(0, 1), handle.pageInfoRequests.toList())

        dispatchViewport(pdfView, firstVisiblePage = 1, visiblePagesCount = 1, zoom = 1.6f, widths)
        waitForLock(true, lockStates)
        assertEquals(listOf(0, 1), handle.pageInfoRequests.toList())

        dispatchViewport(pdfView, firstVisiblePage = 1, visiblePagesCount = 2, zoom = 1.6f, widths)
        waitForLock(true, lockStates)
        assertEquals(listOf(0, 1, 2), handle.pageInfoRequests.toList())

        dispatchViewport(pdfView, firstVisiblePage = 2, visiblePagesCount = 1, zoom = 1.6f, widths)
        waitForLock(false, lockStates)
        assertEquals(listOf(0, 1, 2), handle.pageInfoRequests.toList())

        // Reverse scroll back through [1, 2] -> [1] -> [0, 1] -> [0]: zero extra lookups.
        dispatchViewport(pdfView, firstVisiblePage = 1, visiblePagesCount = 2, zoom = 1.6f, widths)
        waitForLock(true, lockStates)
        dispatchViewport(pdfView, firstVisiblePage = 1, visiblePagesCount = 1, zoom = 1.6f, widths)
        waitForLock(true, lockStates)
        dispatchViewport(pdfView, firstVisiblePage = 0, visiblePagesCount = 2, zoom = 1.6f, widths)
        waitForLock(true, lockStates)
        dispatchViewport(pdfView, firstVisiblePage = 0, visiblePagesCount = 1, zoom = 1.6f, widths)
        waitForLock(false, lockStates)
        assertEquals(listOf(0, 1, 2), handle.pageInfoRequests.toList())

        // Pinch zoom on page 0 and across [0, 1]: zero extra lookups.
        dispatchViewport(pdfView, firstVisiblePage = 0, visiblePagesCount = 1, zoom = 2.0f, widths)
        waitForLock(true, lockStates)
        dispatchViewport(pdfView, firstVisiblePage = 0, visiblePagesCount = 2, zoom = 1.6f, widths)
        waitForLock(true, lockStates)
        dispatchViewport(pdfView, firstVisiblePage = 0, visiblePagesCount = 2, zoom = 1.2f, widths)
        waitForLock(false, lockStates)
        assertEquals(listOf(0, 1, 2), handle.pageInfoRequests.toList())

        // Viewport width shrinks on page 2 (612pt at 1.6x): 900/612 = 1.47 < 1.6 locks paging
        // without lookups. PdfView.onLayout scales its own zoom proportionally on width changes,
        // so re-dispatch the same 1.6x viewport after each resize to check the viewport threshold.
        dispatchViewport(pdfView, firstVisiblePage = 2, visiblePagesCount = 1, zoom = 1.6f, widths)
        waitForLock(false, lockStates)
        compose.runOnIdle { viewportWidth = 900.dp }
        compose.waitForIdle()
        dispatchViewport(pdfView, firstVisiblePage = 2, visiblePagesCount = 1, zoom = 1.6f, widths)
        waitForLock(true, lockStates)
        compose.runOnIdle { viewportWidth = 1_080.dp }
        compose.waitForIdle()
        dispatchViewport(pdfView, firstVisiblePage = 2, visiblePagesCount = 1, zoom = 1.6f, widths)
        waitForLock(false, lockStates)
        assertEquals(listOf(0, 1, 2), handle.pageInfoRequests.toList())
    }

    @Test
    fun replacingDocumentAtSamePageIndicesDiscardsPreviousWidthsAndRecomputesPagingLock() {
        attachRobolectricDisplay(compose.activity)
        val widthsA = listOf(792, 792)
        val widthsB = listOf(612, 612)
        val (fileA, handleA) = pdfHandle("wide-a.pdf", widthsA)
        val (fileB, handleB) = pdfHandle("narrow-b.pdf", widthsB)
        val opener = PdfDocumentOpener { _, uri, _ ->
            if (uri == Uri.fromFile(fileA)) handleA.document else handleB.document
        }
        var activeFile by mutableStateOf(fileA)
        val lockStates = mutableListOf<Boolean>()

        compose.setContent {
            OkouTheme {
                CompositionLocalProvider(
                    LocalDestinationInteractive provides true,
                    LocalPdfDocumentOpener provides opener,
                ) {
                    PdfViewerPage(
                        source = ViewerMediaSource.Local(LocalFileState.Ready(activeFile)),
                        description = "Document switch PDF",
                        modifier = Modifier.fillMaxSize(),
                        onLockPagingChanged = { lockStates.add(it) },
                    )
                }
            }
        }

        compose.waitUntilExactlyOneExists(hasTestTag("artifact_pdf_surface"), 5_000)
        val viewA = awaitInitialPdfLayout(handleA, widthsA.size)
        dispatchViewport(viewA, firstVisiblePage = 0, visiblePagesCount = 2, zoom = 1.6f, widthsA)
        waitForLock(true, lockStates)
        assertEquals(listOf(0, 1), handleA.pageInfoRequests.toList())

        // Switch to a different document at the same page indices 0..1 (612pt vs 792pt).
        compose.runOnIdle { activeFile = fileB }
        compose.waitForIdle()
        compose.waitUntil(5_000) { compose.runOnIdle { handleA.closed.get() } }
        val viewB = awaitInitialPdfLayout(handleB, widthsB.size, previousPdfView = viewA)
        dispatchViewport(viewB, firstVisiblePage = 0, visiblePagesCount = 2, zoom = 1.6f, widthsB)
        waitForLock(false, lockStates)
        assertEquals(listOf(0, 1), handleB.pageInfoRequests.toList())
        dispatchViewport(viewB, firstVisiblePage = 0, visiblePagesCount = 2, zoom = 1.85f, widthsB)
        waitForLock(true, lockStates)
        dispatchViewport(viewB, firstVisiblePage = 0, visiblePagesCount = 2, zoom = 1.6f, widthsB)
        waitForLock(false, lockStates)
        assertEquals(listOf(0, 1), handleB.pageInfoRequests.toList())
    }

    @Test
    fun failedPageWidthReadRecoversAndDarkModeToggleReusesCachedWidths() {
        attachRobolectricDisplay(compose.activity)
        val widths = listOf(612, 792)
        val failPage1 = AtomicBoolean(false)
        val (file, handle) =
            pdfHandle("recover.pdf", widths) { page ->
                if (page == 1 && failPage1.get()) {
                    throw IllegalStateException("Transient isolated service error")
                }
                PdfDocument.PageInfo(pageNum = page, height = PageHeightPt, width = widths[page])
            }
        val opener = PdfDocumentOpener { _, _, _ -> handle.document }
        var darkMode by mutableStateOf(false)
        val lockStates = mutableListOf<Boolean>()

        compose.setContent {
            OkouTheme(dark = darkMode) {
                CompositionLocalProvider(
                    LocalDestinationInteractive provides true,
                    LocalPdfDocumentOpener provides opener,
                ) {
                    PdfViewerPage(
                        source = ViewerMediaSource.Local(LocalFileState.Ready(file)),
                        description = "Recovery PDF",
                        modifier = Modifier.fillMaxSize(),
                        onLockPagingChanged = { lockStates.add(it) },
                    )
                }
            }
        }

        compose.waitUntilExactlyOneExists(hasTestTag("artifact_pdf_surface"), 5_000)
        val lightView = awaitInitialPdfLayout(handle, widths.size)
        waitForLock(false, lockStates)
        assertEquals(listOf(0), handle.pageInfoRequests.toList())

        failPage1.set(true)
        dispatchViewport(
            lightView,
            firstVisiblePage = 0,
            visiblePagesCount = 2,
            zoom = 1.6f,
            widths,
        )
        compose.waitUntil(5_000) { compose.runOnIdle { handle.pageInfoRequests.size == 2 } }
        assertEquals(listOf(0, 1), handle.pageInfoRequests.toList())
        waitForLock(false, lockStates)

        // Clearing the transient error allows page 1 to recover and lock paging.
        failPage1.set(false)
        dispatchViewport(
            lightView,
            firstVisiblePage = 1,
            visiblePagesCount = 1,
            zoom = 1.6f,
            widths,
        )
        waitForLock(true, lockStates)
        assertEquals(listOf(0, 1, 1), handle.pageInfoRequests.toList())

        // Toggling dark mode keeps the document open and reuses cached widths with zero extra
        // lookups.
        val layoutCallsBeforeDark = handle.layoutPageInfoRequests.size
        compose.runOnIdle { darkMode = true }
        compose.waitForIdle()
        val darkView =
            awaitInitialPdfLayout(
                handle,
                widths.size,
                minLayoutCalls = layoutCallsBeforeDark + widths.size,
                previousPdfView = lightView,
            )
        assertFalse(handle.closed.get())
        dispatchViewport(darkView, firstVisiblePage = 0, visiblePagesCount = 2, zoom = 1.6f, widths)
        waitForLock(true, lockStates)
        assertEquals(listOf(0, 1, 1), handle.pageInfoRequests.toList())
    }

    @Test
    fun selectionFindAndPullToDismissRemainIntactWithCachedWidths() {
        attachRobolectricDisplay(compose.activity)
        val widths = listOf(612, 792)
        val (file, handle) = pdfHandle("gestures.pdf", widths)
        val opener = PdfDocumentOpener { _, _, _ -> handle.document }
        val pull = RecordingPull()
        var pagingLocked by mutableStateOf(false)
        lateinit var findController: PreviewFindController

        compose.setContent {
            OkouTheme {
                CompositionLocalProvider(
                    LocalDestinationInteractive provides true,
                    LocalOkouPagePull provides pull,
                    LocalPdfDocumentOpener provides opener,
                    LocalPdfTextSearchSupported provides true,
                ) {
                    findController = rememberPreviewFindController(pageKey = "gestures.pdf")
                    ImageViewerSurface(
                        wide = false,
                        expanded = false,
                        setExpanded = {},
                        toolbar = { _, _ -> },
                    ) { modifier ->
                        PreviewPullLock(pagingLocked)
                        PdfViewerPage(
                            source = ViewerMediaSource.Local(LocalFileState.Ready(file)),
                            description = "Gestures PDF",
                            modifier = modifier.fillMaxSize(),
                            onLockPagingChanged = { pagingLocked = it },
                            find = findController,
                        )
                    }
                }
            }
        }

        compose.waitUntilExactlyOneExists(hasTestTag("artifact_pdf_surface"), 5_000)
        val pdfView = awaitInitialPdfLayout(handle, widths.size)

        // Unzoomed at top of page 0: pull-to-dismiss succeeds.
        dispatchViewport(
            pdfView,
            firstVisiblePage = 0,
            visiblePagesCount = 1,
            zoom = 1.6f,
            widths = widths,
            firstPageTopOffset = 0f,
        )
        compose.waitUntil(5_000) { compose.runOnIdle { !pagingLocked } }
        dragDown(distancePx = 800f)
        assertEquals(listOf(true), pull.releases)

        // Wide page 1 at 1.6x locks paging and blocks pull-to-dismiss.
        dispatchViewport(
            pdfView,
            firstVisiblePage = 0,
            visiblePagesCount = 2,
            zoom = 1.6f,
            widths = widths,
            firstPageTopOffset = 0f,
        )
        compose.waitUntil(5_000) { compose.runOnIdle { pagingLocked } }
        dragDown(distancePx = 800f)
        assertEquals(listOf(true), pull.releases)

        // Return to unzoomed page 0, then verify text selection locks paging and blocks pull.
        dispatchViewport(
            pdfView,
            firstVisiblePage = 0,
            visiblePagesCount = 1,
            zoom = 1.6f,
            widths = widths,
            firstPageTopOffset = 0f,
        )
        compose.waitUntil(5_000) { compose.runOnIdle { !pagingLocked } }
        dispatchSelection(
            pdfView,
            TextSelection("Selected paragraph", listOf(PdfRect(0, 10f, 10f, 120f, 24f))),
        )
        compose.waitUntil(5_000) { compose.runOnIdle { pagingLocked } }
        dragDown(distancePx = 800f)
        assertEquals(listOf(true), pull.releases)

        dispatchSelection(pdfView, null)
        compose.waitUntil(5_000) { compose.runOnIdle { !pagingLocked } }

        // Opening Find locks paging and blocks pull; closing Find releases both without extra
        // lookups.
        compose.runOnIdle { findController.open() }
        compose.waitUntil(5_000) { compose.runOnIdle { pagingLocked } }
        dragDown(distancePx = 800f)
        assertEquals(listOf(true), pull.releases)

        compose.runOnIdle { findController.close() }
        compose.waitUntil(5_000) { compose.runOnIdle { !pagingLocked } }
        assertEquals(listOf(0, 1), handle.pageInfoRequests.toList())
    }

    private companion object {
        // Keep a single page taller than the 1920px viewport so initial layout mounts only page 0.
        const val PageHeightPt = 2_400
    }
}
