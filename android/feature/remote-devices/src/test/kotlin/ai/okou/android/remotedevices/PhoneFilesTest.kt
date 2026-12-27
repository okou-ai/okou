package ai.okou.android.remotedevices

import android.content.ContentResolver
import android.content.Intent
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
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import java.io.EOFException
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Base64
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowContentResolver

// Robolectric backs pipes with regular files. Model an unknown size only on the
// descriptor handed to the caller, after ContentResolver wraps the provider's file.
@Implements(ContentResolver::class)
class StreamingDocumentResolver : ShadowContentResolver() {
    @RealObject private lateinit var resolver: ContentResolver
    var failure: IOException? = null

    @Implementation
    fun openFileDescriptor(
        uri: Uri,
        mode: String,
        signal: CancellationSignal?,
    ): ParcelFileDescriptor? {
        val asset = resolver.openAssetFileDescriptor(uri, mode, signal) ?: return null
        return object : ParcelFileDescriptor(asset.parcelFileDescriptor) {
            override fun getStatSize() = -1L

            override fun canDetectErrors() = true

            override fun checkError() {
                failure?.let { throw it }
            }
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-mdpi")
internal class PhoneFilesTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val context = RuntimeEnvironment.getApplication()
    private val authority = "example.documents"
    private val localAuthority = "com.android.externalstorage.documents"
    private val tree = DocumentsContract.buildTreeDocumentUri(authority, "r")
    private val flags =
        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION

    private var documentQueries = 0
    private var extraRows = 0
    private var rootFiles = 0
    private var loadingDirectory: String? = null
    private var duplicate = false
    private var secondName = "Projects"
    private var onRootQuery: (() -> Unit)? = null
    private var afterLocalListing: (() -> Unit)? = null

    private fun installProvider(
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

                override fun isChildDocument(parentDocumentId: String, documentId: String) =
                    when (parentDocumentId) {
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
                    MatrixCursor(requireNotNull(projection)).apply {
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
                            afterLocalListing?.invoke()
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

    private suspend fun PhoneFolders.addReadOnly(uri: Uri): String {
        val selected = inspectSelection(uri, flags, null)
        add(selected, true)
        return selected.entry.folder.mount
    }

    private fun PhoneFileSession.transfer(expiry: Long = Long.MAX_VALUE) = newTransfer(expiry) {}

    private fun PhoneFileTransfer.open(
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

    private fun PhoneFileTransfer.rename(source: String, destination: String) =
        open("rename") {
            put("source", source)
            put("destination", destination)
        }

    private fun PhoneFileTransfer.openWrite(path: String, overwrite: Boolean = true) =
        open("write", path) { put("overwrite", overwrite) }

    private val JsonObject.status
        get() = getValue("status").jsonPrimitive.int

    private val JsonObject.body
        get() = getValue("body").jsonObject

    private fun PhoneFileSession.search(path: String) =
        transfer().also { assertEquals(200, it.open("search", path).status) }

    private fun PhoneFileTransfer.page(id: Int = 0) = open("directory") { put("id", id) }

    private val JsonObject.names
        get() =
            getValue("entries").jsonArray.map {
                it.jsonObject.getValue("name").jsonPrimitive.content
            }

    private val JsonObject.directoryNames
        get() = getValue("directories").jsonArray.map { it.jsonPrimitive.content }

    private fun JsonObject.handle(name: String) =
        getValue("entries")
            .jsonArray
            .single { it.jsonObject.getValue("name").jsonPrimitive.content == name }
            .jsonObject
            .getValue("directory")
            .jsonPrimitive
            .int

    private val JsonObject.mounts
        get() =
            getValue("mounts").jsonArray.map {
                it.jsonObject.getValue("mount").jsonPrimitive.content
            }

    @Test
    fun selectionIsExplicitAndWorkspaceScopedAndRestoringRetiresTheOldMount() = runTest {
        installProvider()
        val store =
            FolderStore(
                PreferenceDataStoreFactory.create(scope = backgroundScope) {
                    File(context.cacheDir, "selection.preferences_pb")
                },
            )
        fun owner(key: String) =
            PhoneFolders({ context }, key, StandardTestDispatcher(testScheduler)) { store }
        val phone = owner("one")
        val other = owner("two")
        val pick = phone.inspectSelection(tree, flags, null)
        assertEquals(FolderMode.NoAtomicWrite, pick.entry.mode)
        assertTrue(phone.resolver.persistedUriPermissions.isEmpty())
        phone.add(pick, true)
        other.refresh()
        assertTrue(other.state.value.entries.orEmpty().isEmpty())
        val original = pick.entry.folder.mount
        val nested = DocumentsContract.buildTreeDocumentUri(authority, "sub")
        suspend fun rejected(
            uri: Uri,
            expected: FolderProblem,
            restoring: String? = null,
        ) {
            try {
                phone.inspectSelection(uri, flags, restoring)
                fail("Expected $expected")
            } catch (e: FolderFailure) {
                assertEquals(expected, e.problem)
            }
        }
        rejected(tree, FolderProblem.Duplicate)
        rejected(nested, FolderProblem.Overlap)
        rejected(nested, FolderProblem.Different, original)
        phone.resolver.releasePersistableUriPermission(tree, flags)
        phone.refresh()
        assertEquals(FolderMode.Lost, phone.state.value.entries?.single()?.mode)
        val renewed = phone.inspectSelection(tree, flags, original)
        assertTrue(renewed.entry.folder.readOnly)
        phone.add(renewed, true)
        val restored = owner("one")
        restored.activate(Long.MAX_VALUE)
        val session = checkNotNull(restored.session)
        assertEquals(500, session.transfer().open("list", "~").status)
        assertEquals(500, session.transfer().open("search", "/").status)
        restored.refresh()
        val home = session.transfer().open("list", "~").body
        assertEquals(1, home.getValue("directories").jsonArray.size)
        restored.deactivate()
        assertNotEquals(original, checkNotNull(restored.state.value.entries).single().folder.mount)
        other.add(other.inspectSelection(tree, flags, null), true)
        phone.clear()
        assertEquals(tree, phone.resolver.persistedUriPermissions.single().uri)
        other.clear()
        assertTrue(phone.resolver.persistedUriPermissions.isEmpty())
    }

    @Test
    fun lateProviderFailureCannotHideARecoveredFolderOrStopItsRead() = runTest {
        installProvider()
        val store =
            FolderStore(
                PreferenceDataStoreFactory.create(scope = backgroundScope) {
                    File(context.cacheDir, "refresh.preferences_pb")
                },
            )
        val phone = PhoneFolders({ context }, "one") { store }
        val selection = phone.inspectSelection(tree, flags, null)
        phone.add(selection, true)
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        onRootQuery = {
            if (started.complete(Unit)) {
                runBlocking { finish.await() }
                throw FileNotFoundException()
            }
        }
        val older = launch { phone.refresh() }
        try {
            started.await()
            phone.refresh()
            phone.activate(Long.MAX_VALUE)
            val session = checkNotNull(phone.session)
            val read = session.transfer()
            val path = "/${selection.entry.folder.mount}/Reports/note.txt"
            assertEquals(200, read.open("read", path).status)
            finish.complete(Unit)
            older.join()
            assertEquals("hello", checkNotNull(read.read()).decodeToString())
            val home = session.transfer().open("list", "~").body
            assertEquals(1, home.getValue("directories").jsonArray.size)
        } finally {
            finish.complete(Unit)
            phone.deactivate()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h640dp-mdpi")
    fun failedRemovalKeepsTheNoteAboveTheErrorAndTheActionsReachable() {
        installProvider()
        val workspace = "removal-failure"
        val seed = PhoneFolders({ context }, workspace)
        runBlocking { seed.add(seed.inspectSelection(tree, flags, null), true) }
        val storage =
            object : DataStore<Preferences> by FolderStore.get(context).data {
                override suspend fun updateData(
                    transform: suspend (t: Preferences) -> Preferences,
                ): Preferences {
                    throw IOException("Cannot persist removal")
                }
            }
        val phone = PhoneFolders({ context }, workspace) { FolderStore(storage) }
        runBlocking { phone.refresh() }
        compose.setOkouContent {
            PhoneFilesPage(
                files = phone,
                modifier = Modifier,
                enabled = true,
                status = AndroidNodeHostStatus.Idle,
                policy = RemoteDeviceControlPolicy.Ask,
                onBack = {},
                onAccess = {},
            )
        }
        compose.onNodeWithText("Projects").performScrollTo().performClick()
        val remove = compose.onNodeWithText("Remove folder")
        remove.performScrollTo().performClick()
        remove.performClick()
        val failure = "Couldn’t access this folder. Try again."
        compose.waitUntil(5_000) {
            compose.onAllNodesWithText(failure).fetchSemanticsNodes().isNotEmpty()
        }
        val note = compose.onNodeWithText("Your files will stay on this phone.", substring = true)
        val status = compose.onNodeWithText(failure).assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(note.assertIsDisplayed().getUnclippedBoundsInRoot().bottom <= status.top)
        val action = remove.assertIsDisplayed().assertIsEnabled().getUnclippedBoundsInRoot()
        assertTrue(status.bottom + 8.dp <= action.top)
    }

    @Test
    fun folderDetailsExplainReadOnlyAccessAndAllowRemovalWhileOffline() {
        installProvider()
        val phone = PhoneFolders({ context }, "test-ui")
        runBlocking { phone.add(phone.inspectSelection(tree, flags, null), false) }
        val status = mutableStateOf(AndroidNodeHostStatus.Paused)
        var openedAccess = false
        compose.setOkouContent {
            PhoneFilesPage(
                files = phone,
                modifier = Modifier,
                enabled = true,
                status = status.value,
                policy = RemoteDeviceControlPolicy.Ask,
                onBack = {},
                onAccess = { openedAccess = true },
            )
        }
        compose.onNodeWithText("Paused").assertExists()
        compose.runOnIdle { status.value = AndroidNodeHostStatus.Online }
        compose.onNodeWithText("Agent access").performScrollTo().performClick()
        compose.runOnIdle {
            assertTrue(openedAccess)
            status.value = AndroidNodeHostStatus.Idle
        }
        compose.onNodeWithText("Offline").assertExists()
        compose.onNodeWithText("Projects").performScrollTo().performClick()
        compose.onNodeWithText("This location can’t replace files safely.").assertExists()
        compose.onNodeWithText("Remove folder").performClick()
        compose
            .onNodeWithText("Your files will stay on this phone.", substring = true)
            .assertExists()
        compose.onNodeWithText("Remove folder").performClick()
        compose.waitUntil(timeoutMillis = 5000) { phone.state.value.entries?.isEmpty() == true }
        compose.onNodeWithText("No folders added").assertExists()
        assertEquals("hello", File(context.cacheDir, "note.txt").readText())
    }

    @Test
    @Config(shadows = [StreamingDocumentResolver::class])
    fun unknownLengthStreamDeliversIndependentChunksUntilEofDespiteAShorterListing() = runTest {
        installProvider(listedSize = 2)
        val store =
            FolderStore(
                PreferenceDataStoreFactory.create(scope = backgroundScope) {
                    File(context.cacheDir, "stream.preferences_pb")
                },
            )
        val phone =
            PhoneFolders({ context }, "one", StandardTestDispatcher(testScheduler)) { store }
        val selection = phone.inspectSelection(tree, flags, null)
        phone.add(selection, true)
        phone.activate(Long.MAX_VALUE)
        val session = checkNotNull(phone.session)
        val path = "/${selection.entry.folder.mount}/Reports/note.txt"
        try {
            val read = session.transfer()
            val result = read.open("read", path)
            assertEquals(200, result.status)
            assertFalse("length" in result)
            // Make each batch available only after the previous read returns.
            val note = File(context.cacheDir, "note.txt")
            val first = read.read()
            note.appendText("!")
            val second = read.read()
            val full = ByteArray(64 * 1024) { it.toByte() }
            note.appendBytes(full)
            val third = read.read()
            note.appendText("end")
            assertArrayEquals("end".encodeToByteArray(), read.read())
            assertNull(read.read())
            assertArrayEquals("hello".encodeToByteArray(), first)
            assertArrayEquals("!".encodeToByteArray(), second)
            assertArrayEquals(full, third)
        } finally {
            phone.deactivate()
        }
    }

    @Test
    @Config(shadows = [StreamingDocumentResolver::class])
    fun unknownLengthReadPropagatesProviderFailureAtEof() = runTest {
        installProvider()
        val phone = PhoneFolders({ context }, "stream-error")
        val path = "/${phone.addReadOnly(tree)}/Reports/note.txt"
        phone.activate(Long.MAX_VALUE)
        try {
            val read = checkNotNull(phone.session).transfer()
            assertEquals(200, read.open("read", path).status)
            assertArrayEquals("hello".encodeToByteArray(), read.read())
            val failure = IOException("Provider failed")
            Shadow.extract<StreamingDocumentResolver>(phone.resolver).failure = failure
            assertSame(failure, assertThrows(IOException::class.java) { read.read() })
        } finally {
            phone.deactivate()
        }
    }

    @Test
    fun knownLengthReadRejectsPrematureEofAfterAShortRead() = runTest {
        installProvider()
        val phone = PhoneFolders({ context }, "truncated-file")
        val path = "/${phone.addReadOnly(tree)}/Reports/note.txt"
        phone.activate(Long.MAX_VALUE)
        try {
            val read = checkNotNull(phone.session).transfer()
            assertEquals(200, read.open("read", path).status)
            File(context.cacheDir, "note.txt").writeText("he")
            assertArrayEquals("he".encodeToByteArray(), read.read())
            assertThrows(EOFException::class.java) { read.read() }
        } finally {
            phone.deactivate()
        }
    }

    @Test
    fun listingAndSearchStopAtTheLastAddressableFolder() = runTest {
        val names = (1..32).map { "folder$it" }
        installProvider(subfolders = (listOf("r") + names).zipWithNext().toMap())
        val phone = PhoneFolders({ context }, "test-depth")
        val selection = phone.inspectSelection(tree, flags, null)
        phone.add(selection, true)
        phone.activate(Long.MAX_VALUE)
        val session = checkNotNull(phone.session)
        val parent = "/${selection.entry.folder.mount}/" + names.take(30).joinToString("/")
        try {
            val listed = session.transfer().open("list", parent).body
            assertEquals(parent, listed.getValue("path").jsonPrimitive.content)
            val child = "$parent/${listed.directoryNames.single()}"
            assertEquals("$parent/folder31", child)
            val atParent = session.search(parent).page().body
            assertTrue(atParent.names.isEmpty())
            assertTrue(atParent.getValue("truncated").jsonPrimitive.boolean)
            val last = session.transfer().open("list", child).body
            assertTrue(last.getValue("directories").jsonArray.isEmpty())
            assertTrue(last.getValue("truncated").jsonPrimitive.boolean)
            val results = session.search(child).page().body
            assertTrue(results.names.isEmpty())
            assertTrue(results.getValue("truncated").jsonPrimitive.boolean)
            assertEquals(404, session.transfer().open("list", "$parent/missing").status)
            assertEquals(400, session.transfer().open("list", "$child/folder32").status)
        } finally {
            phone.deactivate()
        }
    }

    @Test
    fun searchChecksTheReturnedPathBeforeRankingAndLimitingMatches() = runTest {
        // Leave three UTF-16 units after the mount and directory separators.
        val folders = (1..15).map { "folder$it".padEnd(255, 'x') } + "x".repeat(215)
        val prefix = folders.joinToString("/", postfix = "/")
        val exact = "a🚀"
        val mountedLimit = "y".repeat(4096 - prefix.length)
        installProvider(
            subfolders = (listOf("r") + folders).zipWithNext().toMap(),
            siblingParent = folders.last(),
            siblings =
                listOf(exact, "note", mountedLimit, "${mountedLimit}z").map { it to "text/plain" },
        )
        val phone = PhoneFolders({ context }, "test-search-length")
        val mount = phone.addReadOnly(tree)
        phone.activate(Long.MAX_VALUE)
        val session = checkNotNull(phone.session)
        fun lastPage(path: String): JsonObject {
            val search = session.search(path)
            return folders.fold(search.page().body) { page, name ->
                search.page(page.handle(name)).body
            }
        }
        try {
            val home = lastPage("/")
            assertEquals(4096, "$mount/$prefix$exact".length)
            assertEquals(listOf(exact), home.names)
            assertTrue(home.getValue("truncated").jsonPrimitive.boolean)
            val mounted = lastPage("/$mount")
            assertTrue(mounted.getValue("truncated").jsonPrimitive.boolean)
            assertEquals(listOf(exact, "note", mountedLimit), mounted.names)
            val nested = session.search("/$mount/${prefix.dropLast(1)}").page().body
            assertFalse(nested.getValue("truncated").jsonPrimitive.boolean)
            assertEquals(listOf(exact, "note", mountedLimit, "${mountedLimit}z"), nested.names)
        } finally {
            phone.deactivate()
        }
    }

    @Test
    fun entriesStreamOneCompleteProviderCursorInBatchesWithoutPerFileQueries() = runTest {
        installProvider(listedSize = 0)
        val phone = PhoneFolders({ context }, "test-entries")
        val mount = phone.addReadOnly(tree)
        val path = "/$mount/Reports"
        phone.activate(Long.MAX_VALUE)
        val session = checkNotNull(phone.session)
        fun listing() = session.transfer().open("entries", path).body
        try {
            documentQueries = 0
            val entries = listing()
            assertEquals(1, documentQueries)
            assertFalse(entries.toString().contains(authority))
            assertEquals(listOf("note.txt"), entries.names)
            val item = entries.getValue("entries").jsonArray.single().jsonObject
            assertEquals("$path/note.txt", item.getValue("path").jsonPrimitive.content)
            assertEquals(0, item.getValue("size").jsonPrimitive.int)
            assertEquals(0L, item.getValue("modifiedAt").jsonPrimitive.long)
            assertTrue(item.getValue("readOnly").jsonPrimitive.boolean)
            assertEquals(item, session.transfer().open("stat", "$path/note.txt").body)
            assertEquals(JsonNull, session.transfer().open("stat", path).body["modifiedAt"])
            for (op in listOf("mkdir", "remove")) {
                assertEquals(403, session.transfer().open(op, "$path/note.txt").status)
            }
            assertEquals(403, session.transfer().openWrite("$path/note.txt").status)
            assertEquals(403, session.transfer().rename("$path/note.txt", "$path/changed").status)
            duplicate = true
            // The shared Rust pager resolves duplicates across all batches.
            extraRows = 8191
            documentQueries = 0
            val transfer = session.transfer()
            var batch = transfer.open("entries", path).body
            val names = mutableListOf<String>()
            while (true) {
                names += batch.names
                if (batch["more"] == null) break
                batch = transfer.open("nextEntries").body
            }
            assertEquals(1, documentQueries)
            assertEquals(8193, names.size)
            assertEquals(listOf("note.txt", "note.txt"), names.takeLast(2))
            val ambiguous = session.transfer().open("stat", "$path/note.txt")
            assertEquals(409, ambiguous.status)
            assertEquals("ambiguous_name", ambiguous.getValue("reason").jsonPrimitive.content)
            duplicate = false
            loadingDirectory = "sub"
            assertTrue(listing().getValue("incomplete").jsonPrimitive.boolean)
            assertTrue(listing().names.isEmpty())
            loadingDirectory = null
            val reading = session.transfer()
            assertTrue(reading.open("entries", path).body.getValue("more").jsonPrimitive.boolean)
            phone.remove(mount)
            assertEquals(403, reading.open("nextEntries").status)
            assertEquals(403, session.transfer().open("stat", "$path/note.txt").status)
            assertEquals(403, session.transfer().open("entries", path).status)
        } finally {
            phone.deactivate()
        }
    }

    @Test
    fun aReadOnlyDescriptorCanSeekBeyondTwoGiBWithoutReadingThePrefix() = runTest {
        installProvider()
        val offset = (1L shl 31) + 37
        val note = File(context.cacheDir, "note.txt")
        RandomAccessFile(note, "rw").use {
            it.seek(offset)
            it.writeBytes("tail")
        }
        val phone = PhoneFolders({ context }, "test-large-range")
        val path = "/${phone.addReadOnly(tree)}/Reports/note.txt"
        phone.activate(Long.MAX_VALUE)
        val read = checkNotNull(phone.session).transfer()
        try {
            assertEquals(200, read.open("read", path).status)
            assertEquals(200, read.selectRange(offset, 3))
            assertEquals("tai", checkNotNull(read.read()).decodeToString())
            assertNull(read.read())
        } finally {
            read.cancel()
            phone.deactivate()
        }
    }

    @Test
    fun searchChecksGrantsWithoutWalkingAndCapsColdReadsAt128Directories() = runTest {
        installProvider(siblings = List(128) { "folder$it" to Document.MIME_TYPE_DIR })
        val phone = PhoneFolders({ context }, "test-directory-budget")
        val path = "/${phone.addReadOnly(tree)}"
        phone.activate(Long.MAX_VALUE)
        val session = checkNotNull(phone.session)
        try {
            var queries = 0
            onRootQuery = { queries++ }
            val warm = session.search(path)
            assertEquals(200, warm.open("checkSearch").status)
            assertEquals(0, queries)
            val cold = session.search(path)
            val root = cold.page().body
            assertEquals(1, queries)
            repeat(127) { assertTrue(cold.page(root.handle("folder$it")).body.names.isEmpty()) }
            val exhausted = cold.page(root.handle("folder127"))
            assertEquals(200, exhausted.status)
            assertFalse("body" in exhausted)
        } finally {
            phone.deactivate()
        }
    }

    @Test
    fun aLoadingDirectoryOnlyFailsSearchWhenItIsTheRequestedWorkspace() = runTest {
        rootFiles = 1
        installProvider()
        val phone = PhoneFolders({ context }, "test-loading-directory")
        val path = "/${phone.addReadOnly(tree)}"
        phone.activate(Long.MAX_VALUE)
        val session = checkNotNull(phone.session)
        try {
            loadingDirectory = "sub"
            val search = session.search(path)
            val root = search.page().body
            assertTrue("photo-0.jpg" in root.names)
            val partial = search.page(root.handle("Reports"))
            assertEquals(200, partial.status)
            assertTrue(partial.body.names.isEmpty())
            assertTrue(partial.body.getValue("truncated").jsonPrimitive.boolean)
            assertEquals(500, session.search("$path/Reports").page().status)
            loadingDirectory = "r"
            val home = session.search("~").page().body
            assertTrue(home.getValue("truncated").jsonPrimitive.boolean)
            assertEquals(500, session.search(path).page().status)
        } finally {
            phone.deactivate()
        }
    }

    @Test
    fun searchReadsBoundedIgnoreRulesRelativeToTheirDirectory() = runTest {
        val ignore = File(context.cacheDir, "project.gitignore").apply { writeText("*.log") }
        installProvider(ignore = ignore)
        val phone = PhoneFolders({ context }, "test-ignore")
        val path = "/${phone.addReadOnly(tree)}"
        phone.activate(Long.MAX_VALUE)
        val session = checkNotNull(phone.session)
        try {
            for ((workspace, distance) in listOf(path to 0, "$path/Reports" to 1)) {
                val page = session.search(workspace).page().body
                assertFalse(page.getValue("truncated").jsonPrimitive.boolean)
                val rule = page.getValue("rules").jsonArray.single().jsonObject
                assertEquals(distance, rule.getValue("distance").jsonPrimitive.int)
                assertTrue(rule.getValue("git").jsonPrimitive.boolean)
                assertArrayEquals(
                    "*.log".encodeToByteArray(),
                    Base64.getDecoder().decode(rule.getValue("base64").jsonPrimitive.content),
                )
            }
            val mixed =
                "*.bak\n".encodeToByteArray() + byteArrayOf(-1) + "\n*.log\n".encodeToByteArray()
            ignore.writeBytes(mixed)
            val rule =
                session.search(path).page().body.getValue("rules").jsonArray.single().jsonObject
            assertArrayEquals(
                mixed,
                Base64.getDecoder().decode(rule.getValue("base64").jsonPrimitive.content),
            )

            ignore.writeBytes(ByteArray(65537))
            val page = session.search(path).page().body
            assertTrue(page.getValue("truncated").jsonPrimitive.boolean)
            assertTrue(page.getValue("rules").jsonArray.isEmpty())
            val pending = session.search(path)
            phone.deactivate()
            assertEquals(403, pending.page().status)
        } finally {
            phone.deactivate()
        }
    }

    @Test
    fun ambiguousIgnoreFilesMakeBothRootAndNestedSearchIncomplete() = runTest {
        val ignore = File(context.cacheDir, "ambiguous.gitignore").apply { writeText("*.txt") }
        installProvider(
            ignore = ignore,
            // Only the two directories fit in the per-name lookup. The file comes last.
            siblings = List(2) { ".gitignore" to Document.MIME_TYPE_DIR },
        )
        val phone = PhoneFolders({ context }, "test-ambiguous-ignore")
        val path = "/${phone.addReadOnly(tree)}"
        phone.activate(Long.MAX_VALUE)
        val session = checkNotNull(phone.session)
        try {
            for (workspace in listOf(path, "$path/Reports")) {
                val page = session.search(workspace).page().body
                assertTrue(page.getValue("truncated").jsonPrimitive.boolean)
                assertTrue(page.getValue("rules").jsonArray.isEmpty())
            }
        } finally {
            phone.deactivate()
        }
    }

    @Test
    fun directAccessStillChecksForDuplicatesBeyondTheSearchBudget() = runTest {
        val archive = "Archive" to Document.MIME_TYPE_DIR
        // Reports, Archive, then enough files to fill the budget and the one-row lookahead.
        val files = List(4095) { "photo-$it" to "image/jpeg" }
        installProvider(siblings = listOf(archive) + files + archive)
        val phone = PhoneFolders({ context }, "test-search-duplicate")
        val path = "/${phone.addReadOnly(tree)}"
        phone.activate(Long.MAX_VALUE)
        val session = checkNotNull(phone.session)
        try {
            val search = session.search(path)
            val page = search.page().body
            assertTrue(page.getValue("truncated").jsonPrimitive.boolean)
            assertFalse("body" in search.page(page.handle("Archive")))
            val listing = session.transfer().open("list", path).body
            assertTrue(listing.getValue("truncated").jsonPrimitive.boolean)
            assertEquals(path, listing.getValue("path").jsonPrimitive.content)
            assertEquals(listOf("Reports"), listing.directoryNames)
            assertEquals(409, session.transfer().open("list", "$path/Archive").status)
        } finally {
            phone.deactivate()
        }
    }

    @Test
    fun discoverySkipsAmbiguousSiblingsAndTheirChildrenWithoutRefundingTheSearchBudget() = runTest {
        val directory = Document.MIME_TYPE_DIR
        val siblings =
            listOf(
                "Reports" to directory,
                "notes" to "text/plain",
                "notes" to "text/plain",
                "Before" to "text/plain",
                "Before" to directory,
                "After" to directory,
                "After" to "text/plain",
            )
        installProvider(subfolders = mapOf("r" to "Work", "Work" to "Archive"), siblings = siblings)
        val phone = PhoneFolders({ context }, "test-ambiguous")
        val path = "/${phone.addReadOnly(tree)}"
        phone.activate(Long.MAX_VALUE)
        val session = checkNotNull(phone.session)
        try {
            val listing = session.transfer().open("list", path).body
            assertTrue(listing.getValue("truncated").jsonPrimitive.boolean)
            assertEquals(listOf("Work"), listing.directoryNames)
            val search = session.search(path)
            val page = search.page().body
            assertEquals(listOf("Work"), page.names)
            assertTrue(page.getValue("truncated").jsonPrimitive.boolean)
            assertEquals(listOf("Archive"), search.page(page.handle("Work")).body.names)
            assertEquals(409, session.transfer().open("list", "$path/Reports").status)
            assertEquals(409, session.transfer().open("read", "$path/notes").status)
            // Reports and Work plus all sibling rows fill the root's remaining budget.
            rootFiles = 4096 - siblings.size - 2
            val bounded = session.search(path)
            assertFalse("body" in bounded.page(bounded.page().body.handle("Work")))
        } finally {
            phone.deactivate()
        }
    }

    @Test
    fun explicitChangesCheckBothSelectionsAndNeverMergeOrCrossVolumes() = runTest {
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "source").toFile()
        val other = Files.createTempDirectory(context.cacheDir.toPath(), "target").toFile()
        installProvider(localRoot = root, otherRoot = other)
        val store =
            FolderStore(
                PreferenceDataStoreFactory.create(scope = backgroundScope) {
                    File(context.cacheDir, "two-trees.preferences_pb")
                },
            )
        var otherDevice = 2L
        val phone =
            PhoneFolders(
                { context },
                "two-trees",
                StandardTestDispatcher(testScheduler),
                pinDirectory = { _, document, _ ->
                    val id = DocumentsContract.getDocumentId(document)
                    val second = id.substringBefore('/') == "second"
                    val dir = (if (second) other else root).resolve(id.substringAfter('/', ""))
                    PhoneDirectory(
                        dir,
                        (if (second) otherDevice else 1L) to dir.path.hashCode().toLong(),
                        AutoCloseable {},
                        changeStamp = dir.path,
                    ) { from, to, mode ->
                        assertTrue(mode is PhoneMove.Rename)
                        if (mode.overwrite)
                            Files.move(
                                from.toPath(),
                                to.toPath(),
                                StandardCopyOption.REPLACE_EXISTING,
                            )
                        else Files.move(from.toPath(), to.toPath())
                        null
                    }
                },
            ) {
                store
            }
        suspend fun select(id: String): String {
            val uri = DocumentsContract.buildTreeDocumentUri(localAuthority, id)
            val selection = phone.inspectSelection(uri, flags, null)
            phone.add(selection, false)
            return selection.entry.folder.mount
        }
        val a = select("r")
        val b = select("second")
        phone.activate(Long.MAX_VALUE)
        val session = checkNotNull(phone.session)
        val source = "/$a/folder/sub/note"
        val destination = "/$b/note"
        fun replace() =
            session
                .transfer()
                .open("rename") {
                    put("source", source)
                    put("destination", destination)
                    put("overwrite", true)
                }
                .status
        fun remove(path: String) =
            session.transfer().open("remove", path) { put("recursive", true) }.status
        try {
            // A second writer creates the parent after the provider took its snapshot.
            afterLocalListing = {
                afterLocalListing = null
                Files.createDirectory(root.resolve("folder").toPath())
            }
            for (created in listOf(true, false)) {
                val result =
                    session.transfer().open("mkdir", "/$a/folder/sub") { put("parents", true) }
                assertEquals(200, result.status)
                assertEquals(created, result.getValue("created").jsonPrimitive.boolean)
            }
            val exists = session.transfer().open("mkdir", "/$a/folder")
            assertEquals(409, exists.status)
            assertEquals("already_exists", exists.getValue("reason").jsonPrimitive.content)
            afterLocalListing = {
                afterLocalListing = null
                root.resolve("busy").writeText("existing")
            }
            val blocked = session.transfer().open("mkdir", "/$a/busy/sub") { put("parents", true) }
            assertEquals(400, blocked.status)
            assertEquals("not_directory", blocked.getValue("reason").jsonPrimitive.content)
            assertFalse("partial" in blocked)
            assertEquals("existing", root.resolve("busy").readText())
            val file = root.resolve("folder/sub/note").apply { writeText("new") }
            val old = other.resolve("note").apply { writeText("old") }
            assertEquals(501, replace())
            otherDevice = 1L
            assertEquals(409, session.transfer().rename(source, destination).status)
            val listing = session.transfer().open("entries", "/$b").body
            val stamp = listing.getValue("stamp").jsonPrimitive.content
            fun cached() = session.transfer().open("entries", "/$b") { put("cached", stamp) }.body
            assertEquals(listOf("note"), listing.names)
            assertTrue(cached().names.isEmpty())
            phone.setReadOnly(b, true)
            val fresh = cached().getValue("entries").jsonArray.single().jsonObject
            assertTrue(fresh.getValue("readOnly").jsonPrimitive.boolean)
            assertEquals(403, replace())
            assertEquals("old", old.readText())
            assertEquals("new", file.readText())
            phone.setReadOnly(b, false)
            val secondUri = DocumentsContract.buildTreeDocumentUri(localAuthority, "second")
            // Resolving the source can block after both grants were checked.
            onRootQuery = {
                onRootQuery = null
                phone.resolver.releasePersistableUriPermission(secondUri, flags)
            }
            assertEquals(403, replace())
            assertEquals("old", old.readText())
            assertEquals("new", file.readText())
            phone.resolver.takePersistableUriPermission(secondUri, flags)
            assertEquals(200, replace())
            assertFalse(file.exists())
            assertEquals("new", old.readText())
            file.writeText("nested")
            assertEquals(403, remove("/$a"))
            val nonempty = session.transfer().open("remove", "/$a/folder")
            assertEquals(409, nonempty.status)
            assertEquals("directory_not_empty", nonempty.getValue("reason").jsonPrimitive.content)
            val firstUri = DocumentsContract.buildTreeDocumentUri(localAuthority, "r")
            onRootQuery = {
                if (!file.exists()) {
                    onRootQuery = null
                    phone.resolver.releasePersistableUriPermission(firstUri, flags)
                }
            }
            val interrupted =
                session.transfer().open("remove", "/$a/folder") { put("recursive", true) }
            assertEquals(403, interrupted.status)
            assertTrue(interrupted.getValue("partial").jsonPrimitive.boolean)
            assertFalse(file.exists())
            assertTrue(root.resolve("folder/sub").isDirectory)
            phone.resolver.takePersistableUriPermission(firstUri, flags)
            assertEquals(200, remove("/$a/folder"))
            assertFalse(root.resolve("folder").exists())
            assertEquals("new", old.readText())
        } finally {
            phone.deactivate()
        }
    }

    private fun withWritableFolder(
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
            PhoneFolders(
                { context },
                "search-writes",
                StandardTestDispatcher(testScheduler),
                pinDirectory = { _, document, _ ->
                    val id = DocumentsContract.getDocumentId(document)
                    assertEquals("r", id.substringBefore('/'))
                    val dir = root.resolve(id.substringAfter('/', ""))
                    PhoneDirectory(dir, 1L to dir.path.hashCode().toLong(), AutoCloseable {}) {
                        from,
                        to,
                        mode ->
                        if (mode is PhoneMove.Upload && mode.expectedVersion != null) {
                            assertTrue(mode.overwrite)
                            assertEquals("stale", mode.expectedVersion)
                            throw FileOperationFailure(412)
                        }
                        if (mode.overwrite)
                            Files.move(
                                from.toPath(),
                                to.toPath(),
                                StandardCopyOption.REPLACE_EXISTING,
                            )
                        else Files.move(from.toPath(), to.toPath())
                        "published"
                    }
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

    @Test
    fun recursiveRemoveDistinguishesAnActiveUploadFromAnUnknownStage() =
        withWritableFolder { root, session, mount ->
            val dir = root.resolve("folder").apply { mkdir() }
            val path = "/$mount/folder"
            fun remove() = session.transfer().open("remove", path) { put("recursive", true) }
            val stage =
                AtomicPhoneWrite(dir.resolve("note")).use {
                    val active = remove()
                    assertEquals(409, active.status)
                    assertEquals("active_upload", active.getValue("reason").jsonPrimitive.content)
                    checkNotNull(dir.listFiles()).single()
                }
            assertFalse(stage.exists())
            stage.writeText("unowned")
            val stale = remove()
            assertEquals(409, stale.status)
            assertEquals("staging_conflict", stale.getValue("reason").jsonPrimitive.content)
            assertFalse("partial" in stale)
            assertEquals("unowned", stage.readText())
        }

    @Test
    fun mkdirReportsOnlyAncestorsCreatedByThisRequest() =
        withWritableFolder { root, session, mount ->
            val parent = root.resolve("parent")
            onRootQuery = {
                if (parent.isDirectory) {
                    onRootQuery = null
                    parent.resolve("busy").writeText("occupied")
                }
            }
            for (changed in listOf(true, false)) {
                val result =
                    session.transfer().open("mkdir", "/$mount/parent/busy") { put("parents", true) }
                assertEquals(409, result.status)
                assertEquals(changed, "partial" in result)
            }
        }

    @Test
    fun directoryFileOperationsReportTheExpectedType() =
        withWritableFolder { root, session, mount ->
            root.resolve("dir").mkdir()
            root.resolve("file").writeText("keep")
            val dir = "/$mount/dir"
            val read = session.transfer().open("read", dir)
            val write = session.transfer().openWrite(dir)
            for (reply in listOf(read, write)) {
                assertEquals(400, reply.status)
                assertEquals("is_directory", reply.getValue("reason").jsonPrimitive.content)
            }
            val rename =
                session.transfer().open("rename") {
                    put("source", "/$mount/file")
                    put("destination", dir)
                    put("overwrite", true)
                }
            assertEquals(409, rename.status)
            assertEquals("invalid_replacement", rename.getValue("reason").jsonPrimitive.content)
        }

    @Test
    fun metadataUsesFileFlagsAndReservesOnlyActualUploadNames() =
        withWritableFolder { root, session, mount ->
            root.resolve("fixed.txt").writeText("fixed")
            root.resolve(".okou-upload-notes").writeText("notes")
            root.resolve(".okou-upload-90e06c40-a055-4ce4-a66c-82ab6956a56e").writeText("unknown")
            val listing = session.transfer().open("entries", "/$mount").body
            assertTrue(listing.getValue("incomplete").jsonPrimitive.boolean)
            assertEquals(setOf("fixed.txt", ".okou-upload-notes"), listing.names.toSet())
            val entry =
                listing.getValue("entries").jsonArray.single {
                    it.jsonObject.getValue("name").jsonPrimitive.content == "fixed.txt"
                }
            assertTrue(entry.jsonObject.getValue("readOnly").jsonPrimitive.boolean)
            val path = "/$mount/fixed.txt"
            val stat = session.transfer().open("stat", path).body
            assertTrue(stat.getValue("readOnly").jsonPrimitive.boolean)
            assertEquals(403, session.transfer().openWrite(path, true).status)
        }

    @Test
    fun uploadKeepsConcurrentEditsAndReportsTheCommitFailure() =
        withWritableFolder { root, session, mount ->
            val create = session.transfer()
            assertEquals(200, create.openWrite("/$mount/note.txt", false).status)
            root.resolve("note.txt").writeText("first")
            val occupied = create.open("commit")
            assertEquals(409, occupied.status)
            assertEquals("already_exists", occupied.getValue("reason").jsonPrimitive.content)
            create.cancel()

            val reading = session.transfer()
            val read = reading.open("read", "/$mount/note.txt")
            assertEquals(200, read.status)
            assertEquals(5L, read.getValue("length").jsonPrimitive.long)
            // Robolectric's fstat supplies no file type. Use its path stat for the regular-file
            // case.
            val version = checkNotNull(fileVersion(Os.stat(root.resolve("note.txt").path)))
            assertEquals(5L, version.getValue("size").jsonPrimitive.long)
            assertNull(fileVersion(Os.stat(root.path)))
            reading.cancel()
            val stale = session.transfer()
            val opened =
                stale.open("write", "/$mount/note.txt") {
                    put("overwrite", true)
                    put("expectedVersion", "stale")
                }
            assertEquals(200, opened.status)
            assertEquals(200, stale.write("lost".encodeToByteArray()))
            assertEquals(412, stale.open("commit").status)
            stale.cancel()
            assertEquals("first", root.resolve("note.txt").readText())
        }

    @Test
    fun fileChangesKeepAnOverlappingSearchAuthorizedUntilAccessChanges() =
        withWritableFolder { root, session, mount ->
            val phone = session.owner
            val running = session.search("/")
            assertTrue(running.page().body.names.isEmpty())
            fun verify(vararg expected: String) {
                assertEquals(200, running.open("checkSearch").status)
                for (path in listOf("/", "/$mount")) {
                    val fresh = session.search(path)
                    assertEquals(expected.toList(), fresh.page().body.names)
                    assertEquals(200, fresh.open("checkSearch").status)
                    fresh.cancel()
                }
            }
            fun save(text: String, overwrite: Boolean) {
                val upload = session.transfer()
                assertEquals(
                    200,
                    upload.openWrite("/$mount/note.txt", overwrite).status,
                )
                assertEquals(200, upload.write(text.encodeToByteArray()))
                val saved = upload.open("commit")
                assertEquals(200, saved.status)
                assertEquals("published", saved.getValue("version").jsonPrimitive.content)
                upload.cancel()
                assertEquals(text, root.resolve("note.txt").readText())
                verify("note.txt")
            }
            save("first", false)
            save("second", true)
            val rename = session.transfer().rename("/$mount/note.txt", "/$mount/moved.txt")
            assertEquals(200, rename.status)
            assertEquals("second", root.resolve("moved.txt").readText())
            verify("moved.txt")
            assertEquals(200, session.transfer().open("remove", "/$mount/moved.txt").status)
            verify()
            assertEquals(200, session.transfer().open("mkdir", "/$mount/archive").status)
            phone.refresh()
            verify("archive")
            phone.setReadOnly(mount, true)
            phone.setReadOnly(mount, false)
            assertEquals(403, running.open("checkSearch").status)
            val mounted = session.search("/$mount")
            phone.remove(mount)
            assertEquals(403, mounted.open("checkSearch").status)
        }

    @Test
    fun homeSearchUsesRelativeMountPathsAndOnlyCurrentlyGrantedTrees() = runTest {
        installProvider()
        val store =
            FolderStore(
                PreferenceDataStoreFactory.create(scope = backgroundScope) {
                    File(context.cacheDir, "home-search.preferences_pb")
                },
            )
        val phone =
            PhoneFolders({ context }, "one", StandardTestDispatcher(testScheduler)) { store }
        val second = DocumentsContract.buildTreeDocumentUri(authority, "second")
        val firstMount = phone.addReadOnly(tree)
        val secondMount = phone.addReadOnly(second)
        phone.activate(Long.MAX_VALUE)
        val session = checkNotNull(phone.session)
        val transfer = session.transfer()
        val mounted = session.transfer().open("entries", "~").body
        assertEquals(listOf("Projects", "Projects"), mounted.names)
        assertEquals(
            listOf("/$firstMount", "/$secondMount"),
            mounted.getValue("entries").jsonArray.map {
                it.jsonObject.getValue("path").jsonPrimitive.content
            },
        )
        val scope = transfer.open("search", "~").body
        assertEquals(listOf(firstMount, secondMount), scope.mounts)
        val reports = transfer.page().body.handle("Reports")
        assertEquals(listOf("note.txt"), transfer.page(reports).body.names)
        assertEquals(listOf("note.pdf"), transfer.page(1).body.names)
        assertEquals(200, transfer.open("checkSearch").status)
        val scoped = session.transfer().open("search", "~/$firstMount").body
        assertFalse("mounts" in scoped)
        assertEquals(scope["revision"], scoped["revision"])
        val first = "$firstMount/Reports/note.txt"
        rootFiles = 4096
        val listing = session.transfer().open("list", "/$firstMount").body
        assertFalse(listing.getValue("truncated").jsonPrimitive.boolean)
        assertEquals("/$firstMount", listing.getValue("path").jsonPrimitive.content)
        assertEquals(listOf("Reports"), listing.directoryNames)
        val bounded = session.search("~")
        val page = bounded.page().body
        assertTrue(page.getValue("truncated").jsonPrimitive.boolean)
        assertEquals(4094, page.names.size)
        assertFalse("body" in bounded.page(1))
        rootFiles = 0
        val read = session.transfer()
        assertEquals(200, read.open("read", "~/$first").status)
        assertEquals("hello", checkNotNull(read.read()).decodeToString())
        read.cancel()
        assertEquals(403, session.transfer().openWrite("/").status)
        var cancelled = false
        val browsing = session.newTransfer(Long.MAX_VALUE) { cancelled = true }
        assertEquals(200, browsing.open("search", "~/").status)
        secondName = "Receipts"
        phone.refresh()
        assertFalse(cancelled)
        assertEquals(403, browsing.open("checkSearch").status)
        val renamed = session.transfer().open("search", "~").body
        assertNotEquals(scope["revision"], renamed["revision"])
        assertEquals(
            "Receipts",
            renamed
                .getValue("mounts")
                .jsonArray
                .last()
                .jsonObject
                .getValue("name")
                .jsonPrimitive
                .content,
        )
        phone.remove(firstMount)
        assertTrue(cancelled)
        val home = session.transfer().open("list", "~").body
        val remaining = home.getValue("directories").jsonArray.single().jsonObject
        assertEquals("Receipts", remaining.getValue("name").jsonPrimitive.content)
        assertEquals(secondMount, remaining.getValue("mount").jsonPrimitive.content)
        val remainingScope = session.transfer().open("search", "/").body
        assertEquals(listOf(secondMount), remainingScope.mounts)
        val active = session.search("/$secondMount")
        phone.resolver.releasePersistableUriPermission(second, flags)
        assertEquals(403, active.open("checkSearch").status)
        assertEquals(403, session.transfer().open("search", "/$secondMount").status)
        assertTrue(session.transfer().open("search", "~").body.mounts.isEmpty())
        phone.refresh()
        val lost = checkNotNull(phone.state.value.entries).single()
        assertEquals(FolderMode.Lost, lost.mode)
        assertEquals("Receipts", lost.folder.name)
        phone.deactivate()
    }

    @Test
    fun onlyStartedTransfersShowActivityWhileOtherRequestsArePending() = runTest {
        installProvider()
        val phone = PhoneFolders({ context }, "test-activity")
        val mount = phone.addReadOnly(tree)
        val otherMount =
            phone.addReadOnly(DocumentsContract.buildTreeDocumentUri(authority, "second"))
        val path = "/$mount/Reports/note.txt"
        phone.activate(Long.MAX_VALUE)
        val session = checkNotNull(phone.session)
        try {
            val listing = session.transfer()
            assertEquals(200, listing.open("list", "/$mount").status)
            var cancelled = false
            val search = session.newTransfer(Long.MAX_VALUE) { cancelled = true }
            val result = search.open("search", "/$otherMount")
            assertEquals(200, result.status)
            listing.cancel()
            assertTrue(phone.activity.value.isEmpty())

            val denied = session.transfer()
            assertEquals(403, denied.openWrite("/$otherMount/note.pdf").status)
            // The host can reject a range after discovering the descriptor length.
            val abandoned = session.transfer()
            val opened = abandoned.open("read", path)
            assertEquals("5", opened.getValue("length").jsonPrimitive.content)
            assertTrue(phone.activity.value.isEmpty())
            abandoned.cancel()
            val read = session.transfer()
            assertEquals(200, read.open("read", path).status)
            assertEquals("hello", checkNotNull(read.read()).decodeToString())
            assertEquals(mapOf(mount to false), phone.activity.value)
            read.cancel()
            assertTrue(phone.activity.value.isEmpty())
            phone.remove(otherMount)
            assertTrue(cancelled)
        } finally {
            phone.deactivate()
        }
    }

    @Test
    fun serviceUsesVirtualPathsAndCancelsReadsOnRemovalOrSessionEnd() = runTest {
        installProvider(listedSize = 2)
        val store =
            FolderStore(
                PreferenceDataStoreFactory.create(scope = backgroundScope) {
                    File(context.cacheDir, "transfers.preferences_pb")
                },
            )
        val phone =
            PhoneFolders({ context }, "one", StandardTestDispatcher(testScheduler)) { store }
        val selection = phone.inspectSelection(tree, flags, null)
        phone.add(selection, false)
        val mount = selection.entry.folder.mount
        val path = "/$mount/Reports/note.txt"
        phone.activate(Long.MAX_VALUE)
        val session = checkNotNull(phone.session)
        val root = session.transfer().open("list", "~").body
        val only = root.getValue("directories").jsonArray.single().jsonObject
        assertEquals(mount, only.getValue("mount").jsonPrimitive.content)
        assertEquals("Projects", only.getValue("name").jsonPrimitive.content)
        assertFalse(root.toString().contains(authority))
        val search = session.search("/$mount")
        val reports = search.page().body.handle("Reports")
        assertEquals(listOf("note.txt"), search.page(reports).body.names)
        assertEquals(400, session.transfer().open("read", "/$mount/Reports").status)
        assertEquals(400, session.transfer().open("list", path).status)
        assertEquals(404, session.transfer().open("read", "/$mount/missing").status)
        assertEquals(403, session.transfer().openWrite(path).status)
        assertEquals(403, session.transfer().open("read", "/unknown/secret").status)
        assertEquals(403, session.transfer(0).open("read", path).status)
        assertEquals(400, session.transfer().open("read", "/$mount/../x").status)
        extraRows = 4096
        duplicate = true
        assertEquals(409, session.transfer().open("read", path).status)
        duplicate = false
        val read = session.transfer()
        val result = read.open("read", path)
        assertEquals(200, result.status)
        assertEquals("5", result.getValue("length").jsonPrimitive.content)
        assertEquals(200, read.selectRange(1, 3))
        val note = File(context.cacheDir, "note.txt")
        note.writeText("he")
        val first = read.read()
        note.appendText("llo")
        assertArrayEquals("ll".encodeToByteArray(), read.read())
        assertArrayEquals("e".encodeToByteArray(), first)
        assertNull(read.read())
        read.cancel()
        extraRows = 0
        val paused = session.transfer()
        assertEquals(200, paused.open("read", path).status)
        phone.deactivate()
        phone.activate(Long.MAX_VALUE)
        assertEquals(403, paused.selectRange(1, 3))
        assertThrows(SecurityException::class.java) { paused.read() }
        assertEquals(403, session.transfer().open("list", "~").status)
        // Revoke between chunks, while the stream still has data available.
        File(context.cacheDir, "note.txt").writeBytes(ByteArray(128 * 1024))
        var cancelled = 0
        val active = checkNotNull(phone.session).newTransfer(Long.MAX_VALUE) { cancelled++ }
        assertEquals(200, active.open("read", path).status)
        assertTrue(checkNotNull(active.read()).isNotEmpty())
        assertEquals(false, phone.activity.value[mount])
        phone.remove(mount)
        assertEquals(1, cancelled)
        active.cancel()
        assertEquals(1, cancelled)
        assertThrows(SecurityException::class.java) { active.read() }
        assertTrue(phone.activity.value.isEmpty())
        phone.deactivate()
    }
}
