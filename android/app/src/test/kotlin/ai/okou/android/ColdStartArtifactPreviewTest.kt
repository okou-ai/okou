package ai.okou.android

import ai.okou.android.artifacts.ArtifactsRoute
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = TestOkouApplication::class)
class ColdStartArtifactPreviewTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun restoredSearchPreviewCanCloseWhileWaitingForTheWorkspace() {
        var closed = false
        compose.setContent {
            OkouTheme(false) {
                ArtifactsRoute(
                    model = null,
                    threads = emptyList(),
                    listWidth = null,
                    onClose = { closed = true },
                    onSource = {},
                    searchArtifactId = "restored-artifact",
                )
            }
        }
        val close = compose.onNodeWithContentDescription("Close artifact preview")
        close.assertIsDisplayed().assertIsEnabled()
        compose.mainClock.advanceTimeBy(ContentReadFeedbackDelayMillis + 48)
        compose.onNodeWithTag("artifact_preview_loading").assertIsDisplayed()
        compose.onNodeWithTag("artifact_catalog").assertDoesNotExist()
        close.performClick()
        compose.runOnIdle { assertTrue(closed) }
    }
}
