package ai.okou.android.artifacts

import ai.okou.android.*
import java.io.File
import java.util.zip.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import org.junit.*
import org.junit.Assert.*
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
    fun invalidArchiveReleasesItsOutputWhileTheErrorRemainsVisible() = runTest {
        val stack = newStack()
        val layer = stack.open("broken.zip" to byteArrayOf(0))
        stack.prepareEntry(layer, 0)
        assertEquals(ArtifactContent.ZipInvalid, layer.selection.prepared.inspection)
        assertTrue(outputs.listFiles()!!.isEmpty())
    }
}
