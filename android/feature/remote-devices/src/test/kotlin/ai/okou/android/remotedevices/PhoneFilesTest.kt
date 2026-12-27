package ai.okou.android.remotedevices

import android.content.ContentResolver
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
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
import java.util.Base64
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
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
internal class PhoneFilesTest : PhoneFileFixture() {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private suspend fun PhoneFolders.addReadOnly(uri: Uri): String {
        val selected = inspectSelection(uri, flags, null)
        add(selected, true)
        return selected.entry.folder.mount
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
