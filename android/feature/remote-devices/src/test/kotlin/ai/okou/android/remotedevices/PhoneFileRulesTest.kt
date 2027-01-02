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
    fun fileVersionTokenIgnoresCtimeAndDetectsIdentitySizeOrMtimeChanges() {
        fun stat(
            dev: Long = 1L,
            ino: Long = 2L,
            mode: Int = OsConstants.S_IFREG or 0b110100100,
            size: Long = 5L,
            mtimeSec: Long = 1725000000L,
            mtimeNsec: Long = 123456789L,
            ctimeSec: Long = 1725000001L,
            ctimeNsec: Long = 987654321L,
        ) =
            StructStat(
                dev,
                ino,
                mode,
                1L,
                0,
                0,
                0L,
                size,
                StructTimespec(0L, 0L),
                StructTimespec(mtimeSec, mtimeNsec),
                StructTimespec(ctimeSec, ctimeNsec),
                4096L,
                8L,
            )

        val baseline = fileVersionToken(stat())
        assertEquals(
            "6f03105cf24847950fcc8ef5c3299fdf4468a25054e7eb302c355804718bb631",
            baseline,
        )
        assertEquals(baseline, fileVersionToken(stat(ctimeSec = 1725000099L, ctimeNsec = 1L)))
        assertEquals(baseline, fileVersionToken(stat(ctimeSec = 0L, ctimeNsec = 0L)))
        assertNotEquals(baseline, fileVersionToken(stat(dev = 9L)))
        assertNotEquals(baseline, fileVersionToken(stat(ino = 9L)))
        assertNotEquals(baseline, fileVersionToken(stat(size = 6L)))
        assertNotEquals(baseline, fileVersionToken(stat(mtimeSec = 1725000002L)))
        assertNotEquals(baseline, fileVersionToken(stat(mtimeNsec = 123456790L)))
        assertNull(fileVersionToken(stat(mode = OsConstants.S_IFDIR or 0b111101101, size = 0L)))
    }
}
