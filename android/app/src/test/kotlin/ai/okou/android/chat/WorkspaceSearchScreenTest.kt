package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.R
import ai.okou.android.artifacts.*
import ai.okou.android.connectors.ConnectorEntry
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.okouColors
import ai.okou.android.politeLiveRegion
import ai.okou.android.remotedevices.RemoteDeviceItem
import ai.okou.android.runWithManualClock
import ai.okou.android.state.*
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import kotlin.time.*
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.awaitCancellation
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

private val inResults = inTag("chat_search_results")

internal fun ComposeRuleFixture.assertSearchCount(
    domain: String,
    count: Int?,
    hasMore: Boolean = false,
) {
    val heading = hasText(domain) and inResults
    if (count == null) {
        node(heading and SemanticsMatcher.keyIsDefined(SemanticsProperties.StateDescription))
            .assertDoesNotExist()
        return
    }
    val announcement = if (hasMore) "At least $count results" else "Results: $count"
    awaitMatch(heading and stateDesc(announcement)).assertIsDisplayed()
    val label = if (hasMore) "$count+" else count.toString()
    node(hasText(label) and inResults, useUnmergedTree = true).assertIsDisplayed()
    node(hasText(label) and inResults).assertDoesNotExist()
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp")
internal abstract class WorkspaceSearchScreenTestFixture : ComposeRuleFixture {
    protected val animationScale = mutableFloatStateOf(1f)
    @get:Rule
    override val compose =
        createAndroidComposeRule<ComponentActivity>(
            ComposeUiTestConfig(TestMotionDurationScale(animationScale)),
        )

    protected fun typeTab(type: String) = tag("search_type_$type")

    /** The results' own node with [label], not the chip that names the same category. */
    protected fun resultText(
        label: String,
        substring: Boolean = false,
        useUnmergedTree: Boolean = true,
    ) = node(hasText(label, substring = substring) and inResults, useUnmergedTree = useUnmergedTree)

    protected fun hasCount(description: String) =
        SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, description)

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

    protected fun <T> readyOf(vararg rows: T, nextCursor: String? = null) =
        ready(rows.toList(), nextCursor)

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

    protected fun artifactHit(id: String, title: String, kind: ArtifactKind = ArtifactKind.File) =
        SearchArtifactHit(id, title, kind)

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
        focusOnEntry: Boolean = false,
        onClose: () -> Unit = {},
        resolveMessageChats: suspend (Set<String>) -> Set<String> = { it },
        remote: () -> WorkspaceSearchResults? = { null },
        workflowResults: () -> SearchRead<SearchWorkflowHit>? = { null },
        connectorResults: SearchRead<SearchConnectorHit>? = null,
        computerResults: SearchRead<SearchComputerHit>? = null,
        recentlyOpened: () -> List<String> = { emptyList() },
        restoreResultFocus: () -> Boolean = { true },
        onOpenMessage: (SearchMessageHit) -> Unit = {},
        onOpenWorkflow: ((SearchWorkflowHit) -> Unit)? = null,
        onOpenArtifact: ((String, ArtifactPreviewVisit?) -> Unit)? = null,
        onOpenConnector: ((SearchConnectorHit) -> Unit)? = null,
        onOpenComputer: ((SearchComputerHit) -> Unit)? = null,
        onSelectType: (WorkspaceSearchType) -> Boolean = { true },
        visible: () -> Boolean = { true },
        width: () -> Dp? = { null },
        height: () -> Dp? = { null },
        fontScale: () -> Float? = { null },
        dark: () -> Boolean = { false },
    ) = compose.setContent {
        val render: @Composable () -> Unit = {
            OkouTheme(dark = dark()) {
                if (visible()) {
                    val screen: @Composable () -> Unit = {
                        WorkspaceSearchScreen(
                            state = state(),
                            search = search,
                            focusOnEntry = focusOnEntry,
                            onClose = onClose,
                            onOpen = {},
                            resolveMessageChats = resolveMessageChats,
                            remote = remote(),
                            workflowResults = workflowResults(),
                            connectorResults = connectorResults,
                            computerResults = computerResults,
                            recentlyOpened = recentlyOpened(),
                            restoreResultFocus = restoreResultFocus(),
                            onOpenMessage = onOpenMessage,
                            onOpenWorkflow = onOpenWorkflow,
                            onOpenArtifact = onOpenArtifact,
                            onOpenConnector = onOpenConnector,
                            onOpenComputer = onOpenComputer,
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
            val densityOverride = LocalDensity provides Density(LocalDensity.current.density, scale)
            CompositionLocalProvider(densityOverride) { render() }
        } else {
            render()
        }
    }
}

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
            val pixels = bar.pixels()
            val center = pixels.width / 2
            assertEquals(okou.floatingControl.toArgb(), pixels[center, 1].toArgb())
            assertEquals(okou.floatingControl.toArgb(), pixels[center, pixels.height / 6].toArgb())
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
        val description = "背景".repeat(30) + keyword + "已更新"
        val lateMatch =
            workflowHit("release-review", displayName = "上线复核", description = description)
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
        unmergedText(ordinaryPurpose).assertIsDisplayed()
    }

    private fun assertVisibleExcerptMatch(keyword: String, contains: String = keyword) {
        val layout = resultText(contains, substring = true).textLayoutResult()
        val text = layout.layoutInput.text
        val match = text.text.indexOf(keyword)
        assertTrue(layout.lineCount in 1..2)
        val fitsLine =
            match >= 0 &&
                match + keyword.length <= layout.getLineEnd(layout.lineCount - 1, visibleEnd = true)
        assertTrue("Expected the keyword in the visible excerpt", fitsLine)
        // A result's snippet: iOS Subheadline (bodyMedium, 15 sp at the 1.3 ratio).
        assertEquals(15.sp, layout.layoutInput.style.fontSize)
        assertEquals(19.5.sp, layout.layoutInput.style.lineHeight)
        val style = text.spanStyles.single()
        assertEquals(match, style.start)
        assertEquals(match + keyword.length, style.end)
        assertEquals(FontWeight.Bold, style.item.fontWeight)
        assertEquals(resolvePalette(OkouColorPalette.DEFAULT, false).onSurface, style.item.color)
    }

    @Test
    fun aLateResultDoesNotTakeFocusFromTheSearchField() {
        val search = ChatSearchState("Release")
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
        val messages = (1..2).map { messageHit("chat-$it", it.toLong(), "Release note $it", 0..6) }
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
        val search = ChatSearchState("Release")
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
        val search = ChatSearchState("Release")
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
        text(next.title).assertDisplayedAndFocused()
        tag("chat_search_query").assertTextContains("Release")
    }

    @Test
    fun blankAllListsOnlyRecentChatsAndItsChipsReachEveryCatalog() {
        val chats = listOf(confirmedChat("release", "Release checklist"), confirmedChat())
        val selected = mutableListOf<String>()
        setSearchContent(
            ChatSearchState(),
            state = { chatState(chats) },
            focusOnEntry = true,
            recentlyOpened = { listOf("chat") },
            onOpenWorkflow = {},
            onOpenArtifact = { _, _ -> },
            onOpenConnector = {},
            onOpenComputer = {},
            onSelectType = {
                selected += it.name
                true
            },
        )
        val results = tag("chat_search_results").bounds()
        val heading = resultText("Recent chats").displayedBounds()
        assertEquals(8.dp, heading.top - results.top)
        assertEquals(8.dp, clickableText("Launch plan").bounds().top - heading.bottom)
        text("Release checklist").assertDoesNotExist()
        val field = tag("chat_search_query").assertIsFocused()
        val catalogs = listOf("Workflows", "Artifacts", "Connectors", "Computers")
        for (type in catalogs) {
            typeTab(type).scrollAndClick().assertIsSelected()
            field.assertIsNotFocused()
            resultText("Recent chats").assertDoesNotExist()
            typeTab("All").scrollAndClick()
            resultText("Recent chats").assertIsDisplayed()
        }
        assertEquals(catalogs.flatMap { listOf(it, "All") }, selected)
        field.focus(assertSuccess = false).performTextInput("release")
        resultText("Recent chats").assertDoesNotExist()
        text("Release checklist").assertIsDisplayed()
        desc("Clear search").performClick()
        resultText("Recent chats").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "b+zh+Hans-w320dp-h800dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun darkEmptyStateAtTwoHundredPercentFitsLocalizedText() =
        withTestFontScale(2f, recreate = { compose.activityRule.scenario.recreate() }) {
            assertEquals(2f, compose.activity.resources.configuration.fontScale, 0f)
            setSearchContent(
                ChatSearchState("发布", type = WorkspaceSearchType.Messages),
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
                val node = unmergedText(label).assertIsDisplayed()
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
        val expected =
            listOf("All", "Chats", "Messages", "Workflows", "Artifacts", "Connectors", "Computers")
        assertEquals(expected, WorkspaceSearchType.entries.map { it.name })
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
        setSearchContent(
            search,
            state = { chatState(chats) },
            remote = { remoteResults("Launch", ready(hits)) },
            onOpenMessage = { opened = it },
        )
        resultText("Launch budget").assertDoesNotExist()
        resultText("Mar 5, 2024 · 3 matches").assertIsDisplayed()
        resultText("Mar 5, 2024").assertIsDisplayed()
        assertTrue(
            clickableText("Plan").bounds().bottom <= clickableText("Weekly notes").bounds().top,
        )
        resultText("Messages").assert(hasCount("Results: 4"))
        val metadata = resultText("Mar 5, 2024").textLayoutResult().layoutInput.style
        assertEquals(12.sp, metadata.fontSize)
        clickableText("Plan").performClick()
        assertEquals(hits.first(), opened)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun rowsShareOneTextEdgeAndDivideOnlyInsideTheirGroup() {
        setSearchContent(
            ChatSearchState("Launch"),
            state = { chatState(confirmedChat(), confirmedChat("second", "Launch retro")) },
            remote = {
                remoteResults(
                    "Launch",
                    readyOf(messageHit("chat", 2L, "The Launch brief", 4..9)),
                    readyOf(
                        artifactHit("file", "Launch file"),
                        artifactHit("site", "Launch site", ArtifactKind.Website),
                    ),
                )
            },
            onOpenArtifact = { _, _ -> },
        )
        for (label in listOf("Launch retro", "The Launch brief", "Launch file", "Launch site")) {
            assertEquals(label, 48.dp, resultText(label).bounds().left)
        }
        for (heading in listOf("Chats", "Messages", "Artifacts")) {
            assertEquals(heading, 16.dp, resultText(heading).bounds().left)
        }
        fun pixels(label: String) = clickableText(label).pixels()
        fun divided(label: String): Boolean {
            val row = pixels(label)
            // Clear of the text, left of the divider's 16 dp end.
            val x = row.width - row.width / 8
            return row[x, row.height - 1] != row[x, 1]
        }
        val second = clickableText("Launch retro")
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
            state = { chatState(confirmedChat()) },
            remote = { remoteResults("Launch", ready(), artifacts) },
            onOpenArtifact = { _, _ -> },
        )
        fun chips() = WorkspaceSearchType.entries.map { typeTab(it.name).bounds() }
        val before = chips()
        resultText("Chats").assert(hasCount("Results: 1"))
        compose.runOnIdle {
            artifacts =
                ready(List(5) { artifactHit("file-$it", "Launch $it") }, nextCursor = "next")
        }
        assertSearchCount("Artifacts", 5, hasMore = true)
        assertEquals(before, chips())
    }

    @Test
    fun blankMessagesCentersTheSharedEmptyState() {
        setSearchContent(ChatSearchState(type = WorkspaceSearchType.Messages))
        val viewport = tag("chat_search_results").bounds()
        val art = tag("content-empty-illustration").displayedBounds()
        assertEquals(52f, (art.right - art.left).value, 1f)
        assertEquals(200f, ((art.left + art.right) / 2).value, 1f)
        assertTrue(text("Search messages").displayedBounds().top > art.bottom)
        assertTrue(art.top - viewport.top > 100.dp)
        assertDisplayedWithout("Find a message by any word in it.", "Search all types")
    }
}

internal class WorkspaceSearchScreenTest : WorkspaceSearchScreenTestFixture() {
    @Test
    fun topMatchesDistinguishAndroidPhonesFromComputers() {
        val remoteDeviceItem =
            RemoteDeviceItem(
                "phone",
                "Work Pixel",
                accessAllowed = false,
                isAndroidHost = true,
            )
        val phone = SearchComputerHit(remoteDeviceItem)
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
    fun availableMatchesRemainVisibleWithoutAnIncompleteTotal() {
        val hits = (1..5).map { workflowHit("release-$it", displayName = "Release $it") }
        var read by mutableStateOf<SearchRead<SearchWorkflowHit>>(ready(hits))
        val search = ChatSearchState("Release")
        setSearchContent(search, workflowResults = { read }, onOpenWorkflow = {})

        resultText("Top match").assertIsDisplayed()
        resultText("Release 1").assertIsDisplayed()
        resultText("Release 4").assertIsDisplayed()
        resultText("Release 5").assertDoesNotExist()
        assertSearchCount("Workflows", 5)
        for (refresh in listOf(SearchRefresh.Reading, SearchRefresh.Failed)) {
            compose.runOnIdle { read = ready(hits, refresh = refresh) }
            resultText("Release 1").assertIsDisplayed()
            assertSearchCount("Workflows", null)
        }
        compose.runOnIdle { read = ready() }
        resultText("Workflows").assertDoesNotExist()
        resultText("Release 1").assertDoesNotExist()
        compose.runOnIdle { read = SearchRead.AccessLost }
        resultText("Workflows").assertDoesNotExist()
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
            typeTab(tab).scrollAndClick()
            if (focused) query.assertIsFocused() else query.assertIsNotFocused()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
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
        // Plain full-width rows; the glyph shares the chips' 16 dp edge, 32 dp before the title.
        assertEquals(tag("chat_search_results").bounds().left, row.bounds().left)
        assertEquals(all.bounds().left + 32.dp, title.bounds().left)
        assertMissing("Launch message 2")
        val viewAllArtifacts = desc("View all Artifacts").performScrollTo()
        val actionBounds = viewAllArtifacts.bounds()
        val resultsBounds = tag("chat_search_results").bounds()
        val matcher =
            hasText("View all") and hasAnyAncestor(hasContentDescription("View all Artifacts"))
        val actionLabel = compose.onNode(matcher, useUnmergedTree = true)
        // The label, not its press area, ends on the page's 16 dp edge.
        assertEquals(16f, (resultsBounds.right - actionLabel.bounds().right).value, 0.5f)
        assertTrue(actionBounds.bottom - actionBounds.top >= 48.dp)
        assertTrue(actionBounds.right - actionBounds.left >= 48.dp)
        fun assertDefaultActionTypography(node: SemanticsNodeInteraction) {
            val style = node.textLayoutResult().layoutInput.style
            val expectedPrimary = resolvePalette(OkouColorPalette.DEFAULT, dark = false).primary
            assertEquals(expectedPrimary, style.color)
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
        assertDefaultActionTypography(
            compose.onAllNodes(hasText("View all"), useUnmergedTree = true)[0],
        )
        viewAllMessages.performClick()
        query.assertTextContains("Launch")
        messagesTab.assertIsSelected().assertIsFocused()
        unmergedText("Launch message 4").assertIsDisplayed()
        compose.runOnIdle { search.restoreQuery("Missing") }
        assertDisplayed("No results")
        assertDefaultActionTypography(unmergedText("Search all types"))
        val recover = clickableText("Search all types")
        val recoveryBounds = recover.bounds()
        assertTrue(recoveryBounds.bottom - recoveryBounds.top >= 48.dp)
        assertTrue(recoveryBounds.right - recoveryBounds.left >= 48.dp)
        recover.performClick()
        query.assertTextContains("Missing")
        all.assertIsSelected().assertIsFocused()
        assertEquals(16.dp, all.bounds().left)
        assertDisplayed("No results")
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
        typeTab("Connectors").scrollAndAssertDisplayed()
        val connectorLayout = unmergedText("Connectors").textLayoutResult()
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
                remoteResults("Launch", ready(), readyOf(artifactHit("file", "Launch brief")))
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
        val chatTitle = unmergedText("Launch plan").bounds()
        assertEquals(56.dp, chatRow.bottom - chatRow.top)
        assertEquals(48.dp, chatTitle.left - chatRow.left)
        assertEquals(16.dp, firstChatHeading.bounds().left)
        assertEquals(8.dp, chatRow.top - firstChatHeading.bounds().bottom)
        assertEquals(12.dp, firstArtifactHeading.bounds().top - chatRow.bottom)
        val artifact = clickableText("Launch brief").bounds()
        assertTrue(artifact.bottom - artifact.top >= 72.dp)
    }

    @Test
    fun coldRemoteReadSkipsFeedbackWhenTheResponseIsFast() {
        val readClock = TestTimeSource()
        val origin = readClock.markNow()
        val search =
            ChatSearchState("Launch", type = WorkspaceSearchType.Messages) {
                origin.elapsedNow().inWholeMilliseconds
            }
        var startedAt by mutableStateOf<TimeMark?>(null)
        var messages by mutableStateOf<SearchRead<SearchMessageHit>>(SearchRead.Scheduled)
        setSearchContent(
            search,
            remote = { remoteResults(search.keyword, messages, messagesReadStartedAt = startedAt) },
        )
        val loading = text("Searching messages…")
        val empty = text("No results")
        advance(320)
        assertMissing(loading, empty)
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
        assertMissing(loading, empty)
        advance(280)
        loading.assertIsDisplayed()
    }

    @Test
    fun aLateMountKeepsTheDeadlineAndATypeChangeRestartsFeedbackForAnActiveRead() {
        animationScale.floatValue = 0f
        val readClock = TestTimeSource()
        val startedAt = readClock.markNow()
        val search =
            ChatSearchState("Launch", type = WorkspaceSearchType.Messages) {
                startedAt.elapsedNow().inWholeMilliseconds
            }
        val chat = confirmedChat()
        var remote by
            mutableStateOf(
                remoteResults("Launch", SearchRead.Retrying, messagesReadStartedAt = startedAt),
            )
        readClock += 260.milliseconds
        compose.runWithManualClock {
            setSearchContent(search, state = { chatState(chat) }, remote = { remote })
            advanceFrame()
            val feedback = text("Searching messages…")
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
            assertDisplayed("Launch plan")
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
            val progress = text("Loading chats…")
            val row = text("Launch plan")
            assertDisplayed(row, progress)
            updateFrame { search.selectType(WorkspaceSearchType.Chats) }
            assertDisplayedWithout(row, progress)
            advance(192)
            progress.assertDoesNotExist()
            advance(96)
            progress.assertIsDisplayed()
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
        val compact = art.displayedBounds()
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
            state = { chatState(chat) },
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
        assertMissing(progress, partial)
        compose.runOnIdle { messages = SearchRead.Loading }
        progress.assertDoesNotExist()
        advance(160)
        progress.assertDoesNotExist()
        compose.runOnIdle { messages = SearchRead.Retrying }
        advance(160)
        assertDisplayedWithout(progress, partial)
        compose.runOnIdle {
            messages = SearchRead.Failed
            artifacts = SearchRead.Scheduled
        }
        progress.assertDoesNotExist()
        assertDisplayedWithout(otherProgress, partial)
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
        assertDisplayedWithout(row, partial)
        compose.runOnIdle {
            messages = ready()
            artifacts = ready()
        }
        partial.assertDoesNotExist()
        compose.runOnIdle { artifacts = SearchRead.Failed }
        partial.assertIsDisplayed()
    }

    @Test
    fun allScopeShowsConnectorsAndKeepsOnePlaceholderForEveryTab() {
        val search = ChatSearchState("Git")
        var openedConnector: SearchConnectorHit? = null
        val connector = connectorHit("github", "GitHub", "Code hosting", category = "Developer")
        setSearchContent(
            search,
            remote = {
                val artifacts = readyOf(artifactHit("file", "Git notes"), nextCursor = "next")
                remoteResults("Git", messages = SearchRead.Failed, artifacts = artifacts)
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
        text("GitHub").assertDisplayedAndClick()
        assertDisplayed("Connector", "Personal Git")
        desc("View all Artifacts").scrollAndAssertDisplayed()
        resultText("Artifacts").assert(hasCount("At least 1 results"))
        // A promoted match still counts in its own kind's heading.
        resultText("Workflows").assert(hasCount("Results: 2"))
        resultText("Messages").assertDoesNotExist()
        assertEquals(connector, openedConnector)
        compose.runOnIdle { search.clearQuery() }
        for (type in WorkspaceSearchType.entries) {
            typeTab(type.name).scrollAndClick()
            text("Search").assertIsDisplayed()
        }
    }

    @Test
    fun unavailableResultsReplaceTheLoadingRowAndPreserveSearchConditions() {
        val search = ChatSearchState("Missing")
        var chats by mutableStateOf(ChatListUiState(listPhase = ChatReadPhase.Loading))
        var remote by
            mutableStateOf(
                remoteResults("Missing", SearchRead.Failed, SearchRead.Failed),
            )
        var workflows by mutableStateOf<SearchRead<SearchWorkflowHit>>(SearchRead.Failed)
        fun setChats(next: ChatListUiState) = compose.runOnIdle { chats = next }
        fun setMessages(next: SearchRead<SearchMessageHit>) = onIdle {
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
        assertDisplayedWithout(text("Loading chats…"), failure)
        setChats(ChatListUiState(listReadFailure = ChatListReadFailure.NeedsRetry))
        failure.assertIsDisplayed().assert(politeLiveRegion)
        assertMissing(retry, text("Loading chats…"), partial)
        setChats(ChatListUiState(confirmedAt = 1))
        assertDisplayedWithout(failure, text("No results"))
        all.assertIsSelected()
        query.assertTextContains("Missing")
        setChats(chats.withUpdates(listReadFailure = ChatListReadFailure.NeedsRetry))
        typeTab("Chats").performClick()
        assertMissing(text("Try another search."), partial)
        compose.runOnIdle {
            chats = chats.withUpdates(listReadFailure = null)
            remote = remoteResults("Missing", messages = ready(), artifacts = ready())
        }
        assertDisplayedWithout(text("Try another search."), partial)
        compose.runOnIdle { workflows = ready() }
        all.performClick()
        text("No results").assertIsDisplayed()
        query.assertTextContains("Missing")
        val emptyMessages = text("Recent messages may take time to appear in search.")
        val emptyArt = tag("content-empty-illustration")
        val loading = text("Searching messages…")
        setMessages(ready(refresh = SearchRefresh.Scheduled))
        typeTab("Messages").performClick()
        advance(320)
        assertMissing(emptyMessages, emptyArt, loading)
        setMessages(ready(refresh = SearchRefresh.Reading))
        emptyMessages.assertDoesNotExist()
        advance(280)
        loading
            .assertIsDisplayed()
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo))
        setMessages(ready(refresh = SearchRefresh.Failed))
        failure.assertIsDisplayed()
        assertMissing(emptyMessages, partial, loading)
        typeTab("Chats").performClick()
        partial.assertDoesNotExist()
        typeTab("Messages").performClick()
        failure.assertIsDisplayed()
        setMessages(ready())
        assertDisplayed(emptyMessages, emptyArt)
        partial.assertDoesNotExist()
        setMessages(ready(refresh = SearchRefresh.Reading))
        // A young refresh keeps the confirmed empty state; once it shows, it stands in its place.
        loading.assertDoesNotExist()
        assertDisplayed(emptyMessages, emptyArt)
        advance(280)
        loading.assertIsDisplayed()
        assertMissing(emptyMessages, emptyArt, failure)
        setMessages(ready(refresh = SearchRefresh.Failed))
        failure.assertIsDisplayed()
        assertMissing(emptyMessages, emptyArt, partial, loading)
        typeTab("Messages").assertIsSelected()
        query.assertTextContains("Missing")
        setMessages(ready())
        assertDisplayedWithout(emptyMessages, failure)
        setMessages(SearchRead.AccessLost)
        assertMissing(emptyMessages, partial)
    }

    @Test
    fun theLoadingRowStaysVisibleWhileResolvingChatsForMessageHits() {
        val search = ChatSearchState("Launch", type = WorkspaceSearchType.Messages)
        val readClock = TestTimeSource()
        val hit = messageHit("chat", 23L, "Launch brief is ready")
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
                    chats.withUpdates(
                        listPhase = ChatReadPhase.Loading,
                        listSkeletonStartedAt = readClock.markNow(),
                    )
            }
            loading.assertIsDisplayed()
            val chat = confirmedChat(id = hit.threadId)
            updateFrame { chats = chatState(chat, confirmedAt = 2) }
            unmergedText(hit.content).assertIsDisplayed()
            loading.assertDoesNotExist()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun oneLoadingRowStandsInTheMessagesSectionOnTheRowsEdges() {
        val search = ChatSearchState("Launch")
        var messages by mutableStateOf<SearchRead<SearchMessageHit>>(SearchRead.Retrying)
        animationScale.floatValue = 0f
        setSearchContent(
            search,
            state = { chatState(confirmedChat()) },
            remote = {
                val artifacts = readyOf(artifactHit("file", "Launch brief"))
                remoteResults("Launch", messages = messages, artifacts = artifacts)
            },
            onOpenArtifact = { _, _ -> },
        )
        val loading = text("Searching messages…")
        advance(280)
        val matcher =
            SemanticsMatcher.expectValue(
                SemanticsProperties.ProgressBarRangeInfo,
                ProgressBarRangeInfo.Indeterminate,
            )
        loading.assert(matcher)
        fun heading(label: String) = resultText(label).bounds()
        val label = unmergedText("Searching messages…").bounds()
        assertEquals(unmergedText("Launch brief").bounds().left, label.left)
        assertTrue(clickableText("Launch plan").bounds().bottom <= heading("Messages").top)
        assertTrue(heading("Messages").bottom <= label.top)
        assertTrue(label.bottom <= heading("Artifacts").top)
        val pixels = loading.pixels()
        advance(600)
        val later = loading.pixels()
        val diagnostic = "Reduced motion holds the spinner still"
        assertTrue(diagnostic, pixels.buffer.contentEquals(later.buffer))
        // The first match takes the row's place under the same heading.
        val messagesTop = heading("Messages").top
        onIdle { messages = readyOf(messageHit("chat", 2L, "The Launch note", 4..9)) }
        loading.assertDoesNotExist()
        assertEquals(messagesTop, heading("Messages").top)
        text("The Launch note").assertIsDisplayed()
    }

    @Test
    fun blankSearchBoundsChatListReadsAndUpdatesRecentsOnRefresh() {
        val rows =
            List(18_000) { index ->
                testConfirmedChat(
                    id = "chat-$index",
                    title = "Chat $index",
                    archived = index % 5 == 0,
                    hidden = if (index % 11 == 0) true else null,
                )
            }
        var reads = 0
        fun countingList(source: List<ConfirmedChat>) =
            object : AbstractList<ConfirmedChat>() {
                override val size = source.size

                override fun get(index: Int): ConfirmedChat {
                    reads++
                    return source[index]
                }
            }
        val search = ChatSearchState()
        var list by mutableStateOf(chatState(countingList(rows)))
        var recents by mutableStateOf<List<String>>(emptyList())
        var remote by mutableStateOf<WorkspaceSearchResults?>(null)
        val resolved = mutableListOf<Set<String>>()
        setSearchContent(
            search,
            state = { list },
            remote = { remote },
            recentlyOpened = { recents },
            resolveMessageChats = { ids ->
                resolved += ids
                ids
            },
        )

        // Blank All with no saved IDs stops as soon as eight eligible chats are collected.
        resultText("Recent chats").assertIsDisplayed()
        assertDisplayed("Chat 1", "Chat 9")
        assertMissing("Chat 0", "Chat 5", "Chat 12")
        compose.runOnIdle { assertEquals(10, reads) }

        // Switching between blank All, Chats, and Messages does not index the full list.
        compose.runOnIdle { reads = 0 }
        typeTab("Chats").performClick()
        assertDisplayed("Chat 1", "Chat 9")
        compose.runOnIdle { assertEquals(0, reads) }
        typeTab("Messages").performClick()
        assertDisplayed("Search messages")
        compose.runOnIdle { assertEquals(0, reads) }
        typeTab("All").performClick()
        assertDisplayed("Chat 1", "Chat 9")
        compose.runOnIdle { assertEquals(10, reads) }

        // Mixed saved IDs preserve order while excluding hidden, archived, and missing entries.
        compose.runOnIdle {
            reads = 0
            recents = listOf("chat-12", "chat-11", "chat-10", "chat-2", "missing", "chat-7")
        }
        assertDisplayed("Chat 12", "Chat 2", "Chat 7")
        assertMissing("Chat 11", "Chat 10", "Chat 1")
        assertTrue(clickableText("Chat 12").bounds().bottom <= clickableText("Chat 2").bounds().top)
        assertTrue(clickableText("Chat 2").bounds().bottom <= clickableText("Chat 7").bounds().top)

        // All-present saved IDs stop once every requested row is found.
        compose.runOnIdle {
            reads = 0
            recents = listOf("chat-12", "chat-11", "chat-10", "chat-2")
        }
        assertDisplayed("Chat 12", "Chat 2")
        assertMissing("Chat 11", "Chat 10", "Chat 7")
        compose.runOnIdle { assertEquals(13, reads) }

        // Refreshing the list drops revoked and archived saved rows and falls back to eight rows.
        val refreshed =
            rows.mapNotNull { chat ->
                when (chat.id) {
                    "chat-12" -> null
                    "chat-2" -> chat.copy(archived = true)
                    else -> chat
                }
            }
        compose.runOnIdle {
            reads = 0
            list = chatState(countingList(refreshed), confirmedAt = 2)
        }
        assertDisplayed("Chat 1", "Chat 13")
        assertMissing("Chat 12", "Chat 2", "Chat 14")
        compose.runOnIdle { assertEquals(refreshed.size + 13, reads) }

        // Typing a query resolves message hits and counts; clearing returns to blank recents.
        compose.runOnIdle {
            search.restoreQuery("Chat 17999")
            remote =
                remoteResults(
                    "Chat 17999",
                    messages =
                        readyOf(
                            messageHit("chat-1", 2L, "Chat 17999 first"),
                            messageHit("chat-11", 3L, "Hidden chat match"),
                            messageHit("missing-msg-chat", 4L, "Pending chat match"),
                        ),
                )
        }
        compose.runOnIdle { assertEquals(listOf(setOf("missing-msg-chat")), resolved) }
        assertSearchCount("Chats", 1)
        assertSearchCount("Messages", null)
        compose.runOnIdle {
            reads = 0
            remote =
                remoteResults(
                    "Chat 17999",
                    messages =
                        readyOf(
                            messageHit("chat-1", 2L, "Chat 17999 first"),
                            messageHit("chat-1", 5L, "Chat 17999 second"),
                            messageHit("chat-11", 3L, "Hidden chat match"),
                        ),
                )
        }
        assertSearchCount("Chats", 1)
        assertSearchCount("Messages", 2)
        resultText("Chat 17999 first").assertIsDisplayed()
        assertMissing("Hidden chat match")
        compose.runOnIdle { assertEquals(12, reads) }
        desc("Clear search").performClick()
        resultText("Recent chats").assertIsDisplayed()
        assertDisplayed("Chat 1", "Chat 13")
    }
}
