package ai.okou.android

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.Indicators
import ai.okou.android.api.generated.IndicatorsThreadsValue
import ai.okou.android.chat.ChatListUiState
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.RemoteDeviceAccessTarget
import ai.okou.android.chat.RemoteDevicePolicyAction
import ai.okou.android.chat.RemoteDevicePolicyService
import ai.okou.android.chat.RemoteDeviceResourcePolicy
import ai.okou.android.chat.RemoteDeviceServicePolicy
import ai.okou.android.chat.WorkspaceSearchType
import ai.okou.android.remotedevices.CloudComputersMemberUsage
import ai.okou.android.remotedevices.CloudComputersUsage
import ai.okou.android.remotedevices.RemoteDeviceConnectionInfo
import ai.okou.android.remotedevices.RemoteDeviceDirectoryModel
import ai.okou.android.remotedevices.RemoteDeviceDirectoryService
import ai.okou.android.remotedevices.RemoteDeviceHostLiveState
import ai.okou.android.remotedevices.RemoteDeviceHostPresence
import ai.okou.android.remotedevices.RemoteDeviceItem
import ai.okou.android.remotedevices.RemoteDevicePolicyChoice
import ai.okou.android.remotedevices.RemoteDeviceRealtimeInvalidation
import ai.okou.android.remotedevices.RemoteDeviceReleasesInfo
import ai.okou.android.remotedevices.RemoteDeviceSharingAudience
import ai.okou.android.remotedevices.RemoteDeviceSoftwareInfo
import ai.okou.android.remotedevices.RemoteDeviceSoftwareProduct
import ai.okou.android.remotedevices.WorkspaceMemberSummary
import ai.okou.android.remotedevices.computerRowKey
import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.Density
import java.io.IOException
import java.util.Locale
import kotlin.math.abs
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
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
        listOf(
            WorkspaceMemberSummary("user-2", "alice@okou.ai", "Alice", null, "", false),
        ),
    private val orgMembersHandler: (suspend () -> List<WorkspaceMemberSummary>)? = null,
    private val setSharingHandler: (suspend (String, RemoteDeviceSharingAudience) -> Unit)? = null,
    private val renameHandler: (suspend (String, String) -> String)? = null,
    private val deleteHandler: (suspend (String) -> Unit)? = null,
    private val updateHandler: (suspend (String, String) -> Unit)? = null,
) : RemoteDeviceDirectoryService {
    var reverifyCalls = 0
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
    }

    override suspend fun setServiceAccess(
        deviceId: String,
        target: RemoteDeviceAccessTarget,
        choice: RemoteDevicePolicyChoice,
    ) = Unit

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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h900dp", application = TestOkouApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class WorkspaceComputersScreenTest : ComposeRuleFixture {
    @get:Rule override val compose = createAndroidComposeRule<ComponentActivity>()

    private fun buildModel(
        service: RemoteDeviceDirectoryService,
        realtimeInvalidations: Flow<RemoteDeviceRealtimeInvalidation> = emptyFlow(),
    ) =
        RemoteDeviceDirectoryModel(
            service = service,
            authorized = { true },
            realtimeInvalidations = realtimeInvalidations,
            onSessionFailure = {},
        )

    private fun sharedDevice() =
        ownedDevice()
            .copy(
                id = "dev-shared",
                displayName = "Shared Build Mac",
                sharedWithMe = true,
            )

    private fun mountHub(
        computers: RemoteDeviceDirectoryModel = buildModel(StubDirectoryService()),
        initialType: WorkspaceSearchType = WorkspaceSearchType.Computers,
        chatsState: ChatListUiState = ChatListUiState(confirmedAt = 1),
        initialComputerId: String? = null,
        computerLimit: () -> Int? = { null },
        isWorkspaceAdmin: Boolean = false,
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
                    actionsEnabled = actionsEnabled(),
                    startupRecovery = startupRecovery,
                )
            }
        }
        if (fontScale == null) {
            content()
        } else {
            CompositionLocalProvider(
                LocalDensity provides Density(LocalDensity.current.density, fontScale),
                content = content,
            )
        }
    }

    private fun activeChatsState(vararg chats: ConfirmedChat) =
        ChatListUiState(
            confirmedAt = 1,
            threads = chats.toList(),
            threadsByRecency = chats.toList(),
            indicators =
                Indicators(
                    threads = chats.associate { it.id to IndicatorsThreadsValue.ACTIVE },
                    unreadAt = emptyMap(),
                ),
        )

    private fun scrollDirectory(matcher: SemanticsMatcher) =
        tag("computers-directory").performScrollToNode(matcher)

    private fun dialogText(label: String) = node(hasText(label) and hasAnyAncestor(isDialog()))

    @Test
    fun catalogShowsCloudComputersBusyCalloutActiveChatsQuotaAndDevices() {
        val model =
            buildModel(
                StubDirectoryService(
                    devices = listOf(ownedDevice(), sharedDevice()),
                    usage =
                        CloudComputersUsage(
                            limit = 2,
                            active = 2,
                            available = 0,
                            memberUsage = listOf(CloudComputersMemberUsage("user-1", "You", 2)),
                        ),
                ),
            )
        val chatsState =
            activeChatsState(
                testConfirmedChat(
                    id = "chat-active",
                    title = "Deploy build",
                    sortAt = "2026-12-18T12:00:00Z",
                    createdAt = "2026-12-18T11:00:00Z",
                ),
                testConfirmedChat(
                    id = "chat-archived-active",
                    title = "Archived run",
                    sortAt = "2026-12-18T11:55:00Z",
                    createdAt = "2026-12-18T11:00:00Z",
                    archived = true,
                ),
            )
        mountHub(
            computers = model,
            chatsState = chatsState,
            computerLimit = { 5 },
            isWorkspaceAdmin = true,
        )

        val titleBounds = text("Okou Cloud Computers").assertIsDisplayed().bounds()
        val manageBounds = tag("cloud-manage-limit").assertIsDisplayed().bounds()
        val titleCenterY = (titleBounds.top.value + titleBounds.bottom.value) / 2f
        val manageCenterY = (manageBounds.top.value + manageBounds.bottom.value) / 2f
        assertTrue(
            "Expected cloud title ($titleCenterY) and Manage limit ($manageCenterY) to align vertically",
            abs(titleCenterY - manageCenterY) <= 2f,
        )
        assertDisplayed(tag("cloud-busy-callout"), tag("cloud-scope-hint"))
        tag("cloud-active-chat-chat-active").assertIsDisplayed().assertTextContains("Deploy build")
        assertMissing(tag("cloud-active-chat-chat-archived-active"))

        scrollDirectory(hasTestTag(computerRowKey("dev-owned")))
        text("1 / 5").assertIsDisplayed()
        text("Connect").assertIsEnabled()
        tag(computerRowKey("dev-owned"))
            .assertIsDisplayed()
            .assertTextContains("Mac Studio")
            .assertTextContains("Update available")
        scrollDirectory(hasTestTag(computerRowKey("dev-shared")))
        tag(computerRowKey("dev-shared"))
            .assertIsDisplayed()
            .assertTextContains("Shared Build Mac")
            .assertTextContains("Shared with you", substring = true)
    }

    @Test
    fun connectWaitsForWorkspaceReadinessInEmptyAndPopulatedDirectories() {
        val ready = mutableStateOf(false)
        var devices = emptyList<RemoteDeviceItem>()
        val model = buildModel(StubDirectoryService(listHandler = { devices }))
        mountHub(
            computers = model,
            actionsEnabled = { ready.value },
            computerLimit = { if (ready.value) 1 else null },
        )

        scrollDirectory(hasText("Connect a computer"))
        text("Connect a computer").assertIsNotEnabled()
        compose.runOnIdle {
            devices = listOf(ownedDevice())
            model.onExternalChange()
        }
        scrollDirectory(hasText("Connect"))
        text("Connect").assertIsNotEnabled()

        compose.runOnIdle { ready.value = true }
        text("Connect").assertIsEnabled().performClick()
        text("You’ve reached the computer limit", substring = true).assertIsDisplayed()
    }

    @Test
    fun scopeFilterHidesCloudCardAndShowsSharedEmptyRecovery() {
        mountHub(isWorkspaceAdmin = false)

        assertMissing(tag("cloud-manage-limit"))
        text("Connect").assertExists()
        tag("computers_scope_filter").performClick()
        text("Shared with me").performClick()

        assertMissing(tag("cloud-computers-section"), text("Connect a computer"), text("Connect"))
        text("No shared computers").assertIsDisplayed()
        text("Show all computers").performClick()
        tag("cloud-computers-section").assertIsDisplayed()
    }

    @Test
    fun ownedComputerDetailExposesUpdatesAccessSharingRenameAndDelete() {
        mountHub(initialComputerId = "dev-owned")

        assertDisplayed(tag("computer-detail"), tag("computer-update-button"))
        assertMissing(text("Mac permissions"))
        tag("computer-agent-access-row").assertIsDisplayed().performClick()
        assertDisplayed(
            text("Allow for 1 hour"),
            text("Block access"),
            text("Stop network access"),
        )
        text("Allow for 1 hour").performClick()

        tag("computer-sharing-row").performScrollTo().assertIsDisplayed()
        tag("computer-rename-row").performScrollTo().assertIsDisplayed()
        tag("computer-delete-row").performScrollTo().assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h700dp")
    fun sessionButtonsWrapOnNarrowDetailAndRequirePresenceForTheirOwnHost() {
        val device =
            ownedDevice()
                .copy(
                    supportsTunnelV3 = true,
                    supportsResources = true,
                    serviceSessions = true,
                    accessAllowed = false,
                    connections =
                        listOf(
                            RemoteDeviceConnectionInfo(
                                "shell",
                                "Shell",
                                null,
                                supportsTerminal = true,
                            ),
                            RemoteDeviceConnectionInfo(
                                "screen",
                                "Screen",
                                null,
                                supportsRemoteDesktop = true,
                            ),
                        ),
                )
        var currentDevice = device
        val service =
            StubDirectoryService(
                listHandler = { listOf(currentDevice) },
                hostPresenceHandler = { host ->
                    RemoteDeviceHostPresence(
                        if (host == "shell") RemoteDeviceHostLiveState.Online
                        else RemoteDeviceHostLiveState.Offline,
                    )
                },
            )
        val model = buildModel(service)
        mountHub(computers = model, initialComputerId = device.id, fontScale = 1.35f)
        tag("computer-detail").assertIsDisplayed()
        val desktop = text("Remote desktop").assertIsDisplayed().assertIsNotEnabled()
        val terminal = text("Remote terminal").assertIsDisplayed().assertIsEnabled()
        text("System usage").assertIsEnabled()
        assertTrue(terminal.bounds().top >= desktop.bounds().bottom)
        terminal.performClick()
        // A directory without a session backend keeps failed connection recovery in the viewer.
        assertDisplayed(text("Reconnect"), dialogText("Remote terminal"))
        fun dispatchIme(heightPx: Int) = compose.runOnIdle {
            dispatchImeInsets(
                checkNotNull(ShadowDialog.getLatestDialog().window).decorView,
                heightPx,
            )
        }

        val back = node(hasContentDescription("Back") and hasAnyAncestor(isDialog()))
        dispatchIme(240)
        back.performClick()
        text("Reconnect").assertIsDisplayed()
        dispatchIme(0)
        back.performClick()
        assertMissing(text("Reconnect"))
        terminal.assertIsDisplayed().performClick()
        text("Reconnect").assertIsDisplayed()
        compose.runOnIdle {
            currentDevice =
                device.copy(connections = device.connections.filterNot { it.supportsTerminal })
            model.onExternalChange()
        }
        assertMissing(text("Reconnect"), text("Remote terminal"))
        desktop.assertIsNotEnabled()
        text("System usage").assertIsNotEnabled()
        tag("computer-detail").assertIsDisplayed()
    }

    @Test
    fun sharedComputerDetailStrictlyHidesOwnerManagementControls() {
        mountHub(
            computers = buildModel(StubDirectoryService(listOf(sharedDevice()))),
            initialComputerId = "dev-shared",
        )

        assertDisplayed(
            tag("computer-detail"),
            text("Shared with you"),
            tag("computer-agent-access-row"),
            text("Connections"),
        )
        assertMissing(
            text("Mac permissions"),
            tag("computer-update-button"),
            tag("computer-sharing-row"),
            tag("computer-rename-row"),
            tag("computer-delete-row"),
        )
    }

    @Test
    fun unlimitedCloudConcurrencyHidesAvailableBarBusyCalloutAndManageLimit() {
        mountHub(
            computers =
                buildModel(
                    StubDirectoryService(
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
                ),
            isWorkspaceAdmin = true,
        )

        assertDisplayed(
            tag("cloud-computers-section"),
            text("Working for you"),
            text("Other members"),
        )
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
                    StubDirectoryService(
                        listHandler = {
                            throw ApiFailure.Http(403, "FORBIDDEN", "Access denied", null)
                        },
                    ),
                ),
            isWorkspaceAdmin = true,
            startupRecovery = { Text("Workspace startup recovery") },
        )

        text("Workspace startup recovery").assertIsDisplayed()
        assertMissing(
            tag("cloud-computers-section"),
            tag("cloud-manage-limit"),
            text("Couldn’t load computers"),
        )
    }

    @Test
    fun transientCloudRefreshFailurePreservesManageLimitAndSurfacesNotice() {
        var cloudAttempts = 0
        val invalidations =
            MutableSharedFlow<RemoteDeviceRealtimeInvalidation>(extraBufferCapacity = 4)
        mountHub(
            computers =
                buildModel(
                    service =
                        StubDirectoryService(
                            usageHandler = {
                                cloudAttempts++
                                if (cloudAttempts == 1) {
                                    CloudComputersUsage(
                                        limit = 4,
                                        active = 1,
                                        available = 3,
                                        memberUsage =
                                            listOf(CloudComputersMemberUsage("user-1", "You", 1)),
                                    )
                                } else {
                                    throw IOException("transient failure")
                                }
                            },
                        ),
                    realtimeInvalidations = invalidations,
                ),
            isWorkspaceAdmin = true,
        )
        tag("cloud-manage-limit").assertIsDisplayed()

        compose.runOnIdle {
            invalidations.tryEmit(RemoteDeviceRealtimeInvalidation(cloudUsage = true))
        }

        assertDisplayed(
            tag("cloud-manage-limit"),
            text("Couldn’t refresh cloud computer status. Showing the last loaded status."),
        )
    }

    @Test
    fun sharingSheetFiltersRemovedMembersOutOfSelectionAndSubmission() {
        val service =
            StubDirectoryService(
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
        val model = buildModel(service)
        mountHub(computers = model)

        tag(computerRowKey("dev-owned")).performClick()
        tag("computer-sharing-row").performScrollTo().performClick()

        // Initially unchanged: Save stays disabled even though removed-member is absent.
        text("Save").assertIsNotEnabled()

        // Unchecking the only remaining org member leaves zero valid recipients -> Save disabled.
        text("Alice").performClick()
        text("Save").assertIsNotEnabled()

        // Selecting Bob submits only valid current org members (without removed-member).
        text("Bob").performClick()
        text("Save").assertIsEnabled().performClick()
        compose.waitForIdle()

        assertEquals(1, service.reverifyCalls)
        assertEquals(
            listOf("dev-owned" to RemoteDeviceSharingAudience.Members(listOf("user-3"))),
            service.sharingCalls,
        )
    }

    @Test
    fun formatRemoteDeviceDurationFormatsDaysHoursAndMinutes() {
        assertEquals("1 minute", formatRemainingDuration(Locale.US, 10.seconds))
        assertEquals("45 minutes", formatRemainingDuration(Locale.US, 45.minutes))
        assertEquals(
            "2 hours, 30 minutes",
            formatRemainingDuration(Locale.US, 2.hours + 30.minutes),
        )
        assertEquals("1 day, 2 hours", formatRemainingDuration(Locale.US, 26.hours))
    }

    @Test
    fun cloudPartialFailureKeepsActiveChatsVisibleAndConnectionsKeepSegmentedGap() {
        val multiConnDevice =
            ownedDevice()
                .copy(
                    connections =
                        listOf(
                            RemoteDeviceConnectionInfo(
                                "host-1",
                                "Studio Primary",
                                "2026-12-18T11:30:00Z",
                            ),
                            RemoteDeviceConnectionInfo(
                                "host-2",
                                "Studio Backup",
                                "2026-12-18T11:00:00Z",
                            ),
                        ),
                )
        val chatsState =
            activeChatsState(
                testConfirmedChat(
                    id = "chat-partial",
                    title = "Running deploy",
                    sortAt = "2026-12-18T12:00:00Z",
                    createdAt = "2026-12-18T11:00:00Z",
                ),
            )
        val model =
            buildModel(
                StubDirectoryService(
                    devices = listOf(multiConnDevice),
                    usageHandler = { throw ApiFailure.Http(403, "FORBIDDEN", "denied", null) },
                ),
            )
        mountHub(computers = model, chatsState = chatsState, isWorkspaceAdmin = true)

        assertDisplayed(tag("cloud-load-failed"), text("My active chats"))
        tag("cloud-active-chat-chat-partial")
            .assertIsDisplayed()
            .assertTextContains("Running deploy")
        assertMissing(text("\uFFFD", substring = true))
        scrollDirectory(hasTestTag(computerRowKey("dev-owned")))
        tag(computerRowKey("dev-owned")).assertIsDisplayed().performClick()
        assertMissing(text("\uFFFD", substring = true))

        tag("computer-connection-host-1").performScrollTo().assertIsDisplayed()
        tag("computer-connection-host-2").performScrollTo().assertIsDisplayed()
        val firstBounds = tag("computer-connection-host-1").bounds()
        val secondBounds = tag("computer-connection-host-2").bounds()
        // Segmented rows keep ListItemDefaults.SegmentedGap (2dp) between adjacent connection
        // cards.
        assertTrue(secondBounds.top.value - firstBounds.bottom.value >= 1.5f)
    }

    @Test
    fun allSearchShowsOwnershipAndAccessSummaryForOwnedAndSharedComputers() {
        mountHub(
            computers = buildModel(StubDirectoryService(listOf(ownedDevice(), sharedDevice()))),
            initialType = WorkspaceSearchType.All,
        )
        tag("chat_search_query").focus(assertSuccess = false).performTextInput("Mac")

        text("Mac Studio").assertIsDisplayed().assertTextContains("Ask each time", substring = true)
        text("Shared Build Mac")
            .assertIsDisplayed()
            .assertTextContains("Shared with you · Ask each time", substring = true)
    }

    @Test
    fun updateActionRequiresConfirmedOnlineAndUsesSharedDialogForUnavailableProbe() =
        compose.withKeyboardInput {
            val presenceGate = CompletableDeferred<RemoteDeviceHostPresence>()
            mountHub(
                computers =
                    buildModel(
                        StubDirectoryService(hostPresenceHandler = { presenceGate.await() }),
                    ),
                initialComputerId = "dev-owned",
            )

            // While host presence is Checking, remote Update stays disabled to avoid a false
            // offline notice.
            tag("computer-update-button").assertIsDisplayed().assertIsNotEnabled()

            // Unconfirmed presence (503) uses the single-action informational dialog with
            // non-question title instead of claiming the computer is online for remote update.
            presenceGate.completeExceptionally(ApiFailure.Http(503, null, "Unavailable", null))
            tag("computer-update-button").assertIsEnabled().performClick()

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
            mountHub(initialComputerId = "dev-owned", actionsEnabled = { actionsEnabled.value })

            tag("computer-update-button").assertIsEnabled().performClick()

            assertDisplayed(
                text("Update Mac Studio?"),
                text("Active sessions on this computer may briefly interrupt while it restarts."),
            )
            dialogText("Update").assertIsEnabled()

            compose.runOnIdle { actionsEnabled.value = false }
            dialogText("Update").assertIsNotEnabled()

            compose.runOnIdle { actionsEnabled.value = true }
            dialogText("Cancel").performClick()
            tag("computer-update-button").assertIsFocused()
        }

    @Test
    fun missingComputerDetailShowsDedicatedUnavailableNotice() {
        mountHub(initialComputerId = "dev-missing")

        text("This computer is unavailable.").assertIsDisplayed()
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
        compose.runOnIdle { expiries.value = listOf(fakeNow + 1.hours) }
        compose.waitForIdle()
        assertEquals(Instant.parse("2026-12-19T12:15:00Z"), observed)
        assertEquals(2, reads)
    }

    @Test
    fun phoneDetailPausesCatalogCloudRefreshAndDoesNotLeakFailureToAnotherComputer() {
        var cloudCalls = 0
        val updateGate = CompletableDeferred<Unit>()
        val invalidations =
            MutableSharedFlow<RemoteDeviceRealtimeInvalidation>(extraBufferCapacity = 4)
        val devA = ownedDevice().copy(id = "dev-a", displayName = "Mac Alpha")
        val devB =
            ownedDevice()
                .copy(
                    id = "dev-b",
                    displayName = "Mac Beta",
                    connections =
                        listOf(
                            RemoteDeviceConnectionInfo(
                                "host-2",
                                "Mac Beta Desktop",
                                "2026-12-18T11:30:00Z",
                            ),
                        ),
                )
        val model =
            buildModel(
                service =
                    StubDirectoryService(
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
        compose.runOnIdle {
            invalidations.tryEmit(RemoteDeviceRealtimeInvalidation(cloudUsage = true))
        }
        compose.waitForIdle()
        assertEquals(1, cloudCalls)

        // Start a remote update on Mac Alpha, navigate back to catalog, fail it, then open Mac
        // Beta. Returning to catalog refreshes cloud status, and Mac Beta must not show Mac Alpha's
        // failure snackbar.
        tag("computer-update-button").performClick()
        dialogText("Update").performClick()
        desc("Back").performClick()
        compose.waitForIdle()
        assertEquals(2, cloudCalls)

        updateGate.completeExceptionally(ApiFailure.Http(409, null, "Offline", null))

        scrollDirectory(hasTestTag(computerRowKey(devB.id)))
        tag(computerRowKey(devB.id)).performClick()
        assertDisplayed(
            tag("computer-detail"),
            node(hasText("Mac Beta") and hasAnyAncestor(hasTestTag("computer-detail"))),
        )
        assertMissing(text("Computer is offline or already updated."))
    }
}
