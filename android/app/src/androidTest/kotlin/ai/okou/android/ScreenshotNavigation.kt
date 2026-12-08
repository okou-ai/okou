package ai.okou.android

import android.app.Instrumentation
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2

/** Native visibility and scroll synchronization for manual screenshot recipes. */
internal class ScreenshotNavigation(private val instrumentation: Instrumentation) {
    private val device = UiDevice.getInstance(instrumentation)

    fun await(selector: BySelector, matches: (UiObject2) -> Boolean = { true }): UiObject2 =
        awaitVisible(selector, visible(selector, matches))

    fun reveal(
        container: BySelector,
        target: BySelector,
        requireFullAction: Boolean = false,
    ): UiObject2 {
        val ready =
            visible(target) { item ->
                !requireFullAction ||
                    (item.isClickable &&
                        item.isEnabled &&
                        item.visibleBounds.height() >=
                            (48 * instrumentation.targetContext.resources.displayMetrics.density)
                                .toInt())
            }
        device.wait(ready, 600)?.let {
            return it
        }
        repeat(10) {
            val scrolled = scrollForward(container, 0.5f)
            device.wait(ready, 600)?.let {
                return it
            }
            // Content can still arrive after the container reaches its boundary.
            if (!scrolled) return awaitVisible(target, ready)
        }
        error("Expected visible native control within 10 scrolls: $target in $container")
    }

    fun scrollToEnd(container: BySelector) {
        repeat(10) {
            if (!scrollForward(container, 1f)) return
        }
        check(!canScrollForward(await(container))) {
            "Native scroll did not reach the end: $container"
        }
    }

    private fun canScrollForward(item: UiObject2) =
        item.accessibilityNodeInfo.actionList.any {
            it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        }

    private fun scrollForward(container: BySelector, amount: Float): Boolean {
        val scroll = await(container)
        if (!canScrollForward(scroll)) return false
        // Compose on API 35 can move without emitting the event UiObject2.scroll expects.
        // Its return value cannot distinguish a missing event from the end of the list.
        scroll.scroll(Direction.DOWN, amount)
        return true
    }

    private fun awaitVisible(selector: BySelector, condition: Condition<UiDevice, UiObject2?>) =
        checkNotNull(device.wait(condition, 10_000)) {
            "Expected visible native control: $selector"
        }

    private fun visible(selector: BySelector, matches: (UiObject2) -> Boolean) =
        object : Condition<UiDevice, UiObject2?> {
            override fun apply(value: UiDevice): UiObject2? =
                try {
                    // Refresh Compose nodes and bounds after scrolling or navigation.
                    check(instrumentation.uiAutomation.clearCache())
                    value.findObjects(selector).firstOrNull {
                        !it.visibleBounds.isEmpty && matches(it)
                    }
                } catch (_: StaleObjectException) {
                    null
                }
        }
}
