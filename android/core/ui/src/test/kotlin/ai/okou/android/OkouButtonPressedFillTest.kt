package ai.okou.android

import ai.okou.android.core.ui.R
import ai.okou.android.designsystem.components.actions.*
import ai.okou.android.designsystem.foundations.*
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h820dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OkouButtonPressedFillTest : CoreUiActivityFixture() {

    private fun sampleFill(tag: String): Int {
        val pixels = compose.onNodeWithTag(tag).captureToImage().toPixelMap()
        return pixels[with(compose.density) { 8.dp.roundToPx() }, pixels.height / 2].toArgb()
    }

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
        val rest = okou.floatingControl.toArgb()
        assertEquals(rest, sampleFill("floating_icon_enabled"))
        enabledNode.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(600)
        assertEquals(okou.floatingControlPressed.toArgb(), sampleFill("floating_icon_enabled"))
        enabledNode.performTouchInput { up() }
        compose.advanceAndSettle(1_000)
        assertEquals(rest, sampleFill("floating_icon_enabled"))
        compose.runOnIdle { assertEquals(1, enabledClicks) }

        val disabledNode = compose.onNodeWithTag("floating_icon_disabled").assertIsNotEnabled()
        disabledNode.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(600)
        assertEquals(rest, sampleFill("floating_icon_disabled"))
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
