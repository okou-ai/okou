package ai.okou.android.artifacts

import ai.okou.android.LocalOkouPagePull
import ai.okou.android.OkouPagePull
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChangeIgnoreConsumed
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.unit.Velocity
import kotlin.math.abs

/** How far down the page must be let go to leave, as a share of its height. */
private const val DismissFraction = 0.3f
/** A flick counts for where it would carry the page in this long, in seconds. */
private const val DismissFlingSeconds = 0.15f

/**
 * Pulling an open preview down to dismiss it, as an iOS sheet. The page's own drags come first:
 * - scrolling text pulls only when the drag begins at its top;
 * - a zoomed picture or PDF keeps the drag for panning ([PreviewPullLock]);
 * - a sideways drag stays with the pager;
 * - a second finger hands the gesture to the pinch.
 *
 * [LocalOkouPagePull] moves the page, because only its presenter can show what is under it.
 */
@Stable
internal class PreviewPull : NestedScrollConnection {
    var page: OkouPagePull? = null
    var enabled = true
    var height = 0f
    var locks by mutableIntStateOf(0)
    /** Set by a page whose own view takes every drag: whether it is at its top, unzoomed. */
    var atTop: (() -> Boolean)? = null

    private var presenter: OkouPagePull? = null
    private var offset = 0f
    private var held = false
    private var scrolled = false
    private var letGo = false

    val pulling: Boolean
        get() = presenter != null

    fun press() {
        held = true
        scrolled = false
        letGo = false
    }

    fun begin(): Boolean {
        if (pulling) return true
        if (!enabled || !held || scrolled || locks > 0 || height <= 0f) return false
        presenter = page?.presenter() ?: return false
        offset = 0f
        return true
    }

    /** Moves the page with the finger and returns how much of [change] it used. */
    fun drag(change: Float): Float {
        val moved = (offset + change).coerceAtLeast(0f) - offset
        offset += moved
        presenter?.pull(offset / height)
        return moved
    }

    fun release(velocity: Float) {
        held = false
        val target = presenter ?: return
        presenter = null
        letGo = true
        target.release(offset + velocity * DismissFlingSeconds > height * DismissFraction)
    }

    fun cancel() {
        held = false
        settleBack()
    }

    private fun settleBack() {
        presenter?.release(dismiss = false)
        presenter = null
    }

    override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset =
        if (pulling && source == NestedScrollSource.UserInput) Offset(0f, drag(available.y))
        else Offset.Zero

    override fun onPostScroll(
        consumed: Offset,
        available: Offset,
        source: NestedScrollSource,
    ): Offset {
        if (source != NestedScrollSource.UserInput) return Offset.Zero
        // A drag that scrolled the text ends at its top; the next one may pull.
        if (consumed.y != 0f) {
            scrolled = true
            if (offset == 0f) settleBack()
        }
        return if (available.y > 0f && begin()) Offset(0f, drag(available.y)) else Offset.Zero
    }

    override suspend fun onPreFling(available: Velocity): Velocity {
        if (!letGo) return Velocity.Zero
        letGo = false
        return available
    }
}

private val LocalPreviewPull = compositionLocalOf<PreviewPull?> { null }

@Composable
internal fun rememberPreviewPull(enabled: Boolean): PreviewPull {
    val pull = remember { PreviewPull() }
    val page = LocalOkouPagePull.current
    SideEffect {
        pull.page = page
        pull.enabled = enabled
    }
    return pull
}

@Composable
internal fun ProvidePreviewPull(pull: PreviewPull, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalPreviewPull provides pull, content = content)
}

/** Keeps the page in place while its reader needs a vertical drag, as when it is zoomed. */
@Composable
fun PreviewPullLock(locked: Boolean) {
    val pull = LocalPreviewPull.current
    if (pull == null || !locked) return
    DisposableEffect(pull) {
        pull.locks++
        onDispose { pull.locks-- }
    }
}

/**
 * Lets a page drawn by its own view be pulled. Such a view takes every drag before the page sees
 * it, so the pull is claimed first, and only while [atTop] holds.
 */
@Composable
fun PreviewPullClaim(active: Boolean, atTop: () -> Boolean) {
    val pull = LocalPreviewPull.current
    val latestAtTop by rememberUpdatedState(atTop)
    if (pull == null || !active) return
    DisposableEffect(pull) {
        val claim = { latestAtTop() }
        pull.atTop = claim
        onDispose { if (pull.atTop === claim) pull.atTop = null }
    }
}

internal fun Modifier.previewPullToDismiss(pull: PreviewPull): Modifier =
    nestedScroll(pull).pointerInput(pull) {
        try {
            detectPull(pull)
        } finally {
            pull.cancel()
        }
    }

private suspend fun PointerInputScope.detectPull(pull: PreviewPull) {
    var lastTap = Long.MIN_VALUE / 2
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        if (down.type != PointerType.Touch) return@awaitEachGesture
        pull.height = size.height.toFloat()
        pull.press()
        val claimed = pull.atTop?.invoke() == true
        val pass = if (claimed) PointerEventPass.Initial else PointerEventPass.Main
        // A drag that begins as a second tap is the picture's one-finger zoom.
        var decided = down.uptimeMillis - lastTap < viewConfiguration.doubleTapTimeoutMillis
        var carrying = false
        // The page moves under the finger, so its travel is summed from relative changes.
        var travel = Offset.Zero
        val tracker = VelocityTracker()
        tracker.addPosition(down.uptimeMillis, travel)
        while (true) {
            val event = awaitPointerEvent(pass)
            val change = event.changes.firstOrNull { it.id == down.id }
            if (change == null || event.changes.count { it.pressed } > 1) {
                pull.cancel()
                break
            }
            val step = change.positionChangeIgnoreConsumed()
            travel += step
            tracker.addPosition(change.uptimeMillis, travel)
            if (!change.pressed) {
                if (carrying) change.consume()
                if (!decided && !pull.pulling) lastTap = change.uptimeMillis
                pull.release(tracker.calculateVelocity().y)
                break
            }
            if (carrying) {
                pull.drag(step.y)
                change.consume()
            } else if (!decided && !pull.pulling) {
                val slop = viewConfiguration.touchSlop
                val heldFor = change.uptimeMillis - down.uptimeMillis
                when {
                    change.isConsumed || heldFor > viewConfiguration.longPressTimeoutMillis ->
                        decided = true
                    travel.y > slop && travel.y > abs(travel.x) -> {
                        decided = true
                        carrying = pull.begin()
                        if (carrying) {
                            pull.drag(travel.y - slop)
                            change.consume()
                        }
                    }
                    abs(travel.x) > slop || abs(travel.y) > slop -> decided = true
                }
            }
        }
    }
}
