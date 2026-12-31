package ai.okou.android.chat

import ai.okou.android.state.rememberPageStateHolder
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.layout.AlignmentLine
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.layout.Remeasurement
import androidx.compose.ui.layout.RemeasurementModifier
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import kotlin.math.abs
import kotlin.math.roundToInt

sealed interface MarkdownDemand {
    // A top pin must keep the current blocks for one measure. Changing the top would
    // move the reader before the reverse list publishes its new bottom offset.
    data object Pinned : MarkdownDemand

    data object Full : MarkdownDemand

    // Fill one screen beyond what is visible. Refill when less than half remains.
    data class Viewport(val height: Int, val offset: Int = 0) : MarkdownDemand {
        val through = offset + height * 2
    }
}

fun (() -> MarkdownDemand).expandMarkdownWhen(requested: () -> Boolean): () -> MarkdownDemand = {
    val demand = this()
    if (demand != MarkdownDemand.Pinned && requested()) MarkdownDemand.Full else demand
}

// The list consumes a drag or fling before publishing its offset. Cover both ends
// of a large step until we know how much of it the list actually consumed.
class MarkdownScrollAhead(private val viewportHeight: Int) : NestedScrollConnection {
    internal val mounted = mutableSetOf<MeasuredBlocks>()
    internal var advance = 0
        private set

    override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
        if (abs(available.y) > viewportHeight / 2) {
            advance = available.y.roundToInt()
            for (blocks in mounted) blocks.extendIfNeeded(advance)
        }
        return Offset.Zero
    }

    override fun onPostScroll(
        consumed: Offset,
        available: Offset,
        source: NestedScrollSource,
    ): Offset {
        advance = 0
        return Offset.Zero
    }
}

val LocalMarkdownScrollAhead = compositionLocalOf<MarkdownScrollAhead?> { null }

// tops[n] is the exact height of the last n blocks. Only blocks below the window
// need space. The reverse timeline anchors the bottom, so the prefix can disappear.
private class BlockHeights {
    private var source: List<MarkdownBlock>? = null
    private var width = 0
    val tops = arrayListOf(0)
    var skipped = 0
    var endsInFrame = false

    fun start(
        blocks: List<MarkdownBlock>,
        maxWidth: Int,
        request: MarkdownDemand,
        below: Int,
        advance: Int,
    ) {
        // Parsed blocks are immutable. A new parse can change even earlier blocks.
        if (blocks !== source || width != maxWidth) {
            source = blocks
            width = maxWidth
            skipped = 0
        } else if (request != MarkdownDemand.Pinned) {
            skipped =
                if (request is MarkdownDemand.Viewport) {
                    // Keep one screen below the viewport and restore the destination of a fling.
                    val limit = below + minOf(0, advance) - request.height
                    if (limit <= 0) 0
                    else tops.binarySearch(limit).let { if (it >= 0) it else -it - 2 }
                } else 0
        }
        tops.subList(skipped + 1, tops.size).clear()
    }
}

internal class MeasuredBlocks : RemeasurementModifier {
    private lateinit var layout: Remeasurement
    private var needsMore: ((Int) -> Boolean)? = null
    private var trailing by mutableStateOf<Int?>(null)
    var first = 0

    override fun onRemeasurementAvailable(remeasurement: Remeasurement) {
        layout = remeasurement
    }

    fun placed(node: LayoutCoordinates, demand: MarkdownDemand) {
        if (demand !is MarkdownDemand.Viewport || demand.offset == 0) return
        // Actions and artifact cards can account for part of the list offset.
        // Until the Markdown itself clips at the bottom we cannot skip any of it.
        val visible = node.boundsInRoot()
        if (visible.isEmpty) return
        val below = (node.positionInRoot().y + node.size.height - visible.bottom).roundToInt()
        trailing = if (below > 0) (demand.offset - below).coerceAtLeast(0) else null
    }

    fun belowViewport(request: MarkdownDemand): Int {
        if (request !is MarkdownDemand.Viewport) return 0
        val inset = trailing ?: return 0
        return (request.offset - inset).coerceAtLeast(0)
    }

    fun observeDemand(tops: List<Int>, skipped: Int, demand: () -> MarkdownDemand) {
        val bottom = tops[skipped]
        val height = tops.last()
        val beforeFirst = tops.getOrNull(tops.lastIndex - 1) ?: 0
        val afterLast = tops.getOrNull(skipped + 1) ?: height
        // Observe boundary crossings, never each pixel of list motion. Leave a screen
        // of slack on the way back to avoid recycling on every direction change.
        val outside = { request: MarkdownDemand, advance: Int ->
            when (request) {
                MarkdownDemand.Pinned -> false
                MarkdownDemand.Full -> first > 0 || skipped > 0
                is MarkdownDemand.Viewport -> {
                    val below = belowViewport(request)
                    first > 0 &&
                        height <
                            request.offset + request.height + maxOf(request.height / 2, advance) ||
                        skipped > 0 && below + minOf(0, advance) < bottom + request.height / 2 ||
                        beforeFirst > request.through + request.height ||
                        below > afterLast + request.height * 3 / 2
                }
            }
        }
        needsMore = { advance -> outside(demand(), advance) }
        // A jump can leave a larger-than-needed window until the next pass. Another
        // jump or an explicit expansion must still invalidate that pass.
        derivedStateOf { demand().takeIf { outside(it, 0) } }.value
    }

    fun extendIfNeeded(advance: Int) {
        if (needsMore?.invoke(advance) == true) layout.forceRemeasure()
    }
}

@Composable
internal fun MarkdownLayout(
    blocks: List<MarkdownBlock>,
    style: TextStyle,
    modifier: Modifier,
    measureFromEnd: (() -> MarkdownDemand)?,
    block: @Composable (Int) -> Unit,
) {
    if (measureFromEnd == null) {
        Column(modifier) { repeat(blocks.size) { block(it) } }
        return
    }
    val scroll = LocalMarkdownScrollAhead.current
    // A resize invalidates the pixel distances but a pending pin still needs the
    // same first block. Keep that index separate from the measured heights.
    val heights =
        remember(LocalDensity.current, LocalLayoutDirection.current, style, scroll) {
            BlockHeights()
        }
    val measured = remember { MeasuredBlocks() }
    // A layout slot alone cannot retain horizontal scroll after the block is disposed.
    val states = rememberPageStateHolder()
    val footnotes = LocalMarkdownFootnotes.current
    val demand =
        if (footnotes == null) measureFromEnd
        else measureFromEnd.expandMarkdownWhen { footnotes.returnTo != null }
    if (scroll != null) {
        DisposableEffect(scroll, measured) {
            scroll.mounted.add(measured)
            onDispose { scroll.mounted.remove(measured) }
        }
    }
    SubcomposeLayout(
        modifier.then(measured).onGloballyPositioned { measured.placed(it, demand()) },
    ) { constraints ->
        val request = Snapshot.withoutReadObservation(demand)
        val advance = scroll?.advance ?: 0
        val childConstraints = constraints.copy(minWidth = 0, minHeight = 0)
        val placeables = mutableListOf<Placeable>()
        val below = Snapshot.withoutReadObservation { measured.belowViewport(request) }
        heights.start(blocks, constraints.maxWidth, request, below, advance)
        val tops = heights.tops
        val skipped = heights.skipped
        var height = tops.last()
        var width = 0
        for (index in blocks.lastIndex - skipped downTo 0) {
            if (request == MarkdownDemand.Pinned && index < measured.first) break
            if (request is MarkdownDemand.Viewport && height >= request.through + maxOf(0, advance))
                break
            val children =
                subcompose(index) { states.SaveableStateProvider(index) { block(index) } }
            // A block can emit several children or none, as with a gallery continuation.
            for (childIndex in children.indices.reversed()) {
                val child = children[childIndex].measure(childConstraints)
                if (height == 0)
                    heights.endsInFrame = child[ConversationFrameBottom] == child.height
                placeables.add(child)
                height += child.height
                width = maxOf(width, child.width)
            }
            tops.add(height)
        }
        measured.first = blocks.size - tops.lastIndex
        measured.observeDemand(tops, skipped, demand)
        // Keep the timeline's final-frame spacing while the last table or code is offscreen.
        val lines: Map<AlignmentLine, Int> =
            if (skipped > 0 && heights.endsInFrame) mapOf(ConversationFrameBottom to height)
            else emptyMap()
        layout(constraints.constrainWidth(width), constraints.constrainHeight(height), lines) {
            var top = 0
            for (index in placeables.indices.reversed()) {
                val child = placeables[index]
                child.placeRelative(0, top)
                top += child.height
            }
        }
    }
}
