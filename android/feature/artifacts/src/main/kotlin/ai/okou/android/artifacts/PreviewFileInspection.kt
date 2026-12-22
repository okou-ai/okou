package ai.okou.android.artifacts

import ai.okou.android.api.FALLBACK_BINARY_MIME_TYPE
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Metadata can reject a transfer early. The readers enforce the limit on the actual bytes. */
internal sealed class PreviewFileFormat(
    val byteLimit: Long,
    val oversized: ArtifactContent.FilePreview,
) {
    class Archive(val format: ArchiveFormat) :
        PreviewFileFormat(MAX_ZIP_BYTES, ArtifactContent.ZipOversized)

    data object Database : PreviewFileFormat(MAX_SQLITE_BYTES, ArtifactContent.SqliteOversized)

    suspend fun inspect(file: File, filename: String): ArtifactContent.FilePreview =
        when (this) {
            is Archive ->
                withContext(Dispatchers.IO) {
                    val context = currentCoroutineContext()
                    when (
                        val result =
                            ZipArchiveReader.inspect(
                                file = file,
                                format = format,
                                checkActive = { context.ensureActive() },
                                archiveFilename = filename,
                            )
                    ) {
                        is ZipInspectResult.Ready -> ArtifactContent.Zip(file, result.index)
                        ZipInspectResult.Empty -> ArtifactContent.ZipEmpty
                        ZipInspectResult.Oversized -> oversized
                        ZipInspectResult.TooManyEntries -> ArtifactContent.ZipTooManyEntries
                        ZipInspectResult.Unsafe -> ArtifactContent.ZipUnsafe
                        ZipInspectResult.Corrupt -> ArtifactContent.ZipInvalid
                    }
                }
            Database ->
                when (val result = SqliteDatabaseReader.inspectSchema(file)) {
                    is SqliteInspectResult.Ready -> ArtifactContent.Sqlite(file, result.index)
                    SqliteInspectResult.Empty -> ArtifactContent.SqliteEmpty
                    SqliteInspectResult.Oversized -> oversized
                    SqliteInspectResult.NotSqlite -> ArtifactContent.Unsupported
                    SqliteInspectResult.Corrupt -> ArtifactContent.SqliteInvalid
                }
        }
}

/** Export access can arrive before inspection rules out an unsafe archive. */
fun ArtifactContent?.allowsExternalOpen(archive: Boolean = false): Boolean =
    this != ArtifactContent.ZipUnsafe && (!archive || this is ArtifactContent.FilePreview)

/** Only apply to inspected files. A non-database header overrides even a database extension. */
internal val ArtifactContent.FilePreview?.genericFileType: String?
    get() = if (this == ArtifactContent.Unsupported) FALLBACK_BINARY_MIME_TYPE else null
