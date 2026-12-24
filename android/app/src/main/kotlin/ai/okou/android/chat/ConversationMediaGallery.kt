package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LiveTransitionVisibility
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.R
import ai.okou.android.artifacts.ArtifactKind
import ai.okou.android.artifacts.InlineImageRequest
import ai.okou.android.artifacts.InlineImageState
import ai.okou.android.artifacts.inlineImageSource
import ai.okou.android.artifacts.parseMessageArtifact
import ai.okou.android.designsystem.components.content.OkouPlayMark
import ai.okou.android.designsystem.foundations.OkouMotion
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.rememberReducedMotion
import ai.okou.android.retainLivePageContent
import android.graphics.Bitmap
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onVisibilityChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.scan
import kotlinx.coroutines.launch

private fun MarkdownInsert.mediaItem(prefix: String, path: String): MarkdownMediaItem? {
    val focus = viewerFocusKey(prefix, path)
    return when (this) {
        is MarkdownInsert.Image ->
            if (source != null && outerLink == null)
                MarkdownMediaItem(checkNotNull(source), description, focus)
            else null
        is MarkdownInsert.Card -> {
            val kind = parseMessageArtifact(link)?.kind
            if (kind != ArtifactKind.Image && kind != ArtifactKind.Video) return null
            val media = inlineImageSource(link) ?: return null
            MarkdownMediaItem(media, title, focus)
        }
        is MarkdownInsert.Action -> null
    }
}

private fun String.mediaSeparator() = all { it.isWhitespace() || it in "·•|、" }

/**
 * Leave the document and its focus paths intact. Only the first span of a continuous run renders
 * its items, even when the run crosses a paragraph boundary.
 */
internal fun List<MarkdownBlock>.replyMediaSpans(
    prefix: String,
    allowLinks: Boolean,
): Map<String, List<MarkdownMediaSpan>> {
    val result = mutableMapOf<String, List<MarkdownMediaSpan>>()
    var active: MutableList<MarkdownMediaItem>? = null
    val seen = mutableSetOf<String>()
    forEachIndexed { index, block ->
        if (block !is MarkdownBlock.Paragraph || block.heading != 0) {
            active = null
            return@forEachIndexed
        }
        val path = index.toString()
        val content = block.content
        val links = if (allowLinks) content.artifactLinks("$prefix/$path") { true } else emptyList()
        val inserts =
            (content.images + content.cards + content.actions + links)
                .distinctBy { it.start to it.end }
                .sortedBy { it.start }
        val spans = mutableListOf<MarkdownMediaSpan>()
        var cursor = 0
        for (insert in inserts) {
            if (insert.start < cursor) continue
            val item = insert.mediaItem(prefix, path)
            if (
                item == null || !content.text.text.substring(cursor, insert.start).mediaSeparator()
            ) {
                active = null
            }
            cursor = insert.end
            if (item == null) continue
            val current = active
            val items =
                if (current == null) {
                    seen.clear()
                    mutableListOf<MarkdownMediaItem>().also {
                        active = it
                        spans.add(MarkdownMediaSpan(insert, insert.end, it))
                    }
                } else {
                    if (spans.isEmpty())
                        spans.add(MarkdownMediaSpan(insert, insert.end, emptyList()))
                    else spans[spans.lastIndex] = spans.last().copy(end = insert.end)
                    current
                }
            if (seen.add(item.source)) items.add(item)
        }
        if (spans.isNotEmpty()) result[path] = spans
        if (spans.isEmpty() || !content.text.text.substring(cursor).mediaSeparator()) active = null
    }
    return result
}

/** iOS `MediaRow`: neighbours of one shape share a frame, [ratio] being the first one measured. */
internal data class GalleryRow(val items: List<MarkdownMediaItem>, val ratio: Float?)

/**
 * iOS `mediaRows`: a picture whose shape is over 10% from any other in the row starts a new one, so
 * no frame leaves wide bars around it. An unmeasured picture stays in place until it is read.
 */
internal fun galleryRows(
    items: List<MarkdownMediaItem>,
    ratios: Map<String, Float>,
): List<GalleryRow> {
    val rows = mutableListOf<GalleryRow>()
    var narrowest = Float.POSITIVE_INFINITY
    var widest = 0f
    for (item in items) {
        val ratio = ratios[item.source]
        if (ratio != null) {
            narrowest = minOf(narrowest, ratio)
            widest = maxOf(widest, ratio)
        }
        val last = rows.lastOrNull()
        if (last == null || widest * 10 > narrowest * 11) {
            rows.add(GalleryRow(listOf(item), ratio))
            narrowest = ratio ?: Float.POSITIVE_INFINITY
            widest = ratio ?: 0f
        } else rows[rows.lastIndex] = GalleryRow(last.items + item, last.ratio ?: ratio)
    }
    return rows
}

/** The frame before its first picture is measured, and the tallest one, as on iOS. */
private const val GalleryRestingRatio = 16f / 9
private const val GalleryTallestRatio = 9f / 16

/** A picture taller than the tallest frame fills it from the top; every other one fits whole. */
internal val Bitmap.isTallerThanGallery: Boolean
    get() = width * 16 < height * 9

@Composable
internal fun ConversationMediaGallery(
    items: List<MarkdownMediaItem>,
    artifacts: ChatArtifactActions,
    links: ConversationLinkActions?,
) {
    val images = checkNotNull(artifacts.images)
    val threadId = artifacts.threadId
    // A picture's first measurement stands, so its sharper read cannot move the reply again.
    val ratios by
        remember(images, threadId) {
                images.observeRatios(threadId).scan(images.ratios(threadId)) { kept, read ->
                    read + kept
                }
            }
            .collectAsStateWithLifecycle(remember(images, threadId) { images.ratios(threadId) })
    Column(verticalArrangement = Arrangement.spacedBy(OkouSpace.md)) {
        for (row in remember(items, ratios) { galleryRows(items, ratios) }) {
            key(threadId, row.items.first().focusKey) {
                GalleryPager(row.items, row.ratio, artifacts, links)
            }
        }
    }
}

@Composable
private fun GalleryPager(
    items: List<MarkdownMediaItem>,
    measuredRatio: Float?,
    artifacts: ChatArtifactActions,
    links: ConversationLinkActions?,
) {
    val restore = artifacts.restoreKey ?: links?.restoreKey
    val restored = items.indexOfFirst { it.focusKey == restore }
    val pager = rememberPagerState(initialPage = restored.coerceAtLeast(0)) { items.size }
    LaunchedWhenInteractive(pager, restored) {
        if (restored >= 0 && restored != pager.settledPage) pager.scrollToPage(restored)
    }
    val current = pager.settledPage.coerceIn(items.indices)
    val interactive = LocalDestinationInteractive.current
    val reducedMotion = rememberReducedMotion()
    // Only the first measurement resizes the frame. Paging leaves it as it is.
    val ratio by
        animateFloatAsState(
            maxOf(measuredRatio ?: GalleryRestingRatio, GalleryTallestRatio),
            animationSpec = if (reducedMotion) snap() else OkouMotion.transition(),
            label = "Gallery frame",
        )
    Column(Modifier.widthIn(max = 480.dp)) {
        HorizontalPager(
            state = pager,
            modifier = Modifier.aspectRatio(ratio),
            userScrollEnabled = interactive && items.size > 1,
            key = { items[it].focusKey },
        ) { index ->
            val entry = items[index]
            if (current == index) {
                val small = galleryThumbnailState(entry, artifacts, fetch = false)
                ConversationInlineImage(
                    entry.label,
                    entry.source,
                    null,
                    entry.focusKey,
                    artifacts,
                    links,
                    null,
                    gallery = true,
                    placeholder = small?.bitmap,
                )
            } else {
                Box(
                    Modifier.fillMaxSize()
                        .clip(RoundedCornerShape(OkouRadius.chat))
                        .background(MaterialTheme.colorScheme.surfaceVariant),
                    contentAlignment = Alignment.Center,
                ) {
                    GalleryThumbnail(galleryThumbnailState(entry, artifacts))
                }
            }
        }
        val showStrip = items.size > 1
        LiveTransitionVisibility(
            transition = updateTransition(!showStrip, label = "Gallery strip hidden"),
            enterMillis = OkouMotion.pressMillis,
            enterDelayMillis = 0,
            exitMillis = OkouMotion.pressMillis,
            modifier = Modifier,
            liveVisible = showStrip,
        ) {
            val (entries, selected) = retainLivePageContent(showStrip, items to current)
            val scope = rememberCoroutineScope()
            GalleryStrip(entries, selected, artifacts, reducedMotion) { index ->
                scope.launch {
                    if (reducedMotion) pager.scrollToPage(index)
                    else
                        pager.animateScrollToPage(
                            index,
                            animationSpec =
                                tween(OkouMotion.transitionMillis, easing = OkouMotion.standard),
                        )
                }
            }
        }
    }
}

@Composable
private fun GalleryStrip(
    items: List<MarkdownMediaItem>,
    current: Int,
    artifacts: ChatArtifactActions,
    reducedMotion: Boolean,
    select: (Int) -> Unit,
) {
    val strip = rememberLazyListState(initialFirstVisibleItemIndex = current)
    val viewportWidth by remember(strip) { derivedStateOf { strip.layoutInfo.viewportSize.width } }
    LaunchedWhenInteractive(current, strip, viewportWidth, enabled = viewportWidth > 0) {
        val layout = strip.layoutInfo
        val visible =
            layout.visibleItemsInfo.any {
                it.index == current &&
                    it.offset >= layout.viewportStartOffset &&
                    it.offset + it.size <= layout.viewportEndOffset
            }
        if (!visible) {
            if (reducedMotion) strip.scrollToItem(current) else strip.animateScrollToItem(current)
        }
    }
    val description = stringResource(R.string.inline_media_thumbnails, current + 1, items.size)
    LazyRow(
        state = strip,
        modifier =
            Modifier.fillMaxWidth().padding(top = 8.dp).semantics {
                contentDescription = description
            },
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        itemsIndexed(items, key = { _, entry -> entry.focusKey }) { index, entry ->
            var visible by remember { mutableStateOf(false) }
            val state = galleryThumbnailState(entry, artifacts, fetch = visible)
            val label = inlineMediaDescription(entry.label, entry.source, state?.grant)
            val shape = RoundedCornerShape(OkouRadius.small + OkouSpace.xs)
            val border =
                if (current == index)
                    Modifier.border(
                        2.dp,
                        MaterialTheme.colorScheme.tertiary,
                        shape,
                    )
                else Modifier
            Box(
                Modifier.size(56.dp)
                    .onVisibilityChanged(minFractionVisible = 0.01f) { visible = it }
                    .clip(shape)
                    .then(border)
                    .semantics { contentDescription = label }
                    .selectable(
                        current == index,
                        enabled = LocalDestinationInteractive.current,
                        role = Role.Button,
                    ) {
                        select(index)
                    }
                    .padding(4.dp)
                    .clip(RoundedCornerShape(OkouRadius.small))
                    .background(MaterialTheme.colorScheme.surfaceVariant),
                contentAlignment = Alignment.Center,
            ) {
                GalleryThumbnail(state, crop = true)
            }
        }
    }
}

@Composable
private fun galleryThumbnailState(
    entry: MarkdownMediaItem,
    artifacts: ChatArtifactActions,
    fetch: Boolean = true,
): InlineImageState? {
    val request =
        remember(artifacts.threadId, entry.source) {
            InlineImageRequest(artifacts.threadId, entry.source, 128, height = 128)
        }
    return checkNotNull(artifacts.images).visibleImageState(request, fetch)
}

@Composable
private fun GalleryThumbnail(state: InlineImageState?, crop: Boolean = false) {
    val bitmap = state?.bitmap
    if (bitmap != null) {
        val fill = crop || bitmap.isTallerThanGallery
        Image(
            remember(bitmap) { bitmap.asImageBitmap() },
            null,
            Modifier.fillMaxSize(),
            contentScale = if (fill) ContentScale.Crop else ContentScale.Fit,
            alignment = if (fill) Alignment.TopCenter else Alignment.Center,
        )
    }
    if (state?.grant?.isVideo == true) OkouPlayMark(diameter = 28.dp)
}
