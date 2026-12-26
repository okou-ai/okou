package ai.okou.android.remotedevices

import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.annotation.Keep
import java.io.EOFException
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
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
    range: String? = null,
): ByteArray = buildJsonObject {
    put("status", status)
    if (body != null) put("body", body)
    if (length != null) put("length", length)
    if (range != null) put("range", range)
}
    .toString()
    .encodeToByteArray()

private fun status(error: Exception) =
    when (error) {
        is SecurityException -> 403
        is FileNotFoundException -> 404
        is AmbiguousDocument -> 409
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

internal fun phoneRange(value: String, size: Long): LongRange? {
    if (size <= 0 || !value.startsWith("bytes=")) return null
    val spec = value.removePrefix("bytes=")
    if ('-' !in spec) return null
    // Match the node's unsigned byte positions. Clip before converting to signed file offsets.
    fun parse(raw: String): Long? {
        if (raw.any { it !in '0'..'9' }) return null
        return raw.toULongOrNull()?.coerceAtMost(size.toULong())?.toLong()
    }
    val left = spec.substringBefore('-').trim()
    val right = spec.substringAfter('-').trim()
    val start =
        if (left.isEmpty()) size - (parse(right) ?: return null) else parse(left) ?: return null
    val end =
        if (left.isEmpty() || right.isEmpty()) size - 1
        else (parse(right) ?: return null).coerceAtMost(size - 1)
    return if (start <= end) start..end else null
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

    @Volatile private var input: InputStream? = null
    @Volatile private var output: PhoneUpload? = null
    @Volatile private var homeMounts: Set<String>? = null
    private var remaining: Long? = null
    private var parent = emptyList<String>()

    // All mounted requests need revocation, but only open streams show transfer activity.
    val activeMount: String?
        get() = if (input != null || output != null) mount else null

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
        if (
            owner.resolver.persistedUriPermissions.none {
                it.uri == entry.folder.uri &&
                    it.isReadPermission &&
                    (!writing || it.isWritePermission)
            }
        )
            throw SecurityException()
        return entry
    }

    private fun readableRoots(): List<PhoneFolder> {
        val allowed =
            owner.resolver.persistedUriPermissions
                .filter { it.isReadPermission }
                .map { it.uri }
                .toSet()
        return selectedFolders().filter { it.visible && it.folder.uri in allowed }.map { it.folder }
    }

    private fun treeFor(folder: PhoneFolder) = DocumentTree(owner.resolver, folder.uri, signal)

    private fun browseHome(op: String, request: JsonObject): ByteArray {
        if (op != "list" && op != "search") throw SecurityException()
        val roots = readableRoots()
        val mounts = roots.map { it.mount }.toSet()
        homeMounts = mounts
        checkSelection(owner.state.value)
        checkSession()
        if (op == "list") {
            return reply(200, directoryListing("/", roots.map { it.name to "/" + it.mount }, false))
        }
        val result =
            searchFolders(
                roots.map { SearchDirectory(treeFor(it), it) },
                emptyList(),
                request,
                ::checkSession,
            )
        if (!readableRoots().map { it.mount }.toSet().containsAll(mounts)) throw SecurityException()
        return reply(200, result)
    }

    fun begin(bytes: ByteArray): ByteArray =
        try {
            val request = Json.parseToJsonElement(bytes.decodeToString()).jsonObject
            val parts = phonePath(request.getValue("path").jsonPrimitive.content)
            val op = request.getValue("op").jsonPrimitive.content
            checkSession()
            val result =
                if (parts.isEmpty()) browseHome(op, request)
                else {
                    writing = op == "write"
                    mount = parts.first()
                    val entry = checkGrant()
                    val tree = treeFor(entry.folder)
                    val relative = parts.drop(1)
                    when (op) {
                        "list" ->
                            reply(200, tree.listFolders("/" + parts.joinToString("/"), relative))
                        "search" ->
                            reply(
                                200,
                                searchFolders(
                                    listOf(SearchDirectory(tree)),
                                    relative,
                                    request,
                                    ::checkSession,
                                ),
                            )
                        "read" -> {
                            require(relative.isNotEmpty())
                            val file = tree.resolve(relative)
                            val range = request["range"]?.jsonPrimitive?.contentOrNull
                            openRead(tree, file, range)
                        }
                        "write" -> {
                            require(relative.isNotEmpty())
                            parent = relative.dropLast(1)
                            val destination = tree.resolve(parent)
                            checkGrant()
                            val upload = tree.upload(destination, relative.last())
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
                    }.also { checkGrant() }
                }
            checkSession()
            if (activeMount != null) owner.updateActivity(session)
            result
        } catch (error: Exception) {
            reply(status(error))
        }

    private fun openRead(tree: DocumentTree, file: PhoneDocument, range: String?): ByteArray {
        val descriptor = tree.open(file)
        // The listing may describe a different revision. Read unknown-length pipes to EOF
        // so the provider can also report an error when it closes a reliable pipe.
        val size = descriptor.statSize.takeIf { it >= 0 }
        val span = if (range != null && size != null) phoneRange(range, size) else null
        if (range != null && span == null) {
            descriptor.close()
            return reply(416, range = size?.let { "bytes */$it" })
        }
        val stream = ParcelFileDescriptor.AutoCloseInputStream(descriptor)
        synchronized(this) {
            if (cancelled.get()) {
                stream.close()
                throw SecurityException()
            }
            input = stream
        }
        if (span == null) {
            remaining = size
            return reply(200, length = size)
        }
        var offset = span.first
        while (offset > 0) {
            checkSession()
            val skipped = stream.skip(offset)
            if (skipped <= 0) {
                if (stream.read() == -1) throw EOFException()
                offset--
            } else offset -= skipped
        }
        remaining = span.last - span.first + 1
        return reply(206, length = remaining, range = "bytes ${span.first}-${span.last}/$size")
    }

    fun read(): ByteArray? {
        val length = remaining
        if (length == 0L) return null
        checkGrant()
        val data = ByteArray(minOf(65536L, length ?: Long.MAX_VALUE).toInt())
        val count = checkNotNull(input).read(data)
        checkGrant()
        if (count < 0 && length == null) return null
        if (count <= 0) throw EOFException()
        if (length != null) remaining = length - count
        return if (count == data.size) data else data.copyOf(count)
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
                checkGrant()
                synchronized(owner.commitLock) {
                    access()
                    upload.write.commit()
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
