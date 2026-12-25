package ai.okou.android

import ai.okou.android.core.ui.R
import ai.okou.android.designsystem.components.actions.OkouFloatingIconButton
import ai.okou.android.designsystem.components.actions.OkouFloatingSurface
import ai.okou.android.designsystem.components.content.LocalChatCardActions
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouColors
import android.os.Looper
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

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
    fun floatingSurfaceDefersPressedFillAnimationToDrawPhase() {
        lateinit var okou: OkouColors
        var contentCompositions = 0
        compose.setOkouContent {
            okou = LocalOkouColors.current
            // Suppress platform press ripple, whose fade runs on wall-clock time in Robolectric,
            // so pixel samples verify exact pressed-fill transitions under the test clock.
            CompositionLocalProvider(LocalRippleConfiguration provides null) {
                Box(Modifier.background(okou.tokens.background)) {
                    OkouFloatingSurface(
                        onClick = {},
                        modifier = Modifier.size(64.dp).testTag("floating_surface"),
                    ) {
                        SideEffect { contentCompositions++ }
                        Box(Modifier.size(64.dp))
                    }
                }
            }
        }
        compose.waitForIdle()
        val initialCompositions = contentCompositions
        assertEquals(okou.floatingControl.toArgb(), sampleFill("floating_surface").toArgb())

        val surface = compose.onNodeWithTag("floating_surface")
        compose.withManualClock {
            surface.performTouchInput { down(center) }
            compose.drawFrame()
            val compositionsAfterPressStart = contentCompositions
            assertTrue(compositionsAfterPressStart <= initialCompositions + 1)

            repeat(10) { compose.drawFrame() }
            assertEquals(compositionsAfterPressStart, contentCompositions)
            compose.mainClock.advanceTimeBy(400)
            compose.waitForIdle()
            assertEquals(compositionsAfterPressStart, contentCompositions)
            assertEquals(
                okou.floatingControlPressed.toArgb(),
                sampleFill("floating_surface").toArgb(),
            )

            surface.performTouchInput { up() }
            compose.drawFrame()
            val compositionsAfterReleaseStart = contentCompositions
            assertTrue(compositionsAfterReleaseStart <= compositionsAfterPressStart + 1)

            repeat(20) { compose.drawFrame() }
            assertEquals(compositionsAfterReleaseStart, contentCompositions)
            compose.mainClock.advanceTimeBy(1_000)
            compose.waitForIdle()
            assertEquals(compositionsAfterReleaseStart, contentCompositions)
            assertEquals(okou.floatingControl.toArgb(), sampleFill("floating_surface").toArgb())
        }
    }

    @Test
    fun actionSurfacesDeferPressedFillAndSkipTransparentTextAnimation() {
        lateinit var okou: OkouColors
        var primaryCompositions = 0
        var outlineCompositions = 0
        var cardCompositions = 0
        var textCompositions = 0
        compose.setOkouContent {
            okou = LocalOkouColors.current
            Column(Modifier.background(okou.tokens.background)) {
                OkouActionSurface(
                    onClick = {},
                    modifier = Modifier.testTag("primary_action"),
                    treatment = OkouActionTreatment.Primary,
                ) {
                    SideEffect { primaryCompositions++ }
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
        compose.waitForIdle()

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
            val button = compose.onNodeWithTag(tag)
            var afterReleaseStart = 0
            compose.withManualClock {
                val beforePress = readCount()
                button.performTouchInput { down(center) }
                compose.drawFrame()
                val afterPressStart = readCount()
                assertTrue(tag, afterPressStart <= beforePress + 1)

                repeat(10) { compose.drawFrame() }
                assertEquals(tag, afterPressStart, readCount())
                compose.mainClock.advanceTimeBy(400)
                compose.waitForIdle()
                assertEquals(tag, afterPressStart, readCount())
                assertTrue(
                    "$tag reaches its pressed fill",
                    sampleFill(tag, 5.dp).sum() <= pressedColor.sum() + 0.01f,
                )

                button.performTouchInput { up() }
                compose.drawFrame()
                afterReleaseStart = readCount()
                assertTrue(tag, afterReleaseStart <= afterPressStart + 1)

                repeat(10) { compose.drawFrame() }
                assertEquals(tag, afterReleaseStart, readCount())
                compose.mainClock.advanceTimeBy(1_000)
                compose.waitForIdle()
                assertEquals(tag, afterReleaseStart, readCount())
            }
            // Material's Android RippleDrawable fades out on the main Looper/SystemClock rather
            // than Compose's virtual mainClock, so settle both clocks before sampling rest fill.
            compose.runOnIdle { shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS) }
            compose.waitForIdle()
            assertEquals(tag, afterReleaseStart, readCount())
            assertEquals(tag, restColor.toArgb(), sampleFill(tag, 5.dp).toArgb())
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
        assertEquals(
            okou.floatingControl.toArgb(),
            sampleFill("floating_icon_enabled", 8.dp).toArgb(),
        )
        enabledNode.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(600)
        assertEquals(
            okou.floatingControlPressed.toArgb(),
            sampleFill("floating_icon_enabled", 8.dp).toArgb(),
        )
        enabledNode.performTouchInput { up() }
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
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
        compose.mainClock.advanceTimeBy(600)
        compose.waitForIdle()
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
            OkouActionButton(
                label = "Cancel",
                onClick = ::close,
                treatment = OkouActionTreatment.Text,
            )
        }
        compose.waitForIdle()
        compose.runOnIdle { dirty.value = true }
        compose.waitForIdle()
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle { assertEquals(listOf("discard"), events) }
    }
}
