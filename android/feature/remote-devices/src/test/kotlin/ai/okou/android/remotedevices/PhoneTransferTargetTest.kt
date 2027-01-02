package ai.okou.android.remotedevices

import android.os.CancellationSignal
import android.provider.DocumentsContract
import android.system.OsConstants
import android.system.StructStat
import android.system.StructTimespec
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
internal class PhoneTransferTargetTest : PhoneFileFixture() {
    private fun PhoneFileTransfer.prepareTransfer(entries: String) =
        open("transferPrepare") { put("entries", Json.parseToJsonElement(entries)) }

    private fun PhoneFileTransfer.commitTransfer(
        copies: String,
        skips: String = "[]",
        touches: String = "[]",
        last: Boolean = true,
    ) =
        open("transferCommit") {
            put("copies", Json.parseToJsonElement(copies))
            put("skips", Json.parseToJsonElement(skips))
            put("touches", Json.parseToJsonElement(touches))
            put("last", last)
        }

    @Test
    @Config(shadows = [CountingDocumentResolver::class])
    fun transferBatchesSiblingLookupsAndOnlyPublishesAtCommit() =
        withWritableFolder { root, session, mount ->
            val resolver = Shadow.extract<CountingDocumentResolver>(session.owner.resolver)
            val upload = session.transfer()
            val existing = root.resolve("keep").apply { writeText("original") }
            var listings = 0
            afterLocalListing = { listings++ }
            resolver.queries = 0
            assertEquals(200, upload.open("transferUpload", "/$mount").status)
            val siblings =
                (0..31).joinToString(",") { """{"file":["f$it",[1,1725000000,0,420]]}""" }
            val entries = """[{"directory":["",[0,1725000000,0,493]]},$siblings,"leave"]"""
            assertEquals(
                32,
                upload.prepareTransfer(entries).body.getValue("versions").jsonArray.size,
            )
            assertEquals(200, upload.write(ByteArray(32) { it.toByte() }))
            assertEquals(listOf(existing), root.listFiles()?.toList())
            val copies = (0..31).joinToString(",") { "[$it,1,null]" }
            assertEquals(200, upload.commitTransfer("[$copies]").status)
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
                assertEquals(200, upload.open("transferUpload", "/$mount/${parent.name}").status)
                assertEquals(200, upload.prepareTransfer(entries).status)
                for (batch in (0..31).chunked(perBatch)) {
                    assertFalse(parent.resolve("d${batch.first()}").exists())
                    val copies = batch.joinToString(",") { "[$it,1,null]" }
                    assertEquals(200, upload.write(ByteArray(perBatch) { 42 }))
                    assertEquals(
                        200,
                        upload.commitTransfer("[$copies]", last = batch.last() == 31).status,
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
    fun transferListingChargesUtf8NamesOnlyWhileTheirDirectoryIsOpen() =
        withWritableFolder { root, session, _ ->
            val child = root.resolve("a").apply { mkdir() }
            child.resolve("报").writeText("contents")
            val uri = DocumentsContract.buildTreeDocumentUri(localAuthority, "r")
            val tree = session.owner.tree(uri, CancellationSignal())
            // The parent name costs 49 bytes and the child name costs 51.
            val budget = TransferNameBudget(100)
            val dir = tree.transferChildren(tree.directory(), budget = budget).getValue("a")
            repeat(2) {
                val entries = tree.transferChildren(dir, budget = budget.child())
                assertEquals(setOf("报"), entries.keys)
            }
            val smaller = TransferNameBudget(99)
            tree.transferChildren(tree.directory(), budget = smaller)
            assertThrows(IllegalArgumentException::class.java) {
                tree.transferChildren(dir, budget = smaller.child())
            }
        }

    @Test
    fun transferRetainsSiblingDecisionsAcrossWindowsAfterCreatingADirectory() =
        withWritableFolder { root, session, mount ->
            val upload = session.transfer()
            assertEquals(200, upload.open("transferUpload", "/$mount").status)
            val first =
                """[{"directory":["",[0,0,0,493]]},{"directory":["new",[0,0,0,493]]},"leave"]"""
            assertEquals(200, upload.prepareTransfer(first).status)
            afterLocalListing = {
                repeat(2) { n -> newRow().add("r/other$n").add("other").add("text/plain") }
            }
            val created = upload.commitTransfer("[]")
            assertEquals(200, created.status)
            assertTrue(created.getValue("changed").jsonPrimitive.boolean)
            assertTrue(root.resolve("new").isDirectory)
            val next = """[{"file":["note",[4,0,0,420]]}]"""
            assertEquals(200, upload.prepareTransfer(next).status)
            assertEquals(200, upload.write("note".encodeToByteArray()))
            assertEquals(200, upload.commitTransfer("[[0,4,null]]").status)
            assertEquals("note", root.resolve("note").readText())
            // Closing the root alone must not invalidate caches a second time.
            assertEquals(200, upload.prepareTransfer("""["leave"]""").status)
            val closed = upload.commitTransfer("[]")
            assertEquals(200, closed.status)
            assertFalse("changed" in closed)
            upload.cancel()
        }

    @Test
    fun transferCanSkipAReadOnlyFileWithoutAllowingReplacement() =
        withWritableFolder { root, session, mount ->
            val note = root.resolve("fixed.txt").apply { writeText("keep") }
            val upload = session.transfer()
            assertEquals(200, upload.open("transferUpload", "/$mount/fixed.txt").status)
            val entries = """[{"file":["",[4,1725000000,0,420]]}]"""
            val versions = upload.prepareTransfer(entries).body.getValue("versions").jsonArray
            assertFalse(versions.single().jsonObject.getValue("writable").jsonPrimitive.boolean)
            assertEquals(200, upload.commitTransfer("[]", "[0]").status)
            assertEquals("keep", note.readText())
            upload.cancel()
        }

    @Test
    fun transferSkipAndTouchRejectConcurrentlyModifiedFilesAndSkipUnchangedWithoutRewrite() =
        withWritableFolder { root, session, mount ->
            val note = root.resolve("note").apply { writeText("keep") }
            val entries =
                """[{"directory":["",[0,0,0,493]]},{"file":["note",[4,1725000000,0,420]]},"leave"]"""
            // Unchanged touch succeeds without modifying file or marking changed.
            val unchanged = session.transfer()
            assertEquals(200, unchanged.open("transferUpload", "/$mount").status)
            assertEquals(200, unchanged.prepareTransfer(entries).status)
            val reply = unchanged.commitTransfer("[]", touches = "[0]")
            assertEquals(200, reply.status)
            assertFalse("changed" in reply)
            assertEquals("keep", note.readText())
            unchanged.cancel()

            for (touch in listOf(false, true)) {
                note.writeText("keep")
                val upload = session.transfer()
                assertEquals(200, upload.open("transferUpload", "/$mount").status)
                assertEquals(200, upload.prepareTransfer(entries).status)
                note.writeText("concurrently-edited")
                val conflict =
                    if (touch) upload.commitTransfer("[]", touches = "[0]")
                    else upload.commitTransfer("[]", skips = "[0]")
                assertEquals(412, conflict.status)
                assertEquals("concurrently-edited", note.readText())
                upload.cancel()
            }
        }

    @Test
    fun transferUploadResolvesOnlyTheRequestedRootName() =
        withWritableFolder { root, session, mount ->
            afterLocalListing = {
                // Two unrelated documents have the same display name.
                repeat(2) { index -> newRow().add("r/other$index").add("other").add("text/plain") }
            }
            val upload = session.transfer()
            assertEquals(200, upload.open("transferUpload", "/$mount/note").status)
            assertEquals(
                200,
                upload.prepareTransfer("""[{"file":["",[4,1725000000,0,420]]}]""").status,
            )
            assertEquals(200, upload.write("note".encodeToByteArray()))
            assertEquals(200, upload.commitTransfer("[[0,4,null]]").status)
            assertEquals("note", root.resolve("note").readText())
            upload.cancel()
            val folder = session.transfer()
            assertEquals(200, folder.open("transferUpload", "/$mount/new").status)
            val entries = """[{"directory":["",[0,0,0,493]]},"leave"]"""
            assertEquals(200, folder.prepareTransfer(entries).status)
            assertEquals(200, folder.commitTransfer("[]").status)
            assertTrue(root.resolve("new").isDirectory)
            folder.cancel()
            val ambiguous = session.transfer()
            assertEquals(409, ambiguous.open("transferUpload", "/$mount/other").status)
            ambiguous.cancel()
        }

    @Test
    fun transferStagesInPrivateCacheAndDiscardsUncommittedStageOnRevocation() =
        withWritableFolder { root, session, mount ->
            val target = root.resolve("note.txt").apply { writeText("old") }
            val upload = session.transfer()
            assertEquals(200, upload.open("transferUpload", "/$mount/note.txt").status)
            val existing = upload.prepareTransfer("""[{"file":["",[4,1725000000,0,420]]}]""").body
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
            // Staging writes to private cache, never polluting the user's shared folder.
            assertEquals(200, upload.open("transferStage") { put("index", 0) }.status)
            assertEquals(200, upload.write("edit".encodeToByteArray()))
            assertEquals(listOf(target), root.listFiles()?.toList())
            assertEquals("old", target.readText())
            session.owner.setReadOnly(mount, true)
            assertEquals(403, upload.commitTransfer("""[[0,4,"stale"]]""").status)
            assertEquals(listOf(target), root.listFiles()?.toList())
            assertEquals("old", target.readText())
        }

    @Test
    fun transferOverwritesExistingFileThroughStageAndRejectsConcurrentChange() =
        withWritableFolder { root, session, mount ->
            val target =
                root.resolve("note.txt").apply {
                    writeText("old")
                    setLastModified(1_725_000_000_456L)
                }
            val upload = session.transfer()
            assertEquals(200, upload.open("transferUpload", "/$mount/note.txt").status)
            val prepared = upload.prepareTransfer("""[{"file":["",[4,1725000000,0,420]]}]""")
            assertEquals(200, prepared.status)
            val existing = prepared.body.getValue("versions").jsonArray.single().jsonObject
            assertEquals(1_725_000_000L, existing.getValue("mtime").jsonPrimitive.long)
            assertEquals(0L, existing.getValue("mtime_ns").jsonPrimitive.long)
            assertEquals(200, upload.open("transferStage") { put("index", 0) }.status)
            assertEquals(200, upload.write("edit".encodeToByteArray()))
            // Staged commits must accept 64-bit declared lengths (> 2 GiB) without Int overflow.
            assertEquals(200, upload.commitTransfer("""[[0,3000000000,"existing"]]""").status)
            assertEquals("edit", target.readText())
            upload.cancel()

            val conflicting = session.transfer()
            assertEquals(200, conflicting.open("transferUpload", "/$mount/note.txt").status)
            assertEquals(
                200,
                conflicting.prepareTransfer("""[{"file":["",[4,1725000000,0,420]]}]""").status,
            )
            assertEquals(200, conflicting.write("lost".encodeToByteArray()))
            target.writeText("concurrent")
            assertEquals(412, conflicting.commitTransfer("""[[0,4,"existing"]]""").status)
            assertEquals("concurrent", target.readText())
            conflicting.cancel()
        }

    @Test
    fun transferPublishesOnlyTheDirectoriesNeededByEachBatch() =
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
                assertEquals(200, upload.open("transferUpload", "/$mount/copy-$finish").status)
                assertEquals(200, upload.prepareTransfer(entries).status)
                assertEquals(200, upload.write("note".encodeToByteArray()))
                assertEquals(200, upload.commitTransfer("[[0,4,null]]", last = false).status)
                assertEquals("note", target.resolve("early/note").readText())
                assertFalse(target.resolve("late").exists())
                assertFalse(target.resolve("empty").exists())
                if (finish) {
                    assertEquals(200, upload.write(ByteArray(size)))
                    assertEquals(200, upload.commitTransfer("[[1,$size,null]]").status)
                    assertEquals(size.toLong(), target.resolve("late/data").length())
                }
                upload.cancel()
                assertEquals(finish, target.resolve("late").isDirectory)
                assertEquals(finish, target.resolve("empty").isDirectory)
            }
        }

    @Test
    fun transferRejectsRemovedEmptyDirectoryBeforePublishingItsSibling() =
        withWritableFolder { root, session, mount ->
            val empty = root.resolve("empty").apply { mkdir() }
            val upload = session.transfer()
            assertEquals(200, upload.open("transferUpload", "/$mount").status)
            val entries =
                """[
                {"directory":["",[0,0,0,493]]},{"file":["note",[4,0,0,420]]},
                {"directory":["empty",[0,0,0,493]]},"leave","leave"]
            """
            assertEquals(200, upload.prepareTransfer(entries).status)
            assertEquals(200, upload.write("note".encodeToByteArray()))
            assertTrue(empty.delete())
            val conflict = upload.commitTransfer("[[0,4,null]]")
            assertEquals(409, conflict.status)
            assertEquals("directory_changed", conflict.getValue("reason").jsonPrimitive.content)
            assertFalse(root.resolve("note").exists())
            upload.cancel()
        }

    @Test
    fun transferCreatesNestedAndEmptyEntriesOnlyAfterCommit() =
        withWritableFolder { root, session, mount ->
            val upload = session.transfer()
            assertEquals(200, upload.open("transferUpload", "/$mount/copy").status)
            val entries =
                """[
                {"directory":["",[0,0,0,493]]},
                {"directory":["nested",[0,0,0,493]]},
                {"directory":["empty",[0,0,0,493]]},"leave",
                {"file":[".note",[4,1725000000,0,420]]},
                {"file":["zero",[0,1725000000,0,420]]},"leave","leave"]
            """
            assertEquals(200, upload.prepareTransfer(entries).status)
            assertEquals(200, upload.write("note".encodeToByteArray()))
            assertFalse(root.resolve("copy").exists())
            assertEquals(200, upload.commitTransfer("[[0,4,null],[1,0,null]]").status)
            val nested = root.resolve("copy/nested")
            assertTrue(nested.resolve("empty").isDirectory)
            assertEquals("note", nested.resolve(".note").readText())
            assertEquals("", nested.resolve("zero").readText())
            upload.cancel()
        }

    @Test
    fun transferConflictsAndInvalidNamesKeepExistingContentWithoutAutoRename() =
        withWritableFolder { root, session, mount ->
            val upload = session.transfer()
            assertEquals(200, upload.open("transferUpload", "/$mount/other").status)
            assertEquals(
                200,
                upload.prepareTransfer("""[{"file":["",[4,1725000000,0,420]]}]""").status,
            )
            root.resolve("other").writeText("concurrent")
            assertEquals(200, upload.write("edit".encodeToByteArray()))
            assertEquals(409, upload.commitTransfer("[[0,4,null]]").status)
            assertEquals("concurrent", root.resolve("other").readText())
            assertFalse(root.resolve("other (1)").exists())
            upload.cancel()
            val bad = session.transfer()
            assertEquals(200, bad.open("transferUpload", "/$mount").status)
            assertEquals(
                400,
                bad.prepareTransfer(
                        """[{"directory":["",[0,0,0,493]]},{"file":["..",[0,0,0,420]]},"leave"]""",
                    )
                    .status,
            )
        }

    @Test
    @Config(shadows = [ControlledFstatOs::class, DetachableParcelFileDescriptor::class])
    fun transferBasisVersionSurvivesCtimeChangeAndRejectsMtimeChange() =
        withWritableFolder { root, session, mount ->
            val note = root.resolve("note.bin").apply { writeText("keep-bytes") }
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
                    10L,
                    StructTimespec(0L, 0L),
                    StructTimespec(mtimeSec, 777L),
                    StructTimespec(ctimeSec++, 888L),
                    4096L,
                    8L,
                )
            }
            val entries = """[{"file":["",[10,1725000000,0,420]]}]"""
            try {
                // Repeat upload: openBasis triggers an "r" open, then MediaProvider bumps st_ctim
                // before verifyUnchanged (touches) runs at commit.
                val repeat = session.transfer()
                assertEquals(200, repeat.open("transferUpload", "/$mount/note.bin").status)
                assertEquals(200, repeat.prepareTransfer(entries).status)
                val repeatFd = repeat.openBasis(0)
                assertTrue("openBasis failed with $repeatFd", repeatFd >= 0)
                val unchanged = repeat.commitTransfer("[]", touches = "[0]")
                assertEquals(200, unchanged.status)
                assertFalse("changed" in unchanged)
                assertEquals("keep-bytes", note.readText())
                repeat.cancel()

                // Delta overwrite: openBasis records basisVersion, st_ctim bumps, publish opens
                // "rw" and overwrites cleanly.
                val delta = session.transfer()
                assertEquals(200, delta.open("transferUpload", "/$mount/note.bin").status)
                assertEquals(200, delta.prepareTransfer(entries).status)
                val deltaFd = delta.openBasis(0)
                assertTrue("openBasis failed with $deltaFd", deltaFd >= 0)
                assertEquals(200, delta.write("new".encodeToByteArray()))
                val overwritten = delta.commitTransfer("""[[0,3,"existing"]]""")
                assertEquals(200, overwritten.status)
                assertEquals("new", note.readText())
                delta.cancel()

                // Real mtime change between openBasis and commit still fails with 412.
                note.writeText("keep-bytes")
                val raced = session.transfer()
                assertEquals(200, raced.open("transferUpload", "/$mount/note.bin").status)
                assertEquals(200, raced.prepareTransfer(entries).status)
                val racedFd = raced.openBasis(0)
                assertTrue("openBasis failed with $racedFd", racedFd >= 0)
                mtimeSec = 1725000099L
                val conflict = raced.commitTransfer("[]", touches = "[0]")
                assertEquals(412, conflict.status)
                assertEquals("version_mismatch", conflict.getValue("reason").jsonPrimitive.content)
                raced.cancel()
            } finally {
                ControlledFstatOs.nextStat = null
            }
        }
}
