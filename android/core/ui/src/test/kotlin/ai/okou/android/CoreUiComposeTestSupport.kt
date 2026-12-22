package ai.okou.android

import android.app.Dialog
import android.graphics.Insets
import android.view.Window
import android.view.WindowInsets
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.window.DialogWindowProvider
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.platform.app.InstrumentationRegistry
import org.robolectric.shadows.ShadowDialog

internal fun keyboardInputModeManager(acceptAllRequests: Boolean = false): InputModeManager =
    object : InputModeManager {
        override val inputMode = InputMode.Keyboard

        override fun requestInputMode(inputMode: InputMode) =
            acceptAllRequests || inputMode == this.inputMode
    }

internal class TestMotionDurationScale(initial: Float = 1f) : MotionDurationScale {
    val state = mutableFloatStateOf(initial)

    override val scaleFactor: Float
        get() = state.floatValue
}

internal inline fun <T> ComposeTestRule.withManualClock(block: () -> T): T {
    mainClock.autoAdvance = false
    return try {
        block()
    } finally {
        mainClock.autoAdvance = true
    }
}

internal fun ComposeTestRule.drawFrame() {
    mainClock.advanceTimeByFrame()
    waitForIdle()
}

internal fun ComposeTestRule.drawFrames(count: Int) {
    repeat(count) { drawFrame() }
}

internal fun ComposeTestRule.dispatchSystemBack(dialog: Dialog? = null) {
    runOnIdle {
        val target = dialog ?: ShadowDialog.getLatestDialog()
        (target as ComponentDialog).onBackPressedDispatcher.onBackPressed()
    }
}

internal fun ComposeTestRule.dispatchIme(
    visible: Boolean,
    dialog: Dialog? = null,
    bottomPx: (decorHeight: Int) -> Int = { 240 },
) {
    runOnIdle {
        val target = dialog ?: ShadowDialog.getLatestDialog()
        val decor = checkNotNull(target.window).decorView
        val ime = WindowInsets.Type.ime()
        val insets = if (visible) Insets.of(0, 0, 0, bottomPx(decor.height)) else Insets.NONE
        decor.dispatchApplyWindowInsets(
            WindowInsets.Builder().setInsets(ime, insets).setVisible(ime, visible).build(),
        )
    }
    waitForIdle()
}

@Composable
internal fun CaptureDialogWindow(onWindow: (Window) -> Unit) {
    val window = (LocalView.current.parent as? DialogWindowProvider)?.window
    SideEffect { window?.let(onWindow) }
}

internal inline fun <A : ComponentActivity> AndroidComposeTestRule<ActivityScenarioRule<A>, A>
    .withKeyboardInput(
    recreate: Boolean = false,
    block: () -> Unit,
) {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    instrumentation.setInTouchMode(false)
    try {
        if (recreate) activityRule.scenario.recreate()
        block()
    } finally {
        instrumentation.resetInTouchMode()
    }
}
