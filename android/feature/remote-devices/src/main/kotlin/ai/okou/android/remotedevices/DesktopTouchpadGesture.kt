package ai.okou.android.remotedevices

import kotlin.math.hypot
import kotlin.math.roundToInt

/** One touch sequence from first down until all fingers lift. */
internal class DesktopTouchpadGesture(
    private val input: DesktopInput,
    private val density: Float,
    private val touchSlop: Float,
) {
    private var scrolling = false
    private var dragging = false
    private var totalX = 0f
    private var totalY = 0f
    private var remainderX = 0f
    private var remainderY = 0f

    /** Consume two-finger gestures even before a scroll, so they cannot also click. */
    fun pan(dx: Float, dy: Float, fingers: Int): Boolean {
        if (!scrolling && fingers > 1) {
            scrolling = true
            remainderX = 0f
            remainderY = 0f
        }
        if (scrolling && fingers < 2) return true
        if (!dragging) {
            totalX += dx
            totalY += dy
            if (hypot(totalX, totalY) <= touchSlop) return scrolling
            dragging = true
        }

        val scale = (if (scrolling) -1f else 3f) / density
        val x = remainderX + dx * scale
        val y = remainderY + dy * scale
        val stepX = x.roundToInt()
        val stepY = y.roundToInt()
        remainderX = x - stepX
        remainderY = y - stepY
        if (stepX != 0 || stepY != 0) {
            if (scrolling) input.scroll(stepX, stepY) else input.move(stepX, stepY)
        }
        return true
    }
}
