package ai.okou.android.artifacts

import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouTheme
import android.graphics.RectF
import android.net.Uri
import android.util.SparseArray
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.pdf.Highlight
import androidx.pdf.PdfRect
import androidx.pdf.content.PageMatchBounds
import androidx.pdf.selection.ContextMenuComponent
import androidx.pdf.selection.PdfSelectionMenuKeys
import androidx.pdf.selection.Selection
import androidx.pdf.selection.SelectionMenuComponent
import androidx.pdf.selection.SelectionMenuSession
import androidx.pdf.selection.model.GoToLinkSelection
import androidx.pdf.selection.model.HyperLinkSelection
import androidx.pdf.selection.model.TextSelection
import androidx.pdf.view.PdfView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    application = ArtifactsTestApplication::class,
    qualifiers = "en-rUS-w412dp-h892dp-xxhdpi",
)
internal class ArtifactPdfFindAndSelectionQuoteTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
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

    private fun awaitActiveHighlight(pageNum: Int? = null) {
        compose.waitUntil(5_000) {
            readAppliedHighlights().any {
                (pageNum == null || it.area.pageNum == pageNum) &&
                    it.color == PdfHighlightActiveColor
            }
        }
    }

    private fun searchMatches(
        vararg entries: Triple<String, Int, RectF>,
        ignoreCase: Boolean = false,
    ): (String, IntRange) -> SparseArray<List<PageMatchBounds>> = { query, pageRange ->
        SparseArray<List<PageMatchBounds>>().apply {
            for ((expectedQuery, page, rect) in entries) {
                if (query.equals(expectedQuery, ignoreCase = ignoreCase) && page in pageRange) {
                    put(page, listOf(PageMatchBounds(listOf(rect), 0)))
                }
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

    private fun openPdfForFind(
        fileName: String,
        pageKey: String,
        description: String,
        pageCount: Int = 2,
        searchSupported: Boolean = true,
        withToolbar: Boolean = true,
        toolbarSpacer: Boolean = false,
        dark: () -> Boolean = { false },
        mounted: () -> Boolean = { true },
        onLockPaging: (Boolean) -> Unit = {},
        searchHandler: (String, IntRange) -> SparseArray<List<PageMatchBounds>> = { _, _ ->
            SparseArray()
        },
    ): Pair<PreviewFindController, FakePdfDocumentHandle> {
        attachRobolectricDisplay(compose.activity)
        val file = temporary.tempPdf(fileName)
        val handle = FakePdfDocumentHandle(Uri.fromFile(file), pageCount, searchHandler)
        val opener = PdfDocumentOpener { _, _, _ -> handle.document }
        lateinit var controller: PreviewFindController
        compose.setContent {
            OkouTheme(dark = dark()) {
                CompositionLocalProvider(
                    LocalPdfDocumentOpener provides opener,
                    LocalPdfTextSearchSupported provides searchSupported,
                ) {
                    controller = rememberPreviewFindController(pageKey = pageKey)
                    if (withToolbar) {
                        Column(Modifier.fillMaxSize()) {
                            PreviewFindToolbarHost(
                                find = controller,
                                wide = false,
                                expanded = false,
                                wideDetailInset = false,
                            ) {
                                if (toolbarSpacer) Spacer(Modifier.height(64.dp))
                            }
                            if (mounted()) {
                                PdfViewerPage(
                                    source = ViewerMediaSource.Local(LocalFileState.Ready(file)),
                                    description = description,
                                    modifier = Modifier.weight(1f).fillMaxSize(),
                                    active = true,
                                    onLockPagingChanged = onLockPaging,
                                    find = controller,
                                )
                            }
                        }
                    } else if (mounted()) {
                        PdfViewerPage(
                            source = ViewerMediaSource.Local(LocalFileState.Ready(file)),
                            description = description,
                            modifier = Modifier.fillMaxSize(),
                            active = true,
                            onLockPagingChanged = onLockPaging,
                            find = controller,
                        )
                    }
                }
            }
        }
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_pdf_surface"), 5_000)
        return compose.runOnIdle { controller } to handle
    }

    private fun openReadyPdf(
        name: String,
        selectionQuote: () -> PdfSelectionQuoteAction?,
        onLockPaging: (Boolean) -> Unit = {},
    ): Pair<PdfView, FakePdfDocumentHandle> {
        val file = temporary.tempPdf(name)
        val handle = FakePdfDocumentHandle(Uri.fromFile(file), pageCount = 2)
        attachRobolectricDisplay(compose.activity)
        compose.setContent {
            CompositionLocalProvider(
                LocalDestinationInteractive provides true,
                LocalPdfDocumentOpener provides PdfDocumentOpener { _, _, _ -> handle.document },
            ) {
                OkouTheme {
                    PdfViewerPage(
                        source = ViewerMediaSource.Local(LocalFileState.Ready(file)),
                        description = name,
                        modifier = Modifier.fillMaxSize(),
                        active = true,
                        onLockPagingChanged = onLockPaging,
                        selectionQuote = selectionQuote(),
                    )
                }
            }
        }
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_pdf_surface"), 5_000)
        return compose.requirePdfView() to handle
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
        val (controller, _) =
            openPdfForFind(
                fileName = "unsupported.pdf",
                pageKey = "pdf-unsupported",
                description = "Unsupported.pdf",
                pageCount = 3,
                searchSupported = false,
                withToolbar = false,
            )
        assertFalse(controller.canFind)
    }

    @Test
    fun pdfSearchChunksPagesAppliesMultiplyHighlightsLocksPagingAndClearsOnClose() {
        val lockStates = mutableListOf<Boolean>()
        val (controller, handle) =
            openPdfForFind(
                fileName = "chunked.pdf",
                pageKey = "pdf-chunked",
                description = "Chunked.pdf",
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
        compose.onNodeWithTag("artifact_find_input").performTextInput("budget")
        compose.waitUntilExactlyOneExists(hasText("1 / 2"), 5_000)

        assertEquals(
            listOf("budget" to (0..15), "budget" to (16..19)),
            handle.searchedRanges.toList(),
        )
        awaitActiveHighlight(pageNum = 0)

        // Navigate to second match on page 18 (outside initial viewport -> still highlighted).
        compose.onNodeWithTag("artifact_find_next").performClick()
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
            openPdfForFind(
                fileName = "themed-find.pdf",
                pageKey = "pdf-theme",
                description = "Themed.pdf",
                dark = { darkMode.value },
                searchHandler = searchMatches(Triple("okou", 0, RectF(5f, 5f, 40f, 20f))),
            )

        compose.runOnIdle { controller.open() }
        compose.onNodeWithTag("artifact_find_input").performTextInput("okou")
        compose.waitUntilExactlyOneExists(hasText("1 / 1"), 5_000)
        awaitActiveHighlight()

        compose.runOnIdle { darkMode.value = true }
        compose.waitForIdle()
        assertFalse(handle.closed.get())
        awaitActiveHighlight()
    }

    @Test
    fun pdfFindShowsZeroMatchesWhenNoHitsFound() {
        val (controller, _) =
            openPdfForFind(
                fileName = "empty-hits.pdf",
                pageKey = "pdf-zero",
                description = "Zero.pdf",
            )

        compose.runOnIdle { controller.open() }
        compose.onNodeWithTag("artifact_find_input").performTextInput("missing")
        compose.waitUntilExactlyOneExists(hasText("0 / 0"), 5_000)
        compose.onNodeWithTag("artifact_find_bar").assertIsDisplayed()
        assertTrue(readAppliedHighlights().isEmpty())
    }

    @Test
    fun zeroPagePdfOpensAndDisposesWithoutCallingHighlights() {
        val mounted = mutableStateOf(true)
        val (controller, handle) =
            openPdfForFind(
                fileName = "empty-pages.pdf",
                pageKey = "pdf-zero-pages",
                description = "EmptyPages.pdf",
                pageCount = 0,
                withToolbar = false,
                mounted = { mounted.value },
            )

        assertFalse(controller.canFind)
        compose.runOnIdle { mounted.value = false }
        compose.waitForIdle()
        assertTrue(handle.closed.get())
    }

    @Test
    fun changingPdfQueryReplacesStaleHighlightsWithNewMatch() {
        val (controller, _) =
            openPdfForFind(
                fileName = "query-switch.pdf",
                pageKey = "pdf-query-switch",
                description = "Switch.pdf",
                pageCount = 12,
                searchHandler =
                    searchMatches(
                        Triple("alpha", 0, RectF(10f, 10f, 60f, 24f)),
                        Triple("alphab", 10, RectF(20f, 30f, 80f, 46f)),
                    ),
            )

        compose.runOnIdle { controller.open() }
        compose.onNodeWithTag("artifact_find_input").performTextInput("alpha")
        awaitActiveHighlight(pageNum = 0)

        // Append directly (non-blank -> non-blank query transition) without clearing first.
        compose.onNodeWithTag("artifact_find_input").performTextInput("b")
        compose.waitUntil(5_000) {
            val applied = readAppliedHighlights()
            applied.none { it.area.pageNum == 0 } &&
                applied.any { it.area.pageNum == 10 && it.color == PdfHighlightActiveColor }
        }
    }

    @Test
    fun pdfQueryTransitionThroughZeroMatchesReappliesHighlightsWhenRestored() {
        val (controller, _) =
            openPdfForFind(
                fileName = "query-zero-restore.pdf",
                pageKey = "pdf-zero-restore",
                description = "Restore.pdf",
                pageCount = 12,
                searchHandler = searchMatches(Triple("alpha", 10, RectF(20f, 30f, 80f, 46f))),
            )

        compose.runOnIdle { controller.open() }
        compose.onNodeWithTag("artifact_find_input").performTextInput("alpha")
        compose.waitUntilExactlyOneExists(hasText("1 / 1"), 5_000)
        awaitActiveHighlight(pageNum = 10)

        compose.onNodeWithTag("artifact_find_input").performTextInput("x")
        compose.waitUntilExactlyOneExists(hasText("0 / 0"), 5_000)
        compose.waitUntil(5_000) { readAppliedHighlights().isEmpty() }

        compose.onNodeWithTag("artifact_find_input").performTextReplacement("alpha")
        compose.waitUntilExactlyOneExists(hasText("1 / 1"), 5_000)
        awaitActiveHighlight(pageNum = 10)
    }

    @Test
    fun textAndLinkSelectionsAppendQuoteItemAndCloseSessionOnClick() {
        val quoted = mutableListOf<String>()
        val lockStates = mutableListOf<Boolean>()
        val action = quoteAction(quoted)
        val (pdfView, _) =
            openReadyPdf("report.pdf", selectionQuote = { action }) { lockStates += it }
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

        dispatchSelection(
            pdfView,
            HyperLinkSelection("https://okou.ai/docs".toUri(), "Architecture Guide", bounds),
        )
        clickQuoteItem(checkNotNull(quoteItem(prepareMenu(pdfView))))

        dispatchSelection(
            pdfView,
            GoToLinkSelection(
                GoToLinkSelection.Destination(1, 0f, 0f, 1f),
                "Appendix B",
                bounds,
            ),
        )
        clickQuoteItem(checkNotNull(quoteItem(prepareMenu(pdfView))))

        assertEquals(
            listOf("Quarterly margin rose 14%.", "Architecture Guide", "Appendix B"),
            quoted,
        )
    }

    @Test
    fun whitespaceAndNonTextSelectionsOmitQuoteItem() {
        val action =
            quoteAction(
                mutableListOf(),
                canQuote = { text ->
                    text.any { !it.isWhitespace() && it != '\u00A0' && it != '\uFEFF' }
                },
            )
        val (pdfView, _) = openReadyPdf("blank.pdf", selectionQuote = { action })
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
        val (initialPdfView, handle) =
            openReadyPdf("dynamic.pdf", selectionQuote = { actionState.value })
        val bounds = listOf(PdfRect(0, 10f, 10f, 120f, 24f))

        dispatchSelection(initialPdfView, TextSelection("Live selection", bounds))
        assertNull(quoteItem(prepareMenu(initialPdfView)))

        // Transition null -> non-null without recreating PdfView (guards androidx.pdf factory
        // freeze)
        compose.runOnIdle { actionState.value = quoteAction(quoted) }
        compose.waitForIdle()
        assertSame(initialPdfView, compose.requirePdfView())
        assertFalse(handle.closed.get())

        val enabledItem = checkNotNull(quoteItem(prepareMenu(initialPdfView)))
        clickQuoteItem(enabledItem)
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
    }

    @Test
    fun rejectedQuoteStillClosesMenuSessionCleanly() {
        val attempts = mutableListOf<String>()
        val action = quoteAction(attempts, accepted = false)
        val (pdfView, _) = openReadyPdf("reject.pdf", selectionQuote = { action })
        val bounds = listOf(PdfRect(0, 10f, 10f, 120f, 24f))

        dispatchSelection(pdfView, TextSelection("Rejected text", bounds))
        clickQuoteItem(checkNotNull(quoteItem(prepareMenu(pdfView))))
        assertEquals(listOf("Rejected text"), attempts)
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
        val matches = collectPdfSearchChunkMatches(0..2, sparse)
        assertEquals(2, matches.size)
        assertEquals(0, matches[0].pageNum)
        assertEquals(2, matches[1].pageNum)
        val center = checkNotNull(pdfMatchCenterPoint(matches[1]))
        assertEquals(2, center.pageNum)
        assertEquals(30f, center.x, 0.01f)
        assertEquals(30f, center.y, 0.01f)
        assertNull(pdfMatchCenterPoint(PdfSearchMatch(0, emptyList())))
    }

    @Test
    fun buildScopedPdfHighlightsScopesToVisibleNeighborhoodAndActivePage() {
        val matches =
            listOf(
                PdfSearchMatch(0, listOf(RectF(0f, 0f, 10f, 10f))),
                PdfSearchMatch(2, listOf(RectF(10f, 10f, 20f, 20f))),
                PdfSearchMatch(10, listOf(RectF(30f, 30f, 40f, 40f), RectF(30f, 42f, 50f, 52f))),
                PdfSearchMatch(25, listOf(RectF(50f, 50f, 60f, 60f))),
            )
        // Visible pages 1..2 => neighborhood 0..3; active match is index 2 on page 10.
        val highlights =
            buildScopedPdfHighlights(
                matches = matches,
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
}
