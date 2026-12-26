package ai.okou.android

import ai.okou.android.api.ApiTransport
import ai.okou.android.api.generated.*
import ai.okou.android.chat.*
import ai.okou.android.remotedevices.*
import ai.okou.android.remotedevices.RemoteDeviceRealtimeInvalidation as Invalidation
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.robolectric.annotation.Config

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
