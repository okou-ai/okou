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
