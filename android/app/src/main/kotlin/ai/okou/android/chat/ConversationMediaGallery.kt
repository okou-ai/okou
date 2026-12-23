package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LiveTransitionVisibility
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.R
import ai.okou.android.artifacts.ArtifactKind
import ai.okou.android.artifacts.InlineImageRequest
import ai.okou.android.artifacts.InlineImageState
import ai.okou.android.artifacts.inlineImageSource
import ai.okou.android.artifacts.parseMessageArtifact
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.content.OkouPlayMark
import ai.okou.android.designsystem.foundations.OkouMotion
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.rememberReducedMotion
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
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
    key(artifacts.threadId, items.first().focusKey) {
        GalleryPager(items, artifacts, links)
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
    Box(Modifier.widthIn(max = 480.dp).aspectRatio(1f)) {
        HorizontalPager(
            state = pager,
            modifier = Modifier.fillMaxSize(),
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
        if (items.size > 1) {
            var expanded by remember { mutableStateOf(false) }
            val label = stringResource(R.string.inline_media_thumbnails, current + 1, items.size)
            val state =
                stringResource(
                    if (expanded) UiR.string.okou_expanded else UiR.string.okou_collapsed,
                )
            OkouActionButton(
                label = stringResource(R.string.inline_media_position, current + 1, items.size),
                onClick = { expanded = !expanded },
                enabled = interactive,
                treatment = OkouActionTreatment.Outline,
                modifier =
                    Modifier.align(Alignment.TopEnd).padding(8.dp).semantics {
                        contentDescription = label
                        stateDescription = state
                    },
            )
            val scope = rememberCoroutineScope()
            LiveTransitionVisibility(
                transition = updateTransition(!expanded, label = "Gallery strip hidden"),
                enterMillis = OkouMotion.pressMillis,
                enterDelayMillis = 0,
                exitMillis = OkouMotion.pressMillis,
                modifier = Modifier.align(Alignment.BottomCenter).padding(8.dp),
                liveVisible = expanded,
            ) {
                val reducedMotion = rememberReducedMotion()
                Surface(shape = RoundedCornerShape(OkouRadius.chat)) {
                    GalleryStrip(items, current, artifacts, reducedMotion) { index ->
                        scope.launch {
                            if (reducedMotion) pager.scrollToPage(index)
                            else
                                pager.animateScrollToPage(
                                    index,
                                    animationSpec =
                                        tween(
                                            OkouMotion.transitionMillis,
                                            easing = OkouMotion.standard,
                                        ),
                                )
                        }
                    }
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
    LaunchedWhenInteractive(current, strip) {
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
    LazyRow(
        state = strip,
        contentPadding = PaddingValues(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        itemsIndexed(items, key = { _, entry -> entry.focusKey }) { index, entry ->
            val state = galleryThumbnailState(entry, artifacts)
            val label = inlineMediaDescription(entry.label, entry.source, state?.grant)
            val border =
                if (current == index)
                    Modifier.border(
                        2.dp,
                        MaterialTheme.colorScheme.primary,
                        RoundedCornerShape(OkouRadius.control),
                    )
                else Modifier
            Box(
                Modifier.size(56.dp)
                    .then(border)
                    .padding(4.dp)
                    .clip(RoundedCornerShape(OkouRadius.small))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .semantics { contentDescription = label }
                    .selectable(
                        current == index,
                        enabled = LocalDestinationInteractive.current,
                        role = Role.Button,
                    ) {
                        select(index)
                    },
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
