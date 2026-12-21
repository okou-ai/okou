package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.chat.RemoteDeviceActionModel.Status
import ai.okou.android.remotedevices.RemoteDeviceHostLiveState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class RemoteDeviceApprovalPresenceTest : RemoteDeviceActionFixture() {
    private val desktop =
        RemoteDeviceDirectoryEntry(
            request.deviceId,
            "Build Mac",
            accessAllowed = false,
            ownedDesktopHostIds = listOf("host-a"),
        )

    @Test
    fun onlyExplicitOfflineForEveryConnectionBlocksAPendingGrant() = runFixture { fixture ->
        val device = desktop.copy(ownedDesktopHostIds = listOf("host-a", "host-b"))
        fixture.readDirectory = { RemoteDeviceDirectorySnapshot(listOf(device)) }
        val second = CompletableDeferred<RemoteDeviceHostLiveState>()
        fixture.readPresence = { host ->
            if (host == "host-a") RemoteDeviceHostLiveState.Offline else second.await()
        }
        fixture.activate(request)
        assertTrue(fixture.state(request).canAllow)

        second.complete(RemoteDeviceHostLiveState.Offline)
        runCurrent()
        assertFalse(fixture.state(request).canAllow)
        fixture.allow(request)
        assertTrue(fixture.grants.isEmpty())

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
        assertEquals(listOf(request.threadId to request.deviceId), fixture.grants)
        assertEquals(FollowupState.Sent, fixture.followup(request))
    }

    @Test
    fun visibleCardsShareProbesAndIgnoreLateResultsAfterReentry() = runFixture { fixture ->
        val other = request.copy(actionId = "other", deviceId = "second")
        val second = desktop.copy(id = other.deviceId, ownedDesktopHostIds = listOf("host-b"))
        fixture.readDirectory = { RemoteDeviceDirectorySnapshot(listOf(desktop, second)) }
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
        try {
            fixture.activate(request, request, duplicate)
            assertEquals(listOf("host-a"), probes)
            fixture.activate(other)
            assertEquals(listOf("host-a", "host-b"), probes)
            fixture.model.deactivate(request)
            fixture.model.deactivate(duplicate)
            runCurrent()
            assertFalse(cancelled.isCompleted)

            fixture.model.deactivate(request)
            fixture.readPresence = { RemoteDeviceHostLiveState.Offline }
            fixture.activate(request)
            assertTrue(cancelled.isCompleted)
        } finally {
            late.complete(Unit)
        }
        runCurrent()
        assertFalse(fixture.state(request).canAllow)
        assertTrue(fixture.state(other).canAllow)
    }

    @Test
    fun switchingVisibleCardsDuringRefreshDoesNotProbeStaleConnections() = runFixture { fixture ->
        val other = request.copy(actionId = "other", deviceId = "second")
        val second = desktop.copy(id = other.deviceId, ownedDesktopHostIds = listOf("stale"))
        fixture.readDirectory = { RemoteDeviceDirectorySnapshot(listOf(desktop, second)) }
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
        fixture.model.deactivate(request)
        runCurrent()
        refresh.complete(
            RemoteDeviceDirectorySnapshot(listOf(second.copy(ownedDesktopHostIds = listOf("new")))),
        )
        runCurrent()
        assertEquals(listOf("host-a", "new"), probes)
        assertFalse(fixture.state(other).canAllow)
    }

    @Test
    fun grantDuringRefreshKeepsOfflineUpdatesForOtherDevices() = runFixture { fixture ->
        val other = request.copy(actionId = "other", deviceId = "second")
        val directory =
            RemoteDeviceDirectorySnapshot(
                listOf(
                    desktop.copy(ownedDesktopHostIds = emptyList()),
                    desktop.copy(id = other.deviceId),
                ),
            )
        fixture.readDirectory = { directory }
        fixture.readPresence = { RemoteDeviceHostLiveState.Online }
        fixture.activate(request, other)
        assertTrue(fixture.state(other).canAllow)

        val grant = CompletableDeferred<Unit>()
        fixture.beforeGrant = { grant.await() }
        fixture.allow(request)
        val refresh = CompletableDeferred<RemoteDeviceDirectorySnapshot>()
        fixture.readDirectory = { refresh.await() }
        fixture.readPresence = { RemoteDeviceHostLiveState.Offline }
        fixture.emitDirectoryChange()
        grant.complete(Unit)
        runCurrent()
        refresh.complete(directory)
        runCurrent()

        assertEquals(FollowupState.Sent, fixture.followup(request))
        assertEquals(setOf(other.deviceId), fixture.state(other).offlineDeviceIds)
        fixture.allow(other)
        assertEquals(listOf(request.threadId to request.deviceId), fixture.grants)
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
        val pending =
            desktop.copy(
                batchAccess = true,
                services = listOf(servicePolicy(RemoteWireService.EXEC, RemoteWireAction.ASK)),
                ownedDesktopHostIds = emptyList(),
            )
        var other =
            pending.copy(
                id = "other",
                services = listOf(servicePolicy(RemoteWireService.EXEC, RemoteWireAction.ALLOW)),
                ownedDesktopHostIds = listOf("other-host"),
            )
        fixture.readDirectory = { RemoteDeviceDirectorySnapshot(listOf(pending, other)) }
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
        fixture.readDirectory = { RemoteDeviceDirectorySnapshot(listOf(desktop)) }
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
            RemoteDeviceDirectorySnapshot(listOf(desktop.copy(ownedDesktopHostIds = emptyList())))
        }
        fixture.emitDirectoryChange()
        assertTrue(fixture.state(request).canAllow)
    }
}
