package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LocalDestinationInteractive
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

internal class ConversationRunControls(
    val model: RunControlsModel,
    val threadId: String,
    val state: RunControlsState,
    val history: ConversationUiState,
    displayedRunId: String?,
    val pending: List<RunControlIntent>,
    val presentation: ConversationContent,
    val output: RunOutputState,
    val recoveryInProgress: Boolean = false,
) {
    val currentRunId = displayedRunId.takeUnless { it in state.settledRuns[threadId].orEmpty() }
    private val stopIntent = pending.lastOrNull {
        it.kind == RunControlKind.Interrupt && it.targetId == currentRunId
    }
    /** The request is on its way; the run has not confirmed it yet. */
    val stopping = stopIntent != null && phase(stopIntent) != RunControlPhase.Retryable
    val canStop = currentRunId != null && !stopping

    fun stop() {
        if (!canStop) return
        if (stopIntent == null) model.stop(threadId, listOf(checkNotNull(currentRunId)))
        else model.retry(stopIntent.id)
    }

    fun skip(eventId: String): (() -> Unit)? {
        if (
            eventId in state.settledQueueInputs[threadId].orEmpty() ||
                !history.canSkipAutomation(threadId, eventId)
        )
            return null
        val intent = pending.firstOrNull {
            it.kind == RunControlKind.Revoke && it.targetId == eventId
        }
        return when {
            intent == null -> ({ model.skip(threadId, eventId) })
            phase(intent) == RunControlPhase.Retryable -> ({ model.retry(intent.id) })
            else -> null
        }
    }

    private fun phase(intent: RunControlIntent) = state.phases.getValue(intent.id)
}

@Composable
internal fun conversationRunControls(
    model: RunControlsModel,
    history: ConversationHistoryModel,
    threadId: String,
    composer: ChatComposerModel?,
): ConversationRunControls {
    val state by model.uiState.collectAsStateWithLifecycle()
    val historyState by
        key(history, threadId) {
            remember { history.observe(threadId) }.collectAsStateWithLifecycle()
        }
    val output by history.output.state.collectAsStateWithLifecycle()
    val input = composer?.uiState?.collectAsStateWithLifecycle()
    val previews by
        remember(input, threadId) {
            derivedStateOf { input?.value?.messagesFor(threadId).orEmpty() }
        }
    val recoveryInProgress by
        remember(input, threadId) {
            derivedStateOf {
                input?.value?.recovering?.keys?.any { it.threadId == threadId } == true
            }
        }
    val confirmed = historyState.takeIf { it.thread?.id == threadId }
    val pending =
        remember(state.pending, threadId) { state.pending.filter { it.threadId == threadId } }
    val hiddenQueueInputs = remember(state, threadId) { state.hiddenQueueInputs(threadId) }
    val presentation =
        rememberConversationContent(
            confirmed?.transcript,
            output,
            threadId,
            previews,
            hiddenQueueInputs,
        )
    return ConversationRunControls(
        model,
        threadId,
        state,
        historyState,
        confirmed?.controlRunIds(output)?.lastOrNull(),
        pending,
        presentation,
        output = output,
        recoveryInProgress = recoveryInProgress,
    )
}

private fun RunControlsState.hiddenQueueInputs(threadId: String): Set<String> =
    settledQueueInputs[threadId].orEmpty() +
        pending
            .asSequence()
            .filter {
                it.threadId == threadId &&
                    it.kind == RunControlKind.Revoke &&
                    phases[it.id] != RunControlPhase.Retryable
            }
            .map { it.targetId }
            .toSet()

internal fun RunControlsState.visibleQueueIds(
    history: ConversationUiState,
    threadId: String,
): Set<String> {
    if (history.thread?.id != threadId) return emptySet()
    val queued = history.transcript?.queuedAutomationIds.orEmpty()
    if (queued.isEmpty()) return emptySet()
    val hidden = hiddenQueueInputs(threadId)
    return if (hidden.isEmpty()) queued else queued - hidden
}

@Composable
internal fun rememberConversationQueueCount(
    model: RunControlsModel,
    history: ConversationHistoryModel,
    threadId: String,
): State<Int> {
    val controls = model.uiState.collectAsStateWithLifecycle()
    val read =
        remember(history, threadId) { history.observe(threadId) }.collectAsStateWithLifecycle()
    return remember(read, controls, threadId) {
        derivedStateOf(structuralEqualityPolicy()) {
            controls.value.visibleQueueIds(read.value, threadId).size
        }
    }
}

@Composable
internal fun ConversationRunControlVerification(
    model: RunControlsModel,
    history: ConversationHistoryModel,
    threadId: String,
) {
    val controls = model.uiState.collectAsStateWithLifecycle()
    val pending by
        remember(controls, threadId) {
            derivedStateOf(structuralEqualityPolicy()) {
                controls.value.pending.any { it.threadId == threadId }
            }
        }
    if (pending) {
        val read =
            remember(history, threadId) { history.observe(threadId) }.collectAsStateWithLifecycle()
        val confirmation by
            remember(read, threadId) {
                derivedStateOf(structuralEqualityPolicy()) {
                    read.value.takeIf { it.thread?.id == threadId }?.confirmation
                }
            }
        // A successful timeline read can resume verification after an independent read failed.
        LaunchedWhenInteractive(model, threadId, confirmation) {
            if (confirmation != null) model.checkUnknown(threadId)
        }
    }
    if (LocalDestinationInteractive.current) {
        LifecycleResumeEffect(model, threadId) {
            model.check(threadId)
            onPauseOrDispose {}
        }
    }
}
