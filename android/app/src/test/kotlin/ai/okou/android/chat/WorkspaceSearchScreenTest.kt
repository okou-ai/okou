package ai.okou.android.chat

import ai.okou.android.ComposeRuleFixture
import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouTheme
import ai.okou.android.R
import ai.okou.android.TestMotionDurationScale
import ai.okou.android.TestOkouApplication
import ai.okou.android.advance
import ai.okou.android.advanceFrame
import ai.okou.android.artifacts.ArtifactKind
import ai.okou.android.artifacts.ArtifactPreviewVisit
import ai.okou.android.connectors.ConnectorEntry
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.desc
import ai.okou.android.designsystem.foundations.okouColors
import ai.okou.android.remotedevices.RemoteDeviceItem
import ai.okou.android.resolvePalette
import ai.okou.android.runWithManualClock
import ai.okou.android.state.ChatSearchState
import ai.okou.android.state.SearchResultAnchor
import ai.okou.android.tag
import ai.okou.android.testConfirmedChat
import ai.okou.android.text
import ai.okou.android.textLayoutResult
import ai.okou.android.withKeyboardInput
import ai.okou.android.withTestFontScale
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.width
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant
import kotlin.time.TestTimeSource
import kotlin.time.TimeMark
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

internal abstract class WorkspaceSearchScreenTestFixture : ComposeRuleFixture {
    protected val animationScale = mutableFloatStateOf(1f)
    @get:Rule
    override val compose =
        createAndroidComposeRule<ComponentActivity>(
            ComposeUiTestConfig(TestMotionDurationScale(animationScale)),
        )

    protected fun typeTab(type: String) = tag("search_type_$type")

    protected fun SemanticsNodeInteraction.bounds() = getUnclippedBoundsInRoot()

    protected fun SemanticsNodeInteraction.requestFocus() =
        performSemanticsAction(SemanticsActions.RequestFocus)

    protected fun updateFrame(notify: Boolean = false, block: () -> Unit) {
        compose.runOnIdle {
            block()
            if (notify) Snapshot.sendApplyNotifications()
        }
        advanceFrame()
    }

    protected fun <T> ready(
        rows: List<T> = emptyList(),
        nextCursor: String? = null,
        refresh: SearchRefresh = SearchRefresh.Idle,
    ) = SearchRead.Ready(rows, nextCursor, refresh)

    protected fun <T> readyOf(
        vararg rows: T,
        nextCursor: String? = null,
        refresh: SearchRefresh = SearchRefresh.Idle,
    ) = SearchRead.Ready(rows.toList(), nextCursor, refresh)

    protected fun remoteResults(
        keyword: String,
        messages: SearchRead<SearchMessageHit> = SearchRead.Scheduled,
        artifacts: SearchRead<SearchArtifactHit> = SearchRead.Scheduled,
        messagesReadStartedAt: TimeMark? = null,
    ) = WorkspaceSearchResults(keyword, messages, artifacts, messagesReadStartedAt)

    protected fun connectorHit(
        slug: String,
        name: String,
        description: String,
        category: String = "Tools",
        rank: Long? = null,
    ) = SearchConnectorHit(ConnectorEntry(slug, name, description, category, rank, icon = null))

    protected fun confirmedChat(
        id: String = "chat",
        title: String = "Launch plan",
        date: String = "2026-11-30T00:00:00Z",
    ) = testConfirmedChat(id = id, title = title, sortAt = date)

    protected fun setSearchContent(
        search: ChatSearchState,
        state: () -> ChatListUiState = { ChatListUiState(confirmedAt = 1) },
        focusOnEntry: Boolean = false,
        onClose: () -> Unit = {},
        resolveMessageChats: suspend (Set<String>) -> Set<String> = { it },
        remote: () -> WorkspaceSearchResults? = { null },
        workflowResults: () -> SearchRead<SearchWorkflowHit>? = { null },
        connectorResults: SearchRead<SearchConnectorHit>? = null,
        computerResults: SearchRead<SearchComputerHit>? = null,
        restoreResultFocus: () -> Boolean = { true },
        onOpenWorkflow: ((SearchWorkflowHit) -> Unit)? = null,
        onOpenArtifact: ((String, ArtifactPreviewVisit?) -> Unit)? = null,
        onOpenConnector: ((SearchConnectorHit) -> Unit)? = null,
        onOpenComputer: ((SearchComputerHit) -> Unit)? = null,
        visible: () -> Boolean = { true },
        width: () -> Dp? = { null },
        height: () -> Dp? = { null },
        fontScale: () -> Float? = { null },
        dark: () -> Boolean = { false },
        palette: () -> OkouColorPalette = { OkouColorPalette.DEFAULT },
    ) {
        compose.setContent {
            val render: @Composable () -> Unit = {
                OkouTheme(dark = dark(), palette = palette()) {
                    if (visible()) {
                        val screen: @Composable () -> Unit = {
                            WorkspaceSearchScreen(
                                state = state(),
                                search = search,
                                focusOnEntry = focusOnEntry,
                                onFocused = {},
                                onClose = onClose,
                                onOpen = {},
                                resolveMessageChats = resolveMessageChats,
                                remote = remote(),
                                workflowResults = workflowResults(),
                                connectorResults = connectorResults,
                                computerResults = computerResults,
                                restoreResultFocus = restoreResultFocus(),
                                onOpenWorkflow = onOpenWorkflow,
                                onOpenArtifact = onOpenArtifact,
                                onOpenConnector = onOpenConnector,
                                onOpenComputer = onOpenComputer,
                            )
                        }
                        val w = width()
                        val h = height()
                        if (w != null || h != null) {
                            var modifier: Modifier = Modifier
                            if (w != null) modifier = modifier.width(w)
                            if (h != null) modifier = modifier.height(h)
                            Box(modifier) { screen() }
                        } else {
                            screen()
                        }
                    }
                }
            }
            val scale = fontScale()
            if (scale != null) {
                CompositionLocalProvider(
                    LocalDensity provides Density(LocalDensity.current.density, scale),
                ) {
                    render()
                }
            } else {
                render()
            }
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = TestOkouApplication::class)
internal class WorkspaceSearchPresentationTest : WorkspaceSearchScreenTestFixture() {
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun focusedSearchUsesTheSameMaterialSurfaceAndBounds() {
        val search = ChatSearchState("Launch")
        var closed = false
        setSearchContent(search, onClose = { closed = true })

        val bar = tag("chat_search_bar")
        val barBounds = bar.bounds()
        assertEquals(12.dp + 48.dp + 8.dp, barBounds.left)
        assertEquals(400.dp - 16.dp, barBounds.right)
        assertEquals(48.dp, barBounds.bottom - barBounds.top)
        val field = tag("chat_search_query")
        val bounds = field.bounds()
        assertEquals(barBounds, bounds)
        val okou = okouColors(dark = false)
        fun assertSurface() {
            val pixels = bar.captureToImage().toPixelMap()
            val center = pixels.width / 2
            assertEquals(okou.floatingControlEdge.toArgb(), pixels[center, 0].toArgb())
            assertEquals(okou.floatingControl.toArgb(), pixels[center, pixels.height / 6].toArgb())
        }
        assertSurface()

        field.requestFocus().assertIsFocused()
        assertEquals(bounds, field.bounds())
        assertEquals(barBounds, bar.bounds())
        assertSurface()

        val back = desc("Back").assertIsDisplayed()
        val backBounds = back.bounds()
        assertTrue(backBounds.left >= 12.dp && backBounds.right <= barBounds.left - 8.dp)
        desc("Clear search").performClick()
        assertEquals(barBounds, field.assertIsFocused().bounds())
        back.performClick()
        assertTrue(closed)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun messageMatchStaysVisibleInTwoLinesAtLargeFontScale() {
        val keyword = "发布排期图"
        val content = "背景".repeat(15) + keyword + "已更新"
        val start = content.indexOf(keyword)
        val hit = SearchMessageHit("chat", 23L, content, listOf(start until start + keyword.length))
        val search = ChatSearchState(keyword, type = WorkspaceSearchType.Messages)
        val chat = confirmedChat(title = "Release checklist", date = "2026-11-26T00:00:00Z")
        setSearchContent(
            search,
            state = { ChatListUiState(confirmedAt = 1, threadsByRecency = listOf(chat)) },
            remote = { remoteResults(keyword, readyOf(hit)) },
            width = { 288.dp },
            fontScale = { 2f },
        )

        assertVisibleExcerptMatch(keyword)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun workflowPurposeMatchStaysVisibleInAllAtLargeFontScale() {
        val keyword = "发布排期图"
        val search = ChatSearchState(keyword)
        val lateMatch =
            SearchWorkflowHit(
                id = "release-review",
                name = "release-review",
                displayName = "上线复核",
                description = "背景".repeat(30) + keyword + "已更新",
                canUse = true,
            )
        val ordinaryPurpose = "汇总上线待办"
        val titleMatch =
            SearchWorkflowHit(
                id = "release-plan",
                name = "release-plan",
                displayName = keyword,
                description = ordinaryPurpose,
                canUse = true,
            )
        setSearchContent(
            search,
            workflowResults = { readyOf(lateMatch, titleMatch) },
            onOpenWorkflow = {},
            width = { 288.dp },
            fontScale = { 2f },
        )

        assertVisibleExcerptMatch(keyword, contains = "已更新")
        text(ordinaryPurpose, useUnmergedTree = true).assertIsDisplayed()
    }

    private fun assertVisibleExcerptMatch(keyword: String, contains: String = keyword) {
        val layout =
            compose
                .onNode(
                    hasText(contains, substring = true) and
                        hasAnyAncestor(hasTestTag("chat_search_results")),
                    useUnmergedTree = true,
                )
                .textLayoutResult()
        val text = layout.layoutInput.text
        val match = text.text.indexOf(keyword)
        assertTrue(layout.lineCount in 1..2)
        assertTrue(
            "Expected the keyword in the visible excerpt",
            match >= 0 &&
                match + keyword.length <=
                    layout.getLineEnd(layout.lineCount - 1, visibleEnd = true),
        )
        // A result's snippet: iOS Subheadline (bodyMedium, 15 sp at the 1.3 ratio).
        assertEquals(15.sp, layout.layoutInput.style.fontSize)
        assertEquals(19.5.sp, layout.layoutInput.style.lineHeight)
        val style = text.spanStyles.single()
        assertEquals(match, style.start)
        assertEquals(match + keyword.length, style.end)
        assertEquals(FontWeight.Bold, style.item.fontWeight)
        assertEquals(
            resolvePalette(OkouColorPalette.DEFAULT, false).onSurface,
            style.item.color,
        )
    }

    /** The results' own node with [label], not the chip that names the same category. */
    private fun inResults(label: String) =
        compose.onNode(
            hasText(label) and hasAnyAncestor(hasTestTag("chat_search_results")),
            useUnmergedTree = true,
        )

    private fun row(label: String) = compose.onNode(hasText(label) and hasClickAction())

    @Test
    fun blankAllListsOnlyRecentChatsAndItsChipsReachEveryCatalog() {
        val search = ChatSearchState()
        val chats = listOf(confirmedChat("release", "Release checklist"), confirmedChat())
        val selected = mutableListOf<String>()
        compose.setContent {
            OkouTheme(false) {
                WorkspaceSearchScreen(
                    state = ChatListUiState(confirmedAt = 1, threadsByRecency = chats),
                    search = search,
                    focusOnEntry = true,
                    onOpen = {},
                    recentlyOpened = listOf("chat"),
                    onOpenWorkflow = {},
                    onOpenArtifact = { _, _ -> },
                    onOpenConnector = {},
                    onOpenComputer = {},
                    onSelectType = {
                        selected += it.name
                        true
                    },
                )
            }
        }
        val results = tag("chat_search_results").bounds()
        val heading = inResults("Recent chats").assertIsDisplayed().bounds()
        assertEquals(8.dp, heading.top - results.top)
        assertEquals(8.dp, row("Launch plan").bounds().top - heading.bottom)
        text("Release checklist").assertDoesNotExist()

        val field = tag("chat_search_query").assertIsFocused()
        val catalogs = listOf("Workflows", "Artifacts", "Connectors", "Computers")
        for (type in catalogs) {
            typeTab(type).performScrollTo().performClick().assertIsSelected()
            field.assertIsNotFocused()
            inResults("Recent chats").assertDoesNotExist()
            typeTab("All").performScrollTo().performClick()
            inResults("Recent chats").assertIsDisplayed()
        }
        assertEquals(catalogs.flatMap { listOf(it, "All") }, selected)

        field.requestFocus().performTextInput("release")
        inResults("Recent chats").assertDoesNotExist()
        text("Release checklist").assertIsDisplayed()
        desc("Clear search").performClick()
        inResults("Recent chats").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "b+zh+Hans-w320dp-h800dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun darkEmptyStateAtTwoHundredPercentFitsLocalizedText() =
        withTestFontScale(2f, recreate = { compose.activityRule.scenario.recreate() }) {
            assertEquals(2f, compose.activity.resources.configuration.fontScale, 0f)
            val search = ChatSearchState("发布", type = WorkspaceSearchType.Messages)
            setSearchContent(
                search,
                remote = { remoteResults("发布", messages = ready()) },
                width = { 320.dp },
                dark = { true },
            )
            val labels =
                listOf(
                    UiR.string.chat_search_no_results,
                    R.string.chat_search_no_results_messages,
                    R.string.chat_search_all_types,
                )
            val bounds = labels.map { id ->
                val label = compose.activity.getString(id)
                val node = text(label, useUnmergedTree = true).assertIsDisplayed()
                val layout = node.textLayoutResult()
                assertFalse("$label overflowed vertically", layout.didOverflowHeight)
                for (line in 0 until layout.lineCount) {
                    assertFalse("$label was ellipsized", layout.isLineEllipsized(line))
                    assertTrue(
                        "$label extends beyond its measured text bounds",
                        layout.getLineRight(line) - layout.getLineLeft(line) <=
                            layout.size.width + 1f,
                    )
                }
                val visible = node.fetchSemanticsNode().boundsInRoot
                assertEquals("$label was clipped", layout.size.width.toFloat(), visible.width, 1f)
                assertEquals("$label was clipped", layout.size.height.toFloat(), visible.height, 1f)
                node.bounds()
            }
            assertTrue(bounds.all { it.left >= 16.dp && it.right <= 304.dp })
            assertTrue(bounds.zipWithNext().all { (a, b) -> a.bottom <= b.top })
        }

    @Test
    fun categoriesFollowTheIosOrderBeforeTheAndroidOnlyOnes() {
        assertEquals(
            listOf("All", "Chats", "Messages", "Workflows", "Artifacts", "Connectors", "Computers"),
            WorkspaceSearchType.entries.map { it.name },
        )
        setSearchContent(ChatSearchState())
        val lefts = WorkspaceSearchType.entries.map { typeTab(it.name).bounds().left }
        assertEquals(lefts.sorted(), lefts)
    }

    @Test
    fun messageHitsMergeIntoOneRowPerChatWithItsDateAndMatchCount() {
        val search = ChatSearchState("Launch", type = WorkspaceSearchType.Messages)
        val sentAt = Instant.parse("2024-03-05T12:00:00Z").toEpochMilliseconds()
        fun hit(chat: String, sequence: Long, content: String) =
            SearchMessageHit(chat, sequence, content, listOf(0..5), sentAt = sentAt)
        val hits =
            listOf(
                hit("plan", 9L, "Launch is on Friday"),
                hit("notes", 4L, "Launch notes attached"),
                hit("plan", 3L, "Launch budget"),
                hit("plan", 1L, "Launch kickoff"),
            )
        val chats = listOf(confirmedChat("notes", "Weekly notes"), confirmedChat("plan", "Plan"))
        var opened: SearchMessageHit? = null
        compose.setContent {
            OkouTheme(false) {
                WorkspaceSearchScreen(
                    state = ChatListUiState(confirmedAt = 1, threadsByRecency = chats),
                    search = search,
                    onOpen = {},
                    remote = remoteResults("Launch", ready(hits)),
                    onOpenMessage = { opened = it },
                )
            }
        }

        inResults("Launch budget").assertDoesNotExist()
        inResults("Mar 5, 2024 · 3 matches").assertIsDisplayed()
        inResults("Mar 5, 2024").assertIsDisplayed()
        assertTrue(row("Plan").bounds().bottom <= row("Weekly notes").bounds().top)
        inResults("Messages")
            .assert(
                SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Results: 4"),
            )
        val metadata = inResults("Mar 5, 2024").textLayoutResult().layoutInput.style
        assertEquals(12.sp, metadata.fontSize)
        row("Plan").performClick()
        assertEquals(hits.first(), opened)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun rowsShareOneTextEdgeAndDivideOnlyInsideTheirGroup() {
        val search = ChatSearchState("Launch")
        setSearchContent(
            search,
            state = {
                ChatListUiState(
                    confirmedAt = 1,
                    threadsByRecency =
                        listOf(confirmedChat(), confirmedChat("second", "Launch retro")),
                )
            },
            remote = {
                remoteResults(
                    "Launch",
                    readyOf(SearchMessageHit("chat", 2L, "The Launch brief", listOf(4..9))),
                    readyOf(
                        SearchArtifactHit("file", "Launch file", ArtifactKind.File),
                        SearchArtifactHit("site", "Launch site", ArtifactKind.Website),
                    ),
                )
            },
            onOpenArtifact = { _, _ -> },
        )

        for (label in listOf("Launch retro", "The Launch brief", "Launch file", "Launch site")) {
            assertEquals(label, 48.dp, inResults(label).bounds().left)
        }
        for (heading in listOf("Chats", "Messages", "Artifacts")) {
            assertEquals(heading, 16.dp, inResults(heading).bounds().left)
        }
        fun pixels(label: String) = row(label).captureToImage().toPixelMap()
        fun divided(label: String): Boolean {
            val row = pixels(label)
            // Clear of the text, left of the divider's 16 dp end.
            val x = row.width - row.width / 8
            return row[x, row.height - 1] != row[x, 1]
        }
        val second = compose.onAllNodes(hasText("Launch retro") and hasClickAction())[0]
        assertTrue("A divider separates two files", divided("Launch file"))
        assertFalse("The last file ends its group", divided("Launch site"))
        assertTrue("The last chat ends its group", second.bounds().bottom > 0.dp)
        assertFalse("The last chat ends its group", divided("Launch retro"))

        // The two kinds do not share one glyph.
        fun glyph(label: String): List<Int> {
            val row = pixels(label)
            val scale = row.width / 400
            return (16 * scale until 36 * scale).flatMap { x ->
                (0 until row.height / 2).map { y -> row[x, y].toArgb() }
            }
        }
        assertTrue(glyph("Launch file").distinct().size > 1)
        assertTrue(glyph("Launch file") != glyph("Launch site"))
    }

    @Test
    fun countsArriveInTheHeadingsWithoutMovingTheChips() {
        val search = ChatSearchState("Launch")
        var artifacts by mutableStateOf<SearchRead<SearchArtifactHit>>(SearchRead.Scheduled)
        setSearchContent(
            search,
            state = {
                ChatListUiState(confirmedAt = 1, threadsByRecency = listOf(confirmedChat()))
            },
            remote = { remoteResults("Launch", ready(), artifacts) },
            onOpenArtifact = { _, _ -> },
        )
        fun chips() = WorkspaceSearchType.entries.map { typeTab(it.name).bounds() }
        val before = chips()
        inResults("Chats")
            .assert(
                SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Results: 1"),
            )
        compose.runOnIdle {
            artifacts =
                ready(
                    List(5) { SearchArtifactHit("file-$it", "Launch $it", ArtifactKind.File) },
                    nextCursor = "next",
                )
        }
        inResults("Artifacts")
            .assert(
                SemanticsMatcher.expectValue(
                    SemanticsProperties.StateDescription,
                    "At least 5 results",
                ),
            )
        assertEquals(before, chips())
    }

    @Test
    fun blankMessagesCentersTheSharedEmptyState() {
        val search = ChatSearchState(type = WorkspaceSearchType.Messages)
        setSearchContent(search)

        val viewport = tag("chat_search_results").bounds()
        val art = tag("content-empty-illustration").assertIsDisplayed().bounds()
        assertEquals(52f, (art.right - art.left).value, 1f)
        assertEquals(200f, ((art.left + art.right) / 2).value, 1f)
        val title = text("Search messages").assertIsDisplayed().bounds()
        assertTrue(title.top > art.bottom)
        assertTrue(art.top - viewport.top > 100.dp)
        text("Find a message by any word in it.").assertIsDisplayed()
        text("Search all types").assertDoesNotExist()
    }

    @Test
    fun aLateResultDoesNotTakeFocusFromTheSearchField() {
        val search = ChatSearchState("Release", type = WorkspaceSearchType.All)
        val hit = SearchArtifactHit("report", "Release report", ArtifactKind.File)
        var artifacts by mutableStateOf<SearchRead<SearchArtifactHit>>(SearchRead.Loading)
        search.returnToResult("artifact:report", InputMode.Touch)
        setSearchContent(
            search,
            remote = { remoteResults("Release", artifacts = artifacts) },
            onOpenArtifact = { _, _ -> },
        )

        val input = tag("chat_search_query")
        compose.runOnIdle { checkNotNull(search.returnFocus.pending) }
        input.requestFocus().assertIsFocused()
        compose.runOnIdle { artifacts = readyOf(hit) }

        text(hit.title).assertIsDisplayed()
        input.assertIsFocused()
    }

    @Test
    fun draggingSearchResultsDiscardsThePendingAnchorAndLateArtifactReturn() {
        val anchor = SearchResultAnchor("artifact:report", offset = 0, index = 7)
        val search = ChatSearchState("Release", anchor = anchor)
        search.returnToResult(anchor.key, InputMode.Touch)
        val chats = (1..2).map { confirmedChat("chat-$it", "Release chat $it") }
        val messages =
            (1..2).map {
                SearchMessageHit("chat-$it", it.toLong(), "Release note $it", listOf(0..6))
            }
        val hit = SearchArtifactHit("report", "Release report", ArtifactKind.File)
        var artifacts by mutableStateOf<SearchRead<SearchArtifactHit>>(SearchRead.Loading)
        setSearchContent(
            search,
            state = { ChatListUiState(confirmedAt = 1, threadsByRecency = chats) },
            remote = {
                remoteResults("Release", messages = ready(messages), artifacts = artifacts)
            },
            onOpenArtifact = { _, _ -> },
            height = { 320.dp },
        )

        compose.runOnIdle { search.position.requestScrollToItem(1) }
        compose.runOnIdle {
            assertTrue(search.position.canScrollBackward)
            assertEquals(anchor, search.pendingAnchor)
        }
        tag("chat_search_results").performTouchInput { swipeDown() }
        compose.runOnIdle {
            assertTrue(!search.position.canScrollBackward)
            artifacts = readyOf(hit)
        }
        text("Release chat 1").assertIsDisplayed().assertIsNotFocused()
        compose.runOnIdle {
            assertTrue(!search.position.canScrollBackward)
            assertTrue(search.returnFocus.pending == null && search.pendingAnchor == null)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h360dp")
    fun touchReturnToADelayedArtifactRestoresOffsetWithoutFocus() {
        val search = ChatSearchState("Release", type = WorkspaceSearchType.All)
        val chats = (1..3).map { confirmedChat("chat-$it", "Release chat $it") }
        val messages =
            (1..3).map {
                SearchMessageHit("chat-$it", it.toLong(), "Release note $it", listOf(0..6))
            }
        val workflows =
            (1..3).map {
                SearchWorkflowHit("wf-$it", "release-$it", "Release workflow $it", null, true)
            }
        val hits =
            (1..3).map {
                SearchArtifactHit("artifact-$it", "Release brief $it", ArtifactKind.File)
            }
        val connectors =
            (1..3).map {
                connectorHit(
                    "conn-$it",
                    "Release connector $it",
                    "Connector $it",
                    rank = it.toLong(),
                )
            }
        val opened = hits[1]
        var artifacts by mutableStateOf<SearchRead<SearchArtifactHit>>(ready(hits))
        var previewOpen by mutableStateOf(false)
        setSearchContent(
            search,
            state = { ChatListUiState(confirmedAt = 1, threadsByRecency = chats) },
            remote = {
                remoteResults("Release", messages = ready(messages), artifacts = artifacts)
            },
            workflowResults = { ready(workflows) },
            connectorResults = ready(connectors),
            onOpenWorkflow = {},
            onOpenArtifact = { _, _ -> previewOpen = true },
            onOpenConnector = {},
            visible = { !previewOpen },
        )

        compose.runOnIdle { search.position.requestScrollToItem(12, scrollOffset = 16) }
        val row = text(opened.title).assertIsDisplayed()
        val originalBounds = row.bounds()
        row.performClick()
        compose.runOnIdle {
            artifacts = SearchRead.Loading
            previewOpen = false
        }
        row.assertDoesNotExist()
        compose.runOnIdle { artifacts = ready(hits) }

        row.assertIsDisplayed().assertIsNotFocused()
        compose.runOnIdle { assertTrue(search.returnFocus.pending == null) }
        assertEquals(originalBounds, row.bounds())
    }

    @Test
    fun returningFromARemovedArtifactFocusesTheNearestArtifactResult() = compose.withKeyboardInput {
        val search = ChatSearchState("Release", type = WorkspaceSearchType.All)
        val first = SearchArtifactHit("plan", "Release plan", ArtifactKind.File)
        val opened = SearchArtifactHit("report", "Release report", ArtifactKind.File)
        val next = SearchArtifactHit("website", "Release website", ArtifactKind.Website)
        var artifacts by mutableStateOf(listOf(first, opened, next))
        var previewOpen by mutableStateOf(false)
        setSearchContent(
            search,
            remote = { remoteResults("Release", artifacts = ready(artifacts)) },
            restoreResultFocus = { !previewOpen },
            onOpenArtifact = { _, _ -> previewOpen = true },
        )

        text(opened.title).performClick()
        compose.runOnIdle {
            artifacts = listOf(first, next)
            previewOpen = false
        }

        text(opened.title).assertDoesNotExist()
        text(next.title).assertIsDisplayed().assertIsFocused()
        tag("chat_search_query").assertTextContains("Release")
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = TestOkouApplication::class)
internal class WorkspaceSearchScreenTest : WorkspaceSearchScreenTestFixture() {
    @Test
    fun allScopeShowsConnectorsAndKeepsOnePlaceholderForEveryTab() {
        val search = ChatSearchState("Git")
        var openedConnector: SearchConnectorHit? = null
        val connector = connectorHit("github", "GitHub", "Code hosting", category = "Developer")
        setSearchContent(
            search,
            remote = {
                remoteResults(
                    "Git",
                    messages = SearchRead.Failed,
                    artifacts =
                        readyOf(
                            SearchArtifactHit("file", "Git notes", ArtifactKind.File),
                            nextCursor = "next",
                        ),
                )
            },
            workflowResults = {
                readyOf(
                    SearchWorkflowHit("shared", "git-sync", "Git sync", null, true),
                    SearchWorkflowHit(
                        "personal",
                        "git",
                        "Personal Git",
                        null,
                        true,
                        personal = true,
                    ),
                )
            },
            connectorResults = readyOf(connector),
            onOpenArtifact = { _, _ -> },
            onOpenWorkflow = {},
            onOpenConnector = { openedConnector = it },
        )

        compose
            .onNode(
                hasText("Top match") and hasAnyAncestor(hasTestTag("chat_search_results")),
                useUnmergedTree = true,
            )
            .assertIsDisplayed()
        text("GitHub").assertIsDisplayed().performClick()
        text("Connector").assertIsDisplayed()
        text("Personal Git").assertIsDisplayed()
        fun heading(label: String) =
            compose.onNode(
                hasText(label) and hasAnyAncestor(hasTestTag("chat_search_results")),
                useUnmergedTree = true,
            )
        desc("View all Artifacts").performScrollTo().assertIsDisplayed()
        heading("Artifacts")
            .assert(
                SemanticsMatcher.expectValue(
                    SemanticsProperties.StateDescription,
                    "At least 1 results",
                ),
            )
        // A promoted match still counts in its own kind's heading.
        heading("Workflows")
            .assert(
                SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Results: 2"),
            )
        heading("Messages").assertDoesNotExist()
        assertEquals(connector, openedConnector)

        compose.runOnIdle { search.clearQuery() }
        for (type in WorkspaceSearchType.entries) {
            typeTab(type.name).performScrollTo().performClick()
            text("Search").assertIsDisplayed()
        }
    }

    @Test
    fun topMatchesDistinguishAndroidPhonesFromComputers() {
        val phone =
            SearchComputerHit(
                RemoteDeviceItem(
                    "phone",
                    "Work Pixel",
                    accessAllowed = false,
                    isAndroidHost = true,
                ),
            )
        val computer = SearchComputerHit(RemoteDeviceItem("mac", "Work Mac", accessAllowed = false))
        var opened: SearchComputerHit? = null
        setSearchContent(
            ChatSearchState("Work"),
            remote = { remoteResults("Work", messages = ready()) },
            computerResults = readyOf(phone, computer),
            onOpenComputer = { opened = it },
        )

        text("Work Mac").assertIsDisplayed().assertTextContains("Computer")
        text("Work Pixel").assertIsDisplayed().assertTextContains("Android").performClick()
        assertEquals(phone, opened)
    }

    @Test
    fun blankMessagesFocusesSearchWhileOtherChipsAndUserScrollDismissFocus() {
        val search = ChatSearchState()
        val chats = List(12) { index -> confirmedChat("chat-$index", "Thread $index") }
        setSearchContent(
            search,
            state = { ChatListUiState(confirmedAt = 1, threadsByRecency = chats) },
            focusOnEntry = true,
            width = { 400.dp },
            height = { 320.dp },
        )

        val query = tag("chat_search_query").assertIsFocused()

        tag("chat_search_results").performTouchInput { swipeUp() }
        query.assertIsNotFocused()

        typeTab("Messages").performScrollTo().performClick()
        query.assertIsFocused()

        typeTab("Chats").performScrollTo().performClick()
        query.assertIsNotFocused()

        typeTab("Messages").performScrollTo().performClick()
        query.assertIsFocused()

        typeTab("Workflows").performScrollTo().performClick()
        query.assertIsNotFocused()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun shortcutsKeepTheKeywordAndMoveFocusToTheDestinationFilter() = compose.withKeyboardInput {
        val search = ChatSearchState("Launch")
        val chats = List(5) { confirmedChat("chat-$it", "Archive note $it") }
        val messages =
            List(5) {
                SearchMessageHit("chat-$it", it.toLong(), "Launch message $it", listOf(0..5))
            }
        val artifacts =
            List(5) { SearchArtifactHit("file-$it", "Launch file $it", ArtifactKind.File) }
        setSearchContent(
            search,
            state = { ChatListUiState(confirmedAt = 1, threadsByRecency = chats) },
            remote = {
                val keyword = search.keyword
                remoteResults(
                    keyword,
                    messages = ready(messages.filter { it.content.contains(keyword) }),
                    artifacts = ready(artifacts.filter { it.title.contains(keyword) }),
                )
            },
            onOpenArtifact = { _, _ -> },
            width = { 240.dp },
        )

        val all = typeTab("All")
        val messagesTab = typeTab("Messages")
        val artifactTab = typeTab("Artifacts")
        val query = tag("chat_search_query")
        assertTrue(artifactTab.bounds().right > 224.dp)
        val row =
            compose.onNode(hasText("Launch message 1") and hasClickAction()).assertIsDisplayed()
        val title =
            compose.onNode(
                hasText("Archive note 1") and hasAnyAncestor(hasTestTag("chat_search_results")),
                useUnmergedTree = true,
            )
        // Plain full-width rows; the glyph shares the chips' 16 dp edge, 32 dp before the title.
        assertEquals(tag("chat_search_results").bounds().left, row.bounds().left)
        assertEquals(all.bounds().left + 32.dp, title.bounds().left)
        text("Launch message 2").assertDoesNotExist()
        val viewAllArtifacts = desc("View all Artifacts").performScrollTo()
        val actionBounds = viewAllArtifacts.bounds()
        val resultsBounds = tag("chat_search_results").bounds()
        val actionLabel =
            compose.onNode(
                hasText("View all") and hasAnyAncestor(hasContentDescription("View all Artifacts")),
                useUnmergedTree = true,
            )
        // The label, not its press area, ends on the page's 16 dp edge.
        assertEquals(16f, (resultsBounds.right - actionLabel.bounds().right).value, 0.5f)
        assertTrue(actionBounds.bottom - actionBounds.top >= 48.dp)
        assertTrue(actionBounds.right - actionBounds.left >= 48.dp)
        fun assertDefaultActionTypography(node: SemanticsNodeInteraction) {
            val style = node.textLayoutResult().layoutInput.style
            assertEquals(
                resolvePalette(OkouColorPalette.DEFAULT, dark = false).primary,
                style.color,
            )
            // A compact text button's label: iOS Subheadline semibold (15 sp at the 1.3 ratio).
            assertEquals(15.sp, style.fontSize)
            assertEquals(19.5.sp, style.lineHeight)
            assertEquals(FontWeight.SemiBold, style.fontWeight)
        }
        viewAllArtifacts.performClick()
        query.assertTextContains("Launch")
        artifactTab.assertIsSelected().assertIsFocused()
        assertTrue(artifactTab.bounds().right <= 224.dp)

        compose.runOnIdle { search.selectType(WorkspaceSearchType.All) }
        val viewAllMessages = desc("View all Messages").performScrollTo()
        val viewAllMessagesLabel =
            compose.onAllNodes(hasText("View all"), useUnmergedTree = true)[0]
        assertDefaultActionTypography(viewAllMessagesLabel)
        viewAllMessages.performClick()
        query.assertTextContains("Launch")
        messagesTab.assertIsSelected().assertIsFocused()
        text("Launch message 4", useUnmergedTree = true).assertIsDisplayed()

        compose.runOnIdle { search.restoreQuery("Missing") }
        text("No results").assertIsDisplayed()
        assertDefaultActionTypography(text("Search all types", useUnmergedTree = true))
        val recover = compose.onNode(hasText("Search all types") and hasClickAction())
        val recoveryBounds = recover.bounds()
        assertTrue(recoveryBounds.bottom - recoveryBounds.top >= 48.dp)
        assertTrue(recoveryBounds.right - recoveryBounds.left >= 48.dp)
        recover.performClick()
        query.assertTextContains("Missing")
        all.assertIsSelected().assertIsFocused()
        assertEquals(16.dp, all.bounds().left)
        text("No results").assertIsDisplayed()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun aKeyboardFocusedFilterStaysVisibleWhenThePaneNarrows() = compose.withKeyboardInput {
        val search = ChatSearchState()
        var width by mutableStateOf(280.dp)
        setSearchContent(search, width = { width })

        val all = typeTab("All")
        val artifactTab = typeTab("Artifacts")
        all.requestFocus()
        artifactTab.requestFocus().assertIsFocused()
        assertTrue(artifactTab.bounds().right <= 264.dp)
        typeTab("Connectors").performScrollTo().assertIsDisplayed()
        val connectorLayout = text("Connectors", useUnmergedTree = true).textLayoutResult()
        assertEquals(1, connectorLayout.lineCount)
        assertEquals("Connectors".length, connectorLayout.getLineEnd(0, visibleEnd = true))
        assertTrue(connectorLayout.size.width >= connectorLayout.multiParagraph.maxIntrinsicWidth)
        artifactTab.requestFocus().assertIsFocused()
        compose.runOnIdle { width = 256.dp }
        all.assertIsSelected()
        artifactTab.assertIsFocused()
        assertTrue(artifactTab.bounds().right <= 240.dp)

        all.requestFocus()
        val workflowTab = typeTab("Workflows")
        workflowTab.requestFocus().assertIsFocused()
        val end = workflowTab.bounds().right
        assertTrue("The focused filter ends inside the fade at $end", end <= 240.dp)
    }

    @Test
    fun groupSpacingDependsOnTheDisplayedGroups() {
        val search = ChatSearchState("Launch")
        val chat = confirmedChat(date = "2026-11-13T00:00:00Z")
        var chats by mutableStateOf(emptyList<ConfirmedChat>())
        setSearchContent(
            search,
            state = { ChatListUiState(confirmedAt = 1, threadsByRecency = chats) },
            remote = {
                remoteResults(
                    "Launch",
                    messages = ready(),
                    artifacts =
                        readyOf(SearchArtifactHit("file", "Launch brief", ArtifactKind.File)),
                )
            },
            onOpenArtifact = { _, _ -> },
        )

        val results = hasAnyAncestor(hasTestTag("chat_search_results"))
        val firstArtifactHeading = compose.onNode(hasText("Artifacts") and results)
        val firstHeadingBounds = firstArtifactHeading.bounds()
        val resultsTop = tag("chat_search_results").bounds().top
        val filterTouchBottom =
            with(compose.density) {
                typeTab("All").fetchSemanticsNode().touchBoundsInRoot.bottom.toDp()
            }
        assertEquals(filterTouchBottom, resultsTop)
        assertEquals(8.dp, firstHeadingBounds.top - resultsTop)

        compose.runOnIdle { chats = listOf(chat) }
        val firstChatHeading = compose.onNode(hasText("Chats") and results)
        assertEquals(firstHeadingBounds.top, firstChatHeading.bounds().top)
        val chatRow = compose.onNode(hasText("Launch plan") and hasClickAction()).bounds()
        val chatTitle = text("Launch plan", useUnmergedTree = true).bounds()
        assertEquals(56.dp, chatRow.bottom - chatRow.top)
        assertEquals(48.dp, chatTitle.left - chatRow.left)
        assertEquals(16.dp, firstChatHeading.bounds().left)
        assertEquals(8.dp, chatRow.top - firstChatHeading.bounds().bottom)
        assertEquals(12.dp, firstArtifactHeading.bounds().top - chatRow.bottom)
        val artifact = compose.onNode(hasText("Launch brief") and hasClickAction()).bounds()
        assertTrue(artifact.bottom - artifact.top >= 72.dp)
    }

    @Test
    fun unavailableResultsReplaceTheLoadingRowAndPreserveSearchConditions() {
        val search = ChatSearchState("Missing")
        var chats by mutableStateOf(ChatListUiState(listPhase = ChatReadPhase.Loading))
        var remote by
            mutableStateOf(
                remoteResults(
                    "Missing",
                    messages = SearchRead.Failed,
                    artifacts = SearchRead.Failed,
                ),
            )
        var workflows by mutableStateOf<SearchRead<SearchWorkflowHit>>(SearchRead.Failed)
        setSearchContent(
            search,
            state = { chats },
            remote = { remote },
            workflowResults = { workflows },
            onOpenWorkflow = {},
            onOpenArtifact = { _, _ -> },
        )

        val failure = text("Couldn’t load")
        val retry = text(compose.activity.getString(UiR.string.okou_retry))
        val partial = tag("chat_search_feedback")
        val all = typeTab("All")
        val query = tag("chat_search_query")
        advance(280)
        text("Loading chats…").assertIsDisplayed()
        failure.assertDoesNotExist()

        compose.runOnIdle {
            chats = ChatListUiState(listReadFailure = ChatListReadFailure.NeedsRetry)
        }
        failure
            .assertIsDisplayed()
            .assert(
                SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite),
            )
        retry.assertDoesNotExist()
        text("Loading chats…").assertDoesNotExist()
        partial.assertDoesNotExist()

        compose.runOnIdle { chats = ChatListUiState(confirmedAt = 1) }
        failure.assertIsDisplayed()
        text("No results").assertDoesNotExist()
        all.assertIsSelected()
        query.assertTextContains("Missing")

        compose.runOnIdle {
            chats = chats.copy(listReadFailure = ChatListReadFailure.NeedsRetry)
        }
        typeTab("Chats").performClick()
        text("Try another search.").assertDoesNotExist()
        partial.assertDoesNotExist()
        compose.runOnIdle {
            chats = chats.copy(listReadFailure = null)
            remote = remoteResults("Missing", messages = ready(), artifacts = ready())
        }
        text("Try another search.").assertIsDisplayed()
        partial.assertDoesNotExist()
        compose.runOnIdle { workflows = ready() }
        all.performClick()
        text("No results").assertIsDisplayed()
        query.assertTextContains("Missing")

        val emptyMessages = text("Recent messages may take time to appear in search.")
        val emptyArt = tag("content-empty-illustration")
        val loading = text("Searching messages…")
        compose.runOnIdle {
            remote = remote.copy(messages = ready(refresh = SearchRefresh.Scheduled))
        }
        typeTab("Messages").performClick()
        advance(320)
        emptyMessages.assertDoesNotExist()
        emptyArt.assertDoesNotExist()
        loading.assertDoesNotExist()
        compose.runOnIdle {
            remote = remote.copy(messages = ready(refresh = SearchRefresh.Reading))
        }
        emptyMessages.assertDoesNotExist()
        advance(280)
        loading
            .assertIsDisplayed()
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo))
        compose.runOnIdle {
            remote = remote.copy(messages = ready(refresh = SearchRefresh.Failed))
        }
        emptyMessages.assertDoesNotExist()
        failure.assertIsDisplayed()
        partial.assertDoesNotExist()
        loading.assertDoesNotExist()

        typeTab("Chats").performClick()
        partial.assertDoesNotExist()
        typeTab("Messages").performClick()
        failure.assertIsDisplayed()

        compose.runOnIdle { remote = remote.copy(messages = ready()) }
        emptyMessages.assertIsDisplayed()
        emptyArt.assertIsDisplayed()
        partial.assertDoesNotExist()
        compose.runOnIdle {
            remote = remote.copy(messages = ready(refresh = SearchRefresh.Reading))
        }
        // A young refresh keeps the confirmed empty state; once it shows, it stands in its place.
        loading.assertDoesNotExist()
        emptyMessages.assertIsDisplayed()
        emptyArt.assertIsDisplayed()
        advance(280)
        loading.assertIsDisplayed()
        emptyMessages.assertDoesNotExist()
        emptyArt.assertDoesNotExist()
        failure.assertDoesNotExist()
        compose.runOnIdle {
            remote = remote.copy(messages = ready(refresh = SearchRefresh.Failed))
        }
        emptyMessages.assertDoesNotExist()
        emptyArt.assertDoesNotExist()
        failure.assertIsDisplayed()
        partial.assertDoesNotExist()
        loading.assertDoesNotExist()
        typeTab("Messages").assertIsSelected()
        query.assertTextContains("Missing")

        compose.runOnIdle { remote = remote.copy(messages = ready()) }
        emptyMessages.assertIsDisplayed()
        failure.assertDoesNotExist()
        compose.runOnIdle { remote = remote.copy(messages = SearchRead.AccessLost) }
        emptyMessages.assertDoesNotExist()
        partial.assertDoesNotExist()
    }

    @Test
    fun coldRemoteReadSkipsFeedbackWhenTheResponseIsFast() {
        val readClock = TestTimeSource()
        val origin = readClock.markNow()
        val search =
            ChatSearchState(
                "Launch",
                type = WorkspaceSearchType.Messages,
                uptimeMillis = { origin.elapsedNow().inWholeMilliseconds },
            )
        var startedAt by mutableStateOf<TimeMark?>(null)
        var messages by mutableStateOf<SearchRead<SearchMessageHit>>(SearchRead.Scheduled)
        setSearchContent(
            search,
            remote = { remoteResults(search.keyword, messages, messagesReadStartedAt = startedAt) },
        )

        val loading = text("Searching messages…")
        val empty = text("No results")
        advance(320)
        loading.assertDoesNotExist()
        empty.assertDoesNotExist()

        compose.runOnIdle {
            startedAt = readClock.markNow()
            messages = SearchRead.Loading
        }
        advance(96)
        loading.assertDoesNotExist()
        compose.runOnIdle {
            messages = ready()
            startedAt = null
        }
        empty.assertIsDisplayed()
        advance(280)
        loading.assertDoesNotExist()

        compose.runOnIdle {
            search.restoreQuery("Later")
            readClock += 300.milliseconds
            startedAt = readClock.markNow()
            messages = SearchRead.Loading
        }
        loading.assertDoesNotExist()
        empty.assertDoesNotExist()
        advance(280)
        loading.assertIsDisplayed()
    }

    @Test
    fun aLateMountKeepsTheDeadlineAndATypeChangeRestartsFeedbackForAnActiveRead() {
        animationScale.floatValue = 0f
        val readClock = TestTimeSource()
        val startedAt = readClock.markNow()
        val search =
            ChatSearchState(
                "Launch",
                type = WorkspaceSearchType.Messages,
                uptimeMillis = { startedAt.elapsedNow().inWholeMilliseconds },
            )
        val chat = confirmedChat()
        var remote by
            mutableStateOf(
                remoteResults(
                    "Launch",
                    messages = SearchRead.Retrying,
                    messagesReadStartedAt = startedAt,
                ),
            )
        readClock += 260.milliseconds
        compose.runWithManualClock {
            setSearchContent(
                search,
                state = { ChatListUiState(confirmedAt = 1, threadsByRecency = listOf(chat)) },
                remote = { remote },
            )
            advanceFrame()
            val feedback = text("Searching messages…")
            feedback.assertIsDisplayed()

            updateFrame(notify = true) { search.selectType(WorkspaceSearchType.All) }
            typeTab("All").assertIsSelected()
            feedback.assertDoesNotExist()
            advance(192)
            text("Launch plan").assertIsDisplayed()
            feedback.assertDoesNotExist()
            advance(128)
            feedback.assertIsDisplayed()

            val all = typeTab("All")
            val chats = typeTab("Chats")
            val selectAll =
                checkNotNull(all.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
            val selectChats =
                checkNotNull(chats.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
            updateFrame(notify = true) {
                readClock += 320.milliseconds
                // Dispatch both actions before the results have another frame.
                assertTrue(selectChats())
                assertTrue(selectAll())
            }
            all.assertIsSelected()
            text("Launch plan").assertIsDisplayed()
            feedback.assertDoesNotExist()
            advance(192)
            feedback.assertDoesNotExist()
            advance(128)
            feedback.assertIsDisplayed()

            updateFrame(notify = true) {
                readClock += 320.milliseconds
                search.restoreQuery("Replacement")
                remote =
                    remoteResults(
                        "Replacement",
                        messages = SearchRead.Loading,
                        messagesReadStartedAt = readClock.markNow(),
                    )
            }
            feedback.assertDoesNotExist()
            advance(320)
            feedback.assertIsDisplayed()
        }
    }

    @Test
    fun chatListRetryProgressWaitsAfterAFilterChangeWithLocalMatches() {
        val search = ChatSearchState("Launch", uptimeMillis = { 0L })
        val chat = confirmedChat()
        val list =
            ChatListUiState(
                confirmedAt = 1,
                threadsByRecency = listOf(chat),
                listReadFailure = ChatListReadFailure.Retrying,
                listRetryProgressVisible = true,
            )
        compose.runWithManualClock {
            setSearchContent(search, state = { list })
            advanceFrame()
            val progress = text("Loading chats…")
            val row = text("Launch plan")
            row.assertIsDisplayed()
            progress.assertIsDisplayed()

            updateFrame { search.selectType(WorkspaceSearchType.Chats) }
            row.assertIsDisplayed()
            progress.assertDoesNotExist()
            advance(192)
            progress.assertDoesNotExist()
            advance(96)
            progress.assertIsDisplayed()
        }
    }

    @Test
    fun theLoadingRowStaysVisibleWhileResolvingChatsForMessageHits() {
        val search = ChatSearchState("Launch", type = WorkspaceSearchType.Messages)
        val readClock = TestTimeSource()
        val hit = SearchMessageHit("chat", 23L, "Launch brief is ready", listOf(0..5))
        var chats by mutableStateOf(ChatListUiState(confirmedAt = 1))
        var remote by
            mutableStateOf(
                remoteResults(
                    search.keyword,
                    SearchRead.Loading,
                    messagesReadStartedAt = readClock.markNow(),
                ),
            )
        readClock += 260.milliseconds
        compose.runWithManualClock {
            setSearchContent(
                search,
                state = { chats },
                resolveMessageChats = { awaitCancellation() },
                remote = { remote },
            )
            advanceFrame()
            val loading = text("Searching messages…")
            loading.assertIsDisplayed()

            updateFrame {
                remote = remote.copy(messages = readyOf(hit), messagesReadStartedAt = null)
            }
            loading.assertIsDisplayed()

            updateFrame {
                chats =
                    chats.copy(
                        listPhase = ChatReadPhase.Loading,
                        listSkeletonStartedAt = readClock.markNow(),
                    )
            }
            loading.assertIsDisplayed()

            val chat = confirmedChat(id = hit.threadId)
            updateFrame {
                chats = ChatListUiState(confirmedAt = 2, threadsByRecency = listOf(chat))
            }
            text(hit.content, useUnmergedTree = true).assertIsDisplayed()
            loading.assertDoesNotExist()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h400dp")
    fun emptySearchKeepsItsRecoveryActionWhenOnlyTextFits() {
        val search = ChatSearchState("Launch", type = WorkspaceSearchType.Messages)
        var height by mutableStateOf(400.dp)
        var fontScale by mutableFloatStateOf(1f)
        setSearchContent(
            search,
            remote = { remoteResults("Launch", messages = ready()) },
            height = { height },
            fontScale = { fontScale },
        )

        val art = tag("content-empty-illustration")
        val compact = art.assertIsDisplayed().bounds()
        // The iOS empty-state mark: a 52 dp circle.
        assertEquals(52f, (compact.bottom - compact.top).value, 1f)

        compose.runOnIdle {
            height = 200.dp
            fontScale = 2f
        }
        art.assertDoesNotExist()
        tag("chat_search_query").assertTextContains("Launch")
        val results = tag("chat_search_results")
        val label = text("No results")
        results.performSemanticsAction(SemanticsActions.ScrollBy) { assertTrue(it(0f, 160f)) }
        val recover = text("Search all types").assertIsDisplayed()
        assertTrue(recover.bounds().bottom <= results.bounds().bottom)
        assertTrue(label.bounds().left < recover.bounds().right)
        recover.performClick()
        typeTab("All").assertIsSelected()
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h400dp")
    fun unavailableStatusCanWrapAndScrollInAShortViewportAtLargeFontScale() {
        val search = ChatSearchState("Launch", type = WorkspaceSearchType.Messages)
        var height by mutableStateOf(360.dp)
        setSearchContent(
            search,
            state = { ChatListUiState() },
            remote = { remoteResults("Launch", messages = SearchRead.Failed) },
            height = { height },
            fontScale = { 2f },
        )

        val label = text("Couldn’t load").assertIsDisplayed()
        val fullLabelHeight = label.bounds().let { it.bottom - it.top }
        compose.runOnIdle { height = 160.dp }

        val results = tag("chat_search_results")
        val shortLabel = label.bounds()
        assertEquals(fullLabelHeight, shortLabel.bottom - shortLabel.top)
        val viewportBottom = results.bounds().bottom
        assertTrue(shortLabel.bottom > viewportBottom)
        results.performSemanticsAction(SemanticsActions.ScrollBy) { assertTrue(it(0f, 160f)) }
        assertTrue(label.bounds().bottom < viewportBottom)
    }

    @Test
    fun partialFailureOverlaysResultsOnceAndWaitsForPendingSources() {
        val chat = confirmedChat(date = "2026-11-13T00:00:00Z")
        val search = ChatSearchState("Launch")
        var visible by mutableStateOf(true)
        var messages by mutableStateOf<SearchRead<SearchMessageHit>>(SearchRead.Scheduled)
        var artifacts by mutableStateOf<SearchRead<SearchArtifactHit>>(SearchRead.Failed)
        setSearchContent(
            search,
            state = { ChatListUiState(confirmedAt = 1, threadsByRecency = listOf(chat)) },
            remote = { remoteResults("Launch", messages, artifacts) },
            workflowResults = { ready() },
            onOpenWorkflow = {},
            onOpenArtifact = { _, _ -> },
            visible = { visible },
        )

        val partial = text("Some search results are temporarily unavailable.")
        val progress = text("Searching messages…")
        val otherProgress = text("Searching…")
        val row = text("Launch plan")
        val rowBounds = row.bounds()
        val viewport = tag("chat_search_results")
        val viewportBounds = viewport.bounds()
        advance(320)
        progress.assertDoesNotExist()
        partial.assertDoesNotExist()
        compose.runOnIdle { messages = SearchRead.Loading }
        progress.assertDoesNotExist()
        advance(160)
        progress.assertDoesNotExist()
        compose.runOnIdle { messages = SearchRead.Retrying }
        advance(160)
        progress.assertIsDisplayed()
        partial.assertDoesNotExist()

        compose.runOnIdle {
            messages = SearchRead.Failed
            artifacts = SearchRead.Scheduled
        }
        progress.assertDoesNotExist()
        otherProgress.assertIsDisplayed()
        partial.assertDoesNotExist()
        compose.runWithManualClock {
            compose.runOnIdle {
                artifacts = SearchRead.Failed
                Snapshot.sendApplyNotifications()
            }
            advance(48)
            otherProgress.assertDoesNotExist()
        }
        partial.assertIsDisplayed()
        assertEquals(rowBounds, row.bounds())
        assertEquals(viewportBounds, viewport.bounds())
        assertTrue(partial.bounds().top > rowBounds.bottom)
        typeTab("All").assertIsSelected()
        tag("chat_search_query").assertTextContains("Launch")

        advance(5_300)
        partial.assertDoesNotExist()
        compose.runOnIdle { visible = false }
        tag("chat_search").assertDoesNotExist()
        compose.runOnIdle { visible = true }
        row.assertIsDisplayed()
        partial.assertDoesNotExist()

        compose.runOnIdle {
            messages = ready()
            artifacts = ready()
        }
        partial.assertDoesNotExist()
        compose.runOnIdle { artifacts = SearchRead.Failed }
        partial.assertIsDisplayed()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun oneLoadingRowStandsInTheMessagesSectionOnTheRowsEdges() {
        val search = ChatSearchState("Launch")
        var messages by mutableStateOf<SearchRead<SearchMessageHit>>(SearchRead.Retrying)
        animationScale.floatValue = 0f
        setSearchContent(
            search,
            state = {
                ChatListUiState(confirmedAt = 1, threadsByRecency = listOf(confirmedChat()))
            },
            remote = {
                remoteResults(
                    "Launch",
                    messages = messages,
                    artifacts =
                        readyOf(SearchArtifactHit("file", "Launch brief", ArtifactKind.File)),
                )
            },
            onOpenArtifact = { _, _ -> },
        )

        val loading = text("Searching messages…")
        advance(280)
        loading.assert(
            SemanticsMatcher.expectValue(
                SemanticsProperties.ProgressBarRangeInfo,
                ProgressBarRangeInfo.Indeterminate,
            ),
        )
        val results = hasAnyAncestor(hasTestTag("chat_search_results"))
        fun heading(label: String) =
            compose.onNode(hasText(label) and results, useUnmergedTree = true).bounds()
        fun row(label: String) = compose.onNode(hasText(label) and hasClickAction()).bounds()
        val label = compose.onNode(hasText("Searching messages…"), useUnmergedTree = true).bounds()
        val title = compose.onNode(hasText("Launch brief"), useUnmergedTree = true).bounds()
        assertEquals(title.left, label.left)
        assertTrue(row("Launch plan").bottom <= heading("Messages").top)
        assertTrue(heading("Messages").bottom <= label.top)
        assertTrue(label.bottom <= heading("Artifacts").top)
        val pixels = loading.captureToImage().toPixelMap()
        advance(600)
        val later = loading.captureToImage().toPixelMap()
        assertTrue(
            "Reduced motion holds the spinner still",
            pixels.buffer.contentEquals(later.buffer),
        )

        // The first match takes the row's place under the same heading.
        val messagesTop = heading("Messages").top
        compose.runOnIdle {
            messages = readyOf(SearchMessageHit("chat", 2L, "The Launch note", listOf(4..9)))
        }
        loading.assertDoesNotExist()
        assertEquals(messagesTop, heading("Messages").top)
        text("The Launch note").assertIsDisplayed()
    }
}
