package ai.okou.android.artifacts

import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.*
import org.junit.Assert.assertEquals
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp",
    application = ArtifactsTestApplication::class,
)
class ArtifactPreviewRecoveryTest {
    @get:Rule val compose = createComposeRule()

    private val document = ArtifactItem("notes", "notes.md", ArtifactKind.File, null)
    private var retries = 0
    private var opened = 0
    private var browsed = 0

    private fun show(initial: ArtifactPreviewState): MutableState<ArtifactPreviewState> {
        val preview = mutableStateOf(initial)
        val openWith: () -> Unit = { opened++ }
        compose.setContent {
            MaterialTheme {
                ArtifactPreview(
                    source = ViewerMediaSource.Artifact(preview.value, model = null),
                    position = rememberScrollState(),
                    wide = false,
                    chrome =
                        ViewerPageChrome(recovery = ViewerRecovery({ retries++ }, openWith, true)),
                    onOpenWith = openWith,
                    onOpenInBrowser = { browsed++ },
                )
            }
        }
        return preview
    }

    @Test
    fun aFailedReadOffersToTryAgainOnlyWhereThatCanHelp() {
        val failed =
            ArtifactPreviewState(document.id, document, problem = ArtifactProblem.Temporary)
        val preview = show(failed)

        compose.onNodeWithTag("artifact_retry_button").assertIsDisplayed().performClick()
        compose.onNodeWithTag("artifact_open_with_button").assertIsDisplayed().performClick()
        assertEquals(1, retries)
        assertEquals(1, opened)

        compose.runOnIdle { preview.value = failed.copy(problem = ArtifactProblem.Denied) }
        compose.onNodeWithTag("artifact_retry_button").assertDoesNotExist()
    }

    @Test
    fun anUnsupportedWebArtifactOffersToOpenInTheBrowser() {
        val url = "https://app.okou.ai/share/threads/share-1".toHttpUrl()
        val shared = ArtifactItem("share-1", "Shared thread", ArtifactKind.SharedConversation, null)
        show(
            ArtifactPreviewState(
                shared.id,
                shared,
                ArtifactInfo(shared, null, ArtifactResource.Unsupported, browserUrl = url),
                content = ArtifactContent.Unsupported,
            ),
        )

        compose.onNodeWithText("No preview is available for this file").assertIsDisplayed()
        compose.onNodeWithText("Open in browser").assertIsDisplayed().performClick()
        assertEquals(1, browsed)
    }
}
