package ai.okou.android.chat

import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant9
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant9Type
import kotlinx.serialization.Serializable

@Serializable
data class ChatAttachmentReference(
    val id: String,
    val filename: String,
    val contentType: String,
    val size: Long? = null,
    val url: String? = null,
    val voice: Boolean = false,
) {
    fun part() =
        SendRequestVariant1UserMessagePartsItemVariant9(
            SendRequestVariant1UserMessagePartsItemVariant9Type.FILE,
            id,
            filename,
            contentType,
        )
}
