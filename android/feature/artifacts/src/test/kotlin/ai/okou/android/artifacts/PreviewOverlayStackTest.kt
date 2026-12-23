package ai.okou.android.artifacts

import ai.okou.android.WorkspacePageDirection
import ai.okou.android.WorkspacePageMotion
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import java.io.File
import java.util.concurrent.Executor
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import okio.ByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PreviewOverlayStackTest {
    @get:Rule val temporary = TemporaryFolder()
    private val outputs by lazy { temporary.newFolder("outputs") }

    private fun newStack(ioDispatcher: CoroutineDispatcher = Dispatchers.IO) =
        PreviewOverlayStack(
            ioDispatcher = ioDispatcher,
            createDir = { File(outputs, "entry-$it") },
            deleteDirs = { dirs -> dirs.forEach { it.deleteRecursively() } },
        )

    private fun PreviewOverlayStack.open(vararg entries: Pair<String, ByteArray>): ZipEntryOverlay {
        val file = temporary.newFile()
        ZipOutputStream(file.outputStream()).use { zip ->
            for ((name, bytes) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        val index = (ZipArchiveReader.inspect(file) as ZipInspectResult.Ready).index
        val archive = ArtifactContent.Zip(file, index)
        assertTrue(openArchive("local", "local.zip", archive, 0, false, false))
        return zipEntryStack.single()
    }

    @Test
    fun aLinkedFileRisesAsItsOwnPreviewAndAnArchiveEntryIsPushedInsideTheOpenOne() = runTest {
        val stack = newStack()
        val entry = stack.open("a.pdf" to byteArrayOf(1), "b.png" to byteArrayOf(2))
        val linked =
            ArtifactDocumentOverlay.Visit(
                openerArtifactId = "document",
                openerRevision = ByteString.EMPTY,
                openingFocus = "link",
                visit = ArtifactPreviewVisit(null, listOf(ArtifactPreviewEntry("b", "b.pdf")), 0),
                initiallyExpanded = false,
            )
        fun motion(moving: Any) =
            WorkspacePageDirection.entries
                .map { direction ->
                    val push = direction == WorkspacePageDirection.Push
                    previewOverlayTransition(
                            if (push) "page" else moving,
                            if (push) moving else "page",
                            direction,
                        )!!
                        .motion
                }
                .distinct()
                .single()
        assertEquals(WorkspacePageMotion.Preview, motion(linked))
        assertEquals(WorkspacePageMotion.Standard, motion(entry))
        assertNull(previewOverlayTransition("page", entry, null))
        stack.clear()
    }

    @Test
    fun tableKeepsItsDatabaseAndOldTapCannotOpenAnotherDatabaseWithTheSameTable() = runTest {
        val db = temporary.newFile("notes.db")
        BundledSQLiteDriver().open(db.path).use { it.execSQL("CREATE TABLE notes (body TEXT)") }
        val stack = newStack()
        val layer = stack.open("a.db" to db.readBytes(), "b.db" to db.readBytes())
        stack.prepareEntry(layer, 0)
        val first = layer.selection
        val database = first.prepared.inspection as ArtifactContent.Sqlite
        val key = database.index.tables.single().key
        assertTrue(stack.openNestedTable(first, key, true, false))
        val table = checkNotNull(stack.sqliteTableOverlay)
        stack.prepareEntry(layer, 1)
        assertTrue(
            SqliteDatabaseReader.readTablePage(table.databaseFile, table.schemaObject)
                is SqliteTableReadResult.Ready,
        )
        stack.popSqliteTableOverlay(table)
        assertEquals(0, layer.selection.index)
        assertEquals(PreviewReturnFocus("local", layer.overlayId, key), stack.returnFocus)

        stack.prepareEntry(layer, 1)
        assertFalse(table.databaseFile.exists())
        assertFalse(stack.openNestedTable(first, key, true, false))
        assertTrue(stack.openNestedTable(layer.selection, key, true, false))
        stack.clear()
        assertTrue(outputs.listFiles()!!.isEmpty())
    }

    @Test
    fun invalidArchiveReleasesItsOutputWhileTheErrorRemainsVisible() = runTest {
        val stack = newStack()
        val layer = stack.open("broken.zip" to byteArrayOf(0))
        stack.prepareEntry(layer, 0)
        assertEquals(ArtifactContent.ZipInvalid, layer.selection.prepared.inspection)
        assertTrue(outputs.listFiles()!!.isEmpty())
    }

    @Test
    fun overlappingReadsOnlyKeepTheLastSelectionAndCannotPublishAfterExit() = runTest {
        val reads = ArrayDeque<Runnable>()
        val stack = newStack(Executor(reads::addLast).asCoroutineDispatcher())
        val layer = stack.open("a.pdf" to "A".encodeToByteArray(), "b.bin" to byteArrayOf(1))
        fun startRead(overlay: ZipEntryOverlay) =
            launch(start = CoroutineStart.UNDISPATCHED) {
                stack.prepareEntry(overlay, 0)
            }

        // Finish the first A only after the second A has been accepted.
        val first = startRead(layer)
        stack.prepareEntry(layer, 1)
        val second = startRead(layer)
        reads.removeLast().run()
        second.join()
        val current = checkNotNull(layer.selection.prepared.extractedFile)
        reads.removeFirst().run()
        first.join()
        assertEquals(current, layer.selection.prepared.extractedFile)
        assertEquals("A", current.readText())
        assertEquals(current.parentFile, outputs.listFiles()!!.single())
        stack.popZipOverlay(layer)

        // Cancel after the file has been written, before the result is delivered.
        val exiting = stack.open("private.pdf" to "private".encodeToByteArray())
        val cancelled = startRead(exiting)
        reads.removeFirst().run()
        assertTrue(outputs.listFiles()!!.single().listFiles()!!.single().isFile)
        cancelled.cancelAndJoin()
        assertTrue(outputs.listFiles()!!.isEmpty())

        val read = startRead(exiting)
        stack.clear()
        reads.removeFirst().run()
        read.join()
        stack.prepareEntry(exiting, 0)
        assertNull(exiting.selection.prepared.extractedFile)
        assertTrue(outputs.listFiles()!!.isEmpty())
    }
}
