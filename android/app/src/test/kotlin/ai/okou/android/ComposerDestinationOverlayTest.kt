package ai.okou.android

import ai.okou.android.chat.ComposerDestinationOverlay
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = TestOkouApplication::class)
class ComposerDestinationOverlayTest {
    private val animationScale = mutableFloatStateOf(1f)
    private val motion =
        object : MotionDurationScale {
            override val scaleFactor: Float
                get() = animationScale.floatValue
        }

    @get:Rule val compose = createComposeRule(ComposeUiTestConfig(motion))

    @Test
    fun confirmationFadesInPlaceAndFinishesImmediatelyWithoutMotion() {
        val project = mutableStateOf<String?>("Research")
        compose.setContent {
            OkouTheme(dark = false) {
                Column(Modifier.fillMaxSize()) {
                    Box(Modifier.weight(1f).fillMaxWidth().testTag("transcript"))
                    ComposerDestinationOverlay(project.value) { cardAnchor ->
                        Box(Modifier.fillMaxWidth().height(56.dp).then(cardAnchor).testTag("card"))
                    }
                }
            }
        }
        val hint = compose.onNodeWithTag("composer_destination", useUnmergedTree = true)
        val card = compose.onNodeWithTag("card")
        val transcript = compose.onNodeWithTag("transcript")
        val initialHint = hint.assertIsDisplayed().getUnclippedBoundsInRoot()
        val initialCard = card.getUnclippedBoundsInRoot()
        val initialTranscript = transcript.getUnclippedBoundsInRoot()

        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle { project.value = null }
            compose.mainClock.advanceTimeBy(128)
            assertEquals(initialHint, hint.assertIsDisplayed().getUnclippedBoundsInRoot())
            compose.mainClock.advanceTimeBy(64)
            hint.assertDoesNotExist()
            assertEquals(initialCard, card.getUnclippedBoundsInRoot())
            assertEquals(initialTranscript, transcript.getUnclippedBoundsInRoot())

            compose.runOnIdle {
                animationScale.floatValue = 0f
                project.value = "Research"
            }
            compose.mainClock.advanceTimeByFrame()
            hint.assertIsDisplayed()
            compose.runOnIdle { project.value = null }
            compose.mainClock.advanceTimeByFrame()
            hint.assertDoesNotExist()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }
}
