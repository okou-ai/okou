package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.generated.Indicators
import ai.okou.android.designsystem.foundations.OkouMotion
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp-mdpi")
internal class CollapsedProjectActivityUiTest : ComposeRuleFixture {
    @get:Rule override val compose = createAndroidComposeRule<ComponentActivity>()

    private fun projectId(index: Int) = "project-${index.toString().padStart(2, '0')}"

    @Composable
    private fun TestChatListScreen(
        state: ChatListUiState,
        expandProjects: Set<String> = emptySet(),
        listState: LazyListState = rememberLazyListState(),
        open: (ConfirmedChat) -> Unit = {},
    ) {
        ChatListScreen(
            presentation = ChatListPresentation(state, expandProjects),
            draftIds = remember { mutableStateOf(emptySet()) },
            open = open,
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
            projectExpansion = null,
            listState = listState,
            undoReturnFocus = remember { DirectoryReturnFocus() },
            newChat = {},
            selectFilter = {},
            selectedChatId = null,
            wide = false,
            newChatEnabled = true,
            chatActionsEnabled = true,
            cachedRowsOpen = false,
            startupPending = false,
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
        compose.setOkouContent { TestChatListScreen(state) }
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
    fun projectUpdatesKeepTheTappedChatAndSkipUnchangedRowsUntilTheCutoffChanges() {
        val first = confirmedProject().copy(lastArchivedAt = CHAT_DATE)
        val second = confirmedProject("Design", "design")
        val third = confirmedProject("Writing", "writing")
        val target = testConfirmedChat("target", "Target", projectId = second.id)
        val next = testConfirmedChat("next", "Next", projectId = third.id)
        val rows =
            CountingThreads(
                listOf(target, next) +
                    List(100) { testConfirmedChat("other-$it", projectId = first.id) },
            )
        val newer = "2026-11-13T00:00:00.001Z"
        var state by
            mutableStateOf(
                ChatListUiState(
                    threads = rows,
                    confirmedAt = 100L,
                    source = ChatListSource.Network,
                    projectList =
                        ProjectListUiState(
                            rows = listOf(first, second, third),
                            source = ChatListSource.Network,
                        ),
                    indicators = Indicators(emptyMap(), mapOf(rows.last().id to newer)),
                ),
            )
        val opened = mutableListOf<String>()
        val expanded = setOf(second.id, third.id)
        compose.setOkouContent { TestChatListScreen(state, expanded) { opened.add(it.id) } }
        val badge = tag("project_unread_badge", useUnmergedTree = true)
        badge.assertIsDisplayed()
        val row = tag("chat_target")
        val other = tag("chat_next")
        assertTrue(row.displayedBounds().top < other.displayedBounds().top)
        val renamed = first.copy(name = "Library")
        row.performTouchInput { down(center) }
        updateAndSettle {
            rows.reset()
            state =
                state.copy(
                    projectList = state.projectList.copy(rows = listOf(renamed, third, second)),
                )
        }
        text("Library").assertIsDisplayed()
        assertTrue(other.displayedBounds().top < row.displayedBounds().top)
        row.performTouchInput { up() }
        assertEquals(listOf(target.id), onIdle { opened.toList() })
        val reads = onIdle { rows.reads }
        assertTrue("Header update visits: $reads", reads < rows.size)
        updateAndSettle {
            state =
                state.copy(
                    projectList =
                        state.projectList.copy(
                            rows = listOf(renamed.copy(lastArchivedAt = newer), third, second),
                        ),
                )
        }
        badge.assertDoesNotExist()
        text("Target").assertIsDisplayed()
    }

    @Test
    fun projectReorderArchiveAndRestoreKeepTheScrolledChatInPlace() {
        val first = confirmedProject()
        val second = confirmedProject("Design", "design")
        // Move the anchor beyond the range where the lazy list can locate nearby keys.
        val design =
            List(200) {
                testConfirmedChat(
                    "design-$it",
                    projectId = second.id,
                    pinnedAt = if (it == 0) CHAT_DATE else null,
                )
            }
        var state by
            mutableStateOf(
                ChatListUiState(
                    threads =
                        List(80) { testConfirmedChat("chat-$it", projectId = first.id) } + design,
                    confirmedAt = 100L,
                    source = ChatListSource.Network,
                    projectList =
                        ProjectListUiState(
                            rows = listOf(first, second),
                            source = ChatListSource.Network,
                        ),
                ),
            )
        val list = LazyListState(firstVisibleItemIndex = 42, firstVisibleItemScrollOffset = 12)
        val archived = LazyListState()
        compose.setOkouContent {
            val position = if (state.filter == ChatListFilter.Inbox) list else archived
            TestChatListScreen(state, setOf(first.id, second.id), position)
        }
        val anchor = tag("chat_chat-40")
        val bounds = anchor.displayedBounds()
        fun refresh(project: ConfirmedProject, expectedIndex: Int) {
            updateAndSettle {
                state =
                    state.copy(projectList = state.projectList.copy(rows = listOf(project, first)))
            }
            assertEquals(expectedIndex, onIdle { list.firstVisibleItemIndex })
            assertEquals(bounds, anchor.displayedBounds())
        }

        val shifted = 42 + design.size + 2 // Project header and pin divider.
        refresh(second, shifted)
        refresh(second.copy(archived = true), 42)
        refresh(second, shifted)

        // The Inbox keeps its own list state while sync moves Design back below Research.
        updateAndSettle { state = state.copy(filter = ChatListFilter.Archived) }
        text("No archived chats").assertIsDisplayed()
        updateAndSettle {
            state = state.copy(projectList = state.projectList.copy(rows = listOf(first, second)))
        }
        updateAndSettle { state = state.copy(filter = ChatListFilter.Inbox) }
        assertEquals(42, onIdle { list.firstVisibleItemIndex })
        assertEquals(bounds, anchor.displayedBounds())
    }

    @Test
    fun syncWithinOneGroupKeepsTheScrolledChatWhenRowsArriveOrReorder() {
        val cached = List(300) { testConfirmedChat("cached-$it") }
        val incoming = List(200) { testConfirmedChat("incoming-$it") }
        var state by
            mutableStateOf(
                ChatListUiState(
                    threads = cached,
                    confirmedAt = 100L,
                    source = ChatListSource.Cache,
                    projectList = ProjectListUiState(source = ChatListSource.Network),
                ),
            )
        val list = LazyListState(firstVisibleItemIndex = 41, firstVisibleItemScrollOffset = 12)
        compose.setOkouContent { TestChatListScreen(state, listState = list) }
        val anchor = tag("chat_cached-40")
        val bounds = anchor.displayedBounds()

        fun refresh(rows: List<ConfirmedChat>, expectedIndex: Int) {
            updateAndSettle { state = state.copy(threads = rows, source = ChatListSource.Network) }
            assertEquals(expectedIndex, onIdle { list.firstVisibleItemIndex })
            assertEquals(bounds, anchor.displayedBounds())
        }

        refresh(incoming + cached, 241)
        // Recency can change without changing the number of rows or the last chat.
        refresh(cached.take(200) + incoming + cached.drop(200), 41)
        refresh(incoming + cached, 241)
        refresh(cached, 41)
    }

    @Test
    fun syncAboveTheEndKeepsTheLastChatInView() {
        val cached = List(80) { testConfirmedChat("cached-$it") }
        var state by
            mutableStateOf(
                ChatListUiState(
                    threads = cached,
                    confirmedAt = 100L,
                    source = ChatListSource.Cache,
                    projectList = ProjectListUiState(source = ChatListSource.Network),
                ),
            )
        val list = LazyListState(firstVisibleItemIndex = cached.size)
        compose.setOkouContent { TestChatListScreen(state, listState = list) }
        val last = tag("chat_cached-79")
        val bounds = last.displayedBounds()
        val incoming = List(200) { testConfirmedChat("incoming-$it") }
        updateAndSettle {
            state = state.copy(threads = incoming + cached, source = ChatListSource.Network)
        }
        assertEquals(1 + incoming.size + cached.size, onIdle { list.layoutInfo.totalItemsCount })
        assertEquals(bounds, last.displayedBounds())
    }

    @Test
    fun movingTheFirstVisibleChatToTheFrontKeepsTheEndOnEveryFrame() {
        val chats = List(300) { testConfirmedChat("chat-$it") }
        var state by mutableStateOf(ChatListUiState(threads = chats, confirmedAt = 100L))
        val list = LazyListState(firstVisibleItemIndex = chats.size)
        val positions = mutableListOf<Int>()
        compose.setOkouContent {
            TestChatListScreen(state, listState = list)
            LaunchedEffect(list) {
                snapshotFlow { list.firstVisibleItemIndex }.collect { positions.add(it) }
            }
        }
        val last = tag("chat_chat-299")
        val bounds = last.displayedBounds()
        val first = onIdle { list.firstVisibleItemIndex }
        assertTrue(first in 2 until chats.size)
        assertFalse(onIdle { list.canScrollForward })
        // Item zero is the header. The first visible chat receives new activity.
        val promoted = chats[first - 1]
        compose.runWithManualClock {
            onIdle { state = state.copy(threads = listOf(promoted) + (chats - promoted)) }
            val start = compose.mainClock.currentTime
            do {
                nextFrameAndSettle()
                assertEquals(bounds, last.displayedBounds())
            } while (compose.mainClock.currentTime - start <= OkouMotion.transitionMillis)
        }
        onIdle {
            assertEquals(first, list.firstVisibleItemIndex)
            val newFirst = list.layoutInfo.visibleItemsInfo.first { it.index == first }
            assertEquals(chats[first - 2].id, newFirst.key)
            assertFalse(list.canScrollForward)
            assertTrue(
                "Positions during refresh: $positions",
                first in positions && positions.all { it == first || it == chats.size },
            )
        }
    }

    @Test
    fun filteredListKeepsItsFooterOnRefreshAndResize() {
        val chats = List(80) { testConfirmedChat("chat-$it", archived = true) }
        var state by
            mutableStateOf(
                ChatListUiState(
                    threads = chats,
                    confirmedAt = 100L,
                    filter = ChatListFilter.Archived,
                ),
            )
        val list = LazyListState(firstVisibleItemIndex = chats.size + 1)
        var height by mutableStateOf(600.dp)
        compose.setOkouContent {
            Box {
                Box(Modifier.height(height)) { TestChatListScreen(state, listState = list) }
            }
        }
        val footer = text("Show all chats")
        val bounds = footer.displayedBounds()
        updateAndSettle {
            val incoming = List(200) { testConfirmedChat("new-$it", archived = true) }
            state = state.copy(threads = chats + incoming)
        }
        assertEquals(bounds, footer.displayedBounds())
        val before = tag("chat_list").bounds().height
        updateAndSettle { height = 320.dp }
        assertTrue(tag("chat_list").bounds().height < before)
        footer.assertIsDisplayed()
        assertFalse(onIdle { list.canScrollForward })
    }

    @Test
    fun lastProjectHeaderStaysInPlaceWhenProjectsAboveItOrItselfExpand() {
        val first = confirmedProject()
        val middle = confirmedProject("Design", "design")
        val last = confirmedProject("Writing", "writing")
        fun rows(project: ConfirmedProject, count: Int) =
            List(count) { testConfirmedChat("${project.id}-$it", projectId = project.id) }
        var state by
            mutableStateOf(
                ChatListUiState(
                    threads = rows(first, 200) + rows(middle, 80) + rows(last, 30),
                    confirmedAt = 100L,
                    source = ChatListSource.Network,
                    projectList =
                        ProjectListUiState(
                            rows = listOf(first, middle, last),
                            source = ChatListSource.Network,
                        ),
                ),
            )
        var expanded by mutableStateOf(setOf(middle.id))
        val list = LazyListState(firstVisibleItemIndex = 83) // Three headers and 80 visible chats.
        compose.setOkouContent { TestChatListScreen(state, expanded, list) }
        val heading = text("Writing")
        val bounds = heading.displayedBounds()
        val index = onIdle { list.firstVisibleItemIndex }
        assertFalse(onIdle { list.canScrollForward })

        // A saved expansion arrives for an offscreen project above the reader.
        updateAndSettle { expanded = expanded + first.id }
        assertEquals(index + 200, onIdle { list.firstVisibleItemIndex })
        assertEquals(bounds, heading.displayedBounds())
        assertFalse(onIdle { list.canScrollForward })

        // Opening the visible project adds rows below its header. Keep the header in place.
        updateAndSettle { expanded = expanded + last.id }
        assertEquals(bounds, heading.displayedBounds())
        assertTrue(onIdle { list.canScrollForward })

        updateAndSettle { expanded = expanded - last.id }
        assertFalse(onIdle { list.canScrollForward })
        // A concurrent project refresh must not replace disclosure with a scroll to the end.
        updateAndSettle {
            val renamed = first.copy(name = "Library")
            state =
                state.copy(
                    projectList = state.projectList.copy(rows = listOf(renamed, middle, last)),
                )
            expanded = expanded + last.id
        }
        assertEquals(bounds, heading.displayedBounds())
        assertTrue(onIdle { list.canScrollForward })
    }

    @Test
    fun scrolledChatStaysInPlaceWhenGroupsReorderBeforeTheirHeadersArrive() {
        val design = confirmedProject("Design", "design")
        val writingRows = List(80) { testConfirmedChat("writing-$it", projectId = "writing") }
        val designRows = List(200) { testConfirmedChat("design-$it", projectId = design.id) }
        var state by
            mutableStateOf(
                ChatListUiState(
                    threads = writingRows + designRows,
                    confirmedAt = 100L,
                    source = ChatListSource.Cache,
                    projectList = ProjectListUiState(phase = ChatReadPhase.Loading),
                ),
            )
        val list = LazyListState(firstVisibleItemIndex = 41, firstVisibleItemScrollOffset = 12)
        var expanded by mutableStateOf(emptySet<String>())
        compose.setOkouContent { TestChatListScreen(state, expanded, list) }
        val anchor = tag("chat_writing-40")
        val bounds = anchor.displayedBounds()

        // The most recent chat now belongs to Design. Its entire group comes first.
        updateAndSettle {
            state =
                state.copy(
                    threads = listOf(designRows.last()) + writingRows + designRows.dropLast(1),
                    source = ChatListSource.Network,
                )
        }
        assertEquals(41 + designRows.size, onIdle { list.firstVisibleItemIndex })
        assertEquals(bounds, anchor.displayedBounds())

        // The group order stays the same when the collapsed header and divider replace the rows.
        updateAndSettle {
            state =
                state.copy(
                    projectList =
                        ProjectListUiState(rows = listOf(design), source = ChatListSource.Network),
                )
        }
        assertEquals(43, onIdle { list.firstVisibleItemIndex })
        assertEquals(bounds, anchor.displayedBounds())

        // The expansion choice can arrive after the project itself.
        updateAndSettle { expanded = setOf(design.id) }
        assertEquals(43 + designRows.size, onIdle { list.firstVisibleItemIndex })
        assertEquals(bounds, anchor.displayedBounds())
    }

    @Test
    fun pendingAndConfirmedChildrenFollowLateProjectMetadataAndArchiveChanges() {
        val project = confirmedProject()
        val child = testConfirmedChat("child", "Child", projectId = project.id)
        val pending = ProvisionalChat("pending", "missing")
        val other = ProvisionalChat("other", "elsewhere")
        val latest = ProvisionalChat("latest", "missing")
        var state by
            mutableStateOf(
                ChatListUiState(
                    threads = listOf(child, testConfirmedChat(title = "Personal")),
                    confirmedAt = 100L,
                    source = ChatListSource.Network,
                    projectList = ProjectListUiState(source = ChatListSource.Network),
                ),
            )
        compose.setOkouContent { TestChatListScreen(state) }
        assertDisplayed("Child", "Personal")
        updateAndSettle { state = state.copy(acceptedNewChats = listOf(latest, other, pending)) }
        val provisional = tag("chat_pending")
        val otherRow = tag("chat_other")
        provisional.assertIsDisplayed()
        assertTrue(text("Child").displayedBounds().top < provisional.displayedBounds().top)
        assertTrue(provisional.displayedBounds().top < otherRow.displayedBounds().top)
        updateAndSettle { state = state.copy(acceptedNewChats = listOf(other, pending)) }
        assertTrue(otherRow.displayedBounds().top < provisional.displayedBounds().top)
        assertTrue(provisional.displayedBounds().top < text("Personal").displayedBounds().top)
        updateAndSettle {
            state = state.copy(projectList = state.projectList.copy(rows = listOf(project)))
        }
        assertDisplayed("Research", "Personal")
        text("Child").assertDoesNotExist()
        updateAndSettle {
            state =
                state.copy(
                    projectList =
                        state.projectList.copy(rows = listOf(project.copy(archived = true))),
                    threads = state.threads + testConfirmedChat(pending.threadId, hidden = true),
                )
        }
        provisional.assertDoesNotExist()
        text("Research").assertDoesNotExist()
        assertDisplayed("Personal")
        updateAndSettle { state = state.copy(filter = ChatListFilter.Archived) }
        assertDisplayed("Research")
        updateAndSettle {
            state = state.copy(projectList = state.projectList.copy(rows = listOf(project)))
        }
        text("Research").assertDoesNotExist()
        text("Child").assertDoesNotExist()
        updateAndSettle { state = state.copy(filter = ChatListFilter.Inbox) }
        assertDisplayed("Research", "Personal")
    }

    @Test
    fun collapsedBadgeFollowsAReadAndRollbackWithoutScanningTheInboxTail() {
        val newer = "2026-11-13T00:00:00.001Z"
        val rows =
            CountingThreads(
                listOf(
                    testConfirmedChat("equal", projectId = CHAT_PROJECT),
                    testConfirmedChat("new", projectId = CHAT_PROJECT),
                ) + List(98) { testConfirmedChat("other-$it", "Other $it") },
            )
        val initial =
            ChatListUiState(
                threads = rows,
                listPhase = ChatReadPhase.Ready,
                confirmedAt = 100L,
                source = ChatListSource.Network,
                projectList =
                    ProjectListUiState(
                        rows = listOf(confirmedProject().copy(lastArchivedAt = CHAT_DATE)),
                        source = ChatListSource.Network,
                    ),
                indicators = Indicators(emptyMap(), mapOf("equal" to CHAT_DATE, "new" to newer)),
            )
        var state by mutableStateOf(initial)
        compose.setOkouContent { TestChatListScreen(state) }
        val badge = tag("project_unread_badge", useUnmergedTree = true)
        badge.assertIsDisplayed()

        val read = ChatReadIntent(ChatRowAction.MarkRead, through = newer)
        updateAndSettle {
            rows.reset()
            state = initial.copy(automaticReadIntents = mapOf("new" to read))
        }
        badge.assertDoesNotExist()
        onIdle { assertTrue("Read visits: ${rows.reads}", rows.reads < rows.size) }
        updateAndSettle {
            rows.reset()
            state = initial
        }
        badge.assertIsDisplayed()
        onIdle { assertTrue("Rollback visits: ${rows.reads}", rows.reads < rows.size) }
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
            compose.setOkouContent { TestChatListScreen(state) }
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
}
