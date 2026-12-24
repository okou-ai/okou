package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CHAT_PROJECT
import ai.okou.android.ComposeRuleFixture
import ai.okou.android.DirectoryReturnFocus
import ai.okou.android.OkouTheme
import ai.okou.android.api.generated.Indicators
import ai.okou.android.api.generated.IndicatorsThreadsValue
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.bounds
import ai.okou.android.pixels
import ai.okou.android.setOkouContent
import ai.okou.android.testConfirmedChat
import ai.okou.android.testModel
import ai.okou.android.withTouchMode
import androidx.activity.ComponentActivity
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.lifecycle.ViewModelStore
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

private const val MENU_CHAT_A = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
private const val MENU_CHAT_B = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
private const val COLOR_TOLERANCE = 1.5f / 255f

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h840dp-mdpi")
internal class ChatListMenuUiTest : ComposeRuleFixture {
    @get:Rule override val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun inboxKeepsGroupsWhileUnreadFilterFollowsEffectiveMembership() {
        val timestamp = "2026-11-13T00:00:00Z"
        val thread = testConfirmedChat(id = "chat", sortAt = timestamp, pinnedAt = timestamp)
        val state = mutableStateOf(ChatListUiState(threads = listOf(thread)))
        lateinit var renderedGroups: List<ChatListGroup>
        compose.setContent {
            val current = state.value
            val groups =
                rememberChatListGroups(
                    current.threads,
                    current.projects,
                    current.filter,
                    current.unreadChatIds(),
                    emptySet(),
                )
            SideEffect { renderedGroups = groups }
        }

        val inbox = compose.runOnIdle { renderedGroups }
        val unread =
            Indicators(
                mapOf(thread.id to IndicatorsThreadsValue.UNREAD),
                mapOf(thread.id to timestamp),
            )
        val running = Indicators(mapOf(thread.id to IndicatorsThreadsValue.ACTIVE), emptyMap())
        val markRead = mapOf(thread.id to ChatReadIntent(ChatRowAction.MarkRead, timestamp))

        compose.runOnIdle { state.value = state.value.copy(indicators = unread) }
        compose.runOnIdle {
            assertSame(inbox, renderedGroups)
            state.value = state.value.copy(indicators = running, readIntents = markRead)
        }
        compose.runOnIdle {
            assertSame(inbox, renderedGroups)
            state.value = state.value.copy(filter = ChatListFilter.Unread, readIntents = emptyMap())
        }
        compose.runOnIdle { assertTrue(renderedGroups.single().threads.isEmpty()) }
        compose.runOnIdle { state.value = state.value.copy(indicators = unread) }
        compose.runOnIdle {
            assertEquals(listOf(thread), renderedGroups.single().threads)
            state.value = state.value.copy(readIntents = markRead)
        }
        val optimisticGroups = compose.runOnIdle {
            assertTrue(renderedGroups.single().threads.isEmpty())
            renderedGroups
        }
        compose.runOnIdle {
            state.value =
                state.value.copy(
                    indicators = Indicators(emptyMap(), emptyMap()),
                    readIntents = emptyMap(),
                )
        }
        compose.runOnIdle { assertSame(optimisticGroups, renderedGroups) }
    }

    @Test
    fun chatRowMenuShowsPinDuringSiblingReadbackAndStaysOpenWhenActionsUpdate() {
        val uiState =
            mutableStateOf(
                ChatListUiState(
                    threads =
                        listOf(
                            testConfirmedChat(
                                id = MENU_CHAT_A,
                                title = "Chat A",
                                pinnedAt = CHAT_DATE,
                                pinOrder = "Zz",
                            ),
                            testConfirmedChat(id = MENU_CHAT_B, title = "Chat B"),
                        ),
                    listPhase = ChatReadPhase.Loading,
                    confirmedAt = 100L,
                    source = ChatListSource.Network,
                    projectList = ProjectListUiState(source = ChatListSource.Network),
                    indicators = Indicators(emptyMap(), emptyMap()),
                    pendingRowActions = mapOf(MENU_CHAT_A to ChatRowAction.Pin),
                ),
            )
        compose.setOkouContent {
            ChatListScreen(
                state = uiState.value,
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
                projectExpansion = null,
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
        tag("chat_$MENU_CHAT_B").performSemanticsAction(SemanticsActions.OnLongClick)
        assertDisplayed("Pin chat", "Mark as unread")
        // Background updates change chat B's actions without dismissing its open menu.
        compose.runOnIdle {
            uiState.value =
                uiState.value.copy(
                    listPhase = ChatReadPhase.Ready,
                    pendingRowActions = emptyMap(),
                    indicators =
                        Indicators(
                            mapOf(MENU_CHAT_B to IndicatorsThreadsValue.UNREAD),
                            mapOf(MENU_CHAT_B to CHAT_DATE),
                        ),
                    projectList =
                        ProjectListUiState(
                            rows = listOf(confirmedProject()),
                            source = ChatListSource.Network,
                        ),
                )
        }
        assertDisplayed("Pin chat", "Mark as read", "Manage chat")
        // Same-group reorder finishing adds Pin into an already-open menu without closing it.
        val lock = ChatPinOrderLock(projectId = null, blocksUnpin = true)
        compose.runOnIdle {
            uiState.value = uiState.value.copy(activePinOrderLocks = mapOf(MENU_CHAT_A to lock))
        }
        assertMissing("Pin chat")
        assertDisplayed("Manage chat")
        compose.runOnIdle { uiState.value = uiState.value.copy(activePinOrderLocks = emptyMap()) }
        assertDisplayed("Pin chat", "Manage chat")
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "en-rUS-w320dp-h180dp")
    fun chatStatusKeepsChoicesReachableInAnUltraShortWindowAtLargeFontSize() =
        withKeyboardAndFontScale(2f) {
            var chosen: String? = null
            compose.setOkouContent {
                val page =
                    chatStatusChoices(
                        title = "🚀",
                        enabled = true,
                        pending = null,
                        snackbar = remember { SnackbarHostState() },
                        dismiss = {},
                        select = { chosen = it },
                    )
                EditorPanel(page, dismiss = {}, back = {})
            }
            text("Shipped").assertIsDisplayed().assertIsFocused().press(Key.DirectionUp)
            text("Watching").assertIsDisplayed().assertIsFocused().press(Key.Enter)
            assertEquals("👀", chosen)
        }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun projectMovePickerChecksTheChatsProjectAndOffersTheWayOut() =
        withKeyboardInput {
            val moves = mutableListOf<String?>()
            var dismissed = false
            compose.setOkouContent {
                EditorPanel(
                    projectMovePage(
                        projects =
                            listOf(
                                confirmedProject(name = "Operations", id = "p-1"),
                                confirmedProject(name = "Research", id = "p-2"),
                            ),
                        currentProjectId = "p-1",
                        dismiss = { dismissed = true },
                        move = { moves += it },
                        nameProject = {},
                    ),
                    dismiss = { dismissed = true },
                )
            }
            val current = dialogText("Operations").assertIsDisplayed()
            current.assertRadioButton(selected = true).assertIsFocused()
            val rowBounds = current.bounds()
            val label = unmergedText("Operations").bounds()
            // iOS row: 16 dp edge, the 28 dp leading slot and a 12 dp gap before the title.
            assertEquals(56f, (label.left - rowBounds.left).value, 1f)
            // Every row sits on one card: the check alone marks the project it is in.
            val other = dialogText("Research").assertRadioButton(selected = false)
            assertSameRowGround(current, other)
            tag("project_move_search").assertDoesNotExist()
            dialogText("New project")
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
                .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Selected))
            other.performClick()
            dialogText("Remove from project")
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
                .performClick()
            compose.runOnIdle { assertEquals(listOf("p-2", null), moves) }
            current.performClick()
            compose.runOnIdle {
                assertTrue(dismissed)
                assertEquals(2, moves.size)
            }
        }

    @Test
    fun projectMovePickerSearchesALongListAndHidesRemoveOutsideAProject() {
        compose.setOkouContent {
            EditorPanel(
                projectMovePage(
                    projects = (1..9).map { confirmedProject(name = "Launch $it", id = "p-$it") },
                    currentProjectId = null,
                    dismiss = {},
                    move = {},
                    nameProject = {},
                ),
                dismiss = {},
            )
        }
        dialogText("Remove from project").assertDoesNotExist()
        val search = tag("project_move_search")
        search.performTextReplacement("launch 7")
        dialogText("Launch 7").assertIsDisplayed()
        dialogText("Launch 1").assertDoesNotExist()
        search.performTextReplacement("nothing like it")
        dialogText("No projects found").assertIsDisplayed()
        dialogText("New project").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w480dp-h260dp")
    fun shortProjectDialogKeepsItsTitleAndCanSubmitAtLargeTextSize() =
        withFontScale(2f) {
            val editor = ProjectCreationEditor(restoreFocus = false)
            var submitted: String? = null
            compose.setContent {
                OkouTheme {
                    CreateProjectDialog(editor, null, create = { submitted = it }, dismiss = {})
                }
            }
            text("New project").assertIsDisplayed()
            desc("Project name").performTextReplacement("Field notes")
            text("Create").performScrollTo().assertIsDisplayed().performClick()
            compose.runOnIdle { assertEquals("Field notes", submitted) }
        }

    @Test
    fun projectDeleteDialogHostDisablesWhileBusyAndClosesWhenHidden() {
        val project = confirmedProject("Research", CHAT_PROJECT)
        val state =
            mutableStateOf(
                ChatListUiState(
                    projectList =
                        ProjectListUiState(
                            rows = listOf(project),
                            source = ChatListSource.Network,
                        ),
                ),
            )
        val showList = mutableStateOf(true)
        val targetId = mutableStateOf<String?>(CHAT_PROJECT)
        var dismissed = 0
        compose.setOkouContent {
            ProjectDeleteDialogHost(
                list = state.value,
                showChatList = showList.value,
                confirmingProjectDelete = targetId.value,
                dismissProjectDelete = {
                    dismissed++
                    targetId.value = null
                },
                confirmProjectDelete = {},
            )
        }
        assertDisplayed("Delete project?")
        dialogText("Delete project").assertIsEnabled()
        compose.runOnIdle {
            state.value =
                state.value.copy(
                    inFlightProjectMoves = mapOf(CHAT_PERSONAL to setOf(CHAT_PROJECT)),
                )
        }
        dialogText("Delete project").assertIsNotEnabled()
        compose.runOnIdle { showList.value = false }
        compose.waitForIdle()
        assertEquals(1, dismissed)
        assertMissing("Delete project?")
    }

    @Test
    fun projectRenameDialogHostClosesWhenProjectDisappearsFromReadyList() {
        val project = confirmedProject("Research", CHAT_PROJECT)
        val state =
            mutableStateOf(
                ChatListUiState(
                    projectList =
                        ProjectListUiState(
                            rows = listOf(project),
                            phase = ChatReadPhase.Ready,
                            source = ChatListSource.Network,
                        ),
                ),
            )
        val cache = InMemoryChatListCache()
        val identity =
            WorkspaceIdentity("https://api.okou.ai/", "user-a", "session-a", "org-a", "member")
        val store = ViewModelStore()
        try {
            val chats = store.testModel {
                listOnlyModel(
                    service = FakeChatListService(),
                    cache = cache,
                    identity = identity,
                    dispatcher = Dispatchers.Unconfined,
                    readDetail = { null },
                )
            }
            val editor =
                mutableStateOf<ProjectRename?>(
                    ProjectRename(
                        WorkspaceRenameTarget.Project(project.id),
                        project.name,
                        restoreFocus = false,
                    ),
                )
            var closed = 0
            compose.setOkouContent {
                editor.value?.let { active ->
                    ProjectRenameDialogHost(
                        chats = chats,
                        list = state.value,
                        editor = active,
                        dismiss = {
                            closed++
                            editor.value = null
                        },
                    )
                }
            }
            assertDisplayed("Rename project")
            compose.runOnIdle {
                state.value =
                    state.value.copy(
                        projectList =
                            ProjectListUiState(
                                phase = ChatReadPhase.Ready,
                                source = ChatListSource.Network,
                            ),
                    )
            }
            compose.waitForIdle()
            assertEquals(1, closed)
            assertMissing("Rename project")
        } finally {
            store.clear()
        }
    }

    private fun dialogText(label: String) = node(hasText(label) and hasAnyAncestor(isDialog()))

    private fun SemanticsNodeInteraction.press(key: Key): SemanticsNodeInteraction =
        performKeyInput { pressKey(key) }

    private fun SemanticsNodeInteraction.assertRadioButton(selected: Boolean) =
        assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton)).let {
            if (selected) it.assertIsSelected() else it.assertIsNotSelected()
        }

    private fun assertSameRowGround(
        selected: SemanticsNodeInteraction,
        other: SemanticsNodeInteraction,
    ) {
        val chosen = selected.pixels()
        val plain = other.pixels()
        val expected = plain[8, plain.height / 2]
        val actual = chosen[8, chosen.height / 2]
        assertTrue(
            "selected row ground expected $expected, got $actual",
            abs(actual.red - expected.red) <= COLOR_TOLERANCE &&
                abs(actual.green - expected.green) <= COLOR_TOLERANCE &&
                abs(actual.blue - expected.blue) <= COLOR_TOLERANCE &&
                abs(actual.alpha - expected.alpha) <= COLOR_TOLERANCE,
        )
    }

    private fun withKeyboardInput(block: () -> Unit) =
        withTouchMode(false) {
            compose.activityRule.scenario.recreate()
            block()
        }

    private fun withFontScale(scale: Float, block: () -> Unit) {
        val previous = RuntimeEnvironment.getFontScale()
        try {
            RuntimeEnvironment.setFontScale(scale)
            compose.activityRule.scenario.recreate()
            assertEquals(scale, compose.activity.resources.configuration.fontScale, 0f)
            block()
        } finally {
            RuntimeEnvironment.setFontScale(previous)
        }
    }

    private fun withKeyboardAndFontScale(scale: Float, block: () -> Unit) =
        withTouchMode(false) { withFontScale(scale, block) }
}
