package ai.okou.android.remotedevices

import kotlin.math.abs
import kotlin.math.hypot

// X11 keysyms understood by the Mac screen helper.
private const val Control = 0xffe3
private const val Command = 0xffeb
private const val Left = 0xff51
private const val Up = 0xff52
private const val Right = 0xff53
private const val Down = 0xff54

/** Decide once between pointing, dragging, scrolling, pinching and switching spaces. */
internal class MacTouchpadGesture(
    private val input: DesktopInput,
    density: Float,
    private val touchSlop: Float,
) {
    private enum class Mode {
        Pending,
        Point,
        Drag,
        Scroll,
        Pinch,
        Done,
    }

    private val owner = input.control.value
    // Apply slop here, then use the standard touchpad's relative motion and fractional scrolling.
    private val motion = DesktopTouchpadGesture(input, density, touchSlop = 0f)
    private val zoomStep = 12f * density
    private val swipeDistance = 32f * density
    private var mode = Mode.Pending
    private var fingers = 1
    private var lifting = false
    private var x = 0f
    private var y = 0f
    private var spread = 0f

    val canHold: Boolean
        get() =
            mode == Mode.Pending && fingers == 1 && owner != null && owner === input.control.value

    fun hold() {
        if (!canHold) return
        mode = Mode.Drag
        input.beginDrag()
    }

    fun pan(dx: Float, dy: Float, pressed: Int, radiusChange: Float = 0f) {
        if (mode == Mode.Done || owner == null || owner !== input.control.value) return
        if (pressed < fingers) {
            // Fingers rarely lift together. Never reinterpret the remaining finger as a new tap.
            lifting = true
            return
        }
        if (lifting || pressed > 4) return cancel()
        if (pressed > fingers) {
            if (mode != Mode.Pending) return cancel()
            fingers = pressed
            x = 0f
            y = 0f
            spread = 0f
            return
        }
        if (mode == Mode.Pending) {
            x += dx
            y += dy
            spread += radiusChange
            if (fingers >= 3) {
                if (maxOf(abs(x), abs(y)) >= swipeDistance) {
                    // A leftward swipe pulls the space to the right into view.
                    val arrow =
                        if (abs(x) > abs(y)) {
                            if (x < 0) Right else Left
                        } else if (y < 0) Up else Down
                    input.shortcut(Control, arrow)
                    mode = Mode.Done
                }
                return
            }
            val distance = hypot(x, y)
            if (maxOf(distance, abs(spread)) <= touchSlop) return
            mode =
                when {
                    fingers == 1 -> Mode.Point
                    // Compose reports the radius. Compare the full change in finger separation
                    // with the midpoint's travel, even when a fixed-finger pinch is off axis.
                    2f * abs(spread) > distance -> Mode.Pinch
                    else -> Mode.Scroll
                }
        } else if (mode == Mode.Pinch) {
            spread += radiusChange
        }
        if (mode == Mode.Pinch) {
            // Apps with standard Mac zoom shortcuts can zoom in discrete steps.
            if (abs(spread) >= zoomStep) {
                input.shortcut(Command, if (spread > 0) '='.code else '-'.code)
                spread = 0f
            }
        } else {
            motion.pan(dx, dy, fingers)
        }
    }

    fun finish() {
        if (owner === input.control.value && mode == Mode.Pending && fingers <= 2) {
            input.click(secondary = fingers == 2)
        }
        cancel()
    }

    fun cancel() {
        if (mode == Mode.Drag && owner === input.control.value) input.endDrag()
        mode = Mode.Done
    }
}
