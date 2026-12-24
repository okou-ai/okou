package ai.okou.android.foryou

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

internal typealias SubmitDirection = suspend (ForYouCard.Suggestion, String?) -> Unit

/** Available after workspace verification, including when the inbox opened from cache. */
internal interface ForYouResponses {
    fun sourceTitle(id: String): String?

    suspend fun resolveVisibleChat(id: String): Boolean

    suspend fun open(cardId: String): ForYouAttempt

    fun attempt(cardId: String): ForYouAttempt

    val sendDirection: SubmitDirection

    suspend fun sendPreset(card: ForYouCard.Suggestion, option: ForYouOption)

    suspend fun prepend(cardId: String, option: ForYouOption, threadId: String, syncDraft: Boolean)

    fun finish(cardId: String, retainReceipt: Boolean = false)
}
