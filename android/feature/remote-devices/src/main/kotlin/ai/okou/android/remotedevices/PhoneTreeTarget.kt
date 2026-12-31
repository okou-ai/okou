package ai.okou.android.remotedevices

import android.os.ParcelFileDescriptor
import android.system.OsConstants
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.time.Instant
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

/** Names come from the manifest. Only SAF-resolved, pinned local directories can publish. */
internal class PhoneTreeTarget(
    private val tree: DocumentTree,
    private val relative: List<String>,
    private val checkActive: () -> Unit,
    private val commit: (() -> Unit) -> Unit,
) : AutoCloseable {
    private class Directory(
        var document: PhoneDocument?,
        val budget: TreeNameBudget = TreeNameBudget(),
    ) {
        var identity: Pair<Long, Long>? = null
        var entries: Map<String, PhoneDocument>? = null
        val names = mutableSetOf<String>()
    }

    private class Target(
        val parent: Directory,
        val name: String,
        val current: PhoneDocument?,
        val version: JsonObject?,
        val time: FileTime,
    )

    private val parentDocument = tree.resolve(relative.dropLast(1))
    private val base = Directory(parentDocument)
    private val stack = ArrayDeque<Directory>()
    private val files = mutableListOf<Target>()
    private val missing = mutableMapOf<Directory, Pair<Directory, String>>()
    private val empty = mutableListOf<Directory>()
    private var current: Directory? = null
    private var pinned: PhoneDirectory? = null
    private var large: PhoneUpload? = null
    private var data: ByteArray? = null
    private var first = true
    // Only one name is needed outside the offered tree. Do not index the entire parent.
    private val root =
        if (relative.isEmpty()) parentDocument
        else {
            val name = relative.last()
            tree.transferChildren(parentDocument, setOf(name))[name]
        }
    private val rootDirectory =
        if (root?.directory == true) {
            if (relative.isEmpty()) base else Directory(root)
        } else null

    private fun pin(dir: Directory): PhoneDirectory {
        if (dir === current) return checkNotNull(pinned)
        release()
        val handle =
            tree.localDirectory(checkNotNull(dir.document)) ?: throw FileOperationFailure(501)
        if (dir.identity != null && dir.identity != handle.identity) {
            handle.close()
            throw FileOperationFailure(409, "directory_changed")
        }
        dir.identity = handle.identity
        pinned = handle
        current = dir
        return handle
    }

    private fun release() {
        current = null
        pinned?.close()
        pinned = null
    }

    private fun find(dir: Directory, name: String): PhoneDocument? {
        val parent = dir.document ?: return null
        val entries =
            dir.entries
                ?: tree.transferChildren(parent, budget = dir.budget).also { dir.entries = it }
        return entries[name]
    }

    private fun version(dir: Directory, name: String, doc: PhoneDocument?): JsonObject? {
        if (dir.document == null) return null
        val target = File(pin(dir).path, name)
        val stat =
            tree.inspectDestination(doc, target, PhoneMove.Upload(doc != null, null)) ?: return null
        val version = fileVersion(stat) ?: throw FileOperationFailure(501)
        val readBits = OsConstants.S_IRUSR or OsConstants.S_IRGRP or OsConstants.S_IROTH
        val writeBits = OsConstants.S_IWUSR or OsConstants.S_IWGRP or OsConstants.S_IWOTH
        return buildJsonObject {
            for ((key, value) in version) put(key, value)
            put("readable", stat.st_mode and readBits != 0)
            put("writable", doc?.supportsWrite == true && stat.st_mode and writeBits != 0)
            put("singleLink", stat.st_nlink == 1L)
        }
    }

    // Bind the root identity before waiting for the first offer.
    private val initial =
        try {
            if (rootDirectory != null) {
                pin(rootDirectory)
                null
            } else version(base, relative.last(), root)
        } finally {
            release()
        }

    @Synchronized
    fun prepare(entries: JsonArray) = buildJsonObject {
        val versions = buildJsonArray {
            for (entry in entries) {
                checkActive()
                if (entry is JsonPrimitive) {
                    // A pending file still needs its parent, but no further sibling lookups.
                    val closed = stack.removeLast()
                    if (closed.names.isEmpty()) empty.add(closed)
                    closed.entries = null
                    closed.names.clear()
                    continue
                }
                val directory = "directory" in entry.jsonObject
                val row =
                    entry.jsonObject.getValue(if (directory) "directory" else "file").jsonArray
                val offered = row[0].jsonPrimitive.content
                val parent = stack.lastOrNull() ?: base
                val isRoot = first
                first = false
                val name =
                    if (isRoot) {
                        require(offered.isEmpty())
                        relative.lastOrNull().orEmpty()
                    } else {
                        require(
                            validFileName(offered) &&
                                relative.size + stack.size < MaxPhonePathDepth,
                        )
                        if (!parent.names.add(offered)) throw AmbiguousDocument()
                        parent.budget.retain(offered)
                        offered
                    }
                val existing = if (isRoot) root else find(parent, name)
                if (directory) {
                    if (existing?.directory == false)
                        throw FileOperationFailure(400, "not_directory")
                    val dir =
                        if (isRoot && rootDirectory != null) rootDirectory
                        else Directory(existing, parent.budget.child())
                    if (existing == null) missing[dir] = parent to name else pin(dir)
                    stack.addLast(dir)
                } else {
                    if (existing?.directory == true) throw FileOperationFailure(400, "is_directory")
                    val version = if (isRoot) initial else version(parent, name, existing)
                    val attrs = row[1].jsonArray
                    val time =
                        FileTime.from(
                            Instant.ofEpochSecond(
                                attrs[1].jsonPrimitive.long,
                                attrs[2].jsonPrimitive.long,
                            ),
                        )
                    files.add(Target(parent, name, existing, version, time))
                    add(version ?: JsonNull)
                }
            }
        }
        put("versions", versions)
    }

    fun open(index: Int) =
        ParcelFileDescriptor.AutoCloseInputStream(tree.open(checkNotNull(files[index].current)))

    // Only a large file needs a stage while waiting for commit. Its final parent can
    // still be absent, so keep it on the same mount in the existing root parent.
    @Synchronized
    fun stage(index: Int) {
        checkActive()
        val anchor = pin(rootDirectory ?: base)
        val write = AtomicPhoneWrite(File(anchor.path, files[index].name))
        large = PhoneUpload(anchor, write, PhoneMove.Upload(false, null))
        current = null
        pinned = null
    }

    @Synchronized
    fun basis(index: Int): JsonObject {
        checkActive()
        val file = files[index]
        requireNotNull(file.version)
        return buildJsonObject { put("path", File(pin(file.parent).path, file.name).path) }
    }

    @Synchronized
    fun write(chunk: ByteArray) {
        checkActive()
        val stage = large
        if (stage == null) data = chunk else stage.write.append(chunk)
    }

    private fun publishDirectories(copies: JsonArray, last: Boolean) {
        if (missing.isEmpty() && (!last || empty.isEmpty())) return
        // One offer can span several commits. Follow only this batch's missing ancestors,
        // grouping siblings so each changed parent needs just one SAF lookup.
        val groups = linkedMapOf<Directory, MutableMap<String, Directory>>()
        fun include(dir: Directory) {
            val (parent, name) = missing.remove(dir) ?: return
            include(parent)
            groups.getOrPut(parent) { linkedMapOf() }[name] = dir
        }
        if (last) {
            for (dir in empty) {
                checkActive()
                if (dir.document == null) include(dir) else pin(dir).verifyLocation()
            }
            empty.clear()
        }
        for (copy in copies) {
            if (missing.isEmpty()) break
            include(files[copy.jsonArray[0].jsonPrimitive.int].parent)
        }
        for ((parent, children) in groups) {
            val handle = pin(parent)
            for (name in children.keys) {
                commit {
                    handle.verifyLocation()
                    Files.createDirectory(File(handle.path, name).toPath())
                }
            }
            // Resolve opaque IDs once for all new siblings, including empty directories.
            val document = checkNotNull(parent.document)
            val entries = tree.transferChildren(document, children.keys)
            for ((name, child) in children) {
                child.document =
                    entries[name]?.takeIf { it.directory } ?: throw IncompleteDirectory()
            }
        }
    }

    @Synchronized
    fun publish(copies: JsonArray, skips: JsonArray, touches: JsonArray, last: Boolean) {
        checkActive()
        // A retained descriptor still resolves the old children after a directory move.
        // Reopened parents compare identities in pin(). Writes verify location at publication.
        if (skips.isNotEmpty()) pinned?.verifyLocation()
        // A skip is valid only while the original local revision is still present.
        for (index in skips) {
            val target = files[index.jsonPrimitive.int]
            if (
                target.version != null &&
                    version(target.parent, target.name, target.current) != target.version
            )
                throw FileOperationFailure(412)
        }
        publishDirectories(copies, last)
        for (index in touches) {
            val target = files[index.jsonPrimitive.int]
            val parent = pin(target.parent)
            val path = File(parent.path, target.name).path.encodeToByteArray()
            val expected = checkNotNull(target.version).toString().encodeToByteArray()
            val time = target.time.toInstant()
            commit {
                parent.verifyLocation()
                val status = NodeTransport.touchFile(path, expected, time.epochSecond, time.nano)
                if (status != 204) throw FileOperationFailure(status)
            }
        }
        val stage = large
        var offset = 0
        for (copy in copies) {
            checkActive()
            val fields = copy.jsonArray
            val target = files[fields[0].jsonPrimitive.int]
            val expected = fields[2].jsonPrimitive.contentOrNull
            val mode = PhoneMove.Upload(expected != null, expected)
            val parent = pin(target.parent)
            val destination = File(parent.path, target.name)
            (stage?.write ?: AtomicPhoneWrite(destination)).use { write ->
                if (stage == null) {
                    val count = fields[1].jsonPrimitive.int
                    write.append(checkNotNull(data), offset, count)
                    offset += count
                }
                write.finish(target.time)
                commit {
                    stage?.directory?.verifyLocation()
                    parent.verifyLocation()
                    write.commit { source, _ ->
                        val _ = parent.move(source, destination, mode)
                    }
                }
            }
        }
        data = null
        large?.close()
        large = null
        release()
        if (last) files.clear()
    }

    @Synchronized
    override fun close() {
        release()
        large?.close()
        data = null
    }
}
