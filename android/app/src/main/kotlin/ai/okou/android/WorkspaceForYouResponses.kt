package ai.okou.android

import ai.okou.android.api.ApiFailure
import ai.okou.android.chat.AttachmentSkip
import ai.okou.android.chat.ChatComposerModel
import ai.okou.android.chat.ChatListModel
import ai.okou.android.chat.ComposerEntry
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.composerMessageParts
import ai.okou.android.chat.messageParts
import ai.okou.android.foryou.ForYouAttempt
import ai.okou.android.foryou.ForYouCard
import ai.okou.android.foryou.ForYouOption
import ai.okou.android.foryou.ForYouResponses
import ai.okou.android.foryou.SubmitDirection

internal class WorkspaceForYouResponses(
    private val chats: ChatListModel,
    private val composer: ChatComposerModel,
) : ForYouResponses {
    override fun sourceTitle(id: String) =
        chats.uiState.value.threads.firstOrNull { it.id == id }?.title

    override suspend fun resolveVisibleChat(id: String): Boolean {
        chats.resolveSearchChats(setOf(id))
        return chats.uiState.value.threads.any { it.id == id && it.hidden != true }
    }

    override suspend fun open(cardId: String) = composer.suggestionAttempt(cardId).forYouAttempt()

    override fun attempt(cardId: String) =
        composer.uiState.value.entry(ComposerTarget(suggestionId = cardId)).forYouAttempt()

    private fun ComposerEntry.forYouAttempt() =
        ForYouAttempt(
            optionId = suggestionOption,
            draftThreadId = suggestionDraftThreadId,
            pendingEventId = pending?.eventId,
            pendingThreadId = pending?.takeIf { it.create == null }?.threadId,
            accepted = receipt != null,
        )

    override val sendDirection = composer.directionSubmission(null)

    override suspend fun sendPreset(card: ForYouCard.Suggestion, option: ForYouOption) {
        val target = ComposerTarget(suggestionId = card.id)
        check(
            composer.sendSuggestion(target, null, card.content.title, option.id) {
                option.draft.messageParts()?.takeIf { it.isNotEmpty() }
                    ?: throw ApiFailure.IncompatibleResponse()
            } != null,
        )
    }

    override suspend fun prepend(
        cardId: String,
        option: ForYouOption,
        threadId: String,
        syncDraft: Boolean,
    ) {
        composer.prependSuggestion(cardId, option.id, threadId, option.draft, syncDraft)
    }

    override fun finish(cardId: String, retainReceipt: Boolean) {
        composer.finishSuggestion(ComposerTarget(suggestionId = cardId), retainReceipt)
    }
}

internal fun ChatComposerModel.directionSubmission(skip: AttachmentSkip?): SubmitDirection =
    { card, threadId ->
        val target = ComposerTarget(suggestionId = card.id)
        check(
            sendSuggestion(target, threadId, card.content.title, "custom", skip) { draft ->
                card.customMessage(
                    composerMessageParts(draft.entry(target).text, draft.mentions(target)),
                    draft.attachments(target).mapNotNull { it.reference },
                )
            } != null,
        )
    }
