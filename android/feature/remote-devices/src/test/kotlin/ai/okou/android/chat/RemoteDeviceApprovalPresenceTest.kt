package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.chat.RemoteDeviceActionModel.Status
import ai.okou.android.completeOnExit
import ai.okou.android.remotedevices.RemoteDeviceHostLiveState
import ai.okou.android.remotedevices.runStep
import kotlinx.coroutines.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class RemoteDeviceApprovalPresenceTest : RemoteDeviceActionFixture() {
    private val desktop =
        RemoteDeviceDirectoryEntry(
            request.deviceId,
            "Build Mac",
            batchAccess = true,
            services = listOf(servicePolicy(RemoteWireService.EXEC, RemoteWireAction.ASK)),
            ownedDesktopHostIds = listOf("host-a"),
        )

    @Test
    fun onlyExplicitOfflineForEveryConnectionBlocksAPendingGrant() = runFixture { fixture ->
        val device = desktop.copy(ownedDesktopHostIds = listOf("host-a", "host-b"))
        fixture.readDirectory = {
            directorySnapshot(device.copy(services = fixture.servicePolicies))
        }
        val second = CompletableDeferred<RemoteDeviceHostLiveState>()
        fixture.readPresence = { host ->
            if (host == "host-a") RemoteDeviceHostLiveState.Offline else second.await()
        }
        fixture.activate(request)
        assertTrue(fixture.state(request).canAllow)

        runStep { second.complete(RemoteDeviceHostLiveState.Offline) }
        assertFalse(fixture.state(request).canAllow)
        fixture.allow(request)
        assertNoWrites(fixture)

        fixture.readPresence = { host ->
            if (host == "host-b") throw ApiFailure.Http(503, "PROVIDER_UNAVAILABLE", null, null)
            RemoteDeviceHostLiveState.Offline
        }
        fixture.emitDirectoryChange()
        assertTrue(fixture.state(request).canAllow)

        fixture.readPresence = { host ->
            if (host == "host-b") RemoteDeviceHostLiveState.Online
            else RemoteDeviceHostLiveState.Offline
        }
        fixture.emitDirectoryChange()
        fixture.allow(request)
        assertEquals(
            listOf(Triple(request.deviceId, RemoteDeviceAccessTarget.CONTROL, request.threadId)),
            fixture.serviceGrants,
        )
        assertEquals(FollowupState.Sent, fixture.followup(request))
    }

    @Test
    fun visibleCardsShareProbesAndIgnoreLateResultsAfterReentry() = runFixture { fixture ->
        val other = request.copy(actionId = "other", deviceId = "second")
        val second = desktop.copy(id = other.deviceId, ownedDesktopHostIds = listOf("host-b"))
        fixture.readDirectory = { directorySnapshot(desktop, second) }
        val probes = mutableListOf<String>()
        val late = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        fixture.readPresence = { host ->
            probes += host
            if (host == "host-a") {
                try {
                    awaitCancellation()
                } catch (_: CancellationException) {
                    cancelled.complete(Unit)
                    // Simulate an obsolete transport completing after a new card is mounted.
                    withContext(NonCancellable) { late.await() }
                    RemoteDeviceHostLiveState.Online
                }
            } else RemoteDeviceHostLiveState.Online
        }
        val duplicate = request.copy(actionId = "same-host")
        completeOnExit(late) {
            fixture.activate(request, request, duplicate)
            assertEquals(listOf("host-a"), probes)
            fixture.activate(other)
            assertEquals(listOf("host-a", "host-b"), probes)
            fixture.model.deactivate(request)
            runStep { fixture.model.deactivate(duplicate) }
            assertFalse(cancelled.isCompleted)

            fixture.model.deactivate(request)
            fixture.readPresence = { RemoteDeviceHostLiveState.Offline }
            fixture.activate(request)
            assertTrue(cancelled.isCompleted)
        }
        runCurrent()
        assertFalse(fixture.state(request).canAllow)
        assertTrue(fixture.state(other).canAllow)
    }

    @Test
    fun switchingVisibleCardsDuringRefreshDoesNotProbeStaleConnections() = runFixture { fixture ->
        val other = request.copy(actionId = "other", deviceId = "second")
        val second = desktop.copy(id = other.deviceId, ownedDesktopHostIds = listOf("stale"))
        fixture.readDirectory = { directorySnapshot(desktop, second) }
        val probes = mutableListOf<String>()
        fixture.readPresence = { host ->
            probes += host
            RemoteDeviceHostLiveState.Offline
        }
        fixture.activate(request)
        val refresh = CompletableDeferred<RemoteDeviceDirectorySnapshot>()
        fixture.readDirectory = { refresh.await() }
        fixture.emitDirectoryChange()
        fixture.activate(other)
        runStep { fixture.model.deactivate(request) }
        refresh.complete(directorySnapshot(second.copy(ownedDesktopHostIds = listOf("new"))))
        runCurrent()
        assertEquals(listOf("host-a", "new"), probes)
        assertFalse(fixture.state(other).canAllow)
    }

    @Test
    fun grantDuringRefreshKeepsOfflineUpdatesForOtherDevices() = runFixture { fixture ->
        val other = request.copy(actionId = "other", deviceId = "second")
        val directory =
            directorySnapshot(
                desktop.copy(ownedDesktopHostIds = emptyList()),
                desktop.copy(id = other.deviceId),
            )
        fixture.readDirectory = { directory }
        fixture.readPresence = { RemoteDeviceHostLiveState.Online }
        fixture.activate(request, other)
        assertTrue(fixture.state(other).canAllow)

        val grant = CompletableDeferred<Unit>()
        fixture.beforeServiceGrant = { grant.await() }
        fixture.allow(request)
        val refresh = CompletableDeferred<RemoteDeviceDirectorySnapshot>()
        fixture.readDirectory = { refresh.await() }
        fixture.readPresence = { RemoteDeviceHostLiveState.Offline }
        fixture.emitDirectoryChange()
        fixture.readDirectory = {
            directorySnapshot(
                directory.devices.first().copy(services = fixture.servicePolicies),
                directory.devices.last(),
            )
        }
        runStep { grant.complete(Unit) }
        runStep { refresh.complete(directory) }

        assertEquals(FollowupState.Sent, fixture.followup(request))
        assertEquals(setOf(other.deviceId), fixture.state(other).offlineDeviceIds)
        fixture.allow(other)
        assertEquals(
            listOf(Triple(request.deviceId, RemoteDeviceAccessTarget.CONTROL, request.threadId)),
            fixture.serviceGrants,
        )
    }

    @Test
    fun mixedBatchChecksGrantedRowsAndKeepsScopeChecksAfterReconnect() = runFixture { fixture ->
        val item =
            RemoteBatchItem(
                request.deviceId,
                RemoteDeviceService.CONTROL,
                "Build",
                listOf(RemoteDeviceService.EXEC),
            )
        val batch =
            request.copy(
                service = item.service,
                batch = RemoteBatch("[]", listOf(item, item.copy(deviceId = "other"))),
            )
        val services = listOf(servicePolicy(RemoteWireService.EXEC, RemoteWireAction.ASK))
        val pending =
            desktop.copy(batchAccess = true, services = services, ownedDesktopHostIds = emptyList())
        var other =
            pending.copy(
                id = "other",
                services = listOf(servicePolicy(RemoteWireService.EXEC, RemoteWireAction.ALLOW)),
                ownedDesktopHostIds = listOf("other-host"),
            )
        fixture.readDirectory = { directorySnapshot(pending, other) }
        fixture.readPresence = { host ->
            assertEquals("other-host", host)
            RemoteDeviceHostLiveState.Offline
        }
        fixture.activate(batch)
        assertEquals(setOf("other"), fixture.state(batch).offlineDeviceIds)
        assertTrue(fixture.state(batch).batchCardActionEnabled)
        assertFalse(fixture.state(batch).canAllow)
        fixture.allow(batch)
        assertTrue(fixture.serviceGrants.isEmpty())

        fixture.readPresence = { RemoteDeviceHostLiveState.Online }
        fixture.emitDirectoryChange()
        assertTrue(fixture.state(batch).canAllow)
        other =
            other.copy(services = listOf(servicePolicy(RemoteWireService.FS, RemoteWireAction.ASK)))
        fixture.emitDirectoryChange()
        assertEquals(Status.Unavailable, fixture.status(batch))
        assertFalse(fixture.state(batch).canAllow)
    }

    @Test
    fun foregroundRechecksAndOfflineCannotReplaceCompletedOutcomes() = runFixture { fixture ->
        val cancelled = request.copy(actionId = "cancelled")
        val recorded = request.copy(actionId = "recorded")
        fixture.readDirectory = { directorySnapshot(desktop) }
        fixture.readPresence = { RemoteDeviceHostLiveState.Online }
        fixture.activate(request, cancelled, recorded)
        fixture.model.cancel(cancelled)
        fixture.recordHistory(actionId = recorded.actionId)
        listOf(request, cancelled, recorded).forEach(fixture.model::deactivate)
        fixture.readPresence = { RemoteDeviceHostLiveState.Offline }
        fixture.activate(request, cancelled, recorded)
        assertFalse(fixture.state(request).canAllow)
        assertEquals(Status.Cancelled, fixture.status(cancelled))
        assertEquals(FollowupState.Sent, fixture.followup(recorded))

        fixture.readDirectory = {
            directorySnapshot(desktop.copy(ownedDesktopHostIds = emptyList()))
        }
        fixture.emitDirectoryChange()
        assertTrue(fixture.state(request).canAllow)
    }
}
