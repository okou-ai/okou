package ai.okou.android.remotedevices

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

internal class ComputerViewerStateTest {
    private val viewer = ComputerViewerState()

    private fun open(mode: ComputerMode): ComputerViewerState.Attempt {
        viewer.open(mode)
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
        assertTrue((viewer.page.value as ComputerViewerState.Active).fullscreen)
        viewer.back()
        assertFalse((viewer.page.value as ComputerViewerState.Active).fullscreen)
        assertTrue(connection.isActive)

        viewer.toggleFullscreen()
        viewer.interrupt()
        assertTrue(connection.isCancelled)
        val recovery = viewer.page.value as ComputerViewerState.Recovery
        assertEquals(ViewerFailure.Disconnected, recovery.reason)
        viewer.back()
        assertNull(viewer.page.value)
    }

    @Test
    fun verificationMayPauseButAClosedAttemptCannotAcquireAHost() = runTest {
        val attempt = open(ComputerMode.Terminal)
        viewer.interrupt()
        assertTrue(viewer.page.value is ComputerViewerState.Verifying)
        viewer.connect(attempt) { throw CancellationException("verification dismissed") }
        assertEquals(
            ViewerFailure.Access,
            (viewer.page.value as ComputerViewerState.Recovery).reason,
        )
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
        assertSame(desktop, (viewer.page.value as ComputerViewerState.Active).attempt)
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
        assertEquals(
            ViewerFailure.Disconnected,
            (viewer.page.value as ComputerViewerState.Recovery).reason,
        )
        viewer.connect(first) { error("failed attempt restarted") }
        val retry = open(ComputerMode.Desktop)
        viewer.connect(retry) { acquired ->
            acquired("screen")
            assertFalse((viewer.page.value as ComputerViewerState.Active).fullscreen)
            throw SessionException(ViewerFailure.Unsupported)
        }
        assertEquals(
            ViewerFailure.Unsupported,
            (viewer.page.value as ComputerViewerState.Recovery).reason,
        )
    }
}
