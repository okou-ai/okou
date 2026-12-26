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
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.UUID

internal data class PhoneDocument(
    val uri: Uri,
    val name: String,
    val directory: Boolean,
    val flags: Int,
)

internal data class PhoneChildren(
    val entries: List<PhoneDocument>,
    val scanned: Int,
    val truncated: Boolean,
)

internal fun isIgnoreFile(name: String) = name == ".ignore" || name == ".gitignore"

internal class AmbiguousDocument : IOException()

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
    private val signal: CancellationSignal = CancellationSignal(),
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
            )
        val cursor =
            resolver.query(uri, columns, null, signal) ?: throw IOException("Storage unavailable")
        return cursor.use {
            if (
                it.extras.getBoolean(DocumentsContract.EXTRA_LOADING) ||
                    it.extras.containsKey(DocumentsContract.EXTRA_ERROR)
            )
                throw IOException("Directory incomplete")
            read(it)
        }
    }

    private fun Cursor.documents(
        limit: Int,
        include: (String, Boolean) -> Boolean,
    ): List<PhoneDocument> = buildList {
        while (size < limit && moveToNext()) {
            signal.throwIfCanceled()
            val title = getString(1) ?: throw IOException("Missing document name")
            val directory = getString(2) == Document.MIME_TYPE_DIR
            if (!include(title, directory)) continue
            val id = getString(0) ?: throw IOException("Missing document ID")
            val doc = DocumentsContract.buildDocumentUriUsingTree(tree, id)
            add(PhoneDocument(doc, title, directory, getInt(3)))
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
        if (!parent.directory) throw FileNotFoundException()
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
                    !directoriesOnly || directory && validFileName(name) && !name.startsWith('.')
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
        if (file.directory) throw FileNotFoundException()
        return resolver.openFileDescriptor(file.uri, "r", signal)
            ?: throw IOException("Cannot open document")
    }

    fun mode(systemWrite: Boolean, rootDocument: PhoneDocument): FolderMode {
        if (!systemWrite || rootDocument.flags and Document.FLAG_DIR_SUPPORTS_CREATE == 0)
            return FolderMode.ReadOnly
        return if (localDirectory(rootDocument)?.use { true } == true) FolderMode.Writable
        else FolderMode.NoAtomicWrite
    }

    // SAF renameDocument can silently choose a different name. Only trust an actual
    // directory descriptor from system local storage, with independent OS write access.
    // Keep it pinned for the entire upload. No document ID to filesystem path conversion.
    private fun localDirectory(parent: PhoneDocument): ParcelFileDescriptor? {
        if (
            tree.authority != LocalStorage ||
                !parent.directory ||
                parent.flags and Document.FLAG_DIR_SUPPORTS_CREATE == 0
        )
            return null
        val descriptor =
            try {
                resolver.openFileDescriptor(parent.uri, "r", signal)
            } catch (_: FileNotFoundException) {
                null
            } catch (_: SecurityException) {
                null
            } catch (_: UnsupportedOperationException) {
                null
            } ?: return null
        val usable =
            try {
                OsConstants.S_ISDIR(Os.fstat(descriptor.fileDescriptor).st_mode) &&
                    Os.access(descriptor.directoryPath(), OsConstants.W_OK or OsConstants.X_OK)
            } catch (_: ErrnoException) {
                false
            }
        if (usable) return descriptor
        descriptor.close()
        return null
    }

    private fun checkDestination(parent: PhoneDocument, target: File) {
        val existing = child(parent, target.name)
        if (target.exists() != (existing != null)) throw SecurityException()
        if (
            existing != null &&
                (existing.directory ||
                    existing.flags and Document.FLAG_SUPPORTS_WRITE == 0 ||
                    !OsConstants.S_ISREG(Os.lstat(target.path).st_mode))
        )
            throw SecurityException()
    }

    fun upload(parent: PhoneDocument, name: String): PhoneUpload {
        if (!validFileName(name)) throw SecurityException()
        val descriptor = localDirectory(parent) ?: throw SecurityException()
        try {
            val target = File(descriptor.directoryPath(), name)
            checkDestination(parent, target)
            return PhoneUpload(descriptor, AtomicPhoneWrite(target))
        } catch (e: Exception) {
            descriptor.close()
            throw e
        }
    }

    fun verifyParent(parent: PhoneDocument, upload: PhoneUpload) {
        val current = localDirectory(parent) ?: throw SecurityException()
        current.use {
            val a = Os.fstat(upload.directory.fileDescriptor)
            val b = Os.fstat(it.fileDescriptor)
            if (a.st_dev != b.st_dev || a.st_ino != b.st_ino) throw SecurityException()
            checkDestination(parent, upload.write.target)
        }
    }
}

private fun ParcelFileDescriptor.directoryPath() = "/proc/self/fd/$fd"

internal class PhoneUpload(
    val directory: ParcelFileDescriptor,
    val write: AtomicPhoneWrite,
) : AutoCloseable {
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

    fun commit() {
        Files.move(
            temp,
            target.toPath(),
            StandardCopyOption.ATOMIC_MOVE,
            StandardCopyOption.REPLACE_EXISTING,
        )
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
