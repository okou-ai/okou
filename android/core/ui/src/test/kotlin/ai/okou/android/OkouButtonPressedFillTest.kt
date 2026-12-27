package ai.okou.android

import ai.okou.android.core.ui.R
import ai.okou.android.designsystem.components.actions.*
import ai.okou.android.designsystem.components.content.LocalChatCardActions
import ai.okou.android.designsystem.foundations.*
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h820dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OkouButtonPressedFillTest : CoreUiActivityFixture() {

    private fun sampleFill(tag: String, xOffset: Dp? = null): Color {
        val pixels = compose.onNodeWithTag(tag).captureToImage().toPixelMap()
        val x =
            if (xOffset != null) with(compose.density) { xOffset.roundToPx() } else pixels.width / 2
        return pixels[x, pixels.height / 2]
    }

    private fun Color.sum(): Float = red + green + blue

    @Test
    fun floatingPressShrinksTheContentOnlyWhenMotionIsEnabled() {
        val scale = mutableFloatStateOf(1f)
        compose.setAnimationContent(scale) {
            OkouFloatingSurface(onClick = {}, modifier = Modifier.testTag("button")) {
                Box(Modifier.size(80.dp).testTag("content"))
            }
        }
        val button = compose.onNodeWithTag("button")
        val content = compose.onNodeWithTag("content", useUnmergedTree = true)
        fun width() = content.fetchSemanticsNode().boundsInRoot.width
        val fullWidth = width()
        button.performTouchInput { down(center) }
        compose.waitForIdle()
        assertEquals(fullWidth * OkouMotion.pressedScale, width(), 0.5f)
        button.performTouchInput { up() }
        compose.updateAndSettle { scale.floatValue = 0f }
        button.performTouchInput { down(center) }
        compose.waitForIdle()
        assertEquals(fullWidth, width(), 0.5f)
        button.performTouchInput { up() }
    }

    @Test
    fun floatingSurfaceDefersPressedFillAnimationToDrawPhase() {
        lateinit var okou: OkouColors
        var contentCompositions = 0
        compose.setOkouContent {
            okou = LocalOkouColors.current
            // Suppress platform press ripple, whose fade runs on wall-clock time in Robolectric,
            // so pixel samples verify exact pressed-fill transitions under the test clock.
            CompositionLocalProvider(LocalRippleConfiguration provides null) {
                Box(Modifier.background(okou.tokens.background)) {
                    val modifier = Modifier.size(64.dp).testTag("floating_surface")
                    OkouFloatingSurface(onClick = {}, modifier = modifier) {
                        SideEffect { contentCompositions++ }
                        Box(Modifier.size(64.dp))
                    }
                }
            }
        }
        compose.waitForIdle()
        val initial = contentCompositions
        assertEquals(okou.floatingControl.toArgb(), sampleFill("floating_surface").toArgb())
        checkPressedFill(
            "floating_surface",
            okou.floatingControl,
            { contentCompositions },
            initial = initial,
            releaseFrames = 20,
        ) { pressed ->
            assertEquals(okou.floatingControlPressed.toArgb(), pressed.toArgb())
        }
    }

    private fun checkPressedFill(
        tag: String,
        rest: Color,
        compositions: () -> Int,
        offset: Dp? = null,
        initial: Int,
        releaseFrames: Int = 10,
        checkPressed: (Color) -> Unit,
    ) {
        val surface = compose.onNodeWithTag(tag)
        fun assertRest() = assertEquals(tag, rest.toArgb(), sampleFill(tag, offset).toArgb())
        fun settle(previous: Int, frames: Int, duration: Long): Int {
            compose.drawFrame()
            val started = compositions()
            assertTrue(tag, started <= previous + 1)
            compose.drawFrames(frames)
            assertEquals(tag, started, compositions())
            compose.advanceAndSettle(duration)
            assertEquals(tag, started, compositions())
            return started
        }
        compose.withManualClock {
            surface.performTouchInput { down(center) }
            val pressed = settle(initial, 10, 400)
            checkPressed(sampleFill(tag, offset))
            surface.performTouchInput { up() }
            settle(pressed, releaseFrames, 1000)
            assertRest()
        }
    }

    @Test
    fun actionSurfacesDeferPressedFillAndSkipTransparentTextAnimation() {
        lateinit var okou: OkouColors
        var primaryCompositions = 0
        var outlineCompositions = 0
        var cardCompositions = 0
        var textCompositions = 0
        var observedActionRipple = false
        var actionRipple: RippleConfiguration? = null
        compose.setOkouContent {
            okou = LocalOkouColors.current
            // Suppress platform press ripple, whose fade runs on wall-clock time in Robolectric,
            // so pixel samples verify exact pressed-fill transitions under the test clock.
            CompositionLocalProvider(LocalRippleConfiguration provides null) {
                Column(Modifier.background(okou.tokens.background)) {
                    OkouActionSurface(
                        onClick = {},
                        modifier = Modifier.testTag("primary_action"),
                        treatment = OkouActionTreatment.Primary,
                    ) {
                        val currentRipple = LocalRippleConfiguration.current
                        SideEffect {
                            observedActionRipple = true
                            actionRipple = currentRipple
                            primaryCompositions++
                        }
                        Text("Save")
                    }
                    OkouActionSurface(
                        onClick = {},
                        modifier = Modifier.testTag("outline_action"),
                        treatment = OkouActionTreatment.Outline,
                    ) {
                        SideEffect { outlineCompositions++ }
                        Text("Edit")
                    }
                    CompositionLocalProvider(LocalChatCardActions provides true) {
                        OkouActionSurface(
                            onClick = {},
                            modifier = Modifier.testTag("card_action"),
                            treatment = OkouActionTreatment.Primary,
                        ) {
                            SideEffect { cardCompositions++ }
                            Text("Allow")
                        }
                    }
                    OkouActionSurface(
                        onClick = {},
                        modifier = Modifier.testTag("text_action"),
                        treatment = OkouActionTreatment.Text,
                    ) {
                        SideEffect { textCompositions++ }
                        Text("Cancel")
                    }
                }
            }
        }
        compose.waitForIdle()
        assertTrue(observedActionRipple)
        assertNull(actionRipple)

        assertEquals(
            "Card action surface keeps 44dp visual height inside 48dp touch target",
            44f,
            compose.onNodeWithTag("card_action").getUnclippedBoundsInRoot().height.value,
            0.5f,
        )

        val background = okou.tokens.background
        val primaryColors = okou.primaryAction to okou.primaryActionPressed
        val tonalRest = okou.tonalFill.compositeOver(background)
        val tonalPressed =
            okou.tokens.statePressed.compositeOver(okou.tonalFill).compositeOver(background)
        val tonalColors = tonalRest to tonalPressed
        val cases =
            listOf(
                Triple("primary_action", primaryColors, { primaryCompositions }),
                Triple("outline_action", tonalColors, { outlineCompositions }),
                Triple("card_action", primaryColors, { cardCompositions }),
            )
        for ((tag, colors, readCount) in cases) {
            val (restColor, pressedColor) = colors
            assertEquals(tag, restColor.toArgb(), sampleFill(tag, 5.dp).toArgb())
            checkPressedFill(tag, restColor, readCount, 5.dp, readCount()) { pressed ->
                assertTrue(
                    "$tag reaches its pressed fill",
                    pressed.sum() <= pressedColor.sum() + 0.01f,
                )
            }
        }

        compose.withManualClock {
            val textBefore = textCompositions
            val textButton = compose.onNodeWithTag("text_action")
            textButton.performTouchInput { down(center) }
            repeat(12) { compose.drawFrame() }
            textButton.performTouchInput { up() }
            repeat(12) { compose.drawFrame() }
            assertEquals(textBefore, textCompositions)
        }
    }

    @Test
    fun floatingIconButtonDeepensWhenEnabledAndStaysStaticWhenDisabled() {
        lateinit var okou: OkouColors
        var enabledClicks = 0
        var disabledClicks = 0
        compose.setOkouContent {
            okou = LocalOkouColors.current
            CompositionLocalProvider(LocalRippleConfiguration provides null) {
                Column(Modifier.background(okou.tokens.background)) {
                    OkouFloatingIconButton(
                        icon = R.drawable.okou_ic_check,
                        contentDescription = "Confirm",
                        onClick = { enabledClicks++ },
                        modifier = Modifier.testTag("floating_icon_enabled"),
                    )
                    OkouFloatingIconButton(
                        icon = R.drawable.okou_ic_check,
                        contentDescription = "Locked",
                        onClick = { disabledClicks++ },
                        modifier = Modifier.testTag("floating_icon_disabled"),
                        enabled = false,
                    )
                }
            }
        }
        compose.waitForIdle()

        val enabledNode = compose.onNodeWithTag("floating_icon_enabled")
        enabledNode.assertContentDescriptionEquals("Confirm")
        val expected = okou.floatingControl.toArgb()
        assertEquals(expected, sampleFill("floating_icon_enabled", 8.dp).toArgb())
        enabledNode.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(600)
        val expectedValue = okou.floatingControlPressed.toArgb()
        assertEquals(expectedValue, sampleFill("floating_icon_enabled", 8.dp).toArgb())
        enabledNode.performTouchInput { up() }
        compose.advanceAndSettle(1_000)
        assertEquals(
            okou.floatingControl.toArgb(),
            sampleFill("floating_icon_enabled", 8.dp).toArgb(),
        )
        compose.runOnIdle { assertEquals(1, enabledClicks) }
        enabledNode.performClick()
        compose.runOnIdle { assertEquals(2, enabledClicks) }

        val disabledNode = compose.onNodeWithTag("floating_icon_disabled")
        assertEquals(
            okou.floatingControl.toArgb(),
            sampleFill("floating_icon_disabled", 8.dp).toArgb(),
        )
        disabledNode.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(600)
        assertEquals(
            okou.floatingControl.toArgb(),
            sampleFill("floating_icon_disabled", 8.dp).toArgb(),
        )
        disabledNode.performTouchInput { up() }
        compose.advanceAndSettle(600)
        assertEquals(0, disabledClicks)
    }

    @Test
    fun actionButtonInvokesUpdatedLocalFunctionReferenceAfterStateChange() {
        val dirty = mutableStateOf(false)
        val events = mutableListOf<String>()
        compose.setOkouContent {
            val isDirty = dirty.value
            fun close() {
                events += if (isDirty) "discard" else "close"
            }
            OkouActionButton("Cancel", onClick = ::close, treatment = OkouActionTreatment.Text)
        }
        compose.waitForIdle()
        compose.updateAndSettle { dirty.value = true }
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle { assertEquals(listOf("discard"), events) }
    }
}
