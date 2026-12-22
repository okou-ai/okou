package ai.okou.android

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.ChatEvents
import ai.okou.android.api.generated.Indicators
import ai.okou.android.api.generated.IndicatorsThreadsValue
import ai.okou.android.api.generated.ReadState
import ai.okou.android.api.generated.ThreadDetail
import ai.okou.android.auth.SessionStage
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.ChatCacheStore
import ai.okou.android.chat.ChatComposerModel
import ai.okou.android.chat.ChatListModel
import ai.okou.android.chat.ChatRowAction
import ai.okou.android.chat.HistoryCursor
import ai.okou.android.chat.HistoryPage
import ai.okou.android.chat.RemoteDeviceAccessTarget
import ai.okou.android.chat.RemoteDevicePolicyAction
import ai.okou.android.chat.RemoteDevicePolicyService
import ai.okou.android.chat.RemoteDeviceResourcePolicy
import ai.okou.android.chat.RemoteDeviceServicePolicy
import ai.okou.android.chat.WorkspaceSearchType
import ai.okou.android.chat.assertTextColor
import ai.okou.android.chat.openChatCache
import ai.okou.android.entry.AppEntryAction
import ai.okou.android.entry.AppEntryInbox
import ai.okou.android.entry.AppEntryRequest
import ai.okou.android.entry.WorkspaceAppEntry
import ai.okou.android.remotedevices.ActiveCloudChat
import ai.okou.android.remotedevices.CloudComputersUsage
import ai.okou.android.remotedevices.ComputersCatalogBody
import ai.okou.android.remotedevices.RemoteDeviceConnectionInfo
import ai.okou.android.remotedevices.RemoteDeviceDirectoryModel
import ai.okou.android.remotedevices.RemoteDeviceDirectoryService
import ai.okou.android.remotedevices.RemoteDeviceDirectoryUiState
import ai.okou.android.remotedevices.RemoteDeviceHostLiveState
import ai.okou.android.remotedevices.RemoteDeviceHostPresence
import ai.okou.android.remotedevices.RemoteDeviceItem
import ai.okou.android.remotedevices.RemoteDevicePolicyChoice
import ai.okou.android.remotedevices.RemoteDeviceReleasesInfo
import ai.okou.android.remotedevices.RemoteDeviceSharingAudience
import ai.okou.android.remotedevices.RemoteDeviceSoftwareInfo
import ai.okou.android.remotedevices.RemoteDeviceSoftwareProduct
import ai.okou.android.remotedevices.WorkspaceMemberSummary
import ai.okou.android.remotedevices.activeCloudChatRowKey
import ai.okou.android.remotedevices.computerRowKey
import ai.okou.android.state.ComputersDirectoryScope
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.Density
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlin.time.TestTimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h900dp", application = TestOkouApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WorkspaceComputersModalsScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()

    private class FakeDirectoryService(
        private val devices: List<RemoteDeviceItem> = listOf(ownedDevice()),
        private val presence: RemoteDeviceHostLiveState = RemoteDeviceHostLiveState.Online,
        private val listHandler: (suspend () -> List<RemoteDeviceItem>)? = null,
        private val orgMembersHandler: (suspend () -> List<WorkspaceMemberSummary>)? = null,
        private val setSharingHandler: (suspend (String, RemoteDeviceSharingAudience) -> Unit)? =
            null,
        private val renameHandler: (suspend (String, String) -> String)? = null,
        private val deleteHandler: (suspend (String) -> Unit)? = null,
    ) : RemoteDeviceDirectoryService {
        override suspend fun listDevices(): List<RemoteDeviceItem> =
            listHandler?.invoke() ?: devices

        override suspend fun releases(): RemoteDeviceReleasesInfo =
            RemoteDeviceReleasesInfo(desktop = "2.0.0")

        override suspend fun hostPresence(hostId: String): RemoteDeviceHostPresence =
            RemoteDeviceHostPresence(presence, "2026-12-18T12:00:00Z")

        override suspend fun orgMembers(): List<WorkspaceMemberSummary> =
            orgMembersHandler?.invoke()
                ?: listOf(
                    WorkspaceMemberSummary("user-2", "alice@okou.ai", "Alice", null, "", false),
                )

        override suspend fun cloudComputersUsage(): CloudComputersUsage =
            CloudComputersUsage(limit = 4, active = 1, available = 3)

        override suspend fun setServiceAccess(
            deviceId: String,
            target: RemoteDeviceAccessTarget,
            choice: RemoteDevicePolicyChoice,
        ) = Unit

        override suspend fun setSharing(
            deviceId: String,
            audience: RemoteDeviceSharingAudience,
        ) {
            setSharingHandler?.invoke(deviceId, audience)
        }

        override suspend fun renameDevice(deviceId: String, displayName: String): String =
            renameHandler?.invoke(deviceId, displayName) ?: displayName

        override suspend fun deleteDevice(deviceId: String) {
            deleteHandler?.invoke(deviceId)
        }

        override suspend fun updateDevice(deviceId: String, currentVersion: String) = Unit
    }

    private fun buildModel(service: RemoteDeviceDirectoryService) =
        RemoteDeviceDirectoryModel(
            service = service,
            authorized = { true },
            // Compose drives the feedback delay. Host execution time must not consume it.
            snapshotClock = TestTimeSource(),
            onSessionFailure = {},
        )

    private fun openSetup(
        service: FakeDirectoryService,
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
        compose.onNodeWithTag("computers-directory").performScrollToNode(hasText(action))
        compose.onNodeWithText(action).performClick()
    }

    @Test
    fun recreatingTheActivityKeepsTheLinuxSelectionAndTheOriginalConnectionBaseline() {
        var devices = emptyList<RemoteDeviceItem>()
        val model = buildModel(FakeDirectoryService(listHandler = { devices }))
        fun attach() =
            compose.activityRule.scenario.onActivity { activity ->
                activity.setContent {
                    OkouTheme(false) {
                        WorkspaceHubStandalone(
                            initialType = WorkspaceSearchType.Computers,
                            computers = model,
                            currentUserId = "user-1",
                        )
                    }
                }
            }
        attach()
        compose
            .onNodeWithTag("computers-directory")
            .performScrollToNode(hasText("Connect a computer"))
        compose.onNodeWithText("Connect a computer").performClick()
        compose.onNodeWithText("Linux").performClick()
        compose.runOnIdle { devices = listOf(ownedDevice()) }
        compose.activityRule.scenario.recreate()
        attach()
        compose.onNodeWithText("Linux").assertIsSelected()
        compose.onNodeWithText("Check connection").performClick()
        compose.onNodeWithTag("computer-setup-result-dev-owned").assertExists()
    }

    @Test
    fun offlineComputerCanSeedAChatButCannotStartLiveMonitoring() {
        val device = ownedDevice().copy(supportsResources = true, supportsTunnelV3 = true)
        val model =
            buildModel(FakeDirectoryService(listOf(device), RemoteDeviceHostLiveState.Offline))
        var selected: Pair<String, String>? = null
        compose.setContent {
            OkouTheme(false) {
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
        }
        compose.onNodeWithText("System usage").assertIsNotEnabled()
        compose.onNodeWithText("New chat").performScrollTo().performClick()
        compose.onNodeWithText("Couldn’t open a new chat. Try again.").assertExists()
        compose.runOnIdle {
            org.junit.Assert.assertEquals(device.id to device.displayName, selected)
        }
    }

    @Test
    fun firstRegistrationFillingTheLimitOpensOfflineMacHelpAndReturnsToItsRow() {
        var devices = emptyList<RemoteDeviceItem>()
        openSetup(
            FakeDirectoryService(
                listHandler = { devices },
                presence = RemoteDeviceHostLiveState.Offline,
            ),
            "Connect a computer",
        )
        compose.onNodeWithText("Mac").assertIsSelected()
        compose.onNodeWithText("Copy Mac download link").assertIsDisplayed()
        compose.onNodeWithText("Mac permissions").assertIsDisplayed()
        compose.runOnIdle { devices = listOf(ownedDevice()) }
        compose.onNodeWithText("Check connection").performClick()
        compose
            .onNodeWithTag("computer-setup-result-dev-owned")
            .assertTextContains("Offline", substring = true)
            .performClick()
        compose.onNodeWithTag("computer-setup").assertDoesNotExist()
        compose.onNodeWithTag("computer-detail").assertIsDisplayed()
        compose
            .onNodeWithText("Screen Recording and Accessibility", substring = true)
            .assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithTag(computerRowKey("dev-owned")).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h700dp")
    fun linuxSetupOnNarrowScreenKeepsCommandsAndSeparatesFailedAndEmptyChecks() {
        val shared = ownedDevice().copy(sharedWithMe = true)
        var failed = false
        openSetup(
            FakeDirectoryService(
                listHandler = {
                    if (failed) throw ApiFailure.Http(400, null, "Failed", null)
                    listOf(shared)
                },
            ),
            "Connect",
            largeText = true,
        )
        compose.onNodeWithText("Linux").performClick()
        compose
            .onNodeWithText("curl -fsSL https://node.okou.ai | sh")
            .performScrollTo()
            .assertIsDisplayed()
        compose.onNodeWithText("~/.local/bin/okou-node run").performScrollTo().assertIsDisplayed()
        compose.runOnIdle { failed = true }
        compose.onNodeWithText("Check connection").performClick()
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = true)
        compose
            .onNodeWithText("Couldn’t check the connection. Try again.")
            .assertIsDisplayed()
            .assertTextColor(colors.onSurfaceVariant)
        compose.onNodeWithText("Linux").assertIsSelected()
        compose.runOnIdle { failed = false }
        compose.onNodeWithText("Check connection").performClick()
        compose.onNodeWithText("No new computer found.", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Couldn’t check the connection. Try again.").assertDoesNotExist()
        compose
            .onNodeWithText("~/.local/bin/okou-node install")
            .performScrollTo()
            .assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun fullWorkspaceExplainsTheLimitAndRestoresKeyboardFocusToConnect() =
        compose.withKeyboardInput {
            openSetup(FakeDirectoryService(), "Connect")
            compose
                .onNodeWithText("You’ve reached the computer limit", substring = true)
                .assertIsDisplayed()
            compose.onNodeWithText("Check connection").assertDoesNotExist()
            compose.onNodeWithText("Close").performClick()
            compose.onNodeWithText("Connect").assertIsFocused()
        }

    private fun attachDetail(model: RemoteDeviceDirectoryModel) {
        compose.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                OkouTheme(false) {
                    WorkspaceHubStandalone(
                        initialType = WorkspaceSearchType.Computers,
                        computers = model,
                        initialComputerId = "dev-owned",
                        currentUserId = "user-1",
                    )
                }
            }
        }
    }

    @Test
    fun recreatingDuringRenameKeepsTheDraftAndReceivesThePendingSaveFailure() {
        val reply = CompletableDeferred<String>()
        val writes = mutableListOf<String>()
        val model =
            buildModel(
                FakeDirectoryService(
                    renameHandler = { _, name ->
                        writes += name
                        reply.await()
                    },
                ),
            )
        attachDetail(model)
        compose.onNodeWithTag("computer-rename-row").performScrollTo().performClick()
        val input = compose.onNodeWithTag("computer-rename-input")
        input.performTextReplacement("New Mac")
        input.performImeAction()
        compose.onNodeWithText("Saving…").assertIsNotEnabled()
        input.performTextReplacement("Newer Mac")
        compose.activityRule.scenario.recreate()
        attachDetail(model)
        input.assertTextContains("Newer Mac")
        reply.completeExceptionally(ApiFailure.Http(500, null, "failure", null))
        compose.onNodeWithText("Couldn’t save. Your changes are kept.").assertIsDisplayed()
        input.assertTextContains("Newer Mac")
        assertEquals(listOf("New Mac"), writes)
    }

    @Test
    fun recreatingSharingRetainsSelectedMembersAndClosesOnTheOriginalSaveReceipt() {
        val reply = CompletableDeferred<Unit>()
        val writes = mutableListOf<RemoteDeviceSharingAudience>()
        val model =
            buildModel(
                FakeDirectoryService(
                    setSharingHandler = { _, audience ->
                        writes += audience
                        reply.await()
                    },
                ),
            )
        attachDetail(model)
        compose.onNodeWithTag("computer-sharing-row").performScrollTo().performClick()
        compose.onNodeWithText("Specific members").performClick()
        compose.onNodeWithText("Alice").performClick()
        compose.activityRule.scenario.recreate()
        attachDetail(model)
        compose.onNodeWithText("Alice").assertIsOn()
        compose.onNodeWithText("Save").performClick()
        compose.onNodeWithText("Saving…").assertIsNotEnabled()
        compose.activityRule.scenario.recreate()
        attachDetail(model)
        compose.onNodeWithText("Saving…").assertIsNotEnabled()
        reply.complete(Unit)
        compose.onNodeWithTag("computer-sharing-sheet").assertDoesNotExist()
        assertEquals(listOf(RemoteDeviceSharingAudience.Members(listOf("user-2"))), writes)
    }

    @Test
    fun renameSheetShowsInlineErrorClearsOnEditPreservesInFlightEditsAndRestoresFocus() =
        compose.withKeyboardInput {
            var failFirst = true
            val secondRenameGate = CompletableDeferred<String>()
            var attempts = 0
            val model =
                buildModel(
                    FakeDirectoryService(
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

            compose.onNodeWithTag("computer-rename-row").performScrollTo().performClick()
            compose.waitForIdle()
            compose.onNodeWithTag("computer-rename-input").performTextClearance()
            compose.onNodeWithTag("computer-rename-input").performTextInput("Studio Pro")
            compose.onNodeWithText("Save").performClick()
            compose.waitForIdle()

            // Failure keeps the sheet open with inline supporting text, cleared on next edit.
            compose.onNodeWithTag("computer-rename-sheet").assertIsDisplayed()
            compose.onNodeWithText("Couldn’t save. Your changes are kept.").assertIsDisplayed()

            compose.onNodeWithTag("computer-rename-input").performTextInput(" 2")
            compose.waitForIdle()
            compose.onNodeWithText("Couldn’t save. Your changes are kept.").assertDoesNotExist()

            // Start a second save, edit the field while it is in flight, and verify the sheet stays
            // open with the newer edit preserved when the save succeeds.
            compose.onNodeWithText("Save").performClick()
            compose.waitForIdle()
            compose.onNodeWithTag("computer-rename-input").performTextInput(" Draft")
            compose.waitForIdle()
            secondRenameGate.complete("Studio Pro 2")
            compose.waitForIdle()

            compose.onNodeWithTag("computer-rename-sheet").assertIsDisplayed()
            compose.onNodeWithTag("computer-rename-input").assertTextContains("Studio Pro 2 Draft")

            // Saving the final edit closes the sheet and restores focus to Rename.
            compose.onNodeWithText("Save").performClick()
            compose.waitForIdle()
            compose.onNodeWithTag("computer-rename-sheet").assertDoesNotExist()
            compose.onNodeWithTag("computer-rename-row").assertIsFocused()
        }

    @Test
    fun sharingSheetUsesDelayedSkeletonShowsInlineErrorAndRestoresFocus() =
        compose.withKeyboardInput {
            val membersGate = CompletableDeferred<List<WorkspaceMemberSummary>>()
            var failSave = true
            val model =
                buildModel(
                    FakeDirectoryService(
                        orgMembersHandler = { membersGate.await() },
                        setSharingHandler = { _, _ ->
                            if (failSave) {
                                failSave = false
                                throw ApiFailure.Http(503, "REVOCATION_PENDING", "pending", null)
                            }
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

            compose.onNodeWithTag("computer-sharing-row").performScrollTo()
            compose.mainClock.autoAdvance = false
            compose.onNodeWithTag("computer-sharing-row").performClick()
            compose.mainClock.advanceTimeByFrame()
            compose.onNodeWithText("Specific members").performClick()
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeBy(150)

            // Before 250ms, no loading skeleton or spinner flashes.
            val skeleton = compose.onNodeWithTag("computer-sharing-members-skeleton")
            skeleton.assertDoesNotExist()
            compose.mainClock.advanceTimeBy(150)
            compose.mainClock.autoAdvance = true
            skeleton.assertIsDisplayed()

            membersGate.complete(
                listOf(WorkspaceMemberSummary("user-2", "alice@okou.ai", "Alice", null, "", false)),
            )
            compose.waitForIdle()
            compose.onNodeWithText("Alice").assertIsDisplayed().performClick()
            compose.onNodeWithText("Save").performClick()
            compose.waitForIdle()

            // Save failure stays inline inside the sheet footer and clears when editing or
            // retrying.
            compose.onNodeWithTag("computer-sharing-sheet").assertIsDisplayed()
            compose
                .onNodeWithText("Still closing previous access. Try again shortly.")
                .assertIsDisplayed()

            compose.onNodeWithText("Whole organization").performClick()
            compose.waitForIdle()
            compose
                .onNodeWithText("Still closing previous access. Try again shortly.")
                .assertDoesNotExist()

            compose.onNodeWithText("Save").performClick()
            compose.waitForIdle()
            compose.onNodeWithTag("computer-sharing-sheet").assertDoesNotExist()
            compose.onNodeWithTag("computer-sharing-row").assertIsFocused()
        }

    @Test
    fun deleteDialogStaysOpenWithInlineStatusOnFailureAndRestoresFocusOnCancel() =
        compose.withKeyboardInput {
            val model =
                buildModel(
                    FakeDirectoryService(
                        deleteHandler = {
                            throw ApiFailure.Http(409, "REVOCATION_PENDING", "pending", null)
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

            compose.onNodeWithTag("computer-delete-row").performScrollTo().performClick()
            compose.waitForIdle()
            compose.onNode(hasText("Delete") and hasAnyAncestor(isDialog())).performClick()
            compose.waitForIdle()

            compose
                .onNode(hasText("Delete computer?") and hasAnyAncestor(isDialog()))
                .assertIsDisplayed()
            compose
                .onNode(
                    hasText("Still closing previous access. Try again shortly.") and
                        hasAnyAncestor(isDialog()),
                )
                .assertIsDisplayed()

            compose.onNode(hasText("Cancel") and hasAnyAncestor(isDialog())).performClick()
            compose.waitForIdle()
            compose
                .onNode(hasText("Delete computer?") and hasAnyAncestor(isDialog()))
                .assertDoesNotExist()
            compose.onNodeWithTag("computer-delete-row").assertIsFocused()
        }

    @Test
    fun unavailableDirectoryShowsPunctuatedNotice() {
        val model =
            buildModel(
                FakeDirectoryService(
                    listHandler = { throw ApiFailure.Http(403, "FORBIDDEN", "denied", null) },
                ),
            )
        compose.setContent {
            OkouTheme(false) {
                WorkspaceHubStandalone(
                    initialType = WorkspaceSearchType.Computers,
                    computers = model,
                    currentUserId = "user-1",
                )
            }
        }
        compose.waitForIdle()

        compose.onNodeWithText("Couldn’t load computers.").assertIsDisplayed()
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
            compose.setContent {
                OkouTheme(false) {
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
            }
            compose.waitForIdle()

            // Return from chat-1 while a directory refresh is still in flight: focus restores to
            // chat-1.
            compose.runOnIdle {
                returnFocus.returningFrom(
                    activeCloudChatRowKey("chat-1"),
                    InputMode.Keyboard,
                    keyboardOnly = false,
                    previousIndex = 2,
                    rowOffset = 0,
                )
            }
            compose.waitForIdle()
            compose.onNodeWithTag(activeCloudChatRowKey("chat-1")).assertIsFocused()

            // chat-1 stops running while the refresh finishes: focus transfers to chat-2 instead
            // of getting dropped by a stale activeChats capture on disposal.
            compose.runOnIdle {
                activeChats.value = listOf(ActiveCloudChat("chat-2", "Run benchmarks"))
                directoryState.value = directoryState.value.copy(directoryRefreshing = false)
            }
            compose.waitForIdle()
            compose.onNodeWithTag(activeCloudChatRowKey("chat-2")).assertIsFocused()
        }

    @Test
    fun activeCloudChatOpenAndBackRestoresFocusViaOkouAppAndUnrelatedEntryClearsReturnKey() =
        compose.withKeyboardInput {
            val app = compose.activity.application as TestOkouApplication
            val identity =
                WorkspaceIdentity(
                    "https://api.okou.ai",
                    "user-1",
                    "session-computers-modals",
                    "org-computers-modals",
                )
            val json = Json { ignoreUnknownKeys = true }
            val chatService =
                object : TestChatService() {
                    override suspend fun chatEvents(since: Long?): ChatEvents =
                        if (since == null) {
                            json.decodeFromString(
                                """{"events":[${chatEventWire()},${chatEventWire(id = "77777777-7777-4777-8777-777777777777", seq = 23, thread = CHAT_IN_PROJECT, title = "Project chat")}],"hasMore":false}""",
                            )
                        } else {
                            ChatEvents(emptyList(), false)
                        }

                    override suspend fun indicators() =
                        Indicators(
                            threads = mapOf(CHAT_PERSONAL to IndicatorsThreadsValue.ACTIVE),
                            unreadAt = emptyMap(),
                        )

                    override suspend fun historySnapshot(threadId: String) =
                        throw ApiFailure.Http(
                            404,
                            "CHAT_EVENT_SNAPSHOT_NOT_FOUND",
                            "Not archived",
                            null,
                        )

                    override suspend fun historyRows(
                        threadId: String,
                        cursor: HistoryCursor,
                    ) = HistoryPage(emptyList(), HistoryCursor(null, 0L), false)

                    override suspend fun threadDetail(threadId: String) =
                        ThreadDetail(lastReadAt = null)

                    override suspend fun markRead(
                        threadId: String,
                        throughEventId: String?,
                    ) = ReadState(lastReadAt = CHAT_DATE)
                }
            val cache = ChatCacheStore(app, temporary.newFolder(), Dispatchers.Unconfined)
            val owners = ViewModelStore()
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
                                            warmingService = chatService,
                                            cache = lease,
                                            projectCache = lease,
                                            historyCache = lease,
                                            warmingCache = lease,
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
                val computers = buildModel(FakeDirectoryService())
                val pendingAppEntry = mutableStateOf<WorkspaceAppEntry?>(null)
                compose.setContent {
                    OkouTheme(false) {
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
                }
                compose.waitUntil(timeoutMillis = 5_000) {
                    chats.uiState.value.threads.isNotEmpty() &&
                        chats.uiState.value.indicators != null
                }
                compose.waitForIdle()

                // Open Search -> Computers -> active cloud chat -> Back restores focus to row.
                compose.onNodeWithTag("workspace_search_entry").performClick()
                compose.waitForIdle()
                compose.onNodeWithTag("search_directory_Computers").performClick()
                compose.waitUntil(timeoutMillis = 5_000) {
                    compose
                        .onAllNodesWithTag(activeCloudChatRowKey(CHAT_PERSONAL))
                        .fetchSemanticsNodes()
                        .isNotEmpty()
                }
                compose.onNodeWithTag(activeCloudChatRowKey(CHAT_PERSONAL)).performClick()
                compose.waitForIdle()
                compose.onNodeWithContentDescription("Back").performClick()
                compose.waitForIdle()
                compose
                    .onNodeWithTag(activeCloudChatRowKey(CHAT_PERSONAL))
                    .assertIsDisplayed()
                    .assertIsFocused()

                // Opening the active cloud chat then navigating to an unrelated new chat
                // clears the Computers return chat key instead of replaying stale focus later.
                compose.onNodeWithTag(activeCloudChatRowKey(CHAT_PERSONAL)).performClick()
                compose.waitForIdle()
                val inbox = AppEntryInbox()
                val request = AppEntryRequest(action = AppEntryAction.NewChat)
                inbox.submit(request)
                compose.runOnIdle { pendingAppEntry.value = WorkspaceAppEntry(request, inbox) }
                compose.waitForIdle()
                compose.runOnIdle { pendingAppEntry.value = null }
                compose.onNodeWithContentDescription("Back").performClick()
                compose.waitForIdle()
                compose.onNodeWithTag("workspace_search_entry").assertIsDisplayed().performClick()
                compose.waitForIdle()
                compose.onNodeWithTag("search_directory_Computers").performClick()
                compose.waitForIdle()
                compose
                    .onNodeWithTag(activeCloudChatRowKey(CHAT_PERSONAL))
                    .assertIsDisplayed()
                    .assertIsNotFocused()
            } finally {
                compose.runOnUiThread { owners.clear() }
            }
        }

    @Test
    @Config(qualifiers = "en-rUS-w900dp-h900dp")
    fun wideOpenComputersSearchDoesNotStealFocusWhenUnrelatedChatIsDeleted() =
        compose.withKeyboardInput {
            val app = compose.activity.application as TestOkouApplication
            val identity =
                WorkspaceIdentity(
                    "https://api.okou.ai",
                    "user-1",
                    "session-computers-wide",
                    "org-computers-wide",
                )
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
                        throw ApiFailure.Http(
                            404,
                            "CHAT_EVENT_SNAPSHOT_NOT_FOUND",
                            "Not archived",
                            null,
                        )

                    override suspend fun historyRows(
                        threadId: String,
                        cursor: HistoryCursor,
                    ) = HistoryPage(emptyList(), HistoryCursor(null, 0L), false)

                    override suspend fun threadDetail(threadId: String) =
                        ThreadDetail(lastReadAt = null)

                    override suspend fun markRead(
                        threadId: String,
                        throughEventId: String?,
                    ) = ReadState(lastReadAt = CHAT_DATE)
                }
            val cache = ChatCacheStore(app, temporary.newFolder(), Dispatchers.Unconfined)
            val owners = ViewModelStore()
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
                                            warmingService = chatService,
                                            cache = lease,
                                            projectCache = lease,
                                            historyCache = lease,
                                            warmingCache = lease,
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
                val computers = buildModel(FakeDirectoryService())
                compose.setContent {
                    OkouTheme(false) {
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
                                ),
                        )
                    }
                }
                compose.waitUntil(timeoutMillis = 5_000) {
                    chats.uiState.value.threads.isNotEmpty() &&
                        chats.uiState.value.indicators != null
                }
                compose.waitForIdle()

                // Open an unrelated regular chat on the right pane, then open Search -> Computers
                // on the left pane.
                compose.onNodeWithText("Project chat").performClick()
                compose.waitForIdle()
                compose.onNodeWithTag("workspace_search_entry").performClick()
                compose.waitForIdle()
                compose.onNodeWithTag("search_directory_Computers").performClick()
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
                compose
                    .onNodeWithTag(activeCloudChatRowKey(CHAT_PERSONAL))
                    .assertIsDisplayed()
                    .assertIsNotFocused()
                compose.onNodeWithTag(computerRowKey("dev-owned")).assertIsNotFocused()
            } finally {
                compose.runOnUiThread { owners.clear() }
            }
        }

    companion object {
        private fun ownedDevice() =
            RemoteDeviceItem(
                id = "dev-owned",
                displayName = "Mac Studio",
                accessAllowed = true,
                connections =
                    listOf(
                        RemoteDeviceConnectionInfo(
                            "host-1",
                            "Mac Studio Desktop",
                            "2026-12-18T11:30:00Z",
                        ),
                    ),
                accessDurations = listOf("1h", "24h", "always"),
                sharing = RemoteDeviceSharingAudience.Private,
                sharedWithMe = false,
                services =
                    listOf(
                        RemoteDeviceServicePolicy(
                            RemoteDevicePolicyService.EXEC,
                            RemoteDevicePolicyAction.ASK,
                        ),
                        RemoteDeviceServicePolicy(
                            RemoteDevicePolicyService.FORWARD,
                            RemoteDevicePolicyAction.ALLOW,
                        ),
                    ),
                resourcePolicy = RemoteDeviceResourcePolicy(RemoteDevicePolicyAction.ASK),
                software =
                    RemoteDeviceSoftwareInfo(
                        product = RemoteDeviceSoftwareProduct.DESKTOP,
                        version = "1.5.0",
                        supportsRemoteUpdate = true,
                    ),
            )
    }
}
