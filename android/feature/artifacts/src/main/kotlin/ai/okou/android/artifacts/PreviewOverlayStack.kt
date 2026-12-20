package ai.okou.android.artifacts

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.Closeable
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

private val nextZipOverlayNumber = AtomicLong(1L)

fun nextZipOverlayId(): Long = nextZipOverlayNumber.getAndIncrement()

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

    val extractedFile: File?
        get() =
            when (this) {
                is FileReady -> file
                is Inspected -> (preview as? ArtifactContent.ReadyFile)?.file
                else -> null
            }
}

val ZipArchiveEntry.previewPlaceholder: ZipEntryPrepared
    get() =
        when {
            isEncrypted -> ZipEntryPrepared.Encrypted
            kind == ZipEntryKind.Other -> ZipEntryPrepared.Unsupported
            else -> ZipEntryPrepared.Loading
        }

class ZipEntryOverlay(
    val depth: Int,
    val openerArtifactId: String,
    val parentOverlayId: Long?,
    val archiveName: String,
    val archiveFile: File,
    val index: ZipArchiveIndex,
    val initialEntryIndex: Int,
    val previewOnly: Boolean,
    val tempDir: File,
    val sourcePin: Closeable? = null,
    val initiallyExpanded: Boolean = false,
    val overlayId: Long = nextZipOverlayNumber.getAndIncrement(),
) {
    val findStore = PreviewFindStore()
    var settledEntryIndex by
        mutableIntStateOf(initialEntryIndex.coerceIn(0, index.entries.lastIndex.coerceAtLeast(0)))
    // A child can outlive the parent page's composition and still uses its extracted file.
    var prepared by mutableStateOf<ZipEntryPrepared>(ZipEntryPrepared.Loading)
        private set

    // A pager can settle during its exit animation. A cancelled read can also still be on IO.
    private var activePreparations = 0
    private var deleteOnRelease: ((List<File>) -> Unit)? = null

    suspend fun prepareEntry(entryIndex: Int, load: suspend (ZipArchiveEntry) -> ZipEntryPrepared) {
        if (deleteOnRelease != null) return
        if (settledEntryIndex == entryIndex && prepared != ZipEntryPrepared.Loading) return
        val previous = prepared.extractedFile
        val entry = index.entries[entryIndex]
        settledEntryIndex = entryIndex
        prepared = entry.previewPlaceholder
        if (previous != null) withContext(NonCancellable + Dispatchers.IO) { previous.delete() }
        if (deleteOnRelease != null || prepared != ZipEntryPrepared.Loading) return

        activePreparations++
        try {
            val result = load(entry)
            if (deleteOnRelease == null) prepared = result
        } finally {
            activePreparations--
            if (activePreparations == 0) deleteOnRelease?.invoke(listOf(tempDir))
        }
    }

    /**
     * Return idle directories for batch deletion. The last running preparation releases its own.
     */
    internal fun release(deleteDirs: (List<File>) -> Unit): File? {
        sourcePin?.close()
        deleteOnRelease = deleteDirs
        return tempDir.takeIf { activePreparations == 0 }
    }
}

data class PreviewReturnFocus(
    val targetArtifactId: String,
    val targetOverlayId: Long?,
    val key: String,
)

private val nextSqliteOverlayNumber = AtomicLong(1L)

class SqliteTableOverlay(
    val openerArtifactId: String,
    val parentOverlayId: Long?,
    val databaseFile: File,
    val schemaObject: SqliteSchemaObject,
    val canExport: Boolean,
    val sourcePin: Closeable? = null,
    val initiallyExpanded: Boolean = false,
    val overlayId: Long = nextSqliteOverlayNumber.getAndIncrement(),
)

/** A root file may own recursive archive pages with a single table detail on top. */
class PreviewOverlayStack(
    private val createDir: (Long) -> File,
    private val deleteDirs: (List<File>) -> Unit,
) {
    var zipEntryStack by mutableStateOf<List<ZipEntryOverlay>>(emptyList())
        private set

    var sqliteTableOverlay by mutableStateOf<SqliteTableOverlay?>(null)
        private set

    var returnFocus by mutableStateOf<PreviewReturnFocus?>(null)
        private set

    val atRoot: Boolean
        get() = zipEntryStack.isEmpty() && sqliteTableOverlay == null

    fun openArchive(
        artifactId: String,
        archiveName: String,
        archive: ArtifactContent.Zip,
        entryIndex: Int,
        previewOnly: Boolean,
        initiallyExpanded: Boolean,
        parent: ZipEntryOverlay? = null,
    ): Boolean {
        if (
            archive.index.entries.isEmpty() ||
                parent !== zipEntryStack.lastOrNull() ||
                sqliteTableOverlay != null
        )
            return false
        val pin = archive.source?.let { it.pin() ?: return false }
        val id = nextZipOverlayId()
        val dir =
            try {
                createDir(id)
            } catch (_: Exception) {
                pin?.close()
                return false
            }
        returnFocus = null
        zipEntryStack =
            zipEntryStack +
                ZipEntryOverlay(
                    depth = zipEntryStack.size,
                    openerArtifactId = artifactId,
                    parentOverlayId = parent?.overlayId,
                    archiveName = archiveName,
                    archiveFile = archive.file,
                    index = archive.index,
                    initialEntryIndex = entryIndex.coerceIn(0, archive.index.entries.lastIndex),
                    previewOnly = previewOnly,
                    tempDir = dir,
                    sourcePin = pin,
                    initiallyExpanded = initiallyExpanded,
                    overlayId = id,
                )
        return true
    }

    fun openTable(
        artifactId: String,
        databaseFile: File,
        schemaObject: SqliteSchemaObject,
        canExport: Boolean,
        initiallyExpanded: Boolean,
        parent: ZipEntryOverlay? = null,
        source: PinnedDiskFile? = null,
    ): Boolean {
        if (
            schemaObject.kind == SqliteObjectKind.VirtualTable ||
                parent !== zipEntryStack.lastOrNull() ||
                sqliteTableOverlay != null
        )
            return false
        val pin = source?.let { it.pin() ?: return false }
        returnFocus = null
        sqliteTableOverlay =
            SqliteTableOverlay(
                openerArtifactId = artifactId,
                parentOverlayId = parent?.overlayId,
                databaseFile = databaseFile,
                schemaObject = schemaObject,
                canExport = canExport,
                sourcePin = pin,
                initiallyExpanded = initiallyExpanded,
            )
        return true
    }

    fun popZipOverlay(expected: ZipEntryOverlay) {
        if (zipEntryStack.lastOrNull() !== expected || sqliteTableOverlay != null) return
        val settled = expected.index.entries.getOrNull(expected.settledEntryIndex)
        zipEntryStack = zipEntryStack.dropLast(1)
        returnFocus = settled?.let {
            PreviewReturnFocus(expected.openerArtifactId, expected.parentOverlayId, it.key)
        }
        releaseArchives(listOf(expected))
    }

    fun popSqliteTableOverlay(expected: SqliteTableOverlay) {
        if (sqliteTableOverlay !== expected) return
        sqliteTableOverlay = null
        returnFocus =
            PreviewReturnFocus(
                expected.openerArtifactId,
                expected.parentOverlayId,
                expected.schemaObject.key,
            )
        expected.sourcePin?.close()
    }

    fun returnFocusFor(artifactId: String, overlayId: Long? = null): PreviewReturnFocus? =
        returnFocus?.takeIf {
            it.targetArtifactId == artifactId && it.targetOverlayId == overlayId
        }

    fun consumeReturnFocus(focus: PreviewReturnFocus) {
        if (returnFocus == focus) returnFocus = null
    }

    fun clear(onlyFor: Set<String>? = null) {
        val owner =
            zipEntryStack.firstOrNull()?.openerArtifactId
                ?: sqliteTableOverlay?.openerArtifactId
                ?: returnFocus?.targetArtifactId
        if (owner == null || (onlyFor != null && owner !in onlyFor)) return
        val table = sqliteTableOverlay
        val archives = zipEntryStack
        sqliteTableOverlay = null
        zipEntryStack = emptyList()
        returnFocus = null
        table?.sourcePin?.close()
        releaseArchives(archives.asReversed())
    }

    private fun releaseArchives(archives: List<ZipEntryOverlay>) {
        val dirs = archives.mapNotNull { it.release(deleteDirs) }
        if (dirs.isNotEmpty()) deleteDirs(dirs)
    }
}
