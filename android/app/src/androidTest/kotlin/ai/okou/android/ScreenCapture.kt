package ai.okou.android

import android.content.res.Configuration
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.core.app.takeScreenshot as captureBitmap
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.waitForStableInActiveWindow
import java.io.Closeable
import java.io.File
import java.io.OutputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import org.json.JSONObject

/** Writes screenshots and recordings from manual capture scenarios to Test Storage. */
object ScreenCapture {
    fun takeScreenshot(name: String) {
        require(Regex("[A-Za-z0-9][A-Za-z0-9._-]*\\.png").matches(name))
        val metadata = deviceMetadata()
        val bitmap = captureBitmap()
        try {
            metadata.put("width", bitmap.width).put("height", bitmap.height)
            saveCapture(name, metadata) {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            bitmap.recycle()
        }
    }

    /** Record a single interaction on the managed phone, including its final UI assertion. */
    fun recordVideo(
        name: String,
        bitRate: Int = 6_000_000,
        timeLimitSeconds: Int = 180,
        actions: () -> Unit,
    ) {
        require(Regex("[A-Za-z0-9][A-Za-z0-9._-]*\\.mp4").matches(name))
        require(bitRate in 100_000..200_000_000)
        require(timeLimitSeconds in 1..180)
        check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
        val metadata =
            deviceMetadata().put("bitRate", bitRate).put("timeLimitSeconds", timeLimitSeconds)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val video = File.createTempFile("okou-", ".mp4", instrumentation.targetContext.cacheDir)
        // screenrecord replaces the destination with a shell-owned file. Transfer the finalized
        // bytes through stdout instead of asking the app to open that file.
        val remote = "/data/local/tmp/${video.name}"
        try {
            val (out, input) = instrumentation.uiAutomation.executeShellCommandRw("sh")
            ParcelFileDescriptor.AutoCloseInputStream(out).use { recording ->
                val control = ParcelFileDescriptor.AutoCloseOutputStream(input)
                val started = SystemClock.elapsedRealtime()
                // Closing stdin exits this shell. Its trap stops only its own child and waits
                // for the MP4 muxer before the file is opened, even when an assertion fails.
                val recorder = Closeable {
                    val elapsed = SystemClock.elapsedRealtime() - started
                    control.close()
                    val bytes = video.outputStream().use { recording.copyTo(it) }
                    check(elapsed < timeLimitSeconds * 1000L) {
                        "Recording exceeded the ${timeLimitSeconds}s limit: $name"
                    }
                    check(bytes > 0) { "screenrecord failed for $name" }
                    saveVideo(name, video, metadata)
                }
                recorder.use {
                    val command = "screenrecord --bit-rate $bitRate --time-limit $timeLimitSeconds"
                    control.write(
                        ("$command $remote >&2 &\n" +
                                "trap 'kill -INT $! && wait $! && cat $remote; rm -f $remote' EXIT\n")
                            .toByteArray(),
                    )
                    // screenrecord creates an empty file before starting the encoder.
                    val ready =
                        object : Condition<UiDevice, Boolean> {
                            override fun apply(device: UiDevice) =
                                (device
                                    .executeShellCommand("stat -c %s $remote")
                                    .trim()
                                    .toLongOrNull() ?: 0) > 0
                        }
                    val device = UiDevice.getInstance(instrumentation)
                    check(device.wait(ready, 10_000) == true) {
                        "screenrecord did not start for $name"
                    }
                    // Accessibility can report the destination before its first frame reaches
                    // screenrecord. Keep recording as the screen settles, even on action failure.
                    val settle = Closeable {
                        device
                            .waitForStableInActiveWindow(stableTimeoutMs = 1_000)
                            .screenshot
                            ?.recycle()
                    }
                    settle.use { actions() }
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
        saveCapture(name, metadata) { output -> video.inputStream().use { it.copyTo(output) } }
    }

    private fun deviceMetadata(): JSONObject {
        val run = checkNotNull(InstrumentationRegistry.getArguments().getString("okouCaptureRunId"))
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

    private fun saveCapture(name: String, metadata: JSONObject, write: (OutputStream) -> Unit) {
        val storage = TestStorage()
        val digest = MessageDigest.getInstance("SHA-256")
        DigestOutputStream(storage.openOutputFile(name), digest).use(write)
        metadata.put("sha256", digest.digest().toHexString())
        storage.openOutputFile("$name.json").use {
            it.write(metadata.toString().toByteArray(Charsets.UTF_8))
        }
    }
}
