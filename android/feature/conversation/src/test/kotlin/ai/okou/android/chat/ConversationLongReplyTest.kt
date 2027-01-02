package ai.okou.android.chat

import ai.okou.android.*
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.junit.Assert.*
import org.junit.Test

internal abstract class LongReplyFixture : ContentComposeFixture() {
    protected var inputMode by mutableStateOf(InputMode.Touch)
    private val input = testInputModeManager({ inputMode })

    @Composable
    protected fun Timeline(
        entry: ConversationMessage,
        position: LazyListState,
        highlight: ConversationFindHighlight? = null,
        links: ConversationLinkActions? = null,
        olderRowHeight: Dp = 16.dp,
        bottomPadding: Dp = 0.dp,
    ) {
        CompositionLocalProvider(LocalInputModeManager provides input) {
            BoxWithConstraints(Modifier.width(320.dp).height(280.dp)) {
                val height = constraints.maxHeight
                val scrollAhead = remember(height) { MarkdownScrollAhead(height) }
                LazyColumn(
                    Modifier.nestedScroll(scrollAhead),
                    state = position,
                    reverseLayout = true,
                    contentPadding = PaddingValues(bottom = bottomPadding),
                ) {
                    item { Spacer(Modifier.height(16.dp)) }
                    item(key = entry.key) {
                        CompositionLocalProvider(LocalMarkdownScrollAhead provides scrollAhead) {
                            ConversationMessageRow(
                                entry,
                                findHighlight = highlight,
                                links = links,
                                measureFromEnd = {
                                    position.replyMarkdownDemand(1, entry.key, height)
                                },
                            )
                        }
                    }
                    item { Spacer(Modifier.height(olderRowHeight)) }
                }
            }
        }
    }

    protected fun mixedReply(sections: Int): String = buildString {
        for (section in sections downTo 1) {
            append("Section $section. A paragraph above code and a table.\n\n")
            append("```text\nvalue = $section\n```\n\n")
            append("| Key | Region | Count | Cost |\n| --- | --- | ---: | ---: |\n")
            repeat(8) { row ->
                append("| Item $section.$row | North | ${section * row} | $row.50 |\n")
            }
            append("\n")
        }
        append("End of reply")
    }
}

internal class ConversationLongReplyTest : LongReplyFixture() {
    @Test
    fun distantSectionsDoNotIncreaseInitialTablesOrMoveTheTail() {
        var sections by mutableIntStateOf(4)
        compose.setOkouContent {
            key(sections) {
                Timeline(
                    ConversationMessage(testReply(mixedReply(sections))),
                    rememberLazyListState(),
                )
            }
        }
        fun tables() = compose.onAllNodesWithTag("conversation_table").fetchSemanticsNodes().size
        val end = text("End of reply")
        val bounds = end.assertIsDisplayed().getUnclippedBoundsInRoot()
        val visibleTables = tables()
        assertTrue(visibleTables in 1 until sections)
        onIdle { sections = 14 }
        assertEquals(bounds, end.assertIsDisplayed().getUnclippedBoundsInRoot())
        assertEquals(visibleTables, tables())
        text("Item 14.0").assertDoesNotExist()
    }

    @Test
    fun aTallFinalParagraphDefersEveryEarlierBlockUntilScroll() {
        val section = mixedReply(1)
        val lines = (1..40).joinToString("  \n") { "Line $it" }
        var earlier by mutableStateOf(section)
        compose.setOkouContent {
            key(earlier) {
                Timeline(
                    ConversationMessage(testReply("$earlier\n\n$lines")),
                    rememberLazyListState(),
                )
            }
        }

        val tail = text("Line 40", substring = true)
        val bounds = tail.assertIsDisplayed().getUnclippedBoundsInRoot()
        val list = (0..7).joinToString("\n") { "- Item 1.$it" }
        val prefixes =
            listOf(
                section,
                "Item 1.0",
                "First\n\nSecond\n\nThird\n\nItem 1.0",
                "Preface\n\n$section",
                section.prependIndent("> "),
                list,
            )
        for (prefix in prefixes) {
            onIdle { earlier = prefix }
            assertEquals(bounds, tail.assertIsDisplayed().getUnclippedBoundsInRoot())
            text("Item 1.0").assertDoesNotExist()

            compose.onNode(hasScrollToIndexAction()).performScrollToIndex(2)
            text("Item 1.0").assertExists()
        }
    }

    @Test
    fun scrollingRevealsEarlierTablesAndReopeningRestoresTheSameCellAndOffset() {
        val entry = ConversationMessage(testReply(mixedReply(6)))
        var position by mutableStateOf(LazyListState())
        compose.setOkouContent { key(position) { Timeline(entry, position) } }
        val cell = text("Item 3.5")
        cell.assertDoesNotExist()
        for (step in 1..12) {
            onIdle { position.dispatchRawDelta(position.layoutInfo.viewportSize.height * .65f) }
            if (cell.isDisplayed()) break
        }
        val bounds = cell.assertIsDisplayed().getUnclippedBoundsInRoot()
        onIdle {
            position =
                LazyListState(position.firstVisibleItemIndex, position.firstVisibleItemScrollOffset)
        }
        assertEquals(bounds, cell.assertIsDisplayed().getUnclippedBoundsInRoot())
    }

    @Test
    fun consecutivePageStepsKeepTheirDistanceWithoutTablePrefetch() {
        // Direct scrolling bypasses nested pre-scroll. Robolectric also leaves the
        // prefetch queue idle, as can happen when the next frame has no spare time.
        val entry = ConversationMessage(testReply(mixedReply(14)))
        var position by mutableStateOf(LazyListState(1))
        compose.setOkouContent { key(position) { Timeline(entry, position) } }
        val end = text("End of reply")
        val before = end.assertIsDisplayed().getUnclippedBoundsInRoot()
        val page = onIdle { position.layoutInfo.viewportSize.height }
        fun roundTrip(first: Int, second: Int) {
            var distance = 0
            for (delta in listOf(first, second, -second, -first)) {
                distance += delta
                onIdle { position.dispatchRawDelta(delta.toFloat()) }
                onIdle {
                    assertEquals(1, position.firstVisibleItemIndex)
                    assertEquals(distance, position.firstVisibleItemScrollOffset)
                }
                text("Item 14.0").assertDoesNotExist()
            }
            assertEquals(before, end.assertIsDisplayed().getUnclippedBoundsInRoot())
        }
        val step = (page * .78f).toInt()
        roundTrip(step, step)
        // Start fresh so the first trip's extra blocks cannot cover the next page.
        onIdle { position = LazyListState(1) }
        roundTrip(page / 2, page)
    }

    @Test
    fun oneLargeDragDoesNotSkipTheUnmeasuredPartOfTheReply() {
        val body = (1..90).joinToString("\n\n") { "Paragraph $it" }
        val entry = ConversationMessage(testReply(body))
        val position = LazyListState(1)
        compose.setOkouContent {
            Box(Modifier.height(160.dp)) { Timeline(entry, position, olderRowHeight = 640.dp) }
        }
        text("Paragraph 90").assertIsDisplayed()
        text("Paragraph 1").assertDoesNotExist()
        val list = compose.onNode(hasScrollAction())
        list.performTouchInput {
            down(center)
            moveBy(Offset(0f, height / 3f))
        }
        val start = onIdle { position.firstVisibleItemScrollOffset }
        val distance = onIdle { position.layoutInfo.viewportSize.height * 3 }
        list.performTouchInput { moveBy(Offset(0f, distance.toFloat())) }
        onIdle {
            assertEquals(1, position.firstVisibleItemIndex)
            assertEquals(start + distance, position.firstVisibleItemScrollOffset)
        }
        list.performTouchInput { cancel() }
        text("Paragraph 1").assertDoesNotExist()
    }

    @Test
    fun arrivingFromAnOlderMessageExposesTheStartAndKeepsLinksInteractive() {
        val entry =
            ConversationMessage(testReply("[Read more](https://example.org)\n\n" + mixedReply(6)))
        val position = LazyListState(2)
        var opened = false
        val links = testLinkActions { _, _ -> opened = true }
        compose.setOkouContent { Timeline(entry, position, links = links) }
        val link = text("Read more").assertIsDisplayed()
        val point = link.textLayoutResult().getBoundingBox(1).center
        link.performTouchInput { click(point) }
        onIdle { assertTrue(opened) }
    }

    @Test
    fun crossingIntoTheOlderMessageKeepsTheDistantTailRecycled() {
        val entry = ConversationMessage(testReply(mixedReply(6)))
        val position = LazyListState(1)
        compose.setOkouContent {
            Timeline(entry, position, olderRowHeight = 480.dp, bottomPadding = ScrollUnderBar)
        }
        val gap = onIdle { position.layoutInfo.viewportSize.height / 2 }
        onIdle { position.requestScrollToItem(2, -gap) }
        val first = text("Section 6.", substring = true)
        val before = first.assertIsDisplayed().getUnclippedBoundsInRoot()
        val end = text("End of reply")
        end.assertDoesNotExist()

        // The reply still occupies the bottom padding after the first item changes.
        onIdle { position.dispatchRawDelta(gap.toFloat()) }
        onIdle {
            assertEquals(2, position.firstVisibleItemIndex)
            assertTrue(position.layoutInfo.visibleItemsInfo.any { it.key == entry.key })
        }
        end.assertDoesNotExist()
        onIdle { inputMode = InputMode.Keyboard }
        end.assertExists()
        onIdle { inputMode = InputMode.Touch }
        end.assertDoesNotExist()
        onIdle { position.dispatchRawDelta(-gap.toFloat()) }
        assertEquals(before, first.assertIsDisplayed().getUnclippedBoundsInRoot())
        end.assertDoesNotExist()
    }

    @Test
    fun returningFromAFootnoteRevealsTheRequestedOffscreenReference() {
        val body = "First[^n]\n\n${mixedReply(4)}\n\nAgain[^n]\n\n[^n]: Detail"
        val entry = ConversationMessage(testReply(body))
        compose.setOkouContent {
            Timeline(entry, rememberLazyListState(), links = testLinkActions())
        }

        text("First[1]").assertDoesNotExist()
        text("Again[1]").assertIsDisplayed()
        text("Back to reference 1").assertIsDisplayed().performClick()

        text("First[1]").assertIsDisplayed()
        text("Again[1]").assertDoesNotExist()
    }

    @Test
    fun restoringAnOlderMessageAboveANewLongReplyKeepsItsSavedOffset() {
        val body = (1..36).joinToString("\n\n") { "Paragraph $it" }
        val entry = ConversationMessage(testReply(body))
        val position = LazyListState()
        compose.setOkouContent { Timeline(entry, position, olderRowHeight = 320.dp) }
        text("Paragraph 1").assertDoesNotExist()

        // A status row occupied the space below the saved message before the reply arrived.
        val gap = onIdle { position.layoutInfo.viewportSize.height / 2 }
        onIdle { position.requestScrollToItem(2, -gap) }

        text("Paragraph 1").assertIsDisplayed()
        onIdle {
            val older = position.layoutInfo.visibleItemsInfo.single { it.index == 2 }
            assertEquals(gap, older.offset)
        }
    }

    @Test
    fun aReplacementKeepsTheVisibleStartOfTheTurn() {
        val first = testReply("First draft")
        var entry by mutableStateOf(ConversationMessage(first))
        val position = LazyListState(1)
        compose.setOkouContent { Timeline(entry, position, olderRowHeight = 320.dp) }
        val before = text("First draft").assertIsDisplayed().getUnclippedBoundsInRoot().top
        val body = (1..36).joinToString("\n\n") { "Paragraph $it" }
        onIdle {
            val row = position.layoutInfo.visibleItemsInfo.single { it.key == entry.key }
            position.requestScrollToItem(row.index + 1, -(row.offset + row.size))
            entry =
                ConversationMessage(
                    results = listOf(testReply(body, id = "final")),
                    firstMessageId = first.id,
                )
        }
        assertEquals(before, text("Paragraph 1").assertIsDisplayed().getUnclippedBoundsInRoot().top)
    }

    @Test
    fun switchingToKeyboardWhilePinningTheReplyExpandsItWithoutMovingTheReader() {
        val body = (1..36).joinToString("\n\n") { "Paragraph $it" }
        val entry = ConversationMessage(testReply(body))
        val position = LazyListState(1, 32)
        compose.setOkouContent { Timeline(entry, position) }
        val paragraph = text("Paragraph 34")
        val before = paragraph.assertIsDisplayed().getUnclippedBoundsInRoot()
        text("Paragraph 1").assertDoesNotExist()
        onIdle {
            val row = position.layoutInfo.visibleItemsInfo.single { it.key == entry.key }
            position.requestScrollToItem(row.index + 1, -(row.offset + row.size))
            inputMode = InputMode.Keyboard
        }
        text("Paragraph 1").assertExists()
        assertEquals(before, paragraph.assertIsDisplayed().getUnclippedBoundsInRoot())
    }

    @Test
    fun keepingTheReplyTopDuringResizeDoesNotRevealDistantBlocks() {
        val entry = ConversationMessage(testReply(mixedReply(6)))
        val position = LazyListState(1, 32)
        compose.setOkouContent { Timeline(entry, position) }
        val cell = text("Item 1.5")
        val before = cell.assertIsDisplayed().getUnclippedBoundsInRoot()
        onIdle {
            val reply = position.layoutInfo.visibleItemsInfo.single { it.key == entry.key }
            position.requestScrollToItem(reply.index + 1, -(reply.offset + reply.size))
        }
        assertEquals(before, cell.assertIsDisplayed().getUnclippedBoundsInRoot())
        text("Item 6.0").assertDoesNotExist()
    }

    @Test
    fun growingTheViewportWhilePinningTheReplyDoesNotShiftTheReadingOffset() {
        val body = (1..36).joinToString("\n\n") { "Paragraph $it" }
        val entry = ConversationMessage(testReply(body))
        val position = LazyListState(1, 32)
        var height by mutableStateOf(160.dp)
        compose.setOkouContent {
            Box(Modifier.wrapContentHeight().height(height)) { Timeline(entry, position) }
        }
        val paragraph = text("Paragraph 34")
        paragraph.assertIsDisplayed()
        fun reply() = position.layoutInfo.visibleItemsInfo.single { it.key == entry.key }
        val (offset, size) =
            onIdle {
                val row = reply()
                position.requestScrollToItem(row.index + 1, -(row.offset + row.size))
                height = 280.dp
                row.offset to row.size
            }
        paragraph.assertIsDisplayed()
        onIdle {
            val row = reply()
            assertTrue(row.size > size)
            assertEquals(offset, row.offset)
        }
        text("Paragraph 1").assertDoesNotExist()
    }
}

internal class ConversationLongTableTest : LongReplyFixture() {
    private val table = buildString {
        append("| Region | Count |\n| --- | ---: |\n")
        for (row in 1..64) append("| Area $row | $row |\n")
    }

    @Test
    fun aSingleTableDefersDistantRowsButCopiesAllOfThem() {
        val entry = ConversationMessage(testReply(table))
        val clipboard = RecordingClipboard()
        compose.setOkouContent {
            CompositionLocalProvider(
                LocalClipboard provides clipboard,
                LocalConversationCopy provides remember { ConversationCopyActions {} },
            ) {
                Timeline(entry, rememberLazyListState())
            }
        }
        text("Area 64").assertIsDisplayed()
        text("Region").assertDoesNotExist()
        val copy =
            compose
                .onNodeWithTag("conversation_table")
                .fetchSemanticsNode()
                .config[SemanticsActions.CustomActions]
                .single { it.label == "Copy table" }
        onIdle { assertTrue(copy.action()) }
        waitIdle { clipboard.clipText() != null }
        val rows = (1..64).joinToString("\n") { "Area $it\t$it" }
        assertEquals("Region\tCount\n$rows", clipboard.clipText())
        text("Region").assertDoesNotExist()
    }

    @Test
    fun findingADistantCellKeepsItsLinkAndReadingPositionThroughKeyboardExpansion() {
        val source = table.replace("Area 7", "[Details](https://example.org)")
        val entry = ConversationMessage(testReply(source))
        val position = LazyListState(1)
        val target = ConversationFindTarget(entry.key, "0/7/0")
        var highlight by mutableStateOf<ConversationFindHighlight?>(null)
        val opened = mutableListOf<String>()
        var returning by mutableStateOf<String?>(null)
        val links = testLinkActions { _, key -> opened.add(key) }
        compose.setOkouContent {
            Timeline(
                entry,
                position,
                highlight,
                links.copy(restoreKey = returning, restored = { returning = null }),
            )
        }
        val link = text("Details")
        link.assertDoesNotExist()
        onIdle {
            highlight =
                ConversationFindHighlight(
                    target,
                    { hit ->
                        val top = (position.layoutInfo.viewportSize.height - hit.size.height) / 2f
                        position.scrollBy(top - hit.positionInRoot().y)
                        target.finishPositioning()
                    },
                )
        }
        waitIdle { target.positioned }
        val bounds = link.assertIsDisplayed().getUnclippedBoundsInRoot()
        val end = text("Area 64")
        end.assertDoesNotExist()
        val point = link.textLayoutResult().getBoundingBox(1).center
        link.performTouchInput { click(point) }
        onIdle {
            returning = opened.single()
            inputMode = InputMode.Keyboard
        }
        waitIdle { returning == null }
        end.assertExists()
        assertEquals(bounds, link.assertIsDisplayed().getUnclippedBoundsInRoot())
        link.performKeyInput { pressKey(Key.Enter) }
        onIdle { assertEquals(listOf(opened.first(), opened.first()), opened) }
        onIdle { inputMode = InputMode.Touch }
        end.assertDoesNotExist()
        assertEquals(bounds, link.assertIsDisplayed().getUnclippedBoundsInRoot())
    }

    @Test
    fun pageStepsAndReopeningPreserveTheVisibleCellAndHorizontalScroll() {
        // Padding alone puts the final column outside the viewport.
        val source = buildString {
            append("| X ".repeat(14) + "| Last |\n" + "| --- ".repeat(15) + "|\n")
            for (row in 1..36) append("| $row ".repeat(14) + "| End $row |\n")
        }
        val entry = ConversationMessage(testReply(source))
        val position = LazyListState(1)
        compose.setOkouContent { Timeline(entry, position, olderRowHeight = 640.dp) }
        val end = text("End 36")
        end.assertIsNotDisplayed()
        val before = end.performScrollTo().assertIsDisplayed().getUnclippedBoundsInRoot()
        val page = onIdle { position.layoutInfo.viewportSize.height }
        val step = (page * .78f).toInt()
        val start = onIdle { position.firstVisibleItemScrollOffset }
        for (i in 1..3) {
            onIdle { position.dispatchRawDelta(step.toFloat()) }
            onIdle { assertEquals(start + i * step, position.firstVisibleItemScrollOffset) }
        }
        end.assertDoesNotExist()
        onIdle { position.requestScrollToItem(1, start) }
        assertEquals(before, end.assertIsDisplayed().getUnclippedBoundsInRoot())
        onIdle { position.requestScrollToItem(2, 320) }
        end.assertDoesNotExist()
        onIdle { position.requestScrollToItem(1, start) }
        assertEquals(before, end.assertIsDisplayed().getUnclippedBoundsInRoot())
    }
}

internal class ConversationLongReplyFindTest : LongReplyFixture() {
    @Test
    fun findOpensAFoldedBodyAndFoldingItAgainReleasesItsMeasuredHeight() {
        val source =
            "<details><summary>Verify</summary>\n\nTarget\n\n${mixedReply(6)}\n\n</details>\nAfter"
        val entry = ConversationMessage(testReply(source))
        val position = LazyListState()
        val target = ConversationFindTarget(entry.key, "1")
        var highlight by mutableStateOf<ConversationFindHighlight?>(null)
        compose.setOkouContent { Timeline(entry, position, highlight) }
        val summary = text("Verify")
        val after = text("After")
        val before = after.assertIsDisplayed().getUnclippedBoundsInRoot()
        summary.assertIsDisplayed()
        text("End of reply").assertDoesNotExist()
        onIdle {
            highlight =
                ConversationFindHighlight(
                    target,
                    { hit ->
                        val top = (position.layoutInfo.viewportSize.height - hit.size.height) / 2f
                        position.scrollBy(top - hit.positionInRoot().y)
                        target.finishPositioning()
                    },
                )
        }
        waitIdle { target.positioned }
        text("Target").assertIsDisplayed()
        after.assertDoesNotExist()
        summary.performClick()
        text("Target").assertDoesNotExist()
        assertEquals(before, after.assertIsDisplayed().getUnclippedBoundsInRoot())
    }

    @Test
    fun findRevealsADistantBlockAndReleasesTheTailAfterPositioning() {
        val entry = ConversationMessage(testReply(mixedReply(6)))
        val position = LazyListState()
        val target = ConversationFindTarget(entry.key, "0")
        var highlight by mutableStateOf<ConversationFindHighlight?>(null)
        compose.setOkouContent { Timeline(entry, position, highlight) }
        val first = text("Section 6.", substring = true)
        first.assertDoesNotExist()
        val end = text("End of reply")
        end.assertIsDisplayed()
        onIdle {
            highlight =
                ConversationFindHighlight(
                    target,
                    { hit ->
                        val top = (position.layoutInfo.viewportSize.height - hit.size.height) / 2f
                        position.scrollBy(top - hit.positionInRoot().y)
                        target.finishPositioning()
                    },
                )
        }
        waitIdle { target.positioned }
        first.assertIsDisplayed()
        end.assertDoesNotExist()
    }

    @Test
    fun clearingAWholeReplyHighlightRecolorsOnlyTheRetainedFormulas() {
        val lines = (1..40).joinToString("\n\n") { "Line $it" }
        // The quote switches back to muted ink when the highlight clears.
        val entry = ConversationMessage(testReply("> \\[first\\]\n\n$lines\n\n\\[last\\]"))
        val position = LazyListState(1)
        val target = ConversationFindTarget(entry.key, null)
        var highlight by
            mutableStateOf<ConversationFindHighlight?>(
                ConversationFindHighlight(
                    target,
                    { hit ->
                        position.scrollBy(-hit.positionInRoot().y)
                        target.finishPositioning()
                    },
                ),
            )
        val requests = mutableListOf<MathRenderRequest>()
        val renderer =
            object : ConversationMathRenderer {
                override fun cached(request: MathRenderRequest): MathRenderOutput {
                    requests += request
                    return MathRenderOutput.Unavailable
                }

                override suspend fun render(request: MathRenderRequest) = error("Already cached")
            }
        var ink = 0
        var mutedInk = 0
        compose.setOkouContent {
            ink = MaterialTheme.colorScheme.onSecondaryContainer.toArgb()
            mutedInk = MaterialTheme.colorScheme.onSurfaceVariant.toArgb()
            CompositionLocalProvider(LocalConversationMathRenderer provides renderer) {
                Timeline(entry, position, highlight)
            }
        }
        waitIdle { target.positioned }
        val first = unmergedText("\\[first\\]")
        val before = first.assertIsDisplayed().getUnclippedBoundsInRoot()
        unmergedText("\\[last\\]").assertDoesNotExist()
        onIdle {
            assertTrue(requests.contains(MathRenderRequest("first", true, ink)))
            assertTrue(requests.contains(MathRenderRequest("last", true, ink)))
            requests.clear()
            highlight = null
        }
        assertEquals(before, first.assertIsDisplayed().getUnclippedBoundsInRoot())
        onIdle {
            assertTrue(requests.contains(MathRenderRequest("first", true, mutedInk)))
            assertFalse(requests.any { it.source == "last" })
        }
    }

    @Test
    fun findingAFoldedStepUsesTheFullHeightThenReleasesTheOffscreenAnswer() {
        val details = (1..20).joinToString("\n\n") { "Detail $it" }
        val step = testReply("Earlier step\n\n$details", id = "step")
        val entry =
            ConversationMessage(
                results = listOf(testReply(mixedReply(6))),
                work = listOf(step),
                summary = ReplySummary(ReplyPhase.Completed, 0L, 30_000L),
            )
        val position = LazyListState(1)
        fun turnHeight() = position.layoutInfo.visibleItemsInfo.single { it.key == entry.key }.size
        var heightAtReveal = 0
        val target = ConversationFindTarget(step.id, "0")
        val highlight =
            ConversationFindHighlight(
                target,
                { hit ->
                    heightAtReveal = turnHeight()
                    val top = (position.layoutInfo.viewportSize.height - hit.size.height) / 2f
                    position.scrollBy(top - hit.positionInRoot().y)
                    target.finishPositioning()
                },
            )
        compose.setOkouContent { Timeline(entry, position, highlight) }
        waitIdle { target.positioned }
        text("Earlier step").assertIsDisplayed()
        text("Item 6.0").assertExists()
        text("End of reply").assertDoesNotExist()
        onIdle { assertEquals(heightAtReveal, turnHeight()) }
    }
}

internal class ConversationLongReplyStreamingTest : LongReplyFixture() {
    // Cell padding alone pushes the last column past the 320dp viewport.
    private val wideTable = "| X ".repeat(14) + "| Last |\n" + "| --- ".repeat(15) + "|"

    @Test
    fun scrollingThroughAStreamReleasesDistantBlocksAndRestoresTheOriginalColumn() {
        var body by mutableStateOf(wideTable)
        val position = LazyListState()
        compose.setOkouContent {
            Timeline(ConversationMessage(testReply(body, streaming = true)), position)
        }
        val lastColumn = text("Last")
        lastColumn.assertIsNotDisplayed()
        lastColumn.performScrollTo().assertIsDisplayed()

        for (page in 1..2) {
            val end = page * 50
            onIdle { body += (end - 49..end).joinToString("") { "\n\nLine $it" } }
            waitExists(hasText("Line $end"))
            text("Line $end").assertIsDisplayed()
            lastColumn.assertDoesNotExist()
        }

        val step = onIdle { position.layoutInfo.viewportSize.height * .75f }
        repeat(6) { onIdle { position.dispatchRawDelta(step) } }
        lastColumn.assertDoesNotExist()
        text("Line 100").assertDoesNotExist()

        onIdle { position.requestScrollToItem(2) }
        lastColumn.assertIsDisplayed()
        onIdle { position.requestScrollToItem(0) }
        text("Line 100").assertIsDisplayed()
        lastColumn.assertDoesNotExist()
    }

    @Test
    fun appendingBlocksDoesNotResetHorizontalTableScroll() {
        checkStreamedTableScroll(append = true)
    }

    @Test
    fun returningAfterASingleTableFinishesStreamingRestoresItsScroll() {
        checkStreamedTableScroll(append = false)
    }

    private fun checkStreamedTableScroll(append: Boolean) {
        var body by mutableStateOf(wideTable)
        var streaming by mutableStateOf(true)
        val position = LazyListState()
        compose.setOkouContent {
            Timeline(
                ConversationMessage(testReply(body, streaming = streaming)),
                position,
                olderRowHeight = 640.dp,
            )
        }
        val last = text("Last")
        last.assertIsNotDisplayed()
        last.performScrollTo().assertIsDisplayed()
        if (append) {
            onIdle { body += "\n\nFirst\n\nSecond\n\nThird" }
            waitExists(hasText("Third"))
            last.assertIsDisplayed()
        }

        onIdle { position.requestScrollToItem(2, 160) }
        last.assertDoesNotExist()
        onIdle {
            streaming = false
            position.requestScrollToItem(0)
        }
        last.assertIsDisplayed()
    }

    @Test
    fun followingAStreamingReplyKeepsNewBlocksAtTheEnd() {
        val initial = mixedReply(4)
        var body by mutableStateOf(initial)
        compose.setOkouContent {
            Timeline(
                ConversationMessage(testReply(body, streaming = true)),
                rememberLazyListState(),
            )
        }
        text("End of reply").assertIsDisplayed()
        onIdle { body += "\n\nNew paragraph" }
        waitExists(hasText("New paragraph"))
        text("New paragraph").assertIsDisplayed()
        text("Item 4.0").assertDoesNotExist()
    }
}
