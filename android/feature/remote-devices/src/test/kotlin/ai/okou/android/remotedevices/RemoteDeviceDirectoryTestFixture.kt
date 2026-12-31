package ai.okou.android.remotedevices

import ai.okou.android.chat.*
import ai.okou.android.chat.RemoteDevicePolicyService as PolicyService
import kotlin.time.TestTimeSource
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.*

@OptIn(ExperimentalCoroutinesApi::class)
internal inline fun TestScope.runStep(action: () -> Unit) {
    action()
    runCurrent()
}

@OptIn(ExperimentalCoroutinesApi::class)
internal open class RemoteDeviceDirectoryFixture {
    class FakeService : RemoteDeviceDirectoryService {
        override var sessions: ComputerSessionAccess? = null
        var listDevicesHandler: suspend () -> List<RemoteDeviceItem> = { emptyList() }
        var releasesHandler: suspend () -> RemoteDeviceReleasesInfo = { RemoteDeviceReleasesInfo() }
        var hostStatusHandler: suspend (String) -> RemoteDeviceHostPresence = {
            RemoteDeviceHostPresence(RemoteDeviceHostLiveState.Online, "2026-12-18T12:00:00Z")
        }
        var orgMembersHandler: suspend () -> List<WorkspaceMemberSummary> = { emptyList() }
        var cloudUsageHandler: suspend () -> CloudComputersUsage = {
            CloudComputersUsage(limit = 4, active = 1, available = 3)
        }
        var reverifyHandler: suspend () -> Unit = {}
        var setServiceAccessHandler:
            suspend (String, RemoteDeviceAccessTarget, RemoteDevicePolicyChoice) -> Unit =
            { _, _, _ ->
            }
        var setSharingHandler: suspend (String, RemoteDeviceSharingAudience) -> Unit = { _, _ -> }
        var renameHandler: suspend (String, String) -> String = { _, name -> name }
        var deleteHandler: suspend (String) -> Unit = {}
        var updateHandler: suspend (String, String) -> Unit = { _, _ -> }

        var listCalls = 0
        var releaseCalls = 0
        val hostCalls = mutableListOf<String>()
        var orgMemberCalls = 0
        var cloudUsageCalls = 0
        var reverifyCalls = 0
        val policyCalls =
            mutableListOf<Triple<String, RemoteDeviceAccessTarget, RemoteDevicePolicyChoice>>()
        val sharingCalls = mutableListOf<Pair<String, RemoteDeviceSharingAudience>>()
        val renameCalls = mutableListOf<Pair<String, String>>()
        val deleteCalls = mutableListOf<String>()
        val updateCalls = mutableListOf<Pair<String, String>>()

        override suspend fun listDevices(): List<RemoteDeviceItem> {
            listCalls++
            return listDevicesHandler()
        }

        override suspend fun releases(): RemoteDeviceReleasesInfo {
            releaseCalls++
            return releasesHandler()
        }

        override suspend fun hostPresence(hostId: String): RemoteDeviceHostPresence {
            hostCalls += hostId
            return hostStatusHandler(hostId)
        }

        override suspend fun orgMembers(): List<WorkspaceMemberSummary> {
            orgMemberCalls++
            return orgMembersHandler()
        }

        override suspend fun cloudComputersUsage(): CloudComputersUsage {
            cloudUsageCalls++
            return cloudUsageHandler()
        }

        override suspend fun reverify() {
            reverifyCalls++
            reverifyHandler()
        }

        override suspend fun setServiceAccess(
            deviceId: String,
            target: RemoteDeviceAccessTarget,
            choice: RemoteDevicePolicyChoice,
        ) {
            policyCalls += Triple(deviceId, target, choice)
            setServiceAccessHandler(deviceId, target, choice)
        }

        override suspend fun setSharing(deviceId: String, audience: RemoteDeviceSharingAudience) {
            sharingCalls += deviceId to audience
            setSharingHandler(deviceId, audience)
        }

        override suspend fun renameDevice(deviceId: String, displayName: String): String {
            renameCalls += deviceId to displayName
            return renameHandler(deviceId, displayName)
        }

        override suspend fun deleteDevice(deviceId: String, beforeWrite: () -> Unit) {
            beforeWrite()
            deleteCalls += deviceId
            deleteHandler(deviceId)
        }

        override suspend fun updateDevice(deviceId: String, currentVersion: String) {
            updateCalls += deviceId to currentVersion
            updateHandler(deviceId, currentVersion)
        }
    }

    class Harness(
        val service: FakeService,
        val clock: TestTimeSource,
        val invalidations: MutableSharedFlow<RemoteDeviceRealtimeInvalidation>,
        var authorized: Boolean = true,
    ) {
        val ui
            get() = model.uiState.value

        var mutations = 0
        val sessionFailures = mutableListOf<Exception>()
        val model =
            RemoteDeviceDirectoryModel(
                service = service,
                authorized = { authorized },
                snapshotClock = clock,
                realtimeInvalidations = invalidations,
                onDirectoryMutated = { mutations++ },
                onSessionFailure = { sessionFailures += it },
            )

        fun startSharing(deviceId: String, mode: SharingAudienceMode): ComputerEditor.Sharing {
            val editor = ComputerEditor.Sharing(deviceId)
            model.select(deviceId)
            model.openEditor(editor)
            val confirmed = checkNotNull(ui.deviceById(deviceId)?.sharing)
            val visible = visibleSharingMemberIds(ui.orgMembers, editor.currentUserId)
            editor.selectMode(mode, confirmed, visible)
            model.saveSharing(editor, editor.form(confirmed, visible, enabled = true))
            return editor
        }
    }

    protected suspend fun TestScope.invalidateDevices(h: Harness) = runStep {
        h.invalidations.emit(RemoteDeviceRealtimeInvalidation(remoteDevices = true))
    }

    protected suspend fun TestScope.resync(h: Harness) = runStep {
        h.invalidations.emit(RemoteDeviceRealtimeInvalidation(resync = true))
    }

    protected fun TestScope.openSharingPanel(
        h: Harness,
        device: RemoteDeviceItem,
    ): ComputerEditor.Sharing {
        val editor = ComputerEditor.Sharing(device.id)
        h.model.select(device.id)
        runStep { h.model.openEditor(editor) }
        return editor
    }

    protected fun TestScope.openComputerSetup(h: Harness) = runStep { h.model.openComputerSetup() }

    protected fun runHarness(block: suspend TestScope.(Harness) -> Unit) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val harness =
                Harness(
                    service = FakeService(),
                    clock = TestTimeSource(),
                    invalidations = MutableSharedFlow(extraBufferCapacity = 16),
                )
            block(harness)
        } finally {
            Dispatchers.resetMain()
        }
    }

    protected fun ownedDevice(
        id: String = "dev-1",
        displayName: String = "Mac Studio",
        hostIds: List<String> = listOf("host-1"),
        accessDurations: List<String>? = null,
        sharing: RemoteDeviceSharingAudience? = RemoteDeviceSharingAudience.Private,
        unifiedAccess: Boolean = false,
        batchAccess: Boolean = false,
        services: List<RemoteDeviceServicePolicy>? =
            listOf(PolicyService.EXEC, PolicyService.FS, PolicyService.FORWARD).map {
                RemoteDeviceServicePolicy(it, RemoteDevicePolicyAction.ASK)
            },
        resourcePolicy: RemoteDeviceResourcePolicy? =
            RemoteDeviceResourcePolicy(RemoteDevicePolicyAction.ASK),
        software: RemoteDeviceSoftwareInfo? =
            RemoteDeviceSoftwareInfo(
                product = RemoteDeviceSoftwareProduct.DESKTOP,
                version = "1.2.0",
                supportsRemoteUpdate = true,
            ),
    ): RemoteDeviceItem =
        RemoteDeviceItem(
            id = id,
            displayName = displayName,
            connections =
                hostIds.mapIndexed { idx, hostId ->
                    RemoteDeviceConnectionInfo(
                        id = hostId,
                        displayName = "$displayName Host ${idx + 1}",
                        lastSeenAt = "2026-12-18T11:00:00Z",
                    )
                },
            accessDurations = accessDurations,
            sharing = sharing,
            unifiedAccess = unifiedAccess,
            batchAccess = batchAccess,
            services = services,
            software = software,
            resourcePolicy = resourcePolicy,
        )

    protected fun sharedDevice(
        id: String = "dev-shared",
        displayName: String = "Team Build Mac",
    ): RemoteDeviceItem =
        ownedDevice(
                id = id,
                displayName = displayName,
                hostIds = listOf("host-shared"),
                sharing = RemoteDeviceSharingAudience.Organization,
            )
            .copy(sharedWithMe = true)
}
