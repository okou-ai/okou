package ai.okou.android.chat

import ai.okou.android.R
import ai.okou.android.SettingsSheet
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.MaxChatAttachmentBytes
import android.graphics.Color
import android.graphics.Typeface
import android.text.style.ImageSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.UnderlineSpan
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toDrawable
import androidx.core.text.HtmlCompat
import androidx.core.text.parseAsHtml
import coil3.compose.AsyncImage
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withContext

private const val MaxInlineMailPartBytes = 25L * 1024 * 1024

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
    val parsed =
        html.parseAsHtml(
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
                appendInlineContent(key, "\uFFFC")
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
                    else -> null
                }
            if (style != null) addStyle(style, parsed.getSpanStart(span), parsed.getSpanEnd(span))
        }
    }
    return NativeMailBody(text.takeUnless { it.isBlank() } ?: AnnotatedString(plain), placed)
}

private fun String.mailContentId() = trim().lowercase().removePrefix("cid:").trim('<', '>')

@Composable
internal fun MailDraftBody(model: MailDraftModel, id: String, draft: MailDraft) =
    key(id, draft.gmailMessageId, draft.body, draft.bodyHtml, draft.inlineImages) {
        val body by
            produceState(
                NativeMailBody(AnnotatedString(draft.body), emptyMap()),
            ) {
                value =
                    withContext(Dispatchers.Default) {
                        nativeMailBody(draft.body, draft.bodyHtml, draft.inlineImages.orEmpty())
                    }
            }
        val density = LocalDensity.current
        val inline =
            remember(model, id, body.images, density) {
                body.images.mapValues { (_, image) ->
                    InlineTextContent(
                        with(density) {
                            Placeholder(
                                144.dp.toSp(),
                                100.dp.toSp(),
                                PlaceholderVerticalAlign.Center,
                            )
                        },
                    ) {
                        MailInlineImage(model, id, image)
                    }
                }
            }
        Text(body.text, inlineContent = inline, style = MaterialTheme.typography.bodyMedium)
    }

@Composable
private fun MailInlineImage(model: MailDraftModel, id: String, image: MailDraftImage) {
    val label = image.alt.ifBlank { stringResource(R.string.mail_review_inline_image) }
    val bytes by
        produceState<ByteArray?>(null, model, id, image.partId) {
            value =
                try {
                    model.part(id, image.partId, MaxInlineMailPartBytes)
                } catch (_: ApiFailure) {
                    null
                }
        }
    val context = LocalContext.current
    val contents = bytes
    if (contents == null) Text(label, style = MaterialTheme.typography.bodySmall)
    else {
        val request =
            remember(contents, context) {
                ImageRequest.Builder(context)
                    .data(contents)
                    .memoryCachePolicy(CachePolicy.DISABLED)
                    .diskCachePolicy(CachePolicy.DISABLED)
                    .build()
            }
        AsyncImage(
            request,
            label,
            Modifier.fillMaxSize(),
            contentScale = ContentScale.Fit,
        )
    }
}

private sealed interface MailPartFile {
    data object Loading : MailPartFile

    data object Failed : MailPartFile

    data class Ready(val file: File) : MailPartFile
}

@Composable
internal fun MailPartPreview(
    model: MailDraftModel,
    id: String,
    part: MailDraftAttachment,
    close: () -> Unit,
) {
    val context = LocalContext.current
    val tooLarge = part.size > MaxChatAttachmentBytes
    val preview by
        produceState<MailPartFile>(MailPartFile.Loading, model, id, part) {
            if (tooLarge || part.partId == null) {
                value = MailPartFile.Failed
                return@produceState
            }
            var file: File? = null
            try {
                val target =
                    withContext(Dispatchers.IO) {
                        createMailPreviewFile(context.cacheDir).also { file = it }
                    }
                model.downloadPart(id, part.partId, target, MaxChatAttachmentBytes)
                value = MailPartFile.Ready(target)
                awaitCancellation()
            } catch (_: ApiFailure) {
                value = MailPartFile.Failed
            } catch (_: IOException) {
                value = MailPartFile.Failed
            } finally {
                withContext(NonCancellable + Dispatchers.IO) { deleteMailPreviewFile(file) }
            }
        }
    val file = (preview as? MailPartFile.Ready)?.file
    if (file != null) {
        ChatAttachmentFilePreview(
            part.filename,
            part.contentType,
            part.size,
            file,
            cached = true,
            close = close,
        )
    } else {
        SettingsSheet(
            title = part.filename,
            onDismiss = close,
            fullScreenInShortWindow = true,
        ) {
            when {
                tooLarge -> Text(stringResource(R.string.chat_attachment_too_large))
                preview == MailPartFile.Failed ->
                    Text(stringResource(R.string.chat_attachment_preview_unavailable))
                else -> ConversationActionSkeleton(part.partId ?: id, "mail-part-skeleton")
            }
        }
    }
}
