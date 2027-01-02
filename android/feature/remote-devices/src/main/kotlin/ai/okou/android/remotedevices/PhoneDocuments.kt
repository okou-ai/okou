package ai.okou.android.remotedevices

import ai.okou.android.api.scopeHash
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
import android.system.StructStat
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.SyncFailedException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.ClosedChannelException
import java.nio.channels.FileChannel
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.Locale
import okio.utf8Size

// Match the native receiver's charge per retained name. A child inherits the
// space left by its ancestors and releases its own names when the walk leaves it.
internal class TransferNameBudget(private var remaining: Long = 32L * 1024 * 1024) {
    fun child() = TransferNameBudget(remaining)

    fun retain(name: String) {
        remaining -= name.utf8Size() + 48
        require(remaining >= 0) { "Too many names in open directories" }
    }
}

internal data class PhoneDocument(
    val uri: Uri,
    val name: String,
    val directory: Boolean,
    val flags: Int,
    val size: Long?,
    val modifiedAt: Long?,
) {
    val supportsWrite: Boolean
        get() = flags and Document.FLAG_SUPPORTS_WRITE != 0
}

internal data class PhoneChildren(
    val entries: List<PhoneDocument>,
    val scanned: Int,
    val truncated: Boolean,
)

internal fun isIgnoreFile(name: String) = name == ".ignore" || name == ".gitignore"

internal class AmbiguousDocument : IOException()

internal class IncompleteDirectory : IOException()

internal class FileOperationFailure(val status: Int, val reason: String? = null) : IOException()

private fun PhoneDocument.requireDirectory() {
    if (!directory) throw FileOperationFailure(400, "not_directory")
}

internal fun validFileName(name: String) =
    name.isNotBlank() &&
        name != "." &&
        name != ".." &&
        name.none { it == '/' || it == '\\' || it.isISOControl() }

private fun fileMimeType(name: String): String {
    val dot = name.lastIndexOf('.')
    if (dot <= 0 || dot == name.lastIndex) return "application/octet-stream"
    val ext = name.substring(dot + 1).lowercase(Locale.ROOT)
    return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
}

/**
 * Opaque Android SAF file version token (SHA-256 over 5 little-endian 64-bit stat fields: dev, ino,
 * size, mtime sec/nsec). Omits st_ctim because Android MediaProvider updates inode quota and xattr
 * metadata asynchronously on reads after a write.
 */
internal fun fileVersionToken(stat: StructStat): String? {
    if (!OsConstants.S_ISREG(stat.st_mode)) return null
    val bytes =
        ByteBuffer.allocate(40)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putLong(stat.st_dev)
            .putLong(stat.st_ino)
            .putLong(stat.st_size)
            .putLong(stat.st_mtim.tv_sec)
            .putLong(stat.st_mtim.tv_nsec)
            .array()
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    val hex = StringBuilder(digest.size * 2)
    for (byte in digest) {
        val value = byte.toInt() and 0xff
        hex.append("0123456789abcdef"[value ushr 4])
        hex.append("0123456789abcdef"[value and 0x0f])
    }
    return hex.toString()
}

internal fun statDescriptor(descriptor: ParcelFileDescriptor): StructStat? =
    try {
        Os.fstat(descriptor.fileDescriptor)
    } catch (_: ErrnoException) {
        null
    }

internal fun readFileVersion(descriptor: ParcelFileDescriptor): String? =
    statDescriptor(descriptor)?.let(::fileVersionToken)

internal fun syncChannel(channel: FileChannel) {
    try {
        channel.force(true)
    } catch (error: SyncFailedException) {
        val errno = (error.cause as? ErrnoException)?.errno
        if (errno == OsConstants.ENOSPC || errno == OsConstants.EDQUOT || errno == OsConstants.EIO)
            throw error
    } catch (error: IOException) {
        val errno =
            generateSequence<Throwable>(error) { it.cause }
                .filterIsInstance<ErrnoException>()
                .firstOrNull()
                ?.errno
        if (
            errno != OsConstants.EINVAL &&
                errno != OsConstants.EROFS &&
                errno != OsConstants.EOPNOTSUPP
        )
            throw error
    }
}

internal fun writeBytesToChannel(
    channel: FileChannel,
    data: ByteArray,
    offset: Int,
    count: Int,
    checkActive: () -> Unit,
) {
    var written = 0
    while (written < count) {
        checkActive()
        val step = minOf(64 * 1024, count - written)
        val buffer = ByteBuffer.wrap(data, offset + written, step)
        while (buffer.hasRemaining()) {
            checkActive()
            channel.write(buffer)
        }
        written += step
    }
    syncChannel(channel)
}

internal fun truncateDescriptor(descriptor: ParcelFileDescriptor) {
    Os.ftruncate(descriptor.fileDescriptor, 0L)
    Os.lseek(descriptor.fileDescriptor, 0L, OsConstants.SEEK_SET)
}

/** Private cache staging ensures cancelled or revoked uploads never truncate the target. */
internal class StagedFile(cacheDir: File) : AutoCloseable {
    private val channel =
        Files.createTempFile(cacheDir.toPath(), "okou-stage-", null).let { path ->
            try {
                FileChannel.open(path, StandardOpenOption.READ, StandardOpenOption.WRITE)
            } finally {
                Files.deleteIfExists(path)
            }
        }

    fun append(bytes: ByteArray, offset: Int = 0, count: Int = bytes.size) {
        val buffer = ByteBuffer.wrap(bytes, offset, count)
        while (buffer.hasRemaining()) channel.write(buffer)
    }

    fun copyTo(out: FileChannel, checkActive: () -> Unit) {
        try {
            channel.position(0L)
            val buffer = ByteBuffer.allocate(64 * 1024)
            while (true) {
                checkActive()
                buffer.clear()
                val count = channel.read(buffer)
                if (count < 0) break
                buffer.flip()
                while (buffer.hasRemaining()) {
                    checkActive()
                    out.write(buffer)
                }
            }
            syncChannel(out)
        } catch (error: ClosedChannelException) {
            checkActive()
            throw error
        }
    }

    override fun close() {
        channel.close()
    }
}

private val DocumentColumns =
    arrayOf(
        Document.COLUMN_DOCUMENT_ID,
        Document.COLUMN_DISPLAY_NAME,
        Document.COLUMN_MIME_TYPE,
        Document.COLUMN_FLAGS,
        Document.COLUMN_SIZE,
        Document.COLUMN_LAST_MODIFIED,
    )

/** SAF document IDs are opaque. Never append caller input to a content URI. */
internal class DocumentTree(
    private val resolver: ContentResolver,
    private val tree: Uri,
    private val signal: CancellationSignal,
) {
    val rootId: String = DocumentsContract.getTreeDocumentId(tree)
    val root: Uri = DocumentsContract.buildDocumentUriUsingTree(tree, rootId)

    fun contains(document: Uri): Boolean {
        // isChildDocument has no cancellation parameter. Skip further IPC after cancellation.
        signal.throwIfCanceled()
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

    private fun openCursor(uri: Uri): Cursor {
        return resolver.query(uri, DocumentColumns, null, signal)
            ?: throw IOException("Storage unavailable")
    }

    private fun Cursor.requireComplete() {
        if (
            extras.getBoolean(DocumentsContract.EXTRA_LOADING) ||
                extras.containsKey(DocumentsContract.EXTRA_ERROR)
        )
            throw IncompleteDirectory()
    }

    private inline fun <T> query(uri: Uri, read: (Cursor) -> T): T =
        openCursor(uri).use {
            it.requireComplete()
            read(it)
        }

    private fun Cursor.nextDocument(): Boolean {
        if (moveToNext()) return true
        // A failed cursor window fetch also returns false, but leaves rows unread.
        if (!isAfterLast) throw IncompleteDirectory()
        requireComplete()
        return false
    }

    private fun Cursor.documents(
        limit: Int,
        include: (String, Boolean) -> Boolean,
    ): List<PhoneDocument> = buildList {
        val sizeColumn = getColumnIndex(Document.COLUMN_SIZE)
        val modifiedColumn = getColumnIndex(Document.COLUMN_LAST_MODIFIED)
        fun optionalLong(column: Int) = if (column < 0 || isNull(column)) null else getLong(column)
        while (size < limit && nextDocument()) {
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
                    optionalLong(modifiedColumn),
                ),
            )
        }
    }

    internal fun firstDocument(uri: Uri): PhoneDocument? =
        query(uri) { it.documents(1) { _, _ -> true }.firstOrNull() }

    internal fun existingDocument(uri: Uri): PhoneDocument? =
        try {
            resolver.query(uri, DocumentColumns, null, signal)?.use {
                it.requireComplete()
                it.documents(1) { _, _ -> true }.firstOrNull()
            }
        } catch (_: FileNotFoundException) {
            null
        }

    fun directory(): PhoneDocument {
        val doc = firstDocument(root) ?: throw FileNotFoundException()
        if (doc.uri != root || !doc.directory) throw SecurityException()
        return doc
    }

    private fun childrenUri(parent: PhoneDocument): Uri {
        parent.requireDirectory()
        return DocumentsContract.buildChildDocumentsUriUsingTree(
            tree,
            DocumentsContract.getDocumentId(parent.uri),
        )
    }

    // A transfer resolves names from one complete listing. A partial page cannot establish
    // uniqueness. Scope every returned URI to this grant, just as for individual lookups.
    fun transferChildren(
        parent: PhoneDocument,
        names: Set<String>? = null,
        budget: TransferNameBudget? = null,
    ): Map<String, PhoneDocument> =
        query(childrenUri(parent)) { cursor ->
            val limit = 65536
            if (names == null && cursor.count > limit) throw IncompleteDirectory()
            val results = linkedMapOf<String, PhoneDocument>()
            val rows =
                cursor.documents(limit + 1) { name, _ ->
                    if (names != null && name !in names) return@documents false
                    budget?.retain(name)
                    true
                }
            for (child in rows) {
                if (child.uri == root || child.uri == parent.uri) throw SecurityException()
                if (results.put(child.name, child) != null) throw AmbiguousDocument()
            }
            if (results.size > limit) throw IncompleteDirectory()
            results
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
                // A failed move can also reset the position to before the first row.
                while (cursor.position > 0) {
                    signal.throwIfCanceled()
                    if (!cursor.moveToPrevious()) throw IncompleteDirectory()
                    if (cursor.getString(2) != Document.MIME_TYPE_DIR)
                        counts.remove(cursor.getString(1))
                }
            }
            val entries = rows.take(limit).filter { counts[it.name] == 1 }
            PhoneChildren(entries, minOf(limit, rows.size), rows.size > entries.size)
        }

    fun entries(
        path: String,
        relative: List<String>,
        readOnly: Boolean,
        snapshot: Boolean,
    ): PhoneEntryBatches {
        val parent = resolve(relative)
        val children = childrenUri(parent)
        val directory = scopeHash(listOf(parent.uri.toString(), readOnly.toString()))
        if (snapshot) {
            return PhoneEntryBatches(null) {
                fileListing(emptyList(), false, directory = directory)
            }
        }
        val cursor = openCursor(children)
        return PhoneEntryBatches(cursor) {
            cursor.requireComplete()
            if (relative.size + 1 >= MaxPhonePathDepth) {
                fileListing(emptyList(), cursor.nextDocument())
            } else {
                val rows = cursor.documents(256) { _, _ -> true }
                val entries = rows.mapNotNull {
                    if (it.uri == root || it.uri == parent.uri) throw IncompleteDirectory()
                    if (validFileName(it.name)) fileMetadata("$path/${it.name}", readOnly, it)
                    else null
                }
                fileListing(
                    entries,
                    entries.size != rows.size,
                    rows.size == 256,
                    directory = directory,
                )
            }
        }
    }

    internal fun child(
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
        if (file.directory) throw FileOperationFailure(400, "is_directory")
        return resolver.openFileDescriptor(file.uri, "r", signal)
            ?: throw IOException("Cannot open document")
    }

    internal fun openWrite(uri: Uri, mode: String): ParcelFileDescriptor {
        signal.throwIfCanceled()
        return try {
            resolver.openFileDescriptor(uri, mode, signal)
                ?: throw IOException("Cannot open document")
        } catch (error: IllegalArgumentException) {
            if (mode == "rw") throw FileOperationFailure(501)
            throw error
        } catch (error: UnsupportedOperationException) {
            if (mode == "rw") throw FileOperationFailure(501)
            throw error
        }
    }

    fun access(systemWrite: Boolean, rootDocument: PhoneDocument): FolderMode =
        if (systemWrite && rootDocument.flags and Document.FLAG_DIR_SUPPORTS_CREATE != 0)
            FolderMode.Writable
        else FolderMode.ReadOnly

    private fun deleteQuietly(uri: Uri): Boolean =
        try {
            DocumentsContract.deleteDocument(resolver, uri)
        } catch (_: Exception) {
            // Best-effort cleanup of a stray provider-renamed document.
            false
        }

    internal fun createAndOpenWrite(
        parent: PhoneDocument,
        name: String,
        markChanged: () -> Unit,
    ): ParcelFileDescriptor {
        val created = createDocument(parent, name, directory = false)
        return try {
            val descriptor = openWrite(created.uri, "wt")
            markChanged()
            descriptor
        } catch (error: Throwable) {
            if (!deleteQuietly(created.uri)) markChanged()
            throw error
        }
    }

    private fun deleteRequired(uri: Uri) {
        signal.throwIfCanceled()
        if (!DocumentsContract.deleteDocument(resolver, uri))
            throw IOException("Unable to delete document")
    }

    /** Create an exact-named document, guarding against SAF "(1)" collisions and MIME suffixes. */
    internal fun createDocument(
        parent: PhoneDocument,
        name: String,
        directory: Boolean,
    ): PhoneDocument {
        parent.requireDirectory()
        if (!validFileName(name)) throw SecurityException()
        if (parent.flags and Document.FLAG_DIR_SUPPORTS_CREATE == 0) throw SecurityException()
        signal.throwIfCanceled()
        val mime = if (directory) Document.MIME_TYPE_DIR else fileMimeType(name)
        val createdUri =
            DocumentsContract.createDocument(resolver, parent.uri, mime, name)
                ?: throw IOException("Unable to create document")
        val created =
            try {
                firstDocument(createdUri)
            } catch (error: Exception) {
                deleteQuietly(createdUri)
                throw error
            }
                ?: run {
                    deleteQuietly(createdUri)
                    throw IOException("Created document is unavailable")
                }
        if (created.directory != directory || created.uri == root) {
            if (created.uri != root) deleteQuietly(created.uri)
            throw IOException("Created document has unexpected type")
        }
        if (created.name == name) return created
        // Provider either auto-renamed on a concurrent collision ("foo (1)") or appended
        // a MIME-derived extension ("Makefile.txt" / "note.txt.bin").
        if (child(parent, name) != null) {
            deleteQuietly(created.uri)
            throw FileAlreadyExistsException(name)
        }
        if (!directory && created.flags and Document.FLAG_SUPPORTS_RENAME != 0) {
            val renamedUri =
                try {
                    DocumentsContract.renameDocument(resolver, created.uri, name)
                } catch (_: Exception) {
                    null
                }
            if (renamedUri != null) {
                val renamed =
                    try {
                        firstDocument(renamedUri)
                    } catch (error: Exception) {
                        deleteQuietly(renamedUri)
                        throw error
                    }
                if (
                    renamed != null &&
                        renamed.name == name &&
                        !renamed.directory &&
                        renamed.uri != root
                )
                    return renamed
                val stray = renamed?.uri ?: renamedUri
                if (stray != root) deleteQuietly(stray)
                if (child(parent, name) != null) throw FileAlreadyExistsException(name)
                throw FileOperationFailure(501)
            }
        }
        deleteQuietly(created.uri)
        throw FileOperationFailure(501)
    }

    fun upload(
        cacheDir: File,
        parent: PhoneDocument,
        name: String,
        overwrite: Boolean,
        expectedVersion: String?,
    ): PhoneUpload {
        parent.requireDirectory()
        if (!validFileName(name)) throw SecurityException()
        val existing = child(parent, name)
        if (existing != null) {
            if (!overwrite) throw FileAlreadyExistsException(name)
            if (existing.directory) throw FileOperationFailure(400, "is_directory")
            if (!existing.supportsWrite) throw SecurityException()
            if (expectedVersion != null) {
                val current = open(existing).use(::readFileVersion)
                if (current != expectedVersion) throw FileOperationFailure(412, "version_mismatch")
            }
        } else {
            if (expectedVersion != null) throw FileOperationFailure(412, "version_mismatch")
            if (parent.flags and Document.FLAG_DIR_SUPPORTS_CREATE == 0) throw SecurityException()
        }
        return PhoneUpload(
            this,
            parent,
            name,
            existing,
            overwrite,
            expectedVersion,
            StagedFile(cacheDir),
        )
    }

    fun mkdir(parts: List<String>, parents: Boolean, commit: (() -> Unit) -> Unit): Boolean {
        if (parts.isEmpty()) throw SecurityException()
        val first = if (parents) 0 else parts.lastIndex
        var parent = resolve(parts.take(first))
        for (index in first..parts.lastIndex) {
            parent.requireDirectory()
            val name = parts[index]
            var entry = child(parent, name)
            if (entry == null) {
                var created: PhoneDocument? = null
                try {
                    commit {
                        val current = child(parent, name)
                        if (current != null) throw FileAlreadyExistsException(name)
                        created = createDocument(parent, name, directory = true)
                    }
                    if (index == parts.lastIndex) return true
                    entry = checkNotNull(created)
                } catch (error: FileAlreadyExistsException) {
                    // A concurrent creator may have supplied this exact parent.
                    if (!parents) throw error
                    entry = child(parent, name) ?: throw error
                }
            }
            if (index < parts.lastIndex) entry.requireDirectory()
            if (!parents || !entry.directory) throw FileAlreadyExistsException(name)
            parent = entry
        }
        return false
    }

    private fun hasChildren(parent: PhoneDocument): Boolean =
        query(childrenUri(parent)) { cursor -> cursor.nextDocument() }

    fun remove(
        parts: List<String>,
        recursive: Boolean,
        withTargetLock: (String, () -> Unit) -> Unit,
        commit: (() -> Unit) -> Unit,
    ) {
        if (parts.isEmpty()) throw SecurityException()
        val parent = resolve(parts.dropLast(1))
        parent.requireDirectory()
        val name = parts.last()
        val entry = child(parent, name) ?: throw FileNotFoundException()
        if (entry.flags and Document.FLAG_SUPPORTS_DELETE == 0) throw SecurityException()
        if (entry.directory) {
            if (recursive) removeContents(parts.size, entry, withTargetLock, commit)
            else if (hasChildren(entry)) throw DirectoryNotEmptyException(name)
        }
        withTargetLock("${parent.uri}:$name") {
            commit {
                val current = child(parent, name) ?: throw FileNotFoundException()
                if (current.uri != entry.uri || current.directory != entry.directory)
                    throw FileOperationFailure(409, "directory_changed")
                if (current.flags and Document.FLAG_SUPPORTS_DELETE == 0) throw SecurityException()
                if (current.directory && hasChildren(current)) {
                    if (recursive) throw FileOperationFailure(409, "directory_changed")
                    throw DirectoryNotEmptyException(name)
                }
                deleteRequired(current.uri)
            }
        }
    }

    // Check each batch against the rest of the cursor before touching any name in it.
    private fun deletionBatch(parent: PhoneDocument, limit: Int) =
        query(childrenUri(parent)) { cursor ->
            val rows = cursor.documents(limit) { _, _ -> true }
            val names = rows.mapTo(mutableSetOf()) { it.name }
            if (names.size != rows.size) throw AmbiguousDocument()
            if (rows.size < limit) return@query rows to false
            var more = false
            while (cursor.nextDocument()) {
                signal.throwIfCanceled()
                if (cursor.getString(1) in names) throw AmbiguousDocument()
                more = true
            }
            rows to more
        }

    // Keep commits short so access changes can interrupt a long operation.
    private fun removeContents(
        depth: Int,
        parent: PhoneDocument,
        withTargetLock: (String, () -> Unit) -> Unit,
        commit: (() -> Unit) -> Unit,
        limit: Int = 4096,
    ) {
        do {
            val (batch, more) = deletionBatch(parent, limit)
            if (batch.isEmpty()) return
            if (depth + 1 >= MaxPhonePathDepth) throw FileOperationFailure(501)
            for (entry in batch) {
                if (
                    !validFileName(entry.name) ||
                        entry.flags and Document.FLAG_SUPPORTS_DELETE == 0 ||
                        entry.uri == parent.uri ||
                        entry.uri == root ||
                        !contains(entry.uri)
                )
                    throw SecurityException()
                if (entry.directory) {
                    // Share the extra space across ancestors, keeping 1,024 slots per level.
                    removeContents(
                        depth + 1,
                        entry,
                        withTargetLock,
                        commit,
                        maxOf(1024, limit - batch.size),
                    )
                }
                withTargetLock("${parent.uri}:${entry.name}") {
                    commit {
                        val currentParent = existingDocument(parent.uri)
                        if (
                            currentParent == null ||
                                !currentParent.directory ||
                                currentParent.name != parent.name
                        )
                            throw FileOperationFailure(409, "directory_changed")
                        val current = existingDocument(entry.uri) ?: throw FileNotFoundException()
                        if (current.name != entry.name)
                            throw FileOperationFailure(409, "directory_changed")
                        if (current.directory != entry.directory) throw SecurityException()
                        if (current.flags and Document.FLAG_SUPPORTS_DELETE == 0)
                            throw SecurityException()
                        if (current.directory && hasChildren(current))
                            throw FileOperationFailure(409, "directory_changed")
                        deleteRequired(current.uri)
                    }
                }
            }
        } while (more)
    }

    fun rename(
        parts: List<String>,
        targetTree: DocumentTree,
        destination: List<String>,
        overwrite: Boolean,
        withTargetLocks: (String, String, () -> Unit) -> Unit,
        commit: (() -> Unit) -> Unit,
        markChanged: () -> Unit,
    ) {
        if (overwrite) throw FileOperationFailure(501)
        if (targetTree.root != root) throw FileOperationFailure(501)
        if (parts.isEmpty() || destination.isEmpty()) throw SecurityException()
        val sourceParent = resolve(parts.dropLast(1))
        sourceParent.requireDirectory()
        val sourceName = parts.last()
        val entry = child(sourceParent, sourceName) ?: throw FileNotFoundException()
        val destParent = resolve(destination.dropLast(1))
        destParent.requireDirectory()
        val destName = destination.last()
        if (!validFileName(destName)) throw SecurityException()
        val sameParent = sourceParent.uri == destParent.uri
        if (sameParent && sourceName == destName) throw FileAlreadyExistsException(destName)
        if (
            entry.directory &&
                destination.size >= parts.size &&
                destination.subList(0, parts.size) == parts
        )
            throw IllegalArgumentException("Cannot move directory into itself")
        if (sourceName != destName && entry.flags and Document.FLAG_SUPPORTS_RENAME == 0)
            throw SecurityException()
        if (!sameParent) {
            if (entry.flags and Document.FLAG_SUPPORTS_MOVE == 0) throw SecurityException()
            if (destParent.flags and Document.FLAG_DIR_SUPPORTS_CREATE == 0)
                throw SecurityException()
        }
        if (child(destParent, destName) != null) throw FileAlreadyExistsException(destName)
        withTargetLocks("${sourceParent.uri}:$sourceName", "${destParent.uri}:$destName") {
            commit {
                val current = child(sourceParent, sourceName) ?: throw FileNotFoundException()
                if (current.uri != entry.uri || current.directory != entry.directory)
                    throw FileOperationFailure(409, "directory_changed")
                if (child(destParent, destName) != null) throw FileAlreadyExistsException(destName)
                fun tryRenameBack(uri: Uri): Boolean =
                    try {
                        val restored = DocumentsContract.renameDocument(resolver, uri, sourceName)
                        restored != null && firstDocument(restored)?.name == sourceName
                    } catch (_: Exception) {
                        false
                    }
                fun tryMoveBack(uri: Uri): Boolean =
                    try {
                        val back =
                            DocumentsContract.moveDocument(
                                resolver,
                                uri,
                                destParent.uri,
                                sourceParent.uri,
                            )
                        back != null &&
                            (firstDocument(back)?.name == sourceName || tryRenameBack(back))
                    } catch (_: Exception) {
                        false
                    }
                if (sameParent) {
                    val renamedUri =
                        DocumentsContract.renameDocument(resolver, current.uri, destName)
                            ?: throw IOException("Unable to rename document")
                    val renamed = firstDocument(renamedUri)
                    if (renamed?.name != destName) {
                        if (!tryRenameBack(renamedUri)) markChanged()
                        if (child(destParent, destName) != null)
                            throw FileAlreadyExistsException(destName)
                        throw FileOperationFailure(501)
                    }
                } else if (sourceName == destName) {
                    val movedUri =
                        DocumentsContract.moveDocument(
                            resolver,
                            current.uri,
                            sourceParent.uri,
                            destParent.uri,
                        ) ?: throw IOException("Unable to move document")
                    val moved = firstDocument(movedUri)
                    if (moved?.name != destName) {
                        if (!tryMoveBack(movedUri)) markChanged()
                        if (child(destParent, destName) != null)
                            throw FileAlreadyExistsException(destName)
                        throw FileOperationFailure(501)
                    }
                } else {
                    // Move and rename in two SAF calls while avoiding clobbering siblings.
                    val canMoveFirst = child(destParent, sourceName) == null
                    val canRenameFirst = !canMoveFirst && child(sourceParent, destName) == null
                    if (canRenameFirst) {
                        val renamedUri =
                            DocumentsContract.renameDocument(resolver, current.uri, destName)
                                ?: throw IOException("Unable to rename document")
                        val renamed = firstDocument(renamedUri)
                        if (renamed?.name != destName) {
                            if (!tryRenameBack(renamedUri)) markChanged()
                            throw FileOperationFailure(501)
                        }
                        val movedUri =
                            try {
                                DocumentsContract.moveDocument(
                                    resolver,
                                    renamed.uri,
                                    sourceParent.uri,
                                    destParent.uri,
                                ) ?: throw IOException("Unable to move document")
                            } catch (error: Exception) {
                                if (!tryRenameBack(renamed.uri)) markChanged()
                                throw error
                            }
                        val moved = firstDocument(movedUri)
                        if (moved?.name != destName) {
                            if (!tryMoveBack(movedUri)) markChanged()
                            if (child(destParent, destName) != null)
                                throw FileAlreadyExistsException(destName)
                            throw FileOperationFailure(501)
                        }
                    } else {
                        val movedUri =
                            DocumentsContract.moveDocument(
                                resolver,
                                current.uri,
                                sourceParent.uri,
                                destParent.uri,
                            ) ?: throw IOException("Unable to move document")
                        val renamedUri =
                            try {
                                DocumentsContract.renameDocument(resolver, movedUri, destName)
                                    ?: throw IOException("Unable to rename document")
                            } catch (error: Exception) {
                                if (!tryMoveBack(movedUri)) markChanged()
                                throw error
                            }
                        val renamed = firstDocument(renamedUri)
                        if (renamed?.name != destName) {
                            if (!tryMoveBack(renamedUri)) markChanged()
                            if (child(destParent, destName) != null)
                                throw FileAlreadyExistsException(destName)
                            throw FileOperationFailure(501)
                        }
                    }
                }
            }
        }
    }
}

internal class PhoneUpload(
    private val tree: DocumentTree,
    private val parent: PhoneDocument,
    private val name: String,
    private val initialExisting: PhoneDocument?,
    private val overwrite: Boolean,
    private val expectedVersion: String?,
    val stage: StagedFile,
) : AutoCloseable {
    private fun openOverwrite(
        existing: PhoneDocument,
        markChanged: () -> Unit,
    ): ParcelFileDescriptor {
        if (!overwrite) throw FileAlreadyExistsException(name)
        if (existing.directory) throw FileOperationFailure(400, "is_directory")
        if (!existing.supportsWrite) throw SecurityException()
        if (expectedVersion != null) {
            val rw = tree.openWrite(existing.uri, "rw")
            try {
                val current = readFileVersion(rw)
                if (current != expectedVersion) throw FileOperationFailure(412, "version_mismatch")
                truncateDescriptor(rw)
                markChanged()
                return rw
            } catch (error: Throwable) {
                try {
                    rw.close()
                } catch (_: IOException) {
                    // Best-effort close on failure.
                }
                throw error
            }
        }
        val wt = tree.openWrite(existing.uri, "wt")
        markChanged()
        return wt
    }

    fun publish(
        checkActive: () -> Unit,
        withTargetLock: (String, () -> String?) -> String?,
        commit: (() -> ParcelFileDescriptor) -> ParcelFileDescriptor,
        markChanged: () -> Unit,
    ): String? =
        withTargetLock("${parent.uri}:$name") {
            val descriptor = commit {
                val current = initialExisting?.let { initial ->
                    tree.existingDocument(initial.uri)?.takeIf { it.name == name }
                }
                if (current != null) {
                    openOverwrite(current, markChanged)
                } else {
                    if (expectedVersion != null) {
                        // File may have been replaced under a new document ID; recheck once.
                        val replacement =
                            tree.child(parent, name)
                                ?: throw FileOperationFailure(412, "version_mismatch")
                        openOverwrite(replacement, markChanged)
                    } else {
                        try {
                            tree.createAndOpenWrite(parent, name, markChanged)
                        } catch (exists: FileAlreadyExistsException) {
                            if (!overwrite) throw exists
                            val concurrent = tree.child(parent, name) ?: throw exists
                            openOverwrite(concurrent, markChanged)
                        }
                    }
                }
            }
            ParcelFileDescriptor.AutoCloseOutputStream(descriptor).use { out ->
                stage.copyTo(out.channel, checkActive)
                readFileVersion(descriptor)
            }
        }

    override fun close() {
        stage.close()
    }
}
