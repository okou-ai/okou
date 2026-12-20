package ai.okou.android

import android.graphics.Bitmap
import android.os.Looper
import android.view.WindowManager
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withContext
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertTrue
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

internal object WorkspaceKeyboardInputModeManager : InputModeManager {
    override val inputMode = InputMode.Keyboard

    override fun requestInputMode(inputMode: InputMode) = inputMode == this.inputMode
}

internal inline fun withTouchModeDisabled(block: () -> Unit) {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    instrumentation.setInTouchMode(false)
    try {
        block()
    } finally {
        instrumentation.resetInTouchMode()
    }
}

internal inline fun <A : ComponentActivity> AndroidComposeTestRule<ActivityScenarioRule<A>, A>
    .withKeyboardInput(
    recreate: Boolean = true,
    block: () -> Unit,
) = withTouchModeDisabled {
    if (recreate) activityRule.scenario.recreate()
    block()
}

internal inline fun withTestFontScale(
    scale: Float,
    noinline recreate: (() -> Unit)? = null,
    block: () -> Unit,
) {
    val previous = RuntimeEnvironment.getFontScale()
    try {
        RuntimeEnvironment.setFontScale(scale)
        recreate?.invoke()
        block()
    } finally {
        RuntimeEnvironment.setFontScale(previous)
    }
}

internal inline fun ComposeTestRule.runWithManualClock(block: () -> Unit) {
    mainClock.autoAdvance = false
    try {
        block()
    } finally {
        mainClock.autoAdvance = true
    }
}

internal inline fun <T> ComposeTestRule.runWithManualClockResult(block: () -> T): T {
    mainClock.autoAdvance = false
    return try {
        block()
    } finally {
        mainClock.autoAdvance = true
    }
}

internal inline fun releaseLatches(vararg latches: CountDownLatch, block: () -> Unit) {
    try {
        block()
    } finally {
        latches.forEach(CountDownLatch::countDown)
    }
}

internal inline fun <T> releaseLatchesResult(vararg latches: CountDownLatch, block: () -> T): T =
    try {
        block()
    } finally {
        latches.forEach(CountDownLatch::countDown)
    }

internal fun SemanticsNodeInteraction.textLayoutResult(): TextLayoutResult {
    val layouts = mutableListOf<TextLayoutResult>()
    performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
    return layouts.single()
}

internal fun httpStatusResponse(code: Int, retryAfter: String? = null): MockResponse =
    MockResponse().setResponseCode(code).apply {
        if (retryAfter != null) setHeader("Retry-After", retryAfter)
    }

internal fun ComposeTestRule.waitThroughRetries(condition: () -> Boolean) {
    val mainLooper = shadowOf(Looper.getMainLooper())
    waitUntil(10_000) {
        // Advance main-looper backoff in steps so real network callbacks can run between retries.
        mainLooper.idleFor(250, TimeUnit.MILLISECONDS)
        condition()
    }
}

internal fun ComposeTestRule.waitForRetryError(message: String) {
    waitThroughRetries { onAllNodesWithText(message).fetchSemanticsNodes().isNotEmpty() }
}

internal fun ComposeTestRule.openChatListSettings(settings: String = "Settings") {
    onNodeWithContentDescription(settings).performClick()
}

internal fun testPopupWindows() =
    WindowInspector.getGlobalWindowViews().filter {
        (it.layoutParams as? WindowManager.LayoutParams)?.type ==
            WindowManager.LayoutParams.TYPE_APPLICATION_SUB_PANEL
    }

internal fun testPngBytes(): ByteArray {
    val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
    try {
        return ByteArrayOutputStream().use { output ->
            assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
            output.toByteArray()
        }
    } finally {
        bitmap.recycle()
    }
}

internal fun ViewModelStore.viewModelScopeJobs(): List<Job> =
    keys().mapNotNull { key -> get(key)?.viewModelScope?.coroutineContext?.get(Job) }

@OptIn(ExperimentalCoroutinesApi::class)
internal suspend fun TestScope.drainScopeJobs(jobs: Iterable<Job>) {
    val active = jobs.filterNot(Job::isCompleted)
    if (active.isEmpty()) {
        runCurrent()
        return
    }
    withContext(NonCancellable) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (active.any { !it.isCompleted } && System.nanoTime() < deadline) {
            runCurrent()
            if (active.any { !it.isCompleted }) withContext(Dispatchers.Default) { delay(10) }
        }
        runCurrent()
    }
}

internal fun PixelMap.containsColor(expected: Color, tolerance: Float = 0.02f): Boolean =
    countColor(expected, tolerance) > 0

internal fun PixelMap.countColor(expected: Color, tolerance: Float = 0.02f): Int {
    var matches = 0
    for (y in 0 until height) {
        for (x in 0 until width) {
            val pixel = this[x, y]
            if (
                abs(pixel.red - expected.red) <= tolerance &&
                    abs(pixel.green - expected.green) <= tolerance &&
                    abs(pixel.blue - expected.blue) <= tolerance &&
                    abs(pixel.alpha - expected.alpha) <= tolerance
            ) {
                matches++
            }
        }
    }
    return matches
}
