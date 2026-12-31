package ai.okou.android.remotedevices

import android.database.MatrixCursor
import android.os.Bundle
import android.os.CancellationSignal
import android.provider.DocumentsContract
import android.system.Os
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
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
    private var onDirectoryClosed: (() -> Unit)? = null
    private var directoryLocation: (File) -> String = { it.path }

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
            session.transfer().open("rename") {
                put("source", source)
                put("destination", destination)
                put("overwrite", true)
            }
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
                if (created) {
                    val kept = result.getValue("independentMounts").jsonArray
                    assertEquals(listOf(b), kept.map { it.jsonPrimitive.content })
                }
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
            assertEquals(501, replace().status)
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
            assertEquals(403, replace().status)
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
            // A new request must check both mounts.
            phone.resolver.releasePersistableUriPermission(secondUri, flags)
            assertEquals(403, replace().status)
            assertEquals("old", old.readText())
            assertEquals("new", file.readText())
            phone.resolver.takePersistableUriPermission(secondUri, flags)
            val moved = replace()
            assertEquals(200, moved.status)
            assertTrue(moved.getValue("independentMounts").jsonArray.isEmpty())
            assertFalse(file.exists())
            assertEquals("new", old.readText())
            file.writeText("nested")
            assertEquals(403, remove("/$a"))
            val nonempty = session.transfer().open("remove", "/$a/folder")
            assertEquals(409, nonempty.status)
            assertEquals("directory_not_empty", nonempty.getValue("reason").jsonPrimitive.content)
            val removing = session.transfer()
            onDirectoryClosed = {
                if (!file.exists()) {
                    onDirectoryClosed = null
                    removing.revoke()
                }
            }
            val interrupted = removing.open("remove", "/$a/folder") { put("recursive", true) }
            assertEquals(403, interrupted.status)
            assertTrue(interrupted.getValue("changed").jsonPrimitive.boolean)
            assertEquals(
                b,
                interrupted.getValue("independentMounts").jsonArray.single().jsonPrimitive.content,
            )
            assertFalse(file.exists())
            assertTrue(root.resolve("folder/sub").isDirectory)
            assertEquals(200, remove("/$a/folder"))
            assertFalse(root.resolve("folder").exists())
            assertEquals("new", old.readText())
        } finally {
            phone.deactivate()
        }
    }

    @Test
    fun onlyDisjointLocalSelectionsSurviveAChange() {
        fun entry(id: String, path: String?, inode: Long) =
            FolderEntry(
                PhoneFolder(id, "content://storage/tree/$id", id, false),
                FolderMode.Writable,
                path?.let { LocalRoot(File(it).toPath(), 1L to inode) },
            )
        val folders =
            FolderState(
                listOf(
                    entry("a", "/work/a", 1),
                    entry("alias", "/link", 1),
                    entry("outer", "/work", 2),
                    entry("inner", "/work/a/src", 3),
                    entry("b", "/work/ab", 4),
                    entry("provider", null, 5),
                ),
            )
        assertEquals(listOf("b"), folders.independentMounts("a", null))
        assertTrue(folders.independentMounts("a", "b").isEmpty())
        assertTrue(folders.independentMounts("provider", null).isEmpty())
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

    private fun PhoneFileTransfer.prepareTree(entries: String) =
        open("treePrepare") { put("entries", Json.parseToJsonElement(entries)) }

    private fun PhoneFileTransfer.commitTree(
        copies: String,
        skips: String = "[]",
        touches: String = "[]",
        last: Boolean = true,
    ) =
        open("treeCommit") {
            put("copies", Json.parseToJsonElement(copies))
            put("skips", Json.parseToJsonElement(skips))
            put("touches", Json.parseToJsonElement(touches))
            put("last", last)
        }

    @Test
    @Config(shadows = [CountingDocumentResolver::class])
    fun treeBatchesSiblingLookupsAndOnlyPublishesAtCommit() =
        withWritableFolder { root, session, mount ->
            val resolver = Shadow.extract<CountingDocumentResolver>(session.owner.resolver)
            val upload = session.transfer()
            val existing = root.resolve("keep").apply { writeText("original") }
            var listings = 0
            afterLocalListing = { listings++ }
            resolver.queries = 0
            assertEquals(200, upload.open("treeUpload", "/$mount").status)
            val siblings =
                (0..31).joinToString(",") { """{"file":["f$it",[1,1725000000,0,420]]}""" }
            val entries = """[{"directory":["",[0,1725000000,0,493]]},$siblings,"leave"]"""
            assertEquals(32, upload.prepareTree(entries).body.getValue("versions").jsonArray.size)
            assertEquals(200, upload.write(ByteArray(32) { it.toByte() }))
            assertEquals(listOf(existing), root.listFiles()?.toList())
            val copies = (0..31).joinToString(",") { "[$it,1,null]" }
            assertEquals(200, upload.commitTree("[$copies]").status)
            assertEquals(1, resolver.queries)
            assertEquals(1, listings)
            assertEquals("original", existing.readText())
            for (n in 0..31) assertArrayEquals(
                byteArrayOf(n.toByte()),
                root.resolve("f$n").readBytes(),
            )
            upload.cancel()
        }

    @Test
    @Config(shadows = [CountingDocumentResolver::class])
    fun newSiblingsDoNotRescanTheirParentBetweenCommits() =
        withWritableFolder { root, session, mount ->
            val resolver = Shadow.extract<CountingDocumentResolver>(session.owner.resolver)
            val siblings =
                (0..31).joinToString(",") {
                    """{"directory":["d$it",[0,0,0,493]]},{"file":["f",[1,0,0,420]]},"leave""""
                }
            val entries = """[{"directory":["",[0,0,0,493]]},$siblings,"leave"]"""
            // Drive the same commit boundaries as 32 small files or 32 separate 5 MiB
            // batches. The provider only needs one byte per file to measure cursor work.
            for (perBatch in listOf(32, 1)) {
                val parent = root.resolve("target-$perBatch").apply { mkdir() }
                val keep = parent.resolve("keep").apply { writeText("original") }
                var listings = 0
                var rows = 0
                afterLocalListing = { listed ->
                    if (listed == parent) {
                        listings++
                        rows += count
                    }
                }
                resolver.queries = 0
                val upload = session.transfer()
                assertEquals(200, upload.open("treeUpload", "/$mount/${parent.name}").status)
                assertEquals(200, upload.prepareTree(entries).status)
                for (batch in (0..31).chunked(perBatch)) {
                    assertFalse(parent.resolve("d${batch.first()}").exists())
                    val copies = batch.joinToString(",") { "[$it,1,null]" }
                    assertEquals(200, upload.write(ByteArray(perBatch) { 42 }))
                    assertEquals(
                        200,
                        upload.commitTree("[$copies]", last = batch.last() == 31).status,
                    )
                }
                assertEquals(1, resolver.queries)
                assertEquals(1, listings)
                assertEquals(1, rows)
                assertEquals("original", keep.readText())
                for (n in 0..31) assertArrayEquals(
                    byteArrayOf(42),
                    parent.resolve("d$n/f").readBytes(),
                )
                upload.cancel()
            }
        }

    @Test
    fun aDirectoryCreatedInAnEarlierWindowCannotBeRedirected() =
        withWritableFolder { root, session, mount ->
            val upload = session.transfer()
            assertEquals(200, upload.open("treeUpload", "/$mount/new").status)
            val first = """[{"directory":["",[0,0,0,493]]},{"file":["first",[1,0,0,420]]}]"""
            assertEquals(200, upload.prepareTree(first).status)
            assertEquals(200, upload.write(byteArrayOf(1)))
            assertEquals(200, upload.commitTree("[[0,1,null]]").status)
            val original = root.resolve("new")
            val moved = root.resolve("moved")
            assertTrue(original.renameTo(moved))
            assertTrue(original.mkdir())
            val next = """[{"file":["next",[1,0,0,420]]},"leave"]"""
            assertEquals(409, upload.prepareTree(next).status)
            assertFalse(original.resolve("next").exists())
            assertArrayEquals(byteArrayOf(1), moved.resolve("first").readBytes())
            upload.cancel()
        }

    @Test
    fun treeListingChargesUtf8NamesOnlyWhileTheirDirectoryIsOpen() =
        withWritableFolder { root, session, _ ->
            val child = root.resolve("a").apply { mkdir() }
            child.resolve("报").writeText("contents")
            val uri = DocumentsContract.buildTreeDocumentUri(localAuthority, "r")
            val tree = session.owner.tree(uri, CancellationSignal())
            // The parent name costs 49 bytes and the child name costs 51.
            val budget = TreeNameBudget(100)
            val dir = tree.transferChildren(tree.directory(), budget = budget).getValue("a")
            repeat(2) {
                val entries = tree.transferChildren(dir, budget = budget.child())
                assertEquals(setOf("报"), entries.keys)
            }
            val smaller = TreeNameBudget(99)
            tree.transferChildren(tree.directory(), budget = smaller)
            assertThrows(IllegalArgumentException::class.java) {
                tree.transferChildren(dir, budget = smaller.child())
            }
        }

    @Test
    fun treeRetainsSiblingDecisionsAcrossWindowsAfterCreatingADirectory() =
        withWritableFolder { root, session, mount ->
            val upload = session.transfer()
            assertEquals(200, upload.open("treeUpload", "/$mount").status)
            val first =
                """[{"directory":["",[0,0,0,493]]},{"directory":["new",[0,0,0,493]]},"leave"]"""
            assertEquals(200, upload.prepareTree(first).status)
            afterLocalListing = {
                repeat(2) { n -> newRow().add("r/other$n").add("other").add("text/plain") }
            }
            assertEquals(200, upload.commitTree("[]").status)
            assertTrue(root.resolve("new").isDirectory)
            val next = """[{"file":["note",[4,0,0,420]]},"leave"]"""
            assertEquals(200, upload.prepareTree(next).status)
            assertEquals(200, upload.write("note".encodeToByteArray()))
            assertEquals(200, upload.commitTree("[[0,4,null]]").status)
            assertEquals("note", root.resolve("note").readText())
            upload.cancel()
        }

    @Test
    fun treeCanSkipAReadOnlyFileWithoutAllowingReplacement() =
        withWritableFolder { root, session, mount ->
            val note = root.resolve("fixed.txt").apply { writeText("keep") }
            val upload = session.transfer()
            assertEquals(200, upload.open("treeUpload", "/$mount/fixed.txt").status)
            val entries = """[{"file":["",[4,1725000000,0,420]]}]"""
            val versions = upload.prepareTree(entries).body.getValue("versions").jsonArray
            assertFalse(versions.single().jsonObject.getValue("writable").jsonPrimitive.boolean)
            assertEquals(200, upload.commitTree("[]", "[0]").status)
            assertEquals("keep", note.readText())
            upload.cancel()
        }

    @Test
    fun treeSkipAndTimestampUpdateRejectAMovedParentEvenWhenThePinnedFileStillMatches() =
        withWritableFolder { root, session, mount ->
            val note = root.resolve("note").apply { writeText("keep") }
            val entries =
                """[{"directory":["",[0,0,0,493]]},{"file":["note",[4,1725000000,0,420]]},"leave"]"""
            for (touch in listOf(false, true)) {
                directoryLocation = { it.path }
                val upload = session.transfer()
                assertEquals(200, upload.open("treeUpload", "/$mount").status)
                assertEquals(200, upload.prepareTree(entries).status)
                // Like /proc/self/fd, the handle keeps working while readlink reports a new path.
                directoryLocation = { root.resolveSibling("moved").path }
                val conflict =
                    if (touch) upload.commitTree("[]", touches = "[0]")
                    else upload.commitTree("[]", skips = "[0]")
                assertEquals(409, conflict.status)
                assertEquals("directory_changed", conflict.getValue("reason").jsonPrimitive.content)
                assertEquals("keep", note.readText())
                upload.cancel()
            }
        }

    @Test
    fun treeUploadResolvesOnlyTheRequestedRootName() = withWritableFolder { root, session, mount ->
        afterLocalListing = {
            // Two unrelated documents have the same display name.
            repeat(2) { index -> newRow().add("r/other$index").add("other").add("text/plain") }
        }
        val upload = session.transfer()
        assertEquals(200, upload.open("treeUpload", "/$mount/note").status)
        assertEquals(200, upload.prepareTree("""[{"file":["",[4,1725000000,0,420]]}]""").status)
        assertEquals(200, upload.write("note".encodeToByteArray()))
        assertEquals(200, upload.commitTree("[[0,4,null]]").status)
        assertEquals("note", root.resolve("note").readText())
        upload.cancel()
        val folder = session.transfer()
        assertEquals(200, folder.open("treeUpload", "/$mount/new").status)
        val entries = """[{"directory":["",[0,0,0,493]]},"leave"]"""
        assertEquals(200, folder.prepareTree(entries).status)
        assertEquals(200, folder.commitTree("[]").status)
        assertTrue(root.resolve("new").isDirectory)
        folder.cancel()
        val ambiguous = session.transfer()
        assertEquals(409, ambiguous.open("treeUpload", "/$mount/other").status)
        ambiguous.cancel()
    }

    @Test
    fun treeBindsTheBasisAndDiscardsAnUncommittedStageOnRevocation() =
        withWritableFolder { root, session, mount ->
            val target = root.resolve("note.txt").apply { writeText("old") }
            val upload = session.transfer()
            assertEquals(200, upload.open("treeUpload", "/$mount/note.txt").status)
            val existing = upload.prepareTree("""[{"file":["",[4,1725000000,0,420]]}]""").body
            assertEquals(
                3L,
                existing
                    .getValue("versions")
                    .jsonArray
                    .single()
                    .jsonObject
                    .getValue("size")
                    .jsonPrimitive
                    .long,
            )
            val basis = upload.open("treeBasis") { put("index", 0) }.body
            assertEquals(target.path, basis.getValue("path").jsonPrimitive.content)
            assertEquals(200, upload.open("treeStage") { put("index", 0) }.status)
            assertEquals(200, upload.write("edit".encodeToByteArray()))
            val closed = CompletableDeferred<Unit>()
            onDirectoryClosed = { closed.complete(Unit) }
            session.owner.setReadOnly(mount, true)
            assertEquals(403, upload.commitTree("""[[0,4,"stale"]]""").status)
            closed.await()
            assertEquals(listOf(target), root.listFiles()?.toList())
            assertEquals("old", target.readText())
        }

    @Test
    fun treePublishesOnlyTheDirectoriesNeededByEachBatch() =
        withWritableFolder { root, session, mount ->
            // The two files together exceed the 8 MiB batch limit.
            val size = 8 * 1024 * 1024
            val entries =
                """[
                {"directory":["",[0,0,0,493]]},
                {"directory":["early",[0,0,0,493]]},{"file":["note",[4,0,0,420]]},"leave",
                {"directory":["late",[0,0,0,493]]},{"file":["data",[$size,0,0,420]]},"leave",
                {"directory":["empty",[0,0,0,493]]},"leave","leave"]
            """
            for (finish in listOf(false, true)) {
                val upload = session.transfer()
                val target = root.resolve("copy-$finish")
                assertEquals(200, upload.open("treeUpload", "/$mount/copy-$finish").status)
                assertEquals(200, upload.prepareTree(entries).status)
                assertEquals(200, upload.write("note".encodeToByteArray()))
                assertEquals(200, upload.commitTree("[[0,4,null]]", last = false).status)
                assertEquals("note", target.resolve("early/note").readText())
                assertFalse(target.resolve("late").exists())
                assertFalse(target.resolve("empty").exists())
                if (finish) {
                    assertEquals(200, upload.write(ByteArray(size)))
                    assertEquals(200, upload.commitTree("[[1,$size,null]]").status)
                    assertEquals(size.toLong(), target.resolve("late/data").length())
                }
                upload.cancel()
                assertEquals(finish, target.resolve("late").isDirectory)
                assertEquals(finish, target.resolve("empty").isDirectory)
            }
        }

    @Test
    fun treeRejectsAMovedEmptyDirectoryBeforePublishingItsSibling() =
        withWritableFolder { root, session, mount ->
            val empty = root.resolve("empty").apply { mkdir() }
            val upload = session.transfer()
            assertEquals(200, upload.open("treeUpload", "/$mount").status)
            val entries =
                """[
                {"directory":["",[0,0,0,493]]},{"file":["note",[4,0,0,420]]},
                {"directory":["empty",[0,0,0,493]]},"leave","leave"]
            """
            assertEquals(200, upload.prepareTree(entries).status)
            assertEquals(200, upload.write("note".encodeToByteArray()))
            val moved = root.resolve("moved")
            assertTrue(empty.renameTo(moved))
            directoryLocation = { if (it == empty) moved.path else it.path }
            val conflict = upload.commitTree("[[0,4,null]]")
            assertEquals(409, conflict.status)
            assertEquals("directory_changed", conflict.getValue("reason").jsonPrimitive.content)
            assertFalse(root.resolve("note").exists())
            upload.cancel()
        }

    @Test
    fun treeCreatesNestedAndEmptyEntriesOnlyAfterCommit() =
        withWritableFolder { root, session, mount ->
            val upload = session.transfer()
            assertEquals(200, upload.open("treeUpload", "/$mount/copy").status)
            val entries =
                """[
                {"directory":["",[0,0,0,493]]},
                {"directory":["nested",[0,0,0,493]]},
                {"directory":["empty",[0,0,0,493]]},"leave",
                {"file":[".note",[4,1725000000,0,420]]},
                {"file":["zero",[0,1725000000,0,420]]},"leave","leave"]
            """
            assertEquals(200, upload.prepareTree(entries).status)
            assertEquals(200, upload.write("note".encodeToByteArray()))
            assertFalse(root.resolve("copy").exists())
            assertEquals(200, upload.commitTree("[[0,4,null],[1,0,null]]").status)
            val nested = root.resolve("copy/nested")
            assertTrue(nested.resolve("empty").isDirectory)
            assertEquals("note", nested.resolve(".note").readText())
            assertEquals("", nested.resolve("zero").readText())
            upload.cancel()
        }

    @Test
    fun treeConflictsAndInvalidNamesKeepExistingContent() =
        withWritableFolder { root, session, mount ->
            val upload = session.transfer()
            assertEquals(200, upload.open("treeUpload", "/$mount/other").status)
            assertEquals(200, upload.prepareTree("""[{"file":["",[4,1725000000,0,420]]}]""").status)
            root.resolve("other").writeText("concurrent")
            assertEquals(200, upload.write("edit".encodeToByteArray()))
            assertEquals(409, upload.commitTree("[[0,4,null]]").status)
            assertEquals("concurrent", root.resolve("other").readText())
            upload.cancel()
            val bad = session.transfer()
            assertEquals(200, bad.open("treeUpload", "/$mount").status)
            assertEquals(
                400,
                bad.prepareTree(
                        """[{"directory":["",[0,0,0,493]]},{"file":["..",[0,0,0,420]]},"leave"]""",
                    )
                    .status,
            )
        }

    @Test
    fun losingWriteAccessAtPublicationPreservesTheTargetAndDiscardsStaging() =
        withWritableFolder { root, session, mount ->
            val target = root.resolve("note.txt").apply { writeText("keep") }
            val upload = session.transfer()
            assertEquals(200, upload.openWrite("/$mount/note.txt").status)
            assertEquals(200, upload.write("replacement".encodeToByteArray()))
            val closed = CompletableDeferred<Unit>()
            onDirectoryClosed = { closed.complete(Unit) }
            session.owner.setReadOnly(mount, true)
            assertEquals(403, upload.open("commit").status)
            closed.await()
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
                assertTrue(saved.getValue("changed").jsonPrimitive.boolean)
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
