package ai.okou.android.artifacts

import ai.okou.android.chat.ChatResourceOrigin
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ConversationUiState
import ai.okou.android.chat.HistoryPhase
import ai.okou.android.chat.displayName
import ai.okou.android.chat.link
import ai.okou.android.chat.sourceLink
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.workflows.R as WorkflowsR
import ai.okou.android.workflowLabel
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember

internal fun List<ConfirmedChat>.visibleRelatedChatTitles(ids: Set<String>): Map<String, String?> {
    if (ids.isEmpty()) return emptyMap()
    return buildMap(minOf(ids.size, size)) {
        for (chat in this@visibleRelatedChatTitles) {
            if (chat.hidden == true || chat.id !in ids) continue
            put(chat.id, chat.title)
            if (size == ids.size) break
        }
    }
}

@Composable
internal fun ConversationUiState.resourceHistory(
    onOpenWorkflow: ((String, String) -> Unit)?,
): ChatResourceHistory {
    val status =
        when {
            phase == HistoryPhase.Missing -> ChatResourceHistory.Status.Missing
            phase == HistoryPhase.Failed -> ChatResourceHistory.Status.Failed
            transcript == null -> ChatResourceHistory.Status.Pending
            phase == HistoryPhase.Loading && refreshStartedStale ->
                ChatResourceHistory.Status.SyncingStale
            else -> ChatResourceHistory.Status.Available
        }
    val references = transcript?.resources ?: return ChatResourceHistory(status, null)
    val origin = references.origin
    val external = origin as? ChatResourceOrigin.External
    val title = external?.displayName()
    val resources =
        ChatResourceHistory.References(
            external =
                if (external != null && title != null) {
                    ChatResourceHistory.External(
                        title = title,
                        icon =
                            if (external.kind == "mcp") UiR.drawable.okou_ic_extension
                            else UiR.drawable.okou_ic_chat_bubble,
                        link = remember(external) { external.sourceLink() },
                    )
                } else null,
            forwarded = (origin as? ChatResourceOrigin.Forwarded)?.link(),
            workflows =
                onOpenWorkflow?.let { open ->
                    ChatResourceHistory.Workflows(
                        ids = references.workflowIds,
                        fallbackTitle =
                            workflowLabel(
                                WorkflowsR.string.workspace_workflows,
                                WorkflowsR.string.workspace_skills,
                            ),
                        subtitle = WorkflowsR.string.workflow_automations,
                        open = open,
                    )
                },
        )
    return ChatResourceHistory(status, resources)
}
