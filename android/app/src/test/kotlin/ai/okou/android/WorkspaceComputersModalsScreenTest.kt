package ai.okou.android

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.ChatEvents
import ai.okou.android.api.generated.Indicators
import ai.okou.android.api.generated.IndicatorsThreadsValue
import ai.okou.android.api.generated.ReadState
import ai.okou.android.api.generated.ThreadDetail
import ai.okou.android.api.httpError
import ai.okou.android.auth.SessionStage
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.ChatCacheStore
import ai.okou.android.chat.ChatComposerModel
import ai.okou.android.chat.ChatListModel
import ai.okou.android.chat.ChatRowAction
import ai.okou.android.chat.HistoryCursor
import ai.okou.android.chat.HistoryPage
import ai.okou.android.chat.WorkspaceSearchType
import ai.okou.android.chat.assertTextColor
import ai.okou.android.chat.openChatCache
import ai.okou.android.entry.AppEntryAction
import ai.okou.android.entry.AppEntryInbox
import ai.okou.android.entry.AppEntryRequest
import ai.okou.android.entry.WorkspaceAppEntry
import ai.okou.android.remotedevices.ActiveCloudChat
import ai.okou.android.remotedevices.CloudComputersUsage
import ai.okou.android.remotedevices.ComputerDetailHost
import ai.okou.android.remotedevices.ComputersCatalogBody
import ai.okou.android.remotedevices.RemoteDeviceDirectoryModel
import ai.okou.android.remotedevices.RemoteDeviceDirectoryService
import ai.okou.android.remotedevices.RemoteDeviceDirectoryUiState
import ai.okou.android.remotedevices.RemoteDeviceHostLiveState
import ai.okou.android.remotedevices.RemoteDeviceHostPresence
import ai.okou.android.remotedevices.RemoteDeviceItem
import ai.okou.android.remotedevices.RemoteDeviceSharingAudience
import ai.okou.android.remotedevices.WorkspaceMemberSummary
import ai.okou.android.remotedevices.activeCloudChatRowKey
import ai.okou.android.remotedevices.computerRowKey
import ai.okou.android.state.ComputersDirectoryScope
import androidx.activity.compose.setContent
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlin.time.TestTimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@Config(qualifiers = "en-rUS-w412dp-h900dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class WorkspaceComputersModalsScreenTest : ActivityFileFixture() {
    private fun buildModel(service: RemoteDeviceDirectoryService) =
        RemoteDeviceDirectoryModel(
            service = service,
            authorized = {
                true
            }, // Compose drives the feedback delay. Host execution time must not consume it.
            snapshotClock = TestTimeSource(),
            onSessionFailure = {},
        )

    @Composable
    private fun ComputersHub(model: RemoteDeviceDirectoryModel, selected: String? = null) {
        OkouTheme(false) {
            WorkspaceHubStandalone(
                initialType = WorkspaceSearchType.Computers,
                computers = model,
                initialComputerId = selected,
                currentUserId = "user-1",
            )
        }
    }

    private fun openSetup(
        service: StubDirectoryService,
        action: String,
        largeText: Boolean = false,
    ) {
        val model = buildModel(service)
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides if (largeText) Density(density.density, 2f) else density,
            ) {
                OkouTheme(largeText) {
                    WorkspaceHubStandalone(
                        initialType = WorkspaceSearchType.Computers,
                        computers = model,
                        currentUserId = "user-1",
                        computerLimit = 1,
                    )
                }
            }
        }
        tag("computers-directory").performScrollToNode(hasText(action))
        text(action).performClick()
    }

    @Test
    fun recreatingTheActivityKeepsTheLinuxSelectionAndTheOriginalConnectionBaseline() {
        var devices = emptyList<RemoteDeviceItem>()
        val model = buildModel(StubDirectoryService(listHandler = { devices }))
        fun attach() =
            compose.activityRule.scenario.onActivity { activity ->
                activity.setContent {
                    ComputersHub(model)
                }
            }
        attach()
        tag("computers-directory").performScrollToNode(hasText("Connect a computer"))
        text("Connect a computer").performClick()
        text("Linux").performClick()
        compose.runOnIdle { devices = listOf(ownedDevice()) }
        compose.activityRule.scenario.recreate()
        attach()
        text("Linux").assertIsSelected()
        text("Check connection").performClick()
        tag("computer-setup-result-dev-owned").assertExists()
    }

    @Test
    fun toolbarBackKeepsOnlineComputerActionsBrightButInertDuringTheSlide() {
        val device =
            ownedDevice().let {
                it.copy(
                    connections = listOf(it.connections.single().copy(supportsTerminal = true)),
                    supportsResources = true,
                    supportsTunnelV3 = true,
                    serviceSessions = true,
                )
            }
        val state =
            RemoteDeviceDirectoryUiState(
                devices = listOf(device),
                presenceByHostId =
                    mapOf(
                        device.connections.single().id to
                            RemoteDeviceHostPresence(
                                RemoteDeviceHostLiveState.Online,
                                "2026-12-18T12:00:00Z",
                            ),
                    ),
            )
        val model = buildModel(StubDirectoryService(listOf(device)))
        val showDetail = mutableStateOf(true)
        compose.setOkouContent(dark = true) {
            OkouNavDisplay(
                backStack = if (showDetail.value) listOf(false, true) else listOf(false),
                onBack = { showDetail.value = false },
                pauseOnDrag = true,
            ) { detail ->
                if (detail) {
                    ComputerDetailHost(
                        model = model,
                        state = state,
                        selectedId = device.id,
                        currentUserId = "user-1",
                        wide = false,
                        detailAnnouncements = remember { PaneReadAnnouncements() },
                        onBack = { showDetail.value = false },
                        onDeleted = {},
                        onNewChat = { _, _ -> false },
                    )
                } else Text("Computers")
            }
        }
        val labels = listOf("Computer access", "Sharing")
        val colors = labels.associateWith { label ->
            text(label).assertIsEnabled()
            text(label, useUnmergedTree = true).textLayoutResult().layoutInput.style.color
        }
        compose.runWithManualClock {
            desc("Back").performClick()
            advance(64)
            text("Computers").assertExists()
            for ((label, color) in colors) {
                text(label).assertDoesNotExist()
                text(label, useUnmergedTree = true).assertTextColor(color)
            }
            text("Sharing", useUnmergedTree = true).performTouchInput { click() }
            advance(300)
        }
        text("Sharing", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("computer-sharing-sheet").assertDoesNotExist()
    }

    @Test
    fun offlineComputerCanSeedAChatButCannotStartLiveMonitoring() {
        val device = ownedDevice().copy(supportsResources = true, supportsTunnelV3 = true)
        val model =
            buildModel(StubDirectoryService(listOf(device), RemoteDeviceHostLiveState.Offline))
        var selected: Pair<String, String>? = null
        compose.setOkouContent {
            WorkspaceHubStandalone(
                initialType = WorkspaceSearchType.Computers,
                initialComputerId = device.id,
                computers = model,
                currentUserId = "user-1",
                onNewComputerChat = { id, name ->
                    selected = id to name
                    false
                },
            )
        }
        tag("computer-manage").performClick()
        text("System usage").assertDoesNotExist()
        text("New chat").performClick()
        text("Couldn’t open a new chat. Try again.").assertExists()
        compose.runOnIdle {
            org.junit.Assert.assertEquals(device.id to device.displayName, selected)
        }
    }

    @Test
    fun firstRegistrationFillingTheLimitOpensOfflineMacHelpAndReturnsToItsRow() {
        var devices = emptyList<RemoteDeviceItem>()
        openSetup(
            StubDirectoryService(
                listHandler = { devices },
                presence = RemoteDeviceHostLiveState.Offline,
            ),
            "Connect a computer",
        )
        text("Mac").assertIsSelected()
        assertDisplayed("Copy Mac download link", "Mac permissions")
        compose.runOnIdle { devices = listOf(ownedDevice()) }
        text("Check connection").performClick()
        tag("computer-setup-result-dev-owned")
            .assertTextContains("Offline", substring = true)
            .performClick()
        tag("computer-setup").assertDoesNotExist()
        tag("computer-detail").assertIsDisplayed()
        text("Screen Recording and Accessibility", substring = true).assertIsDisplayed()
        desc("Back").performClick()
        tag(computerRowKey("dev-owned")).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h700dp")
    fun linuxSetupOnNarrowScreenKeepsCommandsAndSeparatesFailedAndEmptyChecks() {
        val shared = ownedDevice().copy(sharedWithMe = true)
        var failed = false
        openSetup(
            StubDirectoryService(
                listHandler = {
                    if (failed) throw httpError(400, message = "Failed")
                    listOf(shared)
                },
            ),
            "Connect",
            largeText = true,
        )
        text("Linux").performClick()
        text("curl -fsSL https://node.okou.ai | sh").performScrollTo().assertIsDisplayed()
        text("~/.local/bin/okou-node run").performScrollTo().assertIsDisplayed()
        compose.runOnIdle { failed = true }
        text("Check connection").performClick()
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = true)
        text("Couldn’t check the connection. Try again.")
            .assertIsDisplayed()
            .assertTextColor(colors.onSurfaceVariant)
        text("Linux").assertIsSelected()
        compose.runOnIdle { failed = false }
        text("Check connection").performClick()
        text("No new computer found.", substring = true).assertIsDisplayed()
        text("Couldn’t check the connection. Try again.").assertDoesNotExist()
        text("~/.local/bin/okou-node install").performScrollTo().assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun fullWorkspaceExplainsTheLimitAndRestoresKeyboardFocusToConnect() =
        compose.withKeyboardInput {
            openSetup(StubDirectoryService(), "Connect")
            text("You’ve reached the computer limit", substring = true).assertIsDisplayed()
            text("Check connection").assertDoesNotExist()
            text("Close").performClick()
            text("Connect").assertIsFocused()
        }

    @Test
    fun renameDialogShowsInlineErrorClearsOnEditPreservesInFlightEditsAndRestoresFocus() =
        compose.withKeyboardInput {
            var failFirst = true
            val secondRenameGate = CompletableDeferred<String>()
            var attempts = 0
            val model =
                buildModel(
                    StubDirectoryService(
                        renameHandler = { _, name ->
                            attempts++
                            if (failFirst) {
                                failFirst = false
                                throw ApiFailure.Http(500, null, "boom", null)
                            }
                            if (attempts == 2) secondRenameGate.await() else name
                        },
                    ),
                )
            compose.setContent {
                OkouTheme(false) {
                    WorkspaceHubStandalone(
                        initialType = WorkspaceSearchType.Computers,
                        computers = model,
                        initialComputerId = "dev-owned",
                        currentUserId = "user-1",
                    )
                }
            }
            compose.waitForIdle()
            compose.onNodeWithTag("computer-manage").performClick()
            compose.onNodeWithText("Rename computer").performClick()
            compose.waitForIdle()
            compose.onNodeWithTag("computer-rename-input").performTextClearance()
            compose.onNodeWithTag("computer-rename-input").performTextInput("Studio Pro")
            compose.onNodeWithText("Save").performClick()
            compose.waitForIdle()
            // Failure keeps the dialog open with inline supporting text, cleared on next edit.
            compose.onNodeWithTag("computer-rename-input").assertIsDisplayed()
            compose.onNodeWithText("Couldn’t save. Your changes are kept.").assertIsDisplayed()
            compose.onNodeWithTag("computer-rename-input").performTextInput(" 2")
            compose.waitForIdle()
            compose.onNodeWithText("Couldn’t save. Your changes are kept.").assertDoesNotExist()
            // Start a second save, edit the field while it is in flight, and verify the dialog
            // stays
            // open with the newer edit preserved when the save succeeds.
            compose.onNodeWithText("Save").performClick()
            compose.waitForIdle()
            compose.onNodeWithTag("computer-rename-input").performTextInput(" Draft")
            compose.waitForIdle()
            secondRenameGate.complete("Studio Pro 2")
            compose.waitForIdle()
            compose.onNodeWithTag("computer-rename-input").assertIsDisplayed()
            compose.onNodeWithTag("computer-rename-input").assertTextContains("Studio Pro 2 Draft")
            // Saving the final edit closes the dialog and restores focus to the menu it came from.
            compose.onNodeWithText("Save").performClick()
            compose.waitForIdle()
            compose.onNodeWithTag("computer-rename-input").assertDoesNotExist()
            compose.onNodeWithTag("computer-manage").assertIsFocused()
        }

    private fun attachDetail(model: RemoteDeviceDirectoryModel) {
        compose.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                ComputersHub(model, selected = "dev-owned")
            }
        }
    }

    @Test
    fun recreatingDuringRenameKeepsTheDraftAndReceivesThePendingSaveFailure() {
        val reply = CompletableDeferred<String>()
        val writes = mutableListOf<String>()
        val model =
            buildModel(
                StubDirectoryService(
                    renameHandler = { _, name ->
                        writes += name
                        reply.await()
                    },
                ),
            )
        attachDetail(model)
        tag("computer-manage").performClick()
        compose.onNodeWithText("Rename computer").performClick()
        val input = tag("computer-rename-input")
        input.performTextReplacement("New Mac")
        input.performImeAction()
        text("Saving…").assertIsNotEnabled()
        input.performTextReplacement("Newer Mac")
        compose.activityRule.scenario.recreate()
        attachDetail(model)
        input.assertTextContains("Newer Mac")
        reply.completeExceptionally(httpError(500, message = "failure"))
        text("Couldn’t save. Your changes are kept.").assertIsDisplayed()
        input.assertTextContains("Newer Mac")
        assertEquals(listOf("New Mac"), writes)
    }

    @Test
    fun recreatingSharingRetainsSelectedMembersAndClosesOnTheOriginalSaveReceipt() {
        val reply = CompletableDeferred<Unit>()
        val writes = mutableListOf<RemoteDeviceSharingAudience>()
        val model =
            buildModel(
                StubDirectoryService(
                    setSharingHandler = { _, audience ->
                        writes += audience
                        reply.await()
                    },
                ),
            )
        attachDetail(model)
        tag("computer-sharing-row").performScrollTo().performClick()
        text("Selected members").performClick()
        text("Alice").performClick()
        compose.activityRule.scenario.recreate()
        attachDetail(model)
        text("Alice").assertIsOn()
        text("Save").performClick()
        text("Saving…").assertIsNotEnabled()
        compose.activityRule.scenario.recreate()
        attachDetail(model)
        text("Saving…").assertIsNotEnabled()
        reply.complete(Unit)
        tag("computer-sharing-sheet").assertDoesNotExist()
        assertEquals(listOf(RemoteDeviceSharingAudience.Members(listOf("user-2"))), writes)
    }

    @Test
    fun sharingSheetUsesDelayedSkeletonShowsInlineErrorAndRestoresFocus() =
        compose.withKeyboardInput {
            val membersGate = CompletableDeferred<List<WorkspaceMemberSummary>>()
            var failSave = true
            val model =
                buildModel(
                    StubDirectoryService(
                        orgMembersHandler = { membersGate.await() },
                        setSharingHandler = { _, _ ->
                            if (failSave) {
                                failSave = false
                                throw httpError(503, "REVOCATION_PENDING", message = "pending")
                            }
                        },
                    ),
                )
            compose.setContent {
                ComputersHub(model, selected = "dev-owned")
            }
            compose.waitForIdle()
            tag("computer-sharing-row").performScrollTo()
            compose.mainClock.autoAdvance = false
            tag("computer-sharing-row").performClick()
            advanceFrame()
            text("Selected members").performClick()
            advanceFrame()
            advance(150)
            // Before 250ms, no loading skeleton or spinner flashes.
            val skeleton = tag("computer-sharing-members-skeleton")
            skeleton.assertDoesNotExist()
            advance(150)
            compose.mainClock.autoAdvance = true
            skeleton.assertIsDisplayed()
            membersGate.complete(
                listOf(WorkspaceMemberSummary("user-2", "alice@okou.ai", "Alice", null, "", false)),
            )
            compose.waitForIdle()
            text("Alice").assertIsDisplayed().performClick()
            text("Save").performClick()
            compose.waitForIdle()
            // Save failure stays inline inside the sheet footer and clears when editing or
            // retrying.
            tag("computer-sharing-sheet").assertIsDisplayed()
            text("Still closing previous access. Try again shortly.").assertIsDisplayed()
            text("Workspace").performClick()
            compose.waitForIdle()
            text("Still closing previous access. Try again shortly.").assertDoesNotExist()
            text("Save").performClick()
            compose.waitForIdle()
            tag("computer-sharing-sheet").assertDoesNotExist()
            tag("computer-sharing-row").assertIsFocused()
        }

    @Test
    fun deleteDialogStaysOpenWithInlineStatusOnFailureAndRestoresFocusOnCancel() =
        compose.withKeyboardInput {
            val model =
                buildModel(
                    StubDirectoryService(
                        deleteHandler = {
                            throw httpError(409, "REVOCATION_PENDING", message = "pending")
                        },
                    ),
                )
            compose.setContent {
                ComputersHub(model, selected = "dev-owned")
            }
            compose.waitForIdle()
            tag("computer-manage").performClick()
            compose.onNodeWithText("Delete computer").performClick()
            compose.waitForIdle()
            node(hasText("Delete") and hasAnyAncestor(isDialog())).performClick()
            compose.waitForIdle()
            node(hasText("Delete Mac Studio?") and hasAnyAncestor(isDialog())).assertIsDisplayed()
            node(
                    hasText("Still closing previous access. Try again shortly.") and
                        hasAnyAncestor(isDialog()),
                )
                .assertIsDisplayed()
            node(hasText("Cancel") and hasAnyAncestor(isDialog())).performClick()
            compose.waitForIdle()
            node(hasText("Delete Mac Studio?") and hasAnyAncestor(isDialog())).assertDoesNotExist()
            tag("computer-manage").assertIsFocused()
        }

    @Test
    fun unavailableDirectoryShowsPunctuatedNotice() {
        val model =
            buildModel(
                StubDirectoryService(
                    listHandler = { throw httpError(403, "FORBIDDEN", message = "denied") },
                ),
            )
        compose.setContent {
            ComputersHub(model)
        }
        compose.waitForIdle()
        text("Couldn’t load computers.").assertIsDisplayed()
    }

    @Test
    fun activeCloudChatReturnFocusRestoresRowAndFallsBackWhenChatStopsDuringRefresh() =
        compose.withKeyboardInput {
            val activeChats =
                mutableStateOf(
                    listOf(
                        ActiveCloudChat("chat-1", "Deploy build"),
                        ActiveCloudChat("chat-2", "Run benchmarks"),
                    ),
                )
            val directoryState =
                mutableStateOf(
                    RemoteDeviceDirectoryUiState(
                        devices = listOf(ownedDevice()),
                        directoryRefreshing = true,
                        cloudUsage = CloudComputersUsage(limit = 4, active = 2, available = 2),
                    ),
                )
            val returnFocus = DirectoryReturnFocus()
            compose.setOkouContent {
                val position = rememberLazyListState()
                val announcements = remember { PaneReadAnnouncements() }
                val fallbackFocus = remember { FocusRequester() }
                val filterFocus = remember { FocusRequester() }
                ComputersCatalogBody(
                    model = null,
                    state = directoryState.value,
                    scope = ComputersDirectoryScope.All,
                    query = "",
                    hasPendingInput = false,
                    currentUserId = "user-1",
                    computerLimit = 5,
                    isWorkspaceAdmin = false,
                    activeChats = activeChats.value,
                    runningIndicator = {},
                    position = position,
                    announcements = announcements,
                    selectedId = null,
                    returnFocus = returnFocus,
                    fallbackFocus = fallbackFocus,
                    filterFocus = filterFocus,
                    rowStillPresent = { true },
                    workspaceReady = true,
                    onClearQuery = {},
                    onScope = {},
                    onSelectDevice = {},
                    onOpenChat = {},
                    onManageLimit = { false },
                )
            }
            compose.waitForIdle()
            // Return from chat-1 while a directory refresh is still in flight: focus restores to
            // chat-1.
            compose.runOnIdle {
                returnFocus.returningFrom(
                    activeCloudChatRowKey("chat-1"),
                    InputMode.Keyboard,
                    keyboardOnly = false,
                    previousIndex = 4,
                    rowOffset = 0,
                )
            }
            compose.waitForIdle()
            tag(activeCloudChatRowKey("chat-1")).assertIsFocused()
            // chat-1 stops running while the refresh finishes: focus transfers to chat-2 instead
            // of getting dropped by a stale activeChats capture on disposal.
            compose.runOnIdle {
                activeChats.value = listOf(ActiveCloudChat("chat-2", "Run benchmarks"))
                directoryState.value = directoryState.value.copy(directoryRefreshing = false)
            }
            compose.waitForIdle()
            tag(activeCloudChatRowKey("chat-2")).assertIsFocused()
        }

    private fun withComputersApp(
        sessionId: String,
        orgId: String,
        block: (ChatListModel, (WorkspaceAppEntry?) -> Unit) -> Unit,
    ) = compose.withKeyboardInput {
        val app = compose.activity.application as TestOkouApplication
        val identity = WorkspaceIdentity("https://api.okou.ai", "user-1", sessionId, orgId)
        val json = Json { ignoreUnknownKeys = true }
        var deletedEventId: String? = null
        val chatService =
            object : TestChatService() {
                override suspend fun chatEvents(since: Long?): ChatEvents =
                    when {
                        since == null ->
                            json.decodeFromString(
                                """{"events":[${chatEventWire()},${chatEventWire(id = "77777777-7777-4777-8777-777777777777", seq = 23, thread = CHAT_IN_PROJECT, title = "Project chat")}],"hasMore":false}""",
                            )
                        deletedEventId != null && since < 24L ->
                            json.decodeFromString(
                                """{"events":[${chatEventWire(id = checkNotNull(deletedEventId), seq = 24, thread = CHAT_IN_PROJECT, kind = "deleted", title = "Project chat")}],"hasMore":false}""",
                            )
                        else -> ChatEvents(emptyList(), false)
                    }

                override suspend fun indicators() =
                    Indicators(
                        threads = mapOf(CHAT_PERSONAL to IndicatorsThreadsValue.ACTIVE),
                        unreadAt = emptyMap(),
                    )

                override suspend fun deleteThread(threadId: String, eventId: String) {
                    deletedEventId = eventId
                }

                override suspend fun historySnapshot(threadId: String) =
                    throw httpError(404, "CHAT_EVENT_SNAPSHOT_NOT_FOUND", message = "Not archived")

                override suspend fun historyRows(threadId: String, cursor: HistoryCursor) =
                    HistoryPage(emptyList(), HistoryCursor(null, 0L), false)

                override suspend fun threadDetail(threadId: String) =
                    ThreadDetail(lastReadAt = null)

                override suspend fun markRead(threadId: String, throughEventId: String?) =
                    ReadState(lastReadAt = CHAT_DATE)
            }
        val cache = ChatCacheStore(app, temporary.newFolder(), Dispatchers.Unconfined)
        val owners = ViewModelStore()
        try {
            try {
                val (chats, composer) =
                    compose.runOnUiThread {
                        val provider =
                            ViewModelProvider(
                                owners,
                                viewModelFactory {
                                    initializer {
                                        val lease = owners.openChatCache(cache, identity)
                                        ChatListModel(
                                            chatService,
                                            historyService = chatService,
                                            cache = lease,
                                            projectCache = lease,
                                            historyCache = lease,
                                            identity,
                                            { true },
                                            { throw it },
                                            dispatcher = Dispatchers.Unconfined,
                                        )
                                    }
                                    initializer {
                                        ChatComposerModel(
                                            TestChatComposerService(),
                                            app.composerJournal,
                                            identity,
                                            { true },
                                            {},
                                            {},
                                        )
                                    }
                                },
                            )
                        val list =
                            provider[ChatListModel::class.java].apply {
                                activityForegroundChanged(true)
                            }
                        list to provider[ChatComposerModel::class.java]
                    }
                val computers = buildModel(StubDirectoryService())
                val pendingAppEntry = mutableStateOf<WorkspaceAppEntry?>(null)
                compose.setOkouContent {
                    OkouApp(
                        models =
                            OkouAppModels(
                                chats = chats,
                                composer = composer,
                                computers = computers,
                            ),
                        host = OkouAppHost(settingsContent = { _, _, _, _, _, _ -> }),
                        config =
                            OkouAppConfig(
                                sessionStage = SessionStage.Ready,
                                actionOrgId = identity.workspaceId,
                                actionUserId = identity.userId,
                                pendingAppEntry = pendingAppEntry.value,
                            ),
                    )
                }
                compose.waitUntil(timeoutMillis = 5_000) {
                    chats.uiState.value.threads.isNotEmpty() &&
                        chats.uiState.value.indicators != null
                }
                compose.waitForIdle()
                block(chats) { entry -> compose.runOnIdle { pendingAppEntry.value = entry } }
            } finally {
                compose.runOnUiThread { owners.clear() }
            }
        } finally {
            runBlocking { cache.close() }
        }
    }

    @Test
    fun activeCloudChatOpenAndBackRestoresFocusViaOkouAppAndUnrelatedEntryClearsReturnKey() =
        withComputersApp("session-computers-modals", "org-computers-modals") { _, setPendingEntry ->
            // Open Search -> Computers -> active cloud chat -> Back restores focus to row.
            tag("workspace_search_entry").performClick()
            compose.waitForIdle()
            tag("search_type_Computers").performScrollTo().performClick()
            compose.waitUntil(timeoutMillis = 5_000) {
                compose
                    .onAllNodesWithTag(activeCloudChatRowKey(CHAT_PERSONAL))
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            tag(activeCloudChatRowKey(CHAT_PERSONAL)).performClick()
            compose.waitForIdle()
            desc("Back").performClick()
            compose.waitForIdle()
            tag(activeCloudChatRowKey(CHAT_PERSONAL)).assertIsDisplayed().assertIsFocused()
            // Opening the active cloud chat then navigating to an unrelated new chat
            // clears the Computers return chat key instead of replaying stale focus later.
            tag(activeCloudChatRowKey(CHAT_PERSONAL)).performClick()
            compose.waitForIdle()
            val inbox = AppEntryInbox()
            val request = AppEntryRequest(action = AppEntryAction.NewChat)
            inbox.submit(request)
            setPendingEntry(WorkspaceAppEntry(request, inbox))
            compose.waitForIdle()
            setPendingEntry(null)
            desc("Back").performClick()
            compose.waitForIdle()
            tag("workspace_search_entry").assertIsDisplayed().performClick()
            compose.waitForIdle()
            tag("search_type_Computers").performScrollTo().performClick()
            compose.waitForIdle()
            tag(activeCloudChatRowKey(CHAT_PERSONAL)).assertIsDisplayed().assertIsNotFocused()
        }

    @Test
    @Config(qualifiers = "en-rUS-w900dp-h900dp")
    fun wideOpenComputersSearchDoesNotStealFocusWhenUnrelatedChatIsDeleted() =
        withComputersApp("session-computers-wide", "org-computers-wide") { chats, _ ->
            // Open an unrelated regular chat on the right pane, then open Search -> Computers
            // on the left pane.
            text("Project chat").performClick()
            compose.waitForIdle()
            tag("workspace_search_entry").performClick()
            compose.waitForIdle()
            tag("search_type_Computers").performScrollTo().performClick()
            compose.waitUntil(timeoutMillis = 5_000) {
                compose
                    .onAllNodesWithTag(computerRowKey("dev-owned"))
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            compose.waitForIdle()
            // Deleting the unrelated right-pane chat triggers returnToList() while Search is
            // already Open on Computers; it must not hijack focus onto Computers rows.
            compose.runOnIdle { chats.performRowAction(CHAT_IN_PROJECT, ChatRowAction.Delete) }
            compose.waitUntil(timeoutMillis = 5_000) {
                chats.uiState.value.threads.none { it.id == CHAT_IN_PROJECT }
            }
            compose.waitForIdle()
            tag(activeCloudChatRowKey(CHAT_PERSONAL)).assertIsDisplayed().assertIsNotFocused()
            tag(computerRowKey("dev-owned")).assertIsNotFocused()
        }
}
