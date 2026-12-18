package ai.okou.android.chat

import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouSkeletonBlock
import ai.okou.android.R
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.MaxChatAttachmentBytes
import ai.okou.android.artifacts.LocalFileState
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.rememberDestinationActivated
import ai.okou.android.rememberDestinationResumed
import ai.okou.android.rememberPreparationSkeleton
import android.graphics.Color
import android.graphics.Typeface
import android.text.style.BulletSpan
import android.text.style.ImageSpan
import android.text.style.QuoteSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.URLSpan
import android.text.style.UnderlineSpan
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.SelectionState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.core.graphics.drawable.toDrawable
import androidx.core.text.HtmlCompat
import androidx.core.text.parseAsHtml
import coil3.BitmapImage
import coil3.compose.SubcomposeAsyncImage
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.fetch.Fetcher
import coil3.fetch.SourceFetchResult
import coil3.imageLoader
import coil3.memory.MemoryCache
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import java.io.File
import java.io.IOException
import java.net.URI
import java.net.URISyntaxException
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okio.Buffer
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.TextNode

private const val MaxInlineMailPartBytes = 25L * 1024 * 1024
private const val MailInlineImageAnnotation = "mail-inline-image"
private const val NonBodyElements =
    "head, style, script, title, template, noscript, iframe, object, embed, svg, math, " +
        "form, input, button, select, textarea, link, meta, base, canvas, audio, video"

private val mailPreviewCacheLock = Any()
private var cleanedMailPreviewDir: File? = null
private val activeMailPreviewFiles = mutableSetOf<File>()

private fun createMailPreviewFile(cacheDir: File): File =
    synchronized(mailPreviewCacheLock) {
        val directory = cacheDir.resolve("chat-attachments/mail")
        if (cleanedMailPreviewDir != directory) {
            directory.listFiles()?.forEach { if (it !in activeMailPreviewFiles) it.delete() }
            cleanedMailPreviewDir = directory
        }
        if (!directory.isDirectory && !directory.mkdirs()) {
            throw IOException("Mail preview cache is unavailable")
        }
        File.createTempFile("mail-", ".part", directory).also { activeMailPreviewFiles += it }
    }

private fun deleteMailPreviewFile(file: File?) {
    if (file == null) return
    synchronized(mailPreviewCacheLock) {
        activeMailPreviewFiles.remove(file)
        file.delete()
    }
}

internal data class NativeMailBody(
    val text: AnnotatedString,
    val images: Map<String, MailDraftImage>,
)

internal fun nativeMailBody(
    plain: String,
    html: String?,
    images: List<MailDraftImage>,
): NativeMailBody {
    if (html.isNullOrBlank()) return NativeMailBody(AnnotatedString(plain), emptyMap())
    val document = Jsoup.parse(html)
    document.select(NonBodyElements).remove()
    document.outputSettings().prettyPrint(false)
    val body = document.body().apply { preserveMailHtmlStructure() }
    val parsed =
        body
            .html()
            .parseAsHtml(
                flags = HtmlCompat.FROM_HTML_MODE_COMPACT,
                imageGetter = {
                    // Only markers are produced here, with no URI resolution or network fetch.
                    Color.TRANSPARENT.toDrawable().apply { setBounds(0, 0, 1, 1) }
                },
            )
    val byCid = images.associateBy { it.contentId.mailContentId() }
    val placed = mutableMapOf<String, MailDraftImage>()
    val text = buildAnnotatedString {
        var start = 0
        val spans = parsed.getSpans(0, parsed.length, ImageSpan::class.java)
        for (span in spans.sortedBy(parsed::getSpanStart)) {
            val index = parsed.getSpanStart(span)
            if (index < start || parsed.getSpanEnd(span) != index + 1) continue
            append(parsed.subSequence(start, index).toString())
            val source = span.source.orEmpty().trim()
            val part =
                if (source.startsWith("cid:", ignoreCase = true)) {
                    byCid[source.mailContentId()]
                } else null
            if (part == null) append(' ')
            else {
                val key = index.toString()
                placed[key] = part
                val offset = length
                append('\uFFFC')
                addStringAnnotation(MailInlineImageAnnotation, key, offset, length)
            }
            start = index + 1
        }
        append(parsed.subSequence(start, parsed.length).toString())
        for (span in parsed.getSpans(0, parsed.length, Any::class.java)) {
            val style =
                when (span) {
                    is StyleSpan ->
                        SpanStyle(
                            fontWeight =
                                if (span.style and Typeface.BOLD != 0) FontWeight.Bold else null,
                            fontStyle =
                                if (span.style and Typeface.ITALIC != 0) FontStyle.Italic else null,
                        )
                    is UnderlineSpan -> SpanStyle(textDecoration = TextDecoration.Underline)
                    is StrikethroughSpan -> SpanStyle(textDecoration = TextDecoration.LineThrough)
                    is RelativeSizeSpan -> SpanStyle(fontSize = span.sizeChange.em)
                    else -> null
                }
            val from = parsed.getSpanStart(span)
            val to = parsed.getSpanEnd(span)
            if (style != null) addStyle(style, from, to)
            if (span is URLSpan) {
                span.url.safeMailBodyLink()?.let { url ->
                    addLink(
                        LinkAnnotation.Url(
                            url,
                            TextLinkStyles(
                                style = SpanStyle(textDecoration = TextDecoration.Underline),
                            ),
                        ),
                        from,
                        to,
                    )
                }
            }
        }
    }
    val prefixes = sortedMapOf<Int, String>()
    for (quote in parsed.getSpans(0, parsed.length, QuoteSpan::class.java)) {
        val end = parsed.getSpanEnd(quote)
        var line = parsed.getSpanStart(quote)
        while (line < end) {
            if (parsed[line] != '\n') prefixes[line] = prefixes[line].orEmpty() + "│ "
            val newline = text.text.indexOf('\n', line)
            if (newline == -1) break
            line = newline + 1
        }
    }
    for (bullet in parsed.getSpans(0, parsed.length, BulletSpan::class.java)) {
        val line = parsed.getSpanStart(bullet)
        prefixes[line] = prefixes[line].orEmpty() + "• "
    }
    val formatted =
        if (prefixes.isEmpty()) text
        else
            buildAnnotatedString {
                var start = 0
                for ((index, prefix) in prefixes) {
                    append(text, start, index)
                    append(prefix)
                    start = index
                }
                append(text, start, text.length)
            }
    return NativeMailBody(formatted, placed)
}

private fun String.mailContentId() = trim().lowercase().removePrefix("cid:").trim('<', '>')

private fun Element.preserveMailHtmlStructure() {
    // HtmlCompat discards table boundaries and doesn't lay out ordered lists.
    for (row in select("tr")) {
        row.tagName("div")
        val cells = row.children().filter { it.normalName() == "td" || it.normalName() == "th" }
        for ((index, cell) in cells.withIndex()) {
            cell.tagName("span")
            // Email clients often wrap each cell in a paragraph even for a single line.
            val paragraph = cell.children().singleOrNull()
            if (paragraph?.isMailBodyParagraph() == true && cell.ownText().isBlank()) {
                paragraph.unwrap()
            }
            if (index > 0) cell.before(TextNode(" | "))
        }
    }
    select("table, thead, tbody, tfoot, caption").forEach { it.tagName("div") }

    for (list in select("ol")) {
        list.tagName("div")
        val items = list.children().filter { it.normalName() == "li" }
        val reversed = list.hasAttr("reversed")
        val step = if (reversed) -1 else 1
        var number =
            list.attr("start").trim().toIntOrNull()?.toLong()
                ?: if (reversed) items.size.toLong() else 1L
        for (item in items) {
            item.tagName("div")
            number = item.attr("value").trim().toIntOrNull()?.toLong() ?: number
            // Put the number inside a leading paragraph so it stays on the item's first line.
            var content = item
            while (true) {
                val first =
                    content.childNodes().firstOrNull {
                        it is Element || it is TextNode && !it.isBlank
                    }
                if (first !is Element || !first.isMailBodyParagraph()) break
                content = first
            }
            content.prependChild(TextNode("$number. "))
            number += step
        }
    }
}

private fun Element.isMailBodyParagraph() = normalName() == "p" || normalName() == "div"

private val mailBodyPhoneNumber = Regex("""\+?[0-9().-]+""")
private val mailBodyPhoneParameter = Regex("[A-Za-z0-9-]+=[A-Za-z0-9.+()-]+")

private fun String.safeMailBodyLink(): String? =
    when {
        startsWith("mailto:", ignoreCase = true) ->
            (conversationLink(this) as? ConversationLink.Mail)?.uri
        startsWith("tel:", ignoreCase = true) -> safeMailBodyPhoneLink()
        else ->
            toHttpUrlOrNull()
                ?.takeIf { it.encodedUsername.isEmpty() && it.encodedPassword.isEmpty() }
                ?.toString()
    }

private fun String.safeMailBodyPhoneLink(): String? {
    val uri =
        try {
            URI(this)
        } catch (_: URISyntaxException) {
            return null
        }
    if (!uri.isOpaque || uri.rawFragment != null) return null
    val parts = uri.schemeSpecificPart.split(';')
    val number = parts.first()
    if (
        !mailBodyPhoneNumber.matches(number) ||
            number.none { it in '0'..'9' } ||
            parts.drop(1).any { !mailBodyPhoneParameter.matches(it) }
    ) {
        return null
    }
    return "tel:" + uri.rawSchemeSpecificPart
}

@Composable
internal fun MailDraftBody(
    model: MailDraftModel,
    id: String,
    draft: MailDraft,
    effectiveStatus: MailDraftStatus? = draft.status,
    onQuoteSelection: ((ComposerFeedbackSelection) -> Boolean)? = null,
    openLink: (String) -> Unit,
) =
    key(model, id, draft.gmailMessageId, draft.body, draft.bodyHtml, draft.inlineImages) {
        val body by
            produceState(
                NativeMailBody(
                    AnnotatedString(draft.body.takeIf { draft.bodyHtml.isNullOrBlank() }.orEmpty()),
                    emptyMap(),
                ),
            ) {
                value =
                    withContext(Dispatchers.Default) {
                        nativeMailBody(draft.body, draft.bodyHtml, draft.inlineImages.orEmpty())
                    }
            }
        val launchLink by rememberUpdatedState(openLink)
        val uriHandler = remember {
            object : UriHandler {
                override fun openUri(uri: String) {
                    uri.safeMailBodyLink()?.let(launchLink)
                }
            }
        }
        val parts =
            remember(body) {
                body.text.getStringAnnotations(MailInlineImageAnnotation, 0, body.text.length)
            }
        val revision =
            when {
                parts.isEmpty() -> ""
                // Outlook part IDs are attachment IDs within the draft. Gmail MIME IDs
                // are positional and need a message revision to distinguish replacements.
                draft.provider == MailDraftProvider.OUTLOOK -> "outlook"
                else ->
                    draft.gmailMessageId?.takeIf { it.isNotBlank() }
                        ?: remember { UUID.randomUUID().toString() }
            }
        CompositionLocalProvider(LocalUriHandler provides uriHandler) {
            val bodyContent: @Composable () -> Unit = {
                Column {
                    val style = MaterialTheme.typography.bodyMedium
                    var start = 0
                    for (part in parts) {
                        if (start < part.start)
                            Text(body.text.subSequence(start, part.start), style = style)
                        key(part.item) {
                            MailInlineImage(model, id, revision, body.images.getValue(part.item))
                        }
                        start = part.end
                    }
                    if (start < body.text.length)
                        Text(body.text.subSequence(start, body.text.length), style = style)
                }
            }
            val canQuote = onQuoteSelection != null && effectiveStatus != MailDraftStatus.DELETED
            val selectionState = remember(id) { SelectionState() }
            val quoteLabel =
                if (canQuote) stringResource(R.string.conversation_selection_quote) else null
            val mailSource =
                if (canQuote) {
                    remember(id, effectiveStatus, draft.gmailMessageId) {
                        val status =
                            if (effectiveStatus == MailDraftStatus.SENT)
                                ComposerFeedbackMailStatus.SENT
                            else ComposerFeedbackMailStatus.DRAFT
                        ComposerFeedbackSource.Mail(
                            id = id,
                            status = status,
                            sentId =
                                draft.gmailMessageId?.takeIf {
                                    status == ComposerFeedbackMailStatus.SENT && it.isNotEmpty()
                                },
                        )
                    }
                } else null
            SelectionContainer(
                state = selectionState,
                modifier =
                    if (canQuote && quoteLabel != null && mailSource != null) {
                        Modifier.conversationSelectionContextMenu(
                            selectionState = selectionState,
                            quoteLabel = quoteLabel,
                            source = mailSource,
                            onQuote = onQuoteSelection,
                        )
                    } else Modifier,
                content = bodyContent,
            )
        }
    }

private data class MailInlinePart(val draftId: String, val partId: String)

@Composable
private fun MailInlineImage(
    model: MailDraftModel,
    id: String,
    revision: String,
    image: MailDraftImage,
) {
    val label = image.alt.ifBlank { stringResource(R.string.mail_review_inline_image) }
    val context = LocalContext.current
    val cacheKey = "mail/${model.inlineImageCacheScope}/$id/$revision/${image.partId}"
    val allowNetwork = rememberDestinationActivated(model, cacheKey)
    if (!allowNetwork) {
        val cached =
            remember(context, cacheKey) {
                (context.imageLoader.memoryCache?.get(MemoryCache.Key(cacheKey))?.image
                        as? BitmapImage)
                    ?.bitmap
            }
        if (cached != null) {
            Image(
                cached.asImageBitmap(),
                label,
                Modifier.heightIn(max = 280.dp),
                contentScale = ContentScale.Inside,
            )
        } else {
            Spacer(Modifier.fillMaxWidth().height(MailInlineImagePlaceholderHeight))
        }
        return
    }
    val request =
        remember(context, model, id, revision, image.partId, cacheKey) {
            ImageRequest.Builder(context)
                .data(MailInlinePart(id, image.partId))
                .memoryCacheKey(cacheKey)
                .fetcherFactory<MailInlinePart> { part, options, _ ->
                    Fetcher {
                        val contents =
                            withContext(Dispatchers.Main.immediate) {
                                model.part(part.draftId, part.partId, MaxInlineMailPartBytes)
                            }
                        SourceFetchResult(
                            source = ImageSource(Buffer().write(contents), options.fileSystem),
                            mimeType = null,
                            dataSource = DataSource.NETWORK,
                        )
                    }
                }
                .diskCachePolicy(CachePolicy.DISABLED)
                .build()
        }
    SubcomposeAsyncImage(
        request,
        label,
        Modifier.heightIn(max = 280.dp),
        contentScale = ContentScale.Inside,
        loading = { MailInlineImageLoading(cacheKey) },
        error = { MailInlineImageUnavailable() },
    )
}

private val MailInlineImagePlaceholderHeight = 160.dp

@Composable
private fun MailInlineImageLoading(cacheKey: String) {
    val visible = rememberPreparationSkeleton(preparing = true, preparationScope = cacheKey)
    val interactive = LocalDestinationInteractive.current
    if (!visible) {
        Spacer(Modifier.fillMaxWidth().height(MailInlineImagePlaceholderHeight))
        return
    }
    val loadingLabel = stringResource(MediaR.string.artifact_image_loading)
    OkouSkeletonBlock(
        Modifier.fillMaxWidth()
            .height(MailInlineImagePlaceholderHeight)
            .semantics {
                contentDescription = loadingLabel
                if (interactive) liveRegion = LiveRegionMode.Polite
            }
            .testTag("mail_inline_image_loading"),
    )
}

@Composable
private fun MailInlineImageUnavailable() {
    val interactive = LocalDestinationInteractive.current
    val shape = RoundedCornerShape(8.dp)
    Box(
        Modifier.fillMaxWidth()
            .heightIn(min = MailInlineImagePlaceholderHeight)
            .testTag("mail_inline_image_unavailable")
            .clip(shape)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, shape)
            .padding(16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            stringResource(MediaR.string.artifact_image_unavailable),
            modifier =
                if (interactive) {
                    Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                } else Modifier,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

internal fun MailDraftAttachment.resolvedContentType(): String =
    resolveAttachmentContentType(contentType, filename)

@Composable
internal fun MailPartPreview(
    model: MailDraftModel,
    id: String,
    part: MailDraftAttachment,
    close: () -> Unit,
    revision: String? = null,
) {
    val context = LocalContext.current
    val resumed by rememberUpdatedState(rememberDestinationResumed())
    val tooLarge = part.size > MaxChatAttachmentBytes
    val resolvedType = part.resolvedContentType()
    val size = part.size.takeIf { it >= 0L }
    val previewKind =
        if (tooLarge || part.partId == null) null
        else localFilePreviewKind(resolvedType, part.filename, size)
    val preview by
        key(model, id, part, revision) {
            produceState<LocalFileState>(
                if (tooLarge || part.partId == null) LocalFileState.Unavailable
                else LocalFileState.Loading,
            ) {
                val partId = part.partId
                if (tooLarge || partId == null) {
                    value = LocalFileState.Unavailable
                    return@produceState
                }
                snapshotFlow { resumed }.first { it }
                var file: File? = null
                try {
                    val target =
                        withContext(Dispatchers.IO) {
                            createMailPreviewFile(context.cacheDir).also { file = it }
                        }
                    model.downloadPart(id, partId, target, MaxChatAttachmentBytes)
                    value = LocalFileState.Ready(target)
                    awaitCancellation()
                } catch (_: ApiFailure) {
                    value = LocalFileState.Unavailable
                } catch (_: IOException) {
                    value = LocalFileState.Unavailable
                } finally {
                    withContext(NonCancellable + Dispatchers.IO) { deleteMailPreviewFile(file) }
                }
            }
        }
    if (previewKind != null) {
        ModalLocalFileViewerDialog(onBack = close) {
            LocalFileViewer(
                item =
                    LocalFilePreviewItem(
                        accessKey = "$id:${part.partId ?: part.filename}:${revision.orEmpty()}",
                        kind = previewKind,
                        filename = part.filename,
                        contentType = resolvedType,
                        size = size,
                        file = preview,
                    ),
                wide = false,
                handleSystemBack = false,
                onBack = close,
                scopeTitle = stringResource(R.string.chat_attachments),
            )
        }
    } else {
        ChatAttachmentFilePreview(
            filename = part.filename,
            contentType = resolvedType,
            size = size,
            file = preview,
            tooLarge = tooLarge,
            loadingKey = part.partId ?: id,
            close = close,
        )
    }
}
