package ai.okou.android.chat

import ai.okou.android.BuildConfig
import ai.okou.android.api.ApiClient
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.SignedTransferClient
import ai.okou.android.api.generated.PolishVoiceRequest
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

interface VoiceService {
    suspend fun resolve(fileId: String): HttpUrl

    suspend fun readClip(file: File?, fileId: String?): ByteArray

    suspend fun dictate(wav: ByteArray, text: String, start: Int, end: Int): String?
}

internal class VoiceQuotaExceeded : Exception()

internal class CanonicalVoiceService(
    private val api: ApiClient,
    private val transfers: SignedTransferClient,
) : VoiceService {
    override suspend fun resolve(fileId: String): HttpUrl {
        val url = api.resolveChatUpload(fileId).downloadUrl.toHttpUrl()
        validateTransportUrl(url, allowLoopbackCleartext = BuildConfig.DEBUG)
        return url
    }

    override suspend fun readClip(file: File?, fileId: String?) =
        withContext(Dispatchers.IO) {
            if (file != null && file.isFile && file.length() in 1..MaxVoiceBytes) file.readBytes()
            else transfers.download(resolve(checkNotNull(fileId)), MaxVoiceBytes)
        }

    override suspend fun dictate(wav: ByteArray, text: String, start: Int, end: Int): String? {
        if (!api.read { voiceQuota(it) }.allowed) throw VoiceQuotaExceeded()
        // One 60 second capture fits in one 75 second transcription segment.
        val body = voiceSegment(wav, text, start, end)
        val transcript =
            api.transcribeVoice(body)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return try {
            api.write { polishVoice(it, PolishVoiceRequest(listOf(transcript))) }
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

internal fun voiceSegment(wav: ByteArray, text: String, start: Int, end: Int): MultipartBody {
    val options = buildJsonObject {
        put("previousTranscript", JsonPrimitive(""))
        put("overlapDurationSeconds", JsonPrimitive(0))
        put("totalDurationSeconds", JsonPrimitive(wavDurationSeconds(wav)))
    }
    val context = buildJsonObject {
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
    return MultipartBody.Builder()
        .setType(MultipartBody.FORM)
        .addFormDataPart("file", "segment.wav", wav.toRequestBody("audio/wav".toMediaType()))
        .addFormDataPart("options", options.toString())
        .addFormDataPart("editorContext", context.toString())
        .build()
}
