package ai.okou.android.remotedevices

import android.database.MatrixCursor
import android.os.Bundle
import android.provider.DocumentsContract
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import android.system.StructTimespec
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import java.io.File
import java.nio.file.Files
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
import org.robolectric.shadow.api.Shadow

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-mdpi")
internal class PhoneFileMutationTest : PhoneFileFixture() {
    @Test
    fun safMutationsHandleMkdirSameTreeMoveCrossTreeRejectAndRemoveSafely() = runTest {
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "source").toFile()
        val other = Files.createTempDirectory(context.cacheDir.toPath(), "target").toFile()
        installProvider(localRoot = root, otherRoot = other)
        val store =
            FolderStore(
                PreferenceDataStoreFactory.create(scope = backgroundScope) {
                    File(context.cacheDir, "two-trees.preferences_pb")
                },
            )
        val phone =
            PhoneFolders({ context }, "two-trees", StandardTestDispatcher(testScheduler)) { store }
        suspend fun select(id: String): String {
            val uri = DocumentsContract.buildTreeDocumentUri(localAuthority, id)
            val selection = phone.inspectSelection(uri, flags, null)
            assertEquals(FolderMode.Writable, selection.entry.mode)
            phone.add(selection, false)
            return selection.entry.folder.mount
        }
        val a = select("r")
        val b = select("second")
        phone.activate(Long.MAX_VALUE)
        val session = checkNotNull(phone.session)
        val source = "/$a/folder/sub/note"
        val destination = "/$b/note"
        fun rename(from: String, to: String, overwrite: Boolean = false) =
            session.transfer().open("rename") {
                put("source", from)
                put("destination", to)
                put("overwrite", overwrite)
            }
        fun remove(path: String, recursive: Boolean = false) =
            session.transfer().open("remove", path) { put("recursive", recursive) }
        try {
            // A concurrent creator supplies the parent before createDocument runs; SAF
            // auto-renames the stray "folder (1)", which mkdir must clean up and reuse.
            onBeforeCreate = { parent, name ->
                if (parent == root && name == "folder") {
                    onBeforeCreate = null
                    Files.createDirectory(root.resolve("folder").toPath())
                }
            }
            for (created in listOf(true, false)) {
                val result =
                    session.transfer().open("mkdir", "/$a/folder/sub") { put("parents", true) }
                assertEquals(200, result.status)
                assertEquals(created, result.getValue("created").jsonPrimitive.boolean)
                assertEquals(created, "changed" in result)
            }
            assertFalse(root.resolve("folder (1)").exists())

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
            assertFalse(root.resolve("busy (1)").exists())

            val file = root.resolve("folder/sub/note").apply { writeText("new") }
            val old = other.resolve("note").apply { writeText("old") }
            // rename(overwrite=true) is unsupported on SAF (501), and read-only checks still run.
            phone.setReadOnly(b, true)
            assertEquals(403, rename(source, destination, overwrite = true).status)
            phone.setReadOnly(b, false)
            assertEquals(501, rename(source, destination, overwrite = true).status)
            assertEquals(501, rename(source, "/$b/fresh").status)
            assertEquals("old", old.readText())
            assertEquals("new", file.readText())

            // Same-tree cross-directory move + rename works cleanly, even when both
            // targetParent/sourceName and sourceParent/destName are occupied.
            root.resolve("folder/note").writeText("dest-sibling")
            root.resolve("folder/sub/renamed.txt").writeText("source-sibling")
            val moved = rename(source, "/$a/folder/renamed.txt")
            assertEquals(200, moved.status)
            assertTrue(moved.getValue("changed").jsonPrimitive.boolean)
            assertFalse(file.exists())
            assertEquals("new", root.resolve("folder/renamed.txt").readText())
            assertEquals("dest-sibling", root.resolve("folder/note").readText())
            assertEquals("source-sibling", root.resolve("folder/sub/renamed.txt").readText())

            // Existing destination rejects rename with 409 without auto-renaming.
            val occupied = rename("/$a/folder/renamed.txt", "/$a/folder/note")
            assertEquals(409, occupied.status)
            assertEquals("already_exists", occupied.getValue("reason").jsonPrimitive.content)
            assertFalse(root.resolve("folder/note (1)").exists())

            // Non-recursive remove refuses to delete non-empty dirs despite AOSP deleteDocument.
            assertEquals(403, remove("/$a", recursive = true).status)
            val nonempty = remove("/$a/folder")
            assertEquals(409, nonempty.status)
            assertEquals("directory_not_empty", nonempty.getValue("reason").jsonPrimitive.content)
            assertTrue(root.resolve("folder/renamed.txt").exists())

            // Recursive remove stops on revocation and reports partial progress.
            val removing = session.transfer()
            onBeforeDelete = { deleting ->
                if (deleting.parentFile == root.resolve("folder/sub")) {
                    onBeforeDelete = null
                    removing.revoke()
                }
            }
            val interrupted = removing.open("remove", "/$a/folder") { put("recursive", true) }
            assertEquals(403, interrupted.status)
            assertTrue(root.resolve("folder").isDirectory)

            assertEquals(200, remove("/$a/folder", recursive = true).status)
            assertFalse(root.resolve("folder").exists())
            assertEquals("old", old.readText())
        } finally {
            phone.deactivate()
        }
    }

    @Test
    fun safCreateGuardsAgainstMimeExtensionDriftAndCollisionRenames() =
        withWritableFolder { root, session, mount ->
            // Provider appends ".txt" to extensionless file -> renameDocument fixes exact name.
            appendMimeExtension = ".txt"
            val create = session.transfer()
            assertEquals(200, create.openWrite("/$mount/Makefile", overwrite = false).status)
            assertEquals(200, create.write("all:\n".encodeToByteArray()))
            assertEquals(200, create.open("commit").status)
            create.cancel()
            assertEquals("all:\n", root.resolve("Makefile").readText())
            assertFalse(root.resolve("Makefile.txt").exists())

            // If provider appends an extension AND refuses rename, clean up and fail with 501.
            rejectRename = true
            val rejected = session.transfer()
            assertEquals(200, rejected.openWrite("/$mount/README", overwrite = false).status)
            assertEquals(200, rejected.write("hello".encodeToByteArray()))
            assertEquals(501, rejected.open("commit").status)
            rejected.cancel()
            assertFalse(root.resolve("README").exists())
            assertFalse(root.resolve("README.txt").exists())
            appendMimeExtension = null
            rejectRename = false

            // Concurrent file creation before commit must NOT silently write "dup (1).txt".
            val racing = session.transfer()
            assertEquals(200, racing.openWrite("/$mount/dup.txt", overwrite = false).status)
            assertEquals(200, racing.write("second".encodeToByteArray()))
            root.resolve("dup.txt").writeText("first")
            val conflict = racing.open("commit")
            assertEquals(409, conflict.status)
            assertEquals("already_exists", conflict.getValue("reason").jsonPrimitive.content)
            racing.cancel()
            assertEquals("first", root.resolve("dup.txt").readText())
            assertFalse(root.resolve("dup (1).txt").exists())
        }

    @Test
    fun nonLocalProviderIsWritableWhenFlagSupportsCreateAndReadOnlyOtherwise() = runTest {
        installProvider()
        val store =
            FolderStore(
                PreferenceDataStoreFactory.create(scope = backgroundScope) {
                    File(context.cacheDir, "provider-mode.preferences_pb")
                },
            )
        val phone =
            PhoneFolders({ context }, "provider-mode", StandardTestDispatcher(testScheduler)) {
                store
            }
        assertEquals(FolderMode.Writable, phone.inspectSelection(tree, flags, null).entry.mode)
        rootSupportsCreate = false
        assertEquals(FolderMode.ReadOnly, phone.inspectSelection(tree, flags, null).entry.mode)
        rootSupportsCreate = true
    }

    @Test
    @Config(shadows = [CountingDocumentResolver::class])
    fun writeChecksSystemAccessOnceAcrossChunksAndPublication() =
        withWritableFolder { root, session, mount ->
            val resolver = Shadow.extract<CountingDocumentResolver>(session.owner.resolver)
            val upload = session.transfer()
            var listings = 0
            afterLocalListing = { listings++ }
            resolver.queries = 0
            assertEquals(200, upload.openWrite("/$mount/note.txt", false).status)
            repeat(8) { assertEquals(200, upload.write(byteArrayOf(it.toByte()))) }
            assertEquals(200, upload.open("commit").status)
            assertEquals(1, resolver.queries)
            assertEquals(1, listings)
            assertEquals(8L, root.resolve("note.txt").length())
            upload.cancel()
        }

    @Test
    fun losingWriteAccessOrCancellingPreservesTheTargetAndLeavesNoTempFiles() =
        withWritableFolder { root, session, mount ->
            val target = root.resolve("note.txt").apply { writeText("keep") }
            val cancelled = session.transfer()
            assertEquals(200, cancelled.openWrite("/$mount/note.txt").status)
            assertEquals(200, cancelled.write("partial".encodeToByteArray()))
            cancelled.cancel()
            assertEquals("keep", target.readText())
            assertEquals(listOf(target), root.listFiles()?.toList())

            val upload = session.transfer()
            assertEquals(200, upload.openWrite("/$mount/note.txt").status)
            assertEquals(200, upload.write("replacement".encodeToByteArray()))
            session.owner.setReadOnly(mount, true)
            assertEquals(403, upload.open("commit").status)
            assertEquals(listOf(target), root.listFiles()?.toList())
            assertEquals("keep", target.readText())
            session.owner.setReadOnly(mount, false)
            assertEquals(403, upload.write(byteArrayOf(1)))
            session.owner.deactivate()
            session.owner.activate(Long.MAX_VALUE)
            assertEquals(403, upload.open("commit").status)
        }

    private fun PhoneFileTransfer.removeTree(path: String) =
        open("remove", path) { put("recursive", true) }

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

            // A child deleted externally between listing and per-child commit maps to 404.
            val vanishedFolder = root.resolve("vanished").apply { mkdir() }
            val vanishedFile = vanishedFolder.resolve("gone.txt").apply { writeText("temp") }
            afterLocalListing = { parent ->
                if (parent == vanishedFolder) assertTrue(vanishedFile.delete())
            }
            val missing = session.transfer().removeTree("/$mount/vanished")
            assertEquals(404, missing.status)
            assertFalse("changed" in missing)
            assertTrue(vanishedFolder.isDirectory)

            // A new file dropped into a subdirectory before its delete commit stops with 409.
            val nested = root.resolve("nested").apply { mkdir() }
            val sub = nested.resolve("sub").apply { mkdir() }
            sub.resolve("old.txt").writeText("old")
            var injected = false
            onDocumentQuery = { id ->
                if (!injected && id == "r/nested/sub") {
                    injected = true
                    sub.resolve("fixed.txt").writeText("secret")
                }
            }
            val changed = session.transfer().removeTree("/$mount/nested")
            onDocumentQuery = null
            assertEquals(409, changed.status)
            assertEquals("directory_changed", changed.getValue("reason").jsonPrimitive.content)
            assertEquals("secret", sub.resolve("fixed.txt").readText())
        }

    @Test
    fun renameRollsBackCrossDirectoryMoveWhenSecondStepCollides() =
        withWritableFolder { root, session, mount ->
            val src = root.resolve("src").apply { mkdir() }
            val dst = root.resolve("dst").apply { mkdir() }
            src.resolve("a.txt").writeText("keep")
            onBeforeRename = { file, displayName ->
                if (file.parentFile == dst && displayName == "b.txt") {
                    dst.resolve("b.txt").writeText("other")
                }
            }
            val reply = session.transfer().rename("/$mount/src/a.txt", "/$mount/dst/b.txt")
            onBeforeRename = null
            assertEquals(409, reply.status)
            assertEquals("already_exists", reply.getValue("reason").jsonPrimitive.content)
            assertFalse("changed" in reply)
            assertEquals("keep", src.resolve("a.txt").readText())
            assertEquals("other", dst.resolve("b.txt").readText())
            assertEquals(listOf("b.txt"), dst.list()?.toList())
        }

    @Test
    fun renameRejectsMovingDirectoryIntoDescendantWithoutMutatingSource() =
        withWritableFolder { root, session, mount ->
            val dir = root.resolve("dir").apply { mkdir() }
            val sub = dir.resolve("sub").apply { mkdir() }
            // Occupy destParent/sourceName so canRenameFirst would have fired without the guard.
            sub.resolve("dir").writeText("keep")
            dir.resolve("inside.txt").writeText("data")

            val reply = session.transfer().rename("/$mount/dir", "/$mount/dir/sub/renamed")
            assertEquals(400, reply.status)
            assertFalse("changed" in reply)
            assertTrue(dir.isDirectory)
            assertFalse(root.resolve("renamed").exists())
            assertEquals("data", dir.resolve("inside.txt").readText())
            assertEquals("keep", sub.resolve("dir").readText())
        }

    @Test
    fun recursiveRemoveStopsBetweenSiblingsOnRevocationOrCancellationAndCanRetry() =
        withWritableFolder { root, session, mount ->
            val path = "/$mount/folder"
            for (revoke in listOf(true, false)) {
                val folder = root.resolve("folder").apply { mkdir() }
                repeat(2) { folder.resolve("note$it").writeText("keep") }
                val transfer = session.transfer()
                onChildCheck = {
                    if (it.startsWith("r/folder/") && checkNotNull(folder.list()).size == 1) {
                        onChildCheck = null
                        if (revoke) transfer.revoke() else transfer.cancel()
                    }
                }
                val partial = transfer.removeTree(path)
                assertEquals(403, partial.status)
                assertTrue(partial.getValue("changed").jsonPrimitive.boolean)
                assertEquals("keep", checkNotNull(folder.listFiles()).single().readText())
                assertEquals(200, session.transfer().removeTree(path).status)
                assertFalse(folder.exists())
            }
        }

    @Test
    fun metadataUsesFileFlagsAndReadOnlyFilesRejectWrite() =
        withWritableFolder { root, session, mount ->
            root.resolve("fixed.txt").writeText("fixed")
            root.resolve("normal.txt").writeText("notes")
            val listing = session.transfer().open("entries", "/$mount").body
            assertFalse(listing.getValue("incomplete").jsonPrimitive.boolean)
            assertEquals(setOf("fixed.txt", "normal.txt"), listing.names.toSet())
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
    fun uploadKeepsConcurrentEditsAndRejectsStaleExpectedVersionWithoutTruncating() =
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
            val version = checkNotNull(fileVersionToken(Os.stat(root.resolve("note.txt").path)))
            assertEquals(64, version.length)
            assertNull(fileVersionToken(Os.stat(root.path)))
            reading.cancel()

            val stale = session.transfer()
            val opened =
                stale.open("write", "/$mount/note.txt") {
                    put("overwrite", true)
                    put("expectedVersion", "stale")
                }
            assertEquals(412, opened.status)
            stale.cancel()
            assertEquals("first", root.resolve("note.txt").readText())
        }

    @Test
    @Config(shadows = [ControlledFstatOs::class])
    fun readAndConditionalWriteStayConsistentAcrossCtimeOnlyChanges() =
        withWritableFolder { root, session, mount ->
            val note = root.resolve("note.txt").apply { writeText("hello-longer") }
            var size = 12L
            var mtimeSec = 1725000000L
            var ctimeSec = 1725000000L
            ControlledFstatOs.nextStat = {
                StructStat(
                    1L,
                    2L,
                    OsConstants.S_IFREG or 0b110100100,
                    1L,
                    0,
                    0,
                    0L,
                    size,
                    StructTimespec(0L, 0L),
                    StructTimespec(mtimeSec, 123L),
                    StructTimespec(ctimeSec++, 456L),
                    4096L,
                    8L,
                )
            }
            try {
                val read1 = session.transfer()
                val opened1 = read1.open("read", "/$mount/note.txt")
                assertEquals(200, opened1.status)
                assertEquals(12L, opened1.getValue("length").jsonPrimitive.long)
                assertFalse("body" in opened1)
                val token1 = opened1.getValue("version").jsonPrimitive.content
                read1.cancel()

                // A second read after MediaProvider bumps st_ctim keeps the exact same token.
                val read2 = session.transfer()
                val opened2 = read2.open("read", "/$mount/note.txt")
                assertEquals(200, opened2.status)
                assertEquals(token1, opened2.getValue("version").jsonPrimitive.content)
                read2.cancel()

                // Conditional PUT checks version on "r" and again on "rw" while st_ctim advances.
                val update = session.transfer()
                val openedWrite =
                    update.open("write", "/$mount/note.txt") {
                        put("overwrite", true)
                        put("expectedVersion", token1)
                    }
                assertEquals(200, openedWrite.status)
                assertEquals(200, update.write("new".encodeToByteArray()))
                val committed = update.open("commit")
                assertEquals(200, committed.status)
                assertEquals(token1, committed.getValue("version").jsonPrimitive.content)
                assertEquals("new", note.readText())
                update.cancel()

                // Real content/mtime changes still invalidate the previous token with 412.
                size = 3L
                mtimeSec = 1725000010L
                val stale = session.transfer()
                val conflict =
                    stale.open("write", "/$mount/note.txt") {
                        put("overwrite", true)
                        put("expectedVersion", token1)
                    }
                assertEquals(412, conflict.status)
                assertEquals("version_mismatch", conflict.getValue("reason").jsonPrimitive.content)
                assertEquals("new", note.readText())
                stale.cancel()
            } finally {
                ControlledFstatOs.nextStat = null
            }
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
                assertTrue(saved.getValue("changed").jsonPrimitive.boolean)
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
