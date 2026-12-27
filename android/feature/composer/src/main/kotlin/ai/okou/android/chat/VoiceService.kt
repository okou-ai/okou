package ai.okou.android.chat

import ai.okou.android.api.ApiClient
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.SignedTransferClient
import ai.okou.android.api.generated.PolishVoiceRequest
import ai.okou.android.api.generated.VoicePacketRequest
import ai.okou.android.api.readWithBoundedRetry
import ai.okou.android.api.validateTransportUrl
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.RequestBody.Companion.toRequestBody

data class VoicePlaybackSource(val url: HttpUrl, val durationSeconds: Double?)

interface VoiceService {
    suspend fun resolve(fileId: String): VoicePlaybackSource

    suspend fun readClip(file: File?, fileId: String?): ByteArray

    suspend fun dictate(wav: ByteArray, text: String, start: Int, end: Int): String?
}

internal class VoiceQuotaExceeded : Exception()

private const val MaxSegmentSeconds = 75
private const val OverlapSeconds = 2

class CanonicalVoiceService(
    private val api: ApiClient,
    private val transfers: SignedTransferClient,
    private val canRead: () -> Boolean = { true },
    private val allowLoopbackCleartext: Boolean = false,
) : VoiceService {
    fun withReadGate(canRead: () -> Boolean): CanonicalVoiceService =
        CanonicalVoiceService(api, transfers, canRead, allowLoopbackCleartext)

    internal suspend fun patchVoice(body: VoicePacketRequest) = api.write { token ->
        check(canRead())
        uploadVoicePackets(token, body)
    }

    override suspend fun resolve(fileId: String): VoicePlaybackSource {
        val response = readWithBoundedRetry(canRead) { api.resolveChatUpload(fileId) }
        val url = response.downloadUrl.toHttpUrl()
        validateTransportUrl(url, allowLoopbackCleartext = allowLoopbackCleartext)
        return VoicePlaybackSource(
            url,
            response.voiceDurationSeconds?.takeIf { it.isFinite() && it > 0 },
        )
    }

    override suspend fun readClip(file: File?, fileId: String?): ByteArray {
        if (file != null) {
            val local =
                withContext(Dispatchers.IO) {
                    file.takeIf { it.isFile && it.length() in 1..MaxVoiceBytes }?.readBytes()
                }
            if (local != null) return local
        }
        val audio = transfers.download(resolve(checkNotNull(fileId)).url, MaxVoiceBytes)
        // Synced clips may be Opus. The transcription API still takes 16 kHz PCM WAV.
        return if (audio.size >= 4 && audio.copyOf(4).contentEquals("OggS".toByteArray())) {
            withContext(Dispatchers.IO) { decodeVoiceWav(audio) }
        } else audio
    }

    override suspend fun dictate(wav: ByteArray, text: String, start: Int, end: Int): String? {
        if (!readWithBoundedRetry(canRead) { api.read { voiceQuota(it) } }.allowed) {
            throw VoiceQuotaExceeded()
        }
        return withContext(Dispatchers.Default) {
            val duration = wavDurationSeconds(wav)
            val context = voiceEditorContext(text, start, end)
            val segments = mutableListOf<String>()
            for ((index, audio) in transcriptionAudio(wav, duration).withIndex()) {
                val previous =
                    segments.joinToString(" ").takeLast(1000).trimStart(Char::isLowSurrogate)
                val options = buildJsonObject {
                    put("previousTranscript", JsonPrimitive(previous))
                    put(
                        "overlapDurationSeconds",
                        JsonPrimitive(if (index == 0) 0 else OverlapSeconds),
                    )
                    put("totalDurationSeconds", JsonPrimitive(duration))
                }
                val body =
                    MultipartBody.Builder()
                        .setType(MultipartBody.FORM)
                        .addFormDataPart(
                            "file",
                            "segment.wav",
                            audio.toRequestBody("audio/wav".toMediaType()),
                        )
                        .addFormDataPart("options", options.toString())
                        .addFormDataPart("editorContext", context.toString())
                        .build()
                val speech = api.transcribeVoice(body)?.trim()
                if (!speech.isNullOrEmpty()) segments.add(speech)
            }
            if (segments.isEmpty()) return@withContext null
            val transcript = segments.joinToString(" ")
            try {
                api.write { polishVoice(it, PolishVoiceRequest(segments)) }
                    .text
                    .trim()
                    .ifEmpty { transcript }
            } catch (_: ApiFailure.Network) {
                transcript
            } catch (error: ApiFailure.Http) {
                if (error.status < 500) throw error
                transcript
            }
        }
    }
}

// Web and iOS can sync a longer clip in the same 16 kHz mono PCM format as Android.
// Keep short clips intact and materialize just one additional WAV at a time.
private fun transcriptionAudio(wav: ByteArray, duration: Double): Sequence<ByteArray> {
    if (duration <= MaxSegmentSeconds) return sequenceOf(wav)
    val size = wav.size - VoiceHeaderBytes
    require(size % 2 == 0 && wav.copyOf(VoiceHeaderBytes).contentEquals(voiceWavHeader(size)))
    return sequence {
        var offset = 0
        while (true) {
            val end = minOf(size, offset + MaxSegmentSeconds * VoiceBytesPerSecond)
            val segment = ByteArray(VoiceHeaderBytes + end - offset)
            voiceWavHeader(end - offset).copyInto(segment)
            wav.copyInto(
                segment,
                VoiceHeaderBytes,
                VoiceHeaderBytes + offset,
                VoiceHeaderBytes + end,
            )
            yield(segment)
            if (end == size) break
            offset = end - OverlapSeconds * VoiceBytesPerSecond
        }
    }
}

private fun voiceEditorContext(text: String, start: Int, end: Int) = buildJsonObject {
    put(
        "before",
        JsonPrimitive(text.substring(0, start).takeLast(1000).trimStart(Char::isLowSurrogate)),
    )
    put(
        "selected",
        JsonPrimitive(text.substring(start, end).take(1000).trimEnd(Char::isHighSurrogate)),
    )
    put("after", JsonPrimitive(text.substring(end).take(1000).trimEnd(Char::isHighSurrogate)))
}
