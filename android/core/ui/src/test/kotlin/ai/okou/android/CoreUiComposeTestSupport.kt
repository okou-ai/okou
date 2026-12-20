package ai.okou.android

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.platform.app.InstrumentationRegistry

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

internal inline fun <A : ComponentActivity, T> AndroidComposeTestRule<ActivityScenarioRule<A>, A>
    .withKeyboardInput(
    recreate: Boolean = false,
    block: () -> T,
): T {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    instrumentation.setInTouchMode(false)
    return try {
        if (recreate) activityRule.scenario.recreate()
        block()
    } finally {
        instrumentation.resetInTouchMode()
    }
}
