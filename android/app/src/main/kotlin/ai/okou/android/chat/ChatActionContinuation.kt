package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.CanonicalInteger1
import ai.okou.android.api.generated.SendRequestVariant1
import ai.okou.android.api.generated.SendRequestVariant1UserMessage
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant1
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant1Type
import ai.okou.android.auth.FeatureSwitchSnapshot
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

internal fun <K, E> StateFlow<Map<K, E>>.observeEntry(
    key: K,
    default: E,
    history: StateFlow<ConversationUiState>? = null,
    reconcile: (E, ConversationUiState?) -> E = { entry, _ -> entry },
): Flow<E> {
    val base = map { it[key] ?: default }.distinctUntilChanged()
    return history?.let { combine(base, it, reconcile).distinctUntilChanged() } ?: base
}

internal fun ConversationUiState.recordedInput(
    threadId: String,
    actionId: String,
): FollowupDelivery? {
    if (!thread?.id.equals(threadId, ignoreCase = true)) return null
    val receipts = transcript?.inputReceipts ?: return null
    return receipts[actionId] ?: receipts[actionId.lowercase(Locale.ROOT)]
}

internal class ChatActionContinuation(
    private val composer: ChatComposerService,
    private val history: StateFlow<ConversationUiState>? = null,
) : ConversationDocumentContinuation {
    override fun recorded(threadId: String, actionId: String): FollowupDelivery? =
        recorded(threadId, actionId, history?.value)

    fun recorded(
        threadId: String,
        actionId: String,
        state: ConversationUiState?,
    ): FollowupDelivery? = state?.recordedInput(threadId, actionId)

    override fun observeRecorded(threadId: String, actionId: String): Flow<FollowupDelivery?>? =
        history?.map { recorded(threadId, actionId, it) }?.distinctUntilChanged()

    override suspend fun send(
        threadId: String,
        actionId: String,
        prompt: String,
        sortEventId: String,
    ): FollowupDelivery =
        sendDocument(
            threadId = threadId,
            actionId = actionId,
            prompt = prompt,
            userMessage =
                SendRequestVariant1UserMessage(
                    CanonicalInteger1,
                    listOf(
                        SendRequestVariant1UserMessagePartsItemVariant1(
                            SendRequestVariant1UserMessagePartsItemVariant1Type.TEXT,
                            prompt,
                        ),
                    ),
                ),
            sortEventId = sortEventId,
        )

    override suspend fun sendDocument(
        threadId: String,
        actionId: String,
        prompt: String,
        userMessage: SendRequestVariant1UserMessage,
        sortEventId: String,
    ): FollowupDelivery {
        recorded(threadId, actionId)?.let {
            return it
        }
        val receipt =
            composer.sendInput(
                SendRequestVariant1(
                    threadId = threadId,
                    prompt = prompt,
                    clientEventId = actionId,
                    chatThreadSortEventId = sortEventId,
                    hasTextContent = true,
                    userMessage = userMessage,
                ),
            )
        if (receipt.threadId != threadId) throw ApiFailure.IncompatibleResponse()
        return recorded(threadId, actionId) ?: FollowupDelivery.Sent
    }

    override suspend fun observeInput(
        threadId: String,
        eventId: String,
    ): ConversationInputObservation {
        val observed = composer.observeInput(threadId, eventId)
        return ConversationInputObservation(
            threadId = observed.threadId,
            eventId = observed.eventId,
            disposition = observed.disposition,
        )
    }
}

internal fun OptionsActionModel(
    composer: ChatComposerService,
    history: StateFlow<ConversationUiState>,
    onAccepted: (String) -> Unit,
    onSessionFailure: (ApiFailure) -> Unit,
    scope: CoroutineScope,
): OptionsActionModel =
    OptionsActionModel(
        continuation = ChatActionContinuation(composer, history),
        history = history,
        onAccepted = onAccepted,
        onSessionFailure = onSessionFailure,
        scope = scope,
    )

internal fun ElicitationActionModel(
    composer: ChatComposerService,
    history: StateFlow<ConversationUiState>,
    onAccepted: (String) -> Unit,
    onSessionFailure: (ApiFailure) -> Unit,
    scope: CoroutineScope,
    memberConfirmations: ElicitationConfirmationClient? = null,
    featureSwitches: StateFlow<FeatureSwitchSnapshot> = MutableStateFlow(FeatureSwitchSnapshot()),
): ElicitationActionModel =
    ElicitationActionModel(
        continuation = ChatActionContinuation(composer, history),
        history = history,
        onAccepted = onAccepted,
        onSessionFailure = onSessionFailure,
        scope = scope,
        memberConfirmations = memberConfirmations,
        featureSwitches = featureSwitches,
    )

internal fun TextDisposition.toFollowupState(): FollowupState =
    when (this) {
        TextDisposition.Rejected -> FollowupState.Rejected
        TextDisposition.Revoked -> FollowupState.Revoked
        TextDisposition.Accepted,
        TextDisposition.Queued,
        TextDisposition.Consumed,
        TextDisposition.Completed,
        TextDisposition.Failed,
        TextDisposition.Cancelled -> FollowupState.Sent
    }
