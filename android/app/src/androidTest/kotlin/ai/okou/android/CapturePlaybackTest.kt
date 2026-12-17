package ai.okou.android

import android.media.MediaExtractor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.Closeable
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CapturePlaybackTest {
    @Test
    fun fractionalSpeedPreservesEveryEncodedFrameAtTheScaledTimestamp() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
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
