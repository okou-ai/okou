package ai.okou.android.remotedevices

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

internal class PhoneFileRulesTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun rejectsPathsThatCouldEscapeTheTreeAndHidesUploadFiles() {
        assertEquals(listOf("a", "b"), phonePath("~/a/b"))
        assertEquals(listOf("a", ".okou-upload-part"), phonePath("/a/.okou-upload-part"))
        for (path in
            listOf(
                "content://a",
                "a/b",
                "/a//b",
                "/a/../b",
                "/a/.",
                "/a/\\b",
                "/a/\u0000",
                "/a/.okou-upload-90e06c40-a055-4ce4-a66c-82ab6956a56e",
            )) {
            assertThrows(IllegalArgumentException::class.java) { phonePath(path) }
        }
    }

    @Test
    fun onlyACompletedAtomicSaveChangesTheDestination() {
        val target = File(folder.root, "note.txt")
        AtomicPhoneWrite(target).use {
            it.finish()
            assertFalse(target.exists())
            it.commit { source, destination ->
                Files.move(source.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
            }
        }
        assertEquals("", target.readText())
        target.writeText("keep")
        AtomicPhoneWrite(target).use {
            it.append("cancelled".encodeToByteArray())
        }
        assertEquals("keep", target.readText())
        AtomicPhoneWrite(target).use {
            it.append("first".encodeToByteArray())
            it.append(" second".encodeToByteArray())
            it.finish()
            assertEquals("keep", target.readText())
            it.commit { source, destination ->
                Files.move(source.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
            }
        }
        assertEquals("first second", target.readText())
        assertEquals(listOf(target), folder.root.listFiles()?.toList())
    }
}
