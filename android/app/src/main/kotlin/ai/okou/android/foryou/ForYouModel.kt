package ai.okou.android.foryou

import ai.okou.android.FeedbackReceipt
import ai.okou.android.R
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
import ai.okou.android.chat.AttachmentSkip
import ai.okou.android.chat.ChatComposerModel
import ai.okou.android.chat.ChatListModel
import ai.okou.android.chat.ComposerEntry
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.composerMessageParts
import ai.okou.android.chat.messageParts
import ai.okou.android.chat.stringField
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

internal data class ForYouDirection(val cardId: String, val chat: ChatThreadMetadata?)

internal data class ForYouNotice(
    val message: Int,
    val inPanel: Boolean = false,
    val isFailure: Boolean = false,
    val cardId: String? = null,
)

internal data class ForYouState(
    val unreadCount: Long = 0,
    val cards: List<ForYouCard>? = null,
    val selectedId: String? = null,
    val readFailed: Boolean = false,
    val initialReadStartedAt: TimeMark? = null,
    val busy: Boolean = false,
    val direction: ForYouDirection? = null,
    val feedbackOpen: Boolean = false,
    val unavailableSources: Set<String> = emptySet(),
    val sourceTitles: Map<String, String> = emptyMap(),
    val notice: FeedbackReceipt<ForYouNotice>? = null,
    val refreshFailure: FeedbackReceipt<Int>? = null,
    val openChat: String? = null,
) {
    val current: ForYouCard?
        get() = cards?.firstOrNull { it.id == selectedId }

    val position: Int
        get() = cards?.indexOfFirst { it.id == selectedId } ?: -1

    val pagingLocked: Boolean
        get() = busy || feedbackOpen || direction != null
}

internal sealed interface ForYouAction {
    data class Source(val id: String) : ForYouAction

    data object OpenDirection : ForYouAction

    data class SendDirection(val skip: AttachmentSkip?) : ForYouAction

    data class Choose(val option: ForYouOption) : ForYouAction

    data class Respond(
        val kind: ForYouFeedbackRequestKind,
        val inPanel: Boolean,
        val requestId: String = UUID.randomUUID().toString(),
    ) : ForYouAction

    data object EnableAutomation : ForYouAction

    data object DismissEvent : ForYouAction
}

class ForYouModel
internal constructor(
    private val service: ForYouService,
    private val chats: ChatListModel,
    private val composerReady: Deferred<ChatComposerModel>,
    private val authorized: () -> Boolean,
    private val sessionFailure: (Exception) -> Unit,
    realtimeInvalidations: Flow<Unit> = emptyFlow(),
) : ViewModel() {
    private val mutable = MutableStateFlow(ForYouState())
    internal val state = mutable.asStateFlow()
    private var foreground = false
    private var visible = false
    private var summary: Job? = null
    private var summaryDirty = false
    private var deck: Job? = null
    private var deckDirty = false
    private var actionJob: Job? = null
    private val read = mutableSetOf<String>()
    private val reading = mutableMapOf<String, Job>()
    private val checkedSources = mutableSetOf<String>()
    private val sourceReads = mutableMapOf<String, Job>()
    private val feedbackIds = mutableMapOf<Pair<String, ForYouFeedbackRequestKind>, String>()

    init {
        viewModelScope.launch { realtimeInvalidations.collect { refresh() } }
    }

    internal fun foreground(value: Boolean) {
        if (foreground == value) return
        foreground = value
        if (value) refresh()
        else {
            summaryDirty = false
            deckDirty = false
            summary?.cancel()
            summary = null
            deck?.cancel()
            deck = null
        }
    }

    internal fun visible(value: Boolean, savedCardId: String? = null) {
        if (visible == value) return
        visible = value
        if (value) {
            checkedSources.clear()
            if (mutable.value.cards == null && mutable.value.selectedId == null)
                mutable.update { it.copy(selectedId = savedCardId) }
            load()
        } else {
            mutable.update {
                it.copy(feedbackOpen = false, notice = null, refreshFailure = null, openChat = null)
            }
        }
    }

    internal fun refresh() {
        refreshSummary()
        if (visible) load()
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
                            composerReady.await()
                            val unread =
                                readWithBoundedRetry({ foreground && authorized() }) {
                                    summaryDirty = false
                                    service.unreadCount()
                                }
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

    internal fun load() {
        if (!canReadDeck()) return
        if (deck?.isActive == true || mutable.value.busy) {
            deckDirty = true
            return
        }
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
                    if (deck === owner) deck = null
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
        // Cached inboxes can open this screen before the verified composer is available.
        val composer = composerReady.await()
        val error =
            retryBoundedRead(::canReadDeck) {
                deckDirty = false
                try {
                    val page = service.cards()
                    val snapshots = page.items.toMutableList()
                    for (reminder in page.creditExpiryReminders.orEmpty()) {
                        if (reminder.position !in 0L..snapshots.size.toLong())
                            throw ApiFailure.IncompatibleResponse()
                        snapshots.add(reminder.position.toInt(), reminder.item)
                    }
                    requireCurrent()
                    // A lagging feed read can still offer an input we already confirmed.
                    val entries = composer.uiState.value.journal?.entries.orEmpty()
                    val cards = snapshots.mapNotNull { snapshot ->
                        val card = snapshot.toForYouCard() ?: return@mapNotNull null
                        val attempt = entries[ComposerTarget(suggestionId = card.id).key]
                        card.takeUnless {
                            attempt?.suggestionOption == "custom" && attempt.receipt != null
                        }
                    }
                    acknowledgeSettledDirections(composer, page.receipts.orEmpty())
                    mutable.value = pruneForDeck(cards).copy(refreshFailure = null)
                    null
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    error
                }
            }
        currentCoroutineContext().ensureActive()
        if (error != null) {
            if (error.isAuthorizationLostFailure()) {
                evictAuthorizationLost(error, currentCoroutineContext()[Job])
            } else if (canReadDeck() && !deckDirty) {
                val state = mutable.value
                mutable.value =
                    if (state.cards == null)
                        state.copy(readFailed = true, initialReadStartedAt = null)
                    else
                        state.copy(
                            refreshFailure = FeedbackReceipt(R.string.for_you_read_failed),
                        )
            }
        }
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

    internal fun browse(cardId: String, offset: Int) {
        val state = mutable.value
        val destination = state.cards?.getOrNull(state.position + offset) ?: return
        selectPage(cardId, destination.id)
    }

    internal fun selectPage(fromId: String, toId: String) {
        mutable.update { state ->
            if (
                state.selectedId != fromId ||
                    state.pagingLocked ||
                    fromId == toId ||
                    state.cards.orEmpty().none { it.id == toId }
            )
                state
            else state.copy(selectedId = toId, notice = null)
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
        if (!visible || !foreground || !authorized() || id in checkedSources || id in sourceReads)
            return
        val job =
            viewModelScope.launch(start = CoroutineStart.LAZY) {
                val owner = currentCoroutineContext()[Job]
                try {
                    source(id, ::canReadDeck)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (error.isWorkspaceSessionFailure()) {
                        evictAuthorizationLost(error, owner)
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
        if (state.selectedId != cardId || state.busy) return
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

    internal fun takeOpenChat(id: String) {
        mutable.update { if (it.openChat == id) it.copy(openChat = null) else it }
    }

    internal fun chatUnavailable() = announce(R.string.for_you_chat_failed)

    internal fun act(cardId: String, action: ForYouAction) {
        val state = mutable.value
        val card = state.current?.takeIf { it.id == cardId } ?: return
        if (!authorized() || !visible || !foreground || state.busy) return
        if (action is ForYouAction.SendDirection && state.direction?.cardId != cardId) return
        // Keep the interrupted refresh pending until this action settles.
        deckDirty = deckDirty || deck?.isActive == true
        deck?.cancel()
        deck = null
        mutable.value = state.copy(busy = true, notice = null)
        val job =
            viewModelScope.launch(start = CoroutineStart.LAZY) {
                val owner = currentCoroutineContext()[Job]
                val composer = composerReady.await()
                var sendingDirection = action is ForYouAction.SendDirection
                try {
                    val attempt =
                        if (action is ForYouAction.Source) ComposerEntry()
                        else composer.suggestionAttempt(card.id)
                    requireCurrent()
                    val option =
                        when (action) {
                            is ForYouAction.Choose -> action.option.id
                            is ForYouAction.SendDirection,
                            ForYouAction.OpenDirection -> "custom"
                            else -> null
                        }
                    if (attempt.suggestionOption != null && attempt.suggestionOption != option) {
                        announce(R.string.for_you_pending_action, inPanel = state.feedbackOpen)
                        return@launch
                    }
                    if (
                        action is ForYouAction.Choose &&
                            attempt.suggestionOption == null &&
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
                            val pending = attempt.pending
                            val chat =
                                when {
                                    pending == null -> id?.let { source(it) }
                                    pending.create != null -> null
                                    else ->
                                        ChatThreadMetadata(
                                            pending.threadId,
                                            state.sourceTitles[pending.threadId]
                                                ?: chats.uiState.value.threads
                                                    .firstOrNull { it.id == pending.threadId }
                                                    ?.title,
                                        )
                                }
                            mutable.update { it.copy(direction = ForYouDirection(card.id, chat)) }
                            if (pending != null || attempt.receipt != null) {
                                sendingDirection = true
                                sendDirection(composer, suggestion, attempt, skip = null)
                            }
                        }
                        is ForYouAction.SendDirection ->
                            sendDirection(
                                composer,
                                card as ForYouCard.Suggestion,
                                attempt,
                                action.skip,
                            )
                        is ForYouAction.Choose ->
                            choose(composer, card as ForYouCard.Suggestion, action.option, attempt)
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
                        ForYouAction.EnableAutomation,
                        ForYouAction.DismissEvent -> {
                            if (action == ForYouAction.EnableAutomation) {
                                service.enableAutomation(
                                    (card as ForYouCard.Automation).content.automationId,
                                )
                            }
                            settleIfGone { service.dismissEvent(card.id) }
                            remove(
                                card,
                                R.string.for_you_automation_enabled.takeIf {
                                    action == ForYouAction.EnableAutomation
                                },
                            )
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
                            val target = ComposerTarget(suggestionId = card.id)
                            val attempt = composer.uiState.value.entry(target)
                            if (attempt.pending == null && attempt.receipt == null) {
                                deckDirty = true
                                announce(R.string.composer_first_send_rejected, cardId = card.id)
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
                            inPanel = action is ForYouAction.Respond && action.inPanel,
                            cardId = card.id,
                        )
                    }
                } finally {
                    if (actionJob === owner) {
                        actionJob = null
                        if (authorized()) {
                            mutable.update { it.copy(busy = false) }
                            if (deckDirty) load()
                        }
                    }
                }
            }
        actionJob = job
        job.start()
    }

    private suspend fun sendDirection(
        composer: ChatComposerModel,
        card: ForYouCard.Suggestion,
        attempt: ComposerEntry,
        skip: AttachmentSkip?,
    ) {
        val target = ComposerTarget(suggestionId = card.id)
        val newSubmission = attempt.pending == null && attempt.receipt == null
        val chat =
            if (newSubmission) card.content.customOption.threadId?.let { source(it) } else null
        requireCurrent()
        if (newSubmission) mutable.update { it.copy(direction = ForYouDirection(card.id, chat)) }
        check(
            composer.sendSuggestion(target, chat?.id, card.content.title, "custom", skip) { draft ->
                card.customMessage(
                    composerMessageParts(draft.entry(target).text, draft.mentions(target)),
                    draft.attachments(target).mapNotNull {
                        it.reference
                    },
                )
            } != null,
        )
        remove(card, retainReceipt = true)
    }

    private suspend fun choose(
        composer: ChatComposerModel,
        card: ForYouCard.Suggestion,
        option: ForYouOption,
        attempt: ComposerEntry,
    ) {
        val target = ComposerTarget(suggestionId = card.id)
        val threadId =
            when {
                attempt.suggestionDraftThreadId != null -> attempt.suggestionDraftThreadId
                attempt.pending != null || attempt.receipt != null -> null
                else -> option.threadId
            }
        val openDestination =
            threadId != null &&
                (attempt.suggestionDraftThreadId == null ||
                    source(threadId)?.let { it.hidden != true } == true)
        if (threadId == null) {
            check(
                composer.sendSuggestion(target, null, card.content.title, option.id) {
                    option.draft.messageParts()?.takeIf { it.isNotEmpty() }
                        ?: throw ApiFailure.IncompatibleResponse()
                } != null,
            )
        } else {
            if (openDestination) {
                if (attempt.suggestionDraftThreadId == null) requiredSource(threadId)
                checkAvailableChat(threadId)
            }
            composer.prependSuggestion(
                card.id,
                option.id,
                threadId,
                option.draft,
                syncDraft = openDestination,
            )
        }
        settleIfGone { service.consume(card.id, ForYouConsumeRequest(option.id, card.snapshot)) }
        remove(card, R.string.for_you_chat_failed.takeIf { threadId != null && !openDestination })
        if (openDestination && visible) mutable.update { it.copy(openChat = threadId) }
    }

    private fun acknowledgeSettledDirections(
        composer: ChatComposerModel,
        receipts: List<ForYouReceiptSnapshot>,
    ) {
        val state = composer.uiState.value
        for (receipt in receipts) {
            val id = JsonObject(receipt).stringField("id") ?: continue
            val result = receipt["state"] as? JsonObject ?: continue
            val target = ComposerTarget(suggestionId = id)
            val attempt = state.entry(target)
            val option = attempt.suggestionOption ?: continue
            if (result.stringField("selectedOptionId") != option) continue
            val accepted = attempt.receipt != null || attempt.pending == null
            val eventId = attempt.pending?.eventId
            val customReceipt =
                eventId != null &&
                    option == "custom" &&
                    (result["feedbacks"] as? JsonArray).orEmpty().any { feedback ->
                        (feedback as? JsonObject)?.let {
                            it.stringField("kind") == "custom_sent" &&
                                it.stringField("id") == eventId
                        } == true
                    }
            if (accepted || customReceipt) composer.finishSuggestion(target)
        }
    }

    private suspend fun source(
        id: String,
        canRead: () -> Boolean = authorized,
    ): ChatThreadMetadata? {
        val job = currentCoroutineContext().job
        // An action replaces the background lookup before publishing fresh metadata.
        sourceReads.put(id, job)?.takeIf { it !== job }?.cancel()
        try {
            val result = readWithBoundedRetry(canRead) { service.source(id) }
            requireCurrent()
            checkedSources += id
            mutable.update {
                it.copy(
                    unavailableSources =
                        if (result == null || result.hidden == true) it.unavailableSources + id
                        else it.unavailableSources - id,
                    sourceTitles =
                        result?.title?.takeIf(String::isNotBlank)?.let { title ->
                            it.sourceTitles + (id to title)
                        } ?: (it.sourceTitles - id),
                )
            }
            return result
        } catch (error: ApiFailure.Http) {
            requireCurrent()
            if (error.status == 403)
                mutable.update { it.copy(unavailableSources = it.unavailableSources + id) }
            throw error
        } finally {
            if (sourceReads[id] === job) sourceReads.remove(id)
        }
    }

    private suspend fun requiredSource(id: String) =
        source(id)?.takeUnless { it.hidden == true } ?: throw ApiFailure.IncompatibleResponse()

    private suspend fun checkAvailableChat(id: String) {
        chats.resolveSearchChats(setOf(id))
        requireCurrent()
        check(chats.uiState.value.threads.any { it.id == id && it.hidden != true })
    }

    private suspend fun openChat(source: ChatThreadMetadata) {
        checkAvailableChat(source.id)
        if (visible) mutable.update { it.copy(openChat = source.id) }
    }

    private suspend fun remove(
        card: ForYouCard,
        message: Int? = null,
        retainReceipt: Boolean = false,
    ) {
        requireCurrent()
        composerReady
            .await()
            .finishSuggestion(ComposerTarget(suggestionId = card.id), retainReceipt)
        mutable.value =
            pruneForDeck(mutable.value.cards.orEmpty().filterNot { it.id == card.id })
                .copy(
                    notice = message?.takeIf { visible }?.let { FeedbackReceipt(ForYouNotice(it)) },
                )
        refreshSummary()
        currentCoroutineContext().ensureActive()
        deckDirty = true
    }

    private fun announce(
        message: Int,
        inPanel: Boolean = false,
        cardId: String? = null,
    ) {
        if (visible)
            mutable.update {
                it.copy(
                    notice =
                        FeedbackReceipt(
                            ForYouNotice(
                                message,
                                inPanel = inPanel,
                                isFailure = true,
                                cardId = cardId,
                            ),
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
                    readFailed = true,
                    unreadCount = 0,
                    busy = false,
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
        selectedId = nextId,
        readFailed = false,
        initialReadStartedAt = null,
        direction = direction?.takeIf { it.cardId == nextId },
        feedbackOpen = feedbackOpen && nextId != null && nextId == selectedId,
        notice = notice?.takeIf { it.value.cardId == null || it.value.cardId == nextId },
    )
}
