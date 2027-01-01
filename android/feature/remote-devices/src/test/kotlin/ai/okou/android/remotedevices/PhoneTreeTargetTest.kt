package ai.okou.android.remotedevices

import android.os.CancellationSignal
import android.provider.DocumentsContract
import kotlinx.coroutines.CompletableDeferred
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
internal class PhoneTreeTargetTest : PhoneFileFixture() {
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
    fun treeRejectsAReplacedDestinationBeforeTheFirstOffer() =
        withWritableFolder { root, session, mount ->
            val cases =
                listOf(
                    "/$mount" to """[{"directory":["",[0,0,0,493]]},"leave"]""",
                    "/$mount/note" to """[{"file":["",[4,0,0,420]]}]""",
                )
            for ((path, entries) in cases) {
                directoryLocation = { it.path }
                val upload = session.transfer()
                assertEquals(200, upload.open("treeUpload", path).status)
                // A fresh lookup can report the same device and inode. Only the original
                // descriptor can report that its directory was unlinked.
                directoryLocation = { "${it.path} (deleted)" }
                val conflict = upload.prepareTree(entries)
                assertEquals(409, conflict.status)
                assertEquals("directory_changed", conflict.getValue("reason").jsonPrimitive.content)
                assertFalse(root.resolve("note").exists())
                upload.cancel()
            }
        }

    @Test
    fun treeKeepsTheRootPinnedAcrossStagedFilesAndWindows() =
        withWritableFolder { root, session, mount ->
            val upload = session.transfer()
            assertEquals(200, upload.open("treeUpload", "/$mount").status)
            val first = """[{"directory":["",[0,0,0,493]]},{"file":["first",[1,0,0,420]]}]"""
            assertEquals(200, upload.prepareTree(first).status)
            assertEquals(200, upload.open("treeStage") { put("index", 0) }.status)
            assertEquals(200, upload.write(byteArrayOf(1)))
            assertEquals(200, upload.commitTree("[[0,1,null]]").status)
            directoryLocation = { "${it.path} (deleted)" }
            val next = """[{"file":["next",[1,0,0,420]]},"leave"]"""
            assertEquals(409, upload.prepareTree(next).status)
            assertArrayEquals(byteArrayOf(1), root.resolve("first").readBytes())
            upload.cancel()
        }

    @Test
    fun cancellationDuringTreeOpenClosesTheDestination() = withWritableFolder { _, session, mount ->
        val upload = session.transfer()
        val closed = CompletableDeferred<Unit>()
        onDirectoryClosed = { closed.complete(Unit) }
        directoryLocation = {
            upload.cancel()
            it.path
        }
        assertEquals(403, upload.open("treeUpload", "/$mount").status)
        assertTrue(closed.isCompleted)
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
            directoryLocation = { if (it == original) moved.path else it.path }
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
            val created = upload.commitTree("[]")
            assertEquals(200, created.status)
            assertTrue(created.getValue("changed").jsonPrimitive.boolean)
            assertTrue(root.resolve("new").isDirectory)
            val next = """[{"file":["note",[4,0,0,420]]}]"""
            assertEquals(200, upload.prepareTree(next).status)
            assertEquals(200, upload.write("note".encodeToByteArray()))
            assertEquals(200, upload.commitTree("[[0,4,null]]").status)
            assertEquals("note", root.resolve("note").readText())
            // Closing the root alone must not invalidate caches a second time.
            assertEquals(200, upload.prepareTree("""["leave"]""").status)
            val closed = upload.commitTree("[]")
            assertEquals(200, closed.status)
            assertFalse("changed" in closed)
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
}
