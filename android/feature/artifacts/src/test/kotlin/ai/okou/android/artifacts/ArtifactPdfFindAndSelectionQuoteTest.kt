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
import androidx.core.net.toUri
import androidx.pdf.*
import androidx.pdf.content.PageMatchBounds
import androidx.pdf.selection.*
import androidx.pdf.selection.model.*
import androidx.pdf.view.PdfView
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class)
@Config(qualifiers = "en-rUS-w412dp-h892dp-xxhdpi")
internal class ArtifactPdfFindAndSelectionQuoteTest : ArtifactPreviewFixture() {
    @get:Rule val temporary = TemporaryFolder()

    private class FakeSession : SelectionMenuSession {
        var closed: Boolean = false
            private set

        override fun close() {
            closed = true
        }
    }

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

    private fun awaitActiveHighlight(pageNum: Int? = null) =
        compose.waitUntil(5_000) {
            readAppliedHighlights().any {
                (pageNum == null || it.area.pageNum == pageNum) &&
                    it.color == PdfHighlightActiveColor
            }
        }

    private fun searchMatches(
        vararg entries: Triple<String, Int, RectF>,
        ignoreCase: Boolean = false,
    ): (String, IntRange) -> SparseArray<List<PageMatchBounds>> = { query, pageRange ->
        SparseArray<List<PageMatchBounds>>().apply {
            for ((expectedQuery, page, rect) in entries) {
                if (query.equals(expectedQuery, ignoreCase = ignoreCase) && page in pageRange)
                    put(page, listOf(PageMatchBounds(listOf(rect), 0)))
            }
        }
    }

    private fun quoteAction(
        recorded: MutableList<String>,
        accepted: Boolean = true,
        canQuote: (String) -> Boolean = { it.trim().isNotEmpty() },
    ): PdfSelectionQuoteAction =
        PdfSelectionQuoteAction(
            label = "Quote",
            canQuote = canQuote,
            onQuote = { text ->
                recorded += text
                accepted
            },
        )

    private fun clickQuoteItem(item: SelectionMenuComponent) {
        val session = FakeSession()
        compose.runOnIdle { item.onClick.invoke(session) }
        compose.waitForIdle()
        assertTrue(session.closed)
    }

    private data class OpenedPdf(
        val controller: PreviewFindController,
        val handle: FakePdfDocumentHandle,
        val view: PdfView,
    )

    private fun openPdf(
        fileName: String,
        pageCount: Int = 2,
        searchSupported: Boolean = true,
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
                    LocalPdfTextSearchSupported provides searchSupported,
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

    private fun dispatchViewport(
        pdfView: PdfView,
        firstVisiblePage: Int,
        visiblePagesCount: Int,
        pageCount: Int,
    ) {
        compose.runOnIdle {
            val listeners =
                checkNotNull(
                        readField(pdfView) { it.name == "onViewportChangedListeners" } as? List<*>,
                    )
                    .filterIsInstance<PdfView.OnViewportChangedListener>()
            assertTrue("Expected PdfViewerState viewport observer", listeners.isNotEmpty())
            val locations = SparseArray<RectF>(visiblePagesCount.coerceAtLeast(1))
            var top = 0f
            val endExclusive = (firstVisiblePage + visiblePagesCount).coerceAtMost(pageCount)
            for (page in firstVisiblePage until endExclusive) {
                locations.put(page, RectF(0f, top, 600f, top + 800f))
                top += 816f
            }
            listeners.forEach { listener ->
                listener.onViewportChanged(firstVisiblePage, visiblePagesCount, locations, 1.0f)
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

    private fun prepareMenu(pdfView: PdfView): List<ContextMenuComponent> = compose.runOnIdle {
        val preparers =
            checkNotNull(readField(pdfView) { it.name == "selectionMenuItemPreparers" } as? List<*>)
                .filterIsInstance<PdfView.SelectionMenuItemPreparer>()
        val items =
            mutableListOf<ContextMenuComponent>(
                SelectionMenuComponent(PdfSelectionMenuKeys.CopyKey, "Copy", "Copy") {},
                SelectionMenuComponent(
                    PdfSelectionMenuKeys.SelectAllKey,
                    "Select all",
                    "Select all",
                ) {},
            )
        preparers.forEach { it.onPrepareSelectionMenuItems(items) }
        items
    }

    private fun quoteItem(items: List<ContextMenuComponent>): SelectionMenuComponent? =
        items.filterIsInstance<SelectionMenuComponent>().firstOrNull { it.key == PdfQuoteMenuKey }

    @Test
    fun pdfWithoutSearchFeatureHidesFindCapability() {
        val opened =
            openPdf("unsupported.pdf", pageCount = 3, searchSupported = false, withToolbar = false)
        assertFalse(opened.controller.canFind)
    }

    @Test
    fun pdfSearchChunksPagesAppliesMultiplyHighlightsLocksPagingAndClearsOnClose() {
        val lockStates = mutableListOf<Boolean>()
        val (controller, handle) =
            openPdf(
                "chunked.pdf",
                pageCount = 20,
                toolbarSpacer = true,
                onLockPaging = { lockStates.add(it) },
                searchHandler =
                    searchMatches(
                        Triple("budget", 0, RectF(10f, 20f, 80f, 36f)),
                        Triple("budget", 18, RectF(20f, 40f, 90f, 56f)),
                        ignoreCase = true,
                    ),
            )

        assertTrue(controller.canFind)
        compose.waitUntil(5_000) { compose.runOnIdle { lockStates.lastOrNull() == false } }

        compose.runOnIdle { controller.open() }
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_find_input"), 5_000)
        compose.waitUntil(5_000) { compose.runOnIdle { lockStates.lastOrNull() == true } }
        tag("artifact_find_input").performTextInput("budget")
        compose.waitUntilExactlyOneExists(hasText("1 / 2"), 5_000)

        val expected = listOf("budget" to (0..15), "budget" to (16..19))
        assertEquals(expected, handle.searchedRanges.toList())
        awaitActiveHighlight(pageNum = 0)

        // Navigate to second match on page 18 (outside initial viewport -> still highlighted).
        tag("artifact_find_next").performClick()
        compose.waitUntilExactlyOneExists(hasText("2 / 2"), 5_000)
        awaitActiveHighlight(pageNum = 18)

        // Closing Find clears highlights and releases paging lock.
        compose.onNodeWithContentDescription("Close find").performClick()
        compose.waitUntil(5_000) { readAppliedHighlights().isEmpty() }
        compose.waitUntil(5_000) { compose.runOnIdle { lockStates.lastOrNull() == false } }
    }

    @Test
    fun pdfThemeToggleReappliesHighlightsWithoutClosingDocument() {
        val darkMode = mutableStateOf(false)
        val (controller, handle) =
            openPdf(
                "themed-find.pdf",
                dark = { darkMode.value },
                searchHandler = searchMatches(Triple("okou", 0, RectF(5f, 5f, 40f, 20f))),
            )

        compose.runOnIdle { controller.open() }
        tag("artifact_find_input").performTextInput("okou")
        compose.waitUntilExactlyOneExists(hasText("1 / 1"), 5_000)
        awaitActiveHighlight()

        compose.runOnIdle { darkMode.value = true }
        compose.waitForIdle()
        assertFalse(handle.closed.get())
        awaitActiveHighlight()
    }

    @Test
    fun zeroPagePdfOpensAndDisposesWithoutCallingHighlights() {
        val mounted = mutableStateOf(true)
        val (controller, handle) =
            openPdf("empty-pages.pdf", 0, withToolbar = false, mounted = { mounted.value })

        assertFalse(controller.canFind)
        compose.runOnIdle { mounted.value = false }
        compose.waitForIdle()
        assertTrue(handle.closed.get())
    }

    @Test
    fun changingPdfQueryReplacesStaleHighlightsWithNewMatch() {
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
    }

    @Test
    fun pdfQueryTransitionThroughZeroMatchesReappliesHighlightsWhenRestored() {
        val searchHandler = searchMatches(Triple("alpha", 10, RectF(20f, 30f, 80f, 46f)))
        val controller =
            openPdf("query-zero-restore.pdf", pageCount = 12, searchHandler = searchHandler)
                .controller

        compose.runOnIdle { controller.open() }
        tag("artifact_find_input").performTextInput("alpha")
        compose.waitUntilExactlyOneExists(hasText("1 / 1"), 5_000)
        awaitActiveHighlight(pageNum = 10)

        tag("artifact_find_input").performTextInput("x")
        compose.waitUntilExactlyOneExists(hasText("0 / 0"), 5_000)
        tag("artifact_find_bar").assertIsDisplayed()
        compose.waitUntil(5_000) { readAppliedHighlights().isEmpty() }

        tag("artifact_find_input").performTextReplacement("alpha")
        compose.waitUntilExactlyOneExists(hasText("1 / 1"), 5_000)
        awaitActiveHighlight(pageNum = 10)
    }

    @Test
    fun textAndLinkSelectionsAppendQuoteItemAndCloseSessionOnClick() {
        val quoted = mutableListOf<String>()
        val lockStates = mutableListOf<Boolean>()
        val action = quoteAction(quoted)
        val pdfView =
            openPdf("report.pdf", selectionQuote = { action }, onLockPaging = { lockStates += it })
                .view
        val bounds = listOf(PdfRect(0, 12f, 20f, 180f, 44f))

        dispatchSelection(pdfView, TextSelection("Quarterly margin rose 14%.", bounds))
        assertTrue(lockStates.lastOrNull() == true)

        val menu = prepareMenu(pdfView)
        assertEquals(3, menu.size)
        assertEquals(PdfSelectionMenuKeys.CopyKey, menu[0].key)
        assertEquals(PdfSelectionMenuKeys.SelectAllKey, menu[1].key)
        val item = checkNotNull(quoteItem(menu))
        assertEquals("Quote", item.label)
        assertEquals("Quote", item.contentDescription)
        clickQuoteItem(item)

        val hyperLinkSelection =
            HyperLinkSelection("https://okou.ai/docs".toUri(), "Architecture Guide", bounds)
        dispatchSelection(pdfView, hyperLinkSelection)
        clickQuoteItem(checkNotNull(quoteItem(prepareMenu(pdfView))))

        val goToLinkSelection =
            GoToLinkSelection(GoToLinkSelection.Destination(1, 0f, 0f, 1f), "Appendix B", bounds)
        dispatchSelection(pdfView, goToLinkSelection)
        clickQuoteItem(checkNotNull(quoteItem(prepareMenu(pdfView))))

        val expected = listOf("Quarterly margin rose 14%.", "Architecture Guide", "Appendix B")
        assertEquals(expected, quoted)
    }

    @Test
    fun whitespaceAndNonTextSelectionsOmitQuoteItem() {
        val action =
            quoteAction(mutableListOf()) { text ->
                text.any { !it.isWhitespace() && it != '\u00A0' && it != '\uFEFF' }
            }
        val pdfView = openPdf("blank.pdf", selectionQuote = { action }).view
        val bounds = listOf(PdfRect(0, 10f, 10f, 60f, 24f))

        dispatchSelection(pdfView, TextSelection("  \n\t\u00A0\uFEFF ", bounds))
        assertNull(quoteItem(prepareMenu(pdfView)))

        dispatchSelection(
            pdfView,
            object : Selection {
                override val bounds: List<PdfRect> = bounds
            },
        )
        assertNull(quoteItem(prepareMenu(pdfView)))

        dispatchSelection(pdfView, null)
        assertNull(quoteItem(prepareMenu(pdfView)))
    }

    @Test
    fun dynamicSelectionQuoteUpdatesWithoutRecreatingPdfViewAndRevalidatesStaleClicks() {
        val quoted = mutableListOf<String>()
        val actionState = mutableStateOf<PdfSelectionQuoteAction?>(null)
        val (_, handle, initialPdfView) =
            openPdf("dynamic.pdf", selectionQuote = { actionState.value })
        val bounds = listOf(PdfRect(0, 10f, 10f, 120f, 24f))

        dispatchSelection(initialPdfView, TextSelection("Live selection", bounds))
        assertNull(quoteItem(prepareMenu(initialPdfView)))

        // Transition null -> non-null without recreating PdfView (guards androidx.pdf factory
        // freeze)
        compose.runOnIdle { actionState.value = quoteAction(quoted) }
        compose.waitForIdle()
        assertSame(initialPdfView, compose.requirePdfView())
        assertFalse(handle.closed.get())

        clickQuoteItem(checkNotNull(quoteItem(prepareMenu(initialPdfView))))
        assertEquals(listOf("Live selection"), quoted)

        // Capture a menu item, revoke eligibility (non-null -> null), and verify PdfView is kept
        // and clicking the stale item revalidates without quoting.
        dispatchSelection(initialPdfView, TextSelection("Captured text", bounds))
        val staleItem = checkNotNull(quoteItem(prepareMenu(initialPdfView)))
        compose.runOnIdle { actionState.value = null }
        compose.waitForIdle()
        assertSame(initialPdfView, compose.requirePdfView())
        assertNull(quoteItem(prepareMenu(initialPdfView)))
        clickQuoteItem(staleItem)
        assertEquals(listOf("Live selection"), quoted)

        // Rejected quote (onQuote returns false) still closes the selection menu session cleanly.
        val rejected = mutableListOf<String>()
        compose.runOnIdle { actionState.value = quoteAction(rejected, accepted = false) }
        compose.waitForIdle()
        assertSame(initialPdfView, compose.requirePdfView())
        dispatchSelection(initialPdfView, TextSelection("Rejected text", bounds))
        clickQuoteItem(checkNotNull(quoteItem(prepareMenu(initialPdfView))))
        assertEquals(listOf("Rejected text"), rejected)
    }

    @Test
    fun densePdfSearchScopesHighlightsAcrossViewportScrollNextPreviousThemeAndClose() {
        val pageCount = 36
        val hitsPerPage = 4
        val totalHits = pageCount * hitsPerPage
        val darkMode = mutableStateOf(false)
        val lockStates = mutableListOf<Boolean>()
        val (controller, handle, pdfView) =
            openPdf(
                "dense-report.pdf",
                pageCount = pageCount,
                toolbarSpacer = true,
                dark = { darkMode.value },
                onLockPaging = { lockStates.add(it) },
                searchHandler = { query, pageRange ->
                    SparseArray<List<PageMatchBounds>>().apply {
                        if (query == "processed") {
                            for (page in pageRange) {
                                val pageHits =
                                    List(hitsPerPage) { hit ->
                                        val top = 20f + hit * 30f
                                        val rects =
                                            if (
                                                (page == 0 && hit == 0) ||
                                                    (page == pageCount - 1 &&
                                                        hit == hitsPerPage - 1)
                                            ) {
                                                listOf(
                                                    RectF(10f, top, 80f, top + 10f),
                                                    RectF(10f, top + 12f, 60f, top + 22f),
                                                )
                                            } else {
                                                listOf(RectF(10f, top, 80f, top + 12f))
                                            }
                                        PageMatchBounds(rects, hit)
                                    }
                                put(page, pageHits)
                            }
                        }
                    }
                },
            )

        compose.runOnIdle { controller.open() }
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_find_input"), 5_000)
        compose.waitUntil(5_000) { compose.runOnIdle { lockStates.lastOrNull() == true } }
        tag("artifact_find_input").performTextInput("processed")
        compose.waitUntilExactlyOneExists(hasText("1 / $totalHits"), 5_000)
        assertEquals(
            listOf("processed" to (0..15), "processed" to (16..31), "processed" to (32..35)),
            handle.searchedRanges.toList(),
        )
        compose.waitUntil(5_000) {
            readAppliedHighlights().count {
                it.area.pageNum == 0 && it.color == PdfHighlightActiveColor
            } == 2
        }

        // Scroll away to middle page 20 (neighborhood 19..22) while active hit stays on page 0.
        dispatchViewport(pdfView, firstVisiblePage = 20, visiblePagesCount = 1, pageCount)
        compose.waitUntil(5_000) {
            readAppliedHighlights().map { it.area.pageNum }.toSet() == setOf(0, 19, 20, 21, 22)
        }
        val scrolledHighlights = readAppliedHighlights()
        assertEquals(21, scrolledHighlights.size)
        assertEquals(
            2,
            scrolledHighlights.count {
                it.area.pageNum == 0 && it.color == PdfHighlightActiveColor
            },
        )
        assertEquals(
            3,
            scrolledHighlights.count { it.area.pageNum == 0 && it.color == PdfHighlightMatchColor },
        )

        // Next moves to match 1 (single rect on page 0), then Previous wraps to the last match on
        // offscreen page 35 (2 rects).
        tag("artifact_find_next").performClick()
        compose.waitUntilExactlyOneExists(hasText("2 / $totalHits"), 5_000)
        compose.waitUntil(5_000) {
            readAppliedHighlights().count {
                it.area.pageNum == 0 && it.color == PdfHighlightActiveColor
            } == 1
        }
        tag("artifact_find_prev").performClick()
        compose.waitUntilExactlyOneExists(hasText("1 / $totalHits"), 5_000)
        tag("artifact_find_prev").performClick()
        compose.waitUntilExactlyOneExists(hasText("$totalHits / $totalHits"), 5_000)
        compose.waitUntil(5_000) {
            readAppliedHighlights().count {
                it.area.pageNum == pageCount - 1 && it.color == PdfHighlightActiveColor
            } == 2
        }

        // Re-center viewport at page 20 and confirm only 19..22 + offscreen active page 35 remain.
        dispatchViewport(pdfView, firstVisiblePage = 20, visiblePagesCount = 1, pageCount)
        compose.waitUntil(5_000) {
            readAppliedHighlights().map { it.area.pageNum }.toSet() == setOf(19, 20, 21, 22, 35)
        }
        val wrappedHighlights = readAppliedHighlights()
        assertEquals(21, wrappedHighlights.size)
        assertEquals(
            2,
            wrappedHighlights.count {
                it.area.pageNum == 35 && it.color == PdfHighlightActiveColor
            },
        )

        // Theme toggle preserves highlights without closing the document.
        compose.runOnIdle { darkMode.value = true }
        compose.waitForIdle()
        assertFalse(handle.closed.get())
        compose.waitUntil(5_000) {
            readAppliedHighlights().count {
                it.area.pageNum == 35 && it.color == PdfHighlightActiveColor
            } == 2
        }

        compose.onNodeWithContentDescription("Close find").performClick()
        compose.waitUntil(5_000) { readAppliedHighlights().isEmpty() }
        compose.waitUntil(5_000) { compose.runOnIdle { lockStates.lastOrNull() == false } }
    }

    @Test
    fun sparsePdfSearchStreamsIncrementalCountsAndDropsCancelledChunks() {
        val invoiceChunk1Entered = CountDownLatch(1)
        val releaseInvoiceChunk1 = CountDownLatch(1)
        val cancelChunk1Entered = CountDownLatch(1)
        val releaseCancelChunk1 = CountDownLatch(1)
        val cancelChunk1Finished = CountDownLatch(1)
        val lockStates = mutableListOf<Boolean>()
        val (controller, handle) =
            openPdf(
                "sparse-progressive.pdf",
                pageCount = 48,
                toolbarSpacer = true,
                onLockPaging = { lockStates.add(it) },
                searchHandler = { query, pageRange ->
                    SparseArray<List<PageMatchBounds>>().apply {
                        when (query) {
                            "invoice" ->
                                when (pageRange) {
                                    0..15 ->
                                        put(
                                            2,
                                            listOf(
                                                PageMatchBounds(
                                                    listOf(RectF(10f, 10f, 60f, 24f)),
                                                    0,
                                                ),
                                            ),
                                        )
                                    16..31 -> {
                                        invoiceChunk1Entered.countDown()
                                        releaseInvoiceChunk1.await(5, TimeUnit.SECONDS)
                                    }
                                    32..47 ->
                                        put(
                                            45,
                                            listOf(
                                                PageMatchBounds(
                                                    listOf(RectF(20f, 30f, 80f, 44f)),
                                                    0,
                                                ),
                                            ),
                                        )
                                }
                            "cancelme" ->
                                when (pageRange) {
                                    0..15 ->
                                        put(
                                            1,
                                            listOf(
                                                PageMatchBounds(
                                                    listOf(RectF(5f, 5f, 50f, 20f)),
                                                    0,
                                                ),
                                            ),
                                        )
                                    16..31 -> {
                                        cancelChunk1Entered.countDown()
                                        releaseCancelChunk1.await(5, TimeUnit.SECONDS)
                                        put(
                                            20,
                                            listOf(
                                                PageMatchBounds(
                                                    listOf(RectF(15f, 15f, 70f, 30f)),
                                                    0,
                                                ),
                                            ),
                                        )
                                        cancelChunk1Finished.countDown()
                                    }
                                }
                        }
                    }
                },
            )

        try {
            compose.runOnIdle { controller.open() }
            tag("artifact_find_input").performTextInput("invoice")

            // Chunk 0 reports progressive count and active highlight while chunk 1 is in flight.
            compose.waitUntil(5_000) {
                compose.runOnIdle {
                    controller.status ==
                        PreviewFindStatus.Matches(activeIndex = 0, count = 1, searching = true)
                }
            }
            awaitActiveHighlight(pageNum = 2)
            assertTrue(invoiceChunk1Entered.await(5, TimeUnit.SECONDS))

            releaseInvoiceChunk1.countDown()
            compose.waitUntil(5_000) {
                compose.runOnIdle {
                    controller.status ==
                        PreviewFindStatus.Matches(activeIndex = 0, count = 2, searching = false)
                }
            }
            tag("artifact_find_next").performClick()
            compose.waitUntilExactlyOneExists(hasText("2 / 2"), 5_000)
            awaitActiveHighlight(pageNum = 45)

            // Start a second search, cancel mid-chunk via Close find, and confirm late hits drop.
            tag("artifact_find_input").performTextReplacement("cancelme")
            compose.waitUntil(5_000) {
                compose.runOnIdle {
                    controller.status ==
                        PreviewFindStatus.Matches(activeIndex = 0, count = 1, searching = true)
                }
            }
            awaitActiveHighlight(pageNum = 1)
            assertTrue(cancelChunk1Entered.await(5, TimeUnit.SECONDS))

            compose.onNodeWithContentDescription("Close find").performClick()
            releaseCancelChunk1.countDown()
            assertTrue(cancelChunk1Finished.await(5, TimeUnit.SECONDS))
            compose.waitUntil(5_000) { readAppliedHighlights().isEmpty() }
            compose.waitUntil(5_000) { compose.runOnIdle { lockStates.lastOrNull() == false } }
            compose.waitForIdle()

            assertEquals(PreviewFindStatus.Idle, compose.runOnIdle { controller.status })
            assertTrue(readAppliedHighlights().isEmpty())
            assertTrue(handle.searchedRanges.none { it.first == "cancelme" && it.second == 32..47 })
        } finally {
            releaseInvoiceChunk1.countDown()
            releaseCancelChunk1.countDown()
        }
    }

    @Test
    fun pdfSearchPreservesPartialResultsWhenLaterChunkThrows() {
        val controller =
            openPdf(
                    "partial-error.pdf",
                    pageCount = 32,
                    searchHandler = { query, pageRange ->
                        if (query == "budget" && pageRange == 16..31) {
                            throw IllegalStateException("PDF search failed")
                        }
                        SparseArray<List<PageMatchBounds>>().apply {
                            if (query == "budget" && pageRange == 0..15) {
                                put(
                                    0,
                                    listOf(PageMatchBounds(listOf(RectF(10f, 20f, 80f, 36f)), 0)),
                                )
                            }
                        }
                    },
                )
                .controller

        compose.runOnIdle { controller.open() }
        tag("artifact_find_input").performTextInput("budget")
        compose.waitUntil(5_000) {
            compose.runOnIdle {
                controller.status ==
                    PreviewFindStatus.Matches(activeIndex = 0, count = 1, searching = false)
            }
        }
        compose.waitUntilExactlyOneExists(hasText("1 / 1"), 5_000)
        awaitActiveHighlight(pageNum = 0)
    }

    @Test
    fun pdfSearchChunksSlicesPagesAndCollectsMatchesInPageOrder() {
        assertEquals(emptyList<IntRange>(), pdfSearchChunks(0))
        assertEquals(listOf(0..9), pdfSearchChunks(10, chunkSize = 16))
        assertEquals(listOf(0..15, 16..31, 32..39), pdfSearchChunks(40, chunkSize = 16))

        val sparse =
            SparseArray<List<PageMatchBounds>>().apply {
                put(2, listOf(PageMatchBounds(listOf(RectF(10f, 20f, 50f, 40f)), 0)))
                put(0, listOf(PageMatchBounds(listOf(RectF(1f, 2f, 3f, 4f)), 0)))
                put(1, listOf(PageMatchBounds(emptyList(), 0)))
            }
        val chunkPages = collectPdfSearchChunkPages(0..2, sparse)
        assertEquals(2, chunkPages.size)
        assertEquals(0, chunkPages[0].pageNum)
        assertEquals(2, chunkPages[1].pageNum)

        val results = PdfSearchResultsBuilder().appendPages(chunkPages)
        assertEquals(2, results.size)
        assertEquals(2, results.pageGroupCount)
        assertEquals(0, checkNotNull(results.matchAt(0)).pageNum)
        val second = checkNotNull(results.matchAt(1))
        assertEquals(2, second.pageNum)
        assertNull(results.matchAt(-1))
        assertNull(results.matchAt(2))
        val center = checkNotNull(pdfMatchCenterPoint(second))
        assertEquals(2, center.pageNum)
        assertEquals(30f, center.x, 0.01f)
        assertEquals(30f, center.y, 0.01f)
        assertNull(pdfMatchCenterPoint(PdfSearchMatch(0, emptyList())))
    }

    @Test
    fun buildScopedPdfHighlightsScopesToVisibleNeighborhoodAndActivePage() {
        val results =
            PdfSearchResultsBuilder()
                .appendPages(
                    listOf(
                        PdfPageSearchMatches(
                            0,
                            listOf(PdfSearchMatch(0, listOf(RectF(0f, 0f, 10f, 10f)))),
                        ),
                        PdfPageSearchMatches(
                            2,
                            listOf(PdfSearchMatch(2, listOf(RectF(10f, 10f, 20f, 20f)))),
                        ),
                        PdfPageSearchMatches(
                            10,
                            listOf(
                                PdfSearchMatch(
                                    10,
                                    listOf(
                                        RectF(30f, 30f, 40f, 40f),
                                        RectF(30f, 42f, 50f, 52f),
                                    ),
                                ),
                            ),
                        ),
                        PdfPageSearchMatches(
                            25,
                            listOf(PdfSearchMatch(25, listOf(RectF(50f, 50f, 60f, 60f)))),
                        ),
                    ),
                )
        // Visible pages 1..2 => neighborhood 0..4; active match is index 2 on page 10.
        val highlights =
            buildScopedPdfHighlights(
                results = results,
                activeIndex = 2,
                firstVisiblePage = 1,
                visiblePagesCount = 2,
                pageCount = 30,
            )
        // Page 0 (1 rect), page 2 (1 rect), page 10 active (2 rects); page 25 excluded.
        assertEquals(4, highlights.size)
        assertEquals(0, highlights[0].area.pageNum)
        assertEquals(PdfHighlightMatchColor, highlights[0].color)
        assertEquals(2, highlights[1].area.pageNum)
        assertEquals(PdfHighlightMatchColor, highlights[1].color)
        assertEquals(10, highlights[2].area.pageNum)
        assertEquals(PdfHighlightActiveColor, highlights[2].color)
        assertEquals(10, highlights[3].area.pageNum)
        assertEquals(PdfHighlightActiveColor, highlights[3].color)
    }

    @Test
    fun denseReportReplayAvoidsPrefixCopiesAndBoundsHighlightTraversalAcrossDocumentSizes() {
        val hitsPerPage = 40
        for (pageCount in listOf(16, 160, 800, 1_600)) {
            var matchReads = 0
            val builder = PdfSearchResultsBuilder()
            var firstChunkSnapshot: PdfSearchResults? = null
            var lastChunkSnapshot: PdfSearchResults? = null

            for (chunk in pdfSearchChunks(pageCount)) {
                val chunkPages =
                    chunk.map { page ->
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
                lastChunkSnapshot = snapshot
            }

            val finalResults = builder.snapshot()
            val expectedTotal = pageCount * hitsPerPage
            assertEquals(expectedTotal, finalResults.size)
            assertEquals(pageCount, finalResults.pageGroupCount)
            assertEquals(lastChunkSnapshot, finalResults)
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
            matchReads = 0
            val offscreenHighlights =
                buildScopedPdfHighlights(
                    results = finalResults,
                    activeIndex = 0,
                    firstVisiblePage = middlePage,
                    visiblePagesCount = 1,
                    pageCount = pageCount,
                )
            assertEquals(200, offscreenHighlights.size)
            assertEquals(200, matchReads)
            assertEquals(0, offscreenHighlights.first().area.pageNum)
            assertEquals(PdfHighlightActiveColor, offscreenHighlights.first().color)
            assertEquals(1, offscreenHighlights.count { it.color == PdfHighlightActiveColor })

            // Active hit inside visible neighborhood deduplicates and visits only 4 pages = 160.
            val middleHitIndex = middlePage * hitsPerPage + 5
            matchReads = 0
            val overlapHighlights =
                buildScopedPdfHighlights(
                    results = finalResults,
                    activeIndex = middleHitIndex,
                    firstVisiblePage = middlePage,
                    visiblePagesCount = 1,
                    pageCount = pageCount,
                )
            assertEquals(160, overlapHighlights.size)
            assertEquals(160, matchReads)
            assertEquals(1, overlapHighlights.count { it.color == PdfHighlightActiveColor })
            assertEquals(
                middlePage,
                overlapHighlights.first { it.color == PdfHighlightActiveColor }.area.pageNum,
            )

            // Ordered Next / Previous cycling resolves exact pages and bounds offscreen end hits.
            val nextIdx = cycleMatchIndex(0, expectedTotal, forward = true)
            val prevWrapIdx = cycleMatchIndex(0, expectedTotal, forward = false)
            assertEquals(0, checkNotNull(finalResults.matchAt(nextIdx)).pageNum)
            assertEquals(pageCount - 1, checkNotNull(finalResults.matchAt(prevWrapIdx)).pageNum)

            matchReads = 0
            val tailHighlights =
                buildScopedPdfHighlights(
                    results = finalResults,
                    activeIndex = prevWrapIdx,
                    firstVisiblePage = middlePage,
                    visiblePagesCount = 1,
                    pageCount = pageCount,
                )
            assertEquals(200, tailHighlights.size)
            assertEquals(200, matchReads)
            assertEquals(pageCount - 1, tailHighlights.last().area.pageNum)
            assertEquals(PdfHighlightActiveColor, tailHighlights.last().color)
        }
    }

    @Test
    fun buildScopedPdfHighlightsHandlesSparseOffscreenOverlappingMultiRectAndBoundaryCases() {
        var matchReads = 0
        fun tracked(page: Int, vararg rectCounts: Int): PdfPageSearchMatches {
            val matches =
                rectCounts.mapIndexed { idx, count ->
                    val rects =
                        List(count) { r ->
                            RectF(10f, idx * 40f + r * 12f, 80f, idx * 40f + r * 12f + 10f)
                        }
                    PdfSearchMatch(page, rects)
                }
            return PdfPageSearchMatches(page, CountingMatchList(matches) { matchReads += 1 })
        }

        val results =
            PdfSearchResultsBuilder()
                .appendPages(
                    listOf(
                        tracked(5, 1),
                        tracked(800, 1, 3),
                        tracked(1_595, 2),
                    ),
                )
        assertEquals(3, results.pageGroupCount)
        assertEquals(4, results.size)
        assertEquals(0, matchReads)

        // Active before visible neighborhood: page 5 active (1 rect), then page 800 (1 + 3 rects).
        val beforeVisible =
            buildScopedPdfHighlights(
                results = results,
                activeIndex = 0,
                firstVisiblePage = 800,
                visiblePagesCount = 1,
                pageCount = 1_600,
            )
        assertEquals(listOf(5, 800, 800, 800, 800), beforeVisible.map { it.area.pageNum })
        assertEquals(PdfHighlightActiveColor, beforeVisible[0].color)
        assertTrue(beforeVisible.drop(1).all { it.color == PdfHighlightMatchColor })
        assertEquals(3, matchReads)

        // Active after visible neighborhood: page 800 (4 rects), then page 1,595 active (2 rects).
        matchReads = 0
        val afterVisible =
            buildScopedPdfHighlights(
                results = results,
                activeIndex = 3,
                firstVisiblePage = 800,
                visiblePagesCount = 1,
                pageCount = 1_600,
            )
        assertEquals(listOf(800, 800, 800, 800, 1_595, 1_595), afterVisible.map { it.area.pageNum })
        assertTrue(afterVisible.take(4).all { it.color == PdfHighlightMatchColor })
        assertTrue(afterVisible.drop(4).all { it.color == PdfHighlightActiveColor })
        assertEquals(3, matchReads)

        // Active inside visible neighborhood: page 800 emitted once, all 3 rects of match 2 active.
        matchReads = 0
        val overlap =
            buildScopedPdfHighlights(
                results = results,
                activeIndex = 2,
                firstVisiblePage = 800,
                visiblePagesCount = 1,
                pageCount = 1_600,
            )
        assertEquals(listOf(800, 800, 800, 800), overlap.map { it.area.pageNum })
        assertEquals(PdfHighlightMatchColor, overlap[0].color)
        assertTrue(overlap.drop(1).all { it.color == PdfHighlightActiveColor })
        assertEquals(2, matchReads)

        // Empty visible neighborhood with offscreen active match visits only the active page.
        matchReads = 0
        val emptyNeighborhood =
            buildScopedPdfHighlights(
                results = results,
                activeIndex = 3,
                firstVisiblePage = 300,
                visiblePagesCount = 1,
                pageCount = 1_600,
            )
        assertEquals(listOf(1_595, 1_595), emptyNeighborhood.map { it.area.pageNum })
        assertTrue(emptyNeighborhood.all { it.color == PdfHighlightActiveColor })
        assertEquals(1, matchReads)

        // Out-of-range activeIndex and overflow-prone viewport bounds remain safe.
        val invalidActive =
            buildScopedPdfHighlights(
                results = results,
                activeIndex = 99,
                firstVisiblePage = 800,
                visiblePagesCount = 1,
                pageCount = 1_600,
            )
        assertEquals(4, invalidActive.size)
        assertTrue(invalidActive.all { it.color == PdfHighlightMatchColor })

        val overflowVisibleCount =
            buildScopedPdfHighlights(
                results = results,
                activeIndex = 0,
                firstVisiblePage = 0,
                visiblePagesCount = Int.MAX_VALUE,
                pageCount = 1_600,
            )
        assertEquals(
            listOf(5, 800, 800, 800, 800, 1_595, 1_595),
            overflowVisibleCount.map { it.area.pageNum },
        )

        val outOfRangeFirstVisible =
            buildScopedPdfHighlights(
                results = results,
                activeIndex = 0,
                firstVisiblePage = Int.MAX_VALUE,
                visiblePagesCount = 1,
                pageCount = 1_600,
            )
        assertEquals(listOf(5), outOfRangeFirstVisible.map { it.area.pageNum })
        assertEquals(PdfHighlightActiveColor, outOfRangeFirstVisible.single().color)
    }
}
