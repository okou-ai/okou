package ai.okou.android.artifacts

import ai.okou.android.*
import android.view.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp-mdpi",
    application = MediaTestApplication::class,
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ImageViewerPagerContainmentTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun mediaPlaybackControlBarRejectsFocusEntryWhenInactive() {
        var active by mutableStateOf(false)
        val barFocus = FocusRequester()
        val opened = mutableStateOf(false)
        val position = mutableLongStateOf(0L)
        val speed = mutableFloatStateOf(1f)
        val muted = mutableStateOf(false)

        val keyboardMode = keyboardInputModeManager()

        compose.setContent {
            CompositionLocalProvider(LocalInputModeManager provides keyboardMode) {
                MaterialTheme {
                    val controller =
                        rememberArtifactMediaPlayer(
                            content = null,
                            video = false,
                            active = active,
                            paging = false,
                            autoPlay = false,
                            localFile = null,
                            playerOpened = opened,
                            playbackPosition = position,
                            failed = false,
                            onRenewMediaAccess = null,
                            onPlaybackFailure = {},
                            playbackSpeed = speed,
                            muted = muted,
                        )
                    BoxWithConstraints(Modifier.size(360.dp, 120.dp).testTag("control_host")) {
                        MediaPlaybackControlBar(
                            controller = controller,
                            active = active,
                            layout = rememberPlaybackControlsLayout(constraints.maxWidth),
                            modifier = Modifier.focusRequester(barFocus),
                        )
                    }
                }
            }
        }

        compose.waitForIdle()
        compose.runOnIdle { assertFalse(barFocus.requestFocus()) }

        active = true
        compose.waitForIdle()
        compose.runOnIdle { assertTrue(barFocus.requestFocus()) }
    }
}
