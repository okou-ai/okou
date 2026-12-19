package ai.okou.android.artifacts

import ai.okou.android.OkouTheme
import android.graphics.RectF
import android.net.Uri
import android.util.SparseArray
import android.view.View
import android.view.ViewGroup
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
import androidx.pdf.Highlight
import androidx.pdf.content.PageMatchBounds
import androidx.pdf.view.PdfView
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
internal class ArtifactPdfFindTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()

    private fun tempPdf(name: String): File =
        temporary.newFile(name).apply { writeText("%PDF-1.7") }

    private fun readAppliedHighlights(): List<Highlight> = compose.runOnIdle {
        val pdfView =
            checkNotNull(findPdfView(compose.activity.window.decorView)) {
                "Expected PdfView in hierarchy"
            }
        val pageManagerField =
            pdfView.javaClass.getDeclaredField("pageManager").apply { isAccessible = true }
        val pageManager = pageManagerField.get(pdfView) ?: return@runOnIdle emptyList()
        val highlightsField =
            pageManager.javaClass.getDeclaredField("highlights").apply { isAccessible = true }
        val byPage = highlightsField.get(pageManager) as? Map<*, *> ?: return@runOnIdle emptyList()
        byPage.values.filterIsInstance<List<*>>().flatten().filterIsInstance<Highlight>()
    }

    private fun findPdfView(view: View): PdfView? {
        if (view is PdfView) return view
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                val found = findPdfView(view.getChildAt(index))
                if (found != null) return found
            }
        }
        return null
    }

    @Test
    fun pdfWithoutSearchFeatureHidesFindCapability() {
        attachRobolectricDisplay(compose.activity)
        val file = tempPdf("unsupported.pdf")
        val handle = FakePdfDocumentHandle(Uri.fromFile(file), pageCount = 3)
        val opener = PdfDocumentOpener { _, _, _ -> handle.document }
        lateinit var controller: PreviewFindController
        compose.setContent {
            OkouTheme(dark = false) {
                CompositionLocalProvider(
                    LocalPdfDocumentOpener provides opener,
                    LocalPdfTextSearchSupported provides false,
                ) {
                    controller = rememberPreviewFindController(pageKey = "pdf-unsupported")
                    PdfViewerPage(
                        source = ViewerMediaSource.Local(LocalFileState.Ready(file)),
                        description = "Unsupported.pdf",
                        modifier = Modifier.fillMaxSize(),
                        active = true,
                        find = controller,
                    )
                }
            }
        }

        compose.waitUntilExactlyOneExists(hasTestTag("artifact_pdf_surface"), 5_000)
        assertFalse(controller.canFind)
    }

    @Test
    fun pdfSearchChunksPagesAppliesMultiplyHighlightsLocksPagingAndClearsOnClose() {
        attachRobolectricDisplay(compose.activity)
        val file = tempPdf("chunked.pdf")
        val handle =
            FakePdfDocumentHandle(
                uri = Uri.fromFile(file),
                pageCount = 20,
                searchHandler = { query, pageRange ->
                    val results = SparseArray<List<PageMatchBounds>>()
                    if (query.equals("budget", ignoreCase = true)) {
                        if (0 in pageRange) {
                            results.put(
                                0,
                                listOf(PageMatchBounds(listOf(RectF(10f, 20f, 80f, 36f)), 0)),
                            )
                        }
                        if (18 in pageRange) {
                            results.put(
                                18,
                                listOf(PageMatchBounds(listOf(RectF(20f, 40f, 90f, 56f)), 0)),
                            )
                        }
                    }
                    results
                },
            )
        val opener = PdfDocumentOpener { _, _, _ -> handle.document }
        val lockStates = mutableListOf<Boolean>()
        lateinit var controller: PreviewFindController
        compose.setContent {
            OkouTheme(dark = false) {
                CompositionLocalProvider(
                    LocalPdfDocumentOpener provides opener,
                    LocalPdfTextSearchSupported provides true,
                ) {
                    controller = rememberPreviewFindController(pageKey = "pdf-chunked")
                    Column(Modifier.fillMaxSize()) {
                        PreviewFindToolbarHost(
                            find = controller,
                            wide = false,
                            expanded = false,
                            wideDetailInset = false,
                        ) {
                            Spacer(Modifier.height(64.dp))
                        }
                        PdfViewerPage(
                            source = ViewerMediaSource.Local(LocalFileState.Ready(file)),
                            description = "Chunked.pdf",
                            modifier = Modifier.weight(1f).fillMaxSize(),
                            active = true,
                            onLockPagingChanged = { lockStates.add(it) },
                            find = controller,
                        )
                    }
                }
            }
        }

        compose.waitUntilExactlyOneExists(hasTestTag("artifact_pdf_surface"), 5_000)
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
        compose.waitUntil(5_000) { readAppliedHighlights().isNotEmpty() }
        val firstHighlights = readAppliedHighlights()
        assertTrue(
            firstHighlights.any { it.area.pageNum == 0 && it.color == PdfHighlightActiveColor },
        )

        // Navigate to second match on page 18 (outside initial viewport -> still highlighted).
        compose.onNodeWithTag("artifact_find_next").performClick()
        compose.waitUntilExactlyOneExists(hasText("2 / 2"), 5_000)
        compose.waitUntil(5_000) {
            readAppliedHighlights().any {
                it.area.pageNum == 18 && it.color == PdfHighlightActiveColor
            }
        }

        // Closing Find clears highlights and releases paging lock.
        compose.onNodeWithContentDescription("Close find").performClick()
        compose.waitUntil(5_000) { readAppliedHighlights().isEmpty() }
        compose.waitUntil(5_000) { compose.runOnIdle { lockStates.lastOrNull() == false } }
    }

    @Test
    fun pdfThemeToggleReappliesHighlightsWithoutClosingDocument() {
        attachRobolectricDisplay(compose.activity)
        val file = tempPdf("themed-find.pdf")
        val darkMode = mutableStateOf(false)
        val handle =
            FakePdfDocumentHandle(
                uri = Uri.fromFile(file),
                pageCount = 2,
                searchHandler = { query, pageRange ->
                    val results = SparseArray<List<PageMatchBounds>>()
                    if (query == "okou" && 0 in pageRange) {
                        results.put(0, listOf(PageMatchBounds(listOf(RectF(5f, 5f, 40f, 20f)), 0)))
                    }
                    results
                },
            )
        val opener = PdfDocumentOpener { _, _, _ -> handle.document }
        lateinit var controller: PreviewFindController
        compose.setContent {
            OkouTheme(dark = darkMode.value) {
                CompositionLocalProvider(
                    LocalPdfDocumentOpener provides opener,
                    LocalPdfTextSearchSupported provides true,
                ) {
                    controller = rememberPreviewFindController(pageKey = "pdf-theme")
                    Column(Modifier.fillMaxSize()) {
                        PreviewFindToolbarHost(
                            find = controller,
                            wide = false,
                            expanded = false,
                            wideDetailInset = false,
                        ) {}
                        PdfViewerPage(
                            source = ViewerMediaSource.Local(LocalFileState.Ready(file)),
                            description = "Themed.pdf",
                            modifier = Modifier.weight(1f).fillMaxSize(),
                            active = true,
                            find = controller,
                        )
                    }
                }
            }
        }

        compose.waitUntilExactlyOneExists(hasTestTag("artifact_pdf_surface"), 5_000)
        compose.runOnIdle { controller.open() }
        compose.onNodeWithTag("artifact_find_input").performTextInput("okou")
        compose.waitUntilExactlyOneExists(hasText("1 / 1"), 5_000)
        compose.waitUntil(5_000) {
            readAppliedHighlights().any { it.color == PdfHighlightActiveColor }
        }

        compose.runOnIdle { darkMode.value = true }
        compose.waitForIdle()
        assertFalse(handle.closed.get())
        compose.waitUntil(5_000) {
            readAppliedHighlights().any { it.color == PdfHighlightActiveColor }
        }
    }

    @Test
    fun pdfFindShowsZeroMatchesWhenNoHitsFound() {
        attachRobolectricDisplay(compose.activity)
        val file = tempPdf("empty-hits.pdf")
        val handle = FakePdfDocumentHandle(uri = Uri.fromFile(file), pageCount = 2)
        val opener = PdfDocumentOpener { _, _, _ -> handle.document }
        lateinit var controller: PreviewFindController
        compose.setContent {
            OkouTheme(dark = false) {
                CompositionLocalProvider(
                    LocalPdfDocumentOpener provides opener,
                    LocalPdfTextSearchSupported provides true,
                ) {
                    controller = rememberPreviewFindController(pageKey = "pdf-zero")
                    Column(Modifier.fillMaxSize()) {
                        PreviewFindToolbarHost(
                            find = controller,
                            wide = false,
                            expanded = false,
                            wideDetailInset = false,
                        ) {}
                        PdfViewerPage(
                            source = ViewerMediaSource.Local(LocalFileState.Ready(file)),
                            description = "Zero.pdf",
                            modifier = Modifier.weight(1f).fillMaxSize(),
                            active = true,
                            find = controller,
                        )
                    }
                }
            }
        }

        compose.waitUntilExactlyOneExists(hasTestTag("artifact_pdf_surface"), 5_000)
        compose.runOnIdle { controller.open() }
        compose.onNodeWithTag("artifact_find_input").performTextInput("missing")
        compose.waitUntilExactlyOneExists(hasText("0 / 0"), 5_000)
        compose.onNodeWithTag("artifact_find_bar").assertIsDisplayed()
        assertTrue(readAppliedHighlights().isEmpty())
    }

    @Test
    fun zeroPagePdfOpensAndDisposesWithoutCallingHighlights() {
        attachRobolectricDisplay(compose.activity)
        val file = tempPdf("empty-pages.pdf")
        val handle = FakePdfDocumentHandle(uri = Uri.fromFile(file), pageCount = 0)
        val opener = PdfDocumentOpener { _, _, _ -> handle.document }
        val mounted = mutableStateOf(true)
        lateinit var controller: PreviewFindController
        compose.setContent {
            OkouTheme(dark = false) {
                CompositionLocalProvider(
                    LocalPdfDocumentOpener provides opener,
                    LocalPdfTextSearchSupported provides true,
                ) {
                    controller = rememberPreviewFindController(pageKey = "pdf-zero-pages")
                    if (mounted.value) {
                        PdfViewerPage(
                            source = ViewerMediaSource.Local(LocalFileState.Ready(file)),
                            description = "EmptyPages.pdf",
                            modifier = Modifier.fillMaxSize(),
                            active = true,
                            find = controller,
                        )
                    }
                }
            }
        }

        compose.waitUntilExactlyOneExists(hasTestTag("artifact_pdf_surface"), 5_000)
        assertFalse(controller.canFind)
        compose.runOnIdle { mounted.value = false }
        compose.waitForIdle()
        assertTrue(handle.closed.get())
    }

    @Test
    fun changingPdfQueryReplacesStaleHighlightsWithNewMatch() {
        attachRobolectricDisplay(compose.activity)
        val file = tempPdf("query-switch.pdf")
        val handle =
            FakePdfDocumentHandle(
                uri = Uri.fromFile(file),
                pageCount = 12,
                searchHandler = { query, pageRange ->
                    val results = SparseArray<List<PageMatchBounds>>()
                    if (query == "alpha" && 0 in pageRange) {
                        results.put(
                            0,
                            listOf(PageMatchBounds(listOf(RectF(10f, 10f, 60f, 24f)), 0)),
                        )
                    }
                    if (query == "alphab" && 10 in pageRange) {
                        results.put(
                            10,
                            listOf(PageMatchBounds(listOf(RectF(20f, 30f, 80f, 46f)), 0)),
                        )
                    }
                    results
                },
            )
        val opener = PdfDocumentOpener { _, _, _ -> handle.document }
        lateinit var controller: PreviewFindController
        compose.setContent {
            OkouTheme(dark = false) {
                CompositionLocalProvider(
                    LocalPdfDocumentOpener provides opener,
                    LocalPdfTextSearchSupported provides true,
                ) {
                    controller = rememberPreviewFindController(pageKey = "pdf-query-switch")
                    Column(Modifier.fillMaxSize()) {
                        PreviewFindToolbarHost(
                            find = controller,
                            wide = false,
                            expanded = false,
                            wideDetailInset = false,
                        ) {}
                        PdfViewerPage(
                            source = ViewerMediaSource.Local(LocalFileState.Ready(file)),
                            description = "Switch.pdf",
                            modifier = Modifier.weight(1f).fillMaxSize(),
                            active = true,
                            find = controller,
                        )
                    }
                }
            }
        }

        compose.waitUntilExactlyOneExists(hasTestTag("artifact_pdf_surface"), 5_000)
        compose.runOnIdle { controller.open() }
        compose.onNodeWithTag("artifact_find_input").performTextInput("alpha")
        compose.waitUntil(5_000) {
            readAppliedHighlights().any {
                it.area.pageNum == 0 && it.color == PdfHighlightActiveColor
            }
        }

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
        attachRobolectricDisplay(compose.activity)
        val file = tempPdf("query-zero-restore.pdf")
        val handle =
            FakePdfDocumentHandle(
                uri = Uri.fromFile(file),
                pageCount = 12,
                searchHandler = { query, pageRange ->
                    val results = SparseArray<List<PageMatchBounds>>()
                    if (query == "alpha" && 10 in pageRange) {
                        results.put(
                            10,
                            listOf(PageMatchBounds(listOf(RectF(20f, 30f, 80f, 46f)), 0)),
                        )
                    }
                    results
                },
            )
        val opener = PdfDocumentOpener { _, _, _ -> handle.document }
        lateinit var controller: PreviewFindController
        compose.setContent {
            OkouTheme(dark = false) {
                CompositionLocalProvider(
                    LocalPdfDocumentOpener provides opener,
                    LocalPdfTextSearchSupported provides true,
                ) {
                    controller = rememberPreviewFindController(pageKey = "pdf-zero-restore")
                    Column(Modifier.fillMaxSize()) {
                        PreviewFindToolbarHost(
                            find = controller,
                            wide = false,
                            expanded = false,
                            wideDetailInset = false,
                        ) {}
                        PdfViewerPage(
                            source = ViewerMediaSource.Local(LocalFileState.Ready(file)),
                            description = "Restore.pdf",
                            modifier = Modifier.weight(1f).fillMaxSize(),
                            active = true,
                            find = controller,
                        )
                    }
                }
            }
        }

        compose.waitUntilExactlyOneExists(hasTestTag("artifact_pdf_surface"), 5_000)
        compose.runOnIdle { controller.open() }
        compose.onNodeWithTag("artifact_find_input").performTextInput("alpha")
        compose.waitUntilExactlyOneExists(hasText("1 / 1"), 5_000)
        compose.waitUntil(5_000) {
            readAppliedHighlights().any {
                it.area.pageNum == 10 && it.color == PdfHighlightActiveColor
            }
        }

        compose.onNodeWithTag("artifact_find_input").performTextInput("x")
        compose.waitUntilExactlyOneExists(hasText("0 / 0"), 5_000)
        compose.waitUntil(5_000) { readAppliedHighlights().isEmpty() }

        compose.onNodeWithTag("artifact_find_input").performTextReplacement("alpha")
        compose.waitUntilExactlyOneExists(hasText("1 / 1"), 5_000)
        compose.waitUntil(5_000) {
            readAppliedHighlights().any {
                it.area.pageNum == 10 && it.color == PdfHighlightActiveColor
            }
        }
    }
}
