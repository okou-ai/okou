package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.composer.VoicePacketReceipt
import ai.okou.android.api.generated.composer.VoicePacketRequest
import android.media.MediaCodec
import android.media.MediaFormat
import java.io.IOException
import java.nio.ByteOrder
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

private const val BatchPackets = 250 // Five seconds of 20 ms Opus packets.
private const val FrameSamples = 320

/** Retain an unacknowledged prefix for the user's send, including a lost PATCH response. */
internal class VoicePackets(private val patch: suspend (VoicePacketRequest) -> VoicePacketReceipt) {
    private val id = UUID.randomUUID().toString()
    private var offset = 0L
    private val packets = mutableListOf<String>()
    private var paused = false
    @Volatile private var started = false

    private suspend fun append(samples: Long? = null): String? {
        val batch = packets.take(BatchPackets)
        started = true
        val receipt = patch(VoicePacketRequest(id, offset, batch, samples))
        check(receipt.offset == offset + batch.size)
        if (samples != null) checkNotNull(receipt.fileId)
        packets.subList(0, batch.size).clear()
        offset = receipt.offset
        return receipt.fileId
    }

    suspend fun add(packet: String, stage: Boolean) {
        // A lost receipt may need replay at send. Bound that backlog even with a fast codec.
        if (paused && packets.size >= 2 * BatchPackets) throw IOException("Voice upload stalled")
        packets.add(packet)
        if (!stage || paused || packets.size < BatchPackets) return
        try {
            append()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            paused = true
        }
    }

    suspend fun finish(samples: Long): String {
        while (packets.size > BatchPackets) append()
        return checkNotNull(append(samples))
    }

    suspend fun discard() {
        if (started) {
            val receipt = patch(VoicePacketRequest(id, 0, emptyList(), discard = true))
            check(receipt.offset == 0L && receipt.fileId == null)
        }
    }
}

/** The recorder retains the original WAV. Neither codec nor HTTP work runs on the audio thread. */
internal class VoiceOpusUpload(
    private val scope: CoroutineScope,
    patch: suspend (VoicePacketRequest) -> VoicePacketReceipt,
) {
    private val packets = VoicePackets(patch)
    // At most two five-second batches of 100 ms reads can wait behind codec or network work.
    private val chunks = Channel<ShortArray>(100)
    private val discarded = AtomicBoolean(false)
    private val encoded =
        scope.async(Dispatchers.IO) {
            try {
                val first = chunks.receiveCatching().getOrNull() ?: return@async null
                encode(first)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: IOException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            } catch (_: IllegalStateException) {
                null
            } finally {
                chunks.cancel()
            }
        }

    fun push(samples: ShortArray, count: Int) {
        // Never block AudioRecord or publish a stream with missing samples.
        if (!discarded.get() && chunks.trySend(samples.copyOf(count)).isFailure) discard()
    }

    fun stop() {
        chunks.close()
    }

    fun discard() {
        if (!discarded.compareAndSet(false, true)) return
        encoded.cancel()
        scope.launch {
            try {
                packets.discard()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // An offline discard is also covered by the worker's expiration alarm.
            }
        }
    }

    suspend fun finish(size: Long): String? {
        if (discarded.get()) return null
        val samples =
            try {
                encoded.await()
            } catch (_: CancellationException) {
                currentCoroutineContext().ensureActive()
                null
            }
        if (samples == null || samples * 2 + VoiceHeaderBytes != size) {
            discard()
            return null
        }
        return try {
            packets.finish(samples)
        } catch (error: ApiFailure.Http) {
            if (error.status != 409 && error.status != 503) throw error
            null
        }
    }

    private suspend fun encode(first: ShortArray): Long? {
        val mime = MediaFormat.MIMETYPE_AUDIO_OPUS
        val format = MediaFormat.createAudioFormat(mime, VoiceSampleRate, 1)
        format.setInteger(MediaFormat.KEY_BIT_RATE, 32_000)
        val codec = MediaCodec.createEncoderByType(mime)
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            val info = MediaCodec.BufferInfo()
            var samples = 0L
            var frames = 0L
            var chunk = first
            var position = 0
            var ending = false
            var eos = false
            while (true) {
                currentCoroutineContext().ensureActive()
                if (!ending && position == chunk.size) {
                    val next = chunks.receiveCatching().getOrNull()
                    ending = next == null
                    // Pad the encoder delay. The server trims to the original sample count.
                    chunk = next ?: ShortArray(FrameSamples)
                    position = 0
                }
                val input = if (eos) -1 else codec.dequeueInputBuffer(10_000)
                if (input >= 0) {
                    val buffer =
                        checkNotNull(codec.getInputBuffer(input))
                            .order(ByteOrder.LITTLE_ENDIAN)
                            .asShortBuffer()
                    val count = minOf(buffer.remaining(), chunk.size - position)
                    buffer.put(chunk, position, count)
                    position += count
                    eos = ending && position == chunk.size
                    codec.queueInputBuffer(
                        input,
                        0,
                        count * 2,
                        samples * 1_000_000 / VoiceSampleRate,
                        if (eos) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0,
                    )
                    if (!ending) samples += count
                }
                do {
                    val index = codec.dequeueOutputBuffer(info, if (eos || input < 0) 10_000 else 0)
                    if (index < 0) break
                    val audio = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0
                    val done = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    val packet =
                        if (audio && info.size > 0) {
                            val bytes = ByteArray(info.size)
                            checkNotNull(codec.getOutputBuffer(index)).get(bytes)
                            Base64.getEncoder().encodeToString(bytes)
                        } else null
                    codec.releaseOutputBuffer(index, false)
                    if (packet != null && frames * FrameSamples < samples + 104) {
                        packets.add(packet, stage = !ending)
                        frames++
                    }
                    if (done) return samples.takeIf { frames * FrameSamples >= samples + 104 }
                } while (true)
            }
        } finally {
            codec.release()
        }
    }
}
