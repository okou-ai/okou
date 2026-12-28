package ai.okou.android.foryou

import ai.okou.android.api.generated.ComposerDraft
import ai.okou.android.api.generated.ForYouFeedbackRequestKind

/** Observe the same snapshot as the host without publishing the deck in the library API. */
val ForYouState.cardIds: List<String>?
    get() = cards?.map { it.id }

val ForYouState.currentSuggestion: ForYouCustomReply?
    get() = current as? ForYouCard.Suggestion

val ForYouState.unavailableSourceIds: Set<String>
    get() = unavailableSources

fun ForYouState.sourceTitle(id: String) = sourceTitles[id]

val ForYouState.readStartedAt
    get() = initialReadStartedAt

val ForYouState.noticeMessage
    get() = notice?.value?.message

val ForYouState.hasRefreshFailure
    get() = refreshFailure != null

fun ForYouModel.reloadCards() = load()

fun ForYouModel.checkCardSource(id: String) = checkSource(id)

fun ForYouModel.openCardSource(cardId: String, threadId: String) =
    act(cardId, ForYouAction.Source(threadId))

fun ForYouModel.openDirection(cardId: String) = act(cardId, ForYouAction.OpenDirection)

fun ForYouModel.cancelDirection(cardId: String) = closeDirection(cardId)

fun ForYouModel.cancelFeedback(cardId: String) = showFeedback(cardId, false)

/** Capture the original option so a later tap cannot silently target a replacement card. */
fun ForYouState.presetAction(threadId: String? = null): ForYouModel.() -> Unit {
    val card = current as ForYouCard.Suggestion
    val option = card.content.options.single { threadId == null || it.threadId == threadId }
    return { act(card.id, ForYouAction.Choose(option)) }
}

fun ForYouState.laterAction(): ForYouModel.() -> Unit {
    val id = checkNotNull(current).id
    val later = ForYouAction.Respond(ForYouFeedbackRequestKind.LATER)
    return { act(id, later) }
}

fun ForYouState.noticeDismissal(): ForYouModel.() -> Unit {
    val receipt = checkNotNull(notice)
    return { dismissNotice(receipt) }
}

fun automationCardState(): ForYouState {
    val content = AutomationContent("auto-1", "Daily digest", "Check morning updates", 2, false)
    val card = ForYouCard.Automation("card-1", content)
    return ForYouState(cards = listOf(card), selectedId = card.id)
}

fun suggestionReply(
    id: String,
    title: String,
    rationale: String,
    threadId: String,
    draft: ComposerDraft,
    contextVersion: String,
): ForYouCustomReply =
    ForYouCard.Suggestion(
        id,
        SuggestionContent(title, rationale, emptyList(), ForYouDirectionTarget(threadId, draft)),
        snapshot = null,
        contextVersion = contextVersion,
    )
