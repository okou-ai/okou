package ai.okou.android.chat

import ai.okou.android.state.rememberPageStateHolder
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.lazy.layout.LazyLayout
import androidx.compose.foundation.lazy.layout.LazyLayoutItemProvider
import androidx.compose.foundation.lazy.layout.LazyLayoutPrefetchState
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
import androidx.compose.ui.layout.HorizontalAlignmentLine
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.layout.Remeasurement
import androidx.compose.ui.layout.RemeasurementModifier
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import kotlin.math.abs
import kotlin.math.roundToInt

// A table references the entire reply for Copy. Only its rows affect its layout.
private fun <T> T.sameLayoutAs(other: T): Boolean =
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

    data class Viewport(
        val height: Int,
        override val offset: Int = 0,
        val keepNextPage: Boolean = false,
    ) : MarkdownDemand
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
        if (abs(available.y) > dragBuffer(viewportHeight)) {
            advance = available.y.roundToInt()
            // Extending a reply can mount or release one of its row windows.
            for (blocks in mounted.toList()) {
                if (blocks in mounted) blocks.extendIfNeeded(advance)
            }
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

// Larger deltas request the blocks they need before the list consumes them.
private fun dragBuffer(height: Int) = height / 4

// All distances are measured from the end of the reply. A missing upper limit means
// we need the true beginning, except for a pin which keeps the previous first index.
private class BlockPlan(
    val needsMeasure: Boolean,
    val skipThrough: Int = 0,
    val measureThrough: Int? = null,
    val pinnedFirst: Int? = null,
    val prefetchThrough: Int = 0,
    val maxPageGap: Int = 0,
)

// Snapshot the edges before the next measure mutates the cumulative heights. Drag
// prediction, scroll observation and measurement must use the same boundaries.
private class BlockWindow(
    private val first: Int,
    tops: List<Int>,
    private val skipped: Int,
    private val pageGap: Int,
) {
    private val top = tops.last()
    private val bottom = tops[skipped]
    private val beforeFirst = tops.getOrNull(tops.lastIndex - 1) ?: 0
    private val afterLast = tops.getOrNull(skipped + 1) ?: top

    fun plan(request: MarkdownDemand, trailing: Int?, advance: Int): BlockPlan =
        when (request) {
            MarkdownDemand.Pinned -> BlockPlan(false, skipThrough = bottom, pinnedFirst = first)
            is MarkdownDemand.Full -> BlockPlan(first > 0 || skipped > 0)
            is MarkdownDemand.Top -> {
                val height = request.height
                val end = top + minOf(0, advance)
                BlockPlan(
                    first > 0 ||
                        skipped > 0 && end - bottom < height ||
                        top - afterLast > height * 3,
                    skipThrough = end - height * 2,
                )
            }
            is MarkdownDemand.Viewport -> {
                // During a gesture keep both ends of a large step until the list publishes
                // its offset. Between gestures a direct page step can bypass pre-scroll.
                val height = request.height
                val reserve = height / 2
                val buffer = if (pageGap == 0) reserve else dragBuffer(height)
                val required = if (request.keepNextPage) maxOf(buffer, height - pageGap) else buffer
                val visibleTop = request.offset + height
                val target = visibleTop + height
                // On the first drag, consume the prefetched blocks without immediately
                // asking for another full page. Subsequent refills use the normal window.
                val refill =
                    if (pageGap > 0 && !request.keepNextPage && advance == 0) visibleTop + reserve
                    else target
                val below =
                    if (trailing == null) 0 else (request.offset - trailing).coerceAtLeast(0)
                val end = below + minOf(0, advance)
                BlockPlan(
                    first > 0 && top < visibleTop + maxOf(required, advance) ||
                        skipped > 0 && end < bottom + reserve ||
                        beforeFirst > target + height ||
                        below > afterLast + height + reserve,
                    skipThrough = end - height,
                    measureThrough = refill + maxOf(0, advance),
                    prefetchThrough = refill + reserve,
                    maxPageGap =
                        if (request.keepNextPage && advance == 0) height - dragBuffer(height)
                        else 0,
                )
            }
        }
}

// tops[n] is the exact height of the last n measured blocks. Never include the
// space reserved for a direct page step in these offsets.
private class BlockHeights<T> {
    private var source: List<T> = emptyList()
    private var media: Map<String, List<MarkdownMediaSpan>> = emptyMap()
    private var width = 0
    var tops = arrayListOf(0)
        private set

    var skipped = 0
    var endsInFrame = false
    var partialTable = false

    // A new parse may change earlier blocks too. Compare at the same source index,
    // including the preceding block that determines the gap above this one.
    inner class Previous(
        private val blocks: List<T>,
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
        blocks: List<T>,
        spans: Map<String, List<MarkdownMediaSpan>>,
        maxWidth: Int,
        plan: BlockPlan,
    ): Previous? {
        val limit = plan.skipThrough
        // The outer window can use a partial table's extent for this frame, but
        // never jump over it as if it were the measured height of the whole table.
        if (partialTable) {
            tops.removeAt(tops.lastIndex)
            partialTable = false
        }
        if (blocks === source && width == maxWidth && spans == media) {
            if (plan.pinnedFirst == null) {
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
    var trailing by mutableStateOf<Int?>(null)
        private set

    var trimPass by mutableIntStateOf(0)
    var placementPass by mutableIntStateOf(0)
    var first = 0

    // Unplaced space above the first measured block. A top pin must keep it
    // for one measure to preserve the same distance from the reply's top.
    var pageGap = 0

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

    fun observeDemand(
        tops: List<Int>,
        skipped: Int,
        demand: () -> MarkdownDemand,
    ): MarkdownDemand? {
        val window = BlockWindow(first, tops, skipped, pageGap)
        needsMore = { advance -> window.plan(demand(), trailing, advance).needsMeasure }
        // A jump can leave a larger-than-needed window until the next pass. Another
        // jump or an explicit expansion must still invalidate that pass.
        return derivedStateOf { demand().takeIf { window.plan(it, trailing, 0).needsMeasure } }
            .value
    }

    fun extendIfNeeded(advance: Int) {
        if (needsMore?.invoke(advance) == true) layout.forceRemeasure()
    }
}

// Do not start image loads, previews or embedded actions speculatively.
private fun MarkdownContent.hasNoEmbeds() = images.isEmpty() && cards.isEmpty() && actions.isEmpty()

// A direct scroll can bypass pre-scroll. Reserve only space we can prove exists
// above the measured blocks, without guessing line wraps or measuring table cells.
private fun Density.coversPageGap(
    blocks: List<MarkdownBlock>,
    collapsedInto: IntArray?,
    last: Int,
    gap: Int,
): Boolean {
    // Each accepted block except the first has at least normal paragraph spacing.
    // Stop at embeds, since a gallery continuation can emit no children at all.
    val spacing = MarkdownBlockSpacing.roundToPx()
    val rowPadding = MarkdownTableVerticalPadding.roundToPx() * 2
    var remaining = gap
    var index = last
    while (index >= 0) {
        // Folded blocks add neither row height nor spacing. Jump to their summary.
        index = collapsedInto?.get(index) ?: index
        when (val block = blocks[index]) {
            is MarkdownBlock.Table -> remaining -= block.rows.size * rowPadding
            is MarkdownBlock.Paragraph -> if (!block.content.hasNoEmbeds()) return false
            is MarkdownBlock.Code -> Unit
            else -> return false
        }
        if (index > 0) remaining -= spacing
        if (remaining <= 0) return true
        index--
    }
    return false
}

private fun MarkdownBlock.canPrefetch() =
    when (this) {
        is MarkdownBlock.Paragraph -> content.hasNoEmbeds()
        is MarkdownBlock.Code -> !htmlPreview && !source.isMermaid
        is MarkdownBlock.Table ->
            !windowRows && rows.all { row -> row.all { it.content.hasNoEmbeds() } }
        else -> false
    }

// A table may be separated from the window by a caption. Walk only the next
// half screen, one item at a time, stopping at the first table. Prefetched
// heights never contribute to the row until normal measurement reaches them.
private class TablePrefetch(private val blocks: List<MarkdownBlock>) {
    private data class Request(val index: Int, val constraints: Constraints, val remaining: Int)

    val state = LazyLayoutPrefetchState()
    private val handles = mutableListOf<LazyLayoutPrefetchState.PrefetchHandle>()
    private var active: Request? = null

    fun update(
        first: Int,
        constraints: Constraints,
        remaining: Int,
        hasTable: Boolean,
    ) {
        if (first == 0 || remaining <= 0) return cancel()
        // Skip plain replies unless the first table is immediately outside the window.
        if (!hasTable && blocks[first - 1] !is MarkdownBlock.Table) return cancel()
        val next = Request(first - 1, constraints, remaining)
        if (next == active) return
        cancel()
        active = next

        fun prepare(index: Int, pixels: Int) {
            val block = blocks.getOrNull(index) ?: return
            if (!block.canPrefetch()) return
            handles +=
                state.schedulePrecompositionAndPremeasure(index, constraints) {
                    val height = (0 until placeablesCount).sumOf { getSize(it).height }
                    if (block !is MarkdownBlock.Table && height in 1 until pixels) {
                        prepare(index - 1, pixels - height)
                    }
                }
        }
        prepare(next.index, remaining)
    }

    fun cancel() {
        if (active == null) return
        handles.forEach { it.cancel() }
        handles.clear()
        active = null
    }
}

@Composable
internal fun MarkdownLayout(
    blocks: List<MarkdownBlock>,
    style: TextStyle,
    modifier: Modifier,
    measureFromEnd: (() -> MarkdownDemand)?,
    embeds: MarkdownEmbedSlots,
    collapsedInto: IntArray?,
    content:
        @Composable
        (index: Int, block: MarkdownBlock, demand: (() -> MarkdownDemand)?) -> Unit,
) {
    if (measureFromEnd == null) {
        Column(modifier) {
            blocks.forEachIndexed { index, block ->
                if (collapsedInto == null || collapsedInto[index] == index)
                    content(index, block, null)
            }
        }
        return
    }
    // The scroll connection changes with viewport height. A taller or shorter
    // viewport changes which blocks we need, but their measured heights still apply.
    val heights =
        remember(
            collapsedInto,
            LocalDensity.current,
            LocalLayoutDirection.current,
            style,
            embeds.renderMedia != null,
            embeds.renderCard != null,
            embeds.renderImage != null,
            embeds.renderAction != null,
        ) {
            BlockHeights<MarkdownBlock>()
        }
    val footnotes = LocalMarkdownFootnotes.current
    val demand =
        if (footnotes == null) measureFromEnd
        else measureFromEnd.expandMarkdownWhen { footnotes.returnTo != null }
    // Keep horizontal offsets even if both the block and then its reply leave the list.
    val states = rememberPageStateHolder()
    val items =
        remember(blocks, content, states, collapsedInto, demand) {
            object : LazyLayoutItemProvider {
                override val itemCount = blocks.size

                // Compose estimates prefetch time by type. Captions are much cheaper than tables.
                override fun getContentType(index: Int) = blocks[index] is MarkdownBlock.Table

                @Composable
                override fun Item(index: Int, key: Any) {
                    if (collapsedInto != null && collapsedInto[index] != index) return
                    states.SaveableStateProvider(index) { content(index, blocks[index], demand) }
                }
            }
        }
    val prefetch = remember(blocks, heights) { TablePrefetch(blocks) }
    DisposableEffect(prefetch) { onDispose { prefetch.cancel() } }
    WindowedColumn(
        blocks,
        items,
        heights,
        modifier,
        demand,
        embeds.media,
        collapsedInto,
        prefetch,
    ) { last, gap ->
        coversPageGap(blocks, collapsedInto, last, gap)
    }
}

// Each lazy slot can emit several rows. Group from the header so appending a
// row never changes the start of a pinned group.
private const val RowsPerSlot = 4

// Only its presence matters. Padding and scroll modifiers can translate its position.
private val EarlierTableRows = HorizontalAlignmentLine(::minOf)

@Composable
internal fun MarkdownTableRows(
    table: MarkdownBlock.Table,
    widths: List<Dp>,
    style: TextStyle,
    embeds: MarkdownEmbedSlots,
    demand: (() -> MarkdownDemand)?,
    modifier: Modifier,
    content: @Composable (Int, List<MarkdownCell>) -> Unit,
) {
    val rows = table.rows
    if (demand == null || !table.windowRows) {
        Column(modifier) {
            rows.forEachIndexed { index, row -> content(index, row) }
        }
        return
    }
    val groups = remember(rows) { rows.chunked(RowsPerSlot) }
    val heights =
        remember(
            widths,
            style,
            LocalDensity.current,
            LocalLayoutDirection.current,
            embeds.media,
            embeds.renderCard != null,
            embeds.renderImage != null,
        ) {
            BlockHeights<List<List<MarkdownCell>>>()
        }
    val items =
        remember(groups, content) {
            object : LazyLayoutItemProvider {
                override val itemCount = groups.size

                @Composable
                override fun Item(index: Int, key: Any) {
                    groups[index].forEachIndexed { offset, row ->
                        content(index * RowsPerSlot + offset, row)
                    }
                }
            }
        }
    WindowedColumn(groups, items, heights, modifier, demand)
}

@Composable
private fun <T> WindowedColumn(
    blocks: List<T>,
    items: LazyLayoutItemProvider,
    heights: BlockHeights<T>,
    modifier: Modifier,
    demand: () -> MarkdownDemand,
    media: Map<String, List<MarkdownMediaSpan>> = emptyMap(),
    collapsedInto: IntArray? = null,
    prefetch: TablePrefetch? = null,
    canReserve: (Density.(last: Int, gap: Int) -> Boolean)? = null,
) {
    val scroll = LocalMarkdownScrollAhead.current
    val measured = remember { MeasuredBlocks() }
    if (scroll != null) {
        DisposableEffect(scroll, measured) {
            scroll.mounted.add(measured)
            onDispose { scroll.mounted.remove(measured) }
        }
    }
    LazyLayout(
        itemProvider = { items },
        modifier = modifier.then(measured).onGloballyPositioned { measured.placed(it, demand()) },
        prefetchState = prefetch?.state,
    ) { constraints ->
        val request = Snapshot.withoutReadObservation(demand)
        val advance = scroll?.advance ?: 0
        val childConstraints = constraints.copy(minWidth = 0, minHeight = 0)
        val placeables = mutableListOf<Placeable>()
        val plan = Snapshot.withoutReadObservation {
            BlockWindow(measured.first, heights.tops, heights.skipped, measured.pageGap)
                .plan(request, measured.trailing, advance)
        }
        val limit = plan.skipThrough
        val previous = heights.start(blocks, media, constraints.maxWidth, plan)
        val tops = heights.tops
        var height = tops.last()
        var width = 0
        var measuredBelow = 0
        var hasTable = false
        var pageGap = if (request == MarkdownDemand.Pinned) measured.pageGap else 0
        // Keep a full measured page in a table. Unlike adjacent blocks its
        // next rows are not prefetched between frames.
        var maxPageGap = plan.maxPageGap
        for (index in blocks.lastIndex - heights.skipped downTo (plan.pinnedFirst ?: 0)) {
            if (plan.measureThrough != null) {
                val gap = plan.measureThrough - height
                if (gap <= 0) break
                if (canReserve != null && gap <= maxPageGap) {
                    if (canReserve(index, gap)) {
                        pageGap = gap
                        break
                    }
                    // Scan at most once per measure. Near the start use the real heights.
                    maxPageGap = 0
                }
            }
            // Keep source indices for saved state, media paths and top pins. An omitted
            // item has zero height and doesn't need a lazy composition.
            if (collapsedInto != null && collapsedInto[index] != index) {
                if (height < limit) heights.skipped++
                tops.add(height)
                continue
            }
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
            val table = blocks[index] as? MarkdownBlock.Table
            if (table != null) hasTable = true
            val children = compose(index)
            // A block can emit several children or none, as with a gallery continuation.
            for (childIndex in children.indices.reversed()) {
                val child = children[childIndex].measure(childConstraints)
                if (table?.windowRows == true) {
                    heights.partialTable = child[EarlierTableRows] != AlignmentLine.Unspecified
                }
                if (height == 0)
                    heights.endsInFrame = child[ConversationFrameBottom] == child.height
                placeables.add(child)
                height += child.height
                width = maxOf(width, child.width)
            }
            if (heights.partialTable) {
                tops.add(height)
                break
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
        measured.pageGap = pageGap
        val rowHeight = height + pageGap
        val pending = measured.observeDemand(tops, skipped, demand)
        prefetch?.update(
            if (heights.partialTable) 0 else measured.first,
            childConstraints,
            plan.prefetchThrough - rowHeight,
            hasTable,
        )
        // A jump or new parse may have measured a distant tail to locate the beginning.
        // Release those slots even if scrolling stops. The signal must survive the
        // snapshot that measures and places a new reply in the same pass.
        val trimAfterPlacement =
            if (measuredBelow > 1 || pending is MarkdownDemand.Top && advance == 0)
                measured.trimPass + 1
            else null
        // Report the measured ending even when the last frame was recycled or replaced.
        val lines: Map<AlignmentLine, Int> =
            when {
                prefetch == null && measured.first > 0 -> mapOf(EarlierTableRows to 0)
                height > 0 && heights.endsInFrame -> mapOf(ConversationFrameBottom to rowHeight)
                else -> emptyMap()
            }
        layout(constraints.constrainWidth(width), constraints.constrainHeight(rowHeight), lines) {
            // The timeline queries ConversationFrameBottom before placement. If the window
            // shifts without changing size, Compose can stop there with stale screen bounds.
            // Invalidate only that preliminary placement. The final pass drops the observation.
            if (coordinates == null) measured.placementPass++
            else if (trimAfterPlacement != null) measured.trimPass = trimAfterPlacement
            var top = pageGap
            for (index in placeables.indices.reversed()) {
                val child = placeables[index]
                child.placeRelative(0, top)
                top += child.height
            }
        }
    }
}
