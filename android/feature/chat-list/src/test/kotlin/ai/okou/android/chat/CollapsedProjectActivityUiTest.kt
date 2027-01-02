package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.generated.Indicators
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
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
        projectExpansion: ProjectExpansionModel?,
        open: (ConfirmedChat) -> Unit = {},
    ) {
        ChatListScreen(
            presentation = ChatListPresentation(state),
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
    fun projectUpdatesKeepTheTappedChatAndSkipUnchangedRowsUntilTheCutoffChanges() {
        val first = confirmedProject().copy(lastArchivedAt = CHAT_DATE)
        val second = confirmedProject("Design", "design")
        val target = testConfirmedChat("target", "Target")
        val rows =
            CountingThreads(
                listOf(target, testConfirmedChat("next", "Next")) +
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
                            rows = listOf(first, second),
                            source = ChatListSource.Network,
                        ),
                    indicators = Indicators(emptyMap(), mapOf(rows.last().id to newer)),
                ),
            )
        val opened = mutableListOf<String>()
        compose.setOkouContent { TestChatListScreen(state, null) { opened.add(it.id) } }
        val badge = tag("project_unread_badge", useUnmergedTree = true)
        badge.assertIsDisplayed()
        val row = tag("chat_target")
        row.performTouchInput { down(center) }
        val renamed = first.copy(name = "Library")
        updateAndSettle {
            rows.reset()
            state = state.copy(projectList = state.projectList.copy(rows = listOf(second, renamed)))
        }
        row.performTouchInput { up() }
        assertDisplayed("Library", "Design")
        assertTrue(text("Design").displayedBounds().top < text("Library").displayedBounds().top)
        onIdle {
            assertEquals(listOf(target.id), opened)
            assertTrue("Header update visits: ${rows.reads}", rows.reads < rows.size)
        }
        updateAndSettle {
            state =
                state.copy(
                    projectList =
                        state.projectList.copy(
                            rows = listOf(second, renamed.copy(lastArchivedAt = newer)),
                        ),
                )
        }
        badge.assertDoesNotExist()
        assertDisplayed("Target")
    }

    @Test
    fun pendingAndConfirmedChildrenFollowLateProjectMetadataAndArchiveChanges() {
        val project = confirmedProject()
        val child = testConfirmedChat("child", "Child", projectId = project.id)
        val pending = ProvisionalChat("pending", "missing")
        var state by
            mutableStateOf(
                ChatListUiState(
                    threads = listOf(child, testConfirmedChat(title = "Personal")),
                    confirmedAt = 100L,
                    source = ChatListSource.Network,
                    projectList = ProjectListUiState(source = ChatListSource.Network),
                ),
            )
        compose.setOkouContent { TestChatListScreen(state, null) }
        assertDisplayed("Child", "Personal")
        updateAndSettle { state = state.copy(acceptedNewChats = listOf(pending)) }
        val provisional = tag("chat_pending")
        provisional.assertIsDisplayed()
        assertTrue(text("Child").displayedBounds().top < provisional.displayedBounds().top)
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
        compose.setOkouContent { TestChatListScreen(state, projectExpansion = null) }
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
}
