package ai.okou.android

import ai.okou.android.api.generated.*
import ai.okou.android.api.httpError
import ai.okou.android.chat.*
import ai.okou.android.remotedevices.*
import ai.okou.android.remotedevices.RemoteDeviceConnectionInfo as ConnectionInfo
import ai.okou.android.remotedevices.RemoteDeviceRealtimeInvalidation as Invalidation
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*
import org.robolectric.shadows.ShadowDialog

@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class WorkspaceComputersScreenTest : WorkspaceComputersScreenFixture() {
    @Test
    fun catalogShowsCloudComputersBusyCalloutActiveChatsQuotaAndDevices() {
        val model = buildModel(screenDirectoryService(listOf(ownedDevice(), sharedDevice())))
        fun runningThread(id: String, title: String, time: String, archived: Boolean = false) =
            testConfirmedChat(
                id,
                title,
                sortAt = "2026-12-18T${time}Z",
                createdAt = "2026-12-18T11:00:00Z",
                archived = archived,
                muted = null,
            )
        val activeChat = runningThread("chat-active", "Deploy build", "12:00:00")
        val archivedActiveChat =
            runningThread("chat-archived-active", "Archived run", "11:55:00", archived = true)
        val chatsState =
            ChatListUiState(
                confirmedAt = 1,
                threads = listOf(activeChat, archivedActiveChat),
                threadsByRecency = listOf(activeChat, archivedActiveChat),
                indicators =
                    Indicators(
                        threads =
                            mapOf(
                                "chat-active" to IndicatorsThreadsValue.ACTIVE,
                                "chat-archived-active" to IndicatorsThreadsValue.ACTIVE,
                            ),
                        unreadAt = emptyMap(),
                    ),
            )
        mountHub(model, chatsState = chatsState, computerLimit = { 5 }, isWorkspaceAdmin = true)
        compose.waitForIdle()
        // iOS order: the person's computers, those shared with them, then the cloud card.
        text("1 / 5").assertIsDisplayed()
        tag("computers-directory").performScrollToNode(hasTestTag("cloud-active-chat-chat-active"))
        val shared = tag(computerRowKey("dev-shared")).bounds()
        val cloud = tag("cloud-computers-section").bounds()
        assertTrue(cloud.top > shared.bottom)
        text("Okou Cloud Computers").assertIsDisplayed()
        assertDisplayed(tag("cloud-manage-limit"), tag("cloud-busy-callout"))
        tag("cloud-active-chat-chat-active").assertIsDisplayed().assertTextContains("Deploy build")
        tag("cloud-active-chat-chat-archived-active").assertDoesNotExist()
        tag("computers-directory").performScrollToNode(hasTestTag(computerRowKey("dev-owned")))
        text("Connect").assertIsDisplayed()
        tag(computerRowKey("dev-owned"))
            .assertIsDisplayed()
            .assertTextContains("Mac Studio")
            .assertTextContains("Update available")
        tag("computers-directory").performScrollToNode(hasTestTag(computerRowKey("dev-shared")))
        tag(computerRowKey("dev-shared"))
            .assertIsDisplayed()
            .assertTextContains("Shared Build Mac")
            .assertTextContains("Shared with me", substring = true)
    }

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
    fun connectWaitsForWorkspaceReadinessInEmptyAndPopulatedDirectories() {
        val ready = mutableStateOf(false)
        var devices = emptyList<RemoteDeviceItem>()
        val model = buildModel(screenDirectoryService(listHandler = { devices }))
        mountHub(
            computers = model,
            actionsEnabled = { ready.value },
            computerLimit = { if (ready.value) 1 else null },
        )
        scrollDirectory(hasText("Connect a computer"))
        text("Connect a computer").assertIsNotEnabled()
        onIdle {
            devices = listOf(ownedDevice())
            model.onExternalChange()
        }
        scrollDirectory(hasText("Connect"))
        text("Connect").assertIsNotEnabled()
        onIdle { ready.value = true }
        text("Connect").assertEnabledAndClick()
        partialText("You’ve reached the computer limit").assertIsDisplayed()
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
    fun ownedComputerDetailExposesUpdatesSharingAndManagement() {
        val model = buildModel(screenDirectoryService(listOf(ownedDevice())))
        mountHub(model, initialComputerId = "dev-owned")
        compose.waitForIdle()
        assertDisplayedWithout(tag("computer-detail"), text("Mac permissions"))
        tag("computer-update-button").assertIsDisplayed()
        tag("computer-agent-access-row").scrollAndAssertDisplayed()
        tag("computer-stop-network").scrollAndAssertDisplayed()
        tag("computer-sharing-row").scrollAndAssertDisplayed()
        text("Rename computer").assertDoesNotExist()
        tag("computer-manage").performClick()
        assertDisplayed("Rename computer", "Delete computer")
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
    fun aComputersCardStartsItsSessionsInPlace() {
        withMockApiTransport { server, transport ->
            val filler =
                (1..11).map { index ->
                    val label = index.toString().padStart(2, '0')
                    ownedDevice()
                        .copy(
                            id = "dev-$label",
                            displayName = "Mac $label",
                            connections =
                                listOf(ConnectionInfo("filler-$label", "Mac $label", null)),
                        )
                }
            val target =
                ownedDevice()
                    .copy(
                        id = "dev-12",
                        displayName = "Mac 12",
                        supportsTunnelV3 = true,
                        serviceSessions = true,
                        connections =
                            listOf(
                                ConnectionInfo(
                                    "host-desktop",
                                    "Studio Desktop",
                                    null,
                                    supportsRemoteDesktop = true,
                                ),
                                ConnectionInfo(
                                    "host-terminal",
                                    "Studio Terminal",
                                    null,
                                    supportsTerminal = true,
                                ),
                            ),
                    )
            repeat(3) { server.enqueue(errorResponse("UNAVAILABLE", "Temporary disconnect", 503)) }
            var reverifyGate: CompletableDeferred<Unit>? = null
            val service =
                screenDirectoryService(
                    devices = filler + target,
                    reverifyHandler = { reverifyGate?.await() },
                    sessions = canonicalSessionAccess(transport),
                )
            mountHub(buildModel(service))
            compose.waitForIdle()
            scrollDirectory(hasText("Terminal"))
            tag(computerRowKey("dev-01")).assertDoesNotExist()
            val desktop = text("Desktop").assertDisplayedAndEnabled()
            val terminal = text("Terminal").assertDisplayedAndEnabled()
            assertEquals(desktop.bounds().top.value, terminal.bounds().top.value, 1f)

            fun awaitConnectRecovery(expectedRequests: Int): String {
                waitMainIdle("connect recovery #$expectedRequests", 5_000) {
                    hasAny(hasText("Reconnect")) && server.requestCount >= expectedRequests
                }
                val request =
                    server.requireRequest("POST", "/api/node-tunnel/v3/connect?service=control")
                assertDisplayed(dialogText("Disconnected"), dialogText("Reconnect"))
                assertMissing(
                    tag("computer-detail"),
                    text("You don’t have access to this session."),
                    text("This computer can’t open this type of session."),
                )
                return connectHost(request.body.readUtf8())
            }

            desktop.performClick()
            assertEquals("host-desktop", awaitConnectRecovery(expectedRequests = 1))
            assertEquals(1, service.reverifyCalls)

            dialogText("Reconnect").performClick()
            assertEquals("host-desktop", awaitConnectRecovery(expectedRequests = 2))
            assertEquals(2, service.reverifyCalls)

            dialogText("Terminal").performClick()
            assertEquals("host-terminal", awaitConnectRecovery(expectedRequests = 3))
            assertEquals(3, service.reverifyCalls)

            val dialogBackMatcher = hasContentDescription("Back") and hasAnyAncestor(isDialog())
            val dialogBack = node(dialogBackMatcher)
            dialogBack.clickAndExpect { text("Reconnect").assertDoesNotExist() }
            tag("computer-detail").assertDoesNotExist()
            tag(computerRowKey("dev-12")).assertIsDisplayed()
            tag(computerRowKey("dev-01")).assertDoesNotExist()

            val gate = CompletableDeferred<Unit>()
            reverifyGate = gate
            terminal.performClick()
            waitMainIdle("reverify call #4", 5_000) {
                hasAny(dialogBackMatcher) && service.reverifyCalls == 4
            }
            dialogBack.performClick()
            gate.complete(Unit)
            waitMainIdle("cancelled session cleanup", 5_000) { !hasAny(dialogBackMatcher) }
            assertEquals(3, server.requestCount)
            assertDisplayedWithout(tag(computerRowKey("dev-12")), tag("computer-detail"))
        }
    }

    @Test
    fun computerDetailSessionsVerifyAndReconnectBothModesToExpectedHosts() {
        withMockApiTransport { server, transport ->
            val device =
                ownedDevice()
                    .copy(
                        supportsTunnelV3 = true,
                        serviceSessions = true,
                        connections =
                            listOf(
                                ConnectionInfo(
                                    "host-desktop",
                                    "Studio Desktop",
                                    null,
                                    supportsRemoteDesktop = true,
                                ),
                                ConnectionInfo(
                                    "host-terminal",
                                    "Studio Terminal",
                                    null,
                                    supportsTerminal = true,
                                ),
                            ),
                    )
            repeat(3) { server.enqueue(errorResponse("UNAVAILABLE", "Temporary disconnect", 503)) }
            val service =
                screenDirectoryService(
                    devices = listOf(device),
                    sessions = canonicalSessionAccess(transport),
                )
            mountHub(buildModel(service), initialComputerId = device.id)
            tag("computer-detail").assertIsDisplayed()

            fun awaitConnectRecovery(expectedRequests: Int): String {
                waitMainIdle("connect recovery #$expectedRequests", 5_000) {
                    hasAny(hasText("Reconnect")) && server.requestCount >= expectedRequests
                }
                val request =
                    server.requireRequest("POST", "/api/node-tunnel/v3/connect?service=control")
                assertDisplayed(dialogText("Disconnected"), dialogText("Reconnect"))
                assertMissing(
                    text("You don’t have access to this session."),
                    text("This computer can’t open this type of session."),
                )
                return connectHost(request.body.readUtf8())
            }

            text("Desktop").assertDisplayedAndEnabled().performClick()
            assertEquals("host-desktop", awaitConnectRecovery(expectedRequests = 1))
            assertEquals(1, service.reverifyCalls)

            dialogText("Reconnect").performClick()
            assertEquals("host-desktop", awaitConnectRecovery(expectedRequests = 2))
            assertEquals(2, service.reverifyCalls)

            dialogText("Terminal").performClick()
            assertEquals("host-terminal", awaitConnectRecovery(expectedRequests = 3))
            assertEquals(3, service.reverifyCalls)

            node(hasContentDescription("Back") and hasAnyAncestor(isDialog())).performClick()
            assertMissingThenDisplayed(text("Reconnect"), tag("computer-detail"))
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h700dp")
    fun sessionButtonsStackAtLargeTextAndRequirePresenceForTheirOwnHost() {
        val device =
            ownedDevice()
                .copy(
                    supportsTunnelV3 = true,
                    serviceSessions = true,
                    accessAllowed = false,
                    connections =
                        listOf(
                            ConnectionInfo("shell", "Shell", null, supportsTerminal = true),
                            ConnectionInfo("screen", "Screen", null, supportsRemoteDesktop = true),
                        ),
                )
        val screenPresence = CompletableDeferred<RemoteDeviceHostPresence>()
        val service =
            screenDirectoryService(
                devices = listOf(device),
                hostPresenceHandler = { host ->
                    if (host == "shell") RemoteDeviceHostPresence(RemoteDeviceHostLiveState.Online)
                    else screenPresence.await()
                },
            )
        mountHub(buildModel(service), initialComputerId = device.id, fontScale = 1.35f)
        tag("computer-detail").assertIsDisplayed()
        val desktop = text("Desktop").assertIsDisplayed().assertIsNotEnabled()
        val terminal = text("Terminal").assertDisplayedAndEnabled()
        assertTrue(terminal.bounds().top >= desktop.bounds().bottom)
        // Once its host is known to be away, the session is not offered at all.
        screenPresence.complete(RemoteDeviceHostPresence(RemoteDeviceHostLiveState.Offline))
        compose.expectAfterIdle { desktop.assertDoesNotExist() }
        terminal.performClick()
        // A directory without a session backend keeps failed connection recovery in the viewer.
        assertDisplayed(text("Reconnect"), dialogText("Terminal"))
        fun dispatchIme(heightPx: Int) = onIdle {
            dispatchImeInsets(
                checkNotNull(ShadowDialog.getLatestDialog().window).decorView,
                heightPx,
            )
        }
        val back = node(hasContentDescription("Back") and hasAnyAncestor(isDialog()))
        dispatchIme(240)
        back.clickAndExpect { assertDisplayed("Reconnect") }
        dispatchIme(0)
        back.clickAndExpect { text("Reconnect").assertDoesNotExist() }
        assertDisplayed(terminal, tag("computer-detail"))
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
    fun unlimitedCloudConcurrencyHidesAvailableBarBusyCalloutAndManageLimit() {
        val model =
            buildModel(
                screenDirectoryService(
                    usage =
                        CloudComputersUsage(
                            limit = 0,
                            active = 2,
                            available = -1,
                            memberUsage =
                                listOf(
                                    CloudComputersMemberUsage("user-1", "You", 1),
                                    CloudComputersMemberUsage("user-2", "Teammate", 1),
                                ),
                        ),
                ),
            )
        mountHub(computers = model, isWorkspaceAdmin = true)
        val computersSection = tag("cloud-computers-section")
        assertDisplayed(computersSection, text("Working for you"), text("Other members"))
        assertMissing(
            text("Available now"),
            text("-1"),
            tag("cloud-concurrency-bar"),
            tag("cloud-busy-callout"),
            tag("cloud-manage-limit"),
        )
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

    @Test
    fun transientCloudRefreshFailurePreservesManageLimitAndSurfacesNotice() {
        var cloudAttempts = 0
        val invalidations = MutableSharedFlow<Invalidation>(extraBufferCapacity = 4)
        val model =
            buildModel(
                service =
                    screenDirectoryService(
                        usageHandler = {
                            cloudAttempts++
                            if (cloudAttempts == 1)
                                CloudComputersUsage(
                                    limit = 4,
                                    active = 1,
                                    available = 3,
                                    memberUsage =
                                        listOf(CloudComputersMemberUsage("user-1", "You", 1)),
                                )
                            else throw IOException("transient failure")
                        },
                    ),
                realtimeInvalidations = invalidations,
            )
        mountHub(computers = model, isWorkspaceAdmin = true)
        tag("cloud-manage-limit").assertIsDisplayed()
        onIdle { invalidations.tryEmit(Invalidation(cloudUsage = true)) }
        assertDisplayed(
            tag("cloud-manage-limit"),
            text("Couldn’t refresh cloud computer status. Showing the last loaded status."),
        )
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
    fun sharingSheetFiltersRemovedMembersOutOfSelectionAndSubmission() {
        val audience = RemoteDeviceSharingAudience.Members(listOf("user-2", "removed-member"))
        val service =
            screenDirectoryService(
                devices = listOf(ownedDevice().copy(sharing = audience)),
                members = sharingMembers,
            )
        mountHub(computers = buildModel(service))
        tag(computerRowKey("dev-owned")).performClick()
        tag("computer-sharing-row").scrollAndClick()
        // Initially unchanged: Save stays disabled even though removed-member is absent.
        text("Save").assertIsNotEnabled()
        // Unchecking the only remaining org member leaves zero valid recipients -> Save disabled.
        text("Alice").clickAndExpect { text("Save").assertIsNotEnabled() }
        // Selecting Bob submits only valid current org members (without removed-member).
        text("Bob").performClick()
        text("Save").assertIsEnabled().clickAndSettle()
        assertEquals(1, service.reverifyCalls)
        val expected = listOf("dev-owned" to RemoteDeviceSharingAudience.Members(listOf("user-3")))
        assertEquals(expected, service.sharingCalls)
    }

    @Test
    fun sharingSheetFollowsRemoteUpdatesAfterReturningToSavedOrMatchingLocalEdit() {
        openSharing()

        // Select Workspace then return to Only me -> Save disabled, then remote Workspace arrives.
        sheetNode("Only me").assertIsSelected()
        sheetNode("Save").assertIsNotEnabled()
        sheetNode("Workspace").clickAndExpect { sheetNode("Save").assertIsEnabled() }
        sheetNode("Only me").clickAndExpect { sheetNode("Only me").assertIsSelected() }
        sheetNode("Save").assertIsNotEnabled()

        receiveAudience(RemoteDeviceSharingAudience.Organization)
        sheetNode("Workspace").assertIsSelected()
        sheetNode("Only me").assertIsNotSelected()
        sheetNode("Save").assertIsNotEnabled()

        // Edit to Selected members (Alice), match remotely, then follow a second remote change.
        sheetNode("Selected members").performClick()
        sheetNode("Alice").clickAndExpect { sheetNode("Alice").assertIsOn() }
        sheetNode("Save").assertIsEnabled()

        receiveAudience(RemoteDeviceSharingAudience.Members(listOf("user-2")))
        sheetNode("Selected members").assertIsSelected()
        sheetNode("Alice").assertIsOn()
        sheetNode("Save").assertIsNotEnabled()

        receiveAudience(RemoteDeviceSharingAudience.Private)
        sheetNode("Only me").assertIsSelected()
        sheetNode("Save").assertIsNotEnabled()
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
    fun computerSearchKeepsMatchesAndCountsWhenSwitchingViews() {
        val computers = buildModel(screenDirectoryService(listOf(ownedDevice(), sharedDevice())))
        mountHub(computers = computers, initialType = WorkspaceSearchType.All)
        tag("chat_search_query").focus(assertSuccess = false).performTextInput("Mac")

        fun checkAll() {
            tag("chat_search_query").assertTextContains("Mac")
            assertSearchCount("Computers", 2)
            text("Mac Studio")
                .assertIsDisplayed()
                .assertTextContains("Ask every time", substring = true)
            text("Shared Build Mac")
                .assertIsDisplayed()
                .assertTextContains("Shared with me · Ask every time", substring = true)
        }
        checkAll()
        tag("search_type_Computers").scrollAndClick()
        tag(computerRowKey("dev-owned")).assertIsDisplayed().assertTextContains("Mac Studio")
        tag(computerRowKey("dev-shared")).assertIsDisplayed().assertTextContains("Shared Build Mac")
        tag("computers_scope_filter").performClick()
        node(hasText("Shared with me") and hasAnyAncestor(isPopup())).performClick()
        tag(computerRowKey("dev-owned")).assertDoesNotExist()
        tag(computerRowKey("dev-shared")).assertIsDisplayed()
        tag("search_type_All").scrollAndClick()
        checkAll()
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
    fun onlineUpdateUsesConfirmationDialogDisablesOnActionLossAndRestoresFocusOnCancel() {
        val actionsEnabled = mutableStateOf(true)
        mountHub(
            computers = buildModel(screenDirectoryService(devices = listOf(ownedDevice()))),
            initialComputerId = "dev-owned",
            actionsEnabled = { actionsEnabled.value },
        )
        tag("computer-update-button").assertEnabledAndClick()
        val restartWarning =
            "Active sessions on this computer may briefly interrupt while it restarts."
        assertDisplayed("Update Mac Studio?", restartWarning)
        dialogText("Update").assertIsEnabled()
        onIdle { actionsEnabled.value = false }
        dialogText("Update").assertIsNotEnabled()
        onIdle { actionsEnabled.value = true }
        dialogText("Cancel").clickAndExpect { tag("computer-update-button").assertIsFocused() }
    }

    @Test
    @KeyboardInput
    fun cancellingWhileUpdateIsDisabledWaitsForTheButtonUnlessFocusMoves() {
        var enabled by mutableStateOf(true)
        val sharing = CompletableDeferred<Unit>()
        val model =
            buildModel(
                screenDirectoryService(
                    listOf(ownedDevice()),
                    setSharingHandler = { _, _ -> sharing.await() },
                ),
            )
        mountHub(computers = model, initialComputerId = "dev-owned", actionsEnabled = { enabled })
        val update = tag("computer-update-button")
        fun cancelWhileDisabled(disable: () -> Unit) {
            update.assertEnabledAndClick()
            dialogText("Update").assertIsEnabled()
            onIdle(disable)
            dialogText("Update").assertIsNotEnabled()
            dialogText("Cancel").assertEnabledAndClick()
            dialogText("Cancel").assertDoesNotExist()
            update.assertIsNotEnabled().assert(!isFocused())
        }

        cancelWhileDisabled { enabled = false }
        onIdle { enabled = true }
        update.assertIsEnabled().assertIsFocused()

        // A sharing write disables Update but leaves Access available. Back can already have
        // focus when the dialog closes, so move from Access to Back explicitly.
        completeOnExit(sharing) {
            cancelWhileDisabled {
                model.saveSharing("dev-owned", RemoteDeviceSharingAudience.Organization)
            }
            tag("computer-agent-access-row").performScrollTo().focus().assertIsFocused()
            val back = desc("Back").assertIsNotFocused().focus().assertIsFocused()
            sharing.signalAndAwait { update.assertIsEnabled().assertIsNotFocused() }
            back.assertIsFocused()
        }
    }

    @Test
    @KeyboardInput
    fun cancellingUpdateRespectsFocusMovesWithinTheScrollingDetails() {
        val sharing = CompletableDeferred<Unit>()
        val model =
            buildModel(
                screenDirectoryService(
                    listOf(ownedDevice()),
                    setSharingHandler = { _, _ -> sharing.await() },
                ),
            )
        mountHub(computers = model, initialComputerId = "dev-owned")
        val update = tag("computer-update-button")
        val access = tag("computer-agent-access-row").performScrollTo().focus().assertIsFocused()
        // Open the dialog without moving keyboard focus away from Access.
        update.performSemanticsAction(SemanticsActions.OnClick)
        dialogText("Update").assertIsEnabled()
        completeOnExit(sharing) {
            onIdle { model.saveSharing("dev-owned", RemoteDeviceSharingAudience.Organization) }
            dialogText("Update").assertIsNotEnabled()
            dialogText("Cancel").performSemanticsAction(SemanticsActions.OnClick)
            dialogText("Cancel").assertDoesNotExist()
            update.assertIsNotEnabled()
            access.assertIsFocused()
            val stop = tag("computer-stop-network").performScrollTo().focus().assertIsFocused()
            sharing.signalAndAwait { update.assertIsEnabled() }
            stop.assertIsFocused()
        }
    }

    @Test
    @KeyboardInput
    fun returningFromAccessReviewWaitsForTheChosenDurationToBeEnabled() {
        var enabled by mutableStateOf(true)
        val service = screenDirectoryService(listOf(ownedDevice()))
        mountHub(
            computers = buildModel(service),
            initialComputerId = "dev-owned",
            actionsEnabled = { enabled },
        )
        tag("computer-agent-access-row").scrollAndClick()
        val duration = text("Allow for 24 hours")
        duration.performClick()
        tag("computer-access-confirm").assertIsEnabled()
        onIdle { enabled = false }
        tag("computer-access-confirm").assertIsNotEnabled()
        pressDialogBack()
        tag("computer-access-confirm").assertDoesNotExist()
        duration.assertIsNotEnabled().assert(!isFocused())
        onIdle { enabled = true }
        duration.assertIsEnabled().assertIsFocused()
        assertTrue(service.accessCalls.isEmpty())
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
    @KeyboardInput
    fun dismissedAccessAndSharingSheetsWaitForTheirRowsToBeEnabled() {
        var enabled by mutableStateOf(true)
        mountHub(
            computers = buildModel(screenDirectoryService(listOf(ownedDevice()))),
            initialComputerId = "dev-owned",
            actionsEnabled = { enabled },
        )
        fun checkReturn(row: SemanticsNodeInteraction, sheet: SemanticsNodeInteraction) {
            row.scrollAndClick()
            sheet.assertIsDisplayed()
            onIdle { enabled = false }
            pressDialogBack()
            sheet.assertDoesNotExist()
            row.assertIsNotEnabled().assert(!isFocused())
            onIdle { enabled = true }
            row.assertIsEnabled().assertIsFocused()
        }

        checkReturn(tag("computer-agent-access-row"), tag("computer-access-sheet"))
        checkReturn(tag("computer-sharing-row"), tag("computer-sharing-sheet"))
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
