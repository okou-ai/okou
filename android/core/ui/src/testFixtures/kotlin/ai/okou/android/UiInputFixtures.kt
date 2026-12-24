package ai.okou.android

import ai.okou.android.web.AuthenticatedWebOpener
import androidx.annotation.RequiresApi
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.HttpUrl

@RequiresApi(33)
inline fun withTouchMode(enabled: Boolean, block: () -> Unit) {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    instrumentation.setInTouchMode(enabled)
    try {
        block()
    } finally {
        instrumentation.resetInTouchMode()
    }
}

fun keyboardInputModeManager(acceptAllRequests: Boolean = false): InputModeManager =
    object : InputModeManager {
        override val inputMode = InputMode.Keyboard

        override fun requestInputMode(inputMode: InputMode) =
            acceptAllRequests || inputMode == this.inputMode
    }

fun recordingWebOpener(openedInApp: MutableList<Pair<HttpUrl, String>>) =
    AuthenticatedWebOpener(
        canOpen = { it.host == "app.okou.ai" },
        open = { target, title -> openedInApp += target to title },
    )
