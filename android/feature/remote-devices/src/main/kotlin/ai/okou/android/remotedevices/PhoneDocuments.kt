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
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okio.utf8Size

// Match the native receiver's charge per retained name. A child inherits the
// space left by its ancestors and releases its own names when the walk leaves it.
internal class TreeNameBudget(private var remaining: Long = 32L * 1024 * 1024) {
    fun child() = TreeNameBudget(remaining)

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

private const val LocalStorage = "com.android.externalstorage.documents"
private const val UploadPrefix = ".okou-upload-"
private val uploadId = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
private val activeUploads = ConcurrentHashMap.newKeySet<String>()

private fun isUploadName(name: String) =
    name.startsWith(UploadPrefix) && uploadId.matches(name.removePrefix(UploadPrefix))

private fun PhoneDocument.requireDirectory() {
    if (!directory) throw FileOperationFailure(400, "not_directory")
}

internal fun validFileName(name: String) =
    name.isNotBlank() &&
        name != "." &&
        name != ".." &&
        !isUploadName(name) &&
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
    val local = tree.authority == LocalStorage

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
        val columns =
            arrayOf(
                Document.COLUMN_DOCUMENT_ID,
                Document.COLUMN_DISPLAY_NAME,
                Document.COLUMN_MIME_TYPE,
                Document.COLUMN_FLAGS,
                Document.COLUMN_SIZE,
                Document.COLUMN_LAST_MODIFIED,
            )
        return resolver.query(uri, columns, null, signal)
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

    private fun firstDocument(uri: Uri): PhoneDocument? =
        query(uri) { it.documents(1) { _, _ -> true }.firstOrNull() }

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
        budget: TreeNameBudget? = null,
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

    // Resolve the path even for cached pages. Only a local change stamp
    // can validate fresh contents. A directory key only identifies the scope.
    fun entries(
        path: String,
        relative: List<String>,
        readOnly: Boolean,
        cached: String?,
        snapshot: Boolean,
    ): PhoneEntryBatches {
        val parent = resolve(relative)
        val children = childrenUri(parent)
        val (stamp, directory) =
            localDirectory(parent).use { dir ->
                val stamp = dir?.changeStamp
                if (stamp != null) "$stamp:$readOnly" to null
                else {
                    // A local provider can reuse a URI after replacing a directory.
                    // Even with coarse timestamps the descriptor identifies the inode.
                    val localId = dir?.identity?.let { (device, inode) -> "$device:$inode" }
                    null to
                        scopeHash(
                            listOfNotNull(parent.uri.toString(), readOnly.toString(), localId),
                        )
                }
            }
        if (snapshot || stamp != null && stamp == cached) {
            return PhoneEntryBatches(null) {
                fileListing(emptyList(), false, stamp = stamp, directory = directory)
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
                fileListing(entries, entries.size != rows.size, rows.size == 256, stamp, directory)
            }
        }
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
        if (file.directory) throw FileOperationFailure(400, "is_directory")
        return resolver.openFileDescriptor(file.uri, "r", signal)
            ?: throw IOException("Cannot open document")
    }

    fun access(systemWrite: Boolean, rootDocument: PhoneDocument): Pair<FolderMode, LocalRoot?> {
        if (!systemWrite || rootDocument.flags and Document.FLAG_DIR_SUPPORTS_CREATE == 0)
            return FolderMode.ReadOnly to null
        val dir = localDirectory(rootDocument) ?: return FolderMode.NoAtomicWrite to null
        return dir.use { FolderMode.Writable to it.localRoot() }
    }

    fun localDirectory(parent: PhoneDocument): PhoneDirectory? {
        if (!local || !parent.directory || parent.flags and Document.FLAG_DIR_SUPPORTS_CREATE == 0)
            return null
        return pinDirectory(resolver, parent.uri, signal)
    }

    fun inspectDestination(existing: PhoneDocument?, target: File, mode: PhoneMove): StructStat? {
        if (existing == null) {
            if (!Files.exists(target.toPath(), LinkOption.NOFOLLOW_LINKS)) return null
            if (!mode.overwrite) throw FileAlreadyExistsException(target.name)
            throw SecurityException()
        }
        if (!mode.overwrite) throw FileAlreadyExistsException(target.name)
        if (existing.directory) {
            if (mode is PhoneMove.Rename) throw FileOperationFailure(409, "invalid_replacement")
            throw FileOperationFailure(400, "is_directory")
        }
        val stat = Os.lstat(target.path)
        if (!OsConstants.S_ISREG(stat.st_mode)) throw SecurityException()
        return stat
    }

    private fun checkDestination(parent: PhoneDocument, target: File, mode: PhoneMove) {
        val existing = child(parent, target.name)
        inspectDestination(existing, target, mode)
        if (existing != null && !existing.supportsWrite) throw SecurityException()
    }

    fun upload(parent: PhoneDocument, name: String, mode: PhoneMove.Upload): PhoneUpload {
        parent.requireDirectory()
        if (!validFileName(name)) throw SecurityException()
        val directory = localDirectory(parent) ?: throw SecurityException()
        try {
            val target = File(directory.path, name)
            checkDestination(parent, target, mode)
            return PhoneUpload(directory, AtomicPhoneWrite(target), mode)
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
        parent.requireDirectory()
        val directory = localDirectory(parent) ?: throw SecurityException()
        directory.use {
            action(parent, directory) { verifyDirectory(resolve(parentPath), directory) }
        }
    }

    fun mkdir(parts: List<String>, parents: Boolean, commit: (() -> Unit) -> Unit): Boolean {
        if (parts.isEmpty()) throw SecurityException()
        val first = if (parents) 0 else parts.lastIndex
        var parent = resolve(parts.take(first))
        for (index in first..parts.lastIndex) {
            parent.requireDirectory()
            val dir = localDirectory(parent) ?: throw SecurityException()
            dir.use {
                val target = File(dir.path, parts[index])
                var entry = child(parent, target.name)
                if (entry == null) {
                    verifyDirectory(parent, dir)
                    try {
                        commit {
                            dir.verifyLocation()
                            Files.createDirectory(target.toPath())
                        }
                        if (index == parts.lastIndex) return true
                        entry = child(parent, target.name) ?: throw FileNotFoundException()
                    } catch (e: FileAlreadyExistsException) {
                        // A concurrent creator may have supplied this exact parent.
                        if (!parents) throw e
                        entry = child(parent, target.name) ?: throw e
                    }
                }
                if (index < parts.lastIndex) entry.requireDirectory()
                if (!parents || !entry.directory) throw FileAlreadyExistsException(target.name)
                checkType(entry, target)
                parent = entry
            }
        }
        return false
    }

    private fun checkedSource(parent: PhoneDocument, source: File): Pair<PhoneDocument, Any> {
        val entry = child(parent, source.name) ?: throw FileNotFoundException()
        return entry to checkType(entry, source)
    }

    private fun File.attributes() =
        Files.readAttributes(toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)

    private fun checkType(entry: PhoneDocument, source: File): Any {
        val attributes = source.attributes()
        val valid = if (entry.directory) attributes.isDirectory else attributes.isRegularFile
        if (!valid) throw SecurityException()
        return attributes.fileKey() ?: throw FileOperationFailure(501)
    }

    // Provider lookups and recursive traversal can outlive the original name.
    private fun File.verifySource(key: Any) {
        if (attributes().fileKey() != key) throw FileOperationFailure(409, "directory_changed")
    }

    fun remove(parts: List<String>, recursive: Boolean, commit: (() -> Unit) -> Unit) {
        withParent(parts) { parent, from, verify ->
            val source = File(from.path, parts.last())
            val (entry, key) = checkedSource(parent, source)
            if (entry.flags and Document.FLAG_SUPPORTS_DELETE == 0) throw SecurityException()
            fun commitDelete(delete: () -> Unit) = commit {
                // Paths relative to the open mount still match when the whole mount moves.
                from.verifyLocation()
                delete()
            }
            if (recursive && entry.directory) {
                val mount = localDirectory(directory()) ?: throw SecurityException()
                mount.use {
                    removeContents(
                        parts.size,
                        entry,
                        key,
                        File(mount.path, parts.joinToString("/")),
                        ::commitDelete,
                    )
                }
            }
            verify()
            commitDelete {
                source.verifySource(key)
                Files.delete(source.toPath())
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
        directoryKey: Any,
        location: File,
        commit: (() -> Unit) -> Unit,
        limit: Int = 4096,
    ) {
        val directory = localDirectory(parent) ?: throw SecurityException()
        directory.use {
            do {
                val (batch, more) = deletionBatch(parent, limit)
                if (batch.isEmpty()) return
                // Follow the pinned descriptor itself, never a child link.
                val pinned =
                    Files.readAttributes(directory.path.toPath(), BasicFileAttributes::class.java)
                if (pinned.fileKey() != directoryKey)
                    throw FileOperationFailure(409, "directory_changed")
                if (depth + 1 >= MaxPhonePathDepth) throw FileOperationFailure(501)
                for (entry in batch) {
                    if (isUploadName(entry.name)) {
                        val reason =
                            if (entry.name in activeUploads) "active_upload" else "staging_conflict"
                        throw FileOperationFailure(409, reason)
                    }
                    if (
                        !validFileName(entry.name) ||
                            entry.flags and Document.FLAG_SUPPORTS_DELETE == 0 ||
                            entry.uri == parent.uri ||
                            entry.uri == root ||
                            !contains(entry.uri)
                    )
                        throw SecurityException()
                    val file = File(directory.path, entry.name)
                    val key = checkType(entry, file)
                    if (entry.directory) {
                        // Share the extra space across ancestors, keeping 1,024 slots per level.
                        removeContents(
                            depth + 1,
                            entry,
                            key,
                            File(location, entry.name),
                            commit,
                            maxOf(1024, limit - batch.size),
                        )
                    }
                    commit {
                        // Recheck both names locally without querying the provider again.
                        location.verifySource(directoryKey)
                        file.verifySource(key)
                        Files.delete(file.toPath())
                    }
                }
            } while (more)
        }
    }

    fun rename(
        parts: List<String>,
        targetTree: DocumentTree,
        destination: List<String>,
        overwrite: Boolean,
        commit: (() -> Unit) -> Unit,
    ) {
        withParent(parts) { parent, from, verifySource ->
            val source = File(from.path, parts.last())
            val (entry, key) = checkedSource(parent, source)
            if (overwrite && entry.directory) throw FileOperationFailure(400, "is_directory")
            targetTree.withParent(destination) { other, to, verifyTarget ->
                val target = File(to.path, destination.last())
                if (
                    source.name != target.name &&
                        entry.flags and Document.FLAG_SUPPORTS_RENAME == 0 ||
                        parent.uri != other.uri && entry.flags and Document.FLAG_SUPPORTS_MOVE == 0
                )
                    throw SecurityException()
                if (from.identity.first != to.identity.first) throw FileOperationFailure(501)
                val mode = PhoneMove.Rename(overwrite)
                targetTree.checkDestination(other, target, mode)
                verifyTarget()
                verifySource()
                commit {
                    // Either parent can move during the other lookup.
                    from.verifyLocation()
                    to.verifyLocation()
                    source.verifySource(key)
                    val _ = to.move(source, target, mode)
                }
            }
        }
    }

    private fun verifyDirectory(parent: PhoneDocument, pinned: PhoneDirectory) {
        val current = localDirectory(parent) ?: throw SecurityException()
        current.use {
            if (it.identity != pinned.identity) throw FileOperationFailure(409, "directory_changed")
        }
    }
}

internal sealed class PhoneMove(val overwrite: Boolean) {
    class Rename(overwrite: Boolean) : PhoneMove(overwrite)

    class Upload(overwrite: Boolean, val expectedVersion: String?) : PhoneMove(overwrite)
}

// SAF renameDocument can silently choose a different name. Keep the local directory
// pinned from the first check through publication, even if its parent is renamed.
internal class PhoneDirectory(
    val path: File,
    val identity: Pair<Long, Long>,
    handle: AutoCloseable,
    private val readLocation: () -> String,
    val changeStamp: String? = null,
    private val openChild: (File) -> PhoneDirectory = ::pinLocalChild,
    val move: (File, File, PhoneMove) -> String?,
) : AutoCloseable by handle {
    private val openedAt = readLocation()

    fun localRoot(): LocalRoot? {
        val location = File(openedAt)
        return if (location.isAbsolute) LocalRoot(location.toPath(), identity) else null
    }

    // A descriptor keeps referring to the same directory after it or an ancestor moves.
    // Only compare the kernel's names. All operations still use the pinned descriptor.
    fun verifyLocation() {
        if (readLocation() != openedAt) throw FileOperationFailure(409, "directory_changed")
    }

    // Only descend one validated component from a pinned local parent. The child may
    // have moved between open and readlink, before its own verifyLocation can detect it.
    fun pinChild(name: String): PhoneDirectory {
        val child = openChild(File(path, name))
        if (child.openedAt != File(openedAt, name).path) {
            child.close()
            throw FileOperationFailure(409, "directory_changed")
        }
        return child
    }
}

private fun pinLocalChild(child: File): PhoneDirectory {
    // fstat below checks the type. Do not block if a FIFO replaced the new directory.
    val flags =
        OsConstants.O_RDONLY or
            OsConstants.O_NOFOLLOW or
            OsConstants.O_NONBLOCK or
            OsConstants.O_CLOEXEC
    val fd = Os.open(child.path, flags, 0)
    val descriptor =
        try {
            ParcelFileDescriptor.dup(fd)
        } finally {
            Os.close(fd)
        }
    return pinPhoneDirectory(descriptor) ?: throw FileOperationFailure(501)
}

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
    return pinPhoneDirectory(descriptor)
}

private fun pinPhoneDirectory(descriptor: ParcelFileDescriptor): PhoneDirectory? {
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
                { Os.readlink(path) },
                // A coarse timestamp cannot distinguish successive changes.
                if (stat.st_mtim.tv_nsec == 0L && stat.st_ctim.tv_nsec == 0L) null
                else
                    "${stat.st_dev}:${stat.st_ino}:${stat.st_mtim.tv_sec}:${stat.st_mtim.tv_nsec}:" +
                        "${stat.st_ctim.tv_sec}:${stat.st_ctim.tv_nsec}",
                move = ::movePhoneFile,
            )
    } catch (_: ErrnoException) {
        // This provider cannot supply a writable local directory.
    }
    descriptor.close()
    return null
}

private fun movePhoneFile(source: File, destination: File, mode: PhoneMove): String? {
    val upload = mode as? PhoneMove.Upload
    val bytes =
        NodeTransport.moveFile(
            source.path.encodeToByteArray(),
            destination.path.encodeToByteArray(),
            mode.overwrite,
            upload != null,
            upload?.expectedVersion?.encodeToByteArray(),
        )
    val response = Json.parseToJsonElement(bytes.decodeToString()).jsonObject
    val status = response.getValue("status").jsonPrimitive.int
    if (status != 204)
        throw FileOperationFailure(status, response["reason"]?.jsonPrimitive?.contentOrNull)
    return response["version"]?.jsonPrimitive?.contentOrNull
}

internal class PhoneUpload(
    val directory: PhoneDirectory,
    val write: AtomicPhoneWrite,
    val mode: PhoneMove.Upload,
) : AutoCloseable {
    fun commit(): String? {
        directory.verifyLocation()
        return write.commit { source, target -> directory.move(source, target, mode) }
    }

    override fun close() {
        directory.use { write.close() }
    }
}

/** Neither a cancelled body nor an unsupported atomic move can truncate the destination. */
internal class AtomicPhoneWrite(val target: File) : AutoCloseable {
    private val name = UploadPrefix + UUID.randomUUID()
    private val temp = File(target.parentFile, name).toPath()
    private val output: FileChannel
    private var committed = false

    init {
        activeUploads.add(name)
        try {
            output = FileChannel.open(temp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
        } catch (e: Exception) {
            activeUploads.remove(name)
            throw e
        }
    }

    fun append(bytes: ByteArray, offset: Int = 0, count: Int = bytes.size) {
        val buffer = ByteBuffer.wrap(bytes, offset, count)
        while (buffer.hasRemaining()) output.write(buffer)
    }

    fun finish(modified: FileTime? = null) {
        if (modified != null) Files.setLastModifiedTime(temp, modified)
        output.force(true)
        output.close()
    }

    fun <T> commit(publish: (File, File) -> T): T {
        val result = publish(temp.toFile(), target)
        committed = true
        activeUploads.remove(name)
        return result
    }

    override fun close() {
        try {
            output.use { if (!committed) Files.deleteIfExists(temp) }
        } finally {
            activeUploads.remove(name)
        }
    }
}
