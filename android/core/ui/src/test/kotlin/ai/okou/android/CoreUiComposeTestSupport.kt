package ai.okou.android

import android.app.Dialog
import android.graphics.Insets
import android.view.Window
import android.view.WindowInsets
import androidx.activity.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.window.DialogWindowProvider
import androidx.test.ext.junit.rules.ActivityScenarioRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
abstract class CoreUiActivityFixture {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
}

@RunWith(RobolectricTestRunner::class)
abstract class CoreUiContentFixture {
    @get:Rule val compose = createComposeRule()
}

internal fun ComposeContentTestRule.setOkouContent(
    content: @Composable () -> Unit,
) = setContent { OkouTheme(dark = false, content = content) }

internal fun ComposeContentTestRule.setAnimationContent(
    scale: FloatState = mutableFloatStateOf(1f),
    content: @Composable () -> Unit,
): OkouAnimationClock {
    var clock: OkouAnimationClock? = null
    setOkouContent {
        clock = LocalOkouAnimationClock.current
        CompositionLocalProvider(LocalPlatformAnimationScale provides scale, content = content)
    }
    // Settling with auto-advance also checks that no frame loop survived the initial state.
    waitForIdle()
    return requireNotNull(clock).also { it.assertSubscribers(0) }
}

internal fun ComposeContentTestRule.checkReducedMotion(content: @Composable () -> Unit) {
    val clock = setAnimationContent(mutableFloatStateOf(0f), content)
    assertEquals(0L, clock.frameMillisState.longValue)
}

internal fun OkouAnimationClock.assertSubscribers(count: Int) {
    assertEquals("Clock subscribers", count, subscriberCount)
    assertEquals("Clock active", count > 0, active.value)
}

internal inline fun <T> ComposeTestRule.withManualClock(block: () -> T): T {
    mainClock.autoAdvance = false
    return try {
        block()
    } finally {
        mainClock.autoAdvance = true
    }
}

internal fun SemanticsNodeInteraction.bounds() = getUnclippedBoundsInRoot()

internal fun ComposeTestRule.advanceAndSettle(millis: Long) {
    mainClock.advanceTimeBy(millis)
    waitForIdle()
}

internal fun ComposeTestRule.updateAndSettle(action: () -> Unit) {
    runOnIdle(action)
    waitForIdle()
}

internal fun ComposeTestRule.drawFrame() {
    mainClock.advanceTimeByFrame()
    waitForIdle()
}

internal fun ComposeTestRule.drawFrames(count: Int) = repeat(count) { drawFrame() }

internal fun ComposeTestRule.dispatchSystemBack(dialog: Dialog? = null): Unit = runOnIdle {
    val target = dialog ?: ShadowDialog.getLatestDialog()
    (target as ComponentDialog).onBackPressedDispatcher.onBackPressed()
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
    .withKeyboardInput(recreate: Boolean = false, block: () -> Unit): Unit =
    withTouchMode(false) {
        if (recreate) activityRule.scenario.recreate()
        block()
    }
