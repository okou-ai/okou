package ai.okou.android.artifacts

import ai.okou.android.web.AuthenticatedWebOpener
import ai.okou.android.web.LocalAuthenticatedWebOpener
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.testing.TestLifecycleOwner
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp",
    application = ArtifactsTestApplication::class,
)
class ArtifactBrowserReturnTest {
    @get:Rule
    val compose =
        createAndroidComposeRule<ComponentActivity>(
            ComposeUiTestConfig(inputMode = InputMode.Keyboard),
        )
    private val item = ArtifactItem("website", "Release site", ArtifactKind.Website, null)
    private val url = "https://fixture.okou.app/?version=1".toHttpUrl()
    private val ready =
        ArtifactPreviewState(
            item.id,
            item,
            ArtifactInfo(item, null, ArtifactResource.Site(url), browserUrl = url),
            content = ArtifactContent.WebsiteCover(null),
        )

    @Test
    fun browserReturnFocusWaitsForTheAuthorizedAction() {
        val preview = mutableStateOf(ready)
        lateinit var lifecycle: TestLifecycleOwner
        compose.setContent {
            lifecycle = remember { TestLifecycleOwner(Lifecycle.State.RESUMED) }
            CompositionLocalProvider(LocalLifecycleOwner provides lifecycle) {
                MaterialTheme {
                    ArtifactPreview(
                        source = ViewerMediaSource.Artifact(preview.value, model = null),
                        position = rememberScrollState(),
                        wide = false,
                        sourceChat = null,
                        restoreSourceFocus = false,
                        onSourceFocusRestored = {},
                        onSource = {},
                        chrome = ViewerPageChrome(shareSnackbar = remember { SnackbarHostState() }),
                        onBrowserLaunchFailure = null,
                    )
                }
            }
        }
        val action = compose.onNodeWithText("Open in browser")
        action.performClick().assertIsNotFocused()
        val activity = shadowOf(compose.activity)
        val intent = checkNotNull(activity.nextStartedActivity)
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals(url.toString(), intent.dataString)
        assertTrue(intent.hasExtra(CustomTabsIntent.EXTRA_SESSION))
        compose.runOnIdle {
            lifecycle.currentState = Lifecycle.State.STARTED
            preview.value = ready.copy(info = null, content = null)
        }
        action.assertDoesNotExist()
        compose.runOnIdle { lifecycle.currentState = Lifecycle.State.RESUMED }
        action.assertDoesNotExist()

        compose.runOnIdle { preview.value = ready }
        action.assertIsFocused()
        assertNull(activity.nextStartedActivity)
    }

    @Test
    fun sharedConversationOpensInAuthenticatedWebViewWhileHostedWebsiteUsesCustomTabs() {
        val shareUrl = "https://app.okou.ai/share/threads/share-1".toHttpUrl()
        val shareItem =
            ArtifactItem("share-1", "Q4 Launch Thread", ArtifactKind.SharedConversation, null)
        val shareState =
            ArtifactPreviewState(
                shareItem.id,
                shareItem,
                ArtifactInfo(
                    shareItem,
                    null,
                    ArtifactResource.Unsupported,
                    browserUrl = shareUrl,
                ),
                content = ArtifactContent.Unsupported,
            )
        val preview = mutableStateOf(shareState)
        val openedInApp = mutableListOf<Pair<HttpUrl, String>>()
        val opener =
            AuthenticatedWebOpener(
                canOpen = { it.host == "app.okou.ai" },
                open = { target, title -> openedInApp += target to title },
            )
        compose.setContent {
            val lifecycle = remember { TestLifecycleOwner(Lifecycle.State.RESUMED) }
            CompositionLocalProvider(
                LocalLifecycleOwner provides lifecycle,
                LocalAuthenticatedWebOpener provides opener,
            ) {
                MaterialTheme {
                    ArtifactPreview(
                        source = ViewerMediaSource.Artifact(preview.value, model = null),
                        position = rememberScrollState(),
                        wide = false,
                        sourceChat = null,
                        restoreSourceFocus = false,
                        onSourceFocusRestored = {},
                        onSource = {},
                        chrome = ViewerPageChrome(shareSnackbar = remember { SnackbarHostState() }),
                        onBrowserLaunchFailure = null,
                    )
                }
            }
        }
        val activity = shadowOf(compose.activity)
        compose.onNodeWithText("Open in browser").performClick()
        assertEquals(listOf(shareUrl to shareItem.title), openedInApp)
        assertNull(activity.nextStartedActivity)

        compose.runOnIdle { preview.value = ready }
        compose.onNodeWithText("Open in browser").performClick()
        val intent = checkNotNull(activity.nextStartedActivity)
        assertEquals(url.toString(), intent.dataString)
        assertTrue(intent.hasExtra(CustomTabsIntent.EXTRA_SESSION))
        assertEquals(1, openedInApp.size)
    }
}
