package ai.okou.android.chat

import ai.okou.android.LiveTransitionLayer
import ai.okou.android.designsystem.foundations.OkouMotion
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.rememberReducedMotion
import ai.okou.android.retainLivePageContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.lifecycle.Lifecycle
import kotlin.math.roundToInt

/**
 * One row above the composer's card: a notice, the voice drafts or the attachments. Its height, its
 * opacity and the gap below it follow one progress, on the surface's own timing, so the card and
 * whatever arrives above it move as one. While it leaves it keeps its last content and is out of
 * reach for touch, focus and TalkBack.
 */
@Composable
internal fun <T : Any> ComposerSlot(
    value: T?,
    modifier: Modifier = Modifier,
    content: @Composable (T) -> Unit,
) {
    val active = value != null
    val target = if (active) 1f else 0f
    val animated = animateFloatAsState(target, OkouMotion.composer(), label = "Composer slot")
    val reduced = rememberReducedMotion()
    val progress = { if (reduced) target else animated.value }
    val gone by remember { derivedStateOf { animated.value == 0f } }
    val shown = retainLivePageContent(active, value)
    if (shown == null || !active && (gone || reduced)) return
    LiveTransitionLayer(
        active,
        if (active) Lifecycle.State.RESUMED else Lifecycle.State.CREATED,
        modifier
            .fillMaxWidth()
            .clipToBounds()
            .layout { measurable, constraints ->
                val placeable = measurable.measure(constraints)
                val height = (placeable.height * progress()).roundToInt()
                layout(placeable.width, height) { placeable.placeRelative(0, 0) }
            }
            .graphicsLayer { alpha = progress() },
    ) {
        Box(Modifier.fillMaxWidth().padding(bottom = OkouSpace.sm)) { content(shown) }
    }
}
