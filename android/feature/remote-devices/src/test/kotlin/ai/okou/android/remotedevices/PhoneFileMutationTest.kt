package ai.okou.android.remotedevices

import android.content.Intent
import android.database.MatrixCursor
import android.os.Bundle
import android.os.CancellationSignal
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.system.Os
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-mdpi")
internal class PhoneFileMutationTest : PhoneFileFixture() {
    private var onDirectoryClosed: (() -> Unit)? = null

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
                        AutoCloseable { onDirectoryClosed?.invoke() },
                        { dir.path },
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
                assertEquals(created, "changed" in result)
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
            assertFalse("changed" in blocked)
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
            // Both grants remain writable, but reopening the destination finds another volume.
            afterLocalListing = { listed ->
                if (listed == other) {
                    afterLocalListing = null
                    otherDevice = 2L
                }
            }
            val conflict = session.transfer().rename(source, "/$b/new")
            assertEquals(409, conflict.status)
            assertEquals("directory_changed", conflict.getValue("reason").jsonPrimitive.content)
            assertFalse("changed" in conflict)
            assertEquals("new", file.readText())
            assertFalse(other.resolve("new").exists())
            otherDevice = 1L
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
            onDirectoryClosed = {
                if (!file.exists()) {
                    onDirectoryClosed = null
                    phone.resolver.releasePersistableUriPermission(firstUri, flags)
                }
            }
            val interrupted =
                session.transfer().open("remove", "/$a/folder") { put("recursive", true) }
            assertEquals(403, interrupted.status)
            assertTrue(interrupted.getValue("changed").jsonPrimitive.boolean)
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
                    PhoneDirectory(
                        dir,
                        1L to dir.path.hashCode().toLong(),
                        AutoCloseable { onDirectoryClosed?.invoke() },
                        { dir.path },
                    ) { from, to, mode ->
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
    fun losingWriteAccessAtPublicationPreservesTheTargetAndDiscardsStaging() =
        withWritableFolder { root, session, mount ->
            val target = root.resolve("note.txt").apply { writeText("keep") }
            val upload = session.transfer()
            assertEquals(200, upload.openWrite("/$mount/note.txt").status)
            assertEquals(200, upload.write("replacement".encodeToByteArray()))
            val resolver = session.owner.resolver
            val uri = resolver.persistedUriPermissions.single().uri
            // Revoke after commitUpload's initial check, during the final parent validation.
            afterLocalListing = {
                resolver.releasePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            }
            assertEquals(403, upload.open("commit").status)
            assertTrue(resolver.persistedUriPermissions.single().isReadPermission)
            val closed = CompletableDeferred<Unit>()
            onDirectoryClosed = { closed.complete(Unit) }
            upload.cancel()
            closed.await()
            assertEquals(listOf(target), root.listFiles()?.toList())
            assertEquals("keep", target.readText())
            resolver.takePersistableUriPermission(uri, flags)
            assertEquals(403, upload.write(byteArrayOf(1)))
            session.owner.deactivate()
            session.owner.activate(Long.MAX_VALUE)
            assertEquals(403, upload.open("commit").status)
        }

    @Test
    fun recursiveChangesDoNotRescanAncestorsForEachChild() =
        withWritableFolder { root, session, mount ->
            val parts = List(6) { "dir$it" }
            val path = parts.joinToString("/")
            var listings = 0
            afterLocalListing = { listings++ }
            fun mkdir() = session.transfer().open("mkdir", "/$mount/$path") { put("parents", true) }
            assertTrue(mkdir().getValue("created").jsonPrimitive.boolean)
            assertTrue(listings <= 2 * parts.size)
            listings = 0
            assertFalse(mkdir().getValue("created").jsonPrimitive.boolean)
            assertEquals(parts.size, listings)
            val folder = root.resolve(path)
            repeat(32) { folder.resolve("note$it").writeText("text") }
            listings = 0
            val result =
                session.transfer().open("remove", "/$mount/$path") { put("recursive", true) }
            assertEquals(200, result.status)
            assertFalse(folder.exists())
            assertTrue(listings <= 2 * parts.size)
        }

    private fun PhoneFileTransfer.removeTree(path: String) =
        open("remove", path) { put("recursive", true) }

    @Test
    fun recursiveRemoveChecksTheTailForDuplicatesAndSkipsTheEmptyFinalQuery() =
        withWritableFolder { root, session, mount ->
            val folder = root.resolve("folder").apply { mkdir() }
            repeat(4095) { folder.resolve("note$it").createNewFile() }
            // The parent fills its window. The nested directory needs a second batch.
            val nested = folder.resolve("nested").apply { mkdir() }
            repeat(1025) { nested.resolve("child$it").createNewFile() }
            val path = "/$mount/folder"
            afterLocalListing = { parent ->
                if (parent == folder) {
                    newRow()
                        .add(Document.COLUMN_DOCUMENT_ID, "r/folder/alias")
                        .add(Document.COLUMN_DISPLAY_NAME, "note0")
                }
            }
            // A cursor window can fail while collecting the batch or checking its tail.
            val normalCursor = childCursor
            for (unread in listOf(1, 4096)) {
                childCursor = { parent, columns ->
                    object : MatrixCursor(columns) {
                        override fun onMove(oldPosition: Int, newPosition: Int): Boolean {
                            if (parent == "r/folder" && newPosition == unread) return false
                            return super.onMove(oldPosition, newPosition)
                        }
                    }
                }
                val incomplete = session.transfer().removeTree(path)
                assertEquals(500, incomplete.status)
                assertFalse("changed" in incomplete)
                assertEquals(4096, checkNotNull(folder.list()).size)
            }

            childCursor = normalCursor
            val ambiguous = session.transfer().removeTree(path)
            assertEquals(409, ambiguous.status)
            assertEquals("ambiguous_name", ambiguous.getValue("reason").jsonPrimitive.content)
            assertFalse("changed" in ambiguous)
            assertEquals(4096, checkNotNull(folder.list()).size)

            var listings = 0
            afterLocalListing = { if (it == folder) listings++ }
            assertEquals(200, session.transfer().removeTree(path).status)
            assertFalse(folder.exists())
            assertEquals(1, listings)
        }

    @Test
    fun recursiveRemoveRejectsIncompleteListingsAndStaleChildTypes() =
        withWritableFolder { root, session, mount ->
            val folder = root.resolve("folder").apply { mkdir() }
            val note = folder.resolve("note").apply { writeText("keep") }
            val path = "/$mount/folder"
            // The provider reports an incomplete result only after yielding the last row.
            loadingDirectory = "r/folder"
            childCursor = { parent, columns ->
                object : MatrixCursor(columns) {
                    override fun getExtras(): Bundle {
                        if (parent != loadingDirectory || !isAfterLast) return super.getExtras()
                        return Bundle().apply { putBoolean(DocumentsContract.EXTRA_LOADING, true) }
                    }
                }
            }
            val incomplete = session.transfer().removeTree(path)
            assertEquals(500, incomplete.status)
            assertFalse("changed" in incomplete)
            assertEquals("keep", note.readText())

            loadingDirectory = null
            afterLocalListing = { parent ->
                if (parent == folder) {
                    Files.move(note.toPath(), root.resolve("moved").toPath())
                    assertTrue(note.mkdir())
                }
            }
            val stale = session.transfer().removeTree(path)
            assertEquals(403, stale.status)
            assertFalse("changed" in stale)
            assertTrue(note.isDirectory)
            assertEquals("keep", root.resolve("moved").readText())
        }

    @Test
    fun recursiveRemoveStopsBetweenSiblingsOnRevocationOrCancellationAndCanRetry() =
        withWritableFolder { root, session, mount ->
            val resolver = session.owner.resolver
            val uri = resolver.persistedUriPermissions.single().uri
            val path = "/$mount/folder"
            for (revoke in listOf(true, false)) {
                val folder = root.resolve("folder").apply { mkdir() }
                repeat(2) { folder.resolve("note$it").writeText("keep") }
                val transfer = session.transfer()
                onChildCheck = {
                    if (it.startsWith("r/folder/") && checkNotNull(folder.list()).size == 1) {
                        onChildCheck = null
                        if (revoke) resolver.releasePersistableUriPermission(uri, flags)
                        else transfer.cancel()
                    }
                }
                val partial = transfer.removeTree(path)
                assertEquals(403, partial.status)
                assertTrue(partial.getValue("changed").jsonPrimitive.boolean)
                assertEquals("keep", checkNotNull(folder.listFiles()).single().readText())
                if (revoke) resolver.takePersistableUriPermission(uri, flags)
                assertEquals(200, session.transfer().removeTree(path).status)
                assertFalse(folder.exists())
            }
        }

    @Test
    fun recursiveRemoveStopsWhenThePinnedDirectoryMovesDuringListing() {
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "move").toFile()
        installProvider(localRoot = root)
        val folder = root.resolve("folder").apply { mkdir() }
        folder.resolve("note").writeText("original")
        val moved = root.resolve("moved")
        val uri = DocumentsContract.buildTreeDocumentUri(localAuthority, "r")
        val tree =
            DocumentTree(context.contentResolver, uri, CancellationSignal()) { _, document, _ ->
                val dir =
                    when (DocumentsContract.getDocumentId(document)) {
                        "r" -> root
                        "r/folder" -> {
                            // An open descriptor will still address the original after the rename.
                            afterLocalListing = {
                                afterLocalListing = null
                                Files.move(folder.toPath(), moved.toPath())
                                assertTrue(folder.mkdir())
                                folder.resolve("note").writeText("replacement")
                            }
                            moved
                        }
                        else -> error("Unexpected document")
                    }
                PhoneDirectory(
                    dir,
                    1L to dir.path.hashCode().toLong(),
                    AutoCloseable {},
                    { dir.path },
                ) { _, _, _ ->
                    error("Unexpected rename")
                }
            }
        val failure =
            assertThrows(FileOperationFailure::class.java) {
                tree.remove(listOf("folder"), true) { it() }
            }
        assertEquals(409, failure.status)
        assertEquals("directory_changed", failure.reason)
        assertEquals("original", moved.resolve("note").readText())
        assertEquals("replacement", folder.resolve("note").readText())
    }

    @Test
    fun recursiveRemovePreservesReplacementsAfterListingAnEmptyDirectory() =
        withWritableFolder { root, session, mount ->
            for (path in listOf("empty", "outer/sub")) {
                val folder = root.resolve(path).apply { mkdirs() }
                val moved = root.resolve("moved-${folder.name}")
                afterLocalListing = { listed ->
                    if (listed == folder) {
                        afterLocalListing = null
                        Files.move(folder.toPath(), moved.toPath())
                        if (path == "empty") folder.writeText("keep")
                        else assertTrue(folder.mkdir())
                    }
                }
                val result =
                    session.transfer().open("remove", "/$mount/${path.substringBefore('/')}") {
                        put("recursive", true)
                    }
                assertEquals(409, result.status)
                assertEquals("directory_changed", result.getValue("reason").jsonPrimitive.content)
                assertFalse("changed" in result)
                assertTrue(moved.isDirectory)
                if (path == "empty") assertEquals("keep", folder.readText())
                else assertTrue(folder.isDirectory)
            }
        }

    @Test
    fun recursiveRemoveReportsProgressWhenTheLastDirectoryIsReplaced() =
        withWritableFolder { root, session, mount ->
            val dir = root.resolve("folder").apply { mkdir() }
            val child = dir.resolve("note").apply { writeText("old") }
            val moved = root.resolve("moved")
            onRootQuery = {
                if (!child.exists()) {
                    onRootQuery = null
                    Files.move(dir.toPath(), moved.toPath())
                    dir.writeText("keep")
                }
            }
            val result =
                session.transfer().open("remove", "/$mount/folder") { put("recursive", true) }
            assertEquals(409, result.status)
            assertEquals("directory_changed", result.getValue("reason").jsonPrimitive.content)
            assertTrue(result.getValue("changed").jsonPrimitive.boolean)
            assertTrue(checkNotNull(moved.list()).isEmpty())
            assertEquals("keep", dir.readText())
        }

    private fun pinnedTree(root: File, handles: Path): DocumentTree {
        installProvider(localRoot = root)
        val uri = DocumentsContract.buildTreeDocumentUri(localAuthority, "r")
        return DocumentTree(context.contentResolver, uri, CancellationSignal()) { _, document, _ ->
            val id = DocumentsContract.getDocumentId(document)
            val handle = handles.resolve(id.substringAfter('/', ""))
            PhoneDirectory(
                handle.toFile(),
                1L to handle.hashCode().toLong(),
                AutoCloseable {},
                { handle.toRealPath().toString() },
            ) { from, to, _ ->
                Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
                null
            }
        }
    }

    private fun movePinnedFolder(folder: File, handle: Path, moved: File) {
        Files.move(folder.toPath(), moved.toPath())
        // Like an open descriptor, the handle follows the original directory.
        val link = Files.createSymbolicLink(handle.resolveSibling("next"), moved.toPath())
        Files.move(link, handle, StandardCopyOption.REPLACE_EXISTING)
        assertTrue(folder.mkdir())
    }

    @Test
    fun recursiveRemoveStopsBeforeDeletingChildrenWhenTheMountMoves() {
        val parent = Files.createTempDirectory(context.cacheDir.toPath(), "move").toFile()
        val root = parent.resolve("root").apply { mkdir() }
        val folder = root.resolve("folder").apply { mkdir() }
        folder.resolve("note").writeText("original")
        val handle = Files.createSymbolicLink(parent.resolve("pin").toPath(), root.toPath())
        val tree = pinnedTree(root, handle)
        val moved = parent.resolve("moved")
        val failure =
            assertThrows(FileOperationFailure::class.java) {
                tree.remove(listOf("folder"), true) { commit ->
                    if (!moved.exists()) {
                        movePinnedFolder(root, handle, moved)
                        assertTrue(folder.mkdir())
                        folder.resolve("note").writeText("replacement")
                    }
                    commit()
                }
            }
        assertEquals(409, failure.status)
        assertEquals("directory_changed", failure.reason)
        assertEquals("original", moved.resolve("folder/note").readText())
        assertEquals("replacement", folder.resolve("note").readText())
    }

    @Test
    fun renameStopsIfEitherParentMovesWhileWaitingToCommit() {
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "parents").toFile()
        val handles = Files.createTempDirectory(context.cacheDir.toPath(), "pins")
        val tree = pinnedTree(root, handles)
        fun folder(name: String, contents: String): File {
            val dir = root.resolve(name).apply { mkdir() }
            dir.resolve("note").writeText(contents)
            Files.createSymbolicLink(handles.resolve(name), dir.toPath())
            return dir
        }
        for (side in listOf("source", "target")) {
            val source = folder("from-$side", "original")
            val target = folder("to-$side", "existing")
            val parent = if (side == "source") source else target
            val moved = root.resolve("moved-$side")
            val failure =
                assertThrows(FileOperationFailure::class.java) {
                    tree.rename(
                        listOf(source.name, "note"),
                        tree,
                        listOf(target.name, "note"),
                        true,
                    ) { commit ->
                        movePinnedFolder(parent, handles.resolve(parent.name), moved)
                        parent.resolve("note").writeText("replacement")
                        commit()
                    }
                }
            assertEquals(409, failure.status)
            assertEquals("directory_changed", failure.reason)
            assertEquals("replacement", parent.resolve("note").readText())
            assertEquals(
                "original",
                handles.resolve(source.name).resolve("note").toFile().readText(),
            )
            assertEquals(
                "existing",
                handles.resolve(target.name).resolve("note").toFile().readText(),
            )
        }
    }

    @Test
    fun renamePreservesASourceReplacedDuringDestinationLookup() =
        withWritableFolder { root, session, mount ->
            val source = root.resolve("note").apply { writeText("original") }
            val moved = root.resolve("moved")
            val target = root.resolve("dest").apply { mkdir() }
            afterLocalListing = { listed ->
                if (listed == target) {
                    afterLocalListing = null
                    Files.move(source.toPath(), moved.toPath())
                    source.writeText("keep")
                }
            }
            val result = session.transfer().rename("/$mount/note", "/$mount/dest/note")
            assertEquals(409, result.status)
            assertEquals("directory_changed", result.getValue("reason").jsonPrimitive.content)
            assertFalse("changed" in result)
            assertEquals("original", moved.readText())
            assertEquals("keep", source.readText())
            assertFalse(target.resolve("note").exists())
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
            assertFalse("changed" in stale)
            assertEquals("unowned", stage.readText())
        }

    @Test
    fun mkdirReportsOnlyAncestorsCreatedByThisRequest() =
        withWritableFolder { root, session, mount ->
            val parent = root.resolve("parent")
            afterLocalListing = {
                if (parent.isDirectory) {
                    afterLocalListing = null
                    parent.resolve("busy").writeText("occupied")
                }
            }
            for (changed in listOf(true, false)) {
                val result =
                    session.transfer().open("mkdir", "/$mount/parent/busy") { put("parents", true) }
                assertEquals(409, result.status)
                assertEquals(changed, "changed" in result)
            }
            val other = root.resolve("other")
            afterLocalListing = {
                if (other.isDirectory) {
                    afterLocalListing = null
                    assertTrue(other.resolve("leaf").mkdir())
                }
            }
            val result =
                session.transfer().open("mkdir", "/$mount/other/leaf") { put("parents", true) }
            assertEquals(200, result.status)
            assertFalse(result.getValue("created").jsonPrimitive.boolean)
            assertTrue(result.getValue("changed").jsonPrimitive.boolean)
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
}
