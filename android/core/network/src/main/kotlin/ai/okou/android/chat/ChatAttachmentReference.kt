package ai.okou.android.chat

import kotlinx.serialization.Serializable

@Serializable
data class ChatAttachmentReference(
    val id: String,
    val filename: String,
    val contentType: String,
    val size: Long? = null,
    val url: String? = null,
    val voice: Boolean = false,
)
