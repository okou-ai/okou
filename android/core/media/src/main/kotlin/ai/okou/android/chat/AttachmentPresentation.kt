package ai.okou.android.chat

import ai.okou.android.artifacts.artifactFileTypeForFilename
import ai.okou.android.artifacts.detectArchiveFormat
import ai.okou.android.artifacts.isSqliteCandidate
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import android.text.format.Formatter
import androidx.annotation.DrawableRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource

val String.isAttachmentImage: Boolean
    get() = startsWith("image/", ignoreCase = true)

val String.isAttachmentVideo: Boolean
    get() = startsWith("video/", ignoreCase = true)

val String.isAttachmentAudio: Boolean
    get() = startsWith("audio/", ignoreCase = true)

val String.isAttachmentPdf: Boolean
    get() = substringBefore(';').trim().equals("application/pdf", ignoreCase = true)

fun isAttachmentArchive(contentType: String, filename: String): Boolean =
    detectArchiveFormat(contentType, filename) != null

fun isAttachmentSqlite(contentType: String, filename: String): Boolean =
    isSqliteCandidate(contentType, filename)

fun resolveAttachmentContentType(contentType: String, filename: String): String =
    artifactFileTypeForFilename(contentType, filename)

@Composable
fun attachmentSummary(type: String, size: Long?, filename: String = ""): String {
    val label =
        stringResource(
            when {
                type.isAttachmentVideo -> MediaR.string.artifact_video
                type.isAttachmentAudio -> MediaR.string.artifact_audio
                type.isAttachmentImage -> MediaR.string.chat_attachment_type_image
                type.isAttachmentPdf -> MediaR.string.artifact_pdf
                isAttachmentArchive(type, filename) -> MediaR.string.artifact_zip
                isAttachmentSqlite(type, filename) -> MediaR.string.artifact_database
                type.startsWith("text/", ignoreCase = true) ->
                    MediaR.string.chat_attachment_type_text
                else -> MediaR.string.artifact_file
            },
        )
    return if (size == null) label
    else
        stringResource(
            UiR.string.okou_metadata,
            label,
            Formatter.formatShortFileSize(LocalContext.current, size),
        )
}

@DrawableRes
fun attachmentIcon(type: String, filename: String = ""): Int =
    when {
        type.isAttachmentVideo -> MediaR.drawable.okou_ic_videocam
        type.isAttachmentAudio -> UiR.drawable.okou_ic_audio_file
        type.isAttachmentImage -> UiR.drawable.okou_ic_image
        type.isAttachmentPdf -> UiR.drawable.okou_ic_description
        isAttachmentArchive(type, filename) -> UiR.drawable.okou_ic_folder_zip
        isAttachmentSqlite(type, filename) -> UiR.drawable.okou_ic_database
        else -> UiR.drawable.okou_ic_file
    }
