package ai.okou.android.remotedevices

import android.content.Context
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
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

        override suspend fun listDirectories(
            context: Context,
            host: String,
            path: String?,
            checkOwner: suspend () -> Unit,
        ): ComputerFolderResult = error("Unexpected directory read")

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
        deviceId: String,
        mode: ComputerMode,
        origin: ComputerSessionOrigin,
    ): Pair<ComputerViewerState.Attempt, Job> {
        val viewer = h.model.viewer
        h.model.openSession(deviceId, mode, origin)
        val attempt = checkNotNull(viewer.page.value).attempt
        val job =
            launch(start = CoroutineStart.UNDISPATCHED) {
                viewer.connect(attempt) { acquired ->
                    h.model.withSession(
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

            val viewer = h.model.viewer

            val (ownedDesktop, ownedDesktopJob) =
                launchSession(h, owned.id, ComputerMode.Desktop, ComputerSessionOrigin.Catalog)
            assertEquals("host-desktop", (viewer.page.value as ComputerViewerState.Active).host)
            assertSame(ownedDesktop, viewer.page.value?.attempt)
            assertNotNull(h.ui.recentAccess[owned.id])
            viewer.close()
            runCurrent()
            assertTrue(ownedDesktopJob.isCancelled)

            val (_, ownedTerminalJob) =
                launchSession(h, owned.id, ComputerMode.Terminal, ComputerSessionOrigin.Catalog)
            assertEquals("host-terminal", (viewer.page.value as ComputerViewerState.Active).host)
            viewer.close()
            runCurrent()
            assertTrue(ownedTerminalJob.isCancelled)

            // Shared devices connect from the list without owner presence probes.
            val (_, sharedDesktopJob) =
                launchSession(h, shared.id, ComputerMode.Desktop, ComputerSessionOrigin.Catalog)
            assertEquals("shared-desktop", (viewer.page.value as ComputerViewerState.Active).host)
            viewer.close()
            runCurrent()
            assertTrue(sharedDesktopJob.isCancelled)

            // Selecting another device in wide layout does not block a Catalog viewer.
            runStep { h.model.select(other.id) }
            val (_, sharedTerminalJob) =
                launchSession(h, shared.id, ComputerMode.Terminal, ComputerSessionOrigin.Catalog)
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

        val viewer = h.model.viewer
        val (_, noSelectionJob) =
            launchSession(h, device.id, ComputerMode.Desktop, ComputerSessionOrigin.Detail)
        assertTrue(noSelectionJob.isCompleted)
        assertEquals(
            ViewerFailure.Access,
            (viewer.page.value as ComputerViewerState.Recovery).reason,
        )

        val resourceNoSelection = runCatching {
            h.model.observeResources(device.id) {}
        }
            .exceptionOrNull()
        assertEquals(ViewerFailure.Access, (resourceNoSelection as? SessionException)?.failure)

        runStep { h.model.select(other.id) }
        val (_, wrongSelectionJob) =
            launchSession(h, device.id, ComputerMode.Terminal, ComputerSessionOrigin.Detail)
        assertTrue(wrongSelectionJob.isCompleted)
        assertEquals(
            ViewerFailure.Access,
            (viewer.page.value as ComputerViewerState.Recovery).reason,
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
        val (_, closedCatalogJob) =
            launchSession(h, device.id, ComputerMode.Desktop, ComputerSessionOrigin.Catalog)
        assertTrue(closedCatalogJob.isCompleted)
        assertEquals(
            ViewerFailure.Access,
            (viewer.page.value as ComputerViewerState.Recovery).reason,
        )
        assertEquals(0, h.service.reverifyCalls)

        val (_, detailDesktopJob) =
            launchSession(h, device.id, ComputerMode.Desktop, ComputerSessionOrigin.Detail)
        assertEquals("host-desktop", (viewer.page.value as ComputerViewerState.Active).host)
        viewer.close()
        runCurrent()
        assertTrue(detailDesktopJob.isCancelled)

        val (_, detailTerminalJob) =
            launchSession(h, device.id, ComputerMode.Terminal, ComputerSessionOrigin.Detail)
        assertEquals("host-terminal", (viewer.page.value as ComputerViewerState.Active).host)
        viewer.close()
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

        val viewer = h.model.viewer
        val (firstList, firstListJob) =
            launchSession(h, device.id, ComputerMode.Terminal, ComputerSessionOrigin.Catalog)
        assertTrue(firstListJob.isCompleted)
        assertEquals(
            ViewerFailure.Disconnected,
            (viewer.page.value as ComputerViewerState.Recovery).reason,
        )
        val (retryList, retryListJob) =
            launchSession(h, device.id, ComputerMode.Terminal, ComputerSessionOrigin.Catalog)
        assertSame(firstList.history, retryList.history)
        assertEquals("host-terminal", (viewer.page.value as ComputerViewerState.Active).host)
        viewer.close()
        runCurrent()
        assertTrue(retryListJob.isCancelled)

        failNext = true
        runStep {
            h.model.setOpen(open = true, catalogOpen = false)
            h.model.select(device.id)
        }
        val (firstDetail, firstDetailJob) =
            launchSession(h, device.id, ComputerMode.Desktop, ComputerSessionOrigin.Detail)
        assertTrue(firstDetailJob.isCompleted)
        assertEquals(
            ViewerFailure.Disconnected,
            (viewer.page.value as ComputerViewerState.Recovery).reason,
        )
        val (retryDetail, retryDetailJob) =
            launchSession(h, device.id, ComputerMode.Desktop, ComputerSessionOrigin.Detail)
        assertSame(firstDetail.desktop, retryDetail.desktop)
        assertEquals("host-desktop", (viewer.page.value as ComputerViewerState.Active).host)
        viewer.close()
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

            val viewer = h.model.viewer
            val (_, job) =
                launchSession(h, device.id, ComputerMode.Desktop, ComputerSessionOrigin.Catalog)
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
            val (_, backgroundJob) =
                launchSession(h, device.id, ComputerMode.Terminal, ComputerSessionOrigin.Catalog)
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
                launchSession(h, device.id, ComputerMode.Terminal, ComputerSessionOrigin.Catalog)
            assertTrue(startedWhileBackgrounded.isCompleted)
            assertEquals(
                ViewerFailure.Disconnected,
                (viewer.page.value as ComputerViewerState.Recovery).reason,
            )
            assertEquals(reverifyCountBefore, h.service.reverifyCalls)

            // Backgrounding an active session also recovers as Disconnected.
            h.service.reverifyHandler = {}
            runStep { h.model.foregroundChanged(true) }
            val (_, activeJob) =
                launchSession(h, device.id, ComputerMode.Terminal, ComputerSessionOrigin.Catalog)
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

        val viewer = h.model.viewer
        val (dismissedAttempt, dismissedJob) =
            launchSession(h, device.id, ComputerMode.Desktop, ComputerSessionOrigin.Catalog)
        assertEquals(1, h.service.reverifyCalls)

        viewer.close()
        runCurrent()
        assertTrue(dismissedJob.isCancelled)
        assertNull(viewer.page.value)
        assertTrue(recording.sessionCalls.isEmpty())

        // A stale attempt passed directly to withSession cannot reverify or dial.
        val staleFailure = runCatching {
            h.model.withSession(dismissedAttempt, DesktopSession(), onHost = {})
        }
            .exceptionOrNull()
        assertEquals(ViewerFailure.Access, (staleFailure as? SessionException)?.failure)
        assertEquals(1, h.service.reverifyCalls)

        // Replacing an active Desktop attempt with Terminal cancels Desktop and activates Terminal.
        h.service.reverifyHandler = {}
        val (_, desktopJob) =
            launchSession(h, device.id, ComputerMode.Desktop, ComputerSessionOrigin.Catalog)
        assertEquals("host-desktop", (viewer.page.value as ComputerViewerState.Active).host)

        val (terminalAttempt, terminalJob) =
            launchSession(h, device.id, ComputerMode.Terminal, ComputerSessionOrigin.Catalog)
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
        val viewer = h.model.viewer
        val (_, unauthorizedReverifyJob) =
            launchSession(h, device.id, ComputerMode.Desktop, ComputerSessionOrigin.Catalog)
        h.authorized = false
        reverifyGate.complete(Unit)
        runCurrent()
        assertTrue(unauthorizedReverifyJob.isCompleted)
        assertEquals(
            ViewerFailure.Access,
            (viewer.page.value as ComputerViewerState.Recovery).reason,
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
        val (_, midConnectJob) =
            launchSession(h, device.id, ComputerMode.Desktop, ComputerSessionOrigin.Catalog)
        assertEquals(1, recording.sessionCalls.size)
        h.authorized = false
        checkGate.complete(Unit)
        runCurrent()
        assertTrue(midConnectJob.isCompleted)
        assertEquals(0, authorizedCalls)
        assertEquals(
            ViewerFailure.Access,
            (viewer.page.value as ComputerViewerState.Recovery).reason,
        )

        // Leaving catalog retires and cancels an active Catalog session.
        h.authorized = true
        recording.sessionHandler = { _, _, checkOwner, onAuthorized ->
            checkOwner()
            onAuthorized()
            awaitCancellation()
        }
        val (_, activeCatalogJob) =
            launchSession(h, device.id, ComputerMode.Desktop, ComputerSessionOrigin.Catalog)
        assertTrue(viewer.page.value is ComputerViewerState.Active)
        runStep { h.model.setOpen(open = true, catalogOpen = false) }
        assertTrue(activeCatalogJob.isCancelled)
        assertNull(viewer.page.value)

        // Switching detail selection retires and cancels an active Detail session.
        runStep { h.model.select(device.id) }
        val (_, activeDetailJob) =
            launchSession(h, device.id, ComputerMode.Terminal, ComputerSessionOrigin.Detail)
        assertTrue(viewer.page.value is ComputerViewerState.Active)
        runStep { h.model.select(other.id) }
        assertTrue(activeDetailJob.isCancelled)
        assertNull(viewer.page.value)

        // Closing Computers retires and cancels an active session.
        runStep { h.model.select(device.id) }
        val (_, closingJob) =
            launchSession(h, device.id, ComputerMode.Desktop, ComputerSessionOrigin.Detail)
        assertTrue(viewer.page.value is ComputerViewerState.Active)
        runStep { h.model.setOpen(open = false) }
        assertTrue(closingJob.isCancelled)
        assertNull(viewer.page.value)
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

        val viewer = h.model.viewer

        // Host going offline stops an active session with Offline recovery.
        val (_, offlineJob) =
            launchSession(h, owned.id, ComputerMode.Desktop, ComputerSessionOrigin.Catalog)
        assertEquals("host-desktop", (viewer.page.value as ComputerViewerState.Active).host)
        desktopPresence = RemoteDeviceHostLiveState.Offline
        runStep { h.model.checkConnection(owned.id) }
        assertTrue(offlineJob.isCancelled)
        assertEquals(
            ViewerFailure.Offline,
            (viewer.page.value as ComputerViewerState.Recovery).reason,
        )

        // Host changing on directory update stops an active session with Disconnected recovery.
        val (_, activeHostChangeJob) =
            launchSession(h, shared.id, ComputerMode.Desktop, ComputerSessionOrigin.Catalog)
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
        val (_, suspendedHostChangeJob) =
            launchSession(h, shared.id, ComputerMode.Desktop, ComputerSessionOrigin.Catalog)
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
        val (_, modeRemovedJob) =
            launchSession(h, shared.id, ComputerMode.Desktop, ComputerSessionOrigin.Catalog)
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
        val (_, deviceRemovedJob) =
            launchSession(h, shared.id, ComputerMode.Terminal, ComputerSessionOrigin.Catalog)
        assertEquals("shared-3", (viewer.page.value as ComputerViewerState.Active).host)
        devices = listOf(owned)
        invalidateDevices(h)
        assertTrue(deviceRemovedJob.isCancelled)
        assertNull(viewer.page.value)
    }

    @Test
    fun catalogAndDetailSessionsSurviveHiddenCatalogPaneAcrossWideCompactTransitions() =
        runHarness { h ->
            val target = sessionDevice(id = "dev-target")
            val other =
                sessionDevice(id = "dev-other", desktopHost = "other-d", terminalHost = "other-t")
            val recording = RecordingSessionAccess()
            h.service.sessions = recording
            h.service.listDevicesHandler = { listOf(target, other) }
            runStep {
                h.model.setOpen(open = true, catalogOpen = true, catalogInScope = true)
                h.model.select(other.id)
            }

            // Wide -> compact hides the catalog list pane behind another selected detail while
            // staying in the Computers tab: the Catalog session stays active.
            val (catalogAttempt, catalogJob) =
                launchSession(h, target.id, ComputerMode.Desktop, ComputerSessionOrigin.Catalog)
            assertEquals(
                "host-desktop",
                (h.model.viewer.page.value as ComputerViewerState.Active).host,
            )

            runStep { h.model.setOpen(open = true, catalogOpen = false, catalogInScope = true) }
            assertTrue(catalogJob.isActive)
            assertSame(
                catalogAttempt,
                (h.model.viewer.page.value as ComputerViewerState.Active).attempt,
            )

            runStep { h.model.setOpen(open = true, catalogOpen = true, catalogInScope = true) }
            assertTrue(catalogJob.isActive)
            assertSame(
                catalogAttempt,
                (h.model.viewer.page.value as ComputerViewerState.Active).attempt,
            )

            // Leaving the Computers tab (for example to All search with a keyword) retires Catalog.
            runStep { h.model.setOpen(open = true, catalogOpen = false, catalogInScope = false) }
            assertTrue(catalogJob.isCancelled)
            assertNull(h.model.viewer.page.value)

            // Detail session survives compact <-> wide catalog visibility transitions.
            runStep {
                h.model.setOpen(open = true, catalogOpen = false, catalogInScope = true)
                h.model.select(target.id)
            }
            val (detailAttempt, detailJob) =
                launchSession(h, target.id, ComputerMode.Terminal, ComputerSessionOrigin.Detail)
            assertEquals(
                "host-terminal",
                (h.model.viewer.page.value as ComputerViewerState.Active).host,
            )

            runStep { h.model.setOpen(open = true, catalogOpen = true, catalogInScope = true) }
            assertTrue(detailJob.isActive)
            assertSame(
                detailAttempt,
                (h.model.viewer.page.value as ComputerViewerState.Active).attempt,
            )

            runStep { h.model.setOpen(open = true, catalogOpen = false, catalogInScope = true) }
            assertTrue(detailJob.isActive)
            assertSame(
                detailAttempt,
                (h.model.viewer.page.value as ComputerViewerState.Active).attempt,
            )

            // Switching detail selection retires the Detail session.
            runStep { h.model.select(other.id) }
            assertTrue(detailJob.isCancelled)
            assertNull(h.model.viewer.page.value)
        }

    @Test
    fun recoveryViewerRetiresOnScopeExitDetailSwitchRemovalAndModelClear() = runHarness { h ->
        val device = sessionDevice(id = "dev-1")
        val other =
            sessionDevice(id = "dev-other", desktopHost = "other-d", terminalHost = "other-t")
        var devices = listOf(device, other)
        val recording = RecordingSessionAccess()
        h.service.sessions = recording
        h.service.listDevicesHandler = { devices }
        runStep {
            h.model.setOpen(open = true, catalogOpen = true, catalogInScope = true)
            h.model.select(device.id)
        }

        // Pause moves an active Detail session into Recovery (emptying activeSessions).
        launchSession(h, device.id, ComputerMode.Desktop, ComputerSessionOrigin.Detail)
        runStep { h.model.foregroundChanged(false) }
        assertTrue(h.model.viewer.page.value is ComputerViewerState.Recovery)

        // Switching selected detail retires the Recovery viewer.
        runStep { h.model.select(other.id) }
        assertNull(h.model.viewer.page.value)

        // Leaving catalog scope retires a Catalog Recovery viewer.
        runStep { h.model.foregroundChanged(true) }
        launchSession(h, device.id, ComputerMode.Desktop, ComputerSessionOrigin.Catalog)
        runStep { h.model.foregroundChanged(false) }
        assertTrue(h.model.viewer.page.value is ComputerViewerState.Recovery)
        runStep { h.model.setOpen(open = true, catalogOpen = false, catalogInScope = false) }
        assertNull(h.model.viewer.page.value)

        // Removing the device retires a Recovery viewer.
        runStep {
            h.model.setOpen(open = true, catalogOpen = true, catalogInScope = true)
            h.model.foregroundChanged(true)
        }
        launchSession(h, device.id, ComputerMode.Terminal, ComputerSessionOrigin.Catalog)
        runStep { h.model.foregroundChanged(false) }
        assertTrue(h.model.viewer.page.value is ComputerViewerState.Recovery)
        runStep { h.model.foregroundChanged(true) }
        devices = listOf(other)
        invalidateDevices(h)
        assertNull(h.model.viewer.page.value)

        // Closing Computers and clearing the ViewModel retire Recovery viewers.
        launchSession(h, other.id, ComputerMode.Terminal, ComputerSessionOrigin.Catalog)
        runStep { h.model.foregroundChanged(false) }
        assertTrue(h.model.viewer.page.value is ComputerViewerState.Recovery)
        runStep { h.model.setOpen(open = false) }
        assertNull(h.model.viewer.page.value)

        val store = ViewModelStore()
        val factory = viewModelFactory {
            initializer {
                RemoteDeviceDirectoryModel(
                    service = h.service,
                    authorized = { true },
                    snapshotClock = h.clock,
                    onSessionFailure = {},
                )
            }
        }
        val clearedModel = ViewModelProvider(store, factory)[RemoteDeviceDirectoryModel::class.java]
        runStep { clearedModel.setOpen(open = true, catalogOpen = true) }
        clearedModel.openSession(other.id, ComputerMode.Desktop, ComputerSessionOrigin.Catalog)
        assertTrue(clearedModel.viewer.page.value is ComputerViewerState.Verifying)
        store.clear()
        assertNull(clearedModel.viewer.page.value)
    }

    @Test
    fun narrowedCatalogViewerRefreshesOwnHostPresenceOnReloadAndCanReconnect() = runHarness { h ->
        var target = sessionDevice(id = "dev-target", desktopHost = "t-d1", terminalHost = "t-t1")
        val other =
            sessionDevice(id = "dev-other", desktopHost = "other-d", terminalHost = "other-t")
        var targetOnline = true
        val recording = RecordingSessionAccess()
        h.service.sessions = recording
        h.service.listDevicesHandler = { listOf(target, other) }
        h.service.hostStatusHandler = { hostId ->
            val live =
                if (hostId.startsWith("t-") && !targetOnline) RemoteDeviceHostLiveState.Offline
                else RemoteDeviceHostLiveState.Online
            RemoteDeviceHostPresence(live, "2026-12-25T10:10:00Z")
        }
        runStep {
            h.model.setOpen(open = true, catalogOpen = true, catalogInScope = true)
            h.model.select(other.id)
        }

        // Start a Catalog-origin session on dev-target while dev-other is selected, then narrow.
        val (_, initialJob) =
            launchSession(h, target.id, ComputerMode.Desktop, ComputerSessionOrigin.Catalog)
        assertEquals("t-d1", (h.model.viewer.page.value as ComputerViewerState.Active).host)
        runStep { h.model.setOpen(open = true, catalogOpen = false, catalogInScope = true) }

        // Pause puts the viewer into Recovery; while paused the host reconnects with new host IDs.
        runStep { h.model.foregroundChanged(false) }
        assertTrue(initialJob.isCancelled)
        assertTrue(h.model.viewer.page.value is ComputerViewerState.Recovery)

        target = sessionDevice(id = "dev-target", desktopHost = "t-d2", terminalHost = "t-t2")
        h.service.hostCalls.clear()
        runStep { h.model.foregroundChanged(true) }

        assertTrue("t-d2" in h.service.hostCalls)
        assertTrue("t-t2" in h.service.hostCalls)
        assertTrue("other-d" in h.service.hostCalls)
        assertEquals("t-d2", h.ui.sessionHost(target, ComputerMode.Desktop))
        assertEquals("t-t2", h.ui.sessionHost(target, ComputerMode.Terminal))

        val (_, reconnectedJob) =
            launchSession(h, target.id, ComputerMode.Desktop, ComputerSessionOrigin.Catalog)
        assertEquals("t-d2", (h.model.viewer.page.value as ComputerViewerState.Active).host)
        assertTrue(reconnectedJob.isActive)

        // Going Offline then recovering via a realtime directory reload while still narrowed also
        // re-probes dev-target so Reconnect succeeds without leaving dev-other's detail pane.
        targetOnline = false
        invalidateDevices(h)
        assertTrue(reconnectedJob.isCancelled)
        assertEquals(
            ViewerFailure.Offline,
            (h.model.viewer.page.value as ComputerViewerState.Recovery).reason,
        )

        targetOnline = true
        h.service.hostCalls.clear()
        invalidateDevices(h)
        assertTrue("t-d2" in h.service.hostCalls)
        assertEquals("t-d2", h.ui.sessionHost(target, ComputerMode.Desktop))

        val (_, recoveredJob) =
            launchSession(h, target.id, ComputerMode.Desktop, ComputerSessionOrigin.Catalog)
        assertEquals("t-d2", (h.model.viewer.page.value as ComputerViewerState.Active).host)
        assertTrue(recoveredJob.isActive)
        h.model.viewer.close()
        runCurrent()
        assertTrue(recoveredJob.isCancelled)
    }
}
