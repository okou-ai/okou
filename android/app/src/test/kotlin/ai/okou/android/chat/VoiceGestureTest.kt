package ai.okou.android.chat

import ai.okou.android.OkouTheme
import ai.okou.android.R
import ai.okou.android.TestOkouApplication
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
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
@Config(sdk = [35], qualifiers = "en-rUS-w320dp-h568dp", application = TestOkouApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class VoiceGestureTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private var recording by mutableStateOf<VoiceCapture?>(null)
    private val requests = mutableListOf<Boolean>()

    private fun holdMic(): SemanticsNodeInteraction {
        compose.setContent {
            OkouTheme(false) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomEnd) {
                    VoiceMicButton(
                        capture = { recording },
                        request = { hold ->
                            requests += hold
                            recording = VoiceCapture(hold)
                        },
                        enabled = true,
                    )
                }
            }
        }
        val mic =
            compose.onNodeWithContentDescription(compose.activity.getString(R.string.voice_record))
        mic.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(1000)
        compose.runOnIdle { assertEquals(listOf(true), requests) }
        return mic
    }

    @Test
    fun holdTracksBothBubblesAndConsumesReleaseWithoutStartingTapRecording() {
        val mic = holdMic()
        compose
            .onNodeWithText(compose.activity.getString(R.string.voice_release_draft))
            .assertIsDisplayed()
        mic.performTouchInput { moveTo(center - Offset(132.dp.toPx(), 28.dp.toPx())) }
        compose
            .onNodeWithText(compose.activity.getString(R.string.voice_release_text))
            .assertIsDisplayed()
        mic.performTouchInput {
            moveTo(center - Offset(28.dp.toPx(), 132.dp.toPx()))
            up()
        }
        compose.runOnIdle {
            assertEquals(listOf(true), requests)
            assertEquals(VoiceAction.Send, recording?.recorder?.requestedAction)
            recording = null
        }
        mic.performTouchInput {
            down(center)
            up()
        }
        compose.runOnIdle {
            assertEquals(listOf(true, false), requests)
            assertEquals(false, recording?.holding)
        }
    }

    @Test
    fun secondPointerDisarmsTheHighlightedSendTarget() {
        val mic = holdMic()
        mic.performTouchInput { moveTo(center - Offset(28.dp.toPx(), 132.dp.toPx())) }
        compose
            .onNodeWithText(compose.activity.getString(R.string.voice_release_send))
            .assertIsDisplayed()
        mic.performTouchInput {
            down(1, center)
            up(1)
            up(0)
        }
        compose.runOnIdle {
            assertEquals(VoiceAction.Draft, recording?.recorder?.requestedAction)
            assertEquals(listOf(true), requests)
        }
    }

    @Test
    fun bothTimerSizesKeepTabularDigitsAndTheSameWidthAcrossSeconds() {
        var elapsed by mutableIntStateOf(0)
        compose.setContent {
            OkouTheme(false) {
                Column {
                    VoiceTimer(elapsed)
                    VoiceTimer(elapsed, large = true)
                }
            }
        }
        fun widths(seconds: Int): List<Int> {
            compose.runOnIdle { elapsed = seconds }
            val label =
                compose.activity.getString(R.string.voice_time, seconds, VoiceCaptureSeconds)
            val timers = compose.onAllNodesWithText(label)
            return List(2) { index ->
                val layouts = mutableListOf<TextLayoutResult>()
                timers[index].assertIsDisplayed().performSemanticsAction(
                    SemanticsActions.GetTextLayoutResult,
                ) {
                    assertTrue(it(layouts))
                }
                val layout = layouts.single()
                assertEquals("tnum", layout.layoutInput.style.fontFeatureSettings)
                assertEquals(false, layout.hasVisualOverflow)
                layout.size.width
            }
        }
        val start = widths(0)
        for (seconds in listOf(11, 59, 60)) assertEquals(start, widths(seconds))
    }

    @Test
    fun narrowWindowWithLargeTextKeepsBothTargetsAndStableTimer() {
        val capture = VoiceCapture(holding = true).apply { seconds = 8 }
        compose.setContent {
            OkouTheme(true) {
                val density = LocalDensity.current.density
                CompositionLocalProvider(LocalDensity provides Density(density, fontScale = 2f)) {
                    Box(Modifier.fillMaxSize()) {
                        VoiceOverlay(capture, Offset(280f * density, 480f * density))
                    }
                }
            }
        }
        fun shown(id: Int) =
            compose.onNodeWithText(compose.activity.getString(id)).assertIsDisplayed()
        shown(R.string.voice_text)
        shown(R.string.composer_send)
        shown(R.string.voice_release_draft)
        compose.onNodeWithText("08 / 60 s").assertIsDisplayed()
        val targets = compose.runOnIdle { checkNotNull(capture.targets) }
        compose.runOnIdle {
            capture.seconds = 59
            capture.action = targets.hit(targets.send)
        }
        shown(R.string.voice_release_send)
        compose.onNodeWithText("59 / 60 s").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(targets, capture.targets)
            capture.action = targets.hit(targets.text)
        }
        shown(R.string.voice_release_text)
    }
}
