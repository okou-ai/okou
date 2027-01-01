package ai.okou.android.remotedevices

import android.os.ParcelFileDescriptor
import android.system.OsConstants
import java.io.File
import java.io.FileNotFoundException
import java.nio.file.FileAlreadyExistsException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

/** Publish an incoming tree transfer directly over SAF documents and private cache staging. */
internal class PhoneTreeTarget(
    private val tree: DocumentTree,
    private val relative: List<String>,
    private val cache: () -> File,
    private val checkActive: () -> Unit,
    private val withTargetLock: (String, () -> Unit) -> Unit,
    private val guard: (() -> Unit) -> Unit,
    private val markChanged: () -> Unit,
) : AutoCloseable {
    private class Directory(
        var document: PhoneDocument?,
        val budget: TreeNameBudget = TreeNameBudget(),
        val createdIn: Pair<Directory, String>? = null,
    ) {
        var entries: Map<String, PhoneDocument>? = null
        val names = mutableSetOf<String>()
    }

    private class Target(
        val parent: Directory,
        val name: String,
        val current: PhoneDocument?,
        var basisVersion: String? = null,
    )

    private val parentDocument = tree.resolve(relative.dropLast(1))
    private val base = Directory(parentDocument)
    private val stack = ArrayDeque<Directory>()
    private val files = mutableListOf<Target>()
    private val empty = mutableListOf<Directory>()
    @Volatile private var large: StagedFile? = null
    @Volatile private var data: ByteArray? = null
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

    private fun find(dir: Directory, name: String): PhoneDocument? {
        val parent = dir.document ?: return null
        val entries =
            dir.entries
                ?: tree.transferChildren(parent, budget = dir.budget).also { dir.entries = it }
        return entries[name]
    }

    private fun version(doc: PhoneDocument?): JsonObject? {
        if (doc == null) return null
        if (doc.directory) throw FileOperationFailure(400, "is_directory")
        val size = doc.size
        // SAF timestamps are coarse or absent. Zero sub-second nanoseconds force a digest
        // comparison on a metadata match instead of trusting a false skip.
        val modifiedMs = doc.modifiedAt
        val mtime = if (modifiedMs != null) Math.floorDiv(modifiedMs, 1000L) else 0L
        return buildJsonObject {
            put("dev", 0L)
            put("ino", 0L)
            put("size", size ?: Long.MAX_VALUE)
            put("mtime", mtime)
            put("mtime_ns", 0L)
            put("ctime", 0L)
            put("ctime_ns", 0L)
            put("readable", size != null)
            put("writable", doc.supportsWrite)
            put("singleLink", true)
        }
    }

    @Synchronized
    fun prepare(entries: JsonArray) = buildJsonObject {
        checkActive()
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
                        if (existing == null) Directory(null, parent.budget.child(), parent to name)
                        else if (isRoot && rootDirectory != null) rootDirectory
                        else Directory(existing, parent.budget.child())
                    stack.addLast(dir)
                } else {
                    if (existing?.directory == true) throw FileOperationFailure(400, "is_directory")
                    val existingVersion = version(existing)
                    files.add(Target(parent, name, existing))
                    add(existingVersion ?: JsonNull)
                }
            }
        }
        put("versions", versions)
    }

    fun open(index: Int) =
        ParcelFileDescriptor.AutoCloseInputStream(tree.open(checkNotNull(files[index].current)))

    /** Open the SAF file descriptor for Rust delta reads, transferring ownership via detachFd(). */
    @Synchronized
    fun openBasis(index: Int): Int {
        checkActive()
        val target = files[index]
        val doc = target.current ?: return -1
        val expectedSize = doc.size ?: return -1
        val descriptor =
            try {
                tree.open(doc)
            } catch (_: SecurityException) {
                checkActive()
                return -1
            } catch (_: FileNotFoundException) {
                throw FileOperationFailure(412, "version_mismatch")
            }
        try {
            val stat = statDescriptor(descriptor)
            if (stat == null || !OsConstants.S_ISREG(stat.st_mode)) {
                descriptor.close()
                return -1
            }
            if (stat.st_size != expectedSize) {
                descriptor.close()
                throw FileOperationFailure(412, "version_mismatch")
            }
            val token = fileVersionToken(stat)
            val recorded = target.basisVersion
            if (recorded != null && recorded != token) {
                descriptor.close()
                throw FileOperationFailure(412, "version_mismatch")
            }
            target.basisVersion = token
            checkActive()
            return descriptor.detachFd()
        } catch (failure: Throwable) {
            try {
                descriptor.close()
            } catch (_: Exception) {
                // Best-effort close on failure.
            }
            throw failure
        }
    }

    // Large files (> 8 MiB) stage in private cache so cancelled streams never touch user storage.
    @Synchronized
    fun stage(index: Int) {
        checkActive()
        require(index in files.indices)
        large?.close()
        large = StagedFile(cache())
    }

    @Synchronized
    fun write(chunk: ByteArray) {
        checkActive()
        val stage = large
        if (stage == null) data = chunk else stage.append(chunk)
    }

    private fun ensureDirectory(dir: Directory): PhoneDocument {
        dir.document?.let {
            return it
        }
        val (parent, name) = checkNotNull(dir.createdIn)
        val parentDoc = ensureDirectory(parent)
        var resolved: PhoneDocument? = null
        guard {
            try {
                resolved = tree.createDocument(parentDoc, name, directory = true)
                markChanged()
            } catch (exists: FileAlreadyExistsException) {
                val existing = tree.child(parentDoc, name) ?: throw exists
                if (!existing.directory) throw FileOperationFailure(400, "not_directory")
                resolved = existing
            }
        }
        return checkNotNull(resolved).also { dir.document = it }
    }

    private fun publishEmptyDirectories() {
        for (dir in empty) {
            checkActive()
            val existing = dir.document
            if (existing != null) {
                val current = tree.existingDocument(existing.uri)
                if (current == null || !current.directory)
                    throw FileOperationFailure(409, "directory_changed")
            }
        }
        for (dir in empty) {
            if (dir.createdIn == null) continue
            ensureDirectory(dir)
        }
        empty.clear()
    }

    private fun queryExisting(doc: PhoneDocument, name: String): PhoneDocument? =
        tree.existingDocument(doc.uri)?.takeIf { it.name == name }

    private fun verifyUnchanged(target: Target) {
        val expected = target.current ?: throw FileOperationFailure(412, "version_mismatch")
        val current = queryExisting(expected, target.name)
        if (current == null || current.directory)
            throw FileOperationFailure(412, "version_mismatch")
        val expectedToken = target.basisVersion
        if (expectedToken != null) {
            val actualToken =
                try {
                    tree.open(current).use(::readFileVersion)
                } catch (_: FileNotFoundException) {
                    throw FileOperationFailure(412, "version_mismatch")
                }
            if (actualToken != expectedToken) throw FileOperationFailure(412, "version_mismatch")
        } else if (current.size != expected.size || current.modifiedAt != expected.modifiedAt) {
            throw FileOperationFailure(412, "version_mismatch")
        }
    }

    fun publish(request: JsonObject) {
        checkActive()
        val copies = request.getValue("copies").jsonArray
        val skips = request.getValue("skips").jsonArray
        val touches = request.getValue("touches").jsonArray
        val last = request.getValue("last").jsonPrimitive.boolean
        val stage = large
        val packed = data
        try {
            // A skip or unchanged touch is valid only while the original revision is still present.
            for (index in skips) {
                checkActive()
                val target = files[index.jsonPrimitive.int]
                if (target.current != null) verifyUnchanged(target)
            }
            if (last) publishEmptyDirectories()
            for (index in touches) {
                checkActive()
                // SAF cannot reliably set COLUMN_LAST_MODIFIED; verify unchanged and skip rewrite.
                verifyUnchanged(files[index.jsonPrimitive.int])
            }
            var offset = 0
            for (copy in copies) {
                checkActive()
                val fields = copy.jsonArray
                val target = files[fields[0].jsonPrimitive.int]
                val size = fields[1].jsonPrimitive.long
                require(size >= 0)
                val count = if (stage == null) Math.toIntExact(size) else 0
                val overwrite = fields[2].jsonPrimitive.contentOrNull != null
                val parentDoc = ensureDirectory(target.parent)
                withTargetLock("${parentDoc.uri}:${target.name}") {
                    var descriptor: ParcelFileDescriptor? = null
                    guard {
                        if (!overwrite) {
                            val created =
                                tree.createDocument(parentDoc, target.name, directory = false)
                            markChanged()
                            descriptor = tree.openWrite(created.uri, "wt")
                        } else {
                            val expected =
                                target.current
                                    ?: throw FileOperationFailure(412, "version_mismatch")
                            val existing =
                                queryExisting(expected, target.name)
                                    ?: throw FileOperationFailure(412, "version_mismatch")
                            if (existing.directory) throw FileOperationFailure(400, "is_directory")
                            if (!existing.supportsWrite) throw SecurityException()
                            val expectedToken = target.basisVersion
                            if (expectedToken != null) {
                                val rw = tree.openWrite(existing.uri, "rw")
                                try {
                                    if (readFileVersion(rw) != expectedToken)
                                        throw FileOperationFailure(412, "version_mismatch")
                                    truncateDescriptor(rw)
                                    markChanged()
                                    descriptor = rw
                                } catch (error: Throwable) {
                                    try {
                                        rw.close()
                                    } catch (_: Exception) {
                                        // Best-effort close on failure.
                                    }
                                    throw error
                                }
                            } else {
                                if (
                                    existing.size != expected.size ||
                                        existing.modifiedAt != expected.modifiedAt
                                )
                                    throw FileOperationFailure(412, "version_mismatch")
                                descriptor = tree.openWrite(existing.uri, "wt")
                                markChanged()
                            }
                        }
                    }
                    checkNotNull(descriptor).use { out ->
                        if (stage != null) stage.copyTo(out, checkActive)
                        else
                            writeBytesToDescriptor(
                                out,
                                checkNotNull(packed),
                                offset,
                                count,
                                checkActive,
                            )
                    }
                }
                if (stage == null) offset += count
            }
            if (last) files.clear()
        } finally {
            stage?.close()
            large = null
            data = null
        }
    }

    override fun close() {
        val stage = large
        large = null
        data = null
        stage?.close()
    }
}
