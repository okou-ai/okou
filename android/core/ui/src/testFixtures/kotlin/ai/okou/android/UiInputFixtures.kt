package ai.okou.android

import ai.okou.android.web.AuthenticatedWebOpener
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.annotation.RequiresApi
import androidx.compose.runtime.*
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.input.*
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.awaitCancellation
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

fun testInputModeManager(
    mode: () -> InputMode,
    acceptRequests: (InputMode) -> Boolean = { it == mode() },
): InputModeManager =
    object : InputModeManager {
        override val inputMode: InputMode
            get() = mode()

        override fun requestInputMode(inputMode: InputMode) = acceptRequests(inputMode)
    }

fun keyboardInputModeManager(acceptAllRequests: Boolean = false): InputModeManager =
    testInputModeManager({ InputMode.Keyboard }) { acceptAllRequests || it == InputMode.Keyboard }

fun recordingWebOpener(openedInApp: MutableList<Pair<HttpUrl, String>>) =
    AuthenticatedWebOpener(
        canOpen = { it.host == "app.okou.ai" },
        open = { target, title -> openedInApp += target to title },
    )

class TestMotionDurationScale(val state: MutableFloatState) : MotionDurationScale {
    constructor(initial: Float = 1f) : this(mutableFloatStateOf(initial))

    override var scaleFactor by state
}

class TestImeController {
    @Volatile
    var connection: InputConnection? = null
        private set

    val interceptor = PlatformTextInputInterceptor { request, _ ->
        connection = request.createInputConnection(EditorInfo())
        try {
            awaitCancellation()
        } finally {
            connection = null
        }
    }
}

class RecordingClipboard(private val currentTimeMillis: () -> Long = { 0L }) : Clipboard {
    var rejection: RuntimeException? = null
    var attempts = 0
        private set

    var lastWriteTimeMillis = 0L
        private set

    private var entry: ClipEntry? = null

    fun clipText(): String? = entry?.clipData?.getItemAt(0)?.text?.toString()

    override suspend fun getClipEntry(): ClipEntry? = entry

    override suspend fun setClipEntry(clipEntry: ClipEntry?) {
        attempts++
        lastWriteTimeMillis = currentTimeMillis()
        rejection?.let { throw it }
        entry = clipEntry
    }
}
