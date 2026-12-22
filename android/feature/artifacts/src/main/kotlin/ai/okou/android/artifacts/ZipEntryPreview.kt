package ai.okou.android.artifacts

import java.io.File
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

sealed interface ZipEntryPrepared {
    data object Loading : ZipEntryPrepared

    data object Encrypted : ZipEntryPrepared

    data object Unsupported : ZipEntryPrepared

    data object TooLarge : ZipEntryPrepared

    data object Unsafe : ZipEntryPrepared

    data object Failed : ZipEntryPrepared

    data class FileReady(val file: File) : ZipEntryPrepared

    data class TextReady(val document: PreparedArtifactDocument<*>) : ZipEntryPrepared

    data class Inspected(val preview: ArtifactContent.FilePreview) : ZipEntryPrepared

    val inspection: ArtifactContent.FilePreview?
        get() = (this as? Inspected)?.preview

    val extractedFile: File?
        get() =
            when (this) {
                is FileReady -> file
                is Inspected -> (preview as? ArtifactContent.ReadyFile)?.file
                else -> null
            }
}

internal val ZipArchiveEntry.previewPlaceholder: ZipEntryPrepared
    get() =
        when {
            isEncrypted -> ZipEntryPrepared.Encrypted
            kind == ZipEntryKind.Other -> ZipEntryPrepared.Unsupported
            else -> ZipEntryPrepared.Loading
        }

internal suspend fun ZipEntryOverlay.loadEntry(
    entry: ZipArchiveEntry,
    directory: File?,
    parseMarkdown: (String) -> ArtifactMarkdownContent?,
): ZipEntryPrepared {
    val context = currentCoroutineContext()
    if (directory == null) {
        val extracted =
            ZipArchiveReader.extractEntryToText(
                archiveFile = archiveFile,
                entry = entry,
                maxBytes = MAX_ZIP_TEXT_BYTES,
                checkActive = { context.ensureActive() },
                format = index.format,
            )
        return when (extracted) {
            is ZipTextExtractResult.Ready ->
                ZipEntryPrepared.TextReady(
                    prepareArtifactDocumentPreview(
                        contentType = entry.mimeType,
                        filename = entry.filename,
                        rawText = extracted.text,
                        byteTruncated = extracted.truncated,
                        previewBytes = extracted.previewBytes,
                        totalBytes = extracted.totalBytes,
                        parseMarkdown = parseMarkdown,
                    ),
                )
            ZipTextExtractResult.TooLarge -> ZipEntryPrepared.TooLarge
            ZipTextExtractResult.Unsafe -> ZipEntryPrepared.Unsafe
            ZipTextExtractResult.Encrypted -> ZipEntryPrepared.Encrypted
            ZipTextExtractResult.Binary -> ZipEntryPrepared.Unsupported
            ZipTextExtractResult.Failed -> ZipEntryPrepared.Failed
        }
    }
    val format =
        when (entry.kind) {
            ZipEntryKind.Zip ->
                PreviewFileFormat.Archive(
                    checkNotNull(archiveFormatForFilename(entry.filename)),
                )
            ZipEntryKind.Database -> PreviewFileFormat.Database
            else -> null
        }
    val extracted =
        ZipArchiveReader.extractEntryToFile(
            archiveFile = archiveFile,
            entry = entry,
            targetDir = directory,
            maxBytes = ZipArchiveReader.previewByteLimit(entry.kind),
            checkActive = { context.ensureActive() },
            format = index.format,
        )
    return when (extracted) {
        is ZipExtractResult.Ready ->
            if (format == null) ZipEntryPrepared.FileReady(extracted.file)
            else ZipEntryPrepared.Inspected(format.inspect(extracted.file, entry.filename))
        ZipExtractResult.TooLarge ->
            if (format != null) ZipEntryPrepared.Inspected(format.oversized)
            else ZipEntryPrepared.TooLarge
        ZipExtractResult.Unsafe -> ZipEntryPrepared.Unsafe
        ZipExtractResult.Encrypted -> ZipEntryPrepared.Encrypted
        ZipExtractResult.Failed ->
            if (format is PreviewFileFormat.Archive)
                ZipEntryPrepared.Inspected(ArtifactContent.ZipInvalid)
            else ZipEntryPrepared.Failed
    }
}
