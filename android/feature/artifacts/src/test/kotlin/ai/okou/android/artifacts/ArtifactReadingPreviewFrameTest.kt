package ai.okou.android.artifacts

import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouTheme
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.size
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    application = ArtifactsTestApplication::class,
    qualifiers = "en-rUS-w412dp-h892dp-mdpi",
)
class ArtifactReadingPreviewFrameTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val politeLiveRegion =
        SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)

    @Test
    fun artifactReadingPreviewFrameOverlaysInProgressFeedbackWithoutShiftingContent() {
        val saveResult = mutableStateOf<ArtifactSaveResult?>(null)
        val sharing = mutableStateOf(false)
        val snackbar = SnackbarHostState()
        compose.setContent {
            OkouTheme(dark = false) {
                CompositionLocalProvider(LocalDestinationInteractive provides true) {
                    ArtifactReadingPreviewFrame(
                        header =
                            ArtifactReadingPreviewHeader(
                                UiR.drawable.okou_ic_description,
                                "Release Notes",
                                "Document",
                            ),
                        wide = false,
                        saveResult = saveResult.value,
                        sharing = sharing.value,
                        shareSnackbar = snackbar,
                        modifier = Modifier.size(360.dp, 480.dp),
                    ) {
                        Text("Body paragraph", Modifier.testTag("reading_frame_body"))
                    }
                }
            }
        }

        val savingLabel = compose.activity.getString(MediaR.string.artifact_saving)
        val sharePreparing = compose.activity.getString(MediaR.string.artifact_share_preparing)
        val body = compose.onNodeWithTag("reading_frame_body")
        val baseline = body.getUnclippedBoundsInRoot()

        compose.runOnIdle { saveResult.value = ArtifactSaveResult.Saving }
        compose.onNodeWithText(savingLabel).assertIsDisplayed().assert(politeLiveRegion)
        assertEquals(baseline, body.getUnclippedBoundsInRoot())

        compose.runOnIdle {
            saveResult.value = ArtifactSaveResult.Failed
            sharing.value = true
        }
        compose.onNodeWithText(sharePreparing).assertIsDisplayed()
        assertEquals(baseline, body.getUnclippedBoundsInRoot())

        compose.runOnIdle { sharing.value = false }
        compose.onNodeWithText(savingLabel).assertDoesNotExist()
        compose.onNodeWithText(sharePreparing).assertDoesNotExist()
        compose
            .onNodeWithText(compose.activity.getString(MediaR.string.artifact_save_failed))
            .assertDoesNotExist()
        assertEquals(baseline, body.getUnclippedBoundsInRoot())
    }
}
