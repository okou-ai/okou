package ai.okou.android

import ai.okou.android.chat.ComposerDestination
import ai.okou.android.chat.ComposerDestinationOverlay
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = TestOkouApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ComposerDestinationOverlayTest {
    private val animationScale = mutableFloatStateOf(1f)
    private val motion =
        object : MotionDurationScale {
            override val scaleFactor: Float
                get() = animationScale.floatValue
        }

    @get:Rule val compose = createComposeRule(ComposeUiTestConfig(motion))

    private fun showComposer(
        project: State<String?>,
        endInset: Dp = 0.dp,
        onSelect: (() -> Unit)? = null,
        onConfirmationApplied: () -> Unit = {},
    ) {
        compose.setContent {
            val destination =
                project.value?.let {
                    ComposerDestination(it, R.drawable.ic_folder, endInset, onSelect)
                }
            MaterialTheme(colorScheme = lightColorScheme(secondaryContainer = Color.Black)) {
                Column(Modifier.fillMaxSize().background(Color.White).testTag("composer_host")) {
                    Box(Modifier.weight(1f).fillMaxWidth().testTag("transcript"))
                    ComposerDestinationOverlay(destination) { cardAnchor ->
                        Box(Modifier.fillMaxWidth().height(56.dp).then(cardAnchor).testTag("card"))
                    }
                }
            }
            if (destination == null) SideEffect(onConfirmationApplied)
        }
    }

    @Test
    fun aLongDestinationAppearsAboveTheCardWithoutMovingTheEditorOrCoveringTheCloseControl() {
        val name = mutableStateOf<String?>(null)
        val endInset = 48.dp
        showComposer(name, endInset)
        val card = compose.onNodeWithTag("card")
        val transcript = compose.onNodeWithTag("transcript")
        val cardBounds = card.getUnclippedBoundsInRoot()
        val transcriptBounds = transcript.getUnclippedBoundsInRoot()
        compose.runOnIdle { name.value = "A very long destination title ".repeat(8) }
        val hint =
            compose
                .onNodeWithTag("composer_destination", useUnmergedTree = true)
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
        assertEquals(cardBounds, card.getUnclippedBoundsInRoot())
        assertEquals(transcriptBounds, transcript.getUnclippedBoundsInRoot())
        assertEquals(cardBounds.left, hint.left)
        assertEquals(6f, (cardBounds.top - hint.bottom).value, 1f)
        assertTrue(hint.right <= cardBounds.right - endInset)
    }

    @Test
    fun confirmationFadesInPlaceWithTheAcceleratingCurve() {
        val project = mutableStateOf<String?>("Research")
        showComposer(project, onSelect = { error("The exiting chip must not open the picker") })
        val hint = compose.onNodeWithTag("composer_destination", useUnmergedTree = true)
        val card = compose.onNodeWithTag("card")
        val transcript = compose.onNodeWithTag("transcript")
        val host = compose.onNodeWithTag("composer_host")
        val initialHint = hint.assertIsDisplayed().getUnclippedBoundsInRoot()
        val initialCard = card.getUnclippedBoundsInRoot()
        val initialTranscript = transcript.getUnclippedBoundsInRoot()
        val hostBounds = host.getUnclippedBoundsInRoot()
        val (x, y) =
            with(compose.density) {
                ((initialHint.left + initialHint.right) / 2f - hostBounds.left).roundToPx() to
                    (initialHint.top - hostBounds.top + 2.dp).roundToPx()
            }
        fun opacity() = 1f - host.captureToImage().toPixelMap()[x, y].red

        fun awaitFirstFadeFrame() {
            // Start elapsed time at the first drawn animation step after recomposition.
            repeat(5) {
                compose.mainClock.advanceTimeByFrame()
                if (opacity() < 0.99f) return
            }
            error("The destination did not start fading")
        }

        compose.mainClock.autoAdvance = false
        try {
            assertEquals(1f, opacity(), 0.01f)
            compose.runOnIdle { project.value = null }
            awaitFirstFadeFrame()
            compose.mainClock.advanceTimeBy(48)
            assertEquals("Accelerated exit at 64ms", 0.706f, opacity(), 0.035f)
            assertEquals(
                initialHint,
                hint.assertIsDisplayed().assertHasNoClickAction().getUnclippedBoundsInRoot(),
            )
            compose.mainClock.advanceTimeBy(80)
            assertTrue("The layer is still visible at 144ms", opacity() > 0f)
            compose.mainClock.advanceTimeBy(32)
            assertEquals(0f, opacity(), 0.01f)
            hint.assertDoesNotExist()
            assertEquals(initialCard, card.getUnclippedBoundsInRoot())
            assertEquals(initialTranscript, transcript.getUnclippedBoundsInRoot())
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun reducedMotionRemovesTheDestinationOnTheConfirmationFrame() {
        animationScale.floatValue = 0f
        val project = mutableStateOf<String?>("Research")
        val confirmationApplied = AtomicBoolean()
        showComposer(project) { confirmationApplied.set(true) }
        val hint = compose.onNodeWithTag("composer_destination", useUnmergedTree = true)
        hint.assertIsDisplayed()
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle { project.value = null }
            // Let the Android looper deliver the snapshot notification between clock steps.
            compose.waitUntil(5_000) {
                compose.waitForIdle()
                if (!confirmationApplied.get()) compose.mainClock.advanceTimeByFrame()
                confirmationApplied.get()
            }
            hint.assertDoesNotExist()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }
}
