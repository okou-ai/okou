package ai.okou.android.foryou

import ai.okou.android.FeedbackReceipt
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.ChatThreadMetadata
import ai.okou.android.api.generated.ForYouConsumeRequest
import ai.okou.android.api.generated.ForYouFeedbackRequest
import ai.okou.android.api.generated.ForYouFeedbackRequestKind
import ai.okou.android.api.generated.ForYouReceiptSnapshot
import ai.okou.android.api.isAuthorizationLostFailure
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.readWithBoundedRetry
import ai.okou.android.api.retryBoundedRead
import ai.okou.android.api.retryBoundedReadWithRemaining
import ai.okou.android.chat.stringField
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.foryou.R
import ai.okou.android.markContentReadStart
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.util.UUID
import kotlin.time.TimeMark
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

@ConsistentCopyVisibility
data class ForYouDirection
internal constructor(
    internal val card: ForYouCard.Suggestion,
    val chat: ChatThreadMetadata?,
    val verified: Boolean = true,
) {
    val cardId: String
        get() = card.id

    val contextVersion: String?
        get() = card.contextVersion
}

internal data class ForYouNotice(
    val message: Int,
    val isFailure: Boolean = false,
    val cardId: String? = null,
)

@ConsistentCopyVisibility
data class ForYouState
internal constructor(
    val unreadCount: Long = 0,
    internal val cards: List<ForYouCard>? = null,
    val selectedId: String? = null,
    internal val reflection: String? = null,
    internal val readFailed: Boolean = false,
    internal val initialReadStartedAt: TimeMark? = null,
    private val pendingAction: ForYouAction? = null,
    val direction: ForYouDirection? = null,
    internal val feedbackOpen: Boolean = false,
    internal val unavailableSources: Set<String> = emptySet(),
    internal val sourceTitles: Map<String, String> = emptyMap(),
    // A pause event can leave the ranked page while its dismissal is still unresolved.
    internal val confirmedEnableEventIds: Set<String> = emptySet(),
    internal val confirmationRevision: Long = 0,
    internal val notice: FeedbackReceipt<ForYouNotice>? = null,
    internal val refreshFailure: FeedbackReceipt<Int>? = null,
    val openChat: String? = null,
) {
    internal val current: ForYouCard?
        get() = cards?.firstOrNull { it.id == selectedId }

    val currentDirection: ForYouDirection?
        get() = direction?.takeIf { it.cardId == current?.id }

    val busy: Boolean
        get() = pendingAction != null

    internal fun isPending(cardId: String, action: ForYouAction) =
        selectedId == cardId && pendingAction == action

    internal fun isEnableConfirmed(card: ForYouCard?) =
        card is ForYouCard.Automation && card.id in confirmedEnableEventIds

    internal fun displayedSource(card: ForYouCard): String? =
        (card as? ForYouCard.Suggestion)?.source?.takeUnless { it in unavailableSources }

    internal val position: Int
        get() = cards?.indexOfFirst { it.id == selectedId } ?: -1

    internal val unverifiedChatId: String?
        get() = direction?.takeUnless { it.verified }?.chat?.id
}

internal sealed interface ForYouAction {
    data class Source(val id: String) : ForYouAction

    data object OpenDirection : ForYouAction

    class SendDirection(val direction: ForYouDirection, val submit: SubmitDirection) : ForYouAction

    data class Choose(val option: ForYouOption) : ForYouAction

    data class Respond(
        val kind: ForYouFeedbackRequestKind,
        val requestId: String = UUID.randomUUID().toString(),
    ) : ForYouAction

    data object EnableAutomation : ForYouAction

    data object DismissEvent : ForYouAction
}

private sealed interface SourceResolution {
    data class Accepted(val chat: ChatThreadMetadata?) : SourceResolution

    data object Denied : SourceResolution
}

class ForYouModel(
    private val service: ForYouService,
    private val responsesReady: Deferred<ForYouResponses>,
    private val authorized: () -> Boolean,
    private val sessionFailure: (Exception) -> Unit,
    realtimeInvalidations: Flow<Unit> = emptyFlow(),
) : ViewModel() {
    private val mutable = MutableStateFlow(ForYouState())
    val state = mutable.asStateFlow()
    private var foreground = false
    private var visible = false
    private var summary: Job? = null
    private var summaryDirty = false
    private var deck: Job? = null
    private var deckDirty = false
    private var skipUnverifiedSourceId: String? = null
    private var actionJob: Job? = null
    private val read = mutableSetOf<String>()
    private val reading = mutableMapOf<String, Job>()
    private val checkedSources = mutableSetOf<String>()
    private val sourceReads = mutableMapOf<String, Job>()
    private val feedbackIds = mutableMapOf<Pair<String, ForYouFeedbackRequestKind>, String>()

    init {
        viewModelScope.launch { realtimeInvalidations.collect { refresh() } }
    }

    fun foreground(value: Boolean) {
        if (foreground == value) return
        foreground = value
        if (value) refresh()
        else {
            summaryDirty = false
            deckDirty = false
            skipUnverifiedSourceId = null
            summary?.cancel()
            summary = null
            deck?.cancel()
            deck = null
        }
    }

    fun visible(value: Boolean, savedCardId: String? = null) {
        if (visible == value) return
        visible = value
        if (value) {
            checkedSources.clear()
            if (mutable.value.cards == null && mutable.value.selectedId == null)
                mutable.update { it.copy(selectedId = savedCardId) }
            load()
        } else {
            mutable.update {
                it.copy(
                    feedbackOpen = false,
                    notice = null,
                    refreshFailure = null,
                    openChat = null,
                    reflection = null,
                )
            }
        }
    }

    fun refresh() {
        refreshSummary()
        if (visible) load()
    }

    private suspend fun <T : Any> readRefresh(
        canRead: () -> Boolean,
        clearPending: () -> Unit,
        read: suspend () -> T,
    ): T {
        var result: T? = null
        val failure =
            retryBoundedReadWithRemaining(canRead) { remaining ->
                clearPending()
                try {
                    result = read()
                    null
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    // Only an early failure can hand off to a refresh queued during this attempt.
                    if (remaining == 0) clearPending()
                    error
                }
            }
        if (failure != null) throw failure
        return result ?: throw CancellationException("For you read retired")
    }

    private fun refreshSummary() {
        if (!foreground || !authorized()) return
        if (summary?.isActive == true) {
            summaryDirty = true
            return
        }
        val job =
            viewModelScope.launch(start = CoroutineStart.LAZY) {
                val owner = currentCoroutineContext()[Job]
                try {
                    do {
                        summaryDirty = false
                        try {
                            responsesReady.await()
                            val unread =
                                readRefresh(
                                    canRead = { foreground && authorized() },
                                    clearPending = { summaryDirty = false },
                                    read = service::unreadCount,
                                )
                            requireCurrent()
                            mutable.update { it.copy(unreadCount = unread) }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            currentCoroutineContext().ensureActive()
                            if (error.isAuthorizationLostFailure()) {
                                evictAuthorizationLost(error, owner)
                            }
                        }
                    } while (
                        isActive && summary === owner && summaryDirty && foreground && authorized()
                    )
                } finally {
                    if (summary === owner) summary = null
                }
            }
        summary = job
        job.start()
    }

    internal fun load() = load(skipUnverifiedId = null)

    private fun load(skipUnverifiedId: String?) {
        if (!canReadDeck()) return
        if (deck?.isActive == true || mutable.value.busy) {
            if (skipUnverifiedId == null) skipUnverifiedSourceId = null
            deckDirty = true
            return
        }
        skipUnverifiedSourceId = skipUnverifiedId
        val job =
            viewModelScope.launch(start = CoroutineStart.LAZY) {
                val owner = currentCoroutineContext()[Job]
                var burstStartedAt: TimeMark? = null
                try {
                    do {
                        deckDirty = false
                        if (mutable.value.cards == null && burstStartedAt == null) {
                            burstStartedAt = markContentReadStart()
                            mutable.update {
                                it.copy(readFailed = false, initialReadStartedAt = burstStartedAt)
                            }
                        } else if (mutable.value.readFailed) {
                            mutable.update { it.copy(readFailed = false) }
                        }
                        readDeck()
                        if (mutable.value.cards != null || mutable.value.readFailed) {
                            burstStartedAt = null
                        }
                    } while (isActive && deck === owner && deckDirty && canReadDeck())
                } finally {
                    if (deck === owner) {
                        deck = null
                        skipUnverifiedSourceId = null
                    }
                    val started = burstStartedAt
                    if (started != null) {
                        mutable.update {
                            if (it.initialReadStartedAt === started)
                                it.copy(initialReadStartedAt = null)
                            else it
                        }
                    }
                }
            }
        deck = job
        job.start()
    }

    private fun canReadDeck(): Boolean = foreground && visible && authorized()

    private suspend fun readDeck() {
        val responses: ForYouResponses
        try {
            // Cached inboxes can open this screen before the verified composer is available.
            responses = responsesReady.await()
            val page =
                readRefresh(
                    canRead = ::canReadDeck,
                    clearPending = { deckDirty = false },
                    read = service::cards,
                )
            requireCurrent()
            // A lagging feed read can still offer an input we already confirmed.
            val cards =
                page.items.mapNotNull { snapshot ->
                    val card = snapshot.toForYouCard() ?: return@mapNotNull null
                    val attempt = responses.attempt(card.id)
                    card.takeUnless { attempt.optionId == "custom" && attempt.accepted }
                }
            acknowledgeSettledDirections(responses, page.receipts.orEmpty())
            val next = pruneForDeck(cards)
            mutable.value =
                next.copy(
                    direction = next.refreshedDirection(responses),
                    refreshFailure = null,
                )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            if (error.isAuthorizationLostFailure()) {
                evictAuthorizationLost(error, currentCoroutineContext()[Job])
            } else if (canReadDeck() && !deckDirty) {
                val state = mutable.value
                mutable.value =
                    if (state.cards == null)
                        state.copy(readFailed = true, initialReadStartedAt = null)
                    else
                        state.copy(
                            refreshFailure = FeedbackReceipt(R.string.for_you_refresh_failed),
                        )
            }
            return
        }
        // Destination checks have their own retry budget and cannot invalidate this deck.
        val skip = skipUnverifiedSourceId
        skipUnverifiedSourceId = null
        val direction = mutable.value.direction
        val directionChatId =
            direction?.chat?.id?.takeUnless { responses.attempt(direction.cardId).submitted }
        if (directionChatId != null && directionChatId != skip) {
            checkSource(directionChatId)
        }
    }

    private fun ForYouState.refreshedDirection(responses: ForYouResponses): ForYouDirection? {
        val editor = direction ?: return null
        val updated = current as? ForYouCard.Suggestion ?: return null
        if (responses.attempt(editor.cardId).submitted) return editor
        val id = updated.content.customOption.threadId
        if (id == editor.card.content.customOption.threadId) {
            val chat = editor.chat
            return if (chat != null && chat.id in unavailableSources) {
                editor.copy(
                    card = updated,
                    chat = ChatThreadMetadata(chat.id, null),
                    verified = false,
                )
            } else {
                editor.copy(card = updated)
            }
        }
        if (id == null) return ForYouDirection(updated, null)
        val title =
            if (id in unavailableSources) null else sourceTitles[id] ?: responses.sourceTitle(id)
        return ForYouDirection(updated, ChatThreadMetadata(id, title), verified = false)
    }

    private fun pruneForDeck(cards: List<ForYouCard>): ForYouState {
        val state = mutable.value.withCards(cards)
        val ids = cards.mapTo(hashSetOf()) { it.id }
        read.retainAll { it in ids || it in reading }
        feedbackIds.keys.retainAll { it.first in ids }
        if (
            checkedSources.isEmpty() &&
                state.unavailableSources.isEmpty() &&
                state.sourceTitles.isEmpty()
        )
            return state
        val sources = buildSet {
            for (card in cards) if (card is ForYouCard.Suggestion) addAll(card.sources)
            state.direction?.chat?.id?.let(::add)
            addAll(sourceReads.keys)
        }
        checkedSources.retainAll(sources)
        return state.copy(
            unavailableSources = state.unavailableSources.intersect(sources),
            sourceTitles = state.sourceTitles.filterKeys { it in sources },
        )
    }

    // The completed screen owns this read. Leaving it cancels the request without delaying cards.
    internal suspend fun loadReflection() {
        requireCurrent()
        if (mutable.value.cards?.isEmpty() != true) return
        val text =
            try {
                service.reflection()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                requireCurrent()
                if (error.isAuthorizationLostFailure()) {
                    evictAuthorizationLost(error, currentCoroutineContext()[Job])
                    return
                }
                null
            }
        requireCurrent()
        mutable.update { state ->
            if (state.cards?.isEmpty() == true) state.copy(reflection = text) else state
        }
    }

    internal fun shown(id: String) {
        if (
            !foreground ||
                !visible ||
                !authorized() ||
                mutable.value.selectedId != id ||
                id in read ||
                id in reading
        )
            return
        val job =
            viewModelScope.launch(start = CoroutineStart.LAZY) {
                val owner = currentCoroutineContext()[Job]
                try {
                    val error =
                        retryBoundedRead({ foreground && visible && authorized() }) {
                            try {
                                service.markRead(id)
                                requireCurrent()
                                if (mutable.value.cards.orEmpty().any { it.id == id }) read += id
                                refreshSummary()
                                null
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                currentCoroutineContext().ensureActive()
                                error
                            }
                        }
                    currentCoroutineContext().ensureActive()
                    if (error is ApiFailure.Http && error.status == 404) load()
                    else if (error != null && error.isWorkspaceSessionFailure()) {
                        evictAuthorizationLost(error, owner)
                    }
                } finally {
                    if (reading[id] === owner) reading.remove(id)
                }
            }
        reading[id] = job
        job.start()
    }

    internal fun checkSource(id: String) {
        if (!canReadDeck() || id in sourceReads) return
        if (id in checkedSources && mutable.value.unverifiedChatId != id) return
        val job =
            viewModelScope.launch(start = CoroutineStart.LAZY) {
                val owner = currentCoroutineContext()[Job]
                try {
                    val result = source(id, ::canReadDeck)
                    if (result?.hidden == true && mutable.value.unverifiedChatId == id) {
                        announce(R.string.for_you_chat_failed, cardId = mutable.value.selectedId)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (error.isWorkspaceSessionFailure()) {
                        evictAuthorizationLost(error, owner)
                    } else if (mutable.value.unverifiedChatId == id) {
                        announce(R.string.for_you_chat_failed, cardId = mutable.value.selectedId)
                    }
                } finally {
                    if (sourceReads[id] === owner) sourceReads.remove(id)
                }
            }
        sourceReads[id] = job
        job.start()
    }

    internal fun showFeedback(cardId: String, show: Boolean) {
        val state = mutable.value
        if (state.selectedId != cardId || state.busy || state.direction != null) return
        mutable.update { it.copy(feedbackOpen = show, notice = null) }
    }

    internal fun closeDirection(cardId: String) {
        val state = mutable.value
        if (state.direction?.cardId != cardId || state.busy) return
        mutable.update { it.copy(direction = null, notice = null) }
    }

    internal fun dismissNotice(notice: FeedbackReceipt<ForYouNotice>) {
        mutable.update { if (it.notice === notice) it.copy(notice = null) else it }
    }

    internal fun dismissRefreshFailure(failure: FeedbackReceipt<Int>) {
        mutable.update { if (it.refreshFailure === failure) it.copy(refreshFailure = null) else it }
    }

    fun takeOpenChat(id: String) {
        mutable.update { if (it.openChat == id) it.copy(openChat = null) else it }
    }

    fun chatUnavailable() = announce(R.string.for_you_chat_failed)

    fun submitDirection(direction: ForYouDirection, submit: SubmitDirection) =
        act(direction.cardId, ForYouAction.SendDirection(direction, submit))

    internal fun act(cardId: String, action: ForYouAction) {
        val state = mutable.value
        val card = state.current?.takeIf { it.id == cardId } ?: return
        if (!authorized() || !visible || !foreground || state.busy) return
        // A card keeps its ID when the editor or the feedback panel replaces its actions.
        val cardActionsVisible = state.direction == null && !state.feedbackOpen
        val actionVisible =
            when (action) {
                is ForYouAction.SendDirection ->
                    action.direction.verified && state.direction == action.direction
                is ForYouAction.Respond -> state.feedbackOpen
                is ForYouAction.Source ->
                    cardActionsVisible && state.displayedSource(card) == action.id
                ForYouAction.EnableAutomation ->
                    cardActionsVisible &&
                        card is ForYouCard.Automation &&
                        !state.isEnableConfirmed(card)
                else -> cardActionsVisible
            }
        if (!actionVisible) return
        // Keep the interrupted refresh pending until this action settles.
        deckDirty = deckDirty || deck?.isActive == true
        deck?.cancel()
        deck = null
        skipUnverifiedSourceId = null
        mutable.value = state.copy(pendingAction = action, feedbackOpen = false, notice = null)
        val job =
            viewModelScope.launch(start = CoroutineStart.LAZY) {
                val owner = currentCoroutineContext()[Job]
                val responses = responsesReady.await()
                var sendingDirection = action is ForYouAction.SendDirection
                var deniedDirectionId: String? = null
                try {
                    val attempt =
                        if (action is ForYouAction.Source) ForYouAttempt()
                        else responses.open(card.id)
                    requireCurrent()
                    val option =
                        when (action) {
                            is ForYouAction.Choose -> action.option.id
                            is ForYouAction.SendDirection,
                            ForYouAction.OpenDirection -> "custom"
                            else -> null
                        }
                    if (attempt.optionId != null && attempt.optionId != option) {
                        announce(R.string.for_you_pending_action)
                        return@launch
                    }
                    if (
                        action is ForYouAction.Choose &&
                            attempt.optionId == null &&
                            action.option !in (card as ForYouCard.Suggestion).content.options
                    )
                        return@launch
                    when (action) {
                        is ForYouAction.Source -> {
                            openChat(requiredSource(action.id))
                        }
                        ForYouAction.OpenDirection -> {
                            val suggestion = card as ForYouCard.Suggestion
                            val id = suggestion.content.customOption.threadId
                            val chat =
                                if (!attempt.submitted) id?.let { directionSource(it) }
                                else
                                    attempt.pendingThreadId?.let { threadId ->
                                        ChatThreadMetadata(
                                            threadId,
                                            mutable.value.sourceTitles[threadId]
                                                ?: responses.sourceTitle(threadId),
                                        )
                                    }
                            mutable.update {
                                it.copy(direction = ForYouDirection(suggestion, chat))
                            }
                            if (attempt.submitted) {
                                sendingDirection = true
                                sendDirection(suggestion, attempt, responses.sendDirection)
                            }
                        }
                        is ForYouAction.SendDirection ->
                            sendDirection(
                                action.direction.card,
                                attempt,
                                action.submit,
                                action.direction.chat?.id,
                            )
                        is ForYouAction.Choose ->
                            choose(responses, card as ForYouCard.Suggestion, action.option, attempt)
                        is ForYouAction.Respond -> {
                            val suggestion = card as ForYouCard.Suggestion
                            val id =
                                feedbackIds.getOrPut(card.id to action.kind) { action.requestId }
                            settleIfGone {
                                service.feedback(
                                    card.id,
                                    ForYouFeedbackRequest(
                                        id,
                                        action.kind,
                                        snapshot = suggestion.snapshot,
                                    ),
                                )
                            }
                            remove(card)
                        }
                        ForYouAction.EnableAutomation ->
                            enableAutomation(card as ForYouCard.Automation)
                        ForYouAction.DismissEvent -> {
                            settleIfGone { service.dismissEvent(card.id) }
                            remove(card)
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (error.isWorkspaceSessionFailure()) {
                        evictAuthorizationLost(error, owner)
                        return@launch
                    }
                    if (authorized()) {
                        if (sendingDirection) {
                            if (!responses.attempt(card.id).submitted) {
                                val targetId =
                                    (action as? ForYouAction.SendDirection)?.direction?.chat?.id
                                if (
                                    targetId != null && mutable.value.unverifiedChatId == targetId
                                ) {
                                    deniedDirectionId = targetId
                                }
                                deckDirty = true
                                val message =
                                    if (deniedDirectionId != null) R.string.for_you_chat_failed
                                    else UiR.string.composer_first_send_rejected
                                announce(message, cardId = card.id)
                            }
                            return@launch
                        }
                        val creditAcknowledgement =
                            card is ForYouCard.CreditExpiry && action == ForYouAction.DismissEvent
                        val message =
                            when {
                                creditAcknowledgement ->
                                    R.string.for_you_credit_expiry_acknowledge_failed
                                action is ForYouAction.Source ||
                                    action is ForYouAction.OpenDirection ->
                                    R.string.for_you_chat_failed
                                else -> R.string.for_you_action_failed
                            }
                        announce(
                            message,
                            cardId = card.id,
                        )
                    }
                } finally {
                    if (actionJob === owner) {
                        actionJob = null
                        if (authorized()) {
                            mutable.update { it.copy(pendingAction = null) }
                            if (deckDirty) load(skipUnverifiedId = deniedDirectionId)
                        }
                    }
                }
            }
        actionJob = job
        job.start()
    }

    private suspend fun sendDirection(
        card: ForYouCard.Suggestion,
        attempt: ForYouAttempt,
        submit: SubmitDirection,
        targetThreadId: String? = null,
    ) {
        val chat = if (!attempt.submitted) targetThreadId?.let { directionSource(it) } else null
        requireCurrent()
        submit(card, chat?.id)
        remove(card, retainReceipt = true)
    }

    private suspend fun choose(
        responses: ForYouResponses,
        card: ForYouCard.Suggestion,
        option: ForYouOption,
        attempt: ForYouAttempt,
    ) {
        val threadId =
            when {
                attempt.draftThreadId != null -> attempt.draftThreadId
                attempt.submitted -> null
                else -> option.threadId
            }
        val openDestination =
            threadId != null &&
                (attempt.draftThreadId == null ||
                    source(threadId)?.let { it.hidden != true } == true)
        if (threadId == null) {
            responses.sendPreset(card.id, card.title, option)
        } else {
            if (openDestination) {
                if (attempt.draftThreadId == null) requiredSource(threadId)
                checkAvailableChat(threadId)
            }
            responses.prepend(card.id, option, threadId, syncDraft = openDestination)
        }
        settleIfGone { service.consume(card.id, ForYouConsumeRequest(option.id, card.snapshot)) }
        remove(card, R.string.for_you_chat_failed.takeIf { threadId != null && !openDestination })
        if (openDestination && visible) mutable.update { it.copy(openChat = threadId) }
    }

    private fun acknowledgeSettledDirections(
        responses: ForYouResponses,
        receipts: List<ForYouReceiptSnapshot>,
    ) {
        for (receipt in receipts) {
            val id = JsonObject(receipt).stringField("id") ?: continue
            val result = receipt["state"] as? JsonObject ?: continue
            val attempt = responses.attempt(id)
            val option = attempt.optionId ?: continue
            if (result.stringField("selectedOptionId") != option) continue
            val accepted = attempt.accepted || attempt.pendingEventId == null
            val eventId = attempt.pendingEventId
            val customReceipt =
                eventId != null &&
                    option == "custom" &&
                    (result["feedbacks"] as? JsonArray).orEmpty().any { feedback ->
                        (feedback as? JsonObject)?.let {
                            it.stringField("kind") == "custom_sent" &&
                                it.stringField("id") == eventId
                        } == true
                    }
            if (accepted || customReceipt) responses.finish(id)
        }
    }

    private suspend fun source(
        id: String,
        canRead: () -> Boolean = authorized,
    ): ChatThreadMetadata? {
        val responses = responsesReady.await()
        val job = currentCoroutineContext().job
        // An action replaces the background lookup before publishing fresh metadata.
        sourceReads.put(id, job)?.takeIf { it !== job }?.cancel()
        try {
            val result = readWithBoundedRetry(canRead) { service.source(id) }
            requireCurrent()
            val resolution =
                if (result?.hidden == true) {
                    checkedSources -= id
                    SourceResolution.Denied
                } else {
                    checkedSources += id
                    SourceResolution.Accepted(result)
                }
            mutable.update { it.reconcileSource(id, resolution, responses) }
            return result
        } catch (error: ApiFailure.Http) {
            requireCurrent()
            if (error.status == 403) {
                checkedSources -= id
                mutable.update { it.reconcileSource(id, SourceResolution.Denied, responses) }
            }
            throw error
        } finally {
            if (sourceReads[id] === job) sourceReads.remove(id)
        }
    }

    private fun ForYouState.reconcileSource(
        id: String,
        resolution: SourceResolution,
        responses: ForYouResponses,
    ): ForYouState {
        val nextDirection = direction?.let { editor ->
            when {
                editor.chat?.id != id || responses.attempt(editor.cardId).submitted -> editor
                resolution is SourceResolution.Accepted ->
                    editor.copy(chat = resolution.chat, verified = true)
                else -> editor.copy(chat = ChatThreadMetadata(id, null), verified = false)
            }
        }
        return when (resolution) {
            is SourceResolution.Accepted -> {
                val result = resolution.chat
                copy(
                    direction = nextDirection,
                    unavailableSources =
                        if (result == null) unavailableSources + id else unavailableSources - id,
                    sourceTitles =
                        result?.title?.takeIf(String::isNotBlank)?.let { title ->
                            sourceTitles + (id to title)
                        } ?: (sourceTitles - id),
                )
            }
            SourceResolution.Denied ->
                copy(
                    direction = nextDirection,
                    unavailableSources = unavailableSources + id,
                    sourceTitles = sourceTitles - id,
                )
        }
    }

    private suspend fun directionSource(id: String): ChatThreadMetadata? =
        source(id)?.also { if (it.hidden == true) throw ApiFailure.IncompatibleResponse() }

    private suspend fun requiredSource(id: String) =
        directionSource(id) ?: throw ApiFailure.IncompatibleResponse()

    private suspend fun checkAvailableChat(id: String) {
        val available = responsesReady.await().resolveVisibleChat(id)
        requireCurrent()
        check(available)
    }

    private suspend fun openChat(source: ChatThreadMetadata) {
        checkAvailableChat(source.id)
        if (visible) mutable.update { it.copy(openChat = source.id) }
    }

    private suspend fun enableAutomation(card: ForYouCard.Automation) {
        service.enableAutomation(card.content.automationId)
        requireCurrent()
        val message = R.string.for_you_automation_enabled
        try {
            settleIfGone { service.dismissEvent(card.id) }
        } catch (error: Exception) {
            if (error is CancellationException || error.isWorkspaceSessionFailure()) throw error
            requireCurrent()
            val state = mutable.value
            confirm(
                state.copy(confirmedEnableEventIds = state.confirmedEnableEventIds + card.id),
                card.id,
                message,
            )
            return
        }
        remove(card, message)
    }

    private suspend fun remove(
        card: ForYouCard,
        message: Int? = null,
        retainReceipt: Boolean = false,
    ) {
        requireCurrent()
        responsesReady.await().finish(card.id, retainReceipt)
        val next = pruneForDeck(mutable.value.cards.orEmpty().filterNot { it.id == card.id })
        val settled =
            if (next.isEnableConfirmed(card))
                next.copy(confirmedEnableEventIds = next.confirmedEnableEventIds - card.id)
            else next
        confirm(settled, card.id, message)
        refreshSummary()
        currentCoroutineContext().ensureActive()
        deckDirty = true
    }

    private fun confirm(next: ForYouState, cardId: String, message: Int?) {
        mutable.value =
            next.copy(
                confirmationRevision = next.confirmationRevision + 1,
                notice =
                    message
                        ?.takeIf { visible }
                        ?.let { FeedbackReceipt(ForYouNotice(it, cardId = cardId)) },
            )
    }

    private fun announce(message: Int, cardId: String? = null) {
        if (visible)
            mutable.update {
                it.copy(
                    notice =
                        FeedbackReceipt(
                            ForYouNotice(message, isFailure = true, cardId = cardId),
                        ),
                )
            }
    }

    private suspend fun settleIfGone(write: suspend () -> Unit) {
        try {
            write()
        } catch (error: ApiFailure.Http) {
            if (error.status !in setOf(404, 409)) throw error
        }
    }

    private fun evictAuthorizationLost(error: Exception, callerJob: Job?) {
        if (!authorized()) return
        summaryDirty = false
        deckDirty = false
        skipUnverifiedSourceId = null
        val retiringSummary = summary?.takeIf { it !== callerJob }
        summary = null
        val retiringDeck = deck?.takeIf { it !== callerJob }
        deck = null
        val retiringAction = actionJob?.takeIf { it !== callerJob }
        actionJob = null
        val retiringReads = reading.values.filter { it !== callerJob }
        reading.clear()
        val retiringSources = sourceReads.values.filter { it !== callerJob }
        sourceReads.clear()
        mutable.value =
            pruneForDeck(emptyList())
                .copy(
                    cards = null,
                    reflection = null,
                    readFailed = true,
                    unreadCount = 0,
                    pendingAction = null,
                    confirmedEnableEventIds = emptySet(),
                    notice = null,
                    refreshFailure = null,
                    openChat = null,
                    initialReadStartedAt = null,
                )
        retiringSummary?.cancel()
        retiringDeck?.cancel()
        retiringAction?.cancel()
        retiringReads.forEach(Job::cancel)
        retiringSources.forEach(Job::cancel)
        if (authorized() && error.isWorkspaceSessionFailure()) sessionFailure(error)
    }

    private suspend fun requireCurrent() {
        currentCoroutineContext().ensureActive()
        if (!authorized()) throw CancellationException("For you workspace retired")
    }
}

internal fun ForYouState.withCards(next: List<ForYouCard>): ForYouState {
    val ids = next.mapTo(hashSetOf()) { it.id }
    val position = position
    val previous = cards.orEmpty()
    val nextId =
        selectedId?.takeIf { it in ids }
            ?: previous.drop(position + 1).firstOrNull { it.id in ids }?.id
            ?: previous.take(position.coerceAtLeast(0)).lastOrNull { it.id in ids }?.id
            ?: next.getOrNull(position.coerceIn(0, (next.size - 1).coerceAtLeast(0)))?.id
    return copy(
        cards = next,
        reflection = reflection?.takeIf { next.isEmpty() },
        selectedId = nextId,
        readFailed = false,
        initialReadStartedAt = null,
        direction = direction?.takeIf { it.cardId == nextId },
        feedbackOpen = feedbackOpen && nextId != null && nextId == selectedId,
        notice =
            notice?.takeIf {
                !it.value.isFailure || it.value.cardId == null || it.value.cardId == nextId
            },
    )
}
