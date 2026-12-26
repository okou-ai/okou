package ai.okou.android.foryou

import ai.okou.android.api.generated.ComposerDraft
import ai.okou.android.chat.ChatAttachmentReference
import kotlinx.serialization.json.JsonObject

internal data class ForYouAttempt(
    val optionId: String? = null,
    val draftThreadId: String? = null,
    val pendingEventId: String? = null,
    val pendingThreadId: String? = null,
    val accepted: Boolean = false,
) {
    val submitted: Boolean
        get() = pendingEventId != null || accepted
}

internal interface ForYouPreset {
    val id: String
    val draft: ComposerDraft
}

internal interface ForYouCustomReply {
    val id: String
    val title: String

    /** Build parts only when the composer needs a new input. */
    fun customMessage(
        note: List<JsonObject>,
        extraFiles: List<ChatAttachmentReference>,
    ): List<JsonObject>
}

internal typealias SubmitDirection = suspend (ForYouCustomReply, String?) -> Unit

/** Available after workspace verification, including when the inbox opened from cache. */
internal interface ForYouResponses {
    fun sourceTitle(id: String): String?

    suspend fun resolveVisibleChat(id: String): Boolean

    suspend fun open(cardId: String): ForYouAttempt

    fun attempt(cardId: String): ForYouAttempt

    val sendDirection: SubmitDirection

    suspend fun sendPreset(cardId: String, title: String, option: ForYouPreset)

    suspend fun prepend(cardId: String, option: ForYouPreset, threadId: String, syncDraft: Boolean)

    fun finish(cardId: String, retainReceipt: Boolean = false)
}
