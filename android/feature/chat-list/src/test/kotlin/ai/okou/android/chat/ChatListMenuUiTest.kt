package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.generated.CreateProjectRequest
import ai.okou.android.api.generated.Indicators
import ai.okou.android.api.generated.IndicatorsThreadsValue as IndicatorValue
import ai.okou.android.api.httpError
import ai.okou.android.auth.WorkspaceIdentity
import androidx.activity.ComponentActivity
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelStore
import kotlinx.coroutines.Dispatchers
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.*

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
            Indicators(mapOf(thread.id to IndicatorValue.UNREAD), mapOf(thread.id to timestamp))
        val running = Indicators(mapOf(thread.id to IndicatorValue.ACTIVE), emptyMap())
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
                            mapOf(MENU_CHAT_B to IndicatorValue.UNREAD),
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
    fun deepSwipeExitsWithManyProjectsPreserveRowActionsOverlapAndRollback() {
        val projects = List(40) { confirmedProject(name = "Project $it", id = "project-$it") }
        val inboxThreads =
            List(60) { i ->
                testConfirmedChat(
                    id = "inbox-$i",
                    title = "Inbox $i",
                    pinnedAt = if (i < 3) CHAT_DATE else null,
                    pinOrder = if (i < 3) "a$i" else null,
                )
            }
        val uiState =
            mutableStateOf(
                ChatListUiState(
                    threads = inboxThreads,
                    listPhase = ChatReadPhase.Ready,
                    confirmedAt = 100L,
                    source = ChatListSource.Network,
                    projectList =
                        ProjectListUiState(
                            rows = projects,
                            phase = ChatReadPhase.Ready,
                            source = ChatListSource.Network,
                        ),
                    indicators = Indicators(emptyMap(), emptyMap()),
                ),
            )
        setChatListScreen(uiState) { id, action ->
            when (action) {
                ChatRowAction.Archive,
                ChatRowAction.Unarchive -> {
                    val archived = action == ChatRowAction.Archive
                    uiState.value =
                        uiState.value.copy(
                            threads =
                                uiState.value.threads.map {
                                    if (it.id == id) it.copy(archived = archived) else it
                                },
                        )
                    true
                }
                ChatRowAction.MarkRead -> {
                    val current = uiState.value.indicators ?: Indicators(emptyMap(), emptyMap())
                    uiState.value =
                        uiState.value.copy(
                            indicators =
                                current.copy(
                                    threads = current.threads - id,
                                    unreadAt = current.unreadAt - id,
                                ),
                        )
                    true
                }
                else -> false
            }
        }

        // Deep Inbox archive with overlapping second swipe and rollback.
        tag("chat_list").performScrollToKey("inbox-59")
        compose.runWithManualClock {
            swipeRow("inbox-59", fromStart = false)
            nextFrameAndSettle()
            advanceAndSettle(48)
            tag("chat_inbox-59").assertDoesNotExist()
            tag("chat_inbox-58").assertIsDisplayed()

            swipeRow("inbox-58", fromStart = false, durationMillis = 48L)
            nextFrameAndSettle()
            advanceAndSettle(32)
            tag("chat_inbox-59").assertDoesNotExist()
            tag("chat_inbox-58").assertDoesNotExist()

            tag("chat_inbox-57").performSemanticsAction(SemanticsActions.OnLongClick)
            nextFrameAndSettle()
            assertDisplayed("Pin chat")

            onIdle {
                uiState.value =
                    uiState.value.copy(
                        threads =
                            uiState.value.threads.map {
                                if (it.id == "inbox-58") it.copy(archived = false) else it
                            },
                    )
            }
            advanceAndSettle(350)
            tag("chat_inbox-59").assertDoesNotExist()
            tag("chat_inbox-58").assertIsDisplayed()
            assertDisplayed("Pin chat")
        }

        // Deep Archived restore exit and rollback.
        val archivedProjects = projects.map { it.copy(archived = true) }
        val archivedThreads =
            List(60) { i ->
                testConfirmedChat(id = "archived-$i", title = "Archived $i", archived = true)
            }
        updateAndSettle {
            uiState.value =
                uiState.value.copy(
                    threads = archivedThreads,
                    filter = ChatListFilter.Archived,
                    projectList = uiState.value.projectList.copy(rows = archivedProjects),
                )
        }
        tag("chat_list").performScrollToKey("archived-59")
        compose.runWithManualClock {
            swipeRow("archived-59", fromStart = false)
            nextFrameAndSettle()
            advanceAndSettle(48)
            tag("chat_archived-59").assertDoesNotExist()
            tag("chat_archived-58").performSemanticsAction(SemanticsActions.OnLongClick)
            nextFrameAndSettle()
            assertDisplayed("Pin chat", "Unarchive chat")

            onIdle {
                uiState.value =
                    uiState.value.copy(
                        threads =
                            uiState.value.threads.map {
                                if (it.id == "archived-59") it.copy(archived = true) else it
                            },
                    )
            }
            advanceAndSettle(350)
            tag("chat_archived-59").assertIsDisplayed()
        }

        // Deep Unread mark-read exit and rollback with folded unread projects above.
        val unreadProjectThreads = projects.mapIndexed { i, project ->
            testConfirmedChat(id = "unread-p-$i", title = "Unread P $i", projectId = project.id)
        }
        val unreadThreads =
            unreadProjectThreads +
                List(60) { i -> testConfirmedChat(id = "unread-$i", title = "Unread $i") }
        val unreadIndicators =
            Indicators(
                threads = unreadThreads.associate { it.id to IndicatorValue.UNREAD },
                unreadAt = unreadThreads.associate { it.id to CHAT_DATE },
            )
        updateAndSettle {
            uiState.value =
                uiState.value.copy(
                    threads = unreadThreads,
                    filter = ChatListFilter.Unread,
                    projectList = uiState.value.projectList.copy(rows = projects),
                    indicators = unreadIndicators,
                )
        }
        tag("chat_list").performScrollToKey("unread-59")
        compose.runWithManualClock {
            swipeRow("unread-59", fromStart = true)
            nextFrameAndSettle()
            advanceAndSettle(48)
            tag("chat_unread-59").assertDoesNotExist()
            tag("chat_unread-58").performSemanticsAction(SemanticsActions.OnLongClick)
            nextFrameAndSettle()
            assertDisplayed("Pin chat", "Mark as read")

            onIdle { uiState.value = uiState.value.copy(indicators = unreadIndicators) }
            advanceAndSettle(350)
            tag("chat_unread-59").assertIsDisplayed()
        }
    }

    @Test
    fun pinnedExitUpdatesNeighborReorderActionsDuringExitAndAfterRollback() {
        val threads =
            listOf(
                testConfirmedChat("pin-0", "Pin 0", pinnedAt = CHAT_DATE, pinOrder = "a0"),
                testConfirmedChat("pin-1", "Pin 1", pinnedAt = CHAT_DATE, pinOrder = "a1"),
                testConfirmedChat("pin-2", "Pin 2", pinnedAt = CHAT_DATE, pinOrder = "a2"),
                testConfirmedChat(id = "ord-0", title = "Ordinary 0"),
            )
        val uiState =
            mutableStateOf(
                ChatListUiState(
                    threads = threads,
                    listPhase = ChatReadPhase.Ready,
                    confirmedAt = 100L,
                    source = ChatListSource.Network,
                    projectList =
                        ProjectListUiState(
                            phase = ChatReadPhase.Ready,
                            source = ChatListSource.Network,
                        ),
                    indicators = Indicators(emptyMap(), emptyMap()),
                ),
            )
        setChatListScreen(uiState) { id, action ->
            if (action != ChatRowAction.Archive) return@setChatListScreen false
            uiState.value =
                uiState.value.copy(
                    threads =
                        uiState.value.threads.map {
                            if (it.id == id) it.copy(archived = true) else it
                        },
                )
            true
        }

        compose.runWithManualClock {
            swipeRow("pin-0", fromStart = false)
            nextFrameAndSettle()
            advanceAndSettle(48)
            tag("chat_pin-0").assertDoesNotExist()

            tag("chat_pin-1").performSemanticsAction(SemanticsActions.OnLongClick)
            nextFrameAndSettle()
            assertDisplayed("Unpin chat", "Move down")
            assertMissing("Move up")

            // Rolling back pin-0 mid-exit restores Move up in pin-1's open menu.
            onIdle { uiState.value = uiState.value.copy(threads = threads) }
            advanceAndSettle(350)
            tag("chat_pin-0").assertIsDisplayed()
            assertDisplayed("Unpin chat", "Move up", "Move down")
        }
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
    fun projectMovePickerChecksTheChatsProjectAndOffersTheWayOut() = withKeyboardInput {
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
                    CreateProjectDialog(
                        editor,
                        null,
                        create = { name, _ -> submitted = name },
                        dismiss = {},
                    )
                }
            }
            text("New project").assertIsDisplayed()
            desc("Project name").performTextReplacement("Field notes")
            text("Create").performScrollTo().assertIsDisplayed().performClick()
            compose.runOnIdle { assertEquals("Field notes", submitted) }
        }

    @Test
    fun cancellingPathEntryRestoresTheFailedChildAndRetrySelectsOnlyThatFolder() {
        val editor = ProjectCreationEditor(restoreFocus = false)
        val reads = mutableListOf<String?>()
        val children = List(30) { "/home/Archive $it" } + "/home/Atlas"
        val computer =
            ProjectComputer(
                "host",
                "Studio",
                true,
                false,
                ai.okou.android.core.ui.R.drawable.okou_ic_computer,
            )
        val computers =
            ProjectComputers(listOf(computer), failed = false, retry = {}) { host, path ->
                assertEquals("host", host)
                val firstAtlasRead = path == "/home/Atlas" && path !in reads
                reads += path
                when {
                    firstAtlasRead -> FolderRead.Failure.Disconnected
                    path == "/other" -> FolderRead.Failure.Missing
                    path == null || path == "/home" ->
                        FolderRead.Listing("/home", "/", "/home", children, false)
                    else -> FolderRead.Listing(path, "/home", "/home", emptyList(), false)
                }
            }
        compose.setOkouContent {
            CreateProjectDialog(
                editor,
                null,
                computers = computers,
                create = { _, _ -> },
                dismiss = {},
            )
        }
        text("Computer folder").performClick()
        text("Studio").performClick()
        text("Select “home”").assertIsEnabled()
        val folders = compose.onNode(hasScrollToIndexAction())
        folders.performScrollToNode(hasText("Atlas"))
        text("Atlas").performClick()
        text("Select “home”").assertIsNotEnabled()
        text("Try again").assertIsDisplayed()
        desc("Folder path").performClick()
        desc("Folder path").performTextReplacement("/other")
        text("Open folder").performClick()
        text("Folder not found. Check the path.").assertIsDisplayed()
        desc("Folder path").performTextReplacement("/corrected")
        text("Folder not found. Check the path.").assertDoesNotExist()
        text("Back").performClick()
        text("Select “home”").assertIsNotEnabled()
        text("Try again").performClick()
        text("No subfolders").assertIsDisplayed()
        text("Select “Atlas”").assertIsEnabled()
        text("~").performClick()
        folders.performScrollToNode(hasText("Atlas"))
        text("Atlas").performClick()
        text("Select “Atlas”").performClick()
        onIdle { assertEquals("/home/Atlas", editor.folder?.path) }
        desc("Project name").assertTextContains("Atlas").assertIsNotFocused()
        text("~/Atlas").assertIsDisplayed()
        text("You can’t change or remove the folder after creating the project.")
            .assertIsDisplayed()
        desc("Clear folder").performClick()
        desc("Project name").assertTextContains("Atlas")
        onIdle {
            assertNull(editor.folder)
            assertEquals(
                listOf(null, "/home/Atlas", "/other", "/home/Atlas", "/home", "/home/Atlas"),
                reads,
            )
        }
    }

    @Test
    fun cancellingAnInflightPathKeepsTheFailedReopenAndRevocationDiscardsTheEdit() {
        val page = ProjectFolderBrowser.Page("host", "Studio", "/saved")
        page.complete(checkNotNull(page.request), FolderRead.Failure.Missing)
        assertNull(page.request)
        page.edit()
        page.open("/other")
        val cancelled = checkNotNull(page.request)
        page.cancelEdit()
        page.complete(cancelled, FolderRead.Listing("/other", "/", "/home", emptyList(), false))
        assertNull(page.selection)
        assertNull(page.request)
        page.retry()
        val retry = checkNotNull(page.request)
        assertEquals("/saved", retry.path)
        page.complete(retry, FolderRead.Listing("/saved", "/", "/home", emptyList(), false))
        assertEquals("/saved", page.selection?.path)
        page.edit()
        page.open("/private")
        page.complete(checkNotNull(page.request), FolderRead.Failure.Access)
        page.cancelEdit()
        assertNull(page.input)
        assertNull(page.read?.listing)
        assertNull(page.selection)
    }

    @Test
    fun incompleteListingAllowsOpeningAnExactPathWithoutSelectingItsTrimmedSibling() {
        val editor = ProjectCreationEditor(restoreFocus = false)
        val computer =
            ProjectComputer(
                "host",
                "Studio",
                false,
                false,
                ai.okou.android.core.ui.R.drawable.okou_ic_computer,
            )
        val computers =
            ProjectComputers(listOf(computer), false, {}) { _, path ->
                when (path) {
                    null -> FolderRead.Listing("/home", "/", "/home", emptyList(), true)
                    "~/Atlas ",
                    "~/Atlas/" ->
                        FolderRead.Listing("/home/Atlas", "/home", "/home", emptyList(), false)
                    else -> FolderRead.Listing(path, "/home", "/home", emptyList(), false)
                }
            }
        compose.setOkouContent {
            CreateProjectDialog(
                editor,
                null,
                computers = computers,
                create = { _, _ -> },
                dismiss = {},
            )
        }
        text("Computer folder").performClick()
        text("Studio").performClick()
        text("Some folders may be missing. Enter a path to open another folder.")
            .assertIsDisplayed()
        text("No subfolders").assertDoesNotExist()
        desc("Folder path").performClick()
        desc("Folder path").performTextReplacement("~/Atlas ")
        text("Open folder").performClick()
        desc("Folder path").assertTextContains("~/Atlas ")
        text("Select “Atlas”").assertDoesNotExist()
        text("This path can’t be used for a project. Choose another folder.").assertIsDisplayed()
        desc("Folder path").performTextReplacement("~/Atlas/")
        text("Open folder").performClick()
        text("Select “Atlas”").assertIsEnabled()
        desc("Folder path").performClick()
        desc("Folder path").performTextReplacement("/home/Atlas ")
        text("Open folder").performClick()
        text("Select “Atlas ”").assertIsNotEnabled()
        text("This path can’t be used for a project. Choose another folder.").assertIsDisplayed()
    }

    private val studio =
        ProjectComputer(
            "studio",
            "Studio",
            false,
            false,
            ai.okou.android.core.ui.R.drawable.okou_ic_computer,
        )

    private fun studioWithAtlasFolder() =
        ProjectComputers(listOf(studio), false, {}) { _, _ ->
            FolderRead.Listing("/home/Atlas", "/home", "/home", emptyList(), false)
        }

    @Test
    fun reselectingTheSameFolderOnARenamedComputerDismissesWithoutDiscardingEdits() {
        val folder = ProjectFolder("studio", "/home/Atlas", "/old-home", "Old name")
        val editor =
            ProjectCreationEditor(false, initialName = "Field notes", initialFolder = folder)
        val computers = studioWithAtlasFolder()
        var dismissed = false
        compose.setOkouContent {
            ProjectDestinationDialog(
                editor,
                computers,
                selectedName = "Field notes",
                selectedFolder = folder,
                isActive = { !dismissed },
                onFolderAccessLost = { fail("A computer rename preserves access") },
                select = { _, _ -> fail("Cancel must not replace the saved target") },
                dismiss = { dismissed = true },
            )
        }
        text("/home/Atlas").assertIsDisplayed()
        text("Studio").performClick()
        text("Select “Atlas”").performClick()
        text("~/Atlas").assertIsDisplayed()
        text("Cancel").performClick()
        text("Discard unsaved changes?").assertDoesNotExist()
        onIdle { assertTrue(dismissed) }
    }

    @Test
    fun onlyLosingAccessToTheSavedComputerInvalidatesTheDraftFolder() {
        val folder = ProjectFolder("studio", "/home/Atlas", "/home", "Studio")
        val editor =
            ProjectCreationEditor(false, initialName = "Field notes", initialFolder = folder)
        val laptop = studio.copy(connectionId = "laptop", name = "Laptop")
        var devices by mutableStateOf<List<ProjectComputer>?>(null)
        var lost: ProjectFolder? = null
        compose.setOkouContent {
            val computers =
                ProjectComputers(
                    devices,
                    failed = devices == null,
                    retry = { devices = listOf(studio, laptop) },
                ) { _, path ->
                    if (path == folder.path) FolderRead.Failure.Denied
                    else FolderRead.Failure.Access
                }
            ProjectDestinationDialog(
                editor,
                computers,
                selectedName = "Field notes",
                selectedFolder = folder,
                isActive = { true },
                onFolderAccessLost = { lost = it },
                select = { _, _ -> fail("Browsing must not confirm edits") },
                dismiss = {},
            )
        }
        text("~/Atlas").assertIsDisplayed()
        text("Studio").performClick()
        text("Couldn’t load computers.").assertIsDisplayed()
        text("Try again").performClick()
        text("You don’t have permission to open this folder.").assertIsDisplayed()
        text("Back").performClick()
        text("Laptop").performClick()
        val accessLost =
            "You no longer have access to this computer. Choose another or clear the folder."
        text(accessLost).assertIsDisplayed()
        onIdle { assertNull(lost) }
        text("Back").performClick()
        text("Studio").performClick()
        text(accessLost).assertIsDisplayed()
        onIdle { assertEquals(folder, lost) }
    }

    @Test
    fun draftProjectConfirmsTheSameBindingAndNormalizedNameAcrossDisplayChanges() {
        val editor = ProjectCreationEditor(restoreFocus = false, initialName = "\uFEFFField notes ")
        val computers = studioWithAtlasFolder()
        var selected: Pair<String, ProjectFolder?>? = null
        compose.setOkouContent {
            ProjectDestinationDialog(
                editor,
                computers,
                selectedName = null,
                selectedFolder = null,
                isActive = { true },
                onFolderAccessLost = {},
                select = { name, folder -> selected = name to folder },
                dismiss = {},
            )
        }
        text("Use this name").assertIsEnabled()
        text("Computer folder").performClick()
        text("Studio").performClick()
        text("Select “Atlas”").performClick()
        text("~/Atlas").assertIsDisplayed()
        text("The project will be created when you send your first message.").assertExists()
        val confirm = text("Use this project").clickAction()
        val renamed = ProjectFolder("studio", "/home/Atlas", "/", "Renamed")
        onIdle {
            assertNull(selected)
            editor.field.input.setTextAndPlaceCursorAtEnd("Field notes")
            editor.selectFolder(renamed)
            assertTrue(confirm())
            assertEquals("Field notes" to renamed, selected)
        }
    }

    private fun ViewModelStore.projectList(service: FakeChatListService) = testModel {
        listOnlyModel(
            service = service,
            cache = InMemoryChatListCache(),
            identity =
                WorkspaceIdentity("https://api.okou.ai/", "user-a", "session-a", "org-a", "member"),
            dispatcher = Dispatchers.Unconfined,
            readDetail = { null },
        )
    }

    private fun SemanticsNodeInteraction.clickAction() =
        checkNotNull(assertIsEnabled().fetchSemanticsNode().config[SemanticsActions.OnClick].action)

    private fun projectComputers(devices: () -> List<ProjectComputer>) =
        ProjectComputers(
            devices(),
            failed = false,
            retry = {},
            removed = { id -> devices().none { it.connectionId == id } },
        ) { _, _ ->
            error("Unexpected folder read")
        }

    @Test
    fun closingBeforeRedrawPreservesTheLossOfAccessDetectedByConfirmation() {
        val folder = ProjectFolder("studio", "/home/Atlas", "/home", "Studio")
        val editor = ProjectCreationEditor(false, initialName = "Notes", initialFolder = folder)
        var open by mutableStateOf(true)
        var devices by mutableStateOf(listOf(studio, studio.copy(connectionId = "other")))
        var lost: ProjectFolder? = null
        compose.setOkouContent {
            if (open) {
                ProjectDestinationDialog(
                    editor,
                    projectComputers { devices },
                    selectedName = "Notes",
                    selectedFolder = folder,
                    isActive = { open },
                    onFolderAccessLost = { lost = it },
                    select = { _, _ -> fail("An obsolete choice cannot replace the draft") },
                    dismiss = { open = false },
                )
            }
        }
        val confirm = text("Use this project").clickAction()
        val cancel = text("Cancel").clickAction()
        onIdle {
            editor.selectFolder(folder.copy(connectionId = "other"))
            assertTrue(confirm())
            assertNull(lost)
            editor.selectFolder(folder)
            devices = emptyList()
            assertTrue(confirm())
            assertTrue(cancel())
            assertEquals(folder, lost)
        }
        text("Use this project").assertDoesNotExist()
    }

    @Test
    fun createAndMoveOnlySendsTheChoiceStillOpenForThatChat() {
        val store = ViewModelStore()
        try {
            val writes = mutableListOf<CreateProjectRequest>()
            val moves = mutableListOf<String>()
            val service =
                object : FakeChatListService() {
                    override suspend fun moveThreadToProject(
                        threadId: String,
                        projectId: String?,
                        eventId: String,
                    ) {
                        moves += threadId
                    }
                }
            service.eventsRead = { since ->
                if (since != null) EmptyChatEvents
                else
                    TestJson.decodeFromString(
                        ChatReplayFixture.eventsJson(
                            chatEventWire(),
                            chatEventWire(
                                id = AltEventId,
                                seq = 18,
                                thread = CHAT_IN_PROJECT,
                                title = "Second",
                            ),
                        ),
                    )
            }
            service.createProjectWrite = {
                writes += it
                confirmedProject(it.name, it.id)
            }
            val chats = store.projectList(service)
            val names = store.testModel { WorkspaceNamePresentation() }
            val folder = ProjectFolder("studio", "/home/Atlas", "/home", "Studio")
            var ready by mutableStateOf(true)
            fun open(id: String) {
                names.openProjectCreation(false, id)
                checkNotNull(names.projectCreation).selectFolder(folder)
            }
            compose.runOnUiThread {
                chats.refresh()
                open(CHAT_PERSONAL)
            }
            compose.setOkouContent {
                ProjectCreationHost(chats, names, null, chats.uiState.collectAsState(), { ready }) {
                    studioWithAtlasFolder()
                }
            }
            val move = text("Create and move")
            val first = move.clickAction()
            onIdle {
                names.dismissProjectCreation(checkNotNull(names.projectCreation), chats)
                open(CHAT_IN_PROJECT)
                assertTrue(first())
            }
            text("Second").assertExists()
            val second = move.clickAction()
            onIdle {
                val editor = checkNotNull(names.projectCreation)
                ready = false
                assertTrue(second())
                ready = true
                editor.selectFolder(folder.copy(path = "/home/Other"))
                assertTrue(second())
                editor.selectFolder(folder)
                editor.field.input.setTextAndPlaceCursorAtEnd("  Notes ")
                assertTrue(second())
                assertTrue(writes.isEmpty())
                assertTrue(moves.isEmpty())
            }
            desc("Project name").performClick().performImeAction()
            onIdle {
                val request = writes.single()
                assertEquals(CHAT_IN_PROJECT, request.fromThreadId)
                assertEquals("Notes", request.name)
                assertEquals(folder.connectionId, request.connectionId)
                assertEquals(folder.path, request.path)
                assertEquals(request.id, request.eventId)
                assertTrue(moves.isEmpty())
            }
        } finally {
            store.clear()
        }
    }

    @Test
    fun aShareRevokedDuringCreationHidesThePathAndKeepsTheName() {
        val store = ViewModelStore()
        try {
            val service =
                FakeChatListService().apply {
                    createProjectWrite = { throw httpError(404) }
                }
            val chats = store.projectList(service)
            val names = store.testModel { WorkspaceNamePresentation() }
            names.openProjectCreation(restoreFocus = false)
            val computer =
                ProjectComputer(
                    "host",
                    "Studio",
                    true,
                    false,
                    ai.okou.android.core.ui.R.drawable.okou_ic_computer,
                )
            var devices by mutableStateOf(listOf(computer))
            compose.setOkouContent {
                ProjectCreationHost(
                    chats,
                    names,
                    null,
                    chats.uiState.collectAsState(),
                    workspaceReady = { true },
                ) {
                    ProjectComputers(
                        devices,
                        failed = false,
                        retry = { devices = emptyList() },
                    ) { _, _ ->
                        FolderRead.Listing("/home/Atlas", "/home", "/home", emptyList(), false)
                    }
                }
            }
            desc("Project name").performTextReplacement("Field notes")
            text("Computer folder").performClick()
            text("Studio").performClick()
            text("Select “Atlas”").performClick()
            text("~/Atlas").assertIsDisplayed()
            text("Create").performClick()
            text("~/Atlas").assertDoesNotExist()
            text("Create").assertIsNotEnabled()
            desc("Clear folder").performClick()
            desc("Project name").assertTextContains("Field notes")
            text("Create").assertIsEnabled()
        } finally {
            store.clear()
        }
    }

    @Test
    fun revokedFolderCannotBeSubmittedOrSilentlyDropped() {
        val store = ViewModelStore()
        try {
            val writes = mutableListOf<CreateProjectRequest>()
            val service =
                FakeChatListService().apply {
                    createProjectWrite = {
                        writes += it
                        confirmedProject(it.name, it.id)
                    }
                }
            val chats = store.projectList(service)
            val names = store.testModel { WorkspaceNamePresentation() }
            names.openProjectCreation(false)
            val editor = checkNotNull(names.projectCreation)
            val folder = ProjectFolder("studio", "/private", "/home", "Studio")
            editor.selectFolder(folder)
            var directoryReady by mutableStateOf(false)
            var devices by mutableStateOf(listOf(studio))
            compose.setOkouContent {
                ProjectCreationHost(chats, names, null, chats.uiState.collectAsState(), { true }) {
                    if (directoryReady) projectComputers { devices } else null
                }
            }
            val create = text("Create")
            create.assertIsNotEnabled()
            onIdle { directoryReady = true }
            text("/private").assertIsDisplayed()
            val submit = create.clickAction()
            onIdle {
                devices = emptyList()
                assertTrue(submit())
            }
            text("/private").assertDoesNotExist()
            onIdle { devices = listOf(studio) }
            create.assertIsNotEnabled()
            desc("Project name").performClick().performImeAction()
            onIdle { editor.selectFolder(folder) }
            val clear = desc("Clear folder").clickAction()
            val withFolder = create.clickAction()
            onIdle {
                assertTrue(clear())
                assertTrue(withFolder())
                assertTrue(writes.isEmpty())
            }
            desc("Project name").assertTextContains("private")
            create.assertIsEnabled().performClick()
            onIdle {
                val request = writes.single()
                assertEquals("private", request.name)
                assertNull(request.fromThreadId)
                assertNull(request.connectionId)
                assertNull(request.path)
            }
        } finally {
            store.clear()
        }
    }

    @Test
    fun projectDeleteDialogHostDisablesWhileBusyAndClosesWhenHidden() {
        val project = confirmedProject("Research", CHAT_PROJECT)
        val projectList = ProjectListUiState(listOf(project), source = ChatListSource.Network)
        val state = mutableStateOf(ChatListUiState(projectList = projectList))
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
                state.value.copy(inFlightProjectMoves = mapOf(CHAT_PERSONAL to setOf(CHAT_PROJECT)))
        }
        dialogText("Delete project").assertIsNotEnabled()
        updateAndSettle { showList.value = false }
        assertEquals(1, dismissed)
        assertMissing("Delete project?")
    }

    @Test
    fun projectRenameDialogHostClosesWhenProjectDisappearsFromReadyList() {
        val project = confirmedProject("Research", CHAT_PROJECT)
        val rows = listOf(project)
        val projectListUiState =
            ProjectListUiState(rows, phase = ChatReadPhase.Ready, source = ChatListSource.Network)
        val state = mutableStateOf(ChatListUiState(projectList = projectListUiState))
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
            val names = store.testModel { WorkspaceNamePresentation() }
            names.openProject(project.id, restoreFocus = false, list = state.value)
            compose.setOkouContent {
                (names.editor as? ProjectRename)?.let { active ->
                    ProjectRenameDialogHost(chats, state.value, active, names)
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
            assertNull(names.editor)
            assertMissing("Rename project")
        } finally {
            store.clear()
        }
    }

    private fun setChatListScreen(
        uiState: State<ChatListUiState>,
        performRowAction: (String, ChatRowAction) -> Boolean,
    ) {
        compose.setOkouContent {
            ChatListScreen(
                state = uiState.value,
                draftIds = remember { mutableStateOf(emptySet()) },
                open = {},
                provisionalChats = emptyList(),
                openProvisional = {},
                performRowAction = performRowAction,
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
    }

    private fun swipeRow(threadId: String, fromStart: Boolean, durationMillis: Long = 200L) {
        tag("chat_$threadId").performTouchInput {
            val direction = if (fromStart) 1f else -1f
            val edge = if (fromStart) centerLeft else centerRight
            val start = edge + Offset(8.dp.toPx() * direction, 0f)
            val end = start + Offset(width * 0.85f * direction, 0f)
            swipe(start, end, durationMillis = durationMillis)
        }
    }

    private fun dialogText(label: String) = node(hasText(label) and hasAnyAncestor(isDialog()))

    private fun SemanticsNodeInteraction.press(key: Key): SemanticsNodeInteraction =
        performKeyInput {
            pressKey(key)
        }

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
            isColorClose(actual, expected, COLOR_TOLERANCE),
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
