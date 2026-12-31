package ai.okou.android.artifacts

import ai.okou.android.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.text.*
import kotlin.coroutines.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class ArtifactMarkdownFindLogicTest {
    @Test
    fun findTextMatchesFindsCaseInsensitiveNonOverlappingMatchesAndHandlesBlankQueries() {
        assertEquals(TextFindMatches(emptyList(), false), findTextMatches("hello world", "   "))
        assertEquals(TextFindMatches(emptyList(), false), findTextMatches("", "hello"))

        val found = findTextMatches("Abc aBc aaaa ABC", "abc")
        assertEquals(listOf(0..2, 4..6, 13..15), found.ranges)

        val nonOverlapping = findTextMatches("aaaa", "aa")
        assertEquals(listOf(0..1, 2..3), nonOverlapping.ranges)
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
    fun supportsPdfTextSearchMatchesPlatformRendererCapabilities() {
        assertFalse(supportsPdfTextSearch(sdkInt = 29) { 15 })
        assertFalse(supportsPdfTextSearch(sdkInt = 30) { 12 })
        assertTrue(supportsPdfTextSearch(sdkInt = 30) { 13 })
        assertTrue(supportsPdfTextSearch(sdkInt = 35) { 0 })
    }
}
