package ai.okou.android

import android.content.res.Configuration
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.core.app.takeScreenshot
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.UiDevice
import java.io.Closeable
import java.io.File
import java.security.DigestInputStream
import java.security.MessageDigest
import org.json.JSONObject

/** Shared device-only output support; feature scenarios live outside ordinary test sources. */
object ScreenshotCapture {
    fun capture(name: String) {
        require(Regex("[A-Za-z0-9][A-Za-z0-9._-]*\\.png").matches(name))
        val metadata = deviceMetadata()
        val bitmap = takeScreenshot()
        try {
            TestStorage().openOutputFile(name).use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
            saveMetadata(name, metadata.put("width", bitmap.width).put("height", bitmap.height))
        } finally {
            bitmap.recycle()
        }
    }

    /** Record a single interaction on the managed phone, including its final UI assertion. */
    fun record(name: String, actions: () -> Unit) {
        require(Regex("[A-Za-z0-9][A-Za-z0-9._-]*\\.mp4").matches(name))
        check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
        val metadata = deviceMetadata()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val directory = checkNotNull(instrumentation.targetContext.externalCacheDir)
        val video = File.createTempFile("okou-", ".mp4", directory)
        try {
            val (out, input) = instrumentation.uiAutomation.executeShellCommandRw("sh")
            ParcelFileDescriptor.AutoCloseInputStream(out).bufferedReader().use { status ->
                val control = ParcelFileDescriptor.AutoCloseOutputStream(input)
                val started = SystemClock.elapsedRealtime()
                // Closing stdin exits this shell. Its trap stops only its own child and waits
                // for the MP4 muxer before the file is opened, even when an assertion fails.
                Closeable {
                    control.close()
                    val result = status.readText().trim()
                    check(result == "saved") { "screenrecord failed for $name: $result" }
                    check(SystemClock.elapsedRealtime() - started < 180_000) {
                        "Recording exceeded the screenrecord limit: $name"
                    }
                    saveVideo(name, video, metadata)
                }
                    .use {
                        control.write(
                            ("screenrecord --bit-rate 6000000 '${video.path}' 2>&1 &\n" +
                                    "trap 'kill -INT $! && wait $! && echo saved' EXIT\n")
                                .toByteArray(),
                        )
                        // screenrecord creates an empty file before starting the encoder.
                        val ready =
                            object : Condition<UiDevice, Boolean> {
                                override fun apply(device: UiDevice) = video.length() > 0
                            }
                        check(UiDevice.getInstance(instrumentation).wait(ready, 10_000) == true) {
                            "screenrecord did not start for $name"
                        }
                        actions()
                    }
            }
        } finally {
            video.delete()
        }
    }

    private fun saveVideo(name: String, video: File, metadata: JSONObject) {
        MediaMetadataRetriever().use { reader ->
            reader.setDataSource(video.path)
            fun value(key: Int) = checkNotNull(reader.extractMetadata(key)).toInt()
            val frames = value(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)
            val duration = value(MediaMetadataRetriever.METADATA_KEY_DURATION)
            check(frames > 1 && duration > 0) { "No playable video in $name" }
            checkNotNull(reader.getFrameAtTime(0)).recycle()
            metadata
                .put("width", value(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH))
                .put("height", value(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT))
                .put("durationMs", duration)
                .put("frames", frames)
        }
        val digest = MessageDigest.getInstance("SHA-256")
        DigestInputStream(video.inputStream(), digest).use { stream ->
            TestStorage().openOutputFile(name).use { stream.copyTo(it) }
        }
        saveMetadata(name, metadata.put("sha256", digest.digest().toHexString()))
    }

    private fun deviceMetadata(): JSONObject {
        val run =
            checkNotNull(InstrumentationRegistry.getArguments().getString("okouScreenshotRun"))
        val configuration =
            InstrumentationRegistry.getInstrumentation().targetContext.resources.configuration
        return JSONObject()
            .put("runId", run)
            .put("api", Build.VERSION.SDK_INT)
            .put("device", Build.MODEL)
            .put("locale", configuration.locales.toLanguageTags())
            .put("densityDpi", configuration.densityDpi)
            .put("fontScale", configuration.fontScale)
            .put("nightMode", configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK)
    }

    private fun saveMetadata(name: String, metadata: JSONObject) {
        TestStorage().openOutputFile("$name.json").use {
            it.write(metadata.toString().toByteArray(Charsets.UTF_8))
        }
    }
}
