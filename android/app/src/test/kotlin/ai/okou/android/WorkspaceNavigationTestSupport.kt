package ai.okou.android

import ai.okou.android.artifacts.*
import ai.okou.android.chat.*
import ai.okou.android.chat.RemoteDevicePolicyAction as PolicyAction
import ai.okou.android.remotedevices.*
import ai.okou.android.remotedevices.RemoteDeviceConnectionInfo as ConnectionInfo
import ai.okou.android.state.WorkflowsRoute as Route
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.SemanticsNodeInteraction as Node
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.unit.*
import androidx.lifecycle.ViewModelStore
import androidx.navigationevent.*
import org.junit.Assert.*

internal class PredictiveBackGesture(private val compose: AndroidComposeTestRule<*, MainActivity>) {
    private val input = DirectNavigationEventInput()

    init {
        compose.runOnIdle { compose.activity.navigationEventDispatcher.addInput(input) }
    }

    fun start(edge: Int = NavigationEvent.EDGE_LEFT, progress: Float = 0.8f): Unit =
        compose.runOnIdle {
            input.backStarted(NavigationEvent(swipeEdge = edge))
            input.backProgressed(NavigationEvent(swipeEdge = edge, progress = progress))
        }

    fun assertSlides(page: Node, edge: Int = NavigationEvent.EDGE_LEFT, progress: Float = 0.8f) {
        val initial = page.bounds()
        start(edge, progress)
        val dragged = page.bounds()
        val moved =
            when (edge) {
                NavigationEvent.EDGE_RIGHT -> dragged.left < initial.left
                else -> dragged.left > initial.left
            }
        val message = "Expected the current page to slide horizontally from $initial, saw $dragged"
        assertTrue(message, moved)
        assertEquals(initial.width.value, dragged.width.value, 0.5f)
    }

    fun assertContracts(page: Node, edge: Int = NavigationEvent.EDGE_LEFT) {
        val initial = page.fetchSemanticsNode().boundsInRoot
        start(edge)
        val dragged = page.fetchSemanticsNode().boundsInRoot
        val diagnostic = "Expected the search toolbar to contract from $initial, saw $dragged"
        assertTrue(diagnostic, dragged.width < initial.width)
    }

    fun cancel() = compose.runOnIdle { input.backCancelled() }

    fun commit() = compose.runOnIdle { input.backCompleted() }
}

internal fun testOuterStack(
    screen: WorkspaceScreen,
    wf: Route = Route(),
    search: Boolean = false,
    wsDepth: Int = 0,
    direct: Boolean = false,
    fromWf: Boolean = false,
) =
    buildOuterBackStack(
        screen = screen,
        workflowRoute = wf,
        workflowOriginSearchOpen = false,
        searchOpen = search,
        workflowDepth = 1,
        workspaceDepth = wsDepth,
        settingsReturnDirectly = direct,
        chatFromWorkflows = fromWf,
        wide = false,
    )

internal fun AndroidComposeTestRule<*, ComponentActivity>.withForwardedChatArtifactResources(
    wide: Boolean,
    configureApi: (ChatListApiFixture, ArtifactApiFixture) -> Unit,
    extraContent: (@Composable () -> Unit)? = null,
    verify: (ArtifactApiFixture) -> Unit,
) {
    ChatListApiFixture().use { api ->
        val artifacts = ArtifactApiFixture(api)
        configureApi(api, artifacts)
        val originRun = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
        val forwardedPart =
            """{"type":"chat_thread","threadId":"$CHAT_IN_PROJECT","titleSnapshot":"Origin chat","runId":"$originRun"}"""
        val payload = promptPartsPayload(forwardedPart)
        val launch = testHistoryEvent(HISTORY_RUN, 1, type = "input.prompt", payload = payload)
        val transcript = projectEvents(launch)
        val store = ViewModelStore()
        try {
            val model = runOnUiThread {
                store.testModel {
                    ArtifactCatalogModel(api.service.artifacts) {
                        throw AssertionError(it)
                    }
                }
            }
            setOkouContent {
                val resources: @Composable () -> Unit = {
                    ChatResourcesScreen(
                        model = model,
                        threadId = CHAT_PERSONAL,
                        wide = wide,
                        onClose = {},
                        history =
                            ConversationUiState(transcript = transcript, phase = HistoryPhase.Ready)
                                .resourceHistory(onOpenWorkflow = null),
                        resourceFocusKey = null,
                        availableRelatedChats = mapOf(CHAT_IN_PROJECT to "Origin chat"),
                        actions = rememberArtifactPreviewActions(onSource = {}),
                        onResourceFocusTaken = {},
                        onOpenLink = { _, _ -> },
                    )
                }
                if (extraContent == null) resources()
                else
                    Column(Modifier.fillMaxSize()) {
                        Box(Modifier.weight(1f).fillMaxWidth()) { resources() }
                        extraContent()
                    }
            }
            verify(artifacts)
        } finally {
            runOnUiThread { store.clear() }
        }
    }
}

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
