package ai.okou.android.chat

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** How often a recording reports its level, and so how far apart the live waveform's bars are. */
internal const val VoiceLevelMillis = 60L

/** One capture, owned by the foreground composer. Only the audio worker operates the device. */
internal class VoiceRecorder(private val limitSeconds: Int, private val dictationOnly: Boolean) {
    private val stop = AtomicReference<VoiceAction?>(null)

    val requestedAction: VoiceAction?
        get() = stop.get()

    fun finish(action: VoiceAction) {
        stop.compareAndSet(null, action)
    }

    @SuppressLint(
        "MissingPermission",
    ) // The foreground composer checks RECORD_AUDIO before starting.
    suspend fun record(
        file: File,
        upload: VoiceOpusUpload? = null,
        progress: (Int, Float) -> Unit,
    ): VoiceResult? =
        withContext(Dispatchers.IO) {
            if (requestedAction != null) return@withContext null
            val minimum =
                AudioRecord.getMinBufferSize(
                    VoiceSampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                )
            check(minimum > 0)
            val audio =
                AudioRecord.Builder()
                    .setAudioSource(MediaRecorder.AudioSource.MIC)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(VoiceSampleRate)
                            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .build(),
                    )
                    .setBufferSizeInBytes(maxOf(minimum, VoiceBytesPerSecond / 5))
                    .build()
            try {
                file.parentFile?.mkdirs()
                RandomAccessFile(file, "rw").use { output ->
                    val wav =
                        VoiceWavWriter(output, limitSeconds) { block, count ->
                            upload?.push(block, count)
                        }
                    if (requestedAction != null) return@withContext null
                    audio.startRecording()
                    check(audio.recordingState == AudioRecord.RECORDSTATE_RECORDING)
                    val start = SystemClock.elapsedRealtime()
                    var lastUpdate = start
                    var interrupted = false
                    while (requestedAction == null) {
                        ensureActive()
                        val now = SystemClock.elapsedRealtime()
                        if (wav.atLimit(now - start)) break
                        val count =
                            try {
                                wav.read { block, offset, limit ->
                                    audio.read(block, offset, limit, AudioRecord.READ_NON_BLOCKING)
                                }
                            } catch (_: IOException) {
                                // Keep the complete prefix if the file can still be finalized.
                                interrupted = true
                                break
                            }
                        if (count < 0) {
                            interrupted = true
                            break
                        }
                        if (now - lastUpdate >= VoiceLevelMillis) {
                            progress(((now - start) / 1000).toInt(), wav.takeLevel())
                            lastUpdate = now
                        }
                        if (count == 0) delay(12)
                    }
                    wav.finish(
                        file,
                        requestedAction,
                        SystemClock.elapsedRealtime() - start,
                        interrupted,
                        dictationOnly,
                    )
                }
            } finally {
                audio.release()
            }
        }
}
