package ai.okou.android.chat

internal val DraftChatAttachment.voiceDurationSeconds: Int?
    get() =
        size
            ?.takeIf { voice && it > VoiceHeaderBytes }
            ?.let {
                ((it - VoiceHeaderBytes + VoiceBytesPerSecond - 1) / VoiceBytesPerSecond).toInt()
            }

internal fun List<DraftChatAttachment>.canAddVoice(bytes: Long): Boolean =
    bytes in 1..MaxVoiceBytes && fitsVoiceLimit(MaxVoiceClips - 1, MaxVoiceBytes - bytes) { true }

// A confirmed skip leaves failed uploads out of the message.
internal val List<DraftChatAttachment>.voiceOverLimit: Boolean
    get() = !fitsVoiceLimit(MaxVoiceClips, MaxVoiceBytes) { it.reference != null }

private inline fun List<DraftChatAttachment>.fitsVoiceLimit(
    maxClips: Int,
    maxBytes: Long,
    include: (DraftChatAttachment) -> Boolean,
): Boolean {
    var count = 0
    var bytes = 0L
    for (clip in this) {
        if (!clip.voice || !include(clip)) continue
        count++
        bytes += clip.size ?: 0
        if (count > maxClips || bytes > maxBytes) return false
    }
    return true
}
