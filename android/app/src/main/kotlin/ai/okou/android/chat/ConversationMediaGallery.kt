package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.artifacts.ArtifactKind
import ai.okou.android.artifacts.InlineImageRequest
import ai.okou.android.artifacts.VideoPlayBadge
import ai.okou.android.artifacts.inlineImageSource
import ai.okou.android.artifacts.parseMessageArtifact
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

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
    var selected by remember(first.focusKey) { mutableIntStateOf(0) }
    val current =
        items.indexOfFirst { it.focusKey == restore }.takeIf { it >= 0 }
            ?: selected.coerceIn(items.indices)
    val item = items[current]
    val interactive = LocalDestinationInteractive.current
    val images = checkNotNull(artifacts.images)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val swipe =
            if (items.size < 2 || !interactive) Modifier
            else
                Modifier.pointerInput(current, items.size) {
                    val threshold = 40.dp.toPx()
                    var drag = 0f
                    detectHorizontalDragGestures(
                        onDragStart = { drag = 0f },
                        onDragEnd = {
                            if (drag > threshold && current > 0) selected = current - 1
                            if (drag < -threshold && current < items.lastIndex)
                                selected = current + 1
                        },
                    ) { _, distance ->
                        drag += distance
                    }
                }
        Box(swipe) {
            key(item.focusKey) {
                ConversationInlineImage(
                    item.label,
                    item.source,
                    null,
                    item.focusKey,
                    artifacts,
                    links,
                    null,
                    gallery = true,
                )
            }
        }
        if (items.size > 1) {
            val strip = rememberLazyListState()
            LaunchedWhenInteractive(current, strip) {
                if (strip.layoutInfo.visibleItemsInfo.none { it.index == current })
                    strip.scrollToItem(current)
            }
            LazyRow(state = strip, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                itemsIndexed(items, key = { _, entry -> entry.focusKey }) { index, entry ->
                    val request =
                        remember(artifacts.threadId, entry.source) {
                            InlineImageRequest(artifacts.threadId, entry.source, 128)
                        }
                    val state = images.visibleImageState(request)
                    val bitmap = state?.bitmap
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
                                selected = index
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        if (bitmap != null)
                            Image(
                                remember(bitmap) { bitmap.asImageBitmap() },
                                null,
                                Modifier.fillMaxSize(),
                                contentScale = ContentScale.Crop,
                                alignment = Alignment.TopCenter,
                            )
                        if (state?.grant?.isVideo == true)
                            VideoPlayBadge(size = 28.dp, iconSize = 16.dp)
                    }
                }
            }
        }
    }
}
