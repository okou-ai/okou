package ai.okou.android.remotedevices

import android.os.ParcelFileDescriptor
import android.system.OsConstants
import android.system.StructStat
import android.system.StructTimespec
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class PhoneFileRulesTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun rejectsPathsThatCouldEscapeTheTree() {
        assertEquals(listOf("a", "b"), phonePath("~/a/b"))
        assertEquals(listOf("a", ".gitignore"), phonePath("/a/.gitignore"))
        for (path in
            listOf(
                "content://a",
                "a/b",
                "/a//b",
                "/a/../b",
                "/a/.",
                "/a/\\b",
                "/a/\u0000",
            )) {
            assertThrows(IllegalArgumentException::class.java) { phonePath(path) }
        }
    }

    @Test
    fun stagedFileDeletesItsCacheFileOnCloseAndWritesOnlyWhenCopied() {
        val cache = folder.newFolder("cache")
        val target = File(folder.root, "note.txt").apply { writeText("keep") }
        StagedFile(cache).use { it.append("cancelled".encodeToByteArray()) }
        assertEquals("keep", target.readText())
        assertTrue(cache.listFiles().orEmpty().isEmpty())

        StagedFile(cache).use { stage ->
            assertTrue(cache.listFiles().orEmpty().isEmpty())
            stage.append("first".encodeToByteArray())
            stage.append(" second".encodeToByteArray())
            assertEquals("keep", target.readText())
            ParcelFileDescriptor.AutoCloseOutputStream(
                    ParcelFileDescriptor.open(
                        target,
                        ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_TRUNCATE,
                    ),
                )
                .use { out -> stage.copyTo(out.channel) {} }
        }
        assertEquals("first second", target.readText())
        assertTrue(cache.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun fileVersionTokenMatchesRustSha256Layout() {
        val regular =
            StructStat(
                1L, // st_dev
                2L, // st_ino
                OsConstants.S_IFREG or 0b110100100, // st_mode
                1L, // st_nlink
                0, // st_uid
                0, // st_gid
                0L, // st_rdev
                5L, // st_size
                StructTimespec(0L, 0L),
                StructTimespec(1725000000L, 123456789L),
                StructTimespec(1725000001L, 987654321L),
                4096L,
                8L,
            )
        assertEquals(
            "d5f088f9d770e632987649f7e284dfbf168d69e929402f26daec692e12a940f3",
            fileVersionToken(regular),
        )
        val directory =
            StructStat(
                1L,
                2L,
                OsConstants.S_IFDIR or 0b111101101,
                2L,
                0,
                0,
                0L,
                0L,
                StructTimespec(0L, 0L),
                StructTimespec(1725000000L, 0L),
                StructTimespec(1725000000L, 0L),
                4096L,
                8L,
            )
        assertNull(fileVersionToken(directory))
    }
}
