package ai.okou.android.remotedevices

import android.content.ContentResolver
import android.content.Intent
import android.content.UriPermission
import android.content.pm.ProviderInfo
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsProvider
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import java.io.File
import java.io.FileDescriptor
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.nio.file.Files
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.util.ReflectionHelpers.ClassParameter

@Implements(ContentResolver::class)
class CountingDocumentResolver : ShadowContentResolver() {
    var queries = 0
    var afterRelease: ((Uri, Int) -> Unit)? = null

    @Implementation
    override fun getPersistedUriPermissions(): List<UriPermission> {
        queries++
        return super.getPersistedUriPermissions()
    }

    @Implementation
    override fun releasePersistableUriPermission(uri: Uri, modeFlags: Int) {
        super.releasePersistableUriPermission(uri, modeFlags)
        afterRelease?.invoke(uri, modeFlags)
    }
}

@Implements(Os::class)
class ControlledFstatOs {
    companion object {
        var nextStat: (() -> StructStat)? = null

        @JvmStatic
        @Implementation
        fun fstat(fd: FileDescriptor): StructStat =
            nextStat?.invoke()
                ?: Shadow.directlyOn(
                    Os::class.java,
                    "fstat",
                    ClassParameter.from(FileDescriptor::class.java, fd),
                )

        @JvmStatic
        @Implementation
        fun ftruncate(fd: FileDescriptor, length: Long) {
            FileOutputStream(fd).channel.truncate(length)
        }

        @JvmStatic
        @Implementation
        fun lseek(fd: FileDescriptor, offset: Long, whence: Int): Long {
            require(whence == OsConstants.SEEK_SET)
            return FileOutputStream(fd).channel.position(offset).position()
        }
    }
}

internal abstract class PhoneFileFixture {
    protected val context = RuntimeEnvironment.getApplication()
    protected val authority = "example.documents"
    protected val localAuthority = "com.android.externalstorage.documents"
    protected val tree = DocumentsContract.buildTreeDocumentUri(authority, "r")
    protected val flags =
        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION

    protected var documentQueries = 0
    protected var extraRows = 0
    protected var rootFiles = 0
    protected var loadingDirectory: String? = null
    protected var duplicate = false
    protected var secondName = "Projects"
    protected var rootSupportsCreate = true
    protected var appendMimeExtension: String? = null
    protected var rejectRename = false
    protected var rejectRwOpen = false
    protected var allowDetachFd = false
    protected var onRootQuery: (() -> Unit)? = null
    protected var onDocumentQuery: ((String) -> Unit)? = null
    protected var afterLocalListing: (MatrixCursor.(File) -> Unit)? = null
    protected var onChildCheck: ((String) -> Unit)? = null
    protected var onBeforeCreate: ((File, String) -> Unit)? = null
    protected var onBeforeDelete: ((File) -> Unit)? = null
    protected var onBeforeRename: ((File, String) -> Unit)? = null

    protected var childCursor: (String, Array<out String>) -> MatrixCursor = { _, columns ->
        MatrixCursor(columns)
    }

    private fun disambiguateName(parent: File, requested: String): String {
        if (!parent.resolve(requested).exists()) return requested
        val dot = requested.lastIndexOf('.')
        val stem = if (dot > 0) requested.substring(0, dot) else requested
        val ext = if (dot > 0) requested.substring(dot) else ""
        var n = 1
        while (true) {
            val candidate = "$stem ($n)$ext"
            if (!parent.resolve(candidate).exists()) return candidate
            n++
        }
    }

    protected fun installProvider(
        listedSize: Long? = null,
        subfolders: Map<String, String> = emptyMap(),
        siblings: List<Pair<String, String>> = emptyList(),
        siblingParent: String = "r",
        ignore: File? = null,
        localRoot: File? = null,
        otherRoot: File? = null,
    ) {
        val providerAuthority = if (localRoot == null) authority else localAuthority
        val note = File(context.cacheDir, "note.txt").apply { writeText("hello") }
        val provider =
            object : DocumentsProvider() {
                private fun backingFile(documentId: String): File? {
                    val rootKey = documentId.substringBefore('/')
                    val base =
                        when (rootKey) {
                            "r" -> localRoot
                            "second" -> otherRoot
                            else -> null
                        } ?: return null
                    val rel = documentId.substringAfter('/', "")
                    return if (rel.isEmpty()) base else base.resolve(rel)
                }

                private fun MatrixCursor.addBackingRow(id: String, file: File) {
                    val name =
                        when (id) {
                            "r" -> "Projects"
                            "second" -> secondName
                            else -> file.name
                        }
                    val dir = file.isDirectory
                    val docFlags =
                        if (id == "r" || id == "second") {
                            if (rootSupportsCreate) Document.FLAG_DIR_SUPPORTS_CREATE else 0
                        } else {
                            (if (file.name == "fixed.txt") 0 else Document.FLAG_SUPPORTS_WRITE) or
                                (if (rejectRename) 0 else Document.FLAG_SUPPORTS_RENAME) or
                                (if (dir) Document.FLAG_DIR_SUPPORTS_CREATE else 0) or
                                Document.FLAG_SUPPORTS_MOVE or
                                Document.FLAG_SUPPORTS_DELETE
                        }
                    newRow()
                        .add(Document.COLUMN_DOCUMENT_ID, id)
                        .add(Document.COLUMN_DISPLAY_NAME, name)
                        .add(
                            Document.COLUMN_MIME_TYPE,
                            if (dir) Document.MIME_TYPE_DIR else "text/plain",
                        )
                        .add(Document.COLUMN_FLAGS, docFlags)
                        .add(Document.COLUMN_SIZE, if (dir) null else file.length())
                        .add(Document.COLUMN_LAST_MODIFIED, file.lastModified())
                }

                override fun onCreate() = true

                override fun queryRoots(projection: Array<out String>?) =
                    MatrixCursor(requireNotNull(projection))

                override fun isChildDocument(
                    parentDocumentId: String,
                    documentId: String,
                ): Boolean {
                    onChildCheck?.invoke(documentId)
                    return when (parentDocumentId) {
                        "r" ->
                            localRoot != null && documentId.startsWith("r/") ||
                                documentId in listOf("sub", "file", "ignore") ||
                                documentId in subfolders.values ||
                                documentId.startsWith("sibling")
                        "second" ->
                            documentId == "other" ||
                                otherRoot != null && documentId.startsWith("second/")
                        "sub" -> documentId == "file"
                        else -> documentId.startsWith("$parentDocumentId/")
                    }
                }

                private fun MatrixCursor.document(id: String) {
                    val backed = backingFile(id)
                    if (backed != null) {
                        if (!backed.exists()) throw FileNotFoundException(id)
                        addBackingRow(id, backed)
                        return
                    }
                    val name =
                        when (id) {
                            "r" -> "Projects"
                            "second" -> secondName
                            "sub" -> "Reports"
                            "file" -> "note.txt"
                            "ignore" -> ".gitignore"
                            "other" -> "note.pdf"
                            in subfolders.values -> id
                            else -> throw FileNotFoundException()
                        }
                    newRow()
                        .add(Document.COLUMN_DOCUMENT_ID, id)
                        .add(Document.COLUMN_DISPLAY_NAME, name)
                        .add(
                            Document.COLUMN_MIME_TYPE,
                            when (id) {
                                "file",
                                "ignore" -> "text/plain"
                                "other" -> "application/pdf"
                                else -> Document.MIME_TYPE_DIR
                            },
                        )
                        .add(
                            Document.COLUMN_FLAGS,
                            if (id == "file") Document.FLAG_SUPPORTS_WRITE
                            else if (rootSupportsCreate) Document.FLAG_DIR_SUPPORTS_CREATE else 0,
                        )
                        .add(
                            Document.COLUMN_SIZE,
                            if (id == "file") listedSize ?: note.length() else null,
                        )
                        .add(Document.COLUMN_LAST_MODIFIED, if (id == "file") 0L else null)
                }

                override fun queryDocument(
                    documentId: String,
                    projection: Array<out String>?,
                ): MatrixCursor {
                    documentQueries++
                    onDocumentQuery?.invoke(documentId)
                    if (documentId == "r") onRootQuery?.invoke()
                    return MatrixCursor(requireNotNull(projection)).apply { document(documentId) }
                }

                override fun queryChildDocuments(
                    parentDocumentId: String,
                    projection: Array<out String>?,
                    sortOrder: String?,
                ) =
                    childCursor(parentDocumentId, requireNotNull(projection)).apply {
                        val parent = backingFile(parentDocumentId)
                        if (parent != null) {
                            if (!parent.isDirectory) throw FileNotFoundException(parentDocumentId)
                            for (child in checkNotNull(parent.listFiles())) {
                                addBackingRow("$parentDocumentId/${child.name}", child)
                            }
                            afterLocalListing?.invoke(this, parent)
                            return@apply
                        }
                        if (parentDocumentId == loadingDirectory)
                            setExtras(
                                Bundle().apply {
                                    putBoolean(DocumentsContract.EXTRA_LOADING, true)
                                },
                            )
                        when (parentDocumentId) {
                            "r" -> {
                                repeat(rootFiles) { index ->
                                    newRow()
                                        .add(Document.COLUMN_DOCUMENT_ID, "photo$index")
                                        .add(Document.COLUMN_DISPLAY_NAME, "photo-$index.jpg")
                                        .add(Document.COLUMN_MIME_TYPE, "image/jpeg")
                                }
                                document("sub")
                            }
                            "second" -> document("other")
                            "sub" -> {
                                repeat(extraRows) { index ->
                                    newRow()
                                        .add(Document.COLUMN_DOCUMENT_ID, "id$index")
                                        .add(Document.COLUMN_DISPLAY_NAME, "other-$index")
                                }
                                document("file")
                                if (duplicate) document("file")
                            }
                        }
                        subfolders[parentDocumentId]?.let { document(it) }
                        if (parentDocumentId == siblingParent) {
                            siblings.forEachIndexed { index, (name, type) ->
                                newRow()
                                    .add(Document.COLUMN_DOCUMENT_ID, "sibling$index")
                                    .add(Document.COLUMN_DISPLAY_NAME, name)
                                    .add(Document.COLUMN_MIME_TYPE, type)
                            }
                        }
                        if (parentDocumentId == "r" && ignore != null) document("ignore")
                    }

                override fun createDocument(
                    parentDocumentId: String,
                    mimeType: String,
                    displayName: String,
                ): String {
                    val parent =
                        backingFile(parentDocumentId) ?: throw UnsupportedOperationException()
                    if (!parent.isDirectory) throw FileNotFoundException(parentDocumentId)
                    onBeforeCreate?.invoke(parent, displayName)
                    val requested =
                        if (
                            mimeType != Document.MIME_TYPE_DIR &&
                                appendMimeExtension != null &&
                                !displayName.contains('.')
                        )
                            displayName + appendMimeExtension
                        else displayName
                    val actualName = disambiguateName(parent, requested)
                    val created = parent.resolve(actualName)
                    if (mimeType == Document.MIME_TYPE_DIR) {
                        if (!created.mkdir()) throw IllegalStateException("Cannot create dir")
                    } else {
                        if (!created.createNewFile())
                            throw IllegalStateException("Cannot create file")
                    }
                    return "$parentDocumentId/$actualName"
                }

                override fun deleteDocument(documentId: String) {
                    val file = backingFile(documentId) ?: throw UnsupportedOperationException()
                    if (!file.exists()) throw FileNotFoundException(documentId)
                    onBeforeDelete?.invoke(file)
                    // Match AOSP ExternalStorageProvider: deleteDocument recursively removes dirs.
                    if (!file.deleteRecursively())
                        throw IllegalStateException("Cannot delete $documentId")
                }

                override fun renameDocument(documentId: String, displayName: String): String {
                    if (rejectRename) throw UnsupportedOperationException()
                    val file = backingFile(documentId) ?: throw UnsupportedOperationException()
                    if (!file.exists()) throw FileNotFoundException(documentId)
                    onBeforeRename?.invoke(file, displayName)
                    val parent = checkNotNull(file.parentFile)
                    val actualName = disambiguateName(parent, displayName)
                    val target = parent.resolve(actualName)
                    if (!file.renameTo(target)) throw IllegalStateException("Cannot rename")
                    val parentId = documentId.substringBeforeLast('/')
                    return "$parentId/$actualName"
                }

                override fun moveDocument(
                    sourceDocumentId: String,
                    sourceParentDocumentId: String,
                    targetParentDocumentId: String,
                ): String {
                    if (
                        sourceDocumentId.substringBefore('/') !=
                            targetParentDocumentId.substringBefore('/')
                    )
                        throw UnsupportedOperationException()
                    val source =
                        backingFile(sourceDocumentId) ?: throw UnsupportedOperationException()
                    val targetParent =
                        backingFile(targetParentDocumentId) ?: throw UnsupportedOperationException()
                    if (!source.exists() || !targetParent.isDirectory) throw FileNotFoundException()
                    if (
                        targetParent.canonicalPath == source.canonicalPath ||
                            targetParent.canonicalPath.startsWith(
                                source.canonicalPath + File.separator,
                            )
                    )
                        throw IllegalArgumentException("Cannot move into self")
                    val actualName = disambiguateName(targetParent, source.name)
                    val destination = targetParent.resolve(actualName)
                    if (!source.renameTo(destination)) throw IllegalStateException("Cannot move")
                    return "$targetParentDocumentId/$actualName"
                }

                override fun openDocument(
                    documentId: String,
                    mode: String,
                    signal: CancellationSignal?,
                ): ParcelFileDescriptor {
                    val backed = backingFile(documentId)
                    if (backed != null) {
                        if (!backed.exists() || backed.isDirectory)
                            throw FileNotFoundException(documentId)
                        if (mode == "rw" && rejectRwOpen) throw UnsupportedOperationException()
                        val pfdMode =
                            when (mode) {
                                "r" -> ParcelFileDescriptor.MODE_READ_ONLY
                                "w" -> ParcelFileDescriptor.MODE_WRITE_ONLY
                                "wt" ->
                                    ParcelFileDescriptor.MODE_WRITE_ONLY or
                                        ParcelFileDescriptor.MODE_TRUNCATE
                                "rw" -> ParcelFileDescriptor.MODE_READ_WRITE
                                else -> throw IllegalArgumentException("Unsupported mode $mode")
                            }
                        val pfd = ParcelFileDescriptor.open(backed, pfdMode)
                        if (!allowDetachFd || mode != "r") return pfd
                        return object : ParcelFileDescriptor(pfd) {
                            override fun detachFd(): Int {
                                close()
                                return 0
                            }
                        }
                    }
                    assertEquals("r", mode)
                    val file =
                        when (documentId) {
                            "file" -> note
                            "ignore" -> checkNotNull(ignore)
                            else -> throw FileNotFoundException()
                        }
                    return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                }
            }
        provider.attachInfo(
            context,
            ProviderInfo().apply {
                authority = providerAuthority
                exported = true
                grantUriPermissions = true
                readPermission = "android.permission.MANAGE_DOCUMENTS"
                writePermission = readPermission
            },
        )
        ShadowContentResolver.registerProviderInternal(providerAuthority, provider)
    }

    protected fun withWritableFolder(
        test: suspend (File, PhoneFileSession, String) -> Unit,
    ) = runTest {
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "projects").toFile()
        installProvider(localRoot = root)
        val uri = DocumentsContract.buildTreeDocumentUri(localAuthority, "r")
        val store =
            FolderStore(
                PreferenceDataStoreFactory.create(scope = backgroundScope) {
                    File(context.cacheDir, "search-writes.preferences_pb")
                },
            )
        val phone =
            PhoneFolders({ context }, "search-writes", StandardTestDispatcher(testScheduler)) {
                store
            }
        val selection = phone.inspectSelection(uri, flags, null)
        assertEquals(FolderMode.Writable, selection.entry.mode)
        phone.add(selection, false)
        val mount = selection.entry.folder.mount
        phone.activate(Long.MAX_VALUE)
        val session = checkNotNull(phone.session)
        try {
            test(root, session, mount)
        } finally {
            phone.deactivate()
        }
    }

    protected suspend fun PhoneFolders.addReadOnly(uri: Uri): String {
        val selected = inspectSelection(uri, flags, null)
        add(selected, true)
        return selected.entry.folder.mount
    }

    protected fun PhoneFileSession.transfer(expiry: Long = Long.MAX_VALUE) = newTransfer(expiry) {}

    protected fun PhoneFileTransfer.open(
        op: String,
        path: String? = null,
        fields: JsonObjectBuilder.() -> Unit = {},
    ): JsonObject {
        val request = buildJsonObject {
            put("op", op)
            if (path != null) put("path", path)
            fields()
        }
        val response = begin(request.toString().encodeToByteArray())
        return Json.parseToJsonElement(response.decodeToString()).jsonObject
    }

    protected fun PhoneFileTransfer.rename(source: String, destination: String) =
        open("rename") {
            put("source", source)
            put("destination", destination)
        }

    protected fun PhoneFileTransfer.openWrite(path: String, overwrite: Boolean = true) =
        open("write", path) { put("overwrite", overwrite) }

    protected val JsonObject.status
        get() = getValue("status").jsonPrimitive.int

    protected val JsonObject.body
        get() = getValue("body").jsonObject

    protected val JsonObject.names
        get() =
            getValue("entries").jsonArray.map {
                it.jsonObject.getValue("name").jsonPrimitive.content
            }

    protected fun PhoneFileSession.search(path: String) =
        transfer().also { assertEquals(200, it.open("search", path).status) }

    protected fun PhoneFileTransfer.page(id: Int = 0) = open("directory") { put("id", id) }
}
