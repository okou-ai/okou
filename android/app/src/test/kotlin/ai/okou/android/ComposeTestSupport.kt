package ai.okou.android

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertTrue
import org.robolectric.RuntimeEnvironment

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
