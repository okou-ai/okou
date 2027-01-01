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
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import java.io.File
import java.io.FileNotFoundException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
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
import org.robolectric.shadows.ShadowContentResolver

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
    protected var onRootQuery: (() -> Unit)? = null
    protected var afterLocalListing: (MatrixCursor.(File) -> Unit)? = null
    protected var onDirectoryClosed: (() -> Unit)? = null
    protected var directoryLocation: (File) -> String = { it.path }
    protected var onChildCheck: ((String) -> Unit)? = null

    protected var childCursor: (String, Array<out String>) -> MatrixCursor = { _, columns ->
        MatrixCursor(columns)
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
                        else -> false
                    }
                }

                private fun MatrixCursor.document(id: String) {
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
                            else Document.FLAG_DIR_SUPPORTS_CREATE,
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
                    if (documentId == "r") onRootQuery?.invoke()
                    return MatrixCursor(requireNotNull(projection)).apply { document(documentId) }
                }

                override fun queryChildDocuments(
                    parentDocumentId: String,
                    projection: Array<out String>?,
                    sortOrder: String?,
                ) =
                    childCursor(parentDocumentId, requireNotNull(projection)).apply {
                        val local =
                            if (parentDocumentId.substringBefore('/') == "r") localRoot
                            else otherRoot
                        if (local != null) {
                            val parent = local.resolve(parentDocumentId.substringAfter('/', ""))
                            for (child in checkNotNull(parent.listFiles())) {
                                newRow()
                                    .add(
                                        Document.COLUMN_DOCUMENT_ID,
                                        "$parentDocumentId/${child.name}",
                                    )
                                    .add(Document.COLUMN_DISPLAY_NAME, child.name)
                                    .add(
                                        Document.COLUMN_MIME_TYPE,
                                        if (child.isDirectory) Document.MIME_TYPE_DIR
                                        else "text/plain",
                                    )
                                    .add(
                                        Document.COLUMN_FLAGS,
                                        (if (child.name == "fixed.txt") 0
                                        else Document.FLAG_SUPPORTS_WRITE) or
                                            Document.FLAG_SUPPORTS_RENAME or
                                            Document.FLAG_DIR_SUPPORTS_CREATE or
                                            Document.FLAG_SUPPORTS_MOVE or
                                            Document.FLAG_SUPPORTS_DELETE,
                                    )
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

                override fun openDocument(
                    documentId: String,
                    mode: String,
                    signal: CancellationSignal?,
                ): ParcelFileDescriptor {
                    assertEquals("r", mode)
                    val file =
                        when (documentId) {
                            "file" -> note
                            "r/note.txt" -> checkNotNull(localRoot).resolve("note.txt")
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
        fun pin(dir: File): PhoneDirectory =
            PhoneDirectory(
                dir,
                1L to (Files.getAttribute(dir.toPath(), "unix:ino") as Long),
                AutoCloseable { onDirectoryClosed?.invoke() },
                { directoryLocation(dir) },
                openChild = ::pin,
            ) { from, to, mode ->
                if (mode is PhoneMove.Upload && mode.expectedVersion != null) {
                    assertTrue(mode.overwrite)
                    assertEquals("stale", mode.expectedVersion)
                    throw FileOperationFailure(412)
                }
                if (mode.overwrite)
                    Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
                else Files.move(from.toPath(), to.toPath())
                "published"
            }
        val phone =
            PhoneFolders(
                { context },
                "search-writes",
                StandardTestDispatcher(testScheduler),
                pinDirectory = { _, document, _ ->
                    val id = DocumentsContract.getDocumentId(document)
                    assertEquals("r", id.substringBefore('/'))
                    pin(root.resolve(id.substringAfter('/', "")))
                },
            ) {
                store
            }
        val selection = phone.inspectSelection(uri, flags, null)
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

    protected fun PhoneFileSession.search(path: String) =
        transfer().also { assertEquals(200, it.open("search", path).status) }

    protected fun PhoneFileTransfer.page(id: Int = 0) = open("directory") { put("id", id) }

    protected val JsonObject.names
        get() =
            getValue("entries").jsonArray.map {
                it.jsonObject.getValue("name").jsonPrimitive.content
            }
}
