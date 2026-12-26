package ai.okou.android.remotedevices

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class ComputerSessionOwnershipTest : RemoteDeviceDirectoryFixture() {
    private class RecordingSessionAccess : ComputerSessionAccess() {
        val sessionCalls = mutableListOf<Pair<String, ComputerMode>>()
        val resourceCalls = mutableListOf<String>()
        var cancelledSessions = 0
        var sessionHandler:
            suspend (
                host: String,
                mode: ComputerMode,
                checkOwner: suspend () -> Unit,
                onAuthorized: suspend () -> Unit,
            ) -> Unit =
            { _, _, checkOwner, onAuthorized ->
                checkOwner()
                onAuthorized()
                awaitCancellation()
            }
        var resourceHandler: suspend (host: String, checkOwner: suspend () -> Unit) -> Unit =
            { _, checkOwner ->
                checkOwner()
            }

        override suspend fun run(
            host: String,
            mode: ComputerMode,
            checkOwner: suspend () -> Unit,
            onAuthorized: suspend () -> Unit,
            prepareTransport: suspend () -> Unit,
            interact: suspend (ComputerStream, ComputerWelcome) -> Unit,
        ) {
            sessionCalls += host to mode
            try {
                sessionHandler(host, mode, checkOwner, onAuthorized)
            } catch (cancelled: CancellationException) {
                cancelledSessions++
                throw cancelled
            }
        }

        override suspend fun resources(
            host: String,
            checkOwner: suspend () -> Unit,
            sample: suspend (ComputerUsage) -> Unit,
        ) {
            resourceCalls += host
            resourceHandler(host, checkOwner)
        }

        override suspend fun chromeProfiles(
            context: Context,
            host: String,
            checkOwner: suspend () -> Unit,
        ): List<ChromeProfile> = emptyList()

        override suspend fun searchWorkspaceFiles(
            context: Context,
            host: String,
            root: String,
            query: String,
            checkOwner: suspend () -> Unit,
        ): List<WorkspaceFileMatch> = emptyList()
    }

    private fun sessionDevice(
        id: String = "dev-1",
        desktopHost: String = "host-desktop",
        terminalHost: String = "host-terminal",
        shared: Boolean = false,
    ): RemoteDeviceItem =
        (if (shared) sharedDevice(id = id) else ownedDevice(id = id)).copy(
            supportsTunnelV3 = true,
            supportsResources = true,
            serviceSessions = true,
            connections =
                listOf(
                    RemoteDeviceConnectionInfo(
                        id = desktopHost,
                        displayName = "Desktop Host",
                        lastSeenAt = "2026-12-25T10:00:00Z",
                        supportsRemoteDesktop = true,
                    ),
                    RemoteDeviceConnectionInfo(
                        id = terminalHost,
                        displayName = "Terminal Host",
                        lastSeenAt = "2026-12-25T10:00:00Z",
                        supportsTerminal = true,
                    ),
                ),
        )

    private fun sessionFor(attempt: ComputerViewerState.Attempt): ComputerSession =
        when (attempt.mode) {
            ComputerMode.Desktop -> DesktopSession(attempt.desktop)
            ComputerMode.Terminal -> TerminalSession(attempt.history)
        }

    private fun TestScope.launchSession(
        h: Harness,
        viewer: ComputerViewerState,
        deviceId: String,
        mode: ComputerMode,
    ): Pair<ComputerViewerState.Attempt, Job> {
        viewer.open(deviceId, mode)
        val attempt = checkNotNull(viewer.page.value).attempt
        val job =
            launch(start = CoroutineStart.UNDISPATCHED) {
                viewer.connect(attempt) { acquired ->
                    h.model.withSession(
                        viewer = viewer,
                        attempt = attempt,
                        session = sessionFor(attempt),
                        onHost = acquired,
                    )
                }
            }
        runCurrent()
        return attempt to job
    }

    @Test
    fun catalogViewerConnectsDesktopAndTerminalForOwnedAndSharedDevicesWithoutDetailSelection() =
        runHarness { h ->
            val owned = sessionDevice(id = "dev-owned")
            val shared =
                sessionDevice(
                    id = "dev-shared",
                    desktopHost = "shared-desktop",
                    terminalHost = "shared-terminal",
                    shared = true,
                )
            val other =
                sessionDevice(id = "dev-other", desktopHost = "other-d", terminalHost = "other-t")
            val recording = RecordingSessionAccess()
            h.service.sessions = recording
            h.service.listDevicesHandler = { listOf(owned, shared, other) }
            runStep { h.model.setOpen(open = true, catalogOpen = true) }

            val viewer = ComputerViewerState(ComputerSessionOrigin.Catalog)

            val (ownedDesktop, ownedDesktopJob) =
                launchSession(h, viewer, owned.id, ComputerMode.Desktop)
            assertEquals("host-desktop", (viewer.page.value as ComputerViewerState.Active).host)
            assertSame(ownedDesktop, viewer.page.value?.attempt)
            assertNotNull(h.ui.recentAccess[owned.id])
            viewer.close()
            runCurrent()
            assertTrue(ownedDesktopJob.isCancelled)

            val (_, ownedTerminalJob) = launchSession(h, viewer, owned.id, ComputerMode.Terminal)
            assertEquals("host-terminal", (viewer.page.value as ComputerViewerState.Active).host)
            viewer.close()
            runCurrent()
            assertTrue(ownedTerminalJob.isCancelled)

            // Shared devices connect from the list without owner presence probes.
            val (_, sharedDesktopJob) = launchSession(h, viewer, shared.id, ComputerMode.Desktop)
            assertEquals("shared-desktop", (viewer.page.value as ComputerViewerState.Active).host)
            viewer.close()
            runCurrent()
            assertTrue(sharedDesktopJob.isCancelled)

            // Selecting another device in wide layout does not block a Catalog viewer.
            runStep { h.model.select(other.id) }
            val (_, sharedTerminalJob) = launchSession(h, viewer, shared.id, ComputerMode.Terminal)
            assertEquals("shared-terminal", (viewer.page.value as ComputerViewerState.Active).host)
            viewer.close()
            runCurrent()
            assertTrue(sharedTerminalJob.isCancelled)

            assertEquals(4, h.service.reverifyCalls)
            assertEquals(
                listOf(
                    "host-desktop" to ComputerMode.Desktop,
                    "host-terminal" to ComputerMode.Terminal,
                    "shared-desktop" to ComputerMode.Desktop,
                    "shared-terminal" to ComputerMode.Terminal,
                ),
                recording.sessionCalls,
            )
            assertEquals(4, recording.cancelledSessions)
        }

    @Test
    fun detailViewerRequiresMatchingSelectionAndResourceReadsRemainDetailOnly() = runHarness { h ->
        val device = sessionDevice(id = "dev-1")
        val other =
            sessionDevice(id = "dev-other", desktopHost = "other-d", terminalHost = "other-t")
        val recording = RecordingSessionAccess()
        h.service.sessions = recording
        h.service.listDevicesHandler = { listOf(device, other) }
        runStep { h.model.setOpen(open = true, catalogOpen = true) }

        val detailViewer = ComputerViewerState(ComputerSessionOrigin.Detail)
        val (_, noSelectionJob) = launchSession(h, detailViewer, device.id, ComputerMode.Desktop)
        assertTrue(noSelectionJob.isCompleted)
        assertEquals(
            ViewerFailure.Access,
            (detailViewer.page.value as ComputerViewerState.Recovery).reason,
        )

        val resourceNoSelection = runCatching {
            h.model.observeResources(device.id) {}
        }
            .exceptionOrNull()
        assertEquals(ViewerFailure.Access, (resourceNoSelection as? SessionException)?.failure)

        runStep { h.model.select(other.id) }
        val (_, wrongSelectionJob) =
            launchSession(h, detailViewer, device.id, ComputerMode.Terminal)
        assertTrue(wrongSelectionJob.isCompleted)
        assertEquals(
            ViewerFailure.Access,
            (detailViewer.page.value as ComputerViewerState.Recovery).reason,
        )
        val resourceWrongSelection = runCatching {
            h.model.observeResources(device.id) {}
        }
            .exceptionOrNull()
        assertEquals(ViewerFailure.Access, (resourceWrongSelection as? SessionException)?.failure)
        assertEquals(0, h.service.reverifyCalls)
        assertTrue(recording.sessionCalls.isEmpty())
        assertTrue(recording.resourceCalls.isEmpty())

        // Leaving the catalog and selecting matching detail allows Detail + resources, not Catalog.
        runStep {
            h.model.setOpen(open = true, catalogOpen = false)
            h.model.select(device.id)
        }
        val catalogViewer = ComputerViewerState(ComputerSessionOrigin.Catalog)
        val (_, closedCatalogJob) = launchSession(h, catalogViewer, device.id, ComputerMode.Desktop)
        assertTrue(closedCatalogJob.isCompleted)
        assertEquals(
            ViewerFailure.Access,
            (catalogViewer.page.value as ComputerViewerState.Recovery).reason,
        )
        assertEquals(0, h.service.reverifyCalls)

        val (_, detailDesktopJob) = launchSession(h, detailViewer, device.id, ComputerMode.Desktop)
        assertEquals("host-desktop", (detailViewer.page.value as ComputerViewerState.Active).host)
        detailViewer.close()
        runCurrent()
        assertTrue(detailDesktopJob.isCancelled)

        val (_, detailTerminalJob) =
            launchSession(h, detailViewer, device.id, ComputerMode.Terminal)
        assertEquals("host-terminal", (detailViewer.page.value as ComputerViewerState.Active).host)
        detailViewer.close()
        runCurrent()
        assertTrue(detailTerminalJob.isCancelled)

        h.model.observeResources(device.id) {}
        assertEquals(2, h.service.reverifyCalls)
        assertEquals(
            listOf(
                "host-desktop" to ComputerMode.Desktop,
                "host-terminal" to ComputerMode.Terminal,
            ),
            recording.sessionCalls,
        )
        assertEquals(listOf("host-desktop"), recording.resourceCalls)
    }

    @Test
    fun reconnectInPlaceFromListAndDetailReverifiesAndReconnectsToExpectedHost() = runHarness { h ->
        val device = sessionDevice(id = "dev-1")
        val recording = RecordingSessionAccess()
        var failNext = true
        recording.sessionHandler = { _, _, checkOwner, onAuthorized ->
            checkOwner()
            if (failNext) {
                failNext = false
                throw SessionException(ViewerFailure.Disconnected)
            }
            onAuthorized()
            awaitCancellation()
        }
        h.service.sessions = recording
        h.service.listDevicesHandler = { listOf(device) }
        runStep { h.model.setOpen(open = true, catalogOpen = true) }

        val listViewer = ComputerViewerState(ComputerSessionOrigin.Catalog)
        val (firstList, firstListJob) =
            launchSession(h, listViewer, device.id, ComputerMode.Terminal)
        assertTrue(firstListJob.isCompleted)
        assertEquals(
            ViewerFailure.Disconnected,
            (listViewer.page.value as ComputerViewerState.Recovery).reason,
        )
        val (retryList, retryListJob) =
            launchSession(h, listViewer, device.id, ComputerMode.Terminal)
        assertSame(firstList.history, retryList.history)
        assertEquals("host-terminal", (listViewer.page.value as ComputerViewerState.Active).host)
        listViewer.close()
        runCurrent()
        assertTrue(retryListJob.isCancelled)

        failNext = true
        runStep {
            h.model.setOpen(open = true, catalogOpen = false)
            h.model.select(device.id)
        }
        val detailViewer = ComputerViewerState(ComputerSessionOrigin.Detail)
        val (firstDetail, firstDetailJob) =
            launchSession(h, detailViewer, device.id, ComputerMode.Desktop)
        assertTrue(firstDetailJob.isCompleted)
        assertEquals(
            ViewerFailure.Disconnected,
            (detailViewer.page.value as ComputerViewerState.Recovery).reason,
        )
        val (retryDetail, retryDetailJob) =
            launchSession(h, detailViewer, device.id, ComputerMode.Desktop)
        assertSame(firstDetail.desktop, retryDetail.desktop)
        assertEquals("host-desktop", (detailViewer.page.value as ComputerViewerState.Active).host)
        detailViewer.close()
        runCurrent()
        assertTrue(retryDetailJob.isCancelled)

        assertEquals(4, h.service.reverifyCalls)
        assertEquals(
            listOf(
                "host-terminal" to ComputerMode.Terminal,
                "host-terminal" to ComputerMode.Terminal,
                "host-desktop" to ComputerMode.Desktop,
                "host-desktop" to ComputerMode.Desktop,
            ),
            recording.sessionCalls,
        )
    }

    @Test
    fun reverificationWaitsForForegroundBeforeConnectingAndBackgroundReportsDisconnected() =
        runHarness { h ->
            val device = sessionDevice(id = "dev-1")
            val recording = RecordingSessionAccess()
            var reverifyGate = CompletableDeferred<Unit>()
            h.service.sessions = recording
            h.service.listDevicesHandler = { listOf(device) }
            h.service.reverifyHandler = { reverifyGate.await() }
            runStep { h.model.setOpen(open = true, catalogOpen = true) }

            val viewer = ComputerViewerState(ComputerSessionOrigin.Catalog)
            val (_, job) = launchSession(h, viewer, device.id, ComputerMode.Desktop)
            assertTrue(viewer.page.value is ComputerViewerState.Verifying)
            assertEquals(1, h.service.reverifyCalls)

            // Clerk's ReverificationActivity can finish before the host Activity resumes.
            runStep { h.model.foregroundChanged(false) }
            reverifyGate.complete(Unit)
            runCurrent()
            assertTrue(job.isActive)
            assertTrue(viewer.page.value is ComputerViewerState.Verifying)
            assertTrue(recording.sessionCalls.isEmpty())

            runStep { h.model.foregroundChanged(true) }
            assertEquals("host-desktop", (viewer.page.value as ComputerViewerState.Active).host)
            assertEquals(listOf("host-desktop" to ComputerMode.Desktop), recording.sessionCalls)
            viewer.close()
            runCurrent()
            assertTrue(job.isCancelled)

            // Closing while still backgrounded after reverification cancels without dialing.
            reverifyGate = CompletableDeferred()
            val (_, backgroundJob) = launchSession(h, viewer, device.id, ComputerMode.Terminal)
            runStep { h.model.foregroundChanged(false) }
            reverifyGate.complete(Unit)
            runCurrent()
            assertTrue(backgroundJob.isActive)
            assertTrue(viewer.page.value is ComputerViewerState.Verifying)
            assertEquals(listOf("host-desktop" to ComputerMode.Desktop), recording.sessionCalls)
            viewer.close()
            runCurrent()
            assertTrue(backgroundJob.isCancelled)
            assertEquals(listOf("host-desktop" to ComputerMode.Desktop), recording.sessionCalls)

            // Starting while backgrounded fails closed as Disconnected rather than Access.
            val reverifyCountBefore = h.service.reverifyCalls
            val (_, startedWhileBackgrounded) =
                launchSession(h, viewer, device.id, ComputerMode.Terminal)
            assertTrue(startedWhileBackgrounded.isCompleted)
            assertEquals(
                ViewerFailure.Disconnected,
                (viewer.page.value as ComputerViewerState.Recovery).reason,
            )
            assertEquals(reverifyCountBefore, h.service.reverifyCalls)

            // Backgrounding an active session also recovers as Disconnected.
            h.service.reverifyHandler = {}
            runStep { h.model.foregroundChanged(true) }
            val (_, activeJob) = launchSession(h, viewer, device.id, ComputerMode.Terminal)
            assertEquals("host-terminal", (viewer.page.value as ComputerViewerState.Active).host)
            runStep { h.model.foregroundChanged(false) }
            assertTrue(activeJob.isCancelled)
            assertEquals(
                ViewerFailure.Disconnected,
                (viewer.page.value as ComputerViewerState.Recovery).reason,
            )
        }

    @Test
    fun dismissingOrReplacingViewerCancelsOldAttemptAndRejectsStaleAttempt() = runHarness { h ->
        val device = sessionDevice(id = "dev-1")
        val recording = RecordingSessionAccess()
        val reverifyGate = CompletableDeferred<Unit>()
        h.service.sessions = recording
        h.service.listDevicesHandler = { listOf(device) }
        h.service.reverifyHandler = { reverifyGate.await() }
        runStep { h.model.setOpen(open = true, catalogOpen = true) }

        val viewer = ComputerViewerState(ComputerSessionOrigin.Catalog)
        val (dismissedAttempt, dismissedJob) =
            launchSession(h, viewer, device.id, ComputerMode.Desktop)
        assertEquals(1, h.service.reverifyCalls)

        viewer.close()
        runCurrent()
        assertTrue(dismissedJob.isCancelled)
        assertNull(viewer.page.value)
        assertTrue(recording.sessionCalls.isEmpty())

        // A stale attempt passed directly to withSession cannot reverify or dial.
        val staleFailure = runCatching {
            h.model.withSession(viewer, dismissedAttempt, DesktopSession(), onHost = {})
        }
            .exceptionOrNull()
        assertEquals(ViewerFailure.Access, (staleFailure as? SessionException)?.failure)
        assertEquals(1, h.service.reverifyCalls)

        // Replacing an active Desktop attempt with Terminal cancels Desktop and activates Terminal.
        h.service.reverifyHandler = {}
        val (_, desktopJob) = launchSession(h, viewer, device.id, ComputerMode.Desktop)
        assertEquals("host-desktop", (viewer.page.value as ComputerViewerState.Active).host)

        val (terminalAttempt, terminalJob) =
            launchSession(h, viewer, device.id, ComputerMode.Terminal)
        assertTrue(desktopJob.isCancelled)
        assertSame(terminalAttempt, (viewer.page.value as ComputerViewerState.Active).attempt)
        assertEquals("host-terminal", (viewer.page.value as ComputerViewerState.Active).host)

        viewer.close()
        runCurrent()
        assertTrue(terminalJob.isCancelled)
        assertEquals(2, recording.cancelledSessions)
    }

    @Test
    fun losingAccessOrLeavingOriginatingPageStopsSuspendedAndActiveSessions() = runHarness { h ->
        val device = sessionDevice(id = "dev-1")
        val other =
            sessionDevice(id = "dev-other", desktopHost = "other-d", terminalHost = "other-t")
        val recording = RecordingSessionAccess()
        h.service.sessions = recording
        h.service.listDevicesHandler = { listOf(device, other) }
        runStep { h.model.setOpen(open = true, catalogOpen = true) }

        // Losing workspace authorization while suspended in reverify stops before connecting.
        val reverifyGate = CompletableDeferred<Unit>()
        h.service.reverifyHandler = { reverifyGate.await() }
        val catalogViewer = ComputerViewerState(ComputerSessionOrigin.Catalog)
        val (_, unauthorizedReverifyJob) =
            launchSession(h, catalogViewer, device.id, ComputerMode.Desktop)
        h.authorized = false
        reverifyGate.complete(Unit)
        runCurrent()
        assertTrue(unauthorizedReverifyJob.isCompleted)
        assertEquals(
            ViewerFailure.Access,
            (catalogViewer.page.value as ComputerViewerState.Recovery).reason,
        )
        assertTrue(recording.sessionCalls.isEmpty())

        // Losing workspace authorization before checkOwner stops before onAuthorized.
        h.authorized = true
        h.service.reverifyHandler = {}
        val checkGate = CompletableDeferred<Unit>()
        var authorizedCalls = 0
        recording.sessionHandler = { _, _, checkOwner, onAuthorized ->
            checkGate.await()
            checkOwner()
            authorizedCalls++
            onAuthorized()
            awaitCancellation()
        }
        val (_, midConnectJob) = launchSession(h, catalogViewer, device.id, ComputerMode.Desktop)
        assertEquals(1, recording.sessionCalls.size)
        h.authorized = false
        checkGate.complete(Unit)
        runCurrent()
        assertTrue(midConnectJob.isCompleted)
        assertEquals(0, authorizedCalls)
        assertEquals(
            ViewerFailure.Access,
            (catalogViewer.page.value as ComputerViewerState.Recovery).reason,
        )

        // Leaving catalog retires and cancels an active Catalog session.
        h.authorized = true
        recording.sessionHandler = { _, _, checkOwner, onAuthorized ->
            checkOwner()
            onAuthorized()
            awaitCancellation()
        }
        val (_, activeCatalogJob) = launchSession(h, catalogViewer, device.id, ComputerMode.Desktop)
        assertTrue(catalogViewer.page.value is ComputerViewerState.Active)
        runStep { h.model.setOpen(open = true, catalogOpen = false) }
        assertTrue(activeCatalogJob.isCancelled)
        assertNull(catalogViewer.page.value)

        // Switching detail selection retires and cancels an active Detail session.
        runStep { h.model.select(device.id) }
        val detailViewer = ComputerViewerState(ComputerSessionOrigin.Detail)
        val (_, activeDetailJob) = launchSession(h, detailViewer, device.id, ComputerMode.Terminal)
        assertTrue(detailViewer.page.value is ComputerViewerState.Active)
        runStep { h.model.select(other.id) }
        assertTrue(activeDetailJob.isCancelled)
        assertNull(detailViewer.page.value)

        // Closing Computers retires and cancels an active session.
        runStep { h.model.select(device.id) }
        val (_, closingJob) = launchSession(h, detailViewer, device.id, ComputerMode.Desktop)
        assertTrue(detailViewer.page.value is ComputerViewerState.Active)
        runStep { h.model.setOpen(open = false) }
        assertTrue(closingJob.isCancelled)
        assertNull(detailViewer.page.value)
    }

    @Test
    fun deviceRemovalModeLossOfflineHostOrChangedHostStopsOldAttempt() = runHarness { h ->
        val owned = sessionDevice(id = "dev-owned")
        val shared =
            sessionDevice(
                id = "dev-shared",
                desktopHost = "shared-1",
                terminalHost = "shared-t1",
                shared = true,
            )
        var devices = listOf(owned, shared)
        var desktopPresence = RemoteDeviceHostLiveState.Online
        val recording = RecordingSessionAccess()
        h.service.sessions = recording
        h.service.listDevicesHandler = { devices }
        h.service.hostStatusHandler = { hostId ->
            val state =
                if (hostId == "host-desktop") desktopPresence else RemoteDeviceHostLiveState.Online
            RemoteDeviceHostPresence(state, "2026-12-25T10:00:00Z")
        }
        runStep { h.model.setOpen(open = true, catalogOpen = true) }

        val viewer = ComputerViewerState(ComputerSessionOrigin.Catalog)

        // Host going offline stops an active session with Offline recovery.
        val (_, offlineJob) = launchSession(h, viewer, owned.id, ComputerMode.Desktop)
        assertEquals("host-desktop", (viewer.page.value as ComputerViewerState.Active).host)
        desktopPresence = RemoteDeviceHostLiveState.Offline
        runStep { h.model.checkConnection(owned.id) }
        assertTrue(offlineJob.isCancelled)
        assertEquals(
            ViewerFailure.Offline,
            (viewer.page.value as ComputerViewerState.Recovery).reason,
        )

        // Host changing on directory update stops an active session with Disconnected recovery.
        val (_, activeHostChangeJob) = launchSession(h, viewer, shared.id, ComputerMode.Desktop)
        assertEquals("shared-1", (viewer.page.value as ComputerViewerState.Active).host)
        devices =
            listOf(
                owned,
                shared.copy(
                    connections =
                        listOf(
                            RemoteDeviceConnectionInfo(
                                id = "shared-2",
                                displayName = "Desktop Host 2",
                                lastSeenAt = "2026-12-25T10:05:00Z",
                                supportsRemoteDesktop = true,
                                supportsTerminal = true,
                            ),
                        ),
                ),
            )
        invalidateDevices(h)
        assertTrue(activeHostChangeJob.isCancelled)
        assertEquals(
            ViewerFailure.Disconnected,
            (viewer.page.value as ComputerViewerState.Recovery).reason,
        )

        // Host changing across reverify suspension stops before opening the stale host.
        val reverifyGate = CompletableDeferred<Unit>()
        h.service.reverifyHandler = { reverifyGate.await() }
        val callsBefore = recording.sessionCalls.size
        val (_, suspendedHostChangeJob) = launchSession(h, viewer, shared.id, ComputerMode.Desktop)
        devices =
            listOf(
                owned,
                shared.copy(
                    connections =
                        listOf(
                            RemoteDeviceConnectionInfo(
                                id = "shared-3",
                                displayName = "Desktop Host 3",
                                lastSeenAt = "2026-12-25T10:06:00Z",
                                supportsRemoteDesktop = true,
                                supportsTerminal = true,
                            ),
                        ),
                ),
            )
        invalidateDevices(h)
        reverifyGate.complete(Unit)
        runCurrent()
        assertTrue(suspendedHostChangeJob.isCancelled)
        assertEquals(
            ViewerFailure.Disconnected,
            (viewer.page.value as ComputerViewerState.Recovery).reason,
        )
        assertEquals(callsBefore, recording.sessionCalls.size)

        // Losing mode capability retires and cancels the active viewer.
        h.service.reverifyHandler = {}
        val (_, modeRemovedJob) = launchSession(h, viewer, shared.id, ComputerMode.Desktop)
        assertEquals("shared-3", (viewer.page.value as ComputerViewerState.Active).host)
        devices =
            listOf(
                owned,
                shared.copy(
                    connections =
                        listOf(
                            RemoteDeviceConnectionInfo(
                                id = "shared-3",
                                displayName = "Terminal Only",
                                lastSeenAt = "2026-12-25T10:07:00Z",
                                supportsRemoteDesktop = false,
                                supportsTerminal = true,
                            ),
                        ),
                ),
            )
        invalidateDevices(h)
        assertTrue(modeRemovedJob.isCancelled)
        assertNull(viewer.page.value)

        // Removing the device retires and cancels the active viewer.
        val (_, deviceRemovedJob) = launchSession(h, viewer, shared.id, ComputerMode.Terminal)
        assertEquals("shared-3", (viewer.page.value as ComputerViewerState.Active).host)
        devices = listOf(owned)
        invalidateDevices(h)
        assertTrue(deviceRemovedJob.isCancelled)
        assertNull(viewer.page.value)
    }
}
