package ai.okou.android

import ai.okou.android.api.ApiTransport
import ai.okou.android.api.generated.*
import ai.okou.android.api.httpError
import ai.okou.android.chat.*
import ai.okou.android.chat.RemoteDevicePolicyAction as PolicyAction
import ai.okou.android.remotedevices.*
import ai.okou.android.remotedevices.RemoteDeviceConnectionInfo as ConnectionInfo
import ai.okou.android.remotedevices.RemoteDeviceRealtimeInvalidation as Invalidation
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import java.io.IOException
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*
import org.robolectric.shadows.ShadowDialog

internal class StubDirectoryService(
    private val devices: List<RemoteDeviceItem> = listOf(ownedDevice()),
    private val presence: RemoteDeviceHostLiveState = RemoteDeviceHostLiveState.Online,
    private val listHandler: (suspend () -> List<RemoteDeviceItem>)? = null,
    private val hostPresenceHandler: (suspend (String) -> RemoteDeviceHostPresence)? = null,
    private val usage: CloudComputersUsage =
        CloudComputersUsage(limit = 4, active = 1, available = 3),
    private val usageHandler: (suspend () -> CloudComputersUsage)? = null,
    private val releases: RemoteDeviceReleasesInfo = RemoteDeviceReleasesInfo(desktop = "2.0.0"),
    private val members: List<WorkspaceMemberSummary> =
        listOf(WorkspaceMemberSummary("user-2", "alice@okou.ai", "Alice", null, "", false)),
    private val orgMembersHandler: (suspend () -> List<WorkspaceMemberSummary>)? = null,
    private val setSharingHandler: (suspend (String, RemoteDeviceSharingAudience) -> Unit)? = null,
    private val renameHandler: (suspend (String, String) -> String)? = null,
    private val deleteHandler: (suspend (String) -> Unit)? = null,
    private val updateHandler: (suspend (String, String) -> Unit)? = null,
    private val reverifyHandler: (suspend () -> Unit)? = null,
    override val sessions: ComputerSessionAccess? = null,
) : RemoteDeviceDirectoryService {
    var reverifyCalls = 0
    val accessCalls = mutableListOf<RemoteDevicePolicyChoice>()
    val sharingCalls = mutableListOf<Pair<String, RemoteDeviceSharingAudience>>()

    override suspend fun listDevices(): List<RemoteDeviceItem> = listHandler?.invoke() ?: devices

    override suspend fun releases(): RemoteDeviceReleasesInfo = releases

    override suspend fun hostPresence(hostId: String): RemoteDeviceHostPresence =
        hostPresenceHandler?.invoke(hostId)
            ?: RemoteDeviceHostPresence(presence, "2026-12-18T12:00:00Z")

    override suspend fun orgMembers(): List<WorkspaceMemberSummary> =
        orgMembersHandler?.invoke() ?: members

    override suspend fun cloudComputersUsage(): CloudComputersUsage =
        usageHandler?.invoke() ?: usage

    override suspend fun reverify() {
        reverifyCalls++
        reverifyHandler?.invoke()
    }

    override suspend fun setServiceAccess(
        deviceId: String,
        target: RemoteDeviceAccessTarget,
        choice: RemoteDevicePolicyChoice,
    ) {
        accessCalls += choice
    }

    override suspend fun setSharing(deviceId: String, audience: RemoteDeviceSharingAudience) {
        sharingCalls += deviceId to audience
        setSharingHandler?.invoke(deviceId, audience)
    }

    override suspend fun renameDevice(deviceId: String, displayName: String): String =
        renameHandler?.invoke(deviceId, displayName) ?: displayName

    override suspend fun deleteDevice(deviceId: String) {
        deleteHandler?.invoke(deviceId)
    }

    override suspend fun updateDevice(deviceId: String, currentVersion: String) {
        updateHandler?.invoke(deviceId, currentVersion)
    }
}

internal fun ownedDevice() =
    RemoteDeviceItem(
        id = "dev-owned",
        displayName = "Mac Studio",
        accessAllowed = true,
        connections =
            listOf(ConnectionInfo("host-1", "Mac Studio Desktop", "2026-12-18T11:30:00Z")),
        accessDurations = listOf("1h", "24h", "always"),
        sharing = RemoteDeviceSharingAudience.Private,
        services =
            listOf(
                RemoteDeviceServicePolicy(RemoteDevicePolicyService.EXEC, PolicyAction.ASK),
                RemoteDeviceServicePolicy(RemoteDevicePolicyService.FORWARD, PolicyAction.ALLOW),
            ),
        resourcePolicy = RemoteDeviceResourcePolicy(PolicyAction.ASK),
        software =
            RemoteDeviceSoftwareInfo(
                product = RemoteDeviceSoftwareProduct.DESKTOP,
                version = "1.5.0",
                supportsRemoteUpdate = true,
            ),
    )

@Config(qualifiers = "en-rUS-w412dp-h900dp")
internal abstract class WorkspaceComputersScreenFixture : ActivityComposeFixture() {
    protected fun screenDirectoryService(
        devices: List<RemoteDeviceItem> = emptyList(),
        listHandler: (suspend () -> List<RemoteDeviceItem>)? = null,
        hostPresenceHandler: (suspend (String) -> RemoteDeviceHostPresence)? = null,
        usage: CloudComputersUsage =
            CloudComputersUsage(
                limit = 2,
                active = 2,
                available = 0,
                memberUsage = listOf(CloudComputersMemberUsage("user-1", "You", 2)),
            ),
        usageHandler: (suspend () -> CloudComputersUsage)? = null,
        members: List<WorkspaceMemberSummary> =
            listOf(WorkspaceMemberSummary("user-2", "bob@okou.ai", "Bob", "Lee", "", false)),
        setSharingHandler: (suspend (String, RemoteDeviceSharingAudience) -> Unit)? = null,
        updateHandler: (suspend (String, String) -> Unit)? = null,
        reverifyHandler: (suspend () -> Unit)? = null,
        sessions: ComputerSessionAccess? = null,
    ) =
        StubDirectoryService(
            devices = devices,
            listHandler = listHandler,
            hostPresenceHandler = hostPresenceHandler,
            usage = usage,
            usageHandler = usageHandler,
            members = members,
            setSharingHandler = setSharingHandler,
            updateHandler = updateHandler,
            reverifyHandler = reverifyHandler,
            sessions = sessions,
        )

    protected fun canonicalSessionAccess(transport: ApiTransport): ComputerSessionAccess =
        CanonicalRemoteDeviceDirectoryService(
                transport = transport,
                reverify = {},
                workspaceResources =
                    object : RemoteDeviceWorkspaceResources {
                        override suspend fun orgMembers(): List<WorkspaceMemberSummary> =
                            emptyList()

                        override suspend fun cloudComputersUsage() = CloudComputersUsage(0, 0, 0)
                    },
            )
            .sessions

    protected fun connectHost(body: String): String =
        Json.parseToJsonElement(body).jsonObject.getValue("connectionId").jsonPrimitive.content

    protected fun sharedDevice() =
        ownedDevice().copy(id = "dev-shared", displayName = "Shared Build Mac", sharedWithMe = true)

    protected fun mountHub(
        computers: RemoteDeviceDirectoryModel = buildModel(screenDirectoryService()),
        initialType: WorkspaceSearchType = WorkspaceSearchType.Computers,
        chatsState: ChatListUiState = ChatListUiState(confirmedAt = 1),
        initialComputerId: String? = null,
        computerLimit: () -> Int? = { null },
        isWorkspaceAdmin: Boolean = false,
        onManageCloudLimit: (() -> Boolean)? = { false },
        actionsEnabled: () -> Boolean = { true },
        startupRecovery: (@Composable () -> Unit)? = null,
        fontScale: Float? = null,
    ) = compose.setContent {
        val content: @Composable () -> Unit = {
            OkouTheme(false) {
                WorkspaceHubStandalone(
                    initialType = initialType,
                    chatsState = chatsState,
                    computers = computers,
                    initialComputerId = initialComputerId,
                    currentUserId = "user-1",
                    computerLimit = computerLimit(),
                    isWorkspaceAdmin = isWorkspaceAdmin,
                    onManageCloudLimit = onManageCloudLimit,
                    actionsEnabled = actionsEnabled(),
                    startupRecovery = startupRecovery,
                )
            }
        }
        if (fontScale == null) {
            content()
        } else {
            val densityOverride =
                LocalDensity provides Density(LocalDensity.current.density, fontScale)
            CompositionLocalProvider(densityOverride, content = content)
        }
    }

    protected fun activeChatsState(vararg chats: ConfirmedChat) =
        ChatListUiState(
            confirmedAt = 1,
            threads = chats.toList(),
            threadsByRecency = chats.toList(),
            indicators =
                Indicators(chats.associate { it.id to IndicatorsThreadsValue.ACTIVE }, emptyMap()),
        )

    protected fun scrollDirectory(matcher: SemanticsMatcher) =
        tag("computers-directory").performScrollToNode(matcher)

    protected fun dialogText(label: String) = node(hasText(label) and hasAnyAncestor(isDialog()))

    protected fun buildModel(
        service: RemoteDeviceDirectoryService,
        realtimeInvalidations: Flow<Invalidation> = emptyFlow(),
    ) =
        RemoteDeviceDirectoryModel(
            service = service,
            authorized = { true },
            realtimeInvalidations = realtimeInvalidations,
            onSessionFailure = {},
        )
}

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
        compose.waitForIdle()
        text("My computers").assertIsDisplayed()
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
        compose.waitForIdle()
        tag("cloud-manage-limit").assertDoesNotExist()
        text("Connect").assertExists()
        tag("computers_scope_filter").performClick()
        text("Shared with me").clickAndSettle()
        tag("cloud-computers-section").assertDoesNotExist()
        text("No shared computers").assertIsDisplayed()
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
        clickThrough("Choose a different duration", "Allow for 24 hours")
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
            dialogBack.performClick()
            text("Reconnect").assertDoesNotExist()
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
            tag(computerRowKey("dev-12")).assertIsDisplayed()
            tag("computer-detail").assertDoesNotExist()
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
            text("Reconnect").assertDoesNotExist()
            tag("computer-detail").assertIsDisplayed()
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
        compose.waitForIdle()
        desktop.assertDoesNotExist()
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
        back.performClick()
        assertDisplayed("Reconnect")
        dispatchIme(0)
        back.performClick()
        text("Reconnect").assertDoesNotExist()
        assertDisplayed(terminal, tag("computer-detail"))
    }

    @Test
    fun sharedComputerDetailStrictlyHidesOwnerManagementControls() {
        val model = buildModel(screenDirectoryService(listOf(sharedDevice())))
        mountHub(model, initialComputerId = "dev-shared")
        compose.waitForIdle()
        tag("computer-detail").assertIsDisplayed()
        compose.onAllNodesWithText("Shared with me").onFirst().assertIsDisplayed()
        text("Mac permissions").assertDoesNotExist()
        tag("computer-agent-access-row").assertIsDisplayed()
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
    @Test
    fun sharingSheetFiltersRemovedMembersOutOfSelectionAndSubmission() {
        val service =
            screenDirectoryService(
                devices =
                    listOf(
                        ownedDevice()
                            .copy(
                                sharing =
                                    RemoteDeviceSharingAudience.Members(
                                        listOf("user-2", "removed-member"),
                                    ),
                            ),
                    ),
                members =
                    listOf(
                        WorkspaceMemberSummary("user-1", "me@okou.ai", "You", null, "", true),
                        WorkspaceMemberSummary("user-2", "alice@okou.ai", "Alice", null, "", false),
                        WorkspaceMemberSummary("user-3", "bob@okou.ai", "Bob", null, "", false),
                    ),
            )
        mountHub(computers = buildModel(service))
        tag(computerRowKey("dev-owned")).performClick()
        tag("computer-sharing-row").scrollAndClick()
        // Initially unchanged: Save stays disabled even though removed-member is absent.
        text("Save").assertIsNotEnabled()
        // Unchecking the only remaining org member leaves zero valid recipients -> Save disabled.
        text("Alice").performClick()
        text("Save").assertIsNotEnabled()
        // Selecting Bob submits only valid current org members (without removed-member).
        text("Bob").performClick()
        text("Save").assertIsEnabled().clickAndSettle()
        assertEquals(1, service.reverifyCalls)
        val expected = listOf("dev-owned" to RemoteDeviceSharingAudience.Members(listOf("user-3")))
        assertEquals(expected, service.sharingCalls)
    }

    @Test
    fun sharingSheetFollowsRemoteUpdatesAfterReturningToSavedOrMatchingLocalEdit() {
        var currentAudience: RemoteDeviceSharingAudience = RemoteDeviceSharingAudience.Private
        val invalidations = MutableSharedFlow<Invalidation>(extraBufferCapacity = 4)
        val service =
            screenDirectoryService(
                listHandler = { listOf(ownedDevice().copy(sharing = currentAudience)) },
                members =
                    listOf(
                        WorkspaceMemberSummary("user-1", "me@okou.ai", "You", null, "", true),
                        WorkspaceMemberSummary("user-2", "alice@okou.ai", "Alice", null, "", false),
                        WorkspaceMemberSummary("user-3", "bob@okou.ai", "Bob", null, "", false),
                    ),
            )
        val model = buildModel(service, realtimeInvalidations = invalidations)
        mountHub(computers = model, initialComputerId = "dev-owned")
        tag("computer-sharing-row").scrollAndClick()
        fun sheetNode(label: String) = node(hasText(label) and inTag("computer-sharing-sheet"))

        // Select Workspace then return to Only me -> Save disabled, then remote Workspace arrives.
        sheetNode("Only me").assertIsSelected()
        sheetNode("Save").assertIsNotEnabled()
        sheetNode("Workspace").performClick()
        sheetNode("Save").assertIsEnabled()
        sheetNode("Only me").performClick()
        sheetNode("Only me").assertIsSelected()
        sheetNode("Save").assertIsNotEnabled()

        updateAndSettle {
            currentAudience = RemoteDeviceSharingAudience.Organization
            invalidations.tryEmit(Invalidation(remoteDevices = true))
        }
        sheetNode("Workspace").assertIsSelected()
        sheetNode("Only me").assertIsNotSelected()
        sheetNode("Save").assertIsNotEnabled()

        // Edit to Selected members (Alice), match remotely, then follow a second remote change.
        sheetNode("Selected members").performClick()
        sheetNode("Alice").performClick()
        sheetNode("Alice").assertIsOn()
        sheetNode("Save").assertIsEnabled()

        updateAndSettle {
            currentAudience = RemoteDeviceSharingAudience.Members(listOf("user-2"))
            invalidations.tryEmit(Invalidation(remoteDevices = true))
        }
        sheetNode("Selected members").assertIsSelected()
        sheetNode("Alice").assertIsOn()
        sheetNode("Save").assertIsNotEnabled()

        updateAndSettle {
            currentAudience = RemoteDeviceSharingAudience.Private
            invalidations.tryEmit(Invalidation(remoteDevices = true))
        }
        sheetNode("Only me").assertIsSelected()
        sheetNode("Save").assertIsNotEnabled()
    }

    @Test
    fun sharingSheetKeepsDifferentDraftAcrossRemoteReadbackAndSaveFailure() {
        var currentAudience: RemoteDeviceSharingAudience = RemoteDeviceSharingAudience.Private
        var failFirst = true
        val invalidations = MutableSharedFlow<Invalidation>(extraBufferCapacity = 4)
        val service =
            screenDirectoryService(
                listHandler = { listOf(ownedDevice().copy(sharing = currentAudience)) },
                members =
                    listOf(
                        WorkspaceMemberSummary("user-1", "me@okou.ai", "You", null, "", true),
                        WorkspaceMemberSummary("user-2", "alice@okou.ai", "Alice", null, "", false),
                    ),
                setSharingHandler = { _, audience ->
                    if (failFirst) {
                        failFirst = false
                        throw httpError(500, message = "Failed")
                    }
                    currentAudience = audience
                },
            )
        val model = buildModel(service, realtimeInvalidations = invalidations)
        mountHub(computers = model, initialComputerId = "dev-owned")
        tag("computer-sharing-row").scrollAndClick()
        fun sheetNode(label: String) = node(hasText(label) and inTag("computer-sharing-sheet"))

        sheetNode("Workspace").performClick()
        sheetNode("Save").assertIsEnabled()

        // A remote update to a different audience preserves the local Workspace draft.
        updateAndSettle {
            currentAudience = RemoteDeviceSharingAudience.Members(listOf("user-2"))
            invalidations.tryEmit(Invalidation(remoteDevices = true))
        }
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
        val expected =
            listOf(
                "dev-owned" to RemoteDeviceSharingAudience.Organization,
                "dev-owned" to RemoteDeviceSharingAudience.Organization,
            )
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
    fun updateActionRequiresConfirmedOnlineAndUsesSharedDialogForUnavailableProbe() =
        compose.withKeyboardInput {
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
            dialogText("Close").performClick()
            tag("computer-update-button").assertIsFocused()
        }

    @Test
    fun onlineUpdateUsesConfirmationDialogDisablesOnActionLossAndRestoresFocusOnCancel() =
        compose.withKeyboardInput {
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
            dialogText("Cancel").performClick()
            tag("computer-update-button").assertIsFocused()
        }

    @Test
    fun missingComputerDetailShowsDedicatedUnavailableNotice() {
        mountHub(initialComputerId = "dev-missing")

        assertDisplayed("This computer is unavailable.")
    }

    @Test
    fun expiryClockResetsSynchronouslyWhenExpiriesChangeWithoutRedundantInitialTick() {
        var fakeNow = Instant.parse("2026-12-19T12:00:00Z")
        var reads = 0
        val expiries = mutableStateOf(listOf(fakeNow + 10.minutes))
        var observed: Instant? = null
        compose.setContent {
            observed =
                rememberExpiryClock(expiries.value) {
                    reads += 1
                    fakeNow
                }
        }
        compose.waitForIdle()
        assertEquals(Instant.parse("2026-12-19T12:00:00Z"), observed)
        assertEquals(1, reads)
        fakeNow = Instant.parse("2026-12-19T12:15:00Z")
        updateAndSettle { expiries.value = listOf(fakeNow + 1.hours) }
        assertEquals(Instant.parse("2026-12-19T12:15:00Z"), observed)
        assertEquals(2, reads)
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
        compose.waitForIdle()
        assertEquals(1, cloudCalls)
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
        clickBack()
        compose.waitForIdle()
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
