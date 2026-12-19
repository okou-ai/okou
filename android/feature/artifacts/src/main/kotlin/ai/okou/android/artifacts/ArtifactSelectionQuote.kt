package ai.okou.android.artifacts

import androidx.pdf.selection.LinkSelection
import androidx.pdf.selection.Selection
import androidx.pdf.selection.model.TextSelection

data class ArtifactQuoteMetadata(
    val fileId: String,
    val filenameSnapshot: String,
    val artifactId: String? = null,
)

fun ArtifactPreviewState?.resolveQuoteMetadata(
    parseArtifact: (String) -> MessageArtifact? = ::parseMessageArtifact,
): ArtifactQuoteMetadata? {
    val preview = this ?: return null
    if (preview.problem.isImageUnavailable) return null
    val resourceFile = preview.info?.resource as? ArtifactResource.File
    val fileId =
        preview.access?.fileId?.takeIf { it.isNotBlank() }
            ?: resourceFile?.fileId?.takeIf { it.isNotBlank() }
            ?: return null
    val filenameSnapshot =
        preview.access?.name?.takeIf { it.isNotBlank() }
            ?: resourceFile?.name?.takeIf { it.isNotBlank() }
            ?: preview.item?.title?.takeIf { it.isNotBlank() }
            ?: return null
    val artifactId =
        preview.access?.artifactId?.takeIf { it.isNotBlank() }
            ?: preview.access?.linkSource?.id?.takeIf { it.isNotBlank() }
            ?: preview.id.takeIf {
                it.isNotBlank() && parsePreviewTarget(it, parseArtifact) is PreviewTarget.Artifact
            }
    return ArtifactQuoteMetadata(
        fileId = fileId,
        filenameSnapshot = filenameSnapshot,
        artifactId = artifactId,
    )
}

data object PdfQuoteMenuKey

data class PdfSelectionQuoteAction(
    val label: String,
    val canQuote: (String) -> Boolean,
    val onQuote: (String) -> Boolean,
)

fun pdfSelectedRawText(selection: Selection?): String? =
    when (selection) {
        is LinkSelection -> selection.linkText.toString()
        is TextSelection -> selection.text.toString()
        else -> null
    }
