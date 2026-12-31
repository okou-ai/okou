package ai.okou.android.chat

import ai.okou.android.api.ApiClient
import ai.okou.android.api.generated.VoicePacketRequest
import ai.okou.android.api.readWithBoundedRetry
import ai.okou.android.api.validateTransportUrl
import okhttp3.HttpUrl.Companion.toHttpUrl

interface VoiceService {
    suspend fun resolve(fileId: String): VoicePlaybackSource
}

class CanonicalVoiceService(
    private val api: ApiClient,
    private val canRead: () -> Boolean = { true },
    private val allowLoopbackCleartext: Boolean = false,
) : VoiceService {
    fun withReadGate(canRead: () -> Boolean): CanonicalVoiceService =
        CanonicalVoiceService(api, canRead, allowLoopbackCleartext)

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
}
