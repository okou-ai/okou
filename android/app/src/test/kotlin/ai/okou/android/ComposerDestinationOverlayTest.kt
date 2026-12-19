package ai.okou.android

import ai.okou.android.chat.ComposerDestination
import ai.okou.android.chat.ComposerDestinationOverlay
import ai.okou.android.core.ui.R as UiR
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import java.util.concurrent.atomic.AtomicReference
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
        layoutDirection: LayoutDirection = LayoutDirection.Ltr,
        onDestinationApplied: (String?) -> Unit = {},
    ) {
        compose.setContent {
            val destination =
                project.value?.let {
                    ComposerDestination(it, UiR.drawable.okou_ic_folder, endInset, onSelect)
                }
            CompositionLocalProvider(LocalLayoutDirection provides layoutDirection) {
                MaterialTheme(colorScheme = lightColorScheme(secondaryContainer = Color.Black)) {
                    Column(
                        Modifier.fillMaxSize().background(Color.White).testTag("composer_host"),
                    ) {
                        Box(Modifier.weight(1f).fillMaxWidth().testTag("transcript"))
                        ComposerDestinationOverlay(destination) { cardAnchor ->
                            Box(
                                Modifier.fillMaxWidth()
                                    .height(56.dp)
                                    .then(cardAnchor)
                                    .testTag("card"),
                            )
                        }
                    }
                }
            }
            SideEffect { onDestinationApplied(destination?.name) }
        }
    }

    private fun setDestination(
        project: MutableState<String?>,
        applied: AtomicReference<String?>,
        name: String?,
    ) {
        compose.runOnIdle { project.value = name }
        // Let the Android looper deliver the snapshot notification between clock steps.
        compose.waitUntil(5_000) {
            compose.waitForIdle()
            if (applied.get() != name) compose.mainClock.advanceTimeByFrame()
            applied.get() == name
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
    fun firstSendTucksTheSelectedChipAndRejectionBringsItBackWithoutMovingTheLayout() {
        val project = mutableStateOf<String?>("Research")
        showComposer(
            project,
            onSelect = { error("The exiting chip must not open the picker") },
            layoutDirection = LayoutDirection.Rtl,
        )
        val hint = compose.onNodeWithTag("composer_destination", useUnmergedTree = true)
        val card = compose.onNodeWithTag("card")
        val transcript = compose.onNodeWithTag("transcript")
        val host = compose.onNodeWithTag("composer_host")
        val initialHint = hint.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val initialCard = card.getUnclippedBoundsInRoot()
        val initialTranscript = transcript.getUnclippedBoundsInRoot()
        val hostBounds = host.fetchSemanticsNode().boundsInRoot
        val x = (initialHint.center.x - hostBounds.left).toInt()
        val rows =
            with(compose.density) {
                val top = initialHint.top - hostBounds.top
                (top + 8.dp.toPx()).toInt()..(top + 26.dp.toPx()).toInt()
            }
        fun opacity(): Float {
            val pixels = host.captureToImage().toPixelMap()
            // Sample the black container even when the text crosses the probe during scaling.
            return 1f - rows.minOf { pixels[x, it].red }
        }

        fun awaitMotionFrame(changed: (Float) -> Boolean) {
            // Start elapsed time at the first drawn animation step after recomposition.
            repeat(5) {
                compose.mainClock.advanceTimeByFrame()
                if (changed(opacity())) return
            }
            error("The destination did not start animating")
        }

        compose.mainClock.autoAdvance = false
        try {
            assertEquals(1f, opacity(), 0.01f)
            compose.runOnIdle { project.value = null }
            awaitMotionFrame { it < 0.99f }
            assertEquals("Selected colors are retained on exit", 0.981f, opacity(), 0.025f)
            compose.mainClock.advanceTimeBy(112)
            val opacityMidExit = opacity()
            assertEquals("Accelerating exit at 128ms", 0.467f, opacityMidExit, 0.035f)
            val exitingBounds =
                hint
                    .assertIsDisplayed()
                    .assertHasNoClickAction()
                    .assert(
                        SemanticsMatcher.keyIsDefined(SemanticsProperties.HideFromAccessibility),
                    )
                    .fetchSemanticsNode()
                    .boundsInRoot
            assertEquals(initialHint.right, exitingBounds.right, 1f)
            assertEquals(0.968f, exitingBounds.width / initialHint.width, 0.01f)
            val tuck = with(compose.density) { 8.dp.toPx() * (1f - opacityMidExit) }
            assertEquals(initialHint.bottom + tuck, exitingBounds.bottom, 1f)
            hint.performTouchInput { click() }
            compose.mainClock.advanceTimeBy(96)
            assertEquals(0f, opacity(), 0.01f)
            hint.assertDoesNotExist()

            compose.runOnIdle { project.value = "Research" }
            awaitMotionFrame { it > 0.05f }
            compose.mainClock.advanceTimeBy(48)
            assertEquals("Decelerating entry at 64ms", 0.764f, opacity(), 0.035f)
            val returningBounds = hint.assertHasClickAction().fetchSemanticsNode().boundsInRoot
            assertTrue(returningBounds.bottom > initialHint.bottom)
            compose.mainClock.advanceTimeBy(160)
            assertEquals(1f, opacity(), 0.01f)
            assertEquals(initialHint, hint.fetchSemanticsNode().boundsInRoot)
            assertEquals(initialCard, card.getUnclippedBoundsInRoot())
            assertEquals(initialTranscript, transcript.getUnclippedBoundsInRoot())
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun aFastRejectionReversesTheExitFromItsCurrentPosition() {
        val project = mutableStateOf<String?>("Research")
        val appliedDestination = AtomicReference<String?>()
        showComposer(project, onSelect = {}) { appliedDestination.set(it) }
        val hint = compose.onNodeWithTag("composer_destination", useUnmergedTree = true)
        val initial = hint.fetchSemanticsNode().boundsInRoot
        compose.mainClock.autoAdvance = false
        try {
            setDestination(project, appliedDestination, null)
            compose.mainClock.advanceTimeBy(96)
            val exiting = hint.assertHasNoClickAction().fetchSemanticsNode().boundsInRoot
            assertEquals(initial.left, exiting.left, 1f)
            assertTrue(exiting.bottom > initial.bottom + 1f)

            setDestination(project, appliedDestination, "Research")
            compose.mainClock.advanceTimeBy(48)
            val returning = hint.assertHasClickAction().fetchSemanticsNode().boundsInRoot
            assertTrue(returning.bottom > initial.bottom)
            assertTrue(returning.bottom < exiting.bottom)
            compose.mainClock.advanceTimeBy(200)
            assertEquals(initial, hint.fetchSemanticsNode().boundsInRoot)
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun reducedMotionAppliesBothChangesOnTheStateChangeFrame() {
        animationScale.floatValue = 0f
        val project = mutableStateOf<String?>("Research")
        val appliedDestination = AtomicReference<String?>()
        showComposer(project, onSelect = {}) { appliedDestination.set(it) }
        val hint = compose.onNodeWithTag("composer_destination", useUnmergedTree = true)
        val initial = hint.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        compose.mainClock.autoAdvance = false
        try {
            setDestination(project, appliedDestination, null)
            hint.assertDoesNotExist()
            setDestination(project, appliedDestination, "Research")
            assertEquals(initial, hint.assertHasClickAction().fetchSemanticsNode().boundsInRoot)
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun enabledDestinationChipDrawsOnSecondaryContainerKeyboardFocusOutline() {
        val keyboard =
            object : InputModeManager {
                override val inputMode = InputMode.Keyboard

                override fun requestInputMode(inputMode: InputMode) = true
            }
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        compose.setContent {
            CompositionLocalProvider(LocalInputModeManager provides keyboard) {
                OkouTheme(dark = false) {
                    Column(Modifier.fillMaxSize().background(colors.surface)) {
                        Box(Modifier.weight(1f).fillMaxWidth())
                        ComposerDestinationOverlay(
                            ComposerDestination(
                                "Research",
                                UiR.drawable.okou_ic_folder,
                                0.dp,
                                onSelect = {},
                            ),
                        ) { cardAnchor ->
                            Box(Modifier.fillMaxWidth().height(56.dp).then(cardAnchor))
                        }
                    }
                }
            }
        }
        val chip = compose.onNodeWithTag("composer_destination", useUnmergedTree = true)
        val before = chip.assertIsDisplayed().captureToImage().toPixelMap()
        chip.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        val after = chip.captureToImage().toPixelMap()
        assertTrue(
            "Enabled destination InputChip should draw an onSecondaryContainer keyboard focus outline",
            hasAddedColorPixels(before, after, colors.onSecondaryContainer.toArgb()),
        )
    }

    private fun hasAddedColorPixels(
        before: PixelMap,
        after: PixelMap,
        targetArgb: Int,
    ): Boolean {
        for (x in 0 until minOf(before.width, after.width)) {
            for (y in 0 until minOf(before.height, after.height)) {
                if (after[x, y].toArgb() == targetArgb && before[x, y].toArgb() != targetArgb) {
                    return true
                }
            }
        }
        return false
    }
}
