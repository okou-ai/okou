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
import ai.okou.android.rememberReducedMotion
import ai.okou.android.retainLivePageContent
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
import kotlin.math.abs
import kotlinx.coroutines.launch

private val previewSize = Regex("""([1-9]\d{0,6})x([1-9]\d{0,6})""")

private fun imageRatio(title: String?): Double? {
    val size = title?.let { previewSize.matchEntire(it) } ?: return null
    val (width, height) = size.destructured
    return width.toDouble() / height.toDouble()
}

internal const val MinimumGalleryRatio = 9.0 / 20

private val MarkdownMediaItem.frameRatio: Double?
    get() = imageRatio?.coerceIn(MinimumGalleryRatio, 8.0)

private fun MarkdownInsert.mediaItem(prefix: String, path: String): MarkdownMediaItem? {
    val focus = viewerFocusKey(prefix, path)
    return when (this) {
        is MarkdownInsert.Image ->
            if (source != null && outerLink == null)
                MarkdownMediaItem(checkNotNull(source), description, focus, imageRatio(title))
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

// Use only dimensions in the reply. A late bitmap must never split a mounted
// pager or displace the reader. Unsized replies keep their original pager.
private fun mediaRows(items: List<MarkdownMediaItem>): List<List<MarkdownMediaItem>> {
    // Allow for rounding both aspect ratios at the inclusive 10% boundary.
    val maximumHeightRatio = 1.1 + 2 * Math.ulp(1.0)
    val rows = mutableListOf<MutableList<MarkdownMediaItem>>()
    var narrowest = 0.0
    var widest = 0.0
    for (item in items) {
        val ratio = item.frameRatio ?: 0.0
        narrowest = minOf(narrowest, ratio)
        widest = maxOf(widest, ratio)
        if (rows.isEmpty() || widest > narrowest * maximumHeightRatio) {
            rows.add(mutableListOf())
            narrowest = ratio
            widest = ratio
        }
        rows.last().add(item)
    }
    return rows
}

@Composable
internal fun ConversationMediaGallery(
    items: List<MarkdownMediaItem>,
    artifacts: ChatArtifactActions,
    links: ConversationLinkActions?,
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        for (row in remember(items) { mediaRows(items) }) {
            key(artifacts.threadId, row.first().focusKey) {
                GalleryPager(row, artifacts, links)
            }
        }
    }
}

@Composable
private fun GalleryPager(
    items: List<MarkdownMediaItem>,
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
    val ratio = items.maxOf { it.frameRatio ?: 1.0 }.toFloat()
    val width =
        when {
            ratio >= 2f -> Modifier
            ratio < 1.01f && items.first().frameRatio != null -> Modifier.widthIn(max = 400.dp)
            else -> Modifier.widthIn(max = 480.dp)
        }
    var visible by remember { mutableStateOf(false) }
    Column(width) {
        HorizontalPager(
            state = pager,
            modifier =
                Modifier.aspectRatio(ratio).onVisibilityChanged(minFractionVisible = 0.01f) {
                    visible = it
                },
            beyondViewportPageCount = if (items.size > 1) 1 else 0,
            userScrollEnabled = interactive && items.size > 1,
            key = { items[it].focusKey },
        ) { index ->
            val entry = items[index]
            val selected = current == index
            val nearby = abs(current - index) == 1 || index == pager.targetPage
            val small = galleryThumbnailState(entry, artifacts, fetch = visible && !selected)
            val prepare =
                nearby && small?.grant?.isVideo != true && !isKnownInlineVideoSource(entry.source)
            if (selected || prepare) {
                ConversationInlineImage(
                    entry.label,
                    entry.source,
                    null,
                    entry.focusKey,
                    artifacts,
                    links,
                    null,
                    page =
                        InlineGalleryPage(
                            visible,
                            selected,
                            entry.imageRatio?.toFloat(),
                            small?.bitmap,
                        ),
                )
            } else {
                Box(
                    Modifier.fillMaxSize()
                        .clip(RoundedCornerShape(OkouRadius.chat))
                        .background(MaterialTheme.colorScheme.surfaceVariant),
                    contentAlignment = Alignment.Center,
                ) {
                    GalleryThumbnail(small)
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
            val reducedMotion = rememberReducedMotion()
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
            val shape = RoundedCornerShape(OkouRadius.control)
            val border =
                if (current == index)
                    Modifier.border(
                        2.dp,
                        MaterialTheme.colorScheme.primary,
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
    fetch: Boolean,
): InlineImageState? {
    val request =
        remember(artifacts.threadId, entry.source) {
            InlineImageRequest(artifacts.threadId, entry.source, 128, height = 2048)
        }
    return checkNotNull(artifacts.images).visibleImageState(request, fetch)
}

@Composable
private fun GalleryThumbnail(state: InlineImageState?, crop: Boolean = false) {
    val bitmap = state?.bitmap
    if (bitmap != null) {
        Image(
            remember(bitmap) { bitmap.asImageBitmap() },
            null,
            Modifier.fillMaxSize(),
            contentScale = if (crop) ContentScale.Crop else ContentScale.Fit,
            alignment = if (crop) Alignment.TopCenter else Alignment.Center,
        )
    }
    if (state?.grant?.isVideo == true) OkouPlayMark(diameter = 28.dp)
}
