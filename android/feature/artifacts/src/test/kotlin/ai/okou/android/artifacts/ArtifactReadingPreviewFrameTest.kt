package ai.okou.android.artifacts

import ai.okou.android.*
import ai.okou.android.core.media.R as MediaR
import androidx.compose.foundation.layout.size
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class)
@Config(qualifiers = "en-rUS-w412dp-h892dp-mdpi")
internal class ArtifactReadingPreviewFrameTest : ArtifactPreviewFixture() {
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
        val body = tag("reading_frame_body")
        val baseline = body.getUnclippedBoundsInRoot()
        compose.runOnIdle { saveResult.value = ArtifactSaveResult.Saving }
        text(savingLabel).assertIsDisplayed().assert(politeLiveRegion)
        assertEquals(baseline, body.getUnclippedBoundsInRoot())
        compose.runOnIdle {
            saveResult.value = ArtifactSaveResult.Failed
            sharing.value = true
        }
        text(sharePreparing).assertIsDisplayed()
        assertEquals(baseline, body.getUnclippedBoundsInRoot())
        compose.runOnIdle { sharing.value = false }
        text(savingLabel).assertDoesNotExist()
        text(sharePreparing).assertDoesNotExist()
        text(compose.activity.getString(MediaR.string.artifact_save_failed)).assertDoesNotExist()
        assertEquals(baseline, body.getUnclippedBoundsInRoot())
    }
}
