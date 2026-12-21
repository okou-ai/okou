package ai.okou.android

import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager

internal fun keyboardInputModeManager(acceptAllRequests: Boolean = false): InputModeManager =
    object : InputModeManager {
        override val inputMode = InputMode.Keyboard

        override fun requestInputMode(inputMode: InputMode) =
            acceptAllRequests || inputMode == this.inputMode
    }
