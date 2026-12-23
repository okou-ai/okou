package ai.okou.android.state

import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MediaSavedStateTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun imageViewerStateSavesCurrentAndPendingViewpointsAcrossRestoration() {
        val restoration = StateRestorationTester(compose)
        var liveViewpoint: ArtifactImageViewpoint? = ArtifactImageViewpoint(2.5f, 120f, 80f)
        lateinit var viewer: ArtifactImageViewerState
        restoration.setContent { viewer = rememberArtifactImageViewerState { liveViewpoint } }

        compose.runOnIdle { assertNull(viewer.pendingViewpoint) }

        restoration.emulateSavedInstanceStateRestore()

        compose.runOnIdle {
            assertEquals(ArtifactImageViewpoint(2.5f, 120f, 80f), viewer.pendingViewpoint)
            liveViewpoint = ArtifactImageViewpoint(1f, 0f, 0f)
        }

        // Unconsumed pendingViewpoint takes precedence over liveViewpoint on subsequent saves.
        restoration.emulateSavedInstanceStateRestore()

        compose.runOnIdle {
            assertEquals(ArtifactImageViewpoint(2.5f, 120f, 80f), viewer.pendingViewpoint)
            viewer.pendingViewpoint = null
            liveViewpoint = null
        }

        restoration.emulateSavedInstanceStateRestore()

        compose.runOnIdle { assertNull(viewer.pendingViewpoint) }
    }
}
