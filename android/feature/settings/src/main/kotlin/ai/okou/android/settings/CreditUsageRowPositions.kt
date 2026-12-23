package ai.okou.android.settings

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInRoot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

@Composable
internal fun rememberUsageRowPositions(
    model: CreditUsageSettings?,
    scroll: ScrollState,
    state: CreditUsageState,
): UsageRowPositions? {
    if (state.selectedTab != CreditUsageTab.Mine || state.myData.value?.rows.isNullOrEmpty()) {
        return null
    }
    val scope = rememberCoroutineScope()
    return remember(model, scroll, state.myRange, state.timezone) {
        UsageRowPositions(scroll, scope)
    }
}

// The Settings column scrolls in pixels. Keyed rows keep their coordinates across insertions.
internal class UsageRowPositions(
    private val scroll: ScrollState,
    private val scope: CoroutineScope,
) {
    val modifier = Modifier.onPlaced(::placed)
    private val rows = mutableSetOf<LayoutCoordinates>()
    private var anchor: LayoutCoordinates? = null
    private var top = 0f

    // After composition the removed rows have detached, but survivors still have their old bounds.
    fun capture() {
        rows.removeAll { !it.isAttached }
        if (scroll.value == 0 || scroll.isScrollInProgress) return
        val first =
            rows
                .asSequence()
                .filter { !it.boundsInWindow().isEmpty }
                .minByOrNull { it.positionInRoot().y } ?: return
        anchor = first
        top = first.positionInRoot().y
    }

    fun release() {
        anchor = null
    }

    private fun placed(coordinates: LayoutCoordinates) {
        rows.add(coordinates)
        if (anchor !== coordinates) return
        release()
        val delta = coordinates.positionInRoot().y - top
        if (delta != 0f && !scroll.isScrollInProgress) {
            scope.launch(start = CoroutineStart.UNDISPATCHED) { scroll.scrollBy(delta) }
        }
    }
}
