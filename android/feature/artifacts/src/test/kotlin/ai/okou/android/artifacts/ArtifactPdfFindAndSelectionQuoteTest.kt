package ai.okou.android.artifacts

import ai.okou.android.*
import android.graphics.RectF
import android.net.Uri
import android.util.SparseArray
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import androidx.pdf.*
import androidx.pdf.content.PageMatchBounds
import androidx.pdf.selection.*
import androidx.pdf.selection.model.*
import androidx.pdf.view.PdfView
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class)
@Config(qualifiers = "en-rUS-w412dp-h892dp-xxhdpi")
internal class ArtifactPdfFindAndSelectionQuoteTest : ArtifactPreviewFixture() {
    @get:Rule val temporary = TemporaryFolder()

    private fun readAppliedHighlights(): List<Highlight> = compose.runOnIdle {
        val pdfView =
            checkNotNull(findPdfView(compose.activity.window.decorView)) {
                "Expected PdfView in hierarchy"
            }
        val pageManager =
            readField(pdfView) { it.name == "pageManager" } ?: return@runOnIdle emptyList()
        val byPage =
            readField(pageManager) { it.name == "highlights" } as? Map<*, *>
                ?: return@runOnIdle emptyList()
        byPage.values.filterIsInstance<List<*>>().flatten().filterIsInstance<Highlight>()
    }

    private fun awaitActiveHighlight(pageNum: Int) =
        compose.waitUntil(5_000) {
            readAppliedHighlights().any {
                it.area.pageNum == pageNum && it.color == PdfHighlightActiveColor
            }
        }

    private fun searchMatches(
        vararg entries: Triple<String, Int, RectF>,
    ): (String, IntRange) -> SparseArray<List<PageMatchBounds>> = { query, pageRange ->
        SparseArray<List<PageMatchBounds>>().apply {
            for ((expectedQuery, page, rect) in entries) {
                if (query == expectedQuery && page in pageRange)
                    put(page, listOf(PageMatchBounds(listOf(rect), 0)))
            }
        }
    }

    private data class OpenedPdf(
        val controller: PreviewFindController,
        val handle: FakePdfDocumentHandle,
        val view: PdfView,
    )

    private fun openPdf(
        fileName: String,
        pageCount: Int = 2,
        withToolbar: Boolean = true,
        toolbarSpacer: Boolean = false,
        dark: () -> Boolean = { false },
        mounted: () -> Boolean = { true },
        selectionQuote: (() -> PdfSelectionQuoteAction?)? = null,
        onLockPaging: (Boolean) -> Unit = {},
        searchHandler: (String, IntRange) -> SparseArray<List<PageMatchBounds>> = { _, _ ->
            SparseArray()
        },
    ): OpenedPdf {
        attachRobolectricDisplay(compose.activity)
        val file = temporary.tempPdf(fileName)
        val handle = FakePdfDocumentHandle(Uri.fromFile(file), pageCount, searchHandler)
        val opener = PdfDocumentOpener { _, _, _ -> handle.document }
        val withFind = selectionQuote == null
        lateinit var controller: PreviewFindController
        compose.setContent {
            OkouTheme(dark = dark()) {
                CompositionLocalProvider(
                    LocalDestinationInteractive provides true,
                    LocalPdfDocumentOpener provides opener,
                    LocalPdfTextSearchSupported provides true,
                ) {
                    controller = rememberPreviewFindController(pageKey = fileName)
                    Column(Modifier.fillMaxSize()) {
                        if (withToolbar && withFind)
                            PreviewFindToolbarHost(
                                find = controller,
                                wide = false,
                                expanded = false,
                                wideDetailInset = false,
                            ) {
                                if (toolbarSpacer) Spacer(Modifier.height(64.dp))
                            }
                        if (mounted())
                            PdfViewerPage(
                                source = ViewerMediaSource.Local(LocalFileState.Ready(file)),
                                description = fileName,
                                modifier = Modifier.weight(1f).fillMaxSize(),
                                onLockPagingChanged = onLockPaging,
                                find = controller.takeIf { withFind },
                                selectionQuote = selectionQuote?.invoke(),
                            )
                    }
                }
            }
        }
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_pdf_surface"), 5_000)
        return OpenedPdf(compose.runOnIdle { controller }, handle, compose.requirePdfView())
    }

    private class CountingMatchList(
        private val delegate: List<PdfSearchMatch>,
        private val onRead: () -> Unit,
    ) : AbstractList<PdfSearchMatch>() {
        override val size: Int
            get() = delegate.size

        override fun get(index: Int): PdfSearchMatch {
            onRead()
            return delegate[index]
        }
    }

    @Test
    fun zeroPagePdfOpensAndDisposesWithoutCallingHighlights() {
        val mounted = mutableStateOf(true)
        val (controller, handle) =
            openPdf("empty-pages.pdf", 0, withToolbar = false, mounted = { mounted.value })

        assertFalse(controller.canFind)
        updateAndSettle { mounted.value = false }
        assertTrue(handle.closed.get())
    }

    @Test
    fun changingPdfQueryReplacesStaleHighlightsAndRestoresAfterNoMatches() {
        val controller =
            openPdf(
                    "query-switch.pdf",
                    pageCount = 12,
                    searchHandler =
                        searchMatches(
                            Triple("alpha", 0, RectF(10f, 10f, 60f, 24f)),
                            Triple("alphab", 10, RectF(20f, 30f, 80f, 46f)),
                        ),
                )
                .controller

        compose.runOnIdle { controller.open() }
        tag("artifact_find_input").performTextInput("alpha")
        awaitActiveHighlight(pageNum = 0)

        // Append directly (non-blank -> non-blank query transition) without clearing first.
        tag("artifact_find_input").performTextInput("b")
        compose.waitUntil(5_000) {
            val applied = readAppliedHighlights()
            applied.none { it.area.pageNum == 0 } &&
                applied.any { it.area.pageNum == 10 && it.color == PdfHighlightActiveColor }
        }
        tag("artifact_find_input").performTextInput("x")
        compose.waitUntilExactlyOneExists(hasText("0 / 0"), 5_000)
        tag("artifact_find_bar").assertIsDisplayed()
        compose.waitUntil(5_000) { readAppliedHighlights().isEmpty() }

        tag("artifact_find_input").performTextReplacement("alphab")
        compose.waitUntilExactlyOneExists(hasText("1 / 1"), 5_000)
        awaitActiveHighlight(pageNum = 10)
    }

    @Test
    fun denseReportReplayAvoidsPrefixCopiesAndBoundsHighlightTraversalAcrossDocumentSizes() {
        val hitsPerPage = 40
        for (pageCount in listOf(16, 1_600)) {
            var matchReads = 0
            val builder = PdfSearchResultsBuilder()
            var firstChunkSnapshot: PdfSearchResults? = null

            for (chunk in pdfSearchChunks(pageCount)) {
                val chunkPages = chunk.map { page ->
                    val pageMatches =
                        List(hitsPerPage) { hit ->
                            val y = hit * 18f
                            PdfSearchMatch(page, listOf(RectF(10f, y, 90f, y + 12f)))
                        }
                    PdfPageSearchMatches(
                        pageNum = page,
                        matches = CountingMatchList(pageMatches) { matchReads += 1 },
                    )
                }
                val snapshot = builder.appendPages(chunkPages)
                if (firstChunkSnapshot == null) firstChunkSnapshot = snapshot
            }

            val finalResults = builder.snapshot()
            val expectedTotal = pageCount * hitsPerPage
            assertEquals(expectedTotal, finalResults.size)
            // Incremental chunk publications + completion copy zero match references.
            assertEquals(0, matchReads)

            // Early snapshots remain prefix-bounded even after later chunks append.
            val firstSnapshot = checkNotNull(firstChunkSnapshot)
            assertEquals(16 * hitsPerPage, firstSnapshot.size)
            assertNull(firstSnapshot.matchAt(16 * hitsPerPage))
            if (pageCount > 16) assertNotEquals(firstSnapshot, finalResults)

            // Viewport on middle page with active hit on page 0 visits only 4 visible-neighborhood
            // pages + active page 0 = 200 matches regardless of total page count.
            val middlePage = pageCount / 2
            fun highlights(active: Int) =
                buildScopedPdfHighlights(
                    finalResults,
                    active,
                    middlePage,
                    visiblePagesCount = 1,
                    pageCount = pageCount,
                )
            matchReads = 0
            val offscreenHighlights = highlights(0)
            assertEachCount(200, offscreenHighlights.size, matchReads)
            assertEquals(0, offscreenHighlights.first().area.pageNum)
            assertEquals(PdfHighlightActiveColor, offscreenHighlights.first().color)
            assertEquals(1, offscreenHighlights.count { it.color == PdfHighlightActiveColor })

            // Active hit inside visible neighborhood deduplicates and visits only 4 pages = 160.
            val middleHitIndex = middlePage * hitsPerPage + 5
            matchReads = 0
            val overlapHighlights = highlights(middleHitIndex)
            assertEachCount(160, overlapHighlights.size, matchReads)
            assertEquals(1, overlapHighlights.count { it.color == PdfHighlightActiveColor })
            assertEquals(
                middlePage,
                overlapHighlights.first { it.color == PdfHighlightActiveColor }.area.pageNum,
            )
            assertEquals(
                pageCount - 1,
                checkNotNull(finalResults.matchAt(expectedTotal - 1)).pageNum,
            )
        }
    }
}
