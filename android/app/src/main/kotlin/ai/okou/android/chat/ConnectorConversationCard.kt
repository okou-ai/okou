package ai.okou.android.chat

import ai.okou.android.OkouActionButton
import ai.okou.android.R
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.readWithBoundedRetry
import ai.okou.android.chat.ConnectorCardPhase as Phase
import ai.okou.android.chat.ConnectorConversationAction.Authorization
import ai.okou.android.chat.ConnectorConversationAction.Policy
import ai.okou.android.core.ui.R as UiR
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive

internal enum class ConnectorCardPhase {
    Initial,
    Reading,
    Ready,
    Applying,
    Applied,
    ReadFailed,
    ApplyFailed,
    Unavailable,
}

internal interface ConnectorCardEntry {
    val request: ConnectorConversationRequest
    val phase: Phase
    val followup: FollowupState
}

internal fun ApiFailure.isConnectorUnavailable(): Boolean =
    this is ApiFailure.Http && status in setOf(403, 404)

internal class ConnectorCardBook<E : ConnectorCardEntry>(
    composer: ChatComposerService,
    private val onAccepted: (String) -> Unit,
    private val onSessionFailure: (ApiFailure) -> Unit,
    private val scope: CoroutineScope,
    private val history: StateFlow<ConversationUiState>?,
    private val claims: ConnectorCardClaims,
    private val withOutcome: (E, Phase, FollowupState) -> E,
    private val onPrepare: (String, ConnectorConversationRequest) -> Unit,
    private val onPrune: (String) -> Unit,
    private val normalize: (E) -> E = { it },
    private val canReconcile: (E) -> Boolean = {
        it.request.prompt != null && it.phase != Phase.Unavailable
    },
) {
    private val continuation = ChatActionContinuation(composer, history)
    val cards = ConversationCardTracker<String>(scope)
    private val preReadPhase = mutableMapOf<String, Phase>()
    private val mutable = MutableStateFlow<Map<String, E>>(emptyMap())
    val entries = mutable.asStateFlow()

    fun currentEntry(id: String): E? = entries.value[id]?.let { reconcile(id, it) }

    fun observeEntry(id: String): Flow<E?> =
        mutable.observeEntry(id, null, history) { entry, ui ->
            entry?.let { reconcile(id, it, ui) }
        }

    fun reconcile(id: String, entry: E, ui: ConversationUiState? = history?.value): E {
        val prepared = normalize(entry)
        if (!canReconcile(prepared)) return prepared
        val next =
            prepared.followup.reconcile(continuation.recorded(prepared.request.threadId, id, ui))
        return if (next == prepared.followup) prepared
        else withOutcome(prepared, Phase.Applied, next)
    }

    fun put(id: String, entry: E): E {
        val settled = reconcile(id, entry)
        mutable.update { if (it[id] == settled) it else it + (id to settled) }
        cards.markActive(id)
        return settled
    }

    fun claim(id: String, request: ConnectorConversationRequest): Boolean =
        claims.claim(id, request)

    fun launchRead(id: String, entry: E, load: suspend (E) -> E) {
        cards.launchExclusive(
            key = id,
            onStarted = {
                preReadPhase[id] = entry.phase
                put(id, withOutcome(entry, Phase.Reading, entry.followup))
            },
            onFinally = {
                restoreInterruptedRead(id)
                drainRefresh(id, entry.request)
            },
        ) {
            try {
                val loaded =
                    readWithBoundedRetry({ scope.isActive && cards.isVisible(id) }) {
                        load(entry)
                    }
                ensureActive()
                preReadPhase.remove(id)
                val current = entries.value[id] ?: return@launchExclusive
                if (current.phase == Phase.Reading && current.followup == FollowupState.Idle) {
                    if (!publishRecorded(id, loaded)) put(id, loaded)
                }
            } catch (error: ApiFailure) {
                ensureActive()
                preReadPhase.remove(id)
                val current = entries.value[id]
                if (current?.phase != Phase.Reading || current.followup != FollowupState.Idle) {
                    return@launchExclusive
                }
                if (!publishRecorded(id, current)) {
                    val phase =
                        if (error.isConnectorUnavailable()) Phase.Unavailable else Phase.ReadFailed
                    put(id, withOutcome(current, phase, current.followup))
                }
                report(error)
            }
        }
    }

    fun cancelRead(id: String) {
        if (entries.value[id]?.phase != Phase.Reading) return
        cards.cancel(id)
        restoreInterruptedRead(id)
    }

    private fun restoreInterruptedRead(id: String) {
        val previous = preReadPhase.remove(id) ?: return
        mutable.update { current ->
            val entry = current[id] ?: return@update current
            if (entry.phase != Phase.Reading) current
            else current + (id to withOutcome(entry, previous, entry.followup))
        }
    }

    fun drainRefresh(id: String, request: ConnectorConversationRequest) {
        if (cards.takePending(id) && cards.isVisible(id)) onPrepare(id, request)
        onPrune(id)
    }

    fun refreshVisible(matches: (String, E) -> Boolean) {
        for (id in cards.visibleKeys) {
            val entry = entries.value[id] ?: continue
            if (matches(id, entry)) onPrepare(id, entry.request)
        }
    }

    fun publishRecorded(id: String, entry: E): Boolean {
        if (entry.request.prompt == null) return false
        val recorded = continuation.recorded(entry.request.threadId, id) ?: return false
        put(id, withOutcome(entry, Phase.Applied, entry.followup.reconcile(recorded)))
        return true
    }

    suspend fun sendFollowup(id: String, entry: E, prompt: String) {
        try {
            val delivery = continuation.send(entry.request.threadId, id, prompt)
            val published = put(id, withOutcome(entry, Phase.Applied, delivery.toFollowupState()))
            if (published.followup == FollowupState.Sent) onAccepted(entry.request.threadId)
        } catch (error: ApiFailure) {
            put(id, withOutcome(entry, Phase.Applied, FollowupState.Failed))
            report(error)
        }
    }

    fun launchFollowup(id: String, entry: E, prompt: String) {
        cards.launchExclusive(
            key = id,
            onStarted = { put(id, withOutcome(entry, Phase.Applied, FollowupState.Sending)) },
            onFinally = { drainRefresh(id, entry.request) },
        ) {
            sendFollowup(id, entry, prompt)
        }
    }

    fun launchExclusive(
        id: String,
        request: ConnectorConversationRequest,
        onStarted: () -> Unit,
        work: suspend CoroutineScope.() -> Unit,
    ): Boolean =
        cards.launchExclusive(
            key = id,
            onStarted = onStarted,
            onFinally = { drainRefresh(id, request) },
            work = work,
        )

    fun isBusyOffscreen(id: String, entry: E): Boolean =
        cards.isVisible(id) ||
            cards.hasJob(id) ||
            entry.phase == Phase.Reading ||
            cards.hasPending(id) ||
            entry.followup == FollowupState.Sending

    fun evict(id: String, retain: Boolean) {
        val evicted = cards.keyToEvict(id, retain) ?: return
        var removed: E? = null
        mutable.update { current ->
            removed = current[evicted]
            current - evicted
        }
        removed?.let { claims.release(evicted, it.request) }
    }

    fun report(error: ApiFailure) {
        if (error.isWorkspaceSessionFailure()) onSessionFailure(error)
    }
}

@Composable
internal fun ConnectorConversationCard(
    block: ConversationActionBlock.Connector,
    messageKey: String,
    modifier: Modifier,
) {
    val request = block.request
    val cards = LocalConversationActionCards.current
    val id = remember(block, messageKey) { connectorConversationId(block, messageKey) }
    when (val action = request.action) {
        is Authorization ->
            ConnectorAuthorizationCard(
                id,
                request,
                action,
                cards?.connectors?.authorization,
                modifier,
            )
        is Policy ->
            ConnectorPolicyApprovalCard(
                id,
                request,
                action,
                cards,
                modifier,
            )
    }
}

@Composable
internal fun ConnectorCardFooter(
    id: String,
    phase: Phase,
    followup: FollowupState,
    hasDetails: Boolean,
    @StringRes applied: Int,
    @StringRes button: Int?,
    enabled: Boolean = true,
    focusRequester: FocusRequester? = null,
    appliesInline: Boolean = false,
    onClick: () -> Unit,
) {
    val retryFollowup = phase == Phase.Applied && followup == FollowupState.Failed
    val sendingFollowup = followup == FollowupState.Sending
    val actionLabel =
        if (retryFollowup || sendingFollowup) UiR.string.conversation_action_continue else button
    val showButton =
        actionLabel != null &&
            (retryFollowup ||
                sendingFollowup ||
                followup == FollowupState.Idle &&
                    (phase == Phase.Ready ||
                        phase == Phase.Applying ||
                        phase == Phase.ApplyFailed ||
                        (phase == Phase.Reading || phase == Phase.ReadFailed) && hasDetails))
    val applyingInline = phase == Phase.Applying && appliesInline
    val applyingWithButton = applyingInline && showButton
    val status =
        followupStatusCopy(
            followup,
            failedRes = UiR.string.chat_connector_followup_failed,
        )
            ?: when (phase) {
                Phase.Reading ->
                    if (hasDetails) ActionStatusNote(UiR.string.conversation_action_checking)
                    else null
                Phase.ReadFailed -> ActionStatusNote(UiR.string.conversation_action_check_failed)
                Phase.ApplyFailed ->
                    ActionStatusNote(R.string.chat_connector_apply_failed, error = true)
                Phase.Applied -> ActionStatusNote(applied)
                Phase.Applying ->
                    if (applyingWithButton) null
                    else ActionStatusNote(R.string.chat_connector_saving)
                else -> null
            }
    status?.let { ConversationActionNote(it) }
    if (
        followup == FollowupState.Idle &&
            (phase == Phase.Initial || phase == Phase.Reading && !hasDetails)
    ) {
        ConversationActionSkeleton(id, "connector-conversation-skeleton")
    }

    if (showButton) {
        val idleLabel = stringResource(actionLabel)
        val savingLabel = stringResource(R.string.chat_connector_saving)
        val continueLabel = stringResource(UiR.string.conversation_action_continue)
        val sendingLabel = stringResource(UiR.string.composer_sending)
        val displayedLabel =
            when {
                sendingFollowup -> sendingLabel
                applyingInline -> savingLabel
                else -> idleLabel
            }
        val layoutLabels =
            when {
                actionLabel == UiR.string.conversation_action_continue ->
                    listOf(continueLabel, sendingLabel)
                appliesInline -> listOf(idleLabel, savingLabel, continueLabel, sendingLabel)
                else -> emptyList()
            }
        ConversationActionButtons {
            OkouActionButton(
                label = displayedLabel,
                onClick = onClick,
                modifier = focusRequester?.let { Modifier.focusRequester(it) } ?: Modifier,
                enabled =
                    retryFollowup ||
                        (phase != Phase.Reading &&
                            phase != Phase.ReadFailed &&
                            phase != Phase.Applying &&
                            !sendingFollowup &&
                            enabled),
                layoutLabels = layoutLabels,
                retainDisabledFocus = applyingInline || sendingFollowup,
            )
        }
    }
}
