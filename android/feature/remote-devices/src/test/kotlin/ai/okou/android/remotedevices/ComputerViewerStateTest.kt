package ai.okou.android.remotedevices

import ai.okou.android.remotedevices.ComputerViewerState as ViewerState
import kotlinx.coroutines.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

internal class ComputerViewerStateTest {
    private val viewer = ViewerState()

    private fun open(mode: ComputerMode, deviceId: String = "dev-1"): ViewerState.Attempt {
        viewer.open(deviceId, mode)
        return checkNotNull(viewer.page.value).attempt
    }

    @Test
    fun backExitsLiveFullscreenButDismissesAnInterruptedDesktop() = runTest {
        val attempt = open(ComputerMode.Desktop)
        val connection =
            launch(start = CoroutineStart.UNDISPATCHED) {
                viewer.connect(attempt) { acquired ->
                    acquired("desktop")
                    awaitCancellation()
                }
            }
        viewer.toggleFullscreen()
        assertTrue((viewer.page.value as ViewerState.Active).fullscreen)
        viewer.back()
        assertFalse((viewer.page.value as ViewerState.Active).fullscreen)
        assertTrue(connection.isActive)

        viewer.toggleFullscreen()
        viewer.interrupt()
        assertTrue(connection.isCancelled)
        val recovery = viewer.page.value as ViewerState.Recovery
        assertEquals(ViewerFailure.Disconnected, recovery.reason)
        viewer.back()
        assertNull(viewer.page.value)
    }

    @Test
    fun verificationMayPauseButAClosedAttemptCannotAcquireAHost() = runTest {
        val attempt = open(ComputerMode.Terminal)
        viewer.interrupt()
        assertTrue(viewer.page.value is ViewerState.Verifying)
        viewer.connect(attempt) { throw CancellationException("verification dismissed") }
        assertEquals(ViewerFailure.Access, (viewer.page.value as ViewerState.Recovery).reason)
        viewer.close()
        viewer.connect(attempt) { error("closed attempt restarted") }
        assertNull(viewer.page.value)
    }

    @Test
    fun switchingCancelsTheOldSessionAndALateFailureCannotReplaceItsSuccessor() = runTest {
        val terminal = open(ComputerMode.Terminal)
        val finish = CompletableDeferred<Unit>()
        val old =
            launch(start = CoroutineStart.UNDISPATCHED) {
                viewer.connect(terminal) { acquired ->
                    acquired("shell")
                    try {
                        awaitCancellation()
                    } finally {
                        withContext(NonCancellable) { finish.await() }
                        throw SessionException(ViewerFailure.Offline)
                    }
                }
            }

        val desktop = open(ComputerMode.Desktop)
        assertTrue(old.isCancelled)
        val active =
            launch(start = CoroutineStart.UNDISPATCHED) {
                viewer.connect(desktop) { acquired ->
                    acquired("screen")
                    awaitCancellation()
                }
            }
        finish.complete(Unit)
        old.join()
        assertSame(desktop, (viewer.page.value as ViewerState.Active).attempt)
        viewer.interrupt()
        assertTrue(active.isCancelled)
        val retry = open(ComputerMode.Desktop)
        assertNotSame(desktop, retry)
        assertSame(terminal.history, retry.history)
        viewer.close()
        assertNotSame(retry.history, open(ComputerMode.Terminal).history)
    }

    @Test
    fun hostExitLeavesFullscreenAndRequiresExplicitReconnect() = runTest {
        val first = open(ComputerMode.Desktop)
        viewer.connect(first) { acquired ->
            acquired("screen")
            viewer.toggleFullscreen()
        }
        viewer.toggleFullscreen()
        assertEquals(ViewerFailure.Disconnected, (viewer.page.value as ViewerState.Recovery).reason)
        viewer.connect(first) { error("failed attempt restarted") }
        viewer.connect(open(ComputerMode.Desktop)) { acquired ->
            acquired("screen")
            assertFalse((viewer.page.value as ViewerState.Active).fullscreen)
            throw SessionException(ViewerFailure.Unsupported)
        }
        assertEquals(ViewerFailure.Unsupported, (viewer.page.value as ViewerState.Recovery).reason)
    }

    @Test
    fun switchingDevicesStartsFreshAndAttemptOwnershipIgnoresStaleCalls() = runTest {
        val first = open(ComputerMode.Desktop, deviceId = "dev-1")
        first.desktop.control = false
        first.desktop.resolution = CaptureLimit.Qhd
        assertTrue(viewer.owns(first))

        val sameDevice = open(ComputerMode.Terminal, deviceId = "dev-1")
        assertSame(first.history, sameDevice.history)
        assertSame(first.desktop, sameDevice.desktop)
        assertFalse(viewer.owns(first))
        assertTrue(viewer.owns(sameDevice))

        val secondDevice = open(ComputerMode.Desktop, deviceId = "dev-2")
        assertNotSame(sameDevice.history, secondDevice.history)
        assertNotSame(sameDevice.desktop, secondDevice.desktop)
        assertTrue(secondDevice.desktop.control)
        assertEquals(CaptureLimit.FullHd, secondDevice.desktop.resolution)

        val job =
            launch(start = CoroutineStart.UNDISPATCHED) {
                viewer.connect(secondDevice) { acquired ->
                    acquired("host-2")
                    awaitCancellation()
                }
            }
        assertTrue(viewer.owns(secondDevice, "host-2"))
        assertFalse(viewer.owns(secondDevice, "host-1"))

        viewer.retire(first)
        viewer.fail(first, ViewerFailure.Offline)
        assertTrue(job.isActive)
        assertTrue(viewer.page.value is ViewerState.Active)

        viewer.fail(secondDevice, ViewerFailure.Offline)
        assertTrue(job.isCancelled)
        assertEquals(ViewerFailure.Offline, (viewer.page.value as ViewerState.Recovery).reason)
        assertFalse(viewer.owns(secondDevice, "host-2"))

        val third = open(ComputerMode.Terminal, deviceId = "dev-2")
        viewer.retire(third)
        assertNull(viewer.page.value)
    }

    @Test
    fun singleViewerTracksOriginPerAttemptAcrossCatalogAndDetailOpens() {
        viewer.open("dev-1", ComputerMode.Desktop, ComputerSessionOrigin.Catalog)
        val catalogAttempt = checkNotNull(viewer.page.value).attempt
        assertEquals(ComputerSessionOrigin.Catalog, catalogAttempt.origin)

        viewer.open("dev-1", ComputerMode.Terminal, ComputerSessionOrigin.Catalog)
        val switchedAttempt = checkNotNull(viewer.page.value).attempt
        assertEquals(ComputerSessionOrigin.Catalog, switchedAttempt.origin)
        assertSame(catalogAttempt.history, switchedAttempt.history)

        viewer.open("dev-2", ComputerMode.Desktop, ComputerSessionOrigin.Detail)
        val detailAttempt = checkNotNull(viewer.page.value).attempt
        assertEquals(ComputerSessionOrigin.Detail, detailAttempt.origin)
        assertNotSame(switchedAttempt.desktop, detailAttempt.desktop)
    }
}
