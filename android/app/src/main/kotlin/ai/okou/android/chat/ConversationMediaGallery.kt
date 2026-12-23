package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouMotion
import ai.okou.android.artifacts.ArtifactKind
import ai.okou.android.artifacts.InlineImageRequest
import ai.okou.android.artifacts.VideoPlayBadge
import ai.okou.android.artifacts.inlineImageSource
import ai.okou.android.artifacts.parseMessageArtifact
import ai.okou.android.okouAnimateContentSize
import ai.okou.android.rememberReducedMotion
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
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

@Composable
internal fun ConversationMediaGallery(
    items: List<MarkdownMediaItem>,
    artifacts: ChatArtifactActions,
    links: ConversationLinkActions?,
) {
    val first = items.first()
    val restore = artifacts.restoreKey ?: links?.restoreKey
    val restored = items.indexOfFirst { it.focusKey == restore }
    val pager =
        key(first.focusKey) {
            rememberPagerState(initialPage = restored.coerceAtLeast(0)) { items.size }
        }
    LaunchedWhenInteractive(pager, restored) {
        if (restored >= 0 && restored != pager.settledPage) pager.scrollToPage(restored)
    }
    val current = pager.settledPage.coerceIn(items.indices)
    val item = items[current]
    val interactive = LocalDestinationInteractive.current
    val images = checkNotNull(artifacts.images)
    val reducedMotion = rememberReducedMotion()
    val scope = rememberCoroutineScope()
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // Size the pager from the settled page only. Neighbours reuse the strip
        // until the gesture settles, so a partial swipe cannot fetch a full image.
        BoxWithConstraints(Modifier.widthIn(max = 480.dp)) {
            val width = constraints.maxWidth.coerceIn(1, 2048)
            val frame =
                images.visibleImageState(
                    galleryFrameRequest(artifacts.threadId, item.source, width),
                    fetch = false,
                )
            val small =
                images.visibleImageState(
                    galleryStripRequest(artifacts.threadId, item.source),
                    fetch = false,
                )
            val bitmap = frame?.bitmap ?: small?.bitmap
            val ratio =
                if (bitmap == null) 16f / 9
                else (bitmap.width.toFloat() / bitmap.height).coerceAtLeast(9f / 16)
            HorizontalPager(
                state = pager,
                modifier = Modifier.okouAnimateContentSize().aspectRatio(ratio),
                userScrollEnabled = interactive && items.size > 1,
                key = { items[it].focusKey },
                verticalAlignment = Alignment.Top,
            ) { index ->
                val entry = items[index]
                if (current == index) {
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
                            .clip(RoundedCornerShape(12.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant),
                        contentAlignment = Alignment.Center,
                    ) {
                        GalleryThumbnail(entry, artifacts)
                    }
                }
            }
        }
        if (items.size > 1) {
            val strip = rememberLazyListState()
            LaunchedWhenInteractive(current, strip) {
                if (strip.layoutInfo.visibleItemsInfo.none { it.index == current })
                    if (reducedMotion) strip.scrollToItem(current)
                    else strip.animateScrollToItem(current)
            }
            LazyRow(state = strip, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                itemsIndexed(items, key = { _, entry -> entry.focusKey }) { index, entry ->
                    val border =
                        if (current == index)
                            Modifier.border(
                                2.dp,
                                MaterialTheme.colorScheme.primary,
                                RoundedCornerShape(12.dp),
                            )
                        else Modifier
                    Box(
                        Modifier.size(56.dp)
                            .then(border)
                            .padding(4.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                            .semantics { contentDescription = entry.label }
                            .selectable(
                                current == index,
                                enabled = interactive,
                                role = Role.Button,
                            ) {
                                scope.launch {
                                    if (reducedMotion) pager.scrollToPage(index)
                                    else
                                        pager.animateScrollToPage(
                                            index,
                                            animationSpec =
                                                tween(
                                                    OkouMotion.Medium1,
                                                    easing = OkouMotion.Standard,
                                                ),
                                        )
                                }
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        GalleryThumbnail(entry, artifacts)
                    }
                }
            }
        }
    }
}

private fun galleryStripRequest(threadId: String, source: String) =
    InlineImageRequest(threadId, source, 128, height = 128)

internal fun galleryFrameRequest(threadId: String, source: String, width: Int) =
    InlineImageRequest(threadId, source, width, height = (width * 2).coerceAtMost(2048))

@Composable
private fun GalleryThumbnail(entry: MarkdownMediaItem, artifacts: ChatArtifactActions) {
    val request =
        remember(artifacts.threadId, entry.source) {
            galleryStripRequest(artifacts.threadId, entry.source)
        }
    val state = checkNotNull(artifacts.images).visibleImageState(request)
    val bitmap = state?.bitmap
    if (bitmap != null)
        Image(
            remember(bitmap) { bitmap.asImageBitmap() },
            null,
            Modifier.fillMaxSize(),
            contentScale = ContentScale.Crop,
            alignment = Alignment.TopCenter,
        )
    if (state?.grant?.isVideo == true) VideoPlayBadge(size = 28.dp, iconSize = 16.dp)
}
