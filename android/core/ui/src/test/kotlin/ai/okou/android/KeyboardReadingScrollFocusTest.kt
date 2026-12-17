package ai.okou.android

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class KeyboardReadingScrollFocusTest {
    @get:Rule val compose = createComposeRule(ComposeUiTestConfig(inputMode = InputMode.Keyboard))

    @Test
    fun descendantInputFocusDoesNotDrawReadingScrollOutline() {
        val scroll = ScrollState(0)
        val colors = lightColorScheme(onSurface = Color.Red, surface = Color.White)
        compose.setContent {
            MaterialTheme(colorScheme = colors) {
                Surface(color = Color.White) {
                    Box(
                        Modifier.size(200.dp, 120.dp)
                            .testTag("reading_box")
                            .keyboardReadingScroll(scroll),
                    ) {
                        val focus = remember { FocusRequester() }
                        val state = remember { TextFieldState() }
                        Column(Modifier.padding(16.dp)) {
                            OutlinedTextField(
                                state = state,
                                modifier =
                                    Modifier.fillMaxWidth()
                                        .focusRequester(focus)
                                        .testTag("child_input"),
                            )
                            Box(Modifier.fillMaxWidth().height(160.dp))
                        }
                        LaunchedEffect(Unit) { focus.requestFocus() }
                    }
                }
            }
        }

        compose.runOnIdle { assertTrue(scroll.canScrollForward) }
        compose.onNodeWithTag("child_input").assertIsFocused()
        val pixels = compose.onNodeWithTag("reading_box").captureToImage().toPixelMap()
        assertEquals(Color.White, pixels[2, pixels.height / 2])
    }

    @Test
    fun focusedScrollableReadingContainerDrawsViewportOutline() {
        val scroll = ScrollState(0)
        val colors = lightColorScheme(onSurface = Color.Red, surface = Color.White)
        compose.setContent {
            MaterialTheme(colorScheme = colors) {
                Surface(color = Color.White) {
                    Box(
                        Modifier.size(200.dp, 120.dp)
                            .testTag("reading_box")
                            .keyboardReadingScroll(scroll),
                    ) {
                        Box(Modifier.fillMaxWidth().height(240.dp))
                    }
                }
            }
        }

        compose.runOnIdle { assertTrue(scroll.canScrollForward) }
        val readingBox = compose.onNodeWithTag("reading_box")
        readingBox.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        val pixels = readingBox.captureToImage().toPixelMap()
        assertEquals(Color.Red, pixels[2, pixels.height / 2])
    }
}
