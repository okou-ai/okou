package ai.okou.android.chat

import ai.okou.android.R
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.content.OkouCoverShape
import android.text.format.Formatter
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import java.util.Locale

/**
 * A result in a reader's words, as iOS `ChatArtifact` names it for the transcript: what it is
 * ("Slides", "Website"), the glyph for it and, for a website, its address. The same words describe
 * a file the user attached and one Okou made.
 */
internal data class MessageResult(
    val filename: String,
    val kind: Kind,
    /** A website's address; null when the link only references it. */
    val host: String? = null,
) {
    enum class Kind(
        @param:DrawableRes val icon: Int,
        /** Null when the file's format is the best name for it ("PDF", "CSV"). */
        @param:StringRes val label: Int?,
        val cover: OkouCoverShape? = null,
    ) {
        Slides(UiR.drawable.okou_ic_layers, R.string.result_slides, OkouCoverShape.Slide),
        Website(
            UiR.drawable.okou_ic_language,
            MediaR.string.artifact_site,
            OkouCoverShape.Page,
        ),
        Image(UiR.drawable.okou_ic_image, MediaR.string.artifact_image),
        Video(UiR.drawable.okou_ic_video, MediaR.string.artifact_video),
        Audio(UiR.drawable.okou_ic_speech_to_text, MediaR.string.artifact_audio),
        Pdf(UiR.drawable.okou_ic_description, null, OkouCoverShape.Document),
        /** A word processor's file, whose first page is worth a cover. */
        Document(
            UiR.drawable.okou_ic_description,
            R.string.result_document,
            OkouCoverShape.Document,
        ),
        Text(UiR.drawable.okou_ic_description, R.string.result_document),
        Data(UiR.drawable.okou_ic_table_chart, null),
        Spreadsheet(UiR.drawable.okou_ic_table_chart, R.string.result_spreadsheet),
        Archive(UiR.drawable.okou_ic_folder_zip, MediaR.string.artifact_zip),
        Database(UiR.drawable.okou_ic_database, MediaR.string.artifact_database),
        File(UiR.drawable.okou_ic_description, null),
    }

    val format: String
        get() = resultFormat(filename)

    /** A picture or a video, drawn as the fixed tile instead of a card. */
    val isPicture: Boolean
        get() = kind == Kind.Image || kind == Kind.Video

    /**
     * "Slides · PPTX · 2.3 MB", "Website · lumina.okou.app". A page's address shows only when the
     * title is not already that address, and its "HTML" says nothing to a reader.
     */
    @Composable
    fun detail(title: String, sizeBytes: Long? = null): String {
        val context = LocalContext.current
        val format = format.uppercase(Locale.ROOT)
        val name =
            kind.label?.let { stringResource(it) }
                ?: format.ifEmpty { stringResource(MediaR.string.artifact_file) }
        return listOfNotNull(
                name,
                if (kind == Kind.Website) host?.takeIf { it != title }
                else format.takeIf { it.isNotEmpty() && it != name.uppercase(Locale.ROOT) },
                sizeBytes?.let { Formatter.formatShortFileSize(context, it) },
            )
            .joinToString(" · ")
    }
}

internal fun fileResult(
    filename: String,
    contentType: String = "",
    host: String? = null,
): MessageResult {
    val kind = resultKind(filename, contentType)
    return MessageResult(filename, kind, host.takeIf { kind == MessageResult.Kind.Website })
}

internal fun websiteMessageResult(host: String) =
    MessageResult(host, MessageResult.Kind.Website, host)

private fun resultFormat(filename: String): String {
    val name = filename.substringAfterLast('/')
    val dot = name.lastIndexOf('.')
    val format = if (dot <= 0) "" else name.substring(dot + 1)
    return format
        .takeIf { it.length in 1..16 && it.all(Char::isLetterOrDigit) }
        ?.lowercase(Locale.ROOT)
        .orEmpty()
}

private fun resultKind(filename: String, contentType: String): MessageResult.Kind {
    val rawType = contentType.substringBefore(';').trim().lowercase(Locale.ROOT)
    val resolved = resolveAttachmentContentType(contentType, filename)
    return when (val format = resultFormat(filename)) {
        in SlideFormats -> MessageResult.Kind.Slides
        "html",
        "htm" -> MessageResult.Kind.Website
        in DocumentFormats -> MessageResult.Kind.Document
        in SpreadsheetFormats -> MessageResult.Kind.Spreadsheet
        "csv",
        "json" -> MessageResult.Kind.Data
        else ->
            when {
                resolved.isAttachmentImage -> MessageResult.Kind.Image
                resolved.isAttachmentVideo -> MessageResult.Kind.Video
                resolved.isAttachmentAudio -> MessageResult.Kind.Audio
                resolved.isAttachmentPdf -> MessageResult.Kind.Pdf
                isAttachmentArchive(resolved, filename) -> MessageResult.Kind.Archive
                isAttachmentSqlite(resolved, filename) -> MessageResult.Kind.Database
                rawType == "text/html" -> MessageResult.Kind.Website
                format in TextFormats || rawType == "text/plain" || rawType == "text/markdown" ->
                    MessageResult.Kind.Text
                else -> MessageResult.Kind.File
            }
    }
}

private val SlideFormats = setOf("ppt", "pptx", "key", "odp")
private val DocumentFormats = setOf("doc", "docx", "pages", "odt", "rtf")
private val SpreadsheetFormats = setOf("xls", "xlsx", "numbers", "ods")
private val TextFormats = setOf("md", "markdown", "txt", "log", "xml", "yaml", "yml", "tsv")
