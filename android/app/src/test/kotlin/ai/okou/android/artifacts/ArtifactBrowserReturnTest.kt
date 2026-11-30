package ai.okou.android.artifacts

import ai.okou.android.TestOkouApplication
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.testing.TestLifecycleOwner
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = TestOkouApplication::class)
class ArtifactBrowserReturnTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun browserReturnFocusWaitsForTheAuthorizedAction() {
        val item = ArtifactItem("website", "Release site", ArtifactKind.Website, null)
        val url = "https://fixture.okou.app/".toHttpUrl()
        val ready =
            ArtifactPreviewState(
                item.id,
                item,
                ArtifactInfo(item, null, ArtifactResource.Site(url), browserUrl = url),
                content = ArtifactContent.WebsiteCover(null),
            )
        val preview = mutableStateOf(ready)
        lateinit var lifecycle: TestLifecycleOwner
        val opened = mutableListOf<String>()
        val browser =
            object : UriHandler {
                override fun openUri(uri: String) {
                    opened.add(uri)
                }
            }
        compose.setContent {
            lifecycle = remember { TestLifecycleOwner(Lifecycle.State.RESUMED) }
            CompositionLocalProvider(
                LocalLifecycleOwner provides lifecycle,
                LocalUriHandler provides browser,
            ) {
                MaterialTheme {
                    ArtifactPreview(
                        preview.value,
                        rememberScrollState(),
                        wide = false,
                        source = null,
                        restoreSourceFocus = false,
                        onSourceFocusRestored = {},
                        onSource = {},
                        saveResult = null,
                        sharing = false,
                        shareSnackbar = null,
                    )
                }
            }
        }
        val action = compose.onNodeWithText("Open in browser")
        action.performClick().assertIsNotFocused()
        assertEquals(listOf(url.toString()), opened)
        compose.runOnIdle {
            lifecycle.currentState = Lifecycle.State.STARTED
            preview.value = ready.copy(info = null, content = null)
        }
        action.assertDoesNotExist()
        compose.runOnIdle { lifecycle.currentState = Lifecycle.State.RESUMED }
        action.assertDoesNotExist()

        compose.runOnIdle { preview.value = ready }
        action.assertIsFocused()
        assertEquals(listOf(url.toString()), opened)
    }
}
