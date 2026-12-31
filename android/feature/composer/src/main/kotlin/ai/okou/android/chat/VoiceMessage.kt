package ai.okou.android.chat

internal val DraftChatAttachment.voiceDurationSeconds: Int?
    get() =
        size
            ?.takeIf { voice && it > VoiceHeaderBytes }
            ?.let {
                ((it - VoiceHeaderBytes + VoiceBytesPerSecond - 1) / VoiceBytesPerSecond).toInt()
            }

// Admission counts every local clip. Synced references can lack size metadata.
internal fun List<DraftChatAttachment>.voiceCaptureSeconds(): Int {
    val bytes = remainingVoiceBytes(MaxVoiceClips - 1) { true }
    return ((bytes - VoiceHeaderBytes).coerceAtLeast(0) / VoiceBytesPerSecond).toInt()
}

// A confirmed skip leaves failed uploads out of the message.
internal val List<DraftChatAttachment>.voiceOverLimit: Boolean
    get() = remainingVoiceBytes(MaxVoiceClips) { it.reference != null } < 0

private inline fun List<DraftChatAttachment>.remainingVoiceBytes(
    maxClips: Int,
    include: (DraftChatAttachment) -> Boolean,
): Long {
    var count = 0
    var remaining = MaxVoiceBytes
    for (clip in this) {
        if (!clip.voice || !include(clip)) continue
        count++
        remaining -= clip.size ?: 0
        if (count > maxClips || remaining < 0) return -1
    }
    return remaining
}
