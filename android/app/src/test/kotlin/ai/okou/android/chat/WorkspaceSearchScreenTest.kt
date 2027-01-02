package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.artifacts.*
import ai.okou.android.connectors.ConnectorEntry
import ai.okou.android.remotedevices.RemoteDeviceDirectoryUiState
import ai.okou.android.remotedevices.RemoteDeviceItem
import ai.okou.android.remotedevices.RemoteDeviceReadFailure
import ai.okou.android.remotedevices.SavedComputer
import ai.okou.android.remotedevices.rememberComputersCatalogSections
import ai.okou.android.runWithManualClock
import ai.okou.android.state.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import kotlin.time.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp")
internal abstract class WorkspaceSearchScreenTestFixture : ActivityComposeFixture() {
    protected val animationScale = mutableFloatStateOf(1f)
    override val composeEffectContext = TestMotionDurationScale(animationScale)

    protected fun typeTab(type: String) = tag("search_type_$type")

    protected fun clickableText(label: String) = node(hasText(label) and hasClickAction())

    protected fun <T> ready(
        rows: List<T> = emptyList(),
        nextCursor: String? = null,
        refresh: SearchRefresh = SearchRefresh.Idle,
    ) = SearchRead.Ready(rows, nextCursor, refresh)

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
        computerResults: @Composable () -> SearchRead<SearchComputerHit>? = { null },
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
                            computerResults = computerResults(),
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
    fun blankMessagesCentersTheSharedEmptyState() {
        setSearchContent(ChatSearchState(type = WorkspaceSearchType.Messages))
        val viewport = tag("chat_search_results").bounds()
        val art = tag("content-empty-illustration").displayedBounds()
        assertTrue(text("Search messages").displayedBounds().top > art.bottom)
        assertTrue(art.top - viewport.top > 100.dp)
        assertDisplayedWithout("Find a message by any word in it.", "Search all types")
    }
}

internal class WorkspaceSearchScreenTest : WorkspaceSearchScreenTestFixture() {
    @Test
    fun allSearchKeepsSavedComputerResultsInPlaceUntilLiveStatusAndActionsArrive() {
        val top = SavedComputer("top", "Lab")
        val ten = SavedComputer("ten", "My Lab 10")
        val two = SavedComputer("two", "My Lab 2")
        val state =
            RemoteDeviceDirectoryUiState(
                savedComputers = listOf(ten, SavedComputer("other", "Office"), two, top),
                directoryRefreshing = true,
            )
        var directory by mutableStateOf(state)
        val search = ChatSearchState("lab")
        lateinit var results: SearchRead<SearchComputerHit>
        var opened: String? = null
        setSearchContent(
            search,
            computerResults = {
                val sections =
                    rememberComputersCatalogSections(
                        directory,
                        ComputersDirectoryScope.All,
                        search.keyword,
                    )
                val current = directory.searchCatalog(sections)
                SideEffect { results = current }
                current
            },
            onOpenComputer = { opened = it.id },
            width = { 320.dp },
            fontScale = { 1.5f },
        )
        fun titlePositions() =
            listOf(top, two, ten).map {
                text(it.displayName, useUnmergedTree = true).displayedBounds().top
            }
        val positions = titlePositions()
        compose.runOnIdle {
            assertEquals(
                ready(
                    listOf(SearchComputerHit(top), SearchComputerHit(two), SearchComputerHit(ten)),
                    refresh = SearchRefresh.Reading,
                ),
                results,
            )
        }
        clickableText(top.displayName).assertDoesNotExist()
        clickableText(two.displayName).assertDoesNotExist()
        assertSearchCount("Computers", null)
        val finished = state.copy(directoryRefreshing = false)
        compose.runOnIdle {
            val live = state.savedComputers.map { RemoteDeviceItem(it.id, it.displayName) }
            directory = finished.copy(devices = live)
        }
        assertSearchCount("Computers", 3)
        assertEquals(positions, titlePositions())
        clickableText(top.displayName).assertIsDisplayed()
        clickableText(two.displayName)
            .assertTextContains("No connection", substring = true)
            .performClick()
        assertEquals(two.id, opened)
        compose.runOnIdle { directory = finished.copy(devices = emptyList()) }
        text(two.displayName).assertDoesNotExist()
        assertSearchCount("Computers", null)
        compose.runOnIdle {
            assertEquals(ready<SearchComputerHit>(), results)
            directory = finished.copy(directoryFailure = RemoteDeviceReadFailure.Unavailable)
        }
        compose.runOnIdle {
            assertEquals(SearchRead.AccessLost, results)
            directory = state
            search.restoreQuery("Missing")
        }
        compose.runOnIdle { assertEquals(SearchRead.Loading, results) }
    }

    @Test
    fun sameQueryShowsAllChatMatchesOnlyInTheChatsTab() {
        val chats = (1..3).map { confirmedChat("chat-$it", "Launch chat $it") }
        var list by mutableStateOf(chatState())
        setSearchContent(ChatSearchState("Launch"), state = { list })
        val rows = compose.onAllNodesWithText("Launch chat", substring = true)
        val viewAll = desc("View all Chats")

        for (count in 0..chats.size) {
            compose.runOnIdle { list = chatState(chats.take(count)) }
            rows.assertCountEquals(minOf(count, 2))
            if (count > 0) assertSearchCount("Chats", count)
            if (count > 2) {
                viewAll.performClick()
            } else {
                viewAll.assertDoesNotExist()
                typeTab("Chats").performClick()
            }
            typeTab("Chats").assertIsSelected()
            rows.assertCountEquals(count)
            viewAll.assertDoesNotExist()
            typeTab("All").performClick()
            rows.assertCountEquals(minOf(count, 2))
        }
        typeTab("Messages").performClick()
        rows.assertCountEquals(0)
        tag("chat_search_query").assertIsNotFocused().assertTextContains("Launch")
        typeTab("All").performClick()
        rows.assertCountEquals(2)
        assertSearchCount("Chats", 3)
    }

    @Test
    fun returningFromBlankMessagesUsesTheCurrentRecentOrderAndVisibility() {
        val first = confirmedChat("one", "First chat")
        val second = confirmedChat("two", "Second chat")
        var list by mutableStateOf(chatState(first, second))
        var recents by mutableStateOf(listOf(second.id, first.id))
        setSearchContent(ChatSearchState(), state = { list }, recentlyOpened = { recents })
        val query = tag("chat_search_query")
        val firstRow = text("First chat")
        val secondRow = text("Second chat")
        assertTrue(secondRow.displayedBounds().top < firstRow.displayedBounds().top)

        compose.runWithManualClock {
            typeTab("Chats").performClick()
            advanceFrame()
            typeTab("Messages").performClick()
            advanceFrame()
            assertDisplayedWithout("Search messages", "Recent chats", "First chat", "Second chat")
            query.assertIsFocused()
            typeTab("All").performClick()
            advanceFrame()
            typeTab("All").assertIsSelected()
            query.assertIsNotFocused()
            assertDisplayedWithout("Recent chats", "Search messages")
            assertTrue(secondRow.displayedBounds().top < firstRow.displayedBounds().top)
        }

        typeTab("Messages").performClick()
        compose.runOnIdle { recents = listOf(first.id, second.id) }
        typeTab("All").performClick()
        assertTrue(firstRow.displayedBounds().top < secondRow.displayedBounds().top)
        typeTab("Messages").performClick()
        compose.runOnIdle { list = chatState(first.copy(hidden = true), second) }
        typeTab("All").performClick()
        assertDisplayedWithout("Second chat", "First chat")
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
        advanceAndExpect(320) { assertMissing(progress, partial) }
        compose.runOnIdle { messages = SearchRead.Loading }
        progress.assertDoesNotExist()
        advanceAndExpect(160) { progress.assertDoesNotExist() }
        compose.runOnIdle { messages = SearchRead.Retrying }
        advanceAndExpect(160) { assertDisplayedWithout(progress, partial) }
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
        advanceAndExpect(5_300) { partial.assertDoesNotExist() }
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
}
