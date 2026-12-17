package ai.okou.android.chat

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

internal const val MaxVoiceClips = 32
internal const val MaxVoiceBytes = 25L * 1024 * 1024

/** The canonical voice part has no public URL, filename or attachment metadata. */
internal fun voiceReference(id: String) =
    ChatAttachmentReference(id, "voice.wav", "audio/wav", voice = true)

internal fun JsonObject.voiceClipIds(): List<String>? {
    if (keys != setOf("type", "clips") || stringField("type") != "voice") return null
    val clips = this["clips"] as? JsonArray ?: return null
    if (clips.size !in 1..MaxVoiceClips) return null
    return clips.map { item ->
        val clip = item as? JsonObject ?: return null
        if (clip.keys != setOf("fileId")) return null
        clip.stringField("fileId")?.takeIf(::isStrictUuid) ?: return null
    }
}

internal fun voicePart(clips: List<ChatAttachmentReference>) = buildJsonObject {
    put("type", JsonPrimitive("voice"))
    put(
        "clips",
        JsonArray(
            clips.map { clip ->
                buildJsonObject { put("fileId", JsonPrimitive(clip.id)) }
            },
        ),
    )
}

internal fun List<DraftChatAttachment>.canAddVoice(bytes: Long): Boolean {
    val voice = filter { it.voice }
    return voice.size < MaxVoiceClips && bytes in 1..MaxVoiceBytes - voice.sumOf { it.size ?: 0 }
}
