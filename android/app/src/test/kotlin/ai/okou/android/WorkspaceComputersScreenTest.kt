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
import android.graphics.Insets
import android.view.WindowInsets
import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.Density
import java.io.IOException
import java.util.Locale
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
@Config(sdk = [35], application = TestOkouApplication::class)
class RemoteDeviceDurationTest {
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
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h900dp", application = TestOkouApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WorkspaceComputersScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private class StubDirectoryService(
        private val devices: List<RemoteDeviceItem> = emptyList(),
        private val listHandler: (suspend () -> List<RemoteDeviceItem>)? = null,
        private val hostPresenceHandler: (suspend (String) -> RemoteDeviceHostPresence)? = null,
        private val usage: CloudComputersUsage =
            CloudComputersUsage(
                limit = 2,
                active = 2,
                available = 0,
                memberUsage =
                    listOf(
                        CloudComputersMemberUsage("user-1", "You", 2),
                    ),
            ),
        private val usageHandler: (suspend () -> CloudComputersUsage)? = null,
        private val releases: RemoteDeviceReleasesInfo =
            RemoteDeviceReleasesInfo(desktop = "2.0.0"),
        private val members: List<WorkspaceMemberSummary> =
            listOf(
                WorkspaceMemberSummary("user-2", "bob@okou.ai", "Bob", "Lee", "", false),
            ),
        private val updateHandler: (suspend (String, String) -> Unit)? = null,
    ) : RemoteDeviceDirectoryService {
        var reverifyCalls = 0
        val accessCalls = mutableListOf<RemoteDevicePolicyChoice>()
        val sharingCalls = mutableListOf<Pair<String, RemoteDeviceSharingAudience>>()

        override suspend fun listDevices(): List<RemoteDeviceItem> =
            listHandler?.invoke() ?: devices

        override suspend fun releases(): RemoteDeviceReleasesInfo = releases

        override suspend fun hostPresence(hostId: String): RemoteDeviceHostPresence =
            hostPresenceHandler?.invoke(hostId)
                ?: RemoteDeviceHostPresence(
                    RemoteDeviceHostLiveState.Online,
                    "2026-12-18T12:00:00Z",
                )

        override suspend fun orgMembers(): List<WorkspaceMemberSummary> = members

        override suspend fun cloudComputersUsage(): CloudComputersUsage =
            usageHandler?.invoke() ?: usage

        override suspend fun reverify() {
            reverifyCalls++
        }

        override suspend fun setServiceAccess(
            deviceId: String,
            target: RemoteDeviceAccessTarget,
            choice: RemoteDevicePolicyChoice,
        ) {
            accessCalls += choice
        }

        override suspend fun setSharing(
            deviceId: String,
            audience: RemoteDeviceSharingAudience,
        ) {
            sharingCalls += deviceId to audience
        }

        override suspend fun renameDevice(deviceId: String, displayName: String): String =
            displayName

        override suspend fun deleteDevice(deviceId: String) = Unit

        override suspend fun updateDevice(deviceId: String, currentVersion: String) {
            updateHandler?.invoke(deviceId, currentVersion)
        }
    }

    private fun sharedDevice() =
        ownedDevice()
            .copy(
                id = "dev-shared",
                displayName = "Shared Build Mac",
                sharedWithMe = true,
            )

    @Test
    fun catalogShowsCloudComputersBusyCalloutActiveChatsQuotaAndDevices() {
        val model = buildModel(StubDirectoryService(listOf(ownedDevice(), sharedDevice())))
        val activeChat =
            ConfirmedChat(
                id = "chat-active",
                title = "Deploy build",
                sortAt = "2026-12-18T12:00:00Z",
                createdAt = "2026-12-18T11:00:00Z",
                updatedAt = "2026-12-18T12:00:00Z",
                pinnedAt = null,
                archived = false,
                renamedAt = null,
            )
        val archivedActiveChat =
            ConfirmedChat(
                id = "chat-archived-active",
                title = "Archived run",
                sortAt = "2026-12-18T11:55:00Z",
                createdAt = "2026-12-18T11:00:00Z",
                updatedAt = "2026-12-18T11:55:00Z",
                pinnedAt = null,
                archived = true,
                renamedAt = null,
            )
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
        compose.setContent {
            OkouTheme(false) {
                WorkspaceHubStandalone(
                    initialType = WorkspaceSearchType.Computers,
                    chatsState = chatsState,
                    computers = model,
                    currentUserId = "user-1",
                    computerLimit = 5,
                    isWorkspaceAdmin = true,
                )
            }
        }
        compose.waitForIdle()

        // iOS order: the person's computers, those shared with them, then the cloud card.
        compose.onNodeWithText("1 / 5").assertIsDisplayed()
        compose
            .onNodeWithTag("computers-directory")
            .performScrollToNode(hasTestTag("cloud-active-chat-chat-active"))
        val shared = compose.onNodeWithTag(computerRowKey("dev-shared")).getUnclippedBoundsInRoot()
        val cloud = compose.onNodeWithTag("cloud-computers-section").getUnclippedBoundsInRoot()
        assertTrue(cloud.top > shared.bottom)
        compose.onNodeWithText("Okou Cloud Computers").assertIsDisplayed()
        compose.onNodeWithTag("cloud-manage-limit").assertIsDisplayed()
        compose.onNodeWithTag("cloud-busy-callout").assertIsDisplayed()
        compose
            .onNodeWithTag("cloud-active-chat-chat-active")
            .assertIsDisplayed()
            .assertTextContains("Deploy build")
        compose.onNodeWithTag("cloud-active-chat-chat-archived-active").assertDoesNotExist()
        compose
            .onNodeWithTag("computers-directory")
            .performScrollToNode(hasTestTag("cloud-scope-hint"))

        compose
            .onNodeWithTag("computers-directory")
            .performScrollToNode(hasTestTag(computerRowKey("dev-owned")))
        compose.onNodeWithText("Connect").assertIsDisplayed()
        compose
            .onNodeWithTag(computerRowKey("dev-owned"))
            .assertIsDisplayed()
            .assertTextContains("Mac Studio")
            .assertTextContains("Update available")
        compose
            .onNodeWithTag("computers-directory")
            .performScrollToNode(hasTestTag(computerRowKey("dev-shared")))
        compose
            .onNodeWithTag(computerRowKey("dev-shared"))
            .assertIsDisplayed()
            .assertTextContains("Shared Build Mac")
            .assertTextContains("Shared with me", substring = true)
    }

    @Test
    fun theListStartsAtTheComputersWhenTheyArriveAfterTheCloudCard() {
        val directory = CompletableDeferred<List<RemoteDeviceItem>>()
        val model = buildModel(StubDirectoryService(listHandler = { directory.await() }))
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
        directory.complete(List(6) { ownedDevice().copy(id = "dev-$it", displayName = "Mac $it") })
        compose.waitForIdle()
        compose.onNodeWithText("My computers").assertIsDisplayed()
        compose.onNodeWithTag(computerRowKey("dev-0")).assertIsDisplayed()
    }

    @Test
    fun connectWaitsForWorkspaceReadinessInEmptyAndPopulatedDirectories() {
        val ready = mutableStateOf(false)
        var devices = emptyList<RemoteDeviceItem>()
        val model = buildModel(StubDirectoryService(listHandler = { devices }))
        compose.setContent {
            OkouTheme(false) {
                WorkspaceHubStandalone(
                    initialType = WorkspaceSearchType.Computers,
                    computers = model,
                    currentUserId = "user-1",
                    actionsEnabled = ready.value,
                    computerLimit = if (ready.value) 1 else null,
                )
            }
        }

        val directory = compose.onNodeWithTag("computers-directory")
        directory.performScrollToNode(hasText("Connect a computer"))
        compose.onNodeWithText("Connect a computer").assertIsNotEnabled()
        compose.runOnIdle {
            devices = listOf(ownedDevice())
            model.onExternalChange()
        }
        directory.performScrollToNode(hasText("Connect"))
        compose.onNodeWithText("Connect").assertIsNotEnabled()

        compose.runOnIdle { ready.value = true }
        compose.onNodeWithText("Connect").assertIsEnabled().performClick()
        compose
            .onNodeWithText("You’ve reached the computer limit", substring = true)
            .assertIsDisplayed()
    }

    @Test
    fun scopeFilterHidesCloudCardAndShowsSharedEmptyRecovery() {
        val model = buildModel(StubDirectoryService(listOf(ownedDevice())))
        compose.setContent {
            OkouTheme(false) {
                WorkspaceHubStandalone(
                    initialType = WorkspaceSearchType.Computers,
                    computers = model,
                    currentUserId = "user-1",
                    isWorkspaceAdmin = false,
                )
            }
        }
        compose.waitForIdle()

        compose.onNodeWithTag("cloud-manage-limit").assertDoesNotExist()
        compose.onNodeWithText("Connect").assertExists()
        compose.onNodeWithTag("computers_scope_filter").performClick()
        compose.onNodeWithText("Shared with me").performClick()
        compose.waitForIdle()

        compose.onNodeWithTag("cloud-computers-section").assertDoesNotExist()
        compose.onNodeWithText("No shared computers").assertIsDisplayed()
        compose.onNodeWithText("Connect your first computer").assertDoesNotExist()
        compose.onNodeWithText("Connect a computer").assertDoesNotExist()
        compose.onNodeWithText("Connect").assertDoesNotExist()
        compose.onNodeWithText("Show all computers").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("cloud-computers-section").assertIsDisplayed()
    }

    @Test
    fun ownedComputerDetailExposesUpdatesSharingAndManagement() {
        val model = buildModel(StubDirectoryService(listOf(ownedDevice())))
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

        compose.onNodeWithTag("computer-detail").assertIsDisplayed()
        compose.onNodeWithText("Mac permissions").assertDoesNotExist()
        compose.onNodeWithTag("computer-update-button").assertIsDisplayed()
        compose.onNodeWithTag("computer-agent-access-row").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("computer-stop-network").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("computer-sharing-row").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Rename computer").assertDoesNotExist()
        compose.onNodeWithTag("computer-manage").performClick()
        compose.onNodeWithText("Rename computer").assertIsDisplayed()
        compose.onNodeWithText("Delete computer").assertIsDisplayed()
    }

    @Test
    fun agentAccessIsGrantedOnlyAfterItsScopeIsConfirmed() {
        val service = StubDirectoryService(listOf(ownedDevice()))
        val model = buildModel(service)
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
        compose.onNodeWithTag("computer-agent-access-row").performScrollTo().performClick()
        compose.onNodeWithText("Allow for 1 hour").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Allow agent access?").assertIsDisplayed()
        compose.onNodeWithText("Block access").assertDoesNotExist()
        assertTrue(service.accessCalls.isEmpty())

        // Another duration returns to the choices with nothing granted.
        compose.onNodeWithText("Choose a different duration").performClick()
        compose.onNodeWithText("Allow for 24 hours").performClick()
        assertTrue(service.accessCalls.isEmpty())
        compose.onNodeWithTag("computer-access-confirm").performClick()
        compose.waitForIdle()
        assertEquals(1, service.accessCalls.size)
        assertTrue(service.accessCalls.single() is RemoteDevicePolicyChoice.Allow)
        compose.onNodeWithTag("computer-access-sheet").assertDoesNotExist()

        // Taking access away asks nothing more.
        compose.onNodeWithTag("computer-agent-access-row").performScrollTo().performClick()
        compose.onNodeWithText("Block access").performClick()
        compose.waitForIdle()
        assertEquals(RemoteDevicePolicyChoice.Deny, service.accessCalls.last())
        compose.onNodeWithTag("computer-access-sheet").assertDoesNotExist()
    }

    @Test
    fun aComputersCardStartsItsSessionsInPlace() {
        val device =
            ownedDevice()
                .copy(
                    supportsTunnelV3 = true,
                    serviceSessions = true,
                    connections =
                        listOf(
                            RemoteDeviceConnectionInfo(
                                "host-1",
                                "Studio",
                                null,
                                supportsTerminal = true,
                                supportsRemoteDesktop = true,
                            ),
                        ),
                )
        val model = buildModel(StubDirectoryService(listOf(device)))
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
        val desktop = compose.onNodeWithText("Desktop").assertIsDisplayed().assertIsEnabled()
        val terminal = compose.onNodeWithText("Terminal").assertIsDisplayed().assertIsEnabled()
        assertEquals(
            desktop.getUnclippedBoundsInRoot().top.value,
            terminal.getUnclippedBoundsInRoot().top.value,
            1f,
        )
        terminal.performClick()
        compose.onNodeWithText("Reconnect").assertIsDisplayed()
        compose.onNodeWithTag("computer-detail").assertDoesNotExist()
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
        val screenPresence = CompletableDeferred<RemoteDeviceHostPresence>()
        val service =
            StubDirectoryService(
                devices = listOf(device),
                hostPresenceHandler = { host ->
                    if (host == "shell") {
                        RemoteDeviceHostPresence(RemoteDeviceHostLiveState.Online)
                    } else {
                        screenPresence.await()
                    }
                },
            )
        val model = buildModel(service)
        compose.setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(LocalDensity.current.density, 1.35f),
            ) {
                OkouTheme(false) {
                    WorkspaceHubStandalone(
                        initialType = WorkspaceSearchType.Computers,
                        computers = model,
                        initialComputerId = device.id,
                        currentUserId = "user-1",
                    )
                }
            }
        }
        compose.onNodeWithTag("computer-detail").assertIsDisplayed()
        val desktop = compose.onNodeWithText("Desktop").assertIsDisplayed().assertIsNotEnabled()
        val terminal = compose.onNodeWithText("Terminal").assertIsDisplayed().assertIsEnabled()
        assertTrue(
            terminal.getUnclippedBoundsInRoot().top >= desktop.getUnclippedBoundsInRoot().bottom,
        )
        // Once its host is known to be away, the session is not offered at all.
        screenPresence.complete(RemoteDeviceHostPresence(RemoteDeviceHostLiveState.Offline))
        compose.waitForIdle()
        desktop.assertDoesNotExist()
        terminal.performClick()
        // A directory without a session backend keeps failed connection recovery in the viewer.
        compose.onNodeWithText("Reconnect").assertIsDisplayed()
        compose.onNode(hasAnyAncestor(isDialog()) and hasText("Terminal")).assertIsDisplayed()
        fun dispatchIme(visible: Boolean) {
            compose.runOnIdle {
                val decor = checkNotNull(ShadowDialog.getLatestDialog().window).decorView
                val ime = WindowInsets.Type.ime()
                val insets = if (visible) Insets.of(0, 0, 0, 240) else Insets.NONE
                decor.dispatchApplyWindowInsets(
                    WindowInsets.Builder().setInsets(ime, insets).setVisible(ime, visible).build(),
                )
            }
        }

        val back = compose.onNode(hasContentDescription("Back") and hasAnyAncestor(isDialog()))
        dispatchIme(true)
        back.performClick()
        compose.onNodeWithText("Reconnect").assertIsDisplayed()
        dispatchIme(false)
        back.performClick()
        compose.onNodeWithText("Reconnect").assertDoesNotExist()
        terminal.assertIsDisplayed()
        compose.onNodeWithTag("computer-detail").assertIsDisplayed()
    }

    @Test
    fun sharedComputerDetailStrictlyHidesOwnerManagementControls() {
        val model = buildModel(StubDirectoryService(listOf(sharedDevice())))
        compose.setContent {
            OkouTheme(false) {
                WorkspaceHubStandalone(
                    initialType = WorkspaceSearchType.Computers,
                    computers = model,
                    initialComputerId = "dev-shared",
                    currentUserId = "user-1",
                )
            }
        }
        compose.waitForIdle()

        compose.onNodeWithTag("computer-detail").assertIsDisplayed()
        compose.onAllNodesWithText("Shared with me").onFirst().assertIsDisplayed()
        compose.onNodeWithText("Mac permissions").assertDoesNotExist()
        compose.onNodeWithTag("computer-agent-access-row").assertIsDisplayed()
        compose.onNodeWithText("Connection details").performScrollTo().assertIsDisplayed()

        compose.onNodeWithTag("computer-update-button").assertDoesNotExist()
        compose.onNodeWithTag("computer-sharing-row").assertDoesNotExist()
        compose.onNodeWithTag("computer-manage").assertDoesNotExist()
    }

    @Test
    fun unlimitedCloudConcurrencyHidesAvailableBarBusyCalloutAndManageLimit() {
        val model =
            buildModel(
                StubDirectoryService(
                    devices = listOf(ownedDevice()),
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
        compose.setContent {
            OkouTheme(false) {
                WorkspaceHubStandalone(
                    initialType = WorkspaceSearchType.Computers,
                    computers = model,
                    currentUserId = "user-1",
                    isWorkspaceAdmin = true,
                )
            }
        }
        compose.waitForIdle()

        compose.onNodeWithTag("cloud-computers-section").assertIsDisplayed()
        compose.onNodeWithText("Working for you").assertIsDisplayed()
        compose.onNodeWithText("Other members").assertIsDisplayed()
        compose.onNodeWithText("Available now").assertDoesNotExist()
        compose.onNodeWithText("-1").assertDoesNotExist()
        compose.onNodeWithTag("cloud-concurrency-bar").assertDoesNotExist()
        compose.onNodeWithTag("cloud-busy-callout").assertDoesNotExist()
        compose.onNodeWithTag("cloud-manage-limit").assertDoesNotExist()
    }

    @Test
    fun startupRecoveryHidesCloudComputersSection() {
        val failingModel =
            buildModel(
                service =
                    StubDirectoryService(
                        listHandler = {
                            throw ApiFailure.Http(403, "FORBIDDEN", "Access denied", null)
                        },
                    ),
            )
        compose.setContent {
            OkouTheme(false) {
                WorkspaceHubStandalone(
                    initialType = WorkspaceSearchType.Computers,
                    computers = failingModel,
                    currentUserId = "user-1",
                    isWorkspaceAdmin = true,
                    startupRecovery = { Text("Workspace startup recovery") },
                )
            }
        }
        compose.waitForIdle()

        compose.onNodeWithText("Workspace startup recovery").assertIsDisplayed()
        compose.onNodeWithTag("cloud-computers-section").assertDoesNotExist()
        compose.onNodeWithTag("cloud-manage-limit").assertDoesNotExist()
        compose.onNodeWithText("Couldn’t load computers").assertDoesNotExist()
    }

    @Test
    fun transientCloudRefreshFailurePreservesManageLimitAndSurfacesNotice() {
        var cloudAttempts = 0
        val invalidations =
            MutableSharedFlow<RemoteDeviceRealtimeInvalidation>(extraBufferCapacity = 4)
        val model =
            buildModel(
                service =
                    StubDirectoryService(
                        devices = listOf(ownedDevice()),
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
            )
        compose.setContent {
            OkouTheme(false) {
                WorkspaceHubStandalone(
                    initialType = WorkspaceSearchType.Computers,
                    computers = model,
                    currentUserId = "user-1",
                    isWorkspaceAdmin = true,
                )
            }
        }
        compose.waitForIdle()
        compose.onNodeWithTag("cloud-manage-limit").assertIsDisplayed()

        compose.runOnIdle {
            invalidations.tryEmit(RemoteDeviceRealtimeInvalidation(cloudUsage = true))
        }
        compose.waitForIdle()

        compose.onNodeWithTag("cloud-manage-limit").assertIsDisplayed()
        compose
            .onNodeWithText(
                "Couldn’t refresh cloud computer status. Showing the last loaded status.",
            )
            .assertIsDisplayed()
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

        compose.onNodeWithTag(computerRowKey("dev-owned")).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("computer-sharing-row").performScrollTo().performClick()
        compose.waitForIdle()

        // Initially unchanged: Save stays disabled even though removed-member is absent.
        compose.onNodeWithText("Save").assertIsNotEnabled()

        // Unchecking the only remaining org member leaves zero valid recipients -> Save disabled.
        compose.onNodeWithText("Alice").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Save").assertIsNotEnabled()

        // Selecting Bob submits only valid current org members (without removed-member).
        compose.onNodeWithText("Bob").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Save").assertIsEnabled().performClick()
        compose.waitForIdle()

        assertEquals(1, service.reverifyCalls)
        assertEquals(
            listOf("dev-owned" to RemoteDeviceSharingAudience.Members(listOf("user-3"))),
            service.sharingCalls,
        )
    }

    @Test
    fun cloudPartialFailureKeepsActiveChatsVisible() {
        val activeChat =
            ConfirmedChat(
                id = "chat-partial",
                title = "Running deploy",
                sortAt = "2026-12-18T12:00:00Z",
                createdAt = "2026-12-18T11:00:00Z",
                updatedAt = "2026-12-18T12:00:00Z",
                pinnedAt = null,
                archived = false,
                renamedAt = null,
            )
        val chatsState =
            ChatListUiState(
                confirmedAt = 1,
                threads = listOf(activeChat),
                threadsByRecency = listOf(activeChat),
                indicators =
                    Indicators(
                        threads = mapOf("chat-partial" to IndicatorsThreadsValue.ACTIVE),
                        unreadAt = emptyMap(),
                    ),
            )
        val model =
            buildModel(
                StubDirectoryService(
                    devices = listOf(ownedDevice()),
                    usageHandler = { throw ApiFailure.Http(403, "FORBIDDEN", "denied", null) },
                ),
            )
        compose.setContent {
            OkouTheme(false) {
                WorkspaceHubStandalone(
                    initialType = WorkspaceSearchType.Computers,
                    chatsState = chatsState,
                    computers = model,
                    currentUserId = "user-1",
                    isWorkspaceAdmin = true,
                )
            }
        }
        compose.waitForIdle()

        compose.onNodeWithTag("cloud-load-failed").assertIsDisplayed()
        compose.onNodeWithText("My active chats").assertIsDisplayed()
        compose
            .onNodeWithTag("cloud-active-chat-chat-partial")
            .assertIsDisplayed()
            .assertTextContains("Running deploy")
        compose.onNodeWithText("\uFFFD", substring = true).assertDoesNotExist()
        compose
            .onNodeWithTag("computers-directory")
            .performScrollToNode(hasTestTag(computerRowKey("dev-owned")))
        compose.onNodeWithTag(computerRowKey("dev-owned")).assertIsDisplayed().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("\uFFFD", substring = true).assertDoesNotExist()
    }

    @Test
    fun allSearchShowsOwnershipAndAccessSummaryForOwnedAndSharedComputers() {
        val model = buildModel(StubDirectoryService(listOf(ownedDevice(), sharedDevice())))
        compose.setContent {
            OkouTheme(false) {
                WorkspaceHubStandalone(
                    initialType = WorkspaceSearchType.All,
                    computers = model,
                    currentUserId = "user-1",
                )
            }
        }
        compose.waitForIdle()
        compose
            .onNodeWithTag("chat_search_query")
            .performSemanticsAction(SemanticsActions.RequestFocus)
            .performTextInput("Mac")
        compose.waitForIdle()

        compose
            .onNodeWithText("Mac Studio")
            .assertIsDisplayed()
            .assertTextContains("Ask every time", substring = true)
        compose
            .onNodeWithText("Shared Build Mac")
            .assertIsDisplayed()
            .assertTextContains("Shared with me · Ask every time", substring = true)
    }

    @Test
    fun updateActionRequiresConfirmedOnlineAndUsesSharedDialogForUnavailableProbe() =
        compose.withKeyboardInput {
            val presenceGate = CompletableDeferred<RemoteDeviceHostPresence>()
            val model =
                buildModel(
                    StubDirectoryService(
                        devices = listOf(ownedDevice()),
                        hostPresenceHandler = { presenceGate.await() },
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

            // While host presence is Checking, remote Update stays disabled to avoid a false
            // offline notice.
            compose.onNodeWithTag("computer-update-button").assertIsDisplayed().assertIsNotEnabled()

            // Unconfirmed presence (503) uses the single-action informational dialog with
            // non-question title instead of claiming the computer is online for remote update.
            presenceGate.completeExceptionally(ApiFailure.Http(503, null, "Unavailable", null))
            compose.waitForIdle()
            compose.onNodeWithTag("computer-update-button").assertIsEnabled().performClick()
            compose.waitForIdle()

            compose.onNodeWithText("Update Mac Studio").assertIsDisplayed()
            compose.onNodeWithText("Update Mac Studio?").assertDoesNotExist()
            compose.onNodeWithTag("computer-update-info-dialog").assertIsDisplayed()
            compose
                .onNodeWithText("This computer must be online to update remotely.")
                .assertIsDisplayed()
            compose.onNode(hasText("Cancel") and hasAnyAncestor(isDialog())).assertDoesNotExist()
            compose.onNode(hasText("Close") and hasAnyAncestor(isDialog())).performClick()
            compose.waitForIdle()
            compose.onNodeWithTag("computer-update-button").assertIsFocused()
        }

    @Test
    fun onlineUpdateUsesConfirmationDialogDisablesOnActionLossAndRestoresFocusOnCancel() =
        compose.withKeyboardInput {
            val actionsEnabled = mutableStateOf(true)
            val model = buildModel(StubDirectoryService(devices = listOf(ownedDevice())))
            compose.setContent {
                OkouTheme(false) {
                    WorkspaceHubStandalone(
                        initialType = WorkspaceSearchType.Computers,
                        computers = model,
                        initialComputerId = "dev-owned",
                        currentUserId = "user-1",
                        actionsEnabled = actionsEnabled.value,
                    )
                }
            }
            compose.waitForIdle()

            compose.onNodeWithTag("computer-update-button").assertIsEnabled().performClick()
            compose.waitForIdle()

            compose.onNodeWithText("Update Mac Studio?").assertIsDisplayed()
            compose
                .onNodeWithText(
                    "Active sessions on this computer may briefly interrupt while it restarts.",
                )
                .assertIsDisplayed()
            compose.onNode(hasText("Update") and hasAnyAncestor(isDialog())).assertIsEnabled()

            compose.runOnIdle { actionsEnabled.value = false }
            compose.waitForIdle()
            compose.onNode(hasText("Update") and hasAnyAncestor(isDialog())).assertIsNotEnabled()

            compose.runOnIdle { actionsEnabled.value = true }
            compose.waitForIdle()
            compose.onNode(hasText("Cancel") and hasAnyAncestor(isDialog())).performClick()
            compose.waitForIdle()
            compose.onNodeWithTag("computer-update-button").assertIsFocused()
        }

    @Test
    fun missingComputerDetailShowsDedicatedUnavailableNotice() {
        val model = buildModel(StubDirectoryService(devices = listOf(ownedDevice())))
        compose.setContent {
            OkouTheme(false) {
                WorkspaceHubStandalone(
                    initialType = WorkspaceSearchType.Computers,
                    computers = model,
                    initialComputerId = "dev-missing",
                    currentUserId = "user-1",
                )
            }
        }
        compose.waitForIdle()

        compose.onNodeWithText("This computer is unavailable.").assertIsDisplayed()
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
        assertEquals(1, cloudCalls)

        // Open Mac Alpha detail on phone: catalog is hidden, so cloud invalidations stay idle.
        compose
            .onNodeWithTag("computers-directory")
            .performScrollToNode(hasTestTag(computerRowKey(devA.id)))
        compose.onNodeWithTag(computerRowKey(devA.id)).performClick()
        compose.waitForIdle()
        compose.runOnIdle {
            invalidations.tryEmit(RemoteDeviceRealtimeInvalidation(cloudUsage = true))
        }
        compose.waitForIdle()
        assertEquals(1, cloudCalls)

        // Start a remote update on Mac Alpha, navigate back to catalog, fail it, then open Mac
        // Beta. Returning to catalog refreshes cloud status, and Mac Beta must not show Mac Alpha's
        // failure snackbar.
        compose.onNodeWithTag("computer-update-button").performClick()
        compose.waitForIdle()
        compose.onNode(hasText("Update") and hasAnyAncestor(isDialog())).performClick()
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitForIdle()
        assertEquals(2, cloudCalls)

        updateGate.completeExceptionally(ApiFailure.Http(409, null, "Offline", null))
        compose.waitForIdle()

        compose
            .onNodeWithTag("computers-directory")
            .performScrollToNode(hasTestTag(computerRowKey(devB.id)))
        compose.onNodeWithTag(computerRowKey(devB.id)).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("computer-detail").assertIsDisplayed()
        compose
            .onNode(hasText("Mac Beta") and hasAnyAncestor(hasTestTag("computer-detail")))
            .assertIsDisplayed()
        compose.onNodeWithText("Computer is offline or already updated.").assertDoesNotExist()
    }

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
}
