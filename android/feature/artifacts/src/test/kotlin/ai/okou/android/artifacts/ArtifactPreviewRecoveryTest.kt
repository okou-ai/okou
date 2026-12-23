package ai.okou.android.artifacts

import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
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
                        ViewerPageChrome(
                            recovery = ViewerRecovery({ retries++ }, openWith, true),
                        ),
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
    fun aWebsiteWithoutACoverSaysSoAndOpensInTheBrowser() {
        val url = "https://fixture.okou.app/".toHttpUrl()
        val site = ArtifactItem("site", "Release site", ArtifactKind.Website, null)
        show(
            ArtifactPreviewState(
                site.id,
                site,
                ArtifactInfo(site, null, ArtifactResource.Site(url), browserUrl = url),
                content = ArtifactContent.WebsiteCover(null),
            ),
        )

        compose.onNodeWithText("No preview is available for this website").assertIsDisplayed()
        compose.onNodeWithText("Open in browser").assertIsDisplayed().performClick()
        assertEquals(1, browsed)
    }
}
