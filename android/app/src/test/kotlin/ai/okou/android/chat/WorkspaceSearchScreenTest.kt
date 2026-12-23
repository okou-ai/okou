package ai.okou.android.chat

import ai.okou.android.ComposeRuleFixture
import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouTheme
import ai.okou.android.TestMotionDurationScale
import ai.okou.android.TestOkouApplication
import ai.okou.android.advance
import ai.okou.android.advanceFrame
import ai.okou.android.artifacts.ArtifactKind
import ai.okou.android.artifacts.ArtifactPreviewVisit
import ai.okou.android.assertDisplayed
import ai.okou.android.assertMissing
import ai.okou.android.bounds
import ai.okou.android.connectors.ConnectorEntry
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.desc
import ai.okou.android.focus
import ai.okou.android.node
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
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.captureToImage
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
import kotlin.math.abs
import kotlin.time.Duration.Companion.milliseconds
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

    protected val inResults = hasAnyAncestor(hasTestTag("chat_search_results"))

    protected fun typeTab(type: String) = tag("search_type_$type")

    protected fun directoryCard(name: String) = tag("search_directory_$name")

    protected fun resultText(
        label: String,
        substring: Boolean = false,
        useUnmergedTree: Boolean = true,
    ) = node(hasText(label, substring = substring) and inResults, useUnmergedTree = useUnmergedTree)

    protected fun clickableText(label: String) = node(hasText(label) and hasClickAction())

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

    protected fun chatState(chats: List<ConfirmedChat>, confirmedAt: Long = 1) =
        ChatListUiState(confirmedAt = confirmedAt, threadsByRecency = chats)

    protected fun chatState(vararg chats: ConfirmedChat, confirmedAt: Long = 1) =
        chatState(chats.toList(), confirmedAt)

    protected fun workflowHit(
        id: String,
        name: String = id,
        displayName: String? = null,
        description: String? = null,
        personal: Boolean = false,
    ) = SearchWorkflowHit(id, name, displayName, description, canUse = true, personal = personal)

    protected fun messageHit(
        threadId: String,
        seqId: Long,
        content: String,
        range: IntRange = 0..5,
    ) = SearchMessageHit(threadId, seqId, content, listOf(range))

    protected fun artifactHit(
        id: String,
        title: String,
        kind: ArtifactKind = ArtifactKind.File,
    ) = SearchArtifactHit(id, title, kind)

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
        state: () -> ChatListUiState = { chatState() },
        directory: Boolean = false,
        focusOnEntry: Boolean = directory,
        onClose: () -> Unit = {},
        resolveMessageChats: suspend (Set<String>) -> Set<String> = { it },
        remote: () -> WorkspaceSearchResults? = { null },
        workflowResults: () -> SearchRead<SearchWorkflowHit>? = { null },
        connectorResults: SearchRead<SearchConnectorHit>? = null,
        computerResults: SearchRead<SearchComputerHit>? = null,
        recentlyOpened: List<String> = emptyList(),
        restoreResultFocus: () -> Boolean = { true },
        onOpenWorkflow: ((SearchWorkflowHit) -> Unit)? = if (directory) ({}) else null,
        onOpenArtifact: ((String, ArtifactPreviewVisit?) -> Unit)? =
            if (directory) ({ _, _ -> }) else null,
        artifactsAvailable: () -> Boolean = { true },
        onOpenConnector: ((SearchConnectorHit) -> Unit)? = if (directory) ({}) else null,
        onOpenComputer: ((SearchComputerHit) -> Unit)? = null,
        workflowCount: () -> Int? = { null },
        connectedCount: () -> Int? = { null },
        computerCount: () -> Int? = { null },
        typesEnabled: Boolean = true,
        onSelectType: (WorkspaceSearchType) -> Boolean = { true },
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
                                recentlyOpened = recentlyOpened,
                                restoreResultFocus = restoreResultFocus(),
                                onOpenWorkflow = onOpenWorkflow,
                                onOpenArtifact = onOpenArtifact.takeIf { artifactsAvailable() },
                                onOpenConnector = onOpenConnector,
                                onOpenComputer = onOpenComputer,
                                workflowCount = workflowCount(),
                                connectedServiceCount = connectedCount(),
                                computerCount = computerCount(),
                                typesEnabled = typesEnabled,
                                onSelectType = onSelectType,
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
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        fun assertSurface() {
            val pixels = bar.captureToImage().toPixelMap()
            assertEquals(colors.surfaceContainerHigh.toArgb(), pixels[pixels.width / 2, 0].toArgb())
        }
        assertSurface()

        field.focus(assertSuccess = false).assertIsFocused()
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
        val hit = messageHit("chat", 23L, content, start until start + keyword.length)
        val search = ChatSearchState(keyword, type = WorkspaceSearchType.Messages)
        val chat = confirmedChat(title = "Release checklist", date = "2026-11-26T00:00:00Z")
        setSearchContent(
            search,
            state = { chatState(chat) },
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
            workflowHit(
                "release-review",
                displayName = "上线复核",
                description = "背景".repeat(30) + keyword + "已更新",
            )
        val ordinaryPurpose = "汇总上线待办"
        val titleMatch =
            workflowHit("release-plan", displayName = keyword, description = ordinaryPurpose)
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
        val layout = resultText(contains, substring = true).textLayoutResult()
        val text = layout.layoutInput.text
        val match = text.text.indexOf(keyword)
        assertTrue(layout.lineCount in 1..2)
        assertTrue(
            "Expected the keyword in the visible excerpt",
            match >= 0 &&
                match + keyword.length <=
                    layout.getLineEnd(layout.lineCount - 1, visibleEnd = true),
        )
        assertEquals(14.sp, layout.layoutInput.style.fontSize)
        assertEquals(20.sp, layout.layoutInput.style.lineHeight)
        val style = text.spanStyles.single()
        assertEquals(match, style.start)
        assertEquals(match + keyword.length, style.end)
        assertEquals(FontWeight.Bold, style.item.fontWeight)
        assertEquals(
            resolvePalette(OkouColorPalette.DEFAULT, false).onSurface,
            style.item.color,
        )
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun compactCardsAboveRecentsKeepTheirBoundsWhenCountsArrive() {
        var workflowCount by mutableStateOf<Int?>(null)
        var connectedCount by mutableStateOf<Int?>(null)
        val recent =
            confirmedChat(
                id = "release",
                title = "Release checklist",
                date = "2026-12-08T00:00:00Z",
            )
        setSearchContent(
            ChatSearchState(),
            state = { chatState(recent) },
            directory = true,
            recentlyOpened = listOf(recent.id),
            workflowCount = { workflowCount },
            connectedCount = { connectedCount },
        )
        val workflows = directoryCard("Workflows")
        val connectors = directoryCard("Connectors")
        val artifacts = directoryCard("Artifacts")
        workflows.assertIsDisplayed().assertTextContains("Yours & shared")
        connectors.assertIsDisplayed().assertTextContains("Apps & MCP")
        artifacts.assertIsDisplayed().assertTextContains("Files & sites")
        val cards = listOf(workflows, connectors, artifacts)
        val coldBounds = cards.map { it.bounds() }
        assertTrue(coldBounds.all { it.top == coldBounds.first().top })
        assertTrue(coldBounds.zipWithNext().all { (a, b) -> a.right < b.left })
        assertTrue(coldBounds.all { abs(it.width.value - coldBounds.first().width.value) <= 1f })
        val heading = text("Recently opened").assertIsDisplayed()
        val headingBounds = heading.bounds()
        assertEquals(8.dp, headingBounds.top - coldBounds.first().bottom)
        text("Release checklist").assertIsDisplayed()

        compose.runOnIdle {
            workflowCount = 1
            connectedCount = 0
        }
        workflows.assertTextContains("1 workflow")
        connectors.assertTextContains("0 connected")
        artifacts.assertTextContains("Files & sites")
        assertEquals(coldBounds, cards.map { it.bounds() })
        assertEquals(headingBounds, heading.bounds())
    }

    @Test
    @Config(qualifiers = "b+zh+Hans-w320dp-h800dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun stackedDarkDirectoryRowsAtTwoHundredPercentFitLocalizedText() =
        withTestFontScale(2f, recreate = { compose.activityRule.scenario.recreate() }) {
            assertEquals(2f, compose.activity.resources.configuration.fontScale, 0f)
            setSearchContent(
                ChatSearchState(),
                directory = true,
                typesEnabled = false,
                width = { 320.dp },
                dark = { true },
            )
            val categories =
                listOf(
                    Triple("Workflows", "工作流", "个人与共享"),
                    Triple("Connectors", "连接器", "应用与 MCP"),
                    Triple("Artifacts", "成果", "文件与站点"),
                )
            val bounds = categories.map { (name, title, subtitle) ->
                val tagName = "search_directory_$name"
                val row = directoryCard(name).assertIsDisplayed().assertIsNotEnabled()
                for (label in listOf(title, subtitle)) {
                    val labelNode =
                        node(
                                hasText(label) and hasAnyAncestor(hasTestTag(tagName)),
                                useUnmergedTree = true,
                            )
                            .assertIsDisplayed()
                    val layout = labelNode.textLayoutResult()
                    // String text can reconstruct a semantics paragraph wider than its measured
                    // node. Check the actual lines and the visible viewport for clipping.
                    assertFalse("$label overflowed vertically", layout.didOverflowHeight)
                    for (line in 0 until layout.lineCount) {
                        assertFalse("$label was ellipsized", layout.isLineEllipsized(line))
                        assertTrue(
                            "$label extends beyond its measured text bounds",
                            layout.getLineLeft(line) >= -1f &&
                                layout.getLineRight(line) <= layout.size.width + 1f,
                        )
                    }
                    val visible = labelNode.fetchSemanticsNode().boundsInRoot
                    assertEquals(
                        "$label width was clipped",
                        layout.size.width.toFloat(),
                        visible.width,
                        1f,
                    )
                    assertEquals(
                        "$label height was clipped",
                        layout.size.height.toFloat(),
                        visible.height,
                        1f,
                    )
                    assertEquals(
                        label.length,
                        layout.getLineEnd(layout.lineCount - 1, visibleEnd = true),
                    )
                }
                row.bounds()
            }
            assertTrue(bounds.all { it.left == 16.dp && it.right == 304.dp })
            assertTrue(bounds.zipWithNext().all { (a, b) -> a.bottom < b.top })
        }

    @Test
    fun cardsUseCategorySelectionAndHideForCommittedQueries() {
        var artifactsAvailable by mutableStateOf(true)
        val selected = mutableListOf<WorkspaceSearchType>()
        setSearchContent(
            ChatSearchState(),
            directory = true,
            artifactsAvailable = { artifactsAvailable },
            onSelectType = {
                selected += it
                true
            },
        )
        val all = typeTab("All")
        val field = tag("chat_search_query")
        for (type in
            listOf(
                WorkspaceSearchType.Workflows,
                WorkspaceSearchType.Connectors,
                WorkspaceSearchType.Artifacts,
            )) {
            val entry = directoryCard(type.name)
            entry.assertIsDisplayed().performClick()
            typeTab(type.name).assertIsSelected()
            field.assertIsNotFocused()
            entry.assertDoesNotExist()
            all.performScrollTo().performClick()
            entry.assertIsDisplayed()
        }
        assertEquals(
            listOf(
                WorkspaceSearchType.Workflows,
                WorkspaceSearchType.All,
                WorkspaceSearchType.Connectors,
                WorkspaceSearchType.All,
                WorkspaceSearchType.Artifacts,
                WorkspaceSearchType.All,
            ),
            selected,
        )

        field.focus(assertSuccess = false).performTextInput("release")
        val workflows = directoryCard("Workflows")
        workflows.assertDoesNotExist()
        desc("Clear search").performClick()
        workflows.assertIsDisplayed()
        compose.runOnIdle { artifactsAvailable = false }
        directoryCard("Artifacts").assertDoesNotExist()
        workflows.assertIsDisplayed()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun fourDirectoryCardsFormTwoByTwoGridAndKeepBoundsWhenCountsArrive() {
        var computerCount by mutableStateOf<Int?>(null)
        setSearchContent(
            ChatSearchState(),
            directory = true,
            onOpenComputer = {},
            computerCount = { computerCount },
        )
        val workflows = directoryCard("Workflows")
        val connectors = directoryCard("Connectors")
        val artifacts = directoryCard("Artifacts")
        val computerCard = hasTestTag("search_directory_Computers")
        val computers = node(computerCard)
        computers.assertIsDisplayed().assertTextContains("Cloud & devices")

        val centerX = computers.fetchSemanticsNode().boundsInRoot.center.x
        fun assertCentered(label: String) {
            val labelNode =
                node(hasText(label) and hasAnyAncestor(computerCard), useUnmergedTree = true)
            assertEquals(label, centerX, labelNode.fetchSemanticsNode().boundsInRoot.center.x, 1f)
        }
        assertCentered("Computers")
        assertCentered("Cloud & devices")

        val cards = listOf(workflows, connectors, artifacts, computers)
        val bounds = cards.map { it.bounds() }
        assertEquals(bounds[0].top, bounds[1].top)
        assertTrue(bounds[0].right < bounds[1].left)
        assertEquals(bounds[2].top, bounds[3].top)
        assertTrue(bounds[2].right < bounds[3].left)
        assertEquals(8.dp, bounds[2].top - bounds[0].bottom)
        assertTrue(bounds.all { abs(it.width.value - bounds.first().width.value) <= 1f })

        compose.runOnIdle { computerCount = 2 }
        computers.assertTextContains("2 computers")
        assertCentered("2 computers")
        assertEquals(bounds, cards.map { it.bounds() })
    }

    @Test
    fun aLateResultDoesNotTakeFocusFromTheSearchField() {
        val search = ChatSearchState("Release", type = WorkspaceSearchType.All)
        val hit = artifactHit("report", "Release report")
        var artifacts by mutableStateOf<SearchRead<SearchArtifactHit>>(SearchRead.Loading)
        search.returnToResult("artifact:report", InputMode.Touch)
        setSearchContent(
            search,
            remote = { remoteResults("Release", artifacts = artifacts) },
            onOpenArtifact = { _, _ -> },
        )

        val input = tag("chat_search_query")
        compose.runOnIdle { checkNotNull(search.returnFocus.pending) }
        input.focus(assertSuccess = false).assertIsFocused()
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
        val messages = (1..2).map { messageHit("chat-2", it.toLong(), "Release note $it", 0..6) }
        val hit = artifactHit("report", "Release report")
        var artifacts by mutableStateOf<SearchRead<SearchArtifactHit>>(SearchRead.Loading)
        setSearchContent(
            search,
            state = { chatState(chats) },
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
        val messages = (1..3).map { messageHit("chat-$it", it.toLong(), "Release note $it", 0..6) }
        val workflows = (1..3).map { workflowHit("wf-$it", "release-$it", "Release workflow $it") }
        val hits = (1..3).map { artifactHit("artifact-$it", "Release brief $it") }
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
            state = { chatState(chats) },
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
        val first = artifactHit("plan", "Release plan")
        val opened = artifactHit("report", "Release report")
        val next = artifactHit("website", "Release website", ArtifactKind.Website)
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
    fun allScopeShowsConnectorsAndUpdatesPlaceholderPerTab() {
        val search = ChatSearchState("Git")
        var openedConnector: SearchConnectorHit? = null
        val connector = connectorHit("github", "GitHub", "Code hosting", category = "Developer")
        setSearchContent(
            search,
            remote = {
                remoteResults(
                    "Git",
                    messages = SearchRead.Failed,
                    artifacts = readyOf(artifactHit("file", "Git notes"), nextCursor = "next"),
                )
            },
            workflowResults = {
                readyOf(
                    workflowHit("shared", "git-sync", "Git sync"),
                    workflowHit("personal", "git", "Personal Git", personal = true),
                )
            },
            connectorResults = readyOf(connector),
            onOpenArtifact = { _, _ -> },
            onOpenWorkflow = {},
            onOpenConnector = { openedConnector = it },
        )

        resultText("Top match").assertIsDisplayed()
        text("GitHub").assertIsDisplayed().performClick()
        assertDisplayed(text("Connector"), text("Personal Git"))
        desc("View all Artifacts").performScrollTo().assertIsDisplayed()
        fun assertStateDesc(tab: String, expected: String?, scroll: Boolean = false) {
            val target = typeTab(tab).let { if (scroll) it.performScrollTo() else it }
            target.assert(
                if (expected != null) {
                    SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, expected)
                } else {
                    SemanticsMatcher("No count for failed results") {
                        it.config.getOrNull(SemanticsProperties.StateDescription) == null
                    }
                },
            )
        }
        assertStateDesc("Artifacts", "At least 1 results")
        assertStateDesc("Messages", null)
        assertStateDesc("Connectors", "Results: 1", scroll = true)
        assertEquals(connector, openedConnector)

        compose.runOnIdle { search.clearQuery() }
        text("Search workspace").assertIsDisplayed()
        listOf(
                "Chats" to "Search chats",
                "Messages" to "Search messages",
                "Artifacts" to "Search artifacts",
                "Workflows" to "Search workflows",
                "Connectors" to "Search connectors",
            )
            .forEach { (tab, placeholder) ->
                typeTab(tab).performScrollTo().performClick()
                text(placeholder).assertIsDisplayed()
            }
    }

    @Test
    fun blankMessagesFocusesSearchWhileOtherChipsAndUserScrollDismissFocus() {
        val search = ChatSearchState()
        val chats = List(12) { index -> confirmedChat("chat-$index", "Thread $index") }
        setSearchContent(
            search,
            state = { chatState(chats) },
            focusOnEntry = true,
            width = { 400.dp },
            height = { 320.dp },
        )

        val query = tag("chat_search_query").assertIsFocused()

        tag("chat_search_results").performTouchInput { swipeUp() }
        query.assertIsNotFocused()

        for ((tab, focused) in
            listOf(
                "Messages" to true,
                "Chats" to false,
                "Messages" to true,
                "Workflows" to false,
            )) {
            typeTab(tab).performScrollTo().performClick()
            if (focused) query.assertIsFocused() else query.assertIsNotFocused()
        }
    }

    @Test
    fun shortcutsKeepTheKeywordAndMoveFocusToTheDestinationFilter() = compose.withKeyboardInput {
        val search = ChatSearchState("Launch")
        val chats = List(5) { confirmedChat("chat-$it", "Archive note $it") }
        val messages = List(5) { messageHit("chat-$it", it.toLong(), "Launch message $it") }
        val artifacts = List(5) { artifactHit("file-$it", "Launch file $it") }
        setSearchContent(
            search,
            state = { chatState(chats) },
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
        val row = clickableText("Launch message 1").assertIsDisplayed()
        val title = resultText("Archive note 1")
        assertEquals(all.bounds().left, row.bounds().left)
        assertEquals(all.bounds().left + 48.dp, title.bounds().left)
        text("Launch message 2").assertDoesNotExist()
        val viewAllArtifacts = desc("View all Artifacts").performScrollTo()
        val actionBounds = viewAllArtifacts.bounds()
        val resultsBounds = tag("chat_search_results").bounds()
        assertEquals(4.dp, resultsBounds.right - actionBounds.right)
        assertTrue(actionBounds.bottom - actionBounds.top >= 48.dp)
        assertTrue(actionBounds.right - actionBounds.left >= 48.dp)
        fun assertDefaultActionTypography(node: SemanticsNodeInteraction) {
            val style = node.textLayoutResult().layoutInput.style
            assertEquals(
                resolvePalette(OkouColorPalette.DEFAULT, dark = false).primary,
                style.color,
            )
            assertEquals(14.sp, style.fontSize)
            assertEquals(20.sp, style.lineHeight)
            assertEquals(FontWeight.Medium, style.fontWeight)
        }
        viewAllArtifacts.performClick()
        query.assertTextContains("Launch")
        artifactTab.assertIsSelected().assertIsFocused()
        assertTrue(artifactTab.bounds().right <= 224.dp)

        compose.runOnIdle { search.selectType(WorkspaceSearchType.All) }
        val viewAllMessages = desc("View all Messages").performScrollTo()
        assertDefaultActionTypography(
            compose.onAllNodes(hasText("View all"), useUnmergedTree = true)[0],
        )
        viewAllMessages.performClick()
        query.assertTextContains("Launch")
        messagesTab.assertIsSelected().assertIsFocused()
        text("Launch message 4", useUnmergedTree = true).assertIsDisplayed()

        compose.runOnIdle { search.restoreQuery("Missing") }
        text("No matching messages").assertIsDisplayed()
        assertDefaultActionTypography(text("Search all types", useUnmergedTree = true))
        val recover = clickableText("Search all types")
        val recoveryBounds = recover.bounds()
        assertTrue(recoveryBounds.bottom - recoveryBounds.top >= 48.dp)
        assertTrue(recoveryBounds.right - recoveryBounds.left >= 48.dp)
        recover.performClick()
        query.assertTextContains("Missing")
        all.assertIsSelected().assertIsFocused()
        assertEquals(16.dp, all.bounds().left)
        text("No matching results").assertIsDisplayed()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun aKeyboardFocusedFilterStaysVisibleWhenThePaneNarrows() = compose.withKeyboardInput {
        val search = ChatSearchState()
        var width by mutableStateOf(280.dp)
        setSearchContent(search, width = { width })

        val all = typeTab("All")
        val artifactTab = typeTab("Artifacts")
        all.focus(assertSuccess = false)
        artifactTab.focus(assertSuccess = false).assertIsFocused()
        assertTrue(artifactTab.bounds().right <= 264.dp)
        typeTab("Connectors").performScrollTo().assertIsDisplayed()
        val connectorLayout = text("Connectors", useUnmergedTree = true).textLayoutResult()
        assertEquals(1, connectorLayout.lineCount)
        assertEquals("Connectors".length, connectorLayout.getLineEnd(0, visibleEnd = true))
        assertTrue(connectorLayout.size.width >= connectorLayout.multiParagraph.maxIntrinsicWidth)
        artifactTab.focus(assertSuccess = false).assertIsFocused()
        compose.runOnIdle { width = 256.dp }
        all.assertIsSelected()
        artifactTab.assertIsFocused()
        assertTrue(artifactTab.bounds().right <= 240.dp)

        all.focus(assertSuccess = false)
        val workflowTab = typeTab("Workflows")
        workflowTab.focus(assertSuccess = false).assertIsFocused()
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
            state = { chatState(chats) },
            remote = {
                remoteResults(
                    "Launch",
                    messages = ready(),
                    artifacts = readyOf(artifactHit("file", "Launch brief")),
                )
            },
            onOpenArtifact = { _, _ -> },
        )

        val firstArtifactHeading = resultText("Artifacts", useUnmergedTree = false)
        val firstHeadingBounds = firstArtifactHeading.bounds()
        val resultsTop = tag("chat_search_results").bounds().top
        val filterTouchBottom =
            with(compose.density) {
                typeTab("All").fetchSemanticsNode().touchBoundsInRoot.bottom.toDp()
            }
        assertEquals(filterTouchBottom, resultsTop)
        assertEquals(8.dp, firstHeadingBounds.top - resultsTop)

        compose.runOnIdle { chats = listOf(chat) }
        val firstChatHeading = resultText("Chats", useUnmergedTree = false)
        assertEquals(firstHeadingBounds.top, firstChatHeading.bounds().top)
        val chatRow = clickableText("Launch plan").bounds()
        val chatTitle = text("Launch plan", useUnmergedTree = true).bounds()
        assertEquals(56.dp, chatRow.bottom - chatRow.top)
        assertEquals(48.dp, chatTitle.left - chatRow.left)
        assertEquals(chatRow.left, firstChatHeading.bounds().left)
        assertEquals(8.dp, chatRow.top - firstChatHeading.bounds().bottom)
        assertEquals(
            16.dp,
            tag("chat_search_results").bounds().right - firstChatHeading.bounds().right,
        )
        assertEquals(12.dp, firstArtifactHeading.bounds().top - chatRow.bottom)
        val artifact = clickableText("Launch brief").bounds()
        assertTrue(artifact.bottom - artifact.top >= 72.dp)
    }

    @Test
    fun unavailableResultsReplaceTheSkeletonAndPreserveSearchConditions() {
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
        fun setChats(next: ChatListUiState) = compose.runOnIdle { chats = next }
        fun setMessages(next: SearchRead<SearchMessageHit>) = compose.runOnIdle {
            remote = remote.copy(messages = next)
        }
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
        desc("Loading chats…").assertIsDisplayed()
        failure.assertDoesNotExist()

        setChats(ChatListUiState(listReadFailure = ChatListReadFailure.NeedsRetry))
        failure
            .assertIsDisplayed()
            .assert(
                SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite),
            )
        assertMissing(retry, desc("Loading chats…"), partial)

        setChats(chatState())
        failure.assertIsDisplayed()
        text("No matching results").assertDoesNotExist()
        all.assertIsSelected()
        query.assertTextContains("Missing")

        setChats(chats.copy(listReadFailure = ChatListReadFailure.NeedsRetry))
        typeTab("Chats").performClick()
        assertMissing(text("No matching chats"), partial)
        compose.runOnIdle {
            chats = chats.copy(listReadFailure = null)
            remote = remoteResults("Missing", messages = ready(), artifacts = ready())
        }
        text("No matching chats").assertIsDisplayed()
        partial.assertDoesNotExist()
        compose.runOnIdle { workflows = ready() }
        all.performClick()
        text("No matching results").assertIsDisplayed()
        query.assertTextContains("Missing")

        val emptyMessages = text("No matching messages")
        val emptyArt = tag("content-empty-illustration")
        val skeleton = desc("Searching…")
        setMessages(ready(refresh = SearchRefresh.Scheduled))
        typeTab("Messages").performClick()
        advance(320)
        assertMissing(emptyMessages, emptyArt, skeleton)
        setMessages(ready(refresh = SearchRefresh.Reading))
        emptyMessages.assertDoesNotExist()
        advance(280)
        skeleton
            .assertIsDisplayed()
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.ProgressBarRangeInfo))
        setMessages(ready(refresh = SearchRefresh.Failed))
        failure.assertIsDisplayed()
        assertMissing(emptyMessages, partial, skeleton)

        typeTab("Chats").performClick()
        partial.assertDoesNotExist()
        typeTab("Messages").performClick()
        failure.assertIsDisplayed()

        setMessages(ready())
        assertDisplayed(emptyMessages, emptyArt)
        partial.assertDoesNotExist()
        val progress =
            node(
                hasContentDescription("Searching…") and
                    SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo),
            )
        setMessages(ready(refresh = SearchRefresh.Reading))
        progress.assertDoesNotExist()
        advance(280)
        assertDisplayed(emptyMessages, emptyArt, progress)
        failure.assertDoesNotExist()
        setMessages(ready(refresh = SearchRefresh.Failed))
        failure.assertIsDisplayed()
        assertMissing(emptyMessages, emptyArt, partial, skeleton)
        typeTab("Messages").assertIsSelected()
        query.assertTextContains("Missing")

        setMessages(ready())
        emptyMessages.assertIsDisplayed()
        failure.assertDoesNotExist()
        setMessages(SearchRead.AccessLost)
        assertMissing(emptyMessages, partial)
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

        val skeleton = desc("Searching…")
        val empty = text("No matching messages")
        advance(320)
        assertMissing(skeleton, empty)

        compose.runOnIdle {
            startedAt = readClock.markNow()
            messages = SearchRead.Loading
        }
        advance(96)
        skeleton.assertDoesNotExist()
        compose.runOnIdle {
            messages = ready()
            startedAt = null
        }
        empty.assertIsDisplayed()
        advance(280)
        skeleton.assertDoesNotExist()

        compose.runOnIdle {
            search.restoreQuery("Later")
            readClock += 300.milliseconds
            startedAt = readClock.markNow()
            messages = SearchRead.Loading
        }
        assertMissing(skeleton, empty)
        advance(280)
        skeleton.assertIsDisplayed()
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
            setSearchContent(search, state = { chatState(chat) }, remote = { remote })
            advanceFrame()
            val feedback = desc("Searching…")
            fun assertFeedbackDelayed(checkRow: Boolean = false) {
                feedback.assertDoesNotExist()
                advance(192)
                if (checkRow) text("Launch plan").assertIsDisplayed()
                feedback.assertDoesNotExist()
                advance(128)
                feedback.assertIsDisplayed()
            }
            feedback.assertIsDisplayed()

            updateFrame(notify = true) { search.selectType(WorkspaceSearchType.All) }
            typeTab("All").assertIsSelected()
            assertFeedbackDelayed(checkRow = true)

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
            assertFeedbackDelayed()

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
            val progress = desc("Searching…")
            val row = text("Launch plan")
            assertDisplayed(row, progress)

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
    fun theSkeletonStaysVisibleWhileResolvingChatsForMessageHits() {
        val search = ChatSearchState("Launch", type = WorkspaceSearchType.Messages)
        val readClock = TestTimeSource()
        val hit = messageHit("chat", 23L, "Launch brief is ready")
        var chats by mutableStateOf(chatState())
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
            val skeleton = desc("Searching…")
            skeleton.assertIsDisplayed()

            updateFrame {
                remote = remote.copy(messages = readyOf(hit), messagesReadStartedAt = null)
            }
            skeleton.assertIsDisplayed()

            updateFrame {
                chats =
                    chats.copy(
                        listPhase = ChatReadPhase.Loading,
                        listSkeletonStartedAt = readClock.markNow(),
                    )
            }
            skeleton.assertIsDisplayed()

            updateFrame { chats = chatState(confirmedChat(id = hit.threadId), confirmedAt = 2) }
            text(hit.content, useUnmergedTree = true).assertIsDisplayed()
            skeleton.assertDoesNotExist()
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
        assertEquals(91f, (compact.bottom - compact.top).value, 1f)

        compose.runOnIdle {
            height = 200.dp
            fontScale = 2f
        }
        art.assertDoesNotExist()
        tag("chat_search_query").assertTextContains("Launch")
        val results = tag("chat_search_results")
        val label = text("No matching messages")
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
            state = { chatState(chat) },
            remote = { remoteResults("Launch", messages, artifacts) },
            workflowResults = { ready() },
            onOpenWorkflow = {},
            onOpenArtifact = { _, _ -> },
            visible = { visible },
        )

        val partial = text("Some search results are temporarily unavailable.")
        val progress = desc("Searching…")
        val row = text("Launch plan")
        val rowBounds = row.bounds()
        val viewport = tag("chat_search_results")
        val viewportBounds = viewport.bounds()
        advance(320)
        assertMissing(progress, partial)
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
        progress.assertIsDisplayed()
        partial.assertDoesNotExist()
        compose.runWithManualClock {
            compose.runOnIdle {
                artifacts = SearchRead.Failed
                Snapshot.sendApplyNotifications()
            }
            advance(48)
            progress.assertDoesNotExist()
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
    fun searchProgressKeepsItsPaletteColorsAndSemanticsWithReducedMotion() {
        val search = ChatSearchState("Launch")
        var dark by mutableStateOf(false)
        animationScale.floatValue = 0f
        setSearchContent(
            search,
            remote = {
                remoteResults(
                    "Launch",
                    messages = SearchRead.Retrying,
                    artifacts = readyOf(artifactHit("file", "Launch brief")),
                )
            },
            onOpenArtifact = { _, _ -> },
            dark = { dark },
            palette = {
                if (dark) OkouColorPalette.BLUE_HORIZON else OkouColorPalette.DEFAULT
            },
        )

        val progress = desc("Searching…")
        advance(280)
        progress.assert(
            SemanticsMatcher.expectValue(
                SemanticsProperties.ProgressBarRangeInfo,
                ProgressBarRangeInfo.Indeterminate,
            ),
        )
        val bounds = progress.bounds()
        assertEquals(4.dp, bounds.bottom - bounds.top)

        fun colors(): List<Int> {
            val pixels = progress.captureToImage().toPixelMap()
            val centerY = pixels.height / 2
            return listOf(
                pixels[pixels.width / 8, centerY].toArgb(),
                pixels[pixels.width * 7 / 8, centerY].toArgb(),
            )
        }
        fun assertColors(palette: OkouColorPalette, dark: Boolean) {
            val (active, track) = colors()
            val expected = resolvePalette(palette, dark)
            assertEquals(expected.primary.toArgb(), active)
            val expectedTrack = expected.secondaryContainer.toArgb()
            // Allow one sRGB level for the native compositor's 8-bit rounding.
            for (shift in listOf(16, 8, 0)) {
                val expectedChannel = (expectedTrack shr shift) and 0xFF
                val actual = (track shr shift) and 0xFF
                assertTrue(
                    "Track channel at $shift: expected $expectedChannel, got $actual",
                    abs(expectedChannel - actual) <= 1,
                )
            }
        }
        assertColors(OkouColorPalette.DEFAULT, dark = false)
        val light = colors()
        advance(600)
        assertEquals(light, colors())
        compose.runOnIdle { dark = true }
        assertColors(OkouColorPalette.BLUE_HORIZON, dark = true)
        assertEquals(bounds, progress.bounds())
    }
}
