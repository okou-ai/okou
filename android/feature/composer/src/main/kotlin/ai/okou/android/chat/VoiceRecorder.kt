package ai.okou.android.chat

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.ShortBuffer
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal const val VoiceCaptureSeconds = 60

/** How often a recording reports its level, and so how far apart the live waveform's bars are. */
internal const val VoiceLevelMillis = 60L
internal const val VoiceSampleRate = 16_000
internal const val VoiceHeaderBytes = 44
internal const val VoiceBytesPerSecond = VoiceSampleRate * 2
internal const val MaxVoiceCaptureBytes =
    VoiceHeaderBytes + VoiceBytesPerSecond * VoiceCaptureSeconds

internal enum class VoiceAction {
    Draft,
    Text,
    Send,
}

internal fun voiceActionAtStop(
    action: VoiceAction?,
    elapsedMillis: Long,
    bytes: Int,
    dictationOnly: Boolean = false,
): VoiceAction =
    if (elapsedMillis >= VoiceCaptureSeconds * 1000L || bytes >= MaxVoiceCaptureBytes)
        if (dictationOnly && action != VoiceAction.Draft) VoiceAction.Text else VoiceAction.Draft
    else action ?: VoiceAction.Draft

internal data class VoiceResult(val wav: ByteArray, val action: VoiceAction)

internal fun voiceWavHeader(dataSize: Int): ByteArray =
    ByteBuffer.allocate(VoiceHeaderBytes)
        .order(ByteOrder.LITTLE_ENDIAN)
        .put("RIFF".toByteArray())
        .putInt(36 + dataSize)
        .put("WAVEfmt ".toByteArray())
        .putInt(16)
        .putShort(1)
        .putShort(1)
        .putInt(VoiceSampleRate)
        .putInt(VoiceBytesPerSecond)
        .putShort(2)
        .putShort(16)
        .put("data".toByteArray())
        .putInt(dataSize)
        .array()

fun encodeVoiceWav(samples: ShortArray, size: Int): ByteArray {
    require(size in 1..samples.size)
    return encodeVoiceWav(size) { it.put(samples, 0, size) }
}

private inline fun encodeVoiceWav(size: Int, write: (ShortBuffer) -> Unit): ByteArray {
    val dataSize = size * 2
    val buffer = ByteBuffer.allocate(VoiceHeaderBytes + dataSize).order(ByteOrder.LITTLE_ENDIAN)
    buffer.put(voiceWavHeader(dataSize))
    write(buffer.asShortBuffer())
    return buffer.array()
}

/** Read directly into one-second blocks. A level window can span multiple reads and blocks. */
internal class VoiceCaptureBuffer {
    private val blocks = ArrayList<ShortArray>(VoiceCaptureSeconds)
    private var peak = 0
    var size = 0
        private set

    val full: Boolean
        get() = size == VoiceSampleRate * VoiceCaptureSeconds

    inline fun read(
        read: (ShortArray, Int, Int) -> Int,
        push: (ShortArray, Int, Int) -> Unit,
    ): Int {
        if (size == blocks.size * VoiceSampleRate) blocks.add(ShortArray(VoiceSampleRate))
        val block = blocks.last()
        val offset = size % VoiceSampleRate
        val count = read(block, offset, minOf(1600, block.size - offset))
        if (count > 0) {
            push(block, offset, count)
            for (i in offset until offset + count) peak = maxOf(peak, abs(block[i].toInt()))
            size += count
        }
        return count
    }

    fun takeLevel(): Float {
        val level = sqrt(peak / 32768f)
        peak = 0
        return level
    }

    fun wav(): ByteArray =
        encodeVoiceWav(size) { pcm ->
            for (block in blocks) pcm.put(block, 0, minOf(block.size, pcm.remaining()))
        }
}

internal fun wavDurationSeconds(wav: ByteArray): Double {
    require(wav.size in VoiceHeaderBytes + 1..MaxVoiceBytes.toInt())
    val buffer = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
    require(buffer.getInt(0) == 0x46464952 && buffer.getInt(8) == 0x45564157)
    val bytesPerSecond = buffer.getInt(28)
    require(bytesPerSecond > 0)
    return (wav.size - VoiceHeaderBytes).toDouble() / bytesPerSecond
}

/** Sample at most 48 short windows from our local PCM draft. Never fetch media for a preview. */
internal suspend fun voicePreview(file: File): List<Float> =
    withContext(Dispatchers.IO) {
        try {
            RandomAccessFile(file, "r").use { audio ->
                val frames = (audio.length() - VoiceHeaderBytes) / 2
                if (frames <= 0L) return@withContext emptyList()
                val window = ByteArray(minOf(320L, frames).toInt() * 2)
                val pcm = ByteBuffer.wrap(window).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                List(48) { index ->
                    audio.seek(VoiceHeaderBytes + (frames - pcm.capacity()) * index / 47 * 2)
                    audio.readFully(window)
                    var peak = 0
                    for (i in 0 until pcm.capacity()) peak = maxOf(peak, abs(pcm.get(i).toInt()))
                    sqrt(peak / 32768f)
                }
            }
        } catch (_: IOException) {
            emptyList()
        }
    }

/** One capture, owned by the foreground composer. Only the audio worker operates the device. */
internal class VoiceRecorder(private val dictationOnly: Boolean = false) {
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
                val samples = VoiceCaptureBuffer()
                if (requestedAction != null) return@withContext null
                audio.startRecording()
                check(audio.recordingState == AudioRecord.RECORDSTATE_RECORDING)
                val start = SystemClock.elapsedRealtime()
                var lastUpdate = start
                while (requestedAction == null && !samples.full) {
                    ensureActive()
                    val now = SystemClock.elapsedRealtime()
                    if (now - start >= VoiceCaptureSeconds * 1000L) break
                    val count =
                        samples.read(
                            read = { block, offset, limit ->
                                audio.read(block, offset, limit, AudioRecord.READ_NON_BLOCKING)
                            },
                            push = { block, offset, length -> upload?.push(block, offset, length) },
                        )
                    if (count < 0) {
                        // An audio device interruption can never complete a send gesture.
                        if (samples.size == 0) error("Voice input unavailable")
                        return@withContext VoiceResult(samples.wav(), VoiceAction.Draft)
                    }
                    if (now - lastUpdate >= VoiceLevelMillis) {
                        progress(((now - start) / 1000).toInt(), samples.takeLevel())
                        lastUpdate = now
                    }
                    if (count == 0) delay(12)
                }
                if (samples.size == 0) return@withContext null
                val action =
                    voiceActionAtStop(
                        requestedAction,
                        SystemClock.elapsedRealtime() - start,
                        VoiceHeaderBytes + samples.size * 2,
                        dictationOnly,
                    )
                VoiceResult(samples.wav(), action)
            } finally {
                audio.release()
            }
        }
}
