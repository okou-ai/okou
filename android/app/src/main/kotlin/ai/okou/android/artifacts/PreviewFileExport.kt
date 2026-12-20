package ai.okou.android.artifacts

import ai.okou.android.chat.normalizeExportMediaType
import ai.okou.android.chat.sanitizeAttachmentFilename
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember

internal data class PreviewFileExport(
    val filename: String,
    val mediaType: String,
    val openType: String?,
)

@Composable
internal fun rememberPreviewFileExport(
    contentType: String,
    filename: String,
    inspection: ArtifactContent.FilePreview?,
    archive: Boolean,
    blocked: Boolean = false,
): PreviewFileExport =
    remember(contentType, filename, inspection, archive, blocked) {
        val safeName = sanitizeAttachmentFilename(filename)
        val type = inspection.genericFileType ?: normalizeExportMediaType(contentType, filename)
        val openType =
            when {
                blocked || !inspection.allowsExternalOpen(archive) -> null
                requiresPackageInstallConfirmation(contentType, safeName) -> contentType
                else -> type
            }
        PreviewFileExport(safeName, type, openType)
    }
