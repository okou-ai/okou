package ai.okou.android.remotedevices

import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

internal class PhoneFileRulesTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun rejectsPathsThatCouldEscapeTheTreeAndHidesUploadFiles() {
        assertEquals(listOf("a", "b"), phonePath("~/a/b"))
        for (path in
            listOf(
                "content://a",
                "a/b",
                "/a//b",
                "/a/../b",
                "/a/.",
                "/a/\\b",
                "/a/\u0000",
                "/a/.okou-upload-part",
            )) {
            assertThrows(IllegalArgumentException::class.java) { phonePath(path) }
        }
    }

    @Test
    fun rangeIsSingleAndClippedToSize() {
        assertEquals(0L..4L, phoneRange("bytes=0-50", 5))
        assertEquals(3L..4L, phoneRange("bytes=3-", 5))
        assertEquals(3L..4L, phoneRange("bytes=-2", 5))
        assertEquals(1L..4L, phoneRange("bytes=1-18446744073709551615", 5))
        assertEquals(0L..4L, phoneRange("bytes=-18446744073709551615", 5))
        for (request in
            listOf(
                "bytes=1-2,3-4",
                "bytes=5-",
                "bytes=2-1",
                "bytes=-0",
                "bytes=0--1",
                "bytes=0--0",
                "bytes=--9223372036854775808",
                "bytes=0-+1",
            )) {
            assertNull(phoneRange(request, 5))
        }
    }

    @Test
    fun onlyACompletedAtomicSaveChangesTheDestination() {
        val target = File(folder.root, "note.txt")
        AtomicPhoneWrite(target).use {
            it.finish()
            assertFalse(target.exists())
            it.commit()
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
            it.commit()
        }
        assertEquals("first second", target.readText())
        assertEquals(listOf(target), folder.root.listFiles()?.toList())
    }
}
