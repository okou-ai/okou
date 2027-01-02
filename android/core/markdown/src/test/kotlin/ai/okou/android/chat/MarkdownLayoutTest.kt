package ai.okou.android.chat

import ai.okou.android.OkouTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.*
import androidx.compose.ui.unit.*
import java.util.concurrent.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

class MarkdownTableMeasurementTest {
    @Test
    fun tableColumnsKeepTheirNaturalWidthUntilThePageIsTooNarrow() {
        val natural = listOf(80.dp, 120.dp)
        val floors = listOf(60.dp, 70.dp)
        assertEquals(natural, sharedColumnWidths(natural, floors, available = 300.dp))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w800dp-h1000dp")
class MarkdownLayoutTest {
    @get:Rule val compose = createComposeRule()

    private fun tagBounds(tag: String) = compose.onNodeWithTag(tag).getUnclippedBoundsInRoot()

    @Test
    fun streamedTableCellGainsAndLosesALinkWithoutChangingItsLabel() {
        var cell by mutableStateOf("Details")
        var opened: ConversationLink? = null
        val links = ConversationLinkActions({ link, _ -> opened = link }, null, {})
        compose.setContent {
            OkouTheme {
                MarkdownBlocks(
                    markdownBlocks("| Status |\n| ---: |\n| $cell |", interactiveLinks = true),
                    MaterialTheme.typography.bodyLarge,
                    "reply",
                    links = links,
                )
            }
        }
        val details = compose.onNodeWithText("Details")
        details.assertIsDisplayed()
        compose.runOnIdle { cell = "[Details](https://example.com/status)" }
        details.performFirstLinkClick()
        assertEquals(conversationLink("https://example.com/status"), opened)

        compose.runOnIdle { cell = "Details" }
        val label = details.fetchSemanticsNode().config[SemanticsProperties.Text].single()
        assertTrue(label.getLinkAnnotations(0, label.length).isEmpty())
    }

    @Test
    fun imageAndActionLabelsDoNotReplaceTheirEmbeds() {
        val blocks =
            markdownBlocks(
                "![Chart](https://example.com/chart.png)\n\n[Report](https://example.com/report)",
                inlineImages = true,
                parseHooks = MarkdownParseHooks(classifyAction = { _, _, _ -> "Open report" }),
            )
        compose.setContent {
            OkouTheme {
                MarkdownBlocks(
                    blocks,
                    MaterialTheme.typography.bodyLarge,
                    "reply",
                    embeds =
                        MarkdownEmbedSlots(
                            renderImage = { image, _ -> Text("Preview ${image.description}") },
                            renderAction = { action, _, _ -> Text(action.payload.toString()) },
                        ),
                )
            }
        }
        compose.onNodeWithText("Preview Chart").assertIsDisplayed()
        compose.onNodeWithText("Open report").assertIsDisplayed()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun cachedTableResizesWhenTextOrFontScaleChanges() {
        val cache = MarkdownTableWidthCache()
        var value by mutableStateOf("42%")
        var scale by mutableFloatStateOf(1f)
        compose.setContent {
            val density = Density(LocalDensity.current.density, fontScale = scale)
            CompositionLocalProvider(
                LocalDensity provides density,
                LocalMarkdownTableWidthCache provides cache,
            ) {
                OkouTheme {
                    Box(Modifier.width(320.dp)) {
                        val table =
                            markdownBlocks("| Key | Value |\n| --- | --- |\n| CPU | $value |")
                        MarkdownBlocks(table, MaterialTheme.typography.bodyLarge, "cached-table")
                    }
                }
            }
        }
        fun width() = tagBounds("conversation_table").width
        val compact = width()
        assertEquals(1, cache.size())

        compose.runOnIdle { scale = 2f }
        val enlarged = width()
        assertTrue("Font scaling should widen the table", enlarged > compact)

        compose.runOnIdle { scale = 1f }
        assertEquals(compact, width())
        assertEquals(2, cache.size())
        compose.runOnIdle { value = "42% across all cores" }
        assertTrue("Longer content should widen the table", width() > compact)
        cache.clear()
        assertEquals(0, cache.size())
    }

    private fun replyAboveChart(
        prefix: String,
        chartHeight: Dp,
        keepNextPage: Boolean,
    ): LazyListState {
        val blocks =
            markdownBlocks(
                "$prefix\n\n![Chart](https://example.org/chart)",
                inlineImages = true,
                foldSections = true,
            )
        val position = LazyListState()
        compose.setContent {
            OkouTheme {
                val height = with(LocalDensity.current) { 100.dp.roundToPx() }
                LazyColumn(Modifier.height(100.dp), state = position, reverseLayout = true) {
                    item {
                        MarkdownBlocks(
                            blocks,
                            MaterialTheme.typography.bodyLarge,
                            "reply",
                            embeds =
                                MarkdownEmbedSlots(
                                    renderImage = { _, _ ->
                                        Spacer(
                                            Modifier.height(chartHeight)
                                                .fillMaxWidth()
                                                .testTag("chart"),
                                        )
                                    },
                                ),
                            measureFromEnd = {
                                MarkdownDemand.Viewport(
                                    height,
                                    position.firstVisibleItemScrollOffset,
                                    keepNextPage = keepNextPage,
                                )
                            },
                        )
                    }
                }
            }
        }
        return position
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun aPageStepReachesTheTableAboveATallImageWithoutIdleTime() {
        val position =
            replyAboveChart(
                "| Region |\n| --- |\n| North |\n| South |",
                160.dp,
                keepNextPage = false,
            )
        // A direct page step can consume the entire second screen before another measure.
        val page = compose.runOnIdle { position.layoutInfo.viewportSize.height }
        compose.runOnIdle { position.dispatchRawDelta(page.toFloat()) }
        compose.onNodeWithTag("conversation_table").assertIsDisplayed()
        compose.runOnIdle { assertEquals(page, position.firstVisibleItemScrollOffset) }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun theOffscreenTableCanStayUnmountedUntilTheFirstPageStep() {
        val table = "| Region |\n| --- |\n" + (1..8).joinToString("\n") { "| Area $it |" }
        val position = replyAboveChart(table, 130.dp, keepNextPage = true)
        val chart = compose.onNodeWithTag("chart")
        val end = chart.assertIsDisplayed().getUnclippedBoundsInRoot()
        val cell = compose.onNodeWithText("Area 8")
        cell.assertDoesNotExist()
        val page = compose.runOnIdle { position.layoutInfo.viewportSize.height }
        compose.runOnIdle { position.dispatchRawDelta(page.toFloat()) }
        cell.assertIsDisplayed()
        compose.runOnIdle { assertEquals(page, position.firstVisibleItemScrollOffset) }
        assertEquals(end.top + 100.dp, chart.getUnclippedBoundsInRoot().top)
        compose.runOnIdle { position.dispatchRawDelta(-page.toFloat()) }
        assertEquals(end, chart.assertIsDisplayed().getUnclippedBoundsInRoot())
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun aFoldedTableDoesNotReserveScrollSpaceAboveTheSummary() {
        val table = "| Region |\n| --- |\n" + "| Hidden |\n".repeat(8)
        val section = "<details><summary>Regions</summary>\n\n$table\n</details>"
        val position = replyAboveChart(section, 118.dp, keepNextPage = true)
        val (page, height) =
            compose.runOnIdle {
                with(position.layoutInfo) { viewportSize.height to visibleItemsInfo.single().size }
            }
        // The chart and summary together are shorter than two pages.
        assertTrue(height < page * 2)
        compose.runOnIdle { position.dispatchRawDelta(page.toFloat()) }
        compose.onNodeWithText("Regions").assertIsDisplayed()
        compose.onNodeWithTag("conversation_table").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(height - page, position.firstVisibleItemScrollOffset)
            assertFalse(position.canScrollForward)
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun aShortPrefixStopsTheFirstPageAtTheRealStart() {
        val position = replyAboveChart("Intro", 130.dp, keepNextPage = true)
        val page = compose.runOnIdle { position.layoutInfo.viewportSize.height }
        compose.runOnIdle { position.dispatchRawDelta(page.toFloat()) }
        val intro = compose.onNodeWithText("Intro").assertIsDisplayed()
        assertEquals(0.dp, intro.getUnclippedBoundsInRoot().top)
        compose.runOnIdle {
            assertTrue(position.firstVisibleItemScrollOffset in 1 until page)
            assertFalse(position.canScrollForward)
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun returningToAGrowingReplyRestoresHorizontalScrollToTheOriginalTable() {
        val wide = "W".repeat(12)
        fun table(label: String) = "| $wide | $wide | $wide | $label |\n| --- | --- | --- | --- |"
        val initial = "Intro\n\n${table("First")}"
        var blocks by mutableStateOf(markdownBlocks(initial))
        val position = LazyListState()
        compose.setContent {
            OkouTheme {
                val height = with(LocalDensity.current) { 240.dp.roundToPx() }
                LazyColumn(
                    Modifier.width(240.dp).height(240.dp),
                    state = position,
                    reverseLayout = true,
                ) {
                    item("reply") {
                        MarkdownBlocks(
                            blocks,
                            MaterialTheme.typography.bodyLarge,
                            "reply",
                            measureFromEnd = { MarkdownDemand.Viewport(height) },
                        )
                    }
                    items(10) { Spacer(Modifier.height(240.dp)) }
                }
            }
        }
        val first = compose.onNodeWithText("First")
        val second = compose.onNodeWithText("Second")
        first.assertIsNotDisplayed()
        first.performScrollTo().assertIsDisplayed()
        compose.runOnIdle { blocks = markdownBlocks("$initial\n\n${table("Second")}") }
        first.assertIsDisplayed()
        second.assertIsNotDisplayed()

        // Re-entering the reply composes the new bottom table first.
        compose.runOnIdle { position.requestScrollToItem(10) }
        first.assertDoesNotExist()
        compose.runOnIdle { position.requestScrollToItem(0) }
        first.assertIsDisplayed()
        second.assertIsNotDisplayed()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun aShorterReplyCanReplaceTheVisibleTailBeforeTheNextMeasure() {
        var blocks by mutableStateOf(markdownBlocks("Intro\n\nDraft\n\nOld tail"))
        compose.setContent {
            OkouTheme {
                val current = blocks
                val height = with(LocalDensity.current) { 160.dp.roundToPx() }
                LazyColumn(Modifier.height(160.dp), reverseLayout = true) {
                    item {
                        MarkdownBlocks(
                            current,
                            MaterialTheme.typography.bodyLarge,
                            "stream",
                            measureFromEnd = { MarkdownDemand.Viewport(height) },
                        )
                    }
                }
            }
        }
        val tail = compose.onNodeWithText("Old tail")
        tail.assertIsDisplayed()
        compose.runOnIdle { blocks = markdownBlocks("Intro\n\nFinal result") }
        tail.assertDoesNotExist()
        compose.onNodeWithText("Final result").assertIsDisplayed()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun updatingAnEqualHeightWindowRefreshesRetainedParagraphBounds() {
        fun lines(count: Int) = markdownBlocks((1..count).joinToString("\n\n") { "Line $it" })
        var blocks by mutableStateOf(lines(30))
        compose.setContent {
            OkouTheme {
                val height = with(LocalDensity.current) { 160.dp.roundToPx() }
                LazyColumn(Modifier.height(160.dp), reverseLayout = true) {
                    item {
                        Box(Modifier.spaceAfterFinalFrame()) {
                            SelectionContainer {
                                Column(Modifier.fillMaxWidth()) {
                                    MarkdownBlocks(
                                        blocks,
                                        MaterialTheme.typography.bodyLarge,
                                        "reply",
                                        measureFromEnd = { MarkdownDemand.Viewport(height) },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        fun top(line: Int) =
            compose.onNodeWithText("Line $line").assertIsDisplayed().getUnclippedBoundsInRoot().top
        val end = top(30)
        val previous = top(29)
        for (count in listOf(31, 28)) {
            compose.runOnIdle { blocks = lines(count) }
            assertEquals(end, top(count))
            assertEquals(previous, top(count - 1))
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun updatingAReplyAtTheTopReleasesTheMeasuredTailWithoutAnotherScroll() {
        fun lines(count: Int) = markdownBlocks((1..count).joinToString("\n\n") { "Line $it" })
        var blocks by mutableStateOf(lines(64))
        compose.setContent {
            OkouTheme {
                val height = with(LocalDensity.current) { 160.dp.roundToPx() }
                LazyColumn(Modifier.height(160.dp)) {
                    item {
                        MarkdownBlocks(
                            blocks,
                            MaterialTheme.typography.bodyLarge,
                            "reply",
                            measureFromEnd = { MarkdownDemand.Top(height) },
                        )
                    }
                }
            }
        }
        val first = compose.onNodeWithText("Line 1")
        val before = first.assertIsDisplayed().getUnclippedBoundsInRoot()
        compose.onNodeWithText("Line 64").assertDoesNotExist()
        for (count in listOf(104, 32)) {
            compose.runOnIdle { blocks = lines(count) }
            assertEquals(before, first.assertIsDisplayed().getUnclippedBoundsInRoot())
            compose.onNodeWithText("Line $count").assertDoesNotExist()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun jumpsThroughATableWithMediaMatchFullLayoutAtBothFontSizes() {
        val source = buildString {
            append("Before\n\n| Region | Status |\n| --- | --- |\n")
            for (row in 1..48) {
                val status =
                    when (row) {
                        45 -> "![Map](https://example.org/map.png)"
                        47 -> "<https://example.org/chart.png>"
                        else -> if (row % 4 == 0) "First<br>Second" else "OK"
                    }
                append("| Row $row | $status |\n")
            }
            append("\nNotes\n\nAfter")
        }
        val blocks =
            markdownBlocks(
                source,
                artifactCards = true,
                inlineImages = true,
                parseHooks =
                    MarkdownParseHooks(
                        parseArtifact = { url ->
                            if (url.endsWith("chart.png"))
                                MarkdownArtifactMatch(
                                    url,
                                    "Chart",
                                    card = { it },
                                    isImage = true,
                                    mayRenderInlineMedia = false,
                                )
                            else null
                        },
                    ),
            )
        val embeds =
            MarkdownEmbedSlots(
                renderCard = { card, _ -> Text(card.payload as String, Modifier.height(52.dp)) },
                renderImage = { image, _ -> Text(image.description, Modifier.height(76.dp)) },
            )
        var scale by mutableFloatStateOf(1f)
        var full by mutableStateOf(false)
        val position = LazyListState()
        compose.setContent {
            val density = Density(LocalDensity.current.density, scale)
            CompositionLocalProvider(LocalDensity provides density) {
                OkouTheme {
                    val height = with(density) { 220.dp.roundToPx() }
                    LazyColumn(
                        Modifier.width(280.dp).height(220.dp),
                        state = position,
                        reverseLayout = true,
                    ) {
                        item {
                            MarkdownBlocks(
                                blocks,
                                MaterialTheme.typography.bodyLarge,
                                "table",
                                embeds = embeds,
                                measureFromEnd = {
                                    val offset = position.firstVisibleItemScrollOffset
                                    if (full) MarkdownDemand.Full(offset)
                                    else
                                        MarkdownDemand.Viewport(height, offset, keepNextPage = true)
                                },
                            )
                        }
                    }
                }
            }
        }
        fun visibleRows() =
            compose
                .onAllNodes(hasText("Row ", substring = true))
                .fetchSemanticsNodes()
                .filterNot { it.boundsInRoot.isEmpty }
                .associate {
                    it.config[SemanticsProperties.Text].first().text to it.positionInRoot.y
                }
        val end = compose.onNodeWithText("After")
        val initial = end.assertIsDisplayed().getUnclippedBoundsInRoot()
        compose.onNodeWithText("Chart").assertIsDisplayed()
        compose.onNodeWithText("Map").assertExists()
        val start = compose.onNodeWithText("Before")
        start.assertDoesNotExist()
        val page = compose.runOnIdle { position.layoutInfo.viewportSize.height }
        // A jump longer than the previous table extent must not skip its hidden prefix.
        compose.runOnIdle { position.requestScrollToItem(0, 5 * page) }
        compose.runOnIdle { assertEquals(5 * page, position.firstVisibleItemScrollOffset) }
        for (fontScale in listOf(1f, 1.6f)) {
            compose.runOnIdle { scale = fontScale }
            val rows = visibleRows()
            assertTrue(rows.isNotEmpty())
            start.assertDoesNotExist()
            end.assertDoesNotExist()
            compose.onNodeWithText("Row 48").assertDoesNotExist()
            compose.runOnIdle { full = true }
            assertEquals(rows, visibleRows())
            compose.runOnIdle { full = false }
            assertEquals(rows, visibleRows())
        }
        compose.runOnIdle { position.requestScrollToItem(0, 40 * page) }
        assertEquals(0.dp, start.assertIsDisplayed().getUnclippedBoundsInRoot().top)
        compose.runOnIdle {
            assertFalse(position.canScrollForward)
            scale = 1f
            position.requestScrollToItem(0)
        }
        assertEquals(initial, end.assertIsDisplayed().getUnclippedBoundsInRoot())
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun appendingRowsToAPinnedTableKeepsTheVisibleRowInPlace() {
        // Chat follows the tail at offset zero. Only a reader above it pins a streamed update.
        val position = LazyListState(0, 32)
        var source by
            mutableStateOf(
                "| Items |\n| --- |\n" + (1..48).joinToString("\n") { "| Item $it |" },
            )
        fun pinReply() {
            val reply = position.layoutInfo.visibleItemsInfo.single { it.index == 0 }
            position.requestScrollToItem(1, -(reply.offset + reply.size))
        }
        compose.setContent {
            OkouTheme {
                val height = with(LocalDensity.current) { 160.dp.roundToPx() }
                LazyColumn(Modifier.height(160.dp), state = position, reverseLayout = true) {
                    item {
                        val blocks =
                            rememberMarkdownLayout(source, beforeUpdate = ::pinReply) {
                                markdownBlocks(it)
                            }
                        MarkdownBlocks(
                            blocks,
                            MaterialTheme.typography.bodyLarge,
                            "growing",
                            measureFromEnd = {
                                if (position.firstVisibleItemIndex == 1) MarkdownDemand.Pinned
                                else
                                    MarkdownDemand.Viewport(
                                        height,
                                        position.firstVisibleItemScrollOffset,
                                        true,
                                    )
                            },
                        )
                    }
                    item { Spacer(Modifier.height(160.dp)) }
                }
            }
        }
        val row = compose.onNodeWithText("Item 46")
        val before = row.assertIsDisplayed().getUnclippedBoundsInRoot()
        compose.runOnIdle { source += "\n| Item 49 |\n| Item 50 |" }
        compose.waitUntil(5_000) {
            compose.runOnIdle { position.firstVisibleItemScrollOffset > 32 }
        }
        assertEquals(before, row.assertIsDisplayed().getUnclippedBoundsInRoot())
        compose.onNodeWithText("Items").assertDoesNotExist()
        compose.runOnIdle { position.requestScrollToItem(0) }
        compose.onNodeWithText("Item 50").assertIsDisplayed()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun jumpingBackAndResizingAtDepthPreserveTheVisibleLines() {
        val position = LazyListState()
        val original = (1..64).joinToString("\n\n") { "Line $it" }
        var blocks by mutableStateOf(markdownBlocks(original))
        var scale by mutableFloatStateOf(1f)
        var deferred by mutableStateOf(true)
        compose.setContent {
            val density = Density(LocalDensity.current.density, scale)
            CompositionLocalProvider(LocalDensity provides density) {
                OkouTheme {
                    val height = with(density) { 96.dp.roundToPx() }
                    LazyColumn(Modifier.height(96.dp), state = position, reverseLayout = true) {
                        item {
                            MarkdownBlocks(
                                blocks,
                                MaterialTheme.typography.bodyLarge,
                                "jump",
                                measureFromEnd =
                                    if (deferred) {
                                        {
                                            MarkdownDemand.Viewport(
                                                height,
                                                position.firstVisibleItemScrollOffset,
                                            )
                                        }
                                    } else null,
                            )
                        }
                    }
                }
            }
        }
        fun visibleLines() =
            compose
                .onAllNodes(hasText("Line ", substring = true))
                .fetchSemanticsNodes()
                .filterNot { it.boundsInRoot.isEmpty }
                .associate {
                    it.config[SemanticsProperties.Text].first().text to it.positionInRoot.y
                }
        val end = compose.onNodeWithText("Line 64")
        val initial = end.assertIsDisplayed().getUnclippedBoundsInRoot()
        val screen = compose.runOnIdle { position.layoutInfo.viewportSize.height }
        fun jump(screens: Int) {
            compose.runOnIdle { position.requestScrollToItem(0, screens * screen) }
            compose.waitForIdle()
        }
        jump(3)
        jump(9)
        end.assertDoesNotExist()
        jump(0)
        assertEquals(initial, end.assertIsDisplayed().getUnclippedBoundsInRoot())

        fun scrollAwayFromEnd() {
            jump(5)
            jump(6)
            end.assertDoesNotExist()
        }
        scrollAwayFromEnd()
        // A streamed update reaches a stationary reader. No gesture follows to trim the window.
        compose.runOnIdle { blocks = markdownBlocks("$original\n\nLine 65") }
        end.assertDoesNotExist()
        // Re-parsing can change a previous paragraph and the gap below it.
        compose.runOnIdle {
            blocks = markdownBlocks(original.replace("Line 61", "# Line 61") + "\n\nLine 65")
        }
        end.assertDoesNotExist()
        val appended = visibleLines()
        assertTrue(appended.isNotEmpty())
        compose.runOnIdle { deferred = false }
        assertEquals(visibleLines(), appended)

        compose.runOnIdle { deferred = true }
        scrollAwayFromEnd()
        compose.runOnIdle { scale = 1.5f }
        // The resize must release the offscreen lines without waiting for another gesture.
        end.assertDoesNotExist()
        val resized = visibleLines()
        assertTrue(resized.isNotEmpty())
        compose.runOnIdle { deferred = false }
        assertEquals(visibleLines(), resized)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun resizingAndUpdatingAPinnedReplyKeepDistantGalleriesRecycled() {
        val lines = (1..40).joinToString("\n\n") { "Line $it" }
        var source by mutableStateOf("$lines\n\n![Lake](lake)\n\nCaption\n\n![Hill](hill)\n\nTail")
        val initial = markdownBlocks(source, inlineImages = true)
        fun gallery(index: Int, vararg names: String): Pair<String, List<MarkdownMediaSpan>> {
            val image = (initial[index] as MarkdownBlock.Paragraph).content.images.single()
            val items = names.map { MarkdownMediaItem(it, it, it) }
            return index.toString() to listOf(MarkdownMediaSpan(image, image.end, items))
        }
        val lake = gallery(40, "Lake")
        var hill by mutableStateOf(gallery(42, "Hill"))
        var viewport by mutableStateOf(96.dp)
        var lakeCompositions = 0
        val position = LazyListState()
        fun pinReply() {
            val reply = position.layoutInfo.visibleItemsInfo.single { it.index == 0 }
            position.requestScrollToItem(1, -(reply.offset + reply.size))
        }
        compose.setContent {
            OkouTheme {
                val height = with(LocalDensity.current) { viewport.roundToPx() }
                val scroll = remember(height) { MarkdownScrollAhead(height) }
                CompositionLocalProvider(LocalMarkdownScrollAhead provides scroll) {
                    LazyColumn(Modifier.height(viewport), state = position, reverseLayout = true) {
                        item {
                            val current =
                                rememberMarkdownLayout(source, beforeUpdate = ::pinReply) {
                                    markdownBlocks(it, inlineImages = true)
                                }
                            MarkdownBlocks(
                                current,
                                MaterialTheme.typography.bodyLarge,
                                "gallery",
                                embeds =
                                    MarkdownEmbedSlots(
                                        media = mapOf(lake, hill),
                                        renderMedia = { items ->
                                            if (items.first().label == "Lake")
                                                SideEffect { lakeCompositions++ }
                                            Spacer(
                                                Modifier.fillMaxWidth()
                                                    .height((40 * items.size).dp),
                                            )
                                        },
                                    ),
                                measureFromEnd = {
                                    if (position.firstVisibleItemIndex == 1) MarkdownDemand.Pinned
                                    else
                                        MarkdownDemand.Viewport(
                                            height,
                                            position.firstVisibleItemScrollOffset,
                                        )
                                },
                            )
                        }
                        item { Spacer(Modifier.height(viewport)) }
                    }
                }
            }
        }
        val screen = compose.runOnIdle { position.layoutInfo.viewportSize.height }
        compose.runOnIdle { position.requestScrollToItem(0, 6 * screen) }
        val compositions = compose.runOnIdle { lakeCompositions }
        assertTrue(compositions > 0)
        // Hiding the keyboard grows the viewport without changing the column width.
        compose.runOnIdle { viewport = 160.dp }
        compose.runOnIdle { assertEquals(compositions, lakeCompositions) }
        fun visibleLine() =
            compose
                .onAllNodes(hasText("Line ", substring = true))
                .fetchSemanticsNodes()
                .first { !it.boundsInRoot.isEmpty }
                .config[SemanticsProperties.Text]
                .first()
                .text
        val anchor = visibleLine()
        val before = compose.onNodeWithText(anchor).getUnclippedBoundsInRoot().top
        compose.runOnIdle { hill = gallery(42, "Hill", "Peak") }
        val after = compose.onNodeWithText(anchor).getUnclippedBoundsInRoot().top
        assertEquals(before - 40.dp, after)
        compose.runOnIdle { assertEquals(compositions, lakeCompositions) }

        // The gallery can have moved the previous anchor above the viewport.
        // Pin the line the reader now sees when the next parse is published.
        val reading = compose.onNodeWithText(visibleLine())
        val readingTop = reading.assertIsDisplayed().getUnclippedBoundsInRoot().top
        compose.runOnIdle { source += "\n\nNext" }
        compose.waitUntil(5_000) {
            compose.runOnIdle { position.firstVisibleItemScrollOffset > 6 * screen }
        }
        assertEquals(readingTop, reading.assertIsDisplayed().getUnclippedBoundsInRoot().top)
        compose.runOnIdle { assertEquals(compositions, lakeCompositions) }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun scrollingWithinTheRetainedReplyDoesNotRemeasureIt() {
        val position = LazyListState()
        val blocks = markdownBlocks((1..24).joinToString("\n\n") { "Line $it" })
        var measures = 0
        val counted = Modifier.layout { measurable, constraints ->
            measures++
            val body = measurable.measure(constraints)
            layout(body.width, body.height) { body.place(0, 0) }
        }
        compose.setContent {
            OkouTheme {
                val height = with(LocalDensity.current) { 80.dp.roundToPx() }
                LazyColumn(Modifier.height(80.dp), state = position, reverseLayout = true) {
                    item {
                        MarkdownBlocks(
                            blocks,
                            MaterialTheme.typography.bodyLarge,
                            "scroll",
                            modifier = counted,
                            measureFromEnd = {
                                MarkdownDemand.Viewport(
                                    height,
                                    position.firstVisibleItemScrollOffset,
                                )
                            },
                        )
                    }
                }
            }
        }
        val tail = compose.onNodeWithText("Line 24")
        tail.assertIsDisplayed()
        compose.onNodeWithText("Line 1").assertDoesNotExist()
        val step = compose.runOnIdle { position.layoutInfo.viewportSize.height.toFloat() }
        val initialMeasures = compose.runOnIdle { measures }
        compose.runOnIdle { position.dispatchRawDelta(step / 2) }
        compose.runOnIdle { assertEquals(initialMeasures, measures) }
        compose.runOnIdle { position.dispatchRawDelta(step / 2) }
        tail.assertIsNotDisplayed()
        val before = compose.runOnIdle { measures }
        compose.runOnIdle { position.dispatchRawDelta(-step) }
        tail.assertIsDisplayed()
        compose.runOnIdle { position.dispatchRawDelta(step) }
        val retained = compose.runOnIdle {
            assertEquals(before, measures)
            position.layoutInfo.visibleItemsInfo.single().size
        }
        compose.runOnIdle { position.dispatchRawDelta(step) }
        compose.runOnIdle {
            assertTrue(position.layoutInfo.visibleItemsInfo.single().size > retained)
        }
    }
}
