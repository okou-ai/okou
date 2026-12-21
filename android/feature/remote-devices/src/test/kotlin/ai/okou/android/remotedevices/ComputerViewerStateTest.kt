package ai.okou.android.remotedevices

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

internal class ComputerViewerStateTest {
    @Test
    fun backExitsLiveFullscreenButDismissesAnInterruptedDesktop() {
        var dismissed = false
        val viewer = ComputerViewerState { dismissed = true }

        viewer.toggleFullscreen()
        assertTrue(viewer.fullscreen)
        viewer.back()
        assertFalse(viewer.fullscreen)
        assertFalse(dismissed)

        viewer.toggleFullscreen()
        viewer.fail(ViewerFailure.Disconnected)
        assertEquals(ViewerFailure.Disconnected, viewer.failure)
        assertFalse(viewer.fullscreen)
        viewer.back()
        assertTrue(dismissed)
    }
}
