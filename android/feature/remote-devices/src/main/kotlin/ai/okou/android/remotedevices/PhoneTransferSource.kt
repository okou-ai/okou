package ai.okou.android.remotedevices

import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** One depth-first SAF walk. File indices live only until the next manifest window. */
internal class PhoneTransferSource(
    private val tree: DocumentTree,
    private val relative: List<String>,
    private val cache: () -> File,
    private val track: (InputStream) -> Unit,
    private val checkActive: () -> Unit,
) : AutoCloseable {
    private val root = tree.resolve(relative)
    private val pending = sequence<PhoneDocument?> { walk(root, relative.size + 1) }.iterator()
    private val files = mutableListOf<PhoneDocument>()
    private var measured: FileChannel? = null
    private var started = false
    private var next: PhoneDocument? = root

    private suspend fun SequenceScope<PhoneDocument?>.walk(
        parent: PhoneDocument,
        depth: Int,
        budget: TransferNameBudget = TransferNameBudget(),
    ) {
        if (!parent.directory) return
        for (child in tree.transferChildren(parent, budget = budget).values) {
            checkActive()
            if (!validFileName(child.name) || depth >= MaxPhonePathDepth)
                throw FileOperationFailure(400)
            yield(child)
            if (child.directory) walk(child, depth + 1, budget.child())
        }
        yield(null) // leave
    }

    // A pipe may have neither a stat size nor a listed size. The manifest needs an
    // exact count. Measure only that stream, keeping one unlinked file per request.
    private fun size(file: PhoneDocument): Long {
        file.size?.let {
            return it
        }
        val descriptor = tree.open(file)
        ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { stream ->
            descriptor.statSize
                .takeIf { it >= 0 }
                ?.let {
                    return it
                }
            track(stream)
            val path = Files.createTempFile(cache().toPath(), "transfer", null)
            val channel =
                FileChannel.open(
                    path,
                    StandardOpenOption.READ,
                    StandardOpenOption.WRITE,
                    StandardOpenOption.DELETE_ON_CLOSE,
                )
            measured = channel
            val output = Channels.newOutputStream(channel)
            val buffer = ByteArray(64 * 1024)
            while (true) {
                checkActive()
                val count = stream.read(buffer)
                if (count == -1) break
                if (count == 0) throw IncompleteDirectory()
                output.write(buffer, 0, count)
            }
            return channel.size()
        }
    }

    @Synchronized
    fun nextWindow() = buildJsonObject {
        checkActive()
        close()
        files.clear()
        val entries = mutableListOf<JsonElement>()
        // Short frames end a window. Reserve enough room for JSON escapes and attributes.
        var budget = 64 * 1024
        // A short frame is one payload batch. Never look ahead into a pipe
        // while an earlier batch is still waiting to be sent.
        var remaining = 8L * 1024 * 1024
        var done = false
        while (entries.size < 255 && measured == null) {
            val file = next
            if (
                file != null &&
                    !file.directory &&
                    files.isNotEmpty() &&
                    (file.size == null || file.size > remaining)
            )
                break
            val name = if (started) file?.name.orEmpty() else ""
            val cost = 96 + 6 * name.length
            if (cost > budget) {
                if (entries.isEmpty()) throw FileOperationFailure(400)
                break
            }
            budget -= cost
            started = true
            if (file == null) entries.add(JsonPrimitive("leave"))
            else {
                val length = if (file.directory) 0L else size(file)
                if (!file.directory) {
                    files.add(file)
                    remaining -= length
                }
                // SAF timestamps are coarse or absent. Whole seconds force a digest
                // comparison on a metadata match instead of trusting a false skip.
                val attrs = buildJsonArray {
                    add(length)
                    add((file.modifiedAt ?: 0L) / 1000)
                    add(0)
                    add(if (file.directory) 493 else 420)
                }
                entries.add(
                    buildJsonObject {
                        put(
                            if (file.directory) "directory" else "file",
                            buildJsonArray {
                                add(name)
                                add(attrs)
                            },
                        )
                    },
                )
            }
            if (!pending.hasNext()) {
                done = true
                break
            }
            next = pending.next()
        }
        put("entries", JsonArray(entries))
        put("done", done)
    }

    @Synchronized
    fun open(index: Int): InputStream {
        checkActive()
        if (index == files.lastIndex)
            measured?.let {
                // The peer can request a digest followed by a copy of this same stream.
                return object : FilterInputStream(Channels.newInputStream(it.position(0))) {
                    override fun close() = Unit
                }
            }
        return ParcelFileDescriptor.AutoCloseInputStream(tree.open(files[index]))
    }

    @Synchronized
    override fun close() {
        measured?.close()
        measured = null
    }
}
