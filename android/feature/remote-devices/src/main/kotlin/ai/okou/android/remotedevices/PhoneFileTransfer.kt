package ai.okou.android.remotedevices

import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.ErrnoException
import android.system.OsConstants
import androidx.annotation.Keep
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.nio.file.AccessDeniedException
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.NoSuchFileException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** The native host receives a distinct object per online session, including after pause. */
@Keep
internal class PhoneFileSession(val owner: PhoneFolders, @Volatile var deadline: Long) {
    private val transfers = ConcurrentHashMap.newKeySet<PhoneFileTransfer>()

    // Only grant changes invalidate an in-flight search. Rust retires cached
    // results on file changes without revoking the caller's access.
    private var indexedRoots: List<PhoneFolder>? = null
    private var revision = 0L

    @Synchronized
    fun searchRevision(roots: List<PhoneFolder>): Long {
        if (indexedRoots != roots) {
            indexedRoots = roots
            revision++
        }
        return revision
    }

    @Synchronized
    fun invalidateSearchScope() {
        indexedRoots = null
    }

    fun request(expires: Long, job: Long): Any = newTransfer(expires) { NodeTransport.cancel(job) }

    fun newTransfer(expires: Long, cancelNative: () -> Unit) =
        PhoneFileTransfer(this, expires, cancelNative).also { transfers.add(it) }

    fun release(request: PhoneFileTransfer) {
        if (transfers.remove(request) && request.activeMount != null) owner.updateActivity(this)
    }

    fun activity(): Map<String, Boolean> = buildMap {
        for (transfer in transfers) {
            val mount = transfer.activeMount ?: continue
            put(mount, transfer.writing || get(mount) == true)
        }
    }

    fun revokeChanged(next: FolderState) {
        transfers.forEach { it.checkSelection(next) }
    }

    fun stop() {
        invalidateSearchScope()
        transfers.forEach { it.revoke() }
    }
}

private fun reply(
    status: Int,
    body: JsonObject? = null,
    length: Long? = null,
): ByteArray = buildJsonObject {
    put("status", status)
    if (body != null) put("body", body)
    if (length != null) put("length", length)
}
    .toString()
    .encodeToByteArray()

private fun status(error: Exception) =
    when (error) {
        is FileOperationFailure -> error.status
        is SecurityException,
        is AccessDeniedException -> 403
        is FileNotFoundException,
        is NoSuchFileException -> 404
        is AmbiguousDocument,
        is DirectoryNotEmptyException,
        is FileAlreadyExistsException -> 409
        is UnsupportedOperationException -> 501
        is ErrnoException ->
            when (error.errno) {
                OsConstants.ENOENT -> 404
                OsConstants.EACCES,
                OsConstants.EPERM,
                OsConstants.EROFS -> 403
                else -> 500
            }
        is IllegalArgumentException -> 400
        else -> 500
    }

internal fun phonePath(path: String): List<String> {
    if (path == "/" || path == "~" || path == "~/") return emptyList()
    require(path.startsWith('/') || path.startsWith("~/"))
    val parts = path.removePrefix("~").drop(1).split('/')
    require(parts.size <= MaxPhonePathDepth && parts.all(::validFileName))
    return parts
}

/** Called by one native HTTP request. Only cancellation can race a provider call. */
@Keep
internal class PhoneFileTransfer(
    private val session: PhoneFileSession,
    private val expires: Long,
    private val cancelNative: () -> Unit,
) {
    private val owner = session.owner
    private val signal = CancellationSignal()
    private val cancelled = AtomicBoolean()
    @Volatile private var mount: String? = null

    @Volatile
    var writing = false
        private set

    @Volatile private var reading = false
    @Volatile private var input: InputStream? = null
    @Volatile private var output: PhoneUpload? = null
    @Volatile private var homeMounts: Set<String>? = null
    private var search: PhoneFileSearch? = null
    private var remaining: Long? = null
    private var readBuffer: ByteArray? = null
    private var parent = emptyList<String>()

    // An open descriptor can still be rejected by the host's range check.
    // Track its mount for revocation before publishing any transfer activity.
    val activeMount: String?
        get() = if (reading || output != null) mount else null

    fun checkSelection(next: FolderState) {
        homeMounts?.let { mounts ->
            if (
                next.entries.orEmpty().count { it.visible && it.folder.mount in mounts } !=
                    mounts.size
            )
                revoke()
            return
        }
        val id = mount ?: return
        val item = next.entries?.find { it.folder.mount == id }
        if (item == null || !item.visible || (writing && !item.writable)) revoke()
    }

    private fun checkSession() {
        if (
            cancelled.get() ||
                session !== owner.session ||
                SystemClock.elapsedRealtime() >= session.deadline ||
                System.currentTimeMillis() / 1000 >= expires
        )
            throw SecurityException()
    }

    private fun selectedFolders(): List<FolderEntry> {
        val state = owner.state.value
        if (state.failed || state.entries == null) throw IOException("Folder selection unavailable")
        return state.entries
    }

    private fun access(): FolderEntry {
        checkSession()
        val entry = selectedFolders().find { it.folder.mount == mount } ?: throw SecurityException()
        if (!entry.visible || writing && !entry.writable) throw SecurityException()
        return entry
    }

    private fun checkGrant(): FolderEntry {
        val entry = access()
        val grant =
            owner.resolver.persistedUriPermissions.find {
                it.uri == entry.folder.uri && it.isReadPermission
            } ?: throw SecurityException()
        if (writing && !grant.isWritePermission) throw SecurityException()
        return if (grant.isWritePermission) entry else entry.copy(mode = FolderMode.ReadOnly)
    }

    private fun readableEntries(): List<FolderEntry> {
        val allowed =
            owner.resolver.persistedUriPermissions
                .filter { it.isReadPermission }
                .associateBy { it.uri }
        return selectedFolders().mapNotNull { entry ->
            val grant = allowed[entry.folder.uri]
            when {
                !entry.visible || grant == null -> null
                grant.isWritePermission -> entry
                else -> entry.copy(mode = FolderMode.ReadOnly)
            }
        }
    }

    private fun readableRoots() = readableEntries().map { it.folder }

    private fun treeFor(folder: PhoneFolder) = DocumentTree(owner.resolver, folder.uri, signal)

    private fun browseHome(op: String): ByteArray {
        if (op == "stat") return reply(200, fileMetadata("/", true, name = "/"))
        if (op != "list" && op != "entries") throw SecurityException()
        val entries = readableEntries()
        val roots = entries.map { it.folder }
        homeMounts = roots.map { it.mount }.toSet()
        checkSelection(owner.state.value)
        checkSession()
        if (op == "entries") {
            val mounts = entries.map {
                fileMetadata("/${it.folder.mount}", !it.writable, name = it.folder.name)
            }
            return reply(200, fileListing(mounts, false))
        }
        return reply(200, directoryListing("/", roots.mountEntries(), false))
    }

    private fun startSearch(parts: List<String>): ByteArray {
        val roots = readableRoots()
        val revision = session.searchRevision(roots)
        val selected =
            if (parts.isEmpty()) {
                homeMounts = roots.map { it.mount }.toSet()
                roots
            } else {
                mount = parts.first()
                listOf(roots.firstOrNull { it.mount == mount } ?: throw SecurityException())
            }
        checkSelection(owner.state.value)
        checkSession()
        val current = PhoneFileSearch(revision, selected, parts, ::treeFor, ::readRule)
        search = current
        return reply(200, current.scope)
    }

    private fun validateSearch() {
        if (checkNotNull(search).revision != session.searchRevision(readableRoots()))
            throw SecurityException()
        checkSession()
    }

    private fun readRule(tree: DocumentTree, file: PhoneDocument, limit: Int): ByteArray {
        validateSearch()
        if (file.uri == tree.root || !tree.contains(file.uri)) throw SecurityException()
        return ParcelFileDescriptor.AutoCloseInputStream(tree.open(file)).use { stream ->
            // The normal cancellation path also closes a blocked rule stream.
            synchronized(this) {
                checkSession()
                input = stream
            }
            try {
                val bytes = ByteArrayOutputStream()
                val buffer = ByteArray(minOf(limit, 8192))
                while (bytes.size() < limit) {
                    checkSession()
                    val count = stream.read(buffer, 0, minOf(buffer.size, limit - bytes.size()))
                    if (count < 0) break
                    if (count == 0) throw IOException("Incomplete ignore file")
                    bytes.write(buffer, 0, count)
                }
                bytes.toByteArray()
            } finally {
                input = null
            }
        }
    }

    fun begin(bytes: ByteArray): ByteArray =
        try {
            val request = Json.parseToJsonElement(bytes.decodeToString()).jsonObject
            val op = request.getValue("op").jsonPrimitive.content
            checkSession()
            when (op) {
                "search" -> startSearch(phonePath(request.getValue("path").jsonPrimitive.content))
                "directory" -> {
                    val page =
                        checkNotNull(search).directory(request.getValue("id").jsonPrimitive.int)
                    checkSession()
                    reply(200, page)
                }
                "checkSearch" -> {
                    validateSearch()
                    reply(200)
                }
                else -> open(op, request)
            }
        } catch (error: Exception) {
            reply(status(error))
        }

    private fun commit(operation: () -> Unit) {
        checkGrant()
        synchronized(owner.commitLock) {
            access()
            operation()
        }
    }

    private fun open(op: String, request: JsonObject): ByteArray {
        val parts =
            phonePath(
                request.getValue(if (op == "rename") "source" else "path").jsonPrimitive.content,
            )
        if (parts.isEmpty()) return browseHome(op)
        writing = op == "write" || op == "mkdir" || op == "rename" || op == "remove"
        if (writing && parts.size == 1) throw SecurityException()
        mount = parts.first()
        val entry = checkGrant()
        val tree = treeFor(entry.folder)
        val relative = parts.drop(1)
        val path = "/" + parts.joinToString("/")
        return when (op) {
            "list" -> reply(200, tree.listFolders(path, relative))
            "stat" -> reply(200, fileMetadata(path, !entry.writable, tree.resolve(relative)))
            "entries" ->
                reply(
                    200,
                    tree.listEntries(
                        path,
                        relative,
                        request.getValue("limit").jsonPrimitive.int,
                        !entry.writable,
                    ),
                )
            "mkdir",
            "remove",
            "rename" -> {
                val destination =
                    if (op == "rename") {
                        val target =
                            phonePath(request.getValue("destination").jsonPrimitive.content)
                        if (target.size < 2 || target.first() != mount) throw SecurityException()
                        target.drop(1)
                    } else null
                tree.change(op, relative, destination, ::commit)
                // As with PUT, report the commit to Rust even if cancellation
                // races the response. Its index must reflect the change.
                return reply(200, if (op == "mkdir") fileMetadata(path, false) else null)
            }
            "read" -> {
                require(relative.isNotEmpty())
                openRead(tree, tree.resolve(relative))
            }
            "write" -> {
                require(relative.isNotEmpty())
                parent = relative.dropLast(1)
                val destination = tree.resolve(parent)
                checkGrant()
                val upload =
                    tree.upload(
                        destination,
                        relative.last(),
                        request.getValue("overwrite").jsonPrimitive.boolean,
                    )
                synchronized(this) {
                    if (cancelled.get()) {
                        upload.close()
                        throw SecurityException()
                    }
                    output = upload
                }
                reply(200)
            }
            else -> reply(400)
        }.also {
            checkGrant()
            checkSession()
            if (activeMount != null) owner.updateActivity(session)
        }
    }

    private fun openRead(tree: DocumentTree, file: PhoneDocument): ByteArray {
        val descriptor = tree.open(file)
        // The listing may describe a different revision. Read unknown-length pipes to EOF
        // so the provider can also report an error when it closes a reliable pipe.
        val size = descriptor.statSize.takeIf { it >= 0 }
        val stream = ParcelFileDescriptor.AutoCloseInputStream(descriptor)
        synchronized(this) {
            if (cancelled.get()) {
                stream.close()
                throw SecurityException()
            }
            input = stream
        }
        remaining = size
        return reply(200, length = size)
    }

    // Rust has resolved the range against this descriptor's size. Position the same
    // stream before the host sends headers so provider failures can still abort the read.
    fun selectRange(start: Long, length: Long): Int =
        try {
            checkGrant()
            val stream = checkNotNull(input)
            var offset = start
            while (offset > 0) {
                checkSession()
                val skipped = stream.skip(offset)
                if (skipped <= 0) {
                    if (stream.read() == -1) throw EOFException()
                    offset--
                } else offset -= skipped
            }
            checkGrant()
            remaining = length
            200
        } catch (error: Exception) {
            status(error)
        }

    fun read(): ByteArray? {
        val length = remaining
        if (length == 0L) return null
        checkGrant()
        if (!reading) {
            reading = true
            owner.updateActivity(session)
        }
        val limit = minOf(65536L, length ?: Long.MAX_VALUE).toInt()
        val data = readBuffer ?: ByteArray(limit)
        val count = checkNotNull(input).read(data, 0, limit)
        checkGrant()
        if (count < 0 && length == null) return null
        if (count <= 0) throw EOFException()
        if (length != null) remaining = length - count
        if (count == data.size) {
            readBuffer = null
            return data
        }
        readBuffer = data
        return data.copyOf(count)
    }

    @Synchronized
    fun write(chunk: ByteArray?): Int =
        try {
            val folder = checkGrant().folder
            val upload = checkNotNull(output)
            if (chunk != null) {
                upload.write.append(chunk)
                200
            } else {
                upload.write.finish()
                val tree = DocumentTree(owner.resolver, folder.uri, signal)
                tree.verifyParent(tree.resolve(parent), upload)
                commit {
                    upload.write.commit { source, target ->
                        movePhoneFile(source, target, upload.overwrite)
                    }
                }
                204
            }
        } catch (error: Exception) {
            status(error)
        }

    fun revoke() = close(revoked = true)

    // Normal completion and remote cancellation are signalled by the native request owner.
    fun cancel() = close(revoked = false)

    private fun close(revoked: Boolean) {
        if (!cancelled.compareAndSet(false, true)) return
        if (revoked) cancelNative()
        session.release(this)
        // Do not close provider objects on Main or a native QUIC worker.
        Dispatchers.IO.asExecutor().execute {
            signal.cancel()
            val resources = synchronized(this) { input to output }
            try {
                resources.first?.close()
                resources.second?.close()
            } catch (_: IOException) {
                // The stream is already closed to the peer.
            }
        }
    }
}
