package ai.okou.android.chat

import ai.okou.android.state.rememberPageStateHolder
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import kotlin.math.abs
import kotlin.math.roundToInt

// A table references the entire reply for Copy. Only its rows affect its layout.
private fun MarkdownBlock?.sameLayoutAs(other: MarkdownBlock?): Boolean =
    if (this is MarkdownBlock.Table && other is MarkdownBlock.Table) rows == other.rows
    else this == other

sealed interface MarkdownDemand {
    // Keep tracking the bottom inset during temporary expansion. A footnote jump
    // can end at the first block without another scroll after the reference appears.
    val offset: Int

    // A top pin must keep the current blocks for one measure. Changing the top would
    // move the reader before the reverse list publishes its new bottom offset.
    data object Pinned : MarkdownDemand {
        override val offset = 0
    }

    // An older message can expose the beginning without needing the measured tail.
    data class Top(val height: Int) : MarkdownDemand {
        override val offset = 0
    }

    data class Full(override val offset: Int) : MarkdownDemand

    // Fill one screen beyond what is visible. Refill when less than half remains.
    data class Viewport(val height: Int, override val offset: Int = 0) : MarkdownDemand {
        val through = offset + height * 2
    }
}

fun (() -> MarkdownDemand).expandMarkdownWhen(requested: () -> Boolean): () -> MarkdownDemand = {
    val demand = this()
    if ((demand is MarkdownDemand.Viewport || demand is MarkdownDemand.Top) && requested())
        MarkdownDemand.Full(demand.offset)
    else demand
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
    private var source: List<MarkdownBlock> = emptyList()
    private var media: Map<String, List<MarkdownMediaSpan>> = emptyMap()
    private var width = 0
    var tops = arrayListOf(0)
        private set

    var skipped = 0
    var endsInFrame = false

    // A new parse may change earlier blocks too. Compare at the same source index,
    // including the preceding block that determines the gap above this one.
    inner class Previous(
        private val blocks: List<MarkdownBlock>,
        private val spans: Map<String, List<MarkdownMediaSpan>>,
        private val heights: List<Int>,
    ) {
        private fun unchanged(index: Int): Boolean {
            if (!blocks[index].sameLayoutAs(source[index])) return false
            // A new image can extend an earlier gallery without changing its paragraph.
            if (spans === media) return true
            val path = index.toString()
            return spans[path] == media[path]
        }

        fun height(index: Int): Int? {
            val n = blocks.lastIndex - index
            if (n !in 0 until heights.lastIndex) return null
            if (!unchanged(index) || (index > 0 && !unchanged(index - 1))) return null
            return heights[n + 1] - heights[n]
        }
    }

    fun start(
        blocks: List<MarkdownBlock>,
        spans: Map<String, List<MarkdownMediaSpan>>,
        maxWidth: Int,
        request: MarkdownDemand,
        limit: Int,
    ): Previous? {
        if (blocks === source && width == maxWidth && spans == media) {
            if (request != MarkdownDemand.Pinned) {
                skipped =
                    if (limit <= 0) 0
                    else tops.binarySearch(limit).let { if (it >= 0) it else -it - 2 }
            }
            tops.subList(skipped + 1, tops.size).clear()
            return null
        }

        val previous =
            if (width == maxWidth && limit > 0 && tops.lastIndex > 0) Previous(source, media, tops)
            else null
        source = blocks
        media = spans
        width = maxWidth
        skipped = 0
        if (previous == null) tops.subList(1, tops.size).clear() else tops = arrayListOf(0)
        return previous
    }
}

internal class MeasuredBlocks : RemeasurementModifier {
    private lateinit var layout: Remeasurement
    private var needsMore: ((Int) -> Boolean)? = null
    private var trailing by mutableStateOf<Int?>(null)
    var trimPass by mutableIntStateOf(0)
    var placementPass by mutableIntStateOf(0)
    var first = 0

    override fun onRemeasurementAvailable(remeasurement: Remeasurement) {
        layout = remeasurement
    }

    fun placed(node: LayoutCoordinates, demand: MarkdownDemand) {
        if (demand.offset == 0) return
        // Actions and artifact cards can account for part of the list offset.
        // Until the Markdown itself clips at the bottom we cannot skip any of it.
        val visible = node.boundsInRoot()
        // A hit in an earlier step can push the whole answer below the viewport.
        // The root gives a conservative bottom edge even when clipping erased both bounds.
        val bottom =
            if (visible.isEmpty) node.findRootCoordinates().size.height.toFloat()
            else visible.bottom
        val below =
            (node.positionInRoot().y + node.size.height - bottom)
                .roundToInt()
                .coerceAtMost(node.size.height)
        trailing = if (below > 0) (demand.offset - below).coerceAtLeast(0) else null
    }

    fun belowViewport(request: MarkdownDemand): Int {
        if (request !is MarkdownDemand.Viewport) return 0
        val inset = trailing ?: return 0
        return (request.offset - inset).coerceAtLeast(0)
    }

    fun observeDemand(
        tops: List<Int>,
        skipped: Int,
        demand: () -> MarkdownDemand,
    ): MarkdownDemand? {
        val bottom = tops[skipped]
        val height = tops.last()
        val beforeFirst = tops.getOrNull(tops.lastIndex - 1) ?: 0
        val afterLast = tops.getOrNull(skipped + 1) ?: height
        // Observe boundary crossings, never each pixel of list motion. Leave a screen
        // of slack on the way back to avoid recycling on every direction change.
        val outside = { request: MarkdownDemand, advance: Int ->
            when (request) {
                MarkdownDemand.Pinned -> false
                is MarkdownDemand.Top ->
                    first > 0 ||
                        skipped > 0 && height - bottom < request.height + maxOf(0, -advance) ||
                        height - afterLast > request.height * 3
                is MarkdownDemand.Full -> first > 0 || skipped > 0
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
        return derivedStateOf { demand().takeIf { outside(it, 0) } }.value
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
    embeds: MarkdownEmbedSlots,
    content: @Composable (index: Int, block: MarkdownBlock, previous: MarkdownBlock?) -> Unit,
) {
    if (measureFromEnd == null) {
        Column(modifier) {
            blocks.forEachIndexed { index, block ->
                content(index, block, blocks.getOrNull(index - 1))
            }
        }
        return
    }
    val scroll = LocalMarkdownScrollAhead.current
    // The scroll connection changes with viewport height. A taller or shorter
    // viewport changes which blocks we need, but their measured heights still apply.
    val heights =
        remember(
            LocalDensity.current,
            LocalLayoutDirection.current,
            style,
            embeds.renderMedia != null,
            embeds.renderCard != null,
            embeds.renderImage != null,
            embeds.renderAction != null,
        ) {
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
        // Leave one screen beyond the visible content, including the destination of a fling.
        val limit =
            when (request) {
                // A stream can publish a new parse while the list holds the old top.
                // Reuse the measured tail until the list publishes its new offset.
                MarkdownDemand.Pinned -> heights.tops[heights.skipped]
                is MarkdownDemand.Top ->
                    heights.tops.last() - request.height * 2 + minOf(0, advance)
                is MarkdownDemand.Viewport -> {
                    val below = Snapshot.withoutReadObservation { measured.belowViewport(request) }
                    below - request.height + minOf(0, advance)
                }
                is MarkdownDemand.Full -> 0
            }
        val previous = heights.start(blocks, embeds.media, constraints.maxWidth, request, limit)
        val tops = heights.tops
        var height = tops.last()
        var width = 0
        var measuredBelow = 0
        for (index in blocks.lastIndex - heights.skipped downTo 0) {
            if (request == MarkdownDemand.Pinned && index < measured.first) break
            if (request is MarkdownDemand.Viewport && height >= request.through + maxOf(0, advance))
                break
            // The first non-empty child also sets the frame marker for this parse.
            if (previous != null && height > 0 && height < limit) {
                val cached = previous.height(index)
                if (cached != null && height + cached <= limit) {
                    height += cached
                    tops.add(height)
                    heights.skipped++
                    continue
                }
            }
            // A slot can recompose before the next measure removes it. Bind its
            // inputs to this parse so an old index never addresses a shorter list.
            val children =
                subcompose(index) {
                    states.SaveableStateProvider(index) {
                        content(index, blocks[index], blocks.getOrNull(index - 1))
                    }
                }
            // A block can emit several children or none, as with a gallery continuation.
            for (childIndex in children.indices.reversed()) {
                val child = children[childIndex].measure(childConstraints)
                if (height == 0)
                    heights.endsInFrame = child[ConversationFrameBottom] == child.height
                placeables.add(child)
                height += child.height
                width = maxOf(width, child.width)
            }
            if (tops.last() < limit && height <= limit) {
                measuredBelow++
                heights.skipped++
                placeables.clear()
            }
            tops.add(height)
        }
        val skipped = heights.skipped
        measured.first = blocks.size - tops.lastIndex
        val pending = measured.observeDemand(tops, skipped, demand)
        // A jump or new parse may have measured a distant tail to locate the beginning.
        // Release those slots even if scrolling stops. The signal must survive the
        // snapshot that measures and places a new reply in the same pass.
        val trimAfterPlacement =
            if (measuredBelow > 1 || pending is MarkdownDemand.Top && advance == 0)
                measured.trimPass + 1
            else null
        // Report the measured ending even when the last frame was recycled or replaced.
        val lines: Map<AlignmentLine, Int> =
            if (height > 0 && heights.endsInFrame) mapOf(ConversationFrameBottom to height)
            else emptyMap()
        layout(constraints.constrainWidth(width), constraints.constrainHeight(height), lines) {
            // The timeline queries ConversationFrameBottom before placement. If the window
            // shifts without changing size, Compose can stop there with stale screen bounds.
            // Invalidate only that preliminary placement. The final pass drops the observation.
            if (coordinates == null) measured.placementPass++
            else if (trimAfterPlacement != null) measured.trimPass = trimAfterPlacement
            var top = 0
            for (index in placeables.indices.reversed()) {
                val child = placeables[index]
                child.placeRelative(0, top)
                top += child.height
            }
        }
    }
}
