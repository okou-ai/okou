package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.generated.Indicators
import ai.okou.android.api.generated.IndicatorsThreadsValue as IndicatorValue
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.designsystem.foundations.okouColors
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.lifecycle.ViewModelStore
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp-mdpi")
internal class CollapsedProjectActivityUiTest : ComposeRuleFixture {
    @get:Rule override val compose = createAndroidComposeRule<ComponentActivity>()

    private class InMemoryPreferences : DataStore<Preferences> {
        private val current = MutableStateFlow(emptyPreferences())
        override val data = current

        override suspend fun updateData(
            transform: suspend (t: Preferences) -> Preferences,
        ): Preferences {
            val next = transform(current.value)
            current.value = next
            return next
        }
    }

    private fun projectId(index: Int) = "project-${index.toString().padStart(2, '0')}"

    private fun projectName(index: Int) = "Project ${index.toString().padStart(2, '0')}"

    private fun chatId(projectIndex: Int, chatIndex: Int) =
        "chat-${projectIndex.toString().padStart(2, '0')}-${chatIndex.toString().padStart(2, '0')}"

    private fun stateDesc(value: String) =
        SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, value)

    private val noStateDesc = SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription)

    @Composable
    private fun TestChatListScreen(
        state: ChatListUiState,
        projectExpansion: ProjectExpansionModel?,
    ) {
        ChatListScreen(
            state = state,
            draftIds = remember { mutableStateOf(emptySet()) },
            open = {},
            provisionalChats = emptyList(),
            openProvisional = {},
            performRowAction = { _, _ -> false },
            moveFocus = null,
            onMoveFocusFinished = {},
            manageChat = { _, _ -> },
            renameProject = { _, _ -> },
            setProjectArchived = { _, _ -> false },
            stepProject = { _, _ -> false },
            renameFocus = null,
            onRenameFocusFinished = {},
            requestDeleteProject = {},
            confirmingProjectDelete = null,
            projectExpansion = projectExpansion,
            listState = rememberLazyListState(),
            undoReturnFocus = remember { DirectoryReturnFocus() },
            newChat = {},
            selectFilter = {},
            selectedChatId = null,
            wide = false,
            newChatEnabled = true,
            chatActionsEnabled = true,
            cachedRowsOpen = false,
            startupPending = false,
            startupRecovery = null,
            ground = { Color.White },
            forYou = null,
            feedback = {},
        )
    }

    @Test
    fun populatedInboxWithoutArchivesSkipsASecondScan() = assertInboxReadBudget(archiveLast = false)

    @Test
    fun populatedInboxWithAnArchiveAtTheEndSkipsASecondScan() =
        assertInboxReadBudget(archiveLast = true)

    private fun assertInboxReadBudget(archiveLast: Boolean) {
        val count = 100
        val rows =
            List(count) { i ->
                testConfirmedChat("chat-$i", "Chat $i", archived = archiveLast && i == count - 1)
            }
        val initial = CountingThreads(rows)
        var state by
            mutableStateOf(
                ChatListUiState(
                    threads = initial,
                    listPhase = ChatReadPhase.Ready,
                    confirmedAt = 100L,
                    source = ChatListSource.Network,
                    projectList = ProjectListUiState(source = ChatListSource.Network),
                ),
            )
        compose.setOkouContent { TestChatListScreen(state, projectExpansion = null) }
        text("Chat 0").assertIsDisplayed()
        compose.runOnIdle {
            assertTrue("Initial reads: ${initial.reads}", initial.reads < 2 * rows.size)
        }

        // Rename the first row so list equality checks stop before the rest of the list.
        val renamed = CountingThreads(listOf(rows.first().copy(title = "Renamed")) + rows.drop(1))
        updateAndSettle { state = state.copy(threads = renamed) }
        text("Renamed").assertIsDisplayed()
        compose.runOnIdle {
            assertTrue("Rename reads: ${renamed.reads}", renamed.reads < 2 * rows.size)
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun lazyCollapsedHeadersSkipOffscreenProjectsOnIndicatorUpdatesAndCacheAcrossDraws() {
        val projectCount = 40
        val chatsPerProject = 20
        val projects = List(projectCount) { p -> confirmedProject(projectName(p), projectId(p)) }
        val rowsByProject =
            List(projectCount) { p ->
                List(chatsPerProject) { c ->
                    val ordinal = p * chatsPerProject + c
                    testConfirmedChat(
                        id = chatId(p, c),
                        title = "Chat $p-$c",
                        projectId = projectId(p),
                        muted = ordinal % 15 == 14,
                    )
                }
            }
        val countingByProject = rowsByProject.map(::CountingThreads)
        val fixedUnread = (0 until projectCount).mapTo(hashSetOf()) { chatId(it, 1) }
        var indicators by
            mutableStateOf<Map<String, IndicatorValue>>(
                mapOf(chatId(0, 0) to IndicatorValue.ACTIVE),
            )
        var unreadIds by mutableStateOf<Set<String>>(fixedUnread)
        var expandedIds by mutableStateOf(emptySet<String>())
        val drawTick = mutableIntStateOf(0)
        val unrelatedTick = mutableIntStateOf(0)
        var targetDrawPasses = 0

        compose.setContent {
            val activeIds = remember(indicators) { indicators.activeChatIds() }
            val unrelated = unrelatedTick.intValue
            val listState = rememberLazyListState()
            LazyColumn(
                Modifier.size(width = 360.dp, height = 240.dp).testTag("collapsed_list"),
                state = listState,
            ) {
                items(projectCount, key = { projects[it].id }) { index ->
                    val project = projects[index]
                    val collapsed = project.id !in expandedIds
                    val activity =
                        rememberCollapsedProjectActivity(
                            collapsed,
                            countingByProject[index],
                            activeIds,
                            unreadIds,
                        )
                    val label =
                        "${project.name}:${activity?.unread}:${activity?.running}:$unrelated"
                    Text(
                        label,
                        Modifier.height(48.dp).drawWithContent {
                            drawTick.intValue
                            if (index == 35) targetDrawPasses++
                            drawContent()
                        },
                    )
                }
            }
        }

        val offscreenRange = 20 until projectCount
        compose.runOnIdle {
            for (index in offscreenRange) {
                assertEquals(
                    "Offscreen project $index should not be scanned on initial composition",
                    0,
                    countingByProject[index].reads,
                )
            }
            countingByProject.forEach(CountingThreads::reset)
        }

        // Ten single-indicator updates must not scan offscreen collapsed projects.
        for (step in 0 until 10) {
            val activeProject = 20 + step
            updateAndSettle {
                indicators = mapOf(chatId(activeProject, 0) to IndicatorValue.ACTIVE)
            }
        }
        compose.runOnIdle {
            for (index in offscreenRange) {
                assertEquals(
                    "Offscreen project $index should stay unscanned across indicator updates",
                    0,
                    countingByProject[index].reads,
                )
            }
            val eagerReads = projectCount * chatsPerProject * 10
            val totalReads = countingByProject.sumOf { it.reads }
            assertTrue(
                "Expected lazy reads ($totalReads) to stay below eager ($eagerReads)",
                totalReads < eagerReads,
            )
            countingByProject.forEach(CountingThreads::reset)
        }

        // Non-active indicator churn that leaves activeChatIds and unreadIds equal skips scans.
        updateAndSettle { indicators = indicators + (chatId(39, 2) to IndicatorValue.UNREAD) }
        compose.runOnIdle { assertEquals(0, countingByProject.sumOf { it.reads }) }

        // Unrelated recomposition and redraws reuse cached summaries without rescanning.
        updateAndSettle { unrelatedTick.intValue++ }
        updateAndSettle { drawTick.intValue++ }
        compose.runOnIdle { assertEquals(0, countingByProject.sumOf { it.reads }) }

        // Point active activity at an offscreen project, then scroll it into view.
        updateAndSettle { indicators = mapOf(chatId(35, 0) to IndicatorValue.ACTIVE) }
        compose.runOnIdle { assertEquals(0, countingByProject[35].reads) }

        tag("collapsed_list").performScrollToIndex(35)
        compose.waitForIdle()
        val expected35 = collapsedProjectActivity(rowsByProject[35], indicators, unreadIds)
        val targetNode = text("${projectName(35)}:${expected35.unread}:${expected35.running}:1")
        targetNode.assertIsDisplayed()
        val readsAfterScroll = compose.runOnIdle {
            val reads = countingByProject[35].reads
            assertEquals(chatsPerProject, reads)
            reads
        }
        targetNode.captureToImage()
        val drawsBefore = compose.runOnIdle { targetDrawPasses }
        assertTrue(drawsBefore > 0)
        updateAndSettle { drawTick.intValue++ }
        targetNode.captureToImage()
        updateAndSettle { unrelatedTick.intValue++ }
        text("${projectName(35)}:${expected35.unread}:${expected35.running}:2").captureToImage()
        compose.runOnIdle {
            assertTrue(targetDrawPasses > drawsBefore)
            assertEquals(readsAfterScroll, countingByProject[35].reads)
        }

        // Unfolding drops summary calculation; indicator updates while expanded stay unscanned.
        updateAndSettle { expandedIds = setOf(projectId(35)) }
        text("${projectName(35)}:null:null:2").assertIsDisplayed()
        updateAndSettle { indicators = mapOf(chatId(35, 2) to IndicatorValue.ACTIVE) }
        compose.runOnIdle { assertEquals(readsAfterScroll, countingByProject[35].reads) }

        // Re-folding computes current counts once; clearing both sets takes the O(1) empty path.
        updateAndSettle { expandedIds = emptySet() }
        text("${projectName(35)}:1:1:2").assertIsDisplayed()
        val readsAfterRefold = compose.runOnIdle {
            assertEquals(readsAfterScroll + chatsPerProject, countingByProject[35].reads)
            countingByProject[35].reads
        }
        updateAndSettle {
            indicators = emptyMap()
            unreadIds = emptySet()
        }
        text("${projectName(35)}:0:0:2").assertIsDisplayed()
        compose.runOnIdle { assertEquals(readsAfterRefold, countingByProject[35].reads) }
    }

    @Test
    fun deletingACollapsedProjectKeepsScrolledRowActionsAndFocusThroughChatCatchUp() =
        withTouchMode(false) {
            compose.activityRule.scenario.recreate()
            val child = testConfirmedChat(CHAT_IN_PROJECT, "Child", projectId = CHAT_PROJECT)
            val others = List(80) { testConfirmedChat("other-$it", "Other $it") }
            val confirmed = CountingThreads(others + child)
            val detached = others + child.copy(projectId = null)
            val projects =
                ProjectListUiState(
                    rows = listOf(confirmedProject()),
                    phase = ChatReadPhase.Ready,
                    source = ChatListSource.Network,
                )
            var state by
                mutableStateOf(
                    ChatListUiState(
                        threads = others + child,
                        confirmedThreads = confirmed,
                        listPhase = ChatReadPhase.Ready,
                        confirmedAt = 100L,
                        source = ChatListSource.Network,
                        projectList = projects,
                    ),
                )
            compose.setOkouContent { TestChatListScreen(state, projectExpansion = null) }
            assertDisplayed("Research")

            val pending =
                projects.copy(rows = emptyList(), pendingDeletes = mapOf(CHAT_PROJECT to "op"))
            updateAndSettle { state = state.copy(threads = detached, projectList = pending) }
            val list = tag("chat_list")
            list.performScrollToKey("other-40")
            tag("chat_other-40").performSemanticsAction(SemanticsActions.OnLongClick)
            assertDisplayed("Pin chat", "Manage chat")
            text("Manage chat").performClick()

            val deleted =
                projects.copy(rows = emptyList(), confirmedDeleteIds = setOf(CHAT_PROJECT))
            updateAndSettle { state = state.copy(projectList = deleted) }
            list.performScrollToKey(child.id)
            val row = tag("chat_${child.id}")
            row.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
            val position = row.displayedBounds()
            onIdle { assertEquals(0, confirmed.reads) }

            updateAndSettle {
                state =
                    state.copy(
                        confirmedThreads = detached,
                        projectList = projects.copy(rows = emptyList()),
                    )
            }
            assertEquals(position, row.assertIsFocused().displayedBounds())
            row.performSemanticsAction(SemanticsActions.OnLongClick)
            assertDisplayed("Pin chat", "Manage chat")
        }

    @Test
    fun chatListScreenPreservesGroupingAndUpdatesScrolledCollapsedHeadersAcrossMutations() {
        val projectCount = 30
        val projects = List(projectCount) { p -> confirmedProject(projectName(p), projectId(p)) }
        val activeAndUnread =
            testConfirmedChat(id = chatId(25, 0), title = "P25 Active", projectId = projectId(25))
        val unreadOnly =
            testConfirmedChat(id = chatId(25, 1), title = "P25 Unread", projectId = projectId(25))
        val mutedActive =
            testConfirmedChat(
                id = chatId(25, 2),
                title = "P25 Muted",
                projectId = projectId(25),
                muted = true,
            )
        val initialRows = buildList {
            for (p in 0 until projectCount) {
                if (p == 25) {
                    add(activeAndUnread)
                    add(unreadOnly)
                    add(mutedActive)
                } else {
                    add(
                        testConfirmedChat(
                            id = chatId(p, 0),
                            title = "P$p Chat",
                            projectId = projectId(p),
                        ),
                    )
                }
            }
        }
        val countingThreads = CountingThreads(initialRows)
        val identity =
            WorkspaceIdentity("https://api.okou.ai/", "user-a", "session-a", "org-a", "member")
        val store = ViewModelStore()
        try {
            val expansion = store.testModel {
                ProjectExpansionModel(ProjectExpansionStore(InMemoryPreferences()), identity)
            }
            val uiState =
                mutableStateOf(
                    ChatListUiState(
                        threads = countingThreads,
                        listPhase = ChatReadPhase.Ready,
                        confirmedAt = 100L,
                        source = ChatListSource.Network,
                        projectList =
                            ProjectListUiState(
                                rows = projects,
                                phase = ChatReadPhase.Ready,
                                source = ChatListSource.Network,
                            ),
                        indicators = EmptyIndicators,
                    ),
                )
            compose.setOkouContent {
                Box(Modifier.size(width = 400.dp, height = 480.dp)) {
                    TestChatListScreen(uiState.value, expansion)
                }
            }
            compose.waitUntil(5_000) { expansion.state.value.expandedIds != null }
            compose.runOnIdle { countingThreads.reset() }

            // Indicator updates keep normal Inbox grouping cached without rescanning state.threads.
            for (step in 20..24) {
                val active = Indicators(mapOf(chatId(step, 0) to IndicatorValue.ACTIVE), emptyMap())
                updateAndSettle { uiState.value = uiState.value.copy(indicators = active) }
            }
            val targetIndicators =
                Indicators(
                    threads =
                        mapOf(
                            activeAndUnread.id to IndicatorValue.ACTIVE,
                            unreadOnly.id to IndicatorValue.UNREAD,
                            mutedActive.id to IndicatorValue.ACTIVE,
                        ),
                    unreadAt =
                        mapOf(
                            activeAndUnread.id to CHAT_DATE,
                            unreadOnly.id to CHAT_DATE,
                            mutedActive.id to CHAT_DATE,
                        ),
                )
            updateAndSettle { uiState.value = uiState.value.copy(indicators = targetIndicators) }
            compose.runOnIdle { assertEquals(0, countingThreads.reads) }

            // Scroll offscreen Project 25 into view and check precedence, muted exclusion, badge.
            tag("chat_list").performScrollToNode(hasText(projectName(25)))
            val project25 = text(projectName(25))
            val unreadBadge = tag("project_unread_badge", useUnmergedTree = true)
            project25.assertIsDisplayed().assert(stateDesc("Unread 1, Active 1"))
            unreadBadge.assertIsDisplayed()

            // Optimistic manual and automatic reads update the scrolled header immediately.
            val markRead = mapOf(unreadOnly.id to ChatReadIntent(ChatRowAction.MarkRead, CHAT_DATE))
            updateAndSettle { uiState.value = uiState.value.copy(readIntents = markRead) }
            project25.assert(stateDesc("Active 1"))
            unreadBadge.assertDoesNotExist()

            updateAndSettle {
                uiState.value =
                    uiState.value.copy(readIntents = emptyMap(), automaticReadIntents = markRead)
            }
            project25.assert(stateDesc("Active 1"))
            unreadBadge.assertDoesNotExist()

            updateAndSettle {
                uiState.value = uiState.value.copy(automaticReadIntents = emptyMap())
            }
            project25.assert(stateDesc("Unread 1, Active 1"))
            unreadBadge.assertIsDisplayed()

            // Project archive cutoffs and archiving-in-progress hide suppressed unread counts.
            val cutoffProjects = projects.mapIndexed { index, project ->
                if (index == 25) project.copy(lastArchivedAt = CHAT_DATE) else project
            }
            updateAndSettle {
                uiState.value =
                    uiState.value.copy(
                        projectList = uiState.value.projectList.copy(rows = cutoffProjects),
                    )
            }
            project25.assert(stateDesc("Active 1"))
            unreadBadge.assertDoesNotExist()

            val newerUnreadAt = "2026-11-14T00:00:00Z"
            val newerUnreadMap = targetIndicators.unreadAt + (unreadOnly.id to newerUnreadAt)
            val newerIndicators = targetIndicators.copy(unreadAt = newerUnreadMap)
            updateAndSettle { uiState.value = uiState.value.copy(indicators = newerIndicators) }
            project25.assert(stateDesc("Unread 1, Active 1"))
            unreadBadge.assertIsDisplayed()

            updateAndSettle {
                val archiving = uiState.value.projectList.copy(archivingProjectId = projectId(25))
                uiState.value = uiState.value.copy(projectList = archiving)
            }
            project25.assert(stateDesc("Active 1"))
            unreadBadge.assertDoesNotExist()

            updateAndSettle {
                val cleared = uiState.value.projectList.copy(archivingProjectId = null)
                uiState.value = uiState.value.copy(projectList = cleared)
            }
            project25.assert(stateDesc("Unread 1, Active 1"))

            // Archiving and moving chats while scrolled update affected headers accurately.
            val archivedUnreadRows = initialRows.map { row ->
                if (row.id == unreadOnly.id) row.copy(archived = true) else row
            }
            updateAndSettle { uiState.value = uiState.value.copy(threads = archivedUnreadRows) }
            project25.assert(stateDesc("Active 1"))
            unreadBadge.assertDoesNotExist()

            val movedActiveRows = archivedUnreadRows.map { row ->
                if (row.id == activeAndUnread.id) row.copy(projectId = projectId(24)) else row
            }
            updateAndSettle { uiState.value = uiState.value.copy(threads = movedActiveRows) }
            project25.assert(noStateDesc)
            tag("chat_list").performScrollToNode(hasText(projectName(24)))
            text(projectName(24)).assertIsDisplayed().assert(stateDesc("Active 1"))

            // Filter changes preserve archived unread, muted exclusion, unread filter, and inbox.
            updateAndSettle { uiState.value = uiState.value.copy(filter = ChatListFilter.Archived) }
            tag("chat_list").performScrollToNode(hasText(projectName(25)))
            project25.assertIsDisplayed().assert(stateDesc("Unread 1"))
            unreadBadge.assertIsDisplayed()

            updateAndSettle { uiState.value = uiState.value.copy(filter = ChatListFilter.Muted) }
            tag("chat_list").performScrollToNode(hasText(projectName(25)))
            project25.assertIsDisplayed().assert(noStateDesc)
            unreadBadge.assertDoesNotExist()

            updateAndSettle { uiState.value = uiState.value.copy(filter = ChatListFilter.Unread) }
            tag("chat_list").performScrollToNode(hasText(projectName(25)))
            project25.assertIsDisplayed().assert(stateDesc("Unread 1"))
            unreadBadge.assertIsDisplayed()

            updateAndSettle { uiState.value = uiState.value.copy(filter = ChatListFilter.Inbox) }
            tag("chat_list").performScrollToNode(hasText(projectName(24)))
            text(projectName(24)).assertIsDisplayed().assert(stateDesc("Active 1"))
        } finally {
            store.clear()
        }
    }

    private fun showProject(
        animationScale: FloatState,
        indicators: () -> Indicators = { EmptyIndicators },
    ): SemanticsNodeInteraction {
        val identity =
            WorkspaceIdentity("https://api.okou.ai/", "user-a", "session-a", "org-a", "member")
        val expansion = compose.runOnUiThread {
            compose.activity.viewModelStore.testModel {
                ProjectExpansionModel(ProjectExpansionStore(InMemoryPreferences()), identity)
            }
        }
        val child =
            testConfirmedChat(
                id = CHAT_IN_PROJECT,
                title = "Project chat",
                projectId = CHAT_PROJECT,
            )
        val state =
            ChatListUiState(
                threads = listOf(child),
                listPhase = ChatReadPhase.Ready,
                confirmedAt = 100L,
                source = ChatListSource.Network,
                projectList =
                    ProjectListUiState(
                        rows = listOf(confirmedProject("Research", CHAT_PROJECT)),
                        phase = ChatReadPhase.Ready,
                        source = ChatListSource.Network,
                    ),
            )
        compose.setOkouContent {
            CompositionLocalProvider(LocalPlatformAnimationScale provides animationScale) {
                TestChatListScreen(state.copy(indicators = indicators()), expansion)
            }
        }
        compose.waitUntil(5_000) { expansion.state.value.expandedIds != null }
        return text("Research").assertIsDisplayed()
    }

    private fun SemanticsNodeInteraction.toggle(expand: Boolean) {
        val action = if (expand) SemanticsActions.Expand else SemanticsActions.Collapse
        val next = if (expand) SemanticsActions.Collapse else SemanticsActions.Expand
        performSemanticsAction(action)
        compose.mainClock.advanceTimeUntil(128) { next in fetchSemanticsNode().config }
        compose.waitForIdle()
    }

    private fun updateProjectFrame(update: () -> Unit) {
        // Deliver state changes before advancing the single frame under test.
        updateAndSettle(update)
        nextFrameAndSettle()
    }

    @Test
    @Config(
        qualifiers = "ar-rEG-ldrtl-w320dp-h800dp-mdpi",
        // Let the JVM animator invoke setPathData on the non-public path class.
        instrumentedPackages = ["androidx.vectordrawable.graphics.drawable"],
    )
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun rtlProjectIconsMoveWithExpansionAndSettleImmediatelyAtZeroScale() {
        val animationScale = mutableFloatStateOf(1f)
        val project = showProject(animationScale)
        assertEquals(LayoutDirection.Rtl, project.fetchSemanticsNode().layoutInfo.layoutDirection)
        val header = project.bounds()
        fun icons(): Array<IntArray> {
            // Each half contains one icon. Both must move during a reversal.
            val image = project.captureToImage().asAndroidBitmap()
            val half = image.width / 2
            return Array(2) { i ->
                IntArray(half * image.height).also {
                    image.getPixels(it, 0, half, i * half, 0, half, image.height)
                }
            }
        }
        val closed = icons()
        compose.runWithManualClock {
            project.toggle(expand = true)
            advance(80)
            val opening = icons()
            advance(1_000)
            val open = icons()
            project.toggle(expand = false)
            advance(80)
            val closing = icons()
            project.toggle(expand = true)
            advance(80)
            val reversing = icons()
            for (i in closed.indices) {
                assertFalse(closed[i].contentEquals(open[i]))
                assertFalse(closing[i].contentEquals(reversing[i]))
                for (frame in listOf(opening, closing, reversing)) {
                    assertFalse("Icon $i is still closed", frame[i].contentEquals(closed[i]))
                    assertFalse("Icon $i has already settled", frame[i].contentEquals(open[i]))
                }
            }
            updateProjectFrame { animationScale.floatValue = 0f }
            assertTrue(open.contentDeepEquals(icons()))
            project.toggle(expand = false)
            assertTrue(closed.contentDeepEquals(icons()))
            assertEquals(header, project.bounds())
        }
    }

    @Test
    @Config(
        qualifiers = "en-rUS-w400dp-h800dp-xhdpi",
        instrumentedPackages = ["androidx.vectordrawable.graphics.drawable"],
    )
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun chatListScreenPreservesFolderBadgeMotionAndReducedMotionAcrossFoldAndUnfold() {
        val unread =
            Indicators(
                mapOf(CHAT_IN_PROJECT to IndicatorValue.UNREAD),
                mapOf(CHAT_IN_PROJECT to CHAT_DATE),
            )
        val running = Indicators(mapOf(CHAT_IN_PROJECT to IndicatorValue.ACTIVE), emptyMap())
        var indicators by mutableStateOf(unread)
        val animationScale = mutableFloatStateOf(1f)
        val header = showProject(animationScale) { indicators }
        val unreadBadge = tag("project_unread_badge", useUnmergedTree = true)

        val badgeColor = okouColors(false).running
        fun IntArray.hasSolidBadge() = any { isColorClose(Color(it), badgeColor, 0.02f) }

        // A fading badge can still tint the neutral folder after its unread tag is gone.
        fun IntArray.hasBadgeTint() = any {
            val pixel = Color(it)
            pixel.blue - pixel.red > 0.08f
        }

        fun assertBadgeVisible() = assertTrue(header.pixels().buffer.hasSolidBadge())
        fun assertBadgeHidden() = assertFalse(header.pixels().buffer.hasBadgeTint())

        header.assert(stateDesc("Unread 1"))
        unreadBadge.assertIsDisplayed()
        assertBadgeVisible()
        assertMissing("Project chat")
        compose.runWithManualClock {
            updateProjectFrame { indicators = running }
            advanceAndSettle(200)
            header.assert(stateDesc("Active 1"))
            unreadBadge.assertDoesNotExist()

            updateProjectFrame { indicators = unread }
            advanceAndSettle(200)
            unreadBadge.assertIsDisplayed()
            header.toggle(expand = true)
            advanceAndSettle(64)
            val opening = header.pixels().buffer
            assertTrue("Badge disappeared as soon as the folder opened", opening.hasBadgeTint())
            assertFalse("Badge stayed opaque while the folder opened", opening.hasSolidBadge())
            advanceAndSettle(1_000)
            unreadBadge.assertDoesNotExist()
            header.assert(noStateDesc)
            assertBadgeHidden()
            text("Project chat").assertIsDisplayed()

            updateProjectFrame { indicators = running }
            header.toggle(expand = false)
            advanceAndSettle(32)
            assertBadgeHidden()
            advanceAndSettle(1_000)
            assertBadgeVisible()

            header.toggle(expand = true)
            advanceAndSettle(1_000)
            updateProjectFrame { indicators = EmptyIndicators }
            header.toggle(expand = false)
            advanceAndSettle(160)
            assertBadgeHidden()
            advanceAndSettle(1_000)
            assertBadgeHidden()
            unreadBadge.assertDoesNotExist()
            header.assert(noStateDesc)
            assertMissing("Project chat")

            updateProjectFrame {
                animationScale.floatValue = 0f
                indicators = unread
            }
            unreadBadge.assertIsDisplayed()
            assertBadgeVisible()
            header.assert(stateDesc("Unread 1"))
            header.toggle(expand = true)
            unreadBadge.assertDoesNotExist()
            assertBadgeHidden()
            text("Project chat").assertIsDisplayed()
            header.toggle(expand = false)
            unreadBadge.assertIsDisplayed()
            assertBadgeVisible()
            header.assert(stateDesc("Unread 1"))
            assertMissing("Project chat")
        }
    }
}
