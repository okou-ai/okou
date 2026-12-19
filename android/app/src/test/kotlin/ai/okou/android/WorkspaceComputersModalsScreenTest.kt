package ai.okou.android

import ai.okou.android.api.ApiFailure
import ai.okou.android.chat.RemoteDeviceAccessTarget
import ai.okou.android.chat.RemoteDevicePolicyAction
import ai.okou.android.chat.RemoteDevicePolicyService
import ai.okou.android.chat.RemoteDeviceResourcePolicy
import ai.okou.android.chat.RemoteDeviceServicePolicy
import ai.okou.android.chat.WorkspaceSearchType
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
import ai.okou.android.state.ComputersDirectoryScope
import androidx.activity.ComponentActivity
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h900dp", application = TestOkouApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WorkspaceComputersModalsScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private class FakeDirectoryService(
        private val devices: List<RemoteDeviceItem> = listOf(ownedDevice()),
        private val listHandler: (suspend () -> List<RemoteDeviceItem>)? = null,
        private val orgMembersHandler: (suspend () -> List<WorkspaceMemberSummary>)? = null,
        private val setSharingHandler:
            (suspend (String, RemoteDeviceSharingAudience, Boolean) -> Unit)? =
            null,
        private val renameHandler: (suspend (String, String) -> String)? = null,
        private val deleteHandler: (suspend (String) -> Unit)? = null,
    ) : RemoteDeviceDirectoryService {
        override suspend fun listDevices(): List<RemoteDeviceItem> =
            listHandler?.invoke() ?: devices

        override suspend fun releases(): RemoteDeviceReleasesInfo =
            RemoteDeviceReleasesInfo(desktop = "2.0.0")

        override suspend fun hostPresence(hostId: String): RemoteDeviceHostPresence =
            RemoteDeviceHostPresence(RemoteDeviceHostLiveState.Online, "2026-12-18T12:00:00Z")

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
            requireReverification: Boolean,
        ) {
            setSharingHandler?.invoke(deviceId, audience, requireReverification)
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
            realtimeInvalidations = emptyFlow(),
            onSessionFailure = {},
        )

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
                        setSharingHandler = { _, _, _ ->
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
            compose.onNodeWithTag("computer-sharing-members-skeleton").assertDoesNotExist()
            compose.mainClock.autoAdvance = true
            compose.waitForIdle()
            compose.onNodeWithTag("computer-sharing-members-skeleton").assertIsDisplayed()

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
                        waitingForWorkspace = false,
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
