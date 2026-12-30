package ai.okou.android.chat

import ai.okou.android.api.ApiClient
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.SignedTransferClient
import ai.okou.android.api.generated.PolishVoiceRequest
import ai.okou.android.api.generated.VoicePacketRequest
import ai.okou.android.api.readWithBoundedRetry
import ai.okou.android.api.validateTransportUrl
import java.io.File
import java.io.RandomAccessFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.RequestBody.Companion.toRequestBody

interface VoiceService {
    suspend fun resolve(fileId: String): VoicePlaybackSource

    suspend fun dictate(
        file: File?,
        fileId: String?,
        text: String,
        start: Int,
        end: Int,
        onSegment: (Int, Int) -> Unit = { _, _ -> },
    ): String?
}

internal class VoiceQuotaExceeded : Exception()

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

    override suspend fun dictate(
        file: File?,
        fileId: String?,
        text: String,
        start: Int,
        end: Int,
        onSegment: (Int, Int) -> Unit,
    ): String? =
        withContext(Dispatchers.IO) {
            if (file != null && file.isFile && file.length() in 1..MaxVoiceBytes) {
                RandomAccessFile(file, "r").use {
                    transcribe(VoiceSegments(it), text, start, end, onSegment)
                }
            } else {
                transcribe(
                    VoiceSegments(downloadClip(checkNotNull(fileId))),
                    text,
                    start,
                    end,
                    onSegment,
                )
            }
        }

    private suspend fun downloadClip(fileId: String): ByteArray {
        val audio = transfers.download(resolve(fileId).url, MaxVoiceBytes)
        // Synced clips may be Opus. The transcription API still takes 16 kHz PCM WAV.
        return if (audio.size >= 4 && audio.copyOf(4).contentEquals("OggS".toByteArray())) {
            decodeVoiceWav(audio)
        } else audio
    }

    private fun ensureTranscriptionAllowed() {
        if (!canRead()) throw CancellationException("Voice transcription no longer available")
    }

    private suspend fun transcribe(
        audio: VoiceSegments,
        text: String,
        start: Int,
        end: Int,
        onSegment: (Int, Int) -> Unit,
    ): String? {
        if (!readWithBoundedRetry(canRead) { api.read { voiceQuota(it) } }.allowed) {
            throw VoiceQuotaExceeded()
        }
        val context = voiceEditorContext(text, start, end)
        val segments = mutableListOf<String>()
        for (index in 0 until audio.count) {
            ensureTranscriptionAllowed()
            if (audio.count > 1) onSegment(index + 1, audio.count)
            val previous = segments.joinToString(" ").takeLast(1000).trimStart(Char::isLowSurrogate)
            val options = buildJsonObject {
                put("previousTranscript", JsonPrimitive(previous))
                put(
                    "overlapDurationSeconds",
                    JsonPrimitive(if (index == 0) 0 else OverlapSeconds),
                )
                put("totalDurationSeconds", JsonPrimitive(audio.duration))
            }
            val body =
                MultipartBody.Builder()
                    .setType(MultipartBody.FORM)
                    .addFormDataPart(
                        "file",
                        "segment.wav",
                        audio[index].toRequestBody("audio/wav".toMediaType()),
                    )
                    .addFormDataPart("options", options.toString())
                    .addFormDataPart("editorContext", context.toString())
                    .build()
            val speech = api.transcribeVoice(body)?.trim()
            if (!speech.isNullOrEmpty()) segments.add(speech)
        }
        if (segments.isEmpty()) return null
        val transcript = segments.joinToString(" ")
        return try {
            api.write {
                    ensureTranscriptionAllowed()
                    polishVoice(it, PolishVoiceRequest(segments))
                }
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
