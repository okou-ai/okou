package ai.okou.android.chat

import ai.okou.android.R
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.readWithBoundedRetry
import ai.okou.android.chat.ConnectorCardPhase as Phase
import ai.okou.android.chat.ConnectorConversationAction.Authorization
import ai.okou.android.chat.ConnectorConversationAction.Policy
import androidx.annotation.StringRes
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal enum class ConnectorCardPhase {
    Initial,
    Reading,
    Ready,
    CheckingPolicy,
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
    private val normalize: (E) -> E = { it },
    private val canReconcile: (E) -> Boolean = {
        it.request.prompt != null && it.phase != Phase.Unavailable
    },
) {
    val continuation = ChatActionContinuation(composer, history)
    val cards = ConversationCardTracker<String>(scope)
    private val mutable = MutableStateFlow<Map<String, E>>(emptyMap())
    val entries = mutable.asStateFlow()
    private val activeReads = mutableSetOf<String>()

    fun rawEntry(id: String): E? = entries.value[id]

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

    fun startRead(id: String, entry: E) {
        activeReads.add(id)
        put(id, withOutcome(entry, Phase.Reading, entry.followup))
    }

    fun finishRead(
        id: String,
        request: ConnectorConversationRequest,
        prepare: (String, ConnectorConversationRequest) -> Unit,
        prune: (String) -> Unit,
    ) {
        activeReads.remove(id)
        drainRefresh(id, request, prepare, prune)
    }

    fun launchRead(
        id: String,
        entry: E,
        load: suspend (E) -> E,
        prepare: (String, ConnectorConversationRequest) -> Unit,
        prune: (String) -> Unit,
    ) {
        startRead(id, entry)
        scope.launch {
            try {
                val loaded =
                    readWithBoundedRetry({ scope.isActive }) {
                        if (!cards.isVisible(id)) return@readWithBoundedRetry entry
                        load(entry)
                    }
                val current = entries.value[id] ?: return@launch
                if (current.phase == Phase.Reading && current.followup == FollowupState.Idle) {
                    if (!publishRecorded(id, loaded)) put(id, loaded)
                }
            } catch (error: ApiFailure) {
                val current = entries.value[id]
                if (current?.phase != Phase.Reading || current.followup != FollowupState.Idle) {
                    return@launch
                }
                if (!publishRecorded(id, entry)) {
                    val phase =
                        if (error.isConnectorUnavailable()) Phase.Unavailable else Phase.ReadFailed
                    put(id, withOutcome(entry, phase, entry.followup))
                }
                report(error)
            } finally {
                finishRead(id, entry.request, prepare, prune)
            }
        }
    }

    fun drainRefresh(
        id: String,
        request: ConnectorConversationRequest,
        prepare: (String, ConnectorConversationRequest) -> Unit,
        prune: (String) -> Unit,
    ) {
        if (cards.takePending(id) && cards.isVisible(id)) prepare(id, request)
        prune(id)
    }

    fun refreshVisible(
        matches: (String, E) -> Boolean,
        prepare: (String, ConnectorConversationRequest) -> Unit,
    ) {
        for (id in cards.visibleKeys) {
            val entry = entries.value[id] ?: continue
            if (matches(id, entry)) prepare(id, entry.request)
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

    fun launchFollowupRetry(
        id: String,
        entry: E,
        prompt: String,
        prepare: (String, ConnectorConversationRequest) -> Unit,
        prune: (String) -> Unit,
    ) {
        put(id, withOutcome(entry, entry.phase, FollowupState.Sending))
        scope.launch {
            try {
                sendFollowup(id, entry, prompt)
            } finally {
                drainRefresh(id, entry.request, prepare, prune)
            }
        }
    }

    fun isBusyOffscreen(id: String, entry: E): Boolean =
        cards.isVisible(id) ||
            id in activeReads ||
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
    onClick: () -> Unit,
) {
    val status =
        followupStatusCopy(
            followup,
            sendingRes = R.string.chat_connector_sending,
            failedRes = R.string.chat_connector_followup_failed,
        )
            ?: when (phase) {
                Phase.Reading ->
                    if (hasDetails) ActionStatusNote(R.string.conversation_action_checking)
                    else null
                Phase.ReadFailed -> ActionStatusNote(R.string.conversation_action_check_failed)
                Phase.ApplyFailed ->
                    ActionStatusNote(R.string.chat_connector_apply_failed, error = true)
                Phase.Applied -> ActionStatusNote(applied)
                Phase.CheckingPolicy -> ActionStatusNote(R.string.conversation_action_checking)
                Phase.Applying -> ActionStatusNote(R.string.chat_connector_saving)
                else -> null
            }
    status?.let { ConversationActionNote(it) }
    if (
        followup == FollowupState.Idle &&
            (phase == Phase.Initial || phase == Phase.Reading && !hasDetails)
    ) {
        ConversationActionSkeleton(id, "connector-conversation-skeleton")
    }

    val retryFollowup = phase == Phase.Applied && followup == FollowupState.Failed
    val actionLabel = if (retryFollowup) R.string.conversation_action_continue else button
    val showButton =
        actionLabel != null &&
            (retryFollowup ||
                followup == FollowupState.Idle &&
                    (phase == Phase.Ready ||
                        phase == Phase.ApplyFailed ||
                        phase == Phase.Reading && hasDetails))
    if (showButton) {
        ConversationActionButtons {
            Button(
                onClick = onClick,
                enabled = retryFollowup || phase != Phase.Reading && enabled,
            ) {
                Text(stringResource(actionLabel))
            }
        }
    }
}
