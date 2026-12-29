package ai.okou.android

import ai.okou.android.api.generated.*
import ai.okou.android.api.httpError
import ai.okou.android.chat.*
import ai.okou.android.remotedevices.*
import ai.okou.android.remotedevices.RemoteDeviceConnectionInfo as ConnectionInfo
import ai.okou.android.remotedevices.RemoteDeviceRealtimeInvalidation as Invalidation
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class WorkspaceComputersScreenTest : WorkspaceComputersScreenFixture() {
    @Test
    fun theListStartsAtTheComputersWhenTheyArriveAfterTheCloudCard() {
        val directory = CompletableDeferred<List<RemoteDeviceItem>>()
        mountHub(buildModel(screenDirectoryService(listHandler = { directory.await() })))
        compose.waitForIdle()
        directory.complete(List(6) { ownedDevice().copy(id = "dev-$it", displayName = "Mac $it") })
        compose.expectAfterIdle { text("My computers").assertIsDisplayed() }
        tag(computerRowKey("dev-0")).assertIsDisplayed()
    }

    @Test
    fun scopeFilterHidesCloudCardAndShowsSharedEmptyRecovery() {
        mountHub(buildModel(screenDirectoryService(listOf(ownedDevice()))))
        compose.expectAfterIdle { tag("cloud-manage-limit").assertDoesNotExist() }
        text("Connect").assertExists()
        tag("computers_scope_filter").performClick()
        text("Shared with me").clickAndSettle()
        assertMissingThenDisplayed(tag("cloud-computers-section"), text("No shared computers"))
        assertMissing("Connect your first computer", "Connect a computer", "Connect")
        text("Show all computers").clickAndSettle()
        tag("cloud-computers-section").assertIsDisplayed()
    }

    @Test
    fun agentAccessIsGrantedOnlyAfterItsScopeIsConfirmed() {
        val service = screenDirectoryService(listOf(ownedDevice()))
        mountHub(buildModel(service), initialComputerId = "dev-owned")
        tag("computer-agent-access-row").scrollAndClick()
        text("Allow for 1 hour").clickAndSettle()
        assertDisplayedWithout("Allow agent access?", "Block access")
        assertTrue(service.accessCalls.isEmpty())
        // Another duration returns to the choices with nothing granted.
        text("Choose a different duration").performClick()
        text("Allow for 1 hour").assertIsNotFocused()
        text("Allow for 24 hours").performClick()
        assertTrue(service.accessCalls.isEmpty())
        tag("computer-access-confirm").clickAndSettle()
        assertTrue(service.accessCalls.single() is RemoteDevicePolicyChoice.Allow)
        tag("computer-access-sheet").assertDoesNotExist()
        // Taking access away asks nothing more.
        tag("computer-agent-access-row").scrollAndClick()
        text("Block access").clickAndSettle()
        assertEquals(RemoteDevicePolicyChoice.Deny, service.accessCalls.last())
        tag("computer-access-sheet").assertDoesNotExist()
    }

    @Test
    fun sharedComputerDetailStrictlyHidesOwnerManagementControls() {
        val model = buildModel(screenDirectoryService(listOf(sharedDevice())))
        mountHub(model, initialComputerId = "dev-shared")
        compose.expectAfterIdle { tag("computer-detail").assertIsDisplayed() }
        compose.onAllNodesWithText("Shared with me").onFirst().assertIsDisplayed()
        assertMissingThenDisplayed(text("Mac permissions"), tag("computer-agent-access-row"))
        text("Connection details").scrollAndAssertDisplayed()
        assertMissing(tag("computer-update-button"), tag("computer-sharing-row"))
        tag("computer-manage").assertDoesNotExist()
    }
}

@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class WorkspaceCloudQuotaScreenTest : WorkspaceComputersScreenFixture() {
    @Test
    fun adminWithoutLimitActionCanStillSeeTheFiniteCloudQuota() {
        val directoryService =
            screenDirectoryService(
                usage = CloudComputersUsage(limit = 4, active = 4, available = 0),
            )
        val model = buildModel(directoryService)
        mountHub(computers = model, isWorkspaceAdmin = true, onManageCloudLimit = null)
        compose.waitForIdle()
        assertDisplayed(tag("cloud-computers-section"), tag("cloud-busy-callout"))
        tag("cloud-manage-limit").assertDoesNotExist()
    }

    @Test
    fun startupRecoveryHidesCloudComputersSection() {
        mountHub(
            computers =
                buildModel(
                    screenDirectoryService(
                        listHandler = {
                            throw httpError(403, "FORBIDDEN", message = "Access denied")
                        },
                    ),
                ),
            isWorkspaceAdmin = true,
            startupRecovery = { Text("Workspace startup recovery") },
        )

        assertDisplayed("Workspace startup recovery")
        val computersSection = tag("cloud-computers-section")
        assertMissing(computersSection, tag("cloud-manage-limit"), text("Couldn’t load computers"))
    }
}

@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class WorkspaceComputerInteractionsTest : WorkspaceComputersScreenFixture() {
    private val sharingMembers =
        listOf(
            WorkspaceMemberSummary("user-1", "me@okou.ai", "You", null, "", true),
            WorkspaceMemberSummary("user-2", "alice@okou.ai", "Alice", null, "", false),
            WorkspaceMemberSummary("user-3", "bob@okou.ai", "Bob", null, "", false),
        )
    private var currentAudience: RemoteDeviceSharingAudience = RemoteDeviceSharingAudience.Private
    private val invalidations = MutableSharedFlow<Invalidation>(extraBufferCapacity = 4)

    private fun openSharing(
        members: List<WorkspaceMemberSummary> = sharingMembers,
        save: (suspend (String, RemoteDeviceSharingAudience) -> Unit)? = null,
    ): StubDirectoryService {
        val service =
            screenDirectoryService(
                listHandler = { listOf(ownedDevice().copy(sharing = currentAudience)) },
                members = members,
                setSharingHandler = save,
            )
        val model = buildModel(service, realtimeInvalidations = invalidations)
        mountHub(computers = model, initialComputerId = "dev-owned")
        tag("computer-sharing-row").scrollAndClick()
        return service
    }

    private fun sheetNode(label: String) = node(hasText(label) and inTag("computer-sharing-sheet"))

    private fun receiveAudience(audience: RemoteDeviceSharingAudience) = updateAndSettle {
        currentAudience = audience
        invalidations.tryEmit(Invalidation(remoteDevices = true))
    }

    @Test
    fun sharingSheetKeepsDifferentDraftAcrossRemoteReadbackAndSaveFailure() {
        var failFirst = true
        val service =
            openSharing(sharingMembers.take(2)) { _, audience ->
                if (failFirst) {
                    failFirst = false
                    throw httpError(500, message = "Failed")
                }
                currentAudience = audience
            }

        sheetNode("Workspace").clickAndExpect { sheetNode("Save").assertIsEnabled() }

        // A remote update to a different audience preserves the local Workspace draft.
        receiveAudience(RemoteDeviceSharingAudience.Members(listOf("user-2")))
        sheetNode("Workspace").assertIsSelected()
        sheetNode("Save").assertIsEnabled()

        // Save failure keeps the draft and inline error; retrying submits Workspace with reverify.
        sheetNode("Save").clickAndSettle()
        tag("computer-sharing-sheet").assertIsDisplayed()
        sheetNode("Couldn’t save sharing changes. Your changes are kept.").assertIsDisplayed()
        sheetNode("Workspace").assertIsSelected()
        sheetNode("Save").assertIsEnabled().clickAndSettle()

        tag("computer-sharing-sheet").assertDoesNotExist()
        assertEquals(2, service.reverifyCalls)
        val expected = List(2) { "dev-owned" to RemoteDeviceSharingAudience.Organization }
        assertEquals(expected, service.sharingCalls)
    }

    @Test
    fun cloudPartialFailureKeepsActiveChatsVisible() {
        val confirmedChat =
            testConfirmedChat(
                id = "chat-partial",
                title = "Running deploy",
                sortAt = "2026-12-18T12:00:00Z",
                createdAt = "2026-12-18T11:00:00Z",
            )
        val chatsState = activeChatsState(confirmedChat)
        val model =
            buildModel(
                screenDirectoryService(
                    devices = listOf(ownedDevice()),
                    usageHandler = { throw httpError(403, "FORBIDDEN", message = "denied") },
                ),
            )
        mountHub(computers = model, chatsState = chatsState, isWorkspaceAdmin = true)
        assertDisplayed(tag("cloud-load-failed"), text("My active chats"))
        tag("cloud-active-chat-chat-partial")
            .assertIsDisplayed()
            .assertTextContains("Running deploy")
        assertMissing(partialText("\uFFFD"))
        scrollDirectory(hasTestTag(computerRowKey("dev-owned")))
        tag(computerRowKey("dev-owned")).assertDisplayedAndClick()
        assertMissing(partialText("\uFFFD"))
    }

    @Test
    @KeyboardInput
    fun updateActionRequiresConfirmedOnlineAndUsesSharedDialogForUnavailableProbe() {
        val presenceGate = CompletableDeferred<RemoteDeviceHostPresence>()
        val model =
            buildModel(
                screenDirectoryService(
                    devices = listOf(ownedDevice()),
                    hostPresenceHandler = { presenceGate.await() },
                ),
            )
        mountHub(computers = model, initialComputerId = "dev-owned")
        // While host presence is Checking, remote Update stays disabled to avoid a false
        // offline notice.
        tag("computer-update-button").assertIsDisplayed().assertIsNotEnabled()
        // Unconfirmed presence (503) uses the single-action informational dialog with
        // non-question title instead of claiming the computer is online for remote update.
        presenceGate.completeExceptionally(httpError(503, message = "Unavailable"))
        tag("computer-update-button").assertEnabledAndClick()
        assertDisplayed(
            text("Update Mac Studio"),
            tag("computer-update-info-dialog"),
            text("This computer must be online to update remotely."),
        )
        assertMissing(text("Update Mac Studio?"), dialogText("Cancel"))
        dialogText("Close").clickAndExpect { tag("computer-update-button").assertIsFocused() }
    }

    @Test
    @KeyboardInput
    fun withdrawingTheReviewedDurationDisablesConfirmationAndReturnsFocusToAsk() {
        var device = ownedDevice()
        val service = screenDirectoryService(listHandler = { listOf(device) })
        mountHub(buildModel(service, invalidations), initialComputerId = device.id)
        tag("computer-agent-access-row").scrollAndClick()
        text("Allow for 24 hours").performClick()
        val confirm = tag("computer-access-confirm").assertIsEnabled()

        onIdle {
            device = device.copy(accessDurations = listOf("1h"))
            invalidations.tryEmit(Invalidation(remoteDevices = true))
        }
        confirm.assertIsNotEnabled()
        pressDialogBack()
        text("Allow for 24 hours").assertDoesNotExist()
        text("Allow for 1 hour").assertIsEnabled()
        node(hasText("Ask every time") and inTag("computer-access-sheet")).assertIsFocused()
        assertEquals(0, service.reverifyCalls)
        assertTrue(service.accessCalls.isEmpty())
    }

    @Test
    fun missingComputerDetailShowsDedicatedUnavailableNotice() {
        mountHub(initialComputerId = "dev-missing")

        assertDisplayed("This computer is unavailable.")
    }

    @Test
    fun phoneDetailPausesCatalogCloudRefreshAndDoesNotLeakFailureToAnotherComputer() {
        var cloudCalls = 0
        val updateGate = CompletableDeferred<Unit>()
        val invalidations = MutableSharedFlow<Invalidation>(extraBufferCapacity = 4)
        val devA = ownedDevice().copy(id = "dev-a", displayName = "Mac Alpha")
        val devB =
            ownedDevice()
                .copy(
                    id = "dev-b",
                    displayName = "Mac Beta",
                    connections =
                        listOf(
                            ConnectionInfo("host-2", "Mac Beta Desktop", "2026-12-18T11:30:00Z"),
                        ),
                )
        val model =
            buildModel(
                service =
                    screenDirectoryService(
                        devices = listOf(devA, devB),
                        usageHandler = {
                            cloudCalls += 1
                            CloudComputersUsage(limit = 4, active = 1, available = 3)
                        },
                        updateHandler = { _, _ -> updateGate.await() },
                    ),
                realtimeInvalidations = invalidations,
            )
        mountHub(computers = model)
        compose.expectAfterIdle { assertEquals(1, cloudCalls) }
        // Open Mac Alpha detail on phone: catalog is hidden, so cloud invalidations stay idle.
        scrollDirectory(hasTestTag(computerRowKey(devA.id)))
        tag(computerRowKey(devA.id)).performClick()
        updateAndSettle { invalidations.tryEmit(Invalidation(cloudUsage = true)) }
        assertEquals(1, cloudCalls)
        // Start a remote update on Mac Alpha, navigate back to catalog, fail it, then open Mac
        // Beta. Returning to catalog refreshes cloud status, and Mac Beta must not show Mac Alpha's
        // failure snackbar.
        tag("computer-update-button").performClick()
        dialogText("Update").performClick()
        clickBackAndExpect { compose.waitForIdle() }
        assertEquals(2, cloudCalls)
        updateGate.completeExceptionally(httpError(409, message = "Offline"))
        scrollDirectory(hasTestTag(computerRowKey(devB.id)))
        tag(computerRowKey(devB.id)).performClick()
        assertDisplayed(
            tag("computer-detail"),
            node(hasText("Mac Beta") and inTag("computer-detail")),
        )
        assertMissing("Computer is offline or already updated.")
    }
}
