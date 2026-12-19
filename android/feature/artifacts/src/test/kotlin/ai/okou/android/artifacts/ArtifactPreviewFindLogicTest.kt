package ai.okou.android.artifacts

import android.graphics.RectF
import android.util.SparseArray
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.pdf.content.PageMatchBounds
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.startCoroutine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ArtifactPreviewFindLogicTest {
    @Test
    fun findTextMatchesFindsCaseInsensitiveNonOverlappingMatchesAndHandlesBlankQueries() {
        assertEquals(TextFindMatches(emptyList(), false), findTextMatches("hello world", ""))
        assertEquals(TextFindMatches(emptyList(), false), findTextMatches("hello world", "   "))
        assertEquals(TextFindMatches(emptyList(), false), findTextMatches("", "hello"))

        val found = findTextMatches("Abc aBc aaaa ABC", "abc")
        assertEquals(listOf(0..2, 4..6, 13..15), found.ranges)
        assertFalse(found.hasMore)

        val nonOverlapping = findTextMatches("aaaa", "aa")
        assertEquals(listOf(0..1, 2..3), nonOverlapping.ranges)
        assertFalse(nonOverlapping.hasMore)
    }

    @Test
    fun findTextMatchesCapsAtLimitAndReportsHasMore() {
        val text = "hit ".repeat(1_050)
        val capped = findTextMatches(text, "hit", maxMatches = MAX_PREVIEW_TEXT_MATCHES)
        assertEquals(MAX_PREVIEW_TEXT_MATCHES, capped.ranges.size)
        assertTrue(capped.hasMore)

        val exactText = "hit ".repeat(MAX_PREVIEW_TEXT_MATCHES)
        val exact = findTextMatches(exactText, "hit", maxMatches = MAX_PREVIEW_TEXT_MATCHES)
        assertEquals(MAX_PREVIEW_TEXT_MATCHES, exact.ranges.size)
        assertFalse(exact.hasMore)
    }

    @Test
    fun findTextMatchesSuspendRespectsCancellation() = runTest {
        val large = "token ".repeat(2_000)
        val completed = findTextMatchesSuspend(large, "token", maxMatches = 100)
        assertEquals(100, completed.ranges.size)
        assertTrue(completed.hasMore)

        val cancelledContext = Job().apply { cancel() }
        val outcome =
            suspendCancellableCoroutine<Result<TextFindMatches>> { cont ->
                val invoke: suspend () -> TextFindMatches = {
                    findTextMatchesSuspend(large, "token")
                }
                invoke.startCoroutine(
                    object : Continuation<TextFindMatches> {
                        override val context: CoroutineContext = cancelledContext

                        override fun resumeWith(result: Result<TextFindMatches>) {
                            cont.resume(result)
                        }
                    },
                )
            }
        assertTrue(outcome.exceptionOrNull() is CancellationException)
    }

    @Test
    fun cycleMatchIndexWrapsForwardAndBackward() {
        assertEquals(0, cycleMatchIndex(0, 0, forward = true))
        assertEquals(1, cycleMatchIndex(0, 3, forward = true))
        assertEquals(2, cycleMatchIndex(1, 3, forward = true))
        assertEquals(0, cycleMatchIndex(2, 3, forward = true))
        assertEquals(2, cycleMatchIndex(0, 3, forward = false))
        assertEquals(1, cycleMatchIndex(2, 3, forward = false))
        assertEquals(0, cycleMatchIndex(1, 3, forward = false))
        assertEquals(0, cycleMatchIndex(99, 1, forward = true))
    }

    @Test
    fun applyTextFindHighlightsOverridesSyntaxForegroundAndBackground() {
        val syntaxColor = Color(0xFF123456)
        val base = buildAnnotatedString {
            append("val token = token")
            addStyle(SpanStyle(color = syntaxColor), 0, 17)
        }
        val matchBg = Color(0xFFE0E0E0)
        val matchFg = Color(0xFF111111)
        val activeBg = Color(0xFF0055AA)
        val activeFg = Color(0xFFFFFFFF)
        val highlighted =
            applyTextFindHighlights(
                base = base,
                matches = listOf(4..8, 12..16),
                activeIndex = 1,
                matchBackground = matchBg,
                matchForeground = matchFg,
                activeBackground = activeBg,
                activeForeground = activeFg,
            )

        assertEquals(base.text, highlighted.text)
        assertEquals(3, highlighted.spanStyles.size)
        assertEquals(SpanStyle(color = syntaxColor), highlighted.spanStyles[0].item)
        assertEquals(
            SpanStyle(background = matchBg, color = matchFg),
            highlighted.spanStyles[1].item,
        )
        assertEquals(4, highlighted.spanStyles[1].start)
        assertEquals(9, highlighted.spanStyles[1].end)
        assertEquals(
            SpanStyle(background = activeBg, color = activeFg),
            highlighted.spanStyles[2].item,
        )
        assertEquals(12, highlighted.spanStyles[2].start)
        assertEquals(17, highlighted.spanStyles[2].end)
    }

    @Test
    fun highlightInlineMatchesAppliesSemiBoldAndContainerRoles() {
        val bg = Color(0xFFDDDDDD)
        val fg = Color(0xFF222222)
        val plain = highlightInlineMatches("auth/TokenService.kt", "", bg, fg)
        assertEquals(AnnotatedString("auth/TokenService.kt"), plain)

        val emphasized = highlightInlineMatches("auth/TokenService.kt", "token", bg, fg)
        assertEquals(1, emphasized.spanStyles.size)
        val span = emphasized.spanStyles.single()
        assertEquals(5, span.start)
        assertEquals(10, span.end)
        assertEquals(bg, span.item.background)
        assertEquals(fg, span.item.color)
        assertEquals(FontWeight.SemiBold, span.item.fontWeight)
    }

    @Test
    fun filterTableDataRowsPreservesHeaderAndMatchesAcrossAllCells() {
        val rows =
            listOf(
                listOf("ID", "Owner", "Status"),
                listOf("1", "Ada", "Active"),
                listOf("2", "Bob", "Draft"),
                listOf("3", "Cara", "active-beta"),
            )
        assertEquals(rows.drop(1), filterTableDataRows(rows, ""))
        assertEquals(
            listOf(listOf("1", "Ada", "Active"), listOf("3", "Cara", "active-beta")),
            filterTableDataRows(rows, "ACTIVE"),
        )
        assertEquals(listOf(listOf("2", "Bob", "Draft")), filterTableDataRows(rows, "bob"))
        assertTrue(filterTableDataRows(rows, "missing").isEmpty())
        assertTrue(filterTableDataRows(listOf(listOf("OnlyHeader")), "only").isEmpty())
    }

    @Test
    fun filterZipArchiveGroupsMatchesFilenameOrPathAndDropsEmptyDirectories() {
        val rootEntry = zipEntry(0, "README.md", "", "README.md")
        val authEntry = zipEntry(1, "src/auth/Login.kt", "src/auth", "Login.kt")
        val uiEntry = zipEntry(2, "src/ui/Theme.kt", "src/ui", "Theme.kt")
        val groups =
            listOf(
                ZipDirectoryGroup("", listOf(rootEntry)),
                ZipDirectoryGroup("src/auth", listOf(authEntry)),
                ZipDirectoryGroup("src/ui", listOf(uiEntry)),
            )

        assertEquals(groups, filterZipArchiveGroups(groups, ""))
        val byDir = filterZipArchiveGroups(groups, "AUTH")
        assertEquals(1, byDir.size)
        assertEquals("src/auth", byDir.single().directoryPath)
        assertEquals(listOf(authEntry), byDir.single().entries)

        val byName = filterZipArchiveGroups(groups, "theme")
        assertEquals(listOf(ZipDirectoryGroup("src/ui", listOf(uiEntry))), byName)

        assertTrue(filterZipArchiveGroups(groups, "nope").isEmpty())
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

    @Test
    fun supportsPdfTextSearchMatchesPlatformRendererCapabilities() {
        assertFalse(supportsPdfTextSearch(sdkInt = 28) { 0 })
        assertFalse(supportsPdfTextSearch(sdkInt = 29) { 15 })
        assertFalse(supportsPdfTextSearch(sdkInt = 30) { 12 })
        assertTrue(supportsPdfTextSearch(sdkInt = 30) { 13 })
        assertTrue(supportsPdfTextSearch(sdkInt = 34) { 14 })
        assertTrue(supportsPdfTextSearch(sdkInt = 35) { 0 })
    }

    @Test
    fun commitQueryKeepsActiveMatchIndexUntilDebounceAppliesOrClears() {
        val controller = PreviewFindController()
        controller.bind(owner = Any(), findMode = PreviewFindMode.NavigateMatches)
        controller.open()
        controller.commitQuery("alpha")
        controller.applyDebouncedQuery("alpha")
        controller.updateStatus(PreviewFindStatus.Matches(activeIndex = 0, count = 5))
        repeat(3) { controller.navigateMatch(forward = true) }
        assertEquals(3, controller.activeMatchIndex)
        assertEquals(PreviewFindStatus.Matches(activeIndex = 3, count = 5), controller.status)

        // Pending edit before debounce fires must not jump activeMatchIndex or desync status.
        controller.commitQuery("alphab")
        assertEquals(3, controller.activeMatchIndex)
        assertEquals(PreviewFindStatus.Matches(activeIndex = 3, count = 5), controller.status)

        // Reverting within the debounce window keeps activeMatchIndex and status synchronized.
        controller.commitQuery("alpha")
        controller.applyDebouncedQuery("alpha")
        assertEquals(3, controller.activeMatchIndex)
        assertEquals(PreviewFindStatus.Matches(activeIndex = 3, count = 5), controller.status)

        // Applying a new debounced query resets activeMatchIndex to 0.
        controller.commitQuery("alphab")
        controller.applyDebouncedQuery("alphab")
        assertEquals(0, controller.activeMatchIndex)

        // Immediate clear resets debouncedQuery, activeMatchIndex, and status together.
        controller.updateStatus(PreviewFindStatus.Matches(activeIndex = 0, count = 3))
        controller.navigateMatch(forward = true)
        assertEquals(1, controller.activeMatchIndex)
        controller.commitQuery("")
        assertEquals("", controller.debouncedQuery)
        assertEquals(0, controller.activeMatchIndex)
        assertEquals(PreviewFindStatus.Idle, controller.status)
    }

    @Test
    fun updateStatusKeepsActiveMatchIndexSynchronizedWhenMatchCountShrinks() {
        val controller = PreviewFindController()
        controller.bind(owner = Any(), findMode = PreviewFindMode.NavigateMatches)
        controller.open()
        controller.updateStatus(PreviewFindStatus.Matches(activeIndex = 0, count = 6))
        repeat(4) { controller.navigateMatch(forward = true) }
        assertEquals(4, controller.activeMatchIndex)

        controller.updateStatus(PreviewFindStatus.Matches(activeIndex = 2, count = 3))
        assertEquals(2, controller.activeMatchIndex)
        assertEquals(PreviewFindStatus.Matches(activeIndex = 2, count = 3), controller.status)

        controller.updateStatus(PreviewFindStatus.Matches(activeIndex = 9, count = 2))
        assertEquals(1, controller.activeMatchIndex)
        assertEquals(PreviewFindStatus.Matches(activeIndex = 1, count = 2), controller.status)

        controller.updateStatus(PreviewFindStatus.Matches(activeIndex = 1, count = 0))
        assertEquals(0, controller.activeMatchIndex)
        assertEquals(PreviewFindStatus.Matches(activeIndex = 0, count = 0), controller.status)
    }

    @Test
    fun flushDebounceCommitsLatestTextFieldStateAndResetsOnClear() {
        val controller = PreviewFindController()
        controller.bind(owner = Any(), findMode = PreviewFindMode.NavigateMatches)
        controller.open()
        controller.queryInput.state.setTextAndPlaceCursorAtEnd("alpha")
        assertTrue(controller.flushDebounce())
        assertEquals("alpha", controller.committedQuery)
        assertEquals("alpha", controller.debouncedQuery)
        assertFalse(controller.flushDebounce())

        // Simulate same-frame TextFieldState edit before ObserveCommittedSearchInput runs.
        controller.queryInput.state.setTextAndPlaceCursorAtEnd("beta")
        assertTrue(controller.flushDebounce())
        assertEquals("beta", controller.committedQuery)
        assertEquals("beta", controller.debouncedQuery)
        assertEquals(0, controller.activeMatchIndex)

        controller.queryInput.state.setTextAndPlaceCursorAtEnd("")
        assertTrue(controller.flushDebounce())
        assertEquals("", controller.committedQuery)
        assertEquals("", controller.debouncedQuery)
        assertEquals(PreviewFindStatus.Idle, controller.status)
    }

    private fun zipEntry(
        index: Int,
        normalizedPath: String,
        directoryPath: String,
        filename: String,
    ) =
        ZipArchiveEntry(
            index = index,
            zipEntryName = normalizedPath,
            normalizedPath = normalizedPath,
            directoryPath = directoryPath,
            filename = filename,
            uncompressedSize = 128L,
            compressedSize = 64L,
            isEncrypted = false,
            compressionMethod = 8,
            kind = ZipEntryKind.Document,
            mimeType = "text/plain",
        )
}
