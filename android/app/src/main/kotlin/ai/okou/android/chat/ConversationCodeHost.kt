package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.retainLivePageContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle

internal data class ConversationCodeVisit(
    val threadId: String,
    val target: ConversationCodeTarget,
    val anchor: ConversationAnchor?,
    val previewOffsetPx: Int,
    val expanded: Boolean = false,
)

internal class ConversationCodeReading(
    private val saved: MutableState<ConversationCodeVisit?>,
    val mermaid: ConversationMermaidRenderer? = null,
) {
    val visit by saved
    var returning by mutableStateOf<ConversationCodeVisit?>(null)
        private set

    fun open(
        threadId: String,
        target: ConversationCodeTarget,
        anchor: ConversationAnchor?,
        previewOffsetPx: Int,
    ) {
        saved.value = ConversationCodeVisit(threadId, target, anchor, previewOffsetPx)
        returning = null
    }

    fun toggleExpanded() {
        saved.value = visit?.let { it.copy(expanded = !it.expanded) }
    }

    fun close() {
        returning = visit
        saved.value = null
    }

    fun retainChat(threadId: String?) {
        if (visit?.threadId != threadId) saved.value = null
        if (returning?.threadId != threadId) returning = null
    }

    fun restored(visit: ConversationCodeVisit) {
        if (returning == visit) returning = null
    }
}

private fun ConversationCodeVisit.stateKey(): String =
    "$threadId\u0000${target.messageId}\u0000${target.bodyIndex}\u0000${target.path}"

@Composable
internal fun rememberConversationFullCode(
    activeVisit: ConversationCodeVisit?,
    back: () -> Unit,
    expand: () -> Unit,
): @Composable
(ConversationHistoryModel, ConversationContent?, ConversationCodeVisit, Boolean) -> Unit {
    val onBack = rememberUpdatedState(back)
    val onExpand = rememberUpdatedState(expand)
    val activeKey = activeVisit?.stateKey()
    val activeState =
        if (activeKey != null) {
            key(activeKey) { rememberFullCodePageState() }
        } else {
            null
        }
    val latestActiveKey = rememberUpdatedState(activeKey)
    val latestActiveState = rememberUpdatedState(activeState)
    return remember {
        { history, presentation, visit, wide ->
            key(visit.threadId, visit.target) {
                val matchesActive = visit.stateKey() == latestActiveKey.value
                val liveState = latestActiveState.value.takeIf { matchesActive }
                val state =
                    retainLivePageContent(
                        active = LocalDestinationInteractive.current && liveState != null,
                        content = liveState,
                    )
                ConversationFullCode(
                    history,
                    presentation,
                    visit,
                    wide,
                    back = { onBack.value() },
                    expand = { onExpand.value() },
                    state = state,
                )
            }
        }
    }
}

@Composable
private fun ConversationFullCode(
    history: ConversationHistoryModel,
    presentation: ConversationContent?,
    visit: ConversationCodeVisit,
    wide: Boolean,
    back: () -> Unit,
    expand: () -> Unit,
    state: FullCodePageState?,
) {
    val historyState by
        remember(history, visit.threadId) { history.observe(visit.threadId) }
            .collectAsStateWithLifecycle()
    val availableHistory = historyState.takeIf {
        it.thread?.id == visit.threadId || it.phase == HistoryPhase.Missing
    }
    val messages =
        if (presentation != null) presentation.messages
        else {
            val output by history.output.state.collectAsStateWithLifecycle()
            rememberConversationContent(availableHistory?.transcript, output, visit.threadId)
                .messages
        }
    val target = visit.target
    val missing = availableHistory?.phase == HistoryPhase.Missing
    val body =
        remember(messages, target, missing) {
            messages
                .firstNotNullOfOrNull { row ->
                    when {
                        row.message.id == target.messageId -> row.message
                        else -> row.earlier.firstOrNull { it.id == target.messageId }
                    }
                }
                ?.blocks
                ?.getOrNull(target.bodyIndex)
                ?.takeIf { !missing && it.kind == HistoryBlockKind.Text }
                ?.text
        }
    val code =
        rememberMarkdownLayout(body) { it?.let { conversationMarkdownCode(it, target.path) } }
    val retire = code == null && availableHistory?.phase?.let { it != HistoryPhase.Loading } == true
    LaunchedWhenInteractive(retire) { if (retire) back() }
    val visibleCode = code.takeUnless { missing }
    FullCodePage(
        visibleCode,
        wide,
        visit.expanded,
        back,
        expand,
        state = state ?: rememberFullCodePageState(visibleCode),
    )
}
