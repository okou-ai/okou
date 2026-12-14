package ai.okou.android.chat

import ai.okou.android.R
import ai.okou.android.updateFocusOutline
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle

internal class ConversationRunControls(
    val model: RunControlsModel,
    val threadId: String,
    val state: RunControlsState,
    val confirmed: ConversationUiState?,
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
    private val stopPending = stopIntent != null && phase(stopIntent) != RunControlPhase.Retryable
    val canStop = currentRunId != null && !stopPending

    fun stop() {
        if (!canStop) return
        if (stopIntent == null) model.stop(threadId, listOf(checkNotNull(currentRunId)))
        else model.retry(stopIntent.id)
    }

    fun skip(eventId: String): (() -> Unit)? {
        if (
            eventId in state.settledQueueInputs[threadId].orEmpty() ||
                !confirmed.canSkipAutomation(threadId, eventId)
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
        remember(history, threadId) { history.observe(threadId) }.collectAsStateWithLifecycle()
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
        remember(confirmed?.transcript, output, threadId, previews, hiddenQueueInputs) {
            conversationContent(
                confirmed?.transcript,
                output,
                threadId,
                previews,
                hiddenQueueInputs,
            )
        }
    return ConversationRunControls(
        model,
        threadId,
        state,
        confirmed,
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
        LaunchedEffect(model, threadId, confirmation) {
            if (confirmation != null) model.checkUnknown(threadId)
        }
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(model, lifecycle, threadId) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) model.check(threadId)
        }
        // Adding the observer to an already resumed owner delivers ON_RESUME immediately.
        lifecycle.addObserver(observer)
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) model.check(threadId)
        onDispose { lifecycle.removeObserver(observer) }
    }
}

internal val ConversationStopTouchSize = 48.dp
internal val ConversationStopGlyphSize = 20.dp

@Composable
internal fun ConversationStopButton(controls: ConversationRunControls) {
    if (!controls.canStop) {
        Spacer(Modifier.size(ConversationStopTouchSize))
        return
    }
    val colors = MaterialTheme.colorScheme
    val label = stringResource(R.string.controls_stop)
    IconButton(
        onClick = controls::stop,
        modifier =
            Modifier.size(ConversationStopTouchSize)
                .updateFocusOutline(CircleShape, colors.onSurface)
                .semantics { contentDescription = label },
    ) {
        Icon(
            painterResource(R.drawable.ic_stop_circle),
            contentDescription = null,
            modifier = Modifier.size(ConversationStopGlyphSize),
            tint = colors.onSurfaceVariant,
        )
    }
}
