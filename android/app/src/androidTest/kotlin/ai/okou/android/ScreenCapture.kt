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
import kotlin.math.roundToLong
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
        animationDurationScale: Float? = null,
        actions: () -> Unit,
    ) {
        require(Regex("[A-Za-z0-9][A-Za-z0-9._-]*\\.mp4").matches(name))
        require(bitRate in 100_000..200_000_000)
        require(timeLimitSeconds in 1..180)
        require(animationDurationScale == null || animationDurationScale in 1f..20f)
        check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)

        val metadata =
            deviceMetadata().put("bitRate", bitRate).put("timeLimitSeconds", timeLimitSeconds)
        animationDurationScale?.let { metadata.put("animationDurationScale", it) }
        val scale = animationDurationScale ?: 1f
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val device = UiDevice.getInstance(instrumentation)
        val video = File.createTempFile("okou-", ".mp4", instrumentation.targetContext.cacheDir)
        var recorded = false

        fun record() {
            val (out, input) = instrumentation.uiAutomation.executeShellCommandRw("sh")
            ParcelFileDescriptor.AutoCloseInputStream(out).use { recording ->
                val control = ParcelFileDescriptor.AutoCloseOutputStream(input)
                val started = SystemClock.elapsedRealtime()
                // Closing stdin runs the trap and waits for the muxer before copying the MP4.
                val recorder = Closeable {
                    val elapsed = SystemClock.elapsedRealtime() - started
                    control.close()
                    val bytes = video.outputStream().use { recording.copyTo(it) }
                    check(elapsed < timeLimitSeconds * 1000L) {
                        "Recording exceeded the ${timeLimitSeconds}s limit: $name"
                    }
                    check(bytes > 0) { "screenrecord failed for $name" }
                    recorded = true
                }
                recorder.use {
                    val command = "screenrecord --bit-rate $bitRate --time-limit $timeLimitSeconds"
                    device.startRecording(control, command, video, name)
                    // Accessibility can see the destination before its first frame reaches
                    // screenrecord. Let the screen settle even on action failure.
                    val settle = Closeable {
                        device
                            .waitForStableInActiveWindow(
                                stableTimeoutMs = (1_000 * scale).roundToLong(),
                            )
                            .screenshot
                            ?.recycle()
                    }
                    settle.use { actions() }
                }
            }
        }

        // Export a finalized recording even if actions failed, after restoring the device.
        val export = Closeable {
            try {
                if (recorded) {
                    saveVideo(name, video, metadata)
                    if (scale > 1f) savePlayback(name, video, scale)
                }
            } finally {
                video.delete()
            }
        }
        export.use { device.withAnimatorScale(animationDurationScale, ::record) }
    }

    private fun UiDevice.startRecording(
        control: OutputStream,
        command: String,
        video: File,
        name: String,
    ) {
        // screenrecord replaces the destination with a shell-owned file. Stop only our
        // own child and transfer its finalized bytes through stdout.
        val remote = "/data/local/tmp/${video.name}"
        control.write(
            ("$command $remote >&2 &\n" +
                    "trap 'kill -INT $! && wait $! && cat $remote; rm -f $remote' EXIT\n")
                .toByteArray(),
        )
        // screenrecord creates an empty file before starting the encoder.
        val ready =
            object : Condition<UiDevice, Boolean> {
                override fun apply(device: UiDevice): Boolean {
                    val size = device.executeShellCommand("stat -c %s $remote").trim()
                    return (size.toLongOrNull() ?: 0) > 0
                }
            }
        check(wait(ready, 10_000) == true) { "screenrecord did not start for $name" }
    }

    private fun savePlayback(name: String, video: File, speed: Float) {
        val playback = File.createTempFile("okou-", ".mp4", video.parentFile)
        try {
            accelerateVideo(video, playback, speed)
            // Keep the companion outside the namespace of recipe-declared MP4s.
            saveVideo("$name.playback", playback, deviceMetadata().put("playbackSpeed", speed))
        } finally {
            playback.delete()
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
