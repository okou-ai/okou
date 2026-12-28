package ai.okou.android

import ai.okou.android.designsystem.foundations.OkouMotion
import ai.okou.android.web.AuthenticatedWebOpener
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.annotation.RequiresApi
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.*
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.test.platform.app.InstrumentationRegistry
import kotlin.math.abs
import kotlinx.coroutines.awaitCancellation
import okhttp3.HttpUrl
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowViewRootImpl

/** Robolectric sends window focus to the activity only. Call on the UI thread for a dialog. */
fun dispatchDialogWindowFocus() {
    val dialog = ShadowDialog.getShownDialogs().single { it.isShowing }
    val decor = checkNotNull(dialog.window).decorView
    Shadow.extract<ShadowViewRootImpl>(decor.parent).callWindowFocusChanged(true)
}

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

val focusReturnModes =
    listOf(
        InputMode.Touch to InputMode.Touch,
        InputMode.Touch to InputMode.Keyboard,
        InputMode.Keyboard to InputMode.Touch,
        InputMode.Keyboard to InputMode.Keyboard,
    )

@Composable
fun FocusReturnTestContent(
    mode: InputMode,
    interactive: Boolean = true,
    content: @Composable () -> Unit,
) {
    // Apply the mode with the replacement, before which the outgoing control still owns focus.
    val input = remember(mode) { testInputModeManager({ mode }) }
    Column {
        // Give Android a default focus target distinct from the return target.
        Button(onClick = {}) { Text("Anchor") }
        CompositionLocalProvider(
            LocalInputModeManager provides input,
            LocalDestinationInteractive provides interactive,
            content = content,
        )
    }
}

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

/**
 * Capture the idle glyph before clicking. Sample both sides of the deadline from the actual write.
 */
class CopyConfirmationPixels(
    private val label: String,
    private val advanceUntil: (Long) -> Unit,
    private val pixels: () -> IntArray,
) {
    private val idle = pixels().copyOf()

    fun assertIdle() = expect(idle, "expected the idle copy glyph")

    private fun expect(expected: IntArray, message: String) {
        if (!pixels().contentEquals(expected)) throw AssertionError("$label: $message")
    }

    fun assertInterval(copiedAt: Long, copyAgain: (() -> Long)? = null) {
        val confirmed = pixels().copyOf()
        if (confirmed.contentEquals(idle))
            throw AssertionError("$label: copy did not change the glyph")
        val duration = OkouMotion.confirmationMillis.toLong()
        val margin = 100L
        var deadline = copiedAt + duration
        if (copyAgain != null) {
            advanceUntil(copiedAt + duration / 2)
            expect(confirmed, "confirmation disappeared before the second copy")
            val second = copyAgain()
            if (second >= deadline) {
                throw AssertionError(
                    "$label: second copy at $second missed the first deadline $deadline",
                )
            }
            advanceUntil(deadline + margin)
            expect(confirmed, "the first deadline cleared a renewed confirmation")
            deadline = second + duration
        }
        advanceUntil(deadline - margin)
        expect(confirmed, "confirmation cleared before $deadline")
        advanceUntil(deadline + margin)
        expect(idle, "confirmation remained after $deadline")
    }
}

fun isRgbClose(actual: Color, expected: Color, tolerance: Float): Boolean =
    abs(expected.red - actual.red) <= tolerance &&
        abs(expected.green - actual.green) <= tolerance &&
        abs(expected.blue - actual.blue) <= tolerance

fun isColorClose(actual: Color, expected: Color, tolerance: Float): Boolean =
    isRgbClose(actual, expected, tolerance) && abs(expected.alpha - actual.alpha) <= tolerance
