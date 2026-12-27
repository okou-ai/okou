package ai.okou.android.remotedevices

import android.content.ContentResolver
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.util.UUID

internal data class PhoneDocument(
    val uri: Uri,
    val name: String,
    val directory: Boolean,
    val flags: Int,
    val size: Long?,
    val modifiedAt: Long?,
)

internal data class PhoneChildren(
    val entries: List<PhoneDocument>,
    val scanned: Int,
    val truncated: Boolean,
)

internal fun isIgnoreFile(name: String) = name == ".ignore" || name == ".gitignore"

internal class AmbiguousDocument : IOException()

internal class IncompleteDirectory : IOException()

internal class FileOperationFailure(val status: Int) : IOException()

private const val LocalStorage = "com.android.externalstorage.documents"
private const val UploadPrefix = ".okou-upload-"

internal fun validFileName(name: String) =
    name.isNotBlank() &&
        name != "." &&
        name != ".." &&
        !name.startsWith(UploadPrefix) &&
        name.none { it == '/' || it == '\\' || it.isISOControl() }

/** SAF document IDs are opaque. Never append caller input to a content URI. */
internal class DocumentTree(
    private val resolver: ContentResolver,
    private val tree: Uri,
    private val signal: CancellationSignal,
    private val pinDirectory: (ContentResolver, Uri, CancellationSignal) -> PhoneDirectory?,
) {
    val rootId: String = DocumentsContract.getTreeDocumentId(tree)
    val root: Uri = DocumentsContract.buildDocumentUriUsingTree(tree, rootId)

    fun contains(document: Uri): Boolean {
        if (Build.VERSION.SDK_INT >= 29)
            return DocumentsContract.isChildDocument(resolver, root, document)
        // On API 28 DocumentsProvider enforces the same tree boundary on queries.
        val scoped =
            DocumentsContract.buildDocumentUriUsingTree(
                tree,
                DocumentsContract.getDocumentId(document),
            )
        return try {
            firstDocument(scoped)?.uri == scoped
        } catch (_: SecurityException) {
            false
        } catch (_: FileNotFoundException) {
            false
        }
    }

    private inline fun <T> query(uri: Uri, read: (Cursor) -> T): T {
        val columns =
            arrayOf(
                Document.COLUMN_DOCUMENT_ID,
                Document.COLUMN_DISPLAY_NAME,
                Document.COLUMN_MIME_TYPE,
                Document.COLUMN_FLAGS,
                Document.COLUMN_SIZE,
                Document.COLUMN_LAST_MODIFIED,
            )
        val cursor =
            resolver.query(uri, columns, null, signal) ?: throw IOException("Storage unavailable")
        return cursor.use {
            if (
                it.extras.getBoolean(DocumentsContract.EXTRA_LOADING) ||
                    it.extras.containsKey(DocumentsContract.EXTRA_ERROR)
            )
                throw IncompleteDirectory()
            read(it)
        }
    }

    private fun Cursor.documents(
        limit: Int,
        include: (String, Boolean) -> Boolean,
    ): List<PhoneDocument> = buildList {
        val sizeColumn = getColumnIndex(Document.COLUMN_SIZE)
        val modifiedColumn = getColumnIndex(Document.COLUMN_LAST_MODIFIED)
        fun optionalLong(column: Int) = if (column < 0 || isNull(column)) null else getLong(column)
        while (size < limit && moveToNext()) {
            signal.throwIfCanceled()
            val title = getString(1) ?: throw IOException("Missing document name")
            val directory = getString(2) == Document.MIME_TYPE_DIR
            if (!include(title, directory)) continue
            val id = getString(0) ?: throw IOException("Missing document ID")
            val doc = DocumentsContract.buildDocumentUriUsingTree(tree, id)
            add(
                PhoneDocument(
                    doc,
                    title,
                    directory,
                    getInt(3),
                    optionalLong(sizeColumn)?.takeIf { !directory && it >= 0 },
                    optionalLong(modifiedColumn)?.takeIf { it > 0 },
                ),
            )
        }
    }

    private fun firstDocument(uri: Uri): PhoneDocument? =
        query(uri) { it.documents(1) { _, _ -> true }.firstOrNull() }

    fun directory(): PhoneDocument {
        val doc = firstDocument(root) ?: throw FileNotFoundException()
        if (doc.uri != root || !doc.directory) throw SecurityException()
        return doc
    }

    private fun childrenUri(parent: PhoneDocument): Uri {
        require(parent.directory)
        return DocumentsContract.buildChildDocumentsUriUsingTree(
            tree,
            DocumentsContract.getDocumentId(parent.uri),
        )
    }

    fun children(
        parent: PhoneDocument,
        limit: Int,
        directoriesOnly: Boolean = false,
    ): PhoneChildren =
        query(childrenUri(parent)) { cursor ->
            var skippedFiles = false
            val rows =
                cursor.documents(limit + 1) { name, directory ->
                    if (directoriesOnly && !directory) skippedFiles = true
                    !directoriesOnly || directory && validFileName(name)
                }
            // A path component must identify one sibling, regardless of document type.
            val counts = rows.groupingBy { it.name }.eachCountTo(mutableMapOf())
            if (skippedFiles && counts.isNotEmpty()) {
                // Files do not consume the listing budget. Revisit the same cursor instead
                // of keeping every file name in memory or querying once per directory.
                while (cursor.moveToPrevious()) {
                    signal.throwIfCanceled()
                    if (cursor.getString(2) != Document.MIME_TYPE_DIR)
                        counts.remove(cursor.getString(1))
                }
            }
            val entries = rows.take(limit).filter { counts[it.name] == 1 }
            PhoneChildren(entries, minOf(limit, rows.size), rows.size > entries.size)
        }

    // A partial cursor cannot establish that a display name is unique. Never
    // expose an entry that could resolve to a different sibling on the next call.
    fun entries(parent: PhoneDocument, limit: Int): PhoneChildren =
        query(childrenUri(parent)) { cursor ->
            val rows = cursor.documents(limit + 1) { _, _ -> true }
            if (rows.size > limit) throw IncompleteDirectory()
            val visible = rows.filterNot { it.name.startsWith(UploadPrefix) }
            val counts = visible.groupingBy { it.name }.eachCount()
            val entries = visible.filter {
                validFileName(it.name) &&
                    counts[it.name] == 1 &&
                    it.uri != root &&
                    it.uri != parent.uri
            }
            PhoneChildren(entries, rows.size, entries.size != visible.size)
        }

    private fun child(
        parent: PhoneDocument,
        name: String,
        rules: ((PhoneDocument?) -> Unit)? = null,
    ): PhoneDocument? {
        // Resolve the exact child and collect ancestor rules from the same cursor.
        // Keep at most two rows per name so ambiguous siblings cannot supply rules.
        val rows =
            query(childrenUri(parent)) { cursor ->
                if (rules == null) cursor.documents(2) { title, _ -> title == name }
                else {
                    val counts = mutableMapOf<String, Int>()
                    cursor.documents(6) { title, _ ->
                        if (title != name && !isIgnoreFile(title)) return@documents false
                        val count = counts.getOrDefault(title, 0)
                        counts[title] = count + 1
                        count < 2
                    }
                }
            }
        val matches = rows.filter { it.name == name }
        if (matches.size > 1) throw AmbiguousDocument()
        val child = matches.firstOrNull() ?: return null
        if (child.uri == root || !contains(child.uri)) throw SecurityException()
        if (rules != null) {
            for ((title, siblings) in rows.groupBy { it.name }) {
                if (!isIgnoreFile(title)) continue
                // With two rows the name is ambiguous, even if a file would appear later.
                val rule = siblings.singleOrNull()
                if (rule?.directory != true) rules(rule)
            }
        }
        return child
    }

    // A null rule means its name was ambiguous. The requested child can still be unique.
    fun resolve(
        parts: List<String>,
        rules: ((PhoneDocument?, Int) -> Unit)? = null,
    ): PhoneDocument =
        parts.foldIndexed(directory()) { index, parent, part ->
            val collect = rules?.let { read ->
                { file: PhoneDocument? -> read(file, parts.size - index) }
            }
            child(parent, part, collect) ?: throw FileNotFoundException()
        }

    fun open(file: PhoneDocument): ParcelFileDescriptor {
        require(!file.directory)
        return resolver.openFileDescriptor(file.uri, "r", signal)
            ?: throw IOException("Cannot open document")
    }

    fun mode(systemWrite: Boolean, rootDocument: PhoneDocument): FolderMode {
        if (!systemWrite || rootDocument.flags and Document.FLAG_DIR_SUPPORTS_CREATE == 0)
            return FolderMode.ReadOnly
        return if (localDirectory(rootDocument)?.use { true } == true) FolderMode.Writable
        else FolderMode.NoAtomicWrite
    }

    private fun localDirectory(parent: PhoneDocument): PhoneDirectory? {
        if (
            tree.authority != LocalStorage ||
                !parent.directory ||
                parent.flags and Document.FLAG_DIR_SUPPORTS_CREATE == 0
        )
            return null
        return pinDirectory(resolver, parent.uri, signal)
    }

    private fun checkDestination(parent: PhoneDocument, target: File, overwrite: Boolean) {
        val existing = child(parent, target.name)
        val occupied = Files.exists(target.toPath(), LinkOption.NOFOLLOW_LINKS)
        if (!overwrite && (existing != null || occupied)) throw FileOperationFailure(409)
        if (occupied != (existing != null)) throw SecurityException()
        require(existing?.directory != true)
        if (
            existing != null &&
                (existing.flags and Document.FLAG_SUPPORTS_WRITE == 0 ||
                    !OsConstants.S_ISREG(Os.lstat(target.path).st_mode))
        )
            throw SecurityException()
    }

    fun upload(parent: PhoneDocument, name: String, overwrite: Boolean): PhoneUpload {
        require(parent.directory)
        if (!validFileName(name)) throw SecurityException()
        val directory = localDirectory(parent) ?: throw SecurityException()
        try {
            val target = File(directory.path, name)
            checkDestination(parent, target, overwrite)
            return PhoneUpload(directory, AtomicPhoneWrite(target), overwrite)
        } catch (e: Exception) {
            directory.close()
            throw e
        }
    }

    private inline fun withParent(
        parts: List<String>,
        action: (PhoneDocument, PhoneDirectory, () -> Unit) -> Unit,
    ) {
        if (parts.isEmpty()) throw SecurityException()
        val parentPath = parts.dropLast(1)
        val parent = resolve(parentPath)
        require(parent.directory)
        val directory = localDirectory(parent) ?: throw SecurityException()
        directory.use {
            action(parent, directory) { verifyDirectory(resolve(parentPath), directory) }
        }
    }

    fun change(
        op: String,
        parts: List<String>,
        destination: List<String>?,
        commit: (() -> Unit) -> Unit,
    ) {
        withParent(parts) { parent, from, verifySource ->
            val source = File(from.path, parts.last())
            if (op == "mkdir") {
                checkDestination(parent, source, false)
                verifySource()
                commit { Files.createDirectory(source.toPath()) }
                return
            }
            val entry = child(parent, source.name) ?: throw FileNotFoundException()
            val mode = Os.lstat(source.path).st_mode
            if (
                entry.directory && !OsConstants.S_ISDIR(mode) ||
                    !entry.directory && !OsConstants.S_ISREG(mode)
            )
                throw SecurityException()
            if (op == "remove") {
                if (entry.flags and Document.FLAG_SUPPORTS_DELETE == 0) throw SecurityException()
                // DocumentsContract.deleteDocument can recursively delete a tree.
                verifySource()
                commit { Files.delete(source.toPath()) }
                return
            }
            require(op == "rename" && destination != null)
            withParent(destination) { other, to, verifyTarget ->
                val target = File(to.path, destination.last())
                if (
                    source.name != target.name &&
                        entry.flags and Document.FLAG_SUPPORTS_RENAME == 0 ||
                        parent.uri != other.uri && entry.flags and Document.FLAG_SUPPORTS_MOVE == 0
                )
                    throw SecurityException()
                checkDestination(other, target, false)
                // Resolving either path may block while the other parent moves.
                verifyTarget()
                verifySource()
                commit { to.move(source, target, false) }
            }
        }
    }

    fun verifyParent(parent: PhoneDocument, upload: PhoneUpload) {
        checkDestination(parent, upload.write.target, upload.overwrite)
        verifyDirectory(parent, upload.directory)
    }

    private fun verifyDirectory(parent: PhoneDocument, pinned: PhoneDirectory) {
        val current = localDirectory(parent) ?: throw SecurityException()
        current.use {
            if (it.identity != pinned.identity) throw SecurityException()
        }
    }
}

// SAF renameDocument can silently choose a different name. Keep the local directory
// pinned from the first check through publication, even if its parent is renamed.
internal class PhoneDirectory(
    val path: File,
    val identity: Pair<Long, Long>,
    handle: AutoCloseable,
    val move: (File, File, Boolean) -> Unit,
) : AutoCloseable by handle

internal fun pinPhoneDirectory(
    resolver: ContentResolver,
    uri: Uri,
    signal: CancellationSignal,
): PhoneDirectory? {
    val descriptor =
        try {
            resolver.openFileDescriptor(uri, "r", signal)
        } catch (_: FileNotFoundException) {
            null
        } catch (_: SecurityException) {
            null
        } catch (_: UnsupportedOperationException) {
            null
        } ?: return null
    try {
        val stat = Os.fstat(descriptor.fileDescriptor)
        val path = "/proc/self/fd/${descriptor.fd}"
        if (
            OsConstants.S_ISDIR(stat.st_mode) &&
                Os.access(path, OsConstants.W_OK or OsConstants.X_OK)
        )
            return PhoneDirectory(
                File(path),
                stat.st_dev to stat.st_ino,
                descriptor,
                ::movePhoneFile,
            )
    } catch (_: ErrnoException) {
        // This provider cannot supply a writable local directory.
    }
    descriptor.close()
    return null
}

private fun movePhoneFile(source: File, destination: File, overwrite: Boolean) {
    val status =
        NodeTransport.moveFile(
            source.path.encodeToByteArray(),
            destination.path.encodeToByteArray(),
            overwrite,
        )
    if (status != 204) throw FileOperationFailure(status)
}

internal class PhoneUpload(
    val directory: PhoneDirectory,
    val write: AtomicPhoneWrite,
    val overwrite: Boolean,
) : AutoCloseable {
    fun commit() {
        write.commit { source, target -> directory.move(source, target, overwrite) }
    }

    override fun close() {
        directory.use { write.close() }
    }
}

/** Neither a cancelled body nor an unsupported atomic move can truncate the destination. */
internal class AtomicPhoneWrite(val target: File) : AutoCloseable {
    private val temp = File(target.parentFile, UploadPrefix + UUID.randomUUID()).toPath()
    private val output =
        FileChannel.open(temp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
    private var committed = false

    fun append(bytes: ByteArray) {
        val buffer = ByteBuffer.wrap(bytes)
        while (buffer.hasRemaining()) output.write(buffer)
    }

    fun finish() {
        output.force(true)
        output.close()
    }

    fun commit(publish: (File, File) -> Unit) {
        publish(temp.toFile(), target)
        committed = true
    }

    override fun close() {
        try {
            output.close()
        } finally {
            if (!committed) Files.deleteIfExists(temp)
        }
    }
}
