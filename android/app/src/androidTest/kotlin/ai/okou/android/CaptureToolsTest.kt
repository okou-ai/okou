package ai.okou.android

import android.media.MediaExtractor
import android.provider.Settings
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import java.io.Closeable
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureToolsTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device = UiDevice.getInstance(instrumentation)
    private val resolver = instrumentation.targetContext.contentResolver
    private val key = Settings.Global.ANIMATOR_DURATION_SCALE

    @Test
    fun restoresIntegerSettingAfterRecordingWithoutAnActivity() {
        device.withAnimatorScale(1f) {
            device.executeShellCommand("settings put global $key 0")
            device.withAnimatorScale(5f) {
                assertEquals(5f, device.windowAnimatorScale(), 0f)
            }
            assertEquals("0", Settings.Global.getString(resolver, key))
            assertEquals(0, Settings.Global.getInt(resolver, key))
            assertEquals(0f, device.windowAnimatorScale(), 0f)
        }
    }

    @Test
    fun restoresActiveScaleWithoutRecreatingMissingSettingOnFailure() {
        device.withAnimatorScale(3f) {
            device.executeShellCommand("settings delete global $key")
            assertNull(Settings.Global.getString(resolver, key))
            assertEquals(3f, device.windowAnimatorScale(), 0f)

            val failure = IllegalStateException("failed capture action")
            val thrown =
                assertThrows(IllegalStateException::class.java) {
                    device.withAnimatorScale(5f) {
                        assertEquals(5f, device.windowAnimatorScale(), 0f)
                        throw failure
                    }
                }
            assertSame(failure, thrown)
            assertTrue(thrown.suppressed.isEmpty())
            assertNull(Settings.Global.getString(resolver, key))
            assertEquals(3f, device.windowAnimatorScale(), 0f)
        }
    }

    @Test
    fun fractionalSpeedPreservesEveryEncodedFrameAtTheScaledTimestamp() {
        val cache = instrumentation.targetContext.cacheDir
        val directory = Files.createTempDirectory(cache.toPath(), "playback-").toFile()
        try {
            val source = directory.resolve("source.mp4")
            instrumentation.context.assets.open("media/landscape.mp4").use { input ->
                source.outputStream().use { input.copyTo(it) }
            }
            val playback = directory.resolve("fast.mp4")
            accelerateVideo(source, playback, 2.5f)

            val frames = samples(source)
            assertEquals(30, frames.size)
            assertEquals(frames.map { (time, data) -> time * 2 / 5 to data }, samples(playback))
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun samples(file: File): List<Pair<Long, ByteBuffer>> {
        val reader = MediaExtractor()
        Closeable(reader::release).use {
            reader.setDataSource(file.path)
            reader.selectTrack(0)
            return buildList {
                do {
                    val data = ByteBuffer.allocate(reader.sampleSize.toInt())
                    reader.readSampleData(data, 0)
                    add(reader.sampleTime to data)
                } while (reader.advance())
            }
        }
    }
}
