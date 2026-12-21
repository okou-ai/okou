package ai.okou.android.artifacts

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.Closeable
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val nextOverlayId = AtomicLong(1L)
private val nextExtractionId = AtomicLong(1L)

/** Reopening the same entry starts a new selection, even if its directory is identical. */
class ZipEntrySelection
internal constructor(
    val index: Int,
    val prepared: ZipEntryPrepared,
    internal val directory: File? = null,
)

class ZipEntryOverlay
internal constructor(
    val openerArtifactId: String,
    val archiveName: String,
    val archiveFile: File,
    val index: ZipArchiveIndex,
    val initialEntryIndex: Int,
    val previewOnly: Boolean,
    internal val sourcePin: Closeable?,
    val initiallyExpanded: Boolean,
) {
    val overlayId = nextOverlayId.getAndIncrement()
    val findStore = PreviewFindStore()
    var selection by
        mutableStateOf(
            ZipEntrySelection(
                initialEntryIndex,
                index.entries[initialEntryIndex].previewPlaceholder,
            ),
        )
        internal set

    val selectedEntry: ZipArchiveEntry
        get() = index.entries[selection.index]
}

data class PreviewReturnFocus(
    val targetArtifactId: String,
    val targetOverlayId: Long?,
    val key: String,
)

class SqliteTableOverlay(
    val openerArtifactId: String,
    val databaseFile: File,
    val schemaObject: SqliteSchemaObject,
    val canExport: Boolean,
    val sourcePin: Closeable? = null,
    val initiallyExpanded: Boolean = false,
) {
    val overlayId = nextOverlayId.getAndIncrement()
}

/** A root file may own recursive archive pages with a single table detail on top. */
class PreviewOverlayStack(
    private val createDir: (Long) -> File,
    private val deleteDirs: (List<File>) -> Unit,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    var zipEntryStack by mutableStateOf<List<ZipEntryOverlay>>(emptyList())
        private set

    var sqliteTableOverlay by mutableStateOf<SqliteTableOverlay?>(null)
        private set

    var returnFocus by mutableStateOf<PreviewReturnFocus?>(null)
        private set

    val atRoot: Boolean
        get() = zipEntryStack.isEmpty() && sqliteTableOverlay == null

    val topArchive: ZipEntryOverlay?
        get() = if (sqliteTableOverlay == null) zipEntryStack.lastOrNull() else null

    suspend fun prepareEntry(
        overlay: ZipEntryOverlay,
        index: Int,
        parseMarkdown: (String) -> ArtifactMarkdownContent? = { null },
    ) {
        if (topArchive !== overlay) return
        val previous = overlay.selection
        if (previous.index == index && previous.prepared != ZipEntryPrepared.Loading) return

        val entry = overlay.index.entries[index]
        val selection = ZipEntrySelection(index, entry.previewPlaceholder)
        overlay.selection = selection
        returnFocus = null
        previous.directory?.let { deleteDirs(listOf(it)) }
        if (selection.prepared != ZipEntryPrepared.Loading) return

        // Until publication this read alone owns the directory, including during cancellation.
        val directory =
            if (entry.kind == ZipEntryKind.Document) null
            else createDir(nextExtractionId.getAndIncrement())
        try {
            val result =
                withContext(ioDispatcher) { overlay.loadEntry(entry, directory, parseMarkdown) }
            if (topArchive === overlay && overlay.selection === selection) {
                overlay.selection =
                    ZipEntrySelection(
                        index,
                        result,
                        directory.takeIf { result.extractedFile != null },
                    )
            }
        } finally {
            if (directory != null && overlay.selection.directory != directory)
                deleteDirs(listOf(directory))
        }
    }

    fun openArchive(
        artifactId: String,
        archiveName: String,
        archive: ArtifactContent.Zip,
        entryIndex: Int,
        previewOnly: Boolean,
        initiallyExpanded: Boolean,
    ): Boolean =
        atRoot &&
            pushArchive(
                artifactId,
                archiveName,
                archive,
                entryIndex,
                previewOnly,
                initiallyExpanded,
            )

    fun openNestedArchive(from: ZipEntrySelection, entryIndex: Int, expanded: Boolean): Boolean {
        val parent = topArchive?.takeIf { it.selection === from } ?: return false
        val archive = from.prepared.inspection as? ArtifactContent.Zip ?: return false
        return pushArchive(
            parent.openerArtifactId,
            parent.selectedEntry.filename,
            archive,
            entryIndex,
            parent.previewOnly,
            expanded,
        )
    }

    private fun pushArchive(
        artifactId: String,
        archiveName: String,
        archive: ArtifactContent.Zip,
        entryIndex: Int,
        previewOnly: Boolean,
        initiallyExpanded: Boolean,
    ): Boolean {
        if (entryIndex !in archive.index.entries.indices) return false
        val pin = archive.source?.let { it.pin() ?: return false }
        returnFocus = null
        zipEntryStack =
            zipEntryStack +
                ZipEntryOverlay(
                    openerArtifactId = artifactId,
                    archiveName = archiveName,
                    archiveFile = archive.file,
                    index = archive.index,
                    initialEntryIndex = entryIndex,
                    previewOnly = previewOnly,
                    initiallyExpanded = initiallyExpanded,
                    sourcePin = pin,
                )
        return true
    }

    fun openTable(
        artifactId: String,
        database: ArtifactContent.Sqlite,
        objectKey: String,
        canExport: Boolean,
        initiallyExpanded: Boolean,
    ): Boolean = atRoot && pushTable(artifactId, database, objectKey, canExport, initiallyExpanded)

    fun openNestedTable(
        from: ZipEntrySelection,
        objectKey: String,
        canExport: Boolean,
        expanded: Boolean,
    ): Boolean {
        val parent = topArchive?.takeIf { it.selection === from } ?: return false
        val database = from.prepared.inspection as? ArtifactContent.Sqlite ?: return false
        return pushTable(
            parent.openerArtifactId,
            database,
            objectKey,
            canExport && !parent.previewOnly,
            expanded,
        )
    }

    private fun pushTable(
        artifactId: String,
        database: ArtifactContent.Sqlite,
        objectKey: String,
        canExport: Boolean,
        initiallyExpanded: Boolean,
    ): Boolean {
        // A refresh can replace the database before the rendered row handles the tap.
        val schemaObject =
            database.index.objects.firstOrNull { it.key == objectKey } ?: return false
        if (schemaObject.kind == SqliteObjectKind.VirtualTable) return false
        val pin = database.source?.let { it.pin() ?: return false }
        returnFocus = null
        sqliteTableOverlay =
            SqliteTableOverlay(
                openerArtifactId = artifactId,
                databaseFile = database.file,
                schemaObject = schemaObject,
                canExport = canExport,
                sourcePin = pin,
                initiallyExpanded = initiallyExpanded,
            )
        return true
    }

    fun popZipOverlay(expected: ZipEntryOverlay) {
        if (topArchive !== expected) return
        zipEntryStack = zipEntryStack.dropLast(1)
        returnFocus =
            PreviewReturnFocus(
                expected.openerArtifactId,
                topArchive?.overlayId,
                expected.selectedEntry.key,
            )
        releaseArchives(listOf(expected))
    }

    fun popSqliteTableOverlay(expected: SqliteTableOverlay) {
        if (sqliteTableOverlay !== expected) return
        sqliteTableOverlay = null
        returnFocus =
            PreviewReturnFocus(
                expected.openerArtifactId,
                topArchive?.overlayId,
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
        val dirs = archives.mapNotNull {
            it.sourcePin?.close()
            it.selection.directory
        }
        if (dirs.isNotEmpty()) deleteDirs(dirs)
    }
}
