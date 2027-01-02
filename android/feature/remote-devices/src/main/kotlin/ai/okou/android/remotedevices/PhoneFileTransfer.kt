package ai.okou.android.remotedevices

import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.ErrnoException
import android.system.OsConstants
import android.system.StructStat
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
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** The native host receives a distinct object per online session, including after pause. */
@Keep
internal class PhoneFileSession(val owner: PhoneFolders, @Volatile var deadline: Long) {
    private val transfers = ConcurrentHashMap.newKeySet<PhoneFileTransfer>()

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
        transfers.forEach { it.revoke() }
    }
}

private fun reply(
    status: Int,
    body: JsonObject? = null,
    length: Long? = null,
    reason: String? = null,
    changed: Boolean = false,
    created: Boolean? = null,
    version: String? = null,
): ByteArray = buildJsonObject {
    put("status", status)
    if (changed) put("changed", true)
    if (created != null) put("created", created)
    if (version != null) put("version", version)
    if (reason != null) put("reason", reason)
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
        is UnsupportedOperationException -> 501
        is IllegalArgumentException -> 400
        else -> {
            val cause =
                generateSequence<Throwable>(error) { it.cause }
                    .filterIsInstance<ErrnoException>()
                    .firstOrNull()
            when (cause?.errno) {
                OsConstants.ENOENT -> 404
                OsConstants.EACCES,
                OsConstants.EPERM,
                OsConstants.EROFS -> 403
                OsConstants.ENOSPC,
                OsConstants.EDQUOT -> 507
                else -> 500
            }
        }
    }

// These fields stay on the JNI boundary. Only the opaque version leaves the node.
internal fun fileVersion(stat: StructStat): JsonObject? {
    if (!OsConstants.S_ISREG(stat.st_mode)) return null
    return buildJsonObject {
        put("dev", stat.st_dev)
        put("ino", stat.st_ino)
        put("size", stat.st_size)
        put("mtime", stat.st_mtim.tv_sec)
        put("mtime_ns", stat.st_mtim.tv_nsec)
        put("ctime", stat.st_ctim.tv_sec)
        put("ctime_ns", stat.st_ctim.tv_nsec)
    }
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
    @Volatile private var destinationMount: String? = null
    @Volatile private var mount: String? = null

    @Volatile
    var writing = false
        private set

    @Volatile private var reading = false
    @Volatile private var input: InputStream? = null
    @Volatile private var output: PhoneUpload? = null
    @Volatile private var homeMounts: Set<String>? = null
    @Volatile private var source: PhoneTransferSource? = null
    @Volatile private var transferTarget: PhoneTransferTarget? = null
    private var search: PhoneFileSearch? = null
    private var batches: PhoneEntryBatches? = null
    private var remaining: Long? = null
    private var readBuffer: ByteArray? = null
    @Volatile private var changed = false

    // An open descriptor can still be rejected by the host's range check.
    // Track its mount for revocation before publishing any transfer activity.
    val activeMount: String?
        get() = if (reading || output != null || transferTarget != null) mount else null

    fun checkSelection(next: FolderState) {
        homeMounts?.let { mounts ->
            if (
                next.entries.orEmpty().count { it.visible && it.folder.mount in mounts } !=
                    mounts.size
            )
                revoke()
            return
        }
        for (id in listOfNotNull(mount, destinationMount)) {
            val item = next.entries?.find { it.folder.mount == id }
            if (item == null || !item.visible || (writing && !item.writable)) revoke()
        }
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

    private fun treeFor(folder: PhoneFolder) = owner.tree(folder.uri, signal)

    private fun browseHome(op: String): ByteArray {
        if (op == "stat") return reply(200, fileMetadata("/", true, name = "/"))
        if (op != "list" && op != "entries") throw SecurityException()
        val entries = owner.readableEntries()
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
        val scope = owner.searchScope()
        val roots = scope.roots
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
        val current = PhoneFileSearch(scope.revision, selected, parts, ::treeFor, ::readRule)
        search = current
        return reply(200, current.scope)
    }

    private fun validateSearch() {
        if (!owner.isCurrentSearch(checkNotNull(search).revision)) throw SecurityException()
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
                "commit" -> commitUpload()
                "transferNext" -> reply(200, checkNotNull(source).nextWindow())
                "transferPrepare" ->
                    reply(
                        200,
                        checkNotNull(transferTarget).prepare(request.getValue("entries").jsonArray),
                    )
                "transferRead" -> {
                    val index = request.getValue("index").jsonPrimitive.int
                    trackInput(source?.open(index) ?: checkNotNull(transferTarget).open(index))
                    reply(200)
                }
                "transferStage" -> {
                    checkNotNull(transferTarget).stage(request.getValue("index").jsonPrimitive.int)
                    reply(200)
                }
                "transferCommit" -> {
                    // Each batch reports its own changes to the native caches.
                    changed = false
                    checkNotNull(transferTarget).publish(request)
                    reply(200, changed = changed)
                }
                "search" -> startSearch(phonePath(request.getValue("path").jsonPrimitive.content))
                "nextEntries" -> nextEntries()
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
            val (code, reason) =
                when (error) {
                    is AmbiguousDocument -> 409 to "ambiguous_name"
                    is DirectoryNotEmptyException -> 409 to "directory_not_empty"
                    is FileAlreadyExistsException -> 409 to "already_exists"
                    is FileOperationFailure -> error.status to error.reason
                    else -> status(error) to null
                }
            reply(code, reason = reason, changed = changed)
        }

    fun openBasis(index: Int): Int =
        try {
            checkSession()
            checkNotNull(transferTarget).openBasis(index)
        } catch (error: Exception) {
            -(if (cancelled.get()) 403 else status(error))
        }

    private fun markChanged() {
        changed = true
    }

    private fun <T> guard(operation: () -> T): T = owner.commit {
        checkSession()
        operation()
    }

    private fun <T> commit(operation: () -> T): T = owner.commit {
        checkSession()
        operation().also { changed = true }
    }

    private fun nextEntries(open: (() -> PhoneEntryBatches)? = null): ByteArray =
        synchronized(this) {
            try {
                val page =
                    try {
                        if (open != null) batches = open()
                        checkNotNull(batches).next()
                    } catch (_: IncompleteDirectory) {
                        // A late provider error also invalidates earlier batches.
                        fileListing(emptyList(), true, discard = true)
                    }
                checkSession()
                if (page["more"] == null) closeEntries()
                reply(200, page)
            } catch (e: Exception) {
                closeEntries()
                throw e
            }
        }

    private fun closeEntries() {
        val current = batches
        batches = null
        current?.close()
    }

    private fun open(op: String, request: JsonObject): ByteArray {
        val parts =
            phonePath(
                request.getValue(if (op == "rename") "source" else "path").jsonPrimitive.content,
            )
        if (parts.isEmpty()) return browseHome(op)
        val immediateChange = op == "mkdir" || op == "rename" || op == "remove"
        writing = op == "write" || immediateChange || op == "transferUpload"
        if (writing && parts.size == 1 && op != "transferUpload") throw SecurityException()
        mount = parts.first()
        // Resolve system permissions once. Selection changes cancel active requests.
        val entry = owner.grantedFolder(mount, writing)
        val tree = treeFor(entry.folder)
        val relative = parts.drop(1)
        val path = "/" + parts.joinToString("/")
        if (immediateChange) {
            fun option(name: String) = request[name]?.jsonPrimitive?.boolean == true
            when (op) {
                "mkdir" -> {
                    val created = tree.mkdir(relative, option("parents"), ::commit)
                    return reply(
                        200,
                        fileMetadata(path, false),
                        changed = changed,
                        created = created,
                    )
                }
                "remove" ->
                    tree.remove(
                        relative,
                        option("recursive"),
                        { key, block -> owner.withTargetLock(key, block) },
                        ::commit,
                    )
                "rename" -> {
                    val target = phonePath(request.getValue("destination").jsonPrimitive.content)
                    if (target.size < 2) throw SecurityException()
                    val other =
                        if (target.first() == mount) tree
                        else {
                            destinationMount = target.first()
                            treeFor(owner.grantedFolder(destinationMount, writing = true).folder)
                        }
                    tree.rename(
                        relative,
                        other,
                        target.drop(1),
                        option("overwrite"),
                        { first, second, block -> owner.withTargetLocks(first, second, block) },
                        ::commit,
                        ::markChanged,
                    )
                }
            }
            // As with PUT, report a successful commit even if cancellation races
            // the response. Rust must retire the old search results.
            return reply(200, changed = changed)
        }

        if (op == "entries")
            return nextEntries {
                tree.entries(
                    path,
                    relative,
                    !entry.writable,
                    request["snapshot"]?.jsonPrimitive?.boolean == true,
                )
            }
        return when (op) {
            "transferDownload" -> {
                source =
                    PhoneTransferSource(
                        tree,
                        relative,
                        { owner.transferCache },
                        ::trackInput,
                        ::checkSession,
                    )
                reading = true
                reply(200)
            }
            "transferUpload" -> {
                track(
                    PhoneTransferTarget(
                        tree,
                        relative,
                        { owner.transferCache },
                        ::checkSession,
                        { key, block -> owner.withTargetLock(key, block) },
                        ::guard,
                        ::markChanged,
                    ),
                ) {
                    transferTarget = it
                }
                reply(200)
            }
            "list" -> reply(200, tree.listFolders(path, relative))
            "stat" -> reply(200, fileMetadata(path, !entry.writable, tree.resolve(relative)))
            "read" -> {
                require(relative.isNotEmpty())
                openRead(tree, tree.resolve(relative))
            }
            "write" -> {
                val destination = tree.resolve(relative.dropLast(1))
                checkSession()
                val upload =
                    tree.upload(
                        owner.transferCache,
                        destination,
                        relative.last(),
                        request.getValue("overwrite").jsonPrimitive.boolean,
                        request["expectedVersion"]?.jsonPrimitive?.contentOrNull,
                    )
                track(upload) { output = it }
                reply(200)
            }
            else -> reply(400)
        }.also {
            checkSession()
            if (activeMount != null) owner.updateActivity(session)
        }
    }

    @Synchronized
    private fun <T : AutoCloseable> track(resource: T, register: (T) -> Unit) {
        if (cancelled.get()) {
            resource.close()
            throw SecurityException()
        }
        register(resource)
    }

    private fun trackInput(stream: InputStream) =
        track(stream) {
            input?.close()
            input = it
        }

    private fun openRead(tree: DocumentTree, file: PhoneDocument): ByteArray {
        val descriptor = tree.open(file)
        // The listing may describe a different revision. Read unknown-length pipes to EOF
        // so the provider can also report an error when it closes a reliable pipe.
        trackInput(ParcelFileDescriptor.AutoCloseInputStream(descriptor))
        val stat = statDescriptor(descriptor)
        val version = stat?.let(::fileVersion)
        val size = if (version != null) stat.st_size else descriptor.statSize.takeIf { it >= 0 }
        remaining = size
        return reply(200, body = version, length = size)
    }

    // Rust has resolved the range against this descriptor's size. Position the same
    // stream before the host sends headers so provider failures can still abort the read.
    fun selectRange(start: Long, length: Long): Int =
        try {
            checkSession()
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
            checkSession()
            remaining = length
            200
        } catch (error: Exception) {
            status(error)
        }

    fun read(): ByteArray? {
        val length = remaining
        if (length == 0L) return null
        checkSession()
        if (!reading) {
            reading = true
            owner.updateActivity(session)
        }
        // Keep the smaller buffer for pipes.
        val limit = if (length == null) 64 * 1024 else minOf(length, 256L * 1024).toInt()
        val data = readBuffer ?: ByteArray(limit)
        val count = checkNotNull(input).read(data, 0, limit)
        checkSession()
        if (count < 0 && length == null) {
            // A transfer checks EOF even for empty files. This buffer never went to the caller.
            readBuffer = data
            input?.close()
            input = null
            return null
        }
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
    fun write(chunk: ByteArray): Int =
        try {
            checkSession()
            transferTarget?.write(chunk) ?: checkNotNull(output).stage.append(chunk)
            200
        } catch (error: Exception) {
            if (cancelled.get()) 403 else status(error)
        }

    private fun commitUpload(): ByteArray {
        val upload = synchronized(this) { checkNotNull(output) }
        val version =
            upload.publish(
                ::checkSession,
                { key, block -> owner.withTargetLock(key, block) },
                ::guard,
                ::markChanged,
            )
        return reply(200, version = version, changed = changed)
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
            val resources =
                synchronized(this) {
                    closeEntries()
                    input to output
                }
            try {
                // Close the input before waiting for a transfer walk that can be blocked
                // measuring that same pipe.
                source.use {
                    resources.first.use {
                        resources.second.use { transferTarget?.close() }
                    }
                }
            } catch (_: IOException) {
                // The stream is already closed to the peer.
            }
        }
    }
}
