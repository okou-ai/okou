package ai.okou.android.workflows

import ai.okou.android.ContentEmpty
import ai.okou.android.DirectoryReturnFocus
import ai.okou.android.DirectoryReturnFocus.RowPosition
import ai.okou.android.FeedbackReceipt
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LiveDestinationBackHandler
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouSegmentedItem
import ai.okou.android.PaneFeedback
import ai.okou.android.PaneFeedbackError
import ai.okou.android.PaneFeedbackFailure
import ai.okou.android.PaneFeedbackResult
import ai.okou.android.PaneReadAnnouncements
import ai.okou.android.PreserveReturnRowPosition
import ai.okou.android.SegmentedRowPosition
import ai.okou.android.WorkspaceDetailMaxContentWidth
import ai.okou.android.WorkspaceDetailTopBar
import ai.okou.android.WorkspaceFeedbackTimeout
import ai.okou.android.WorkspaceSearchGroupHeading
import ai.okou.android.api.generated.workflows.WorkflowAutomation
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.feature.workflows.R
import ai.okou.android.pageBottomInset
import ai.okou.android.pageGround
import ai.okou.android.rememberContentReadSkeleton
import ai.okou.android.rememberPageBottomInset
import ai.okou.android.restoreDirectoryFocus
import ai.okou.android.retainLivePageContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
fun ChatAutomationsPage(
    model: WorkflowModel,
    threadId: String,
    timezone: String,
    wide: Boolean,
    enabled: Boolean,
    onClose: () -> Unit,
    onOpenRule: (String, String) -> Unit,
    returnRow: String?,
    onFocusRestored: () -> Unit,
    handleRootBack: Boolean,
) {
    LiveDestinationBackHandler(enabled = handleRootBack, onBack = onClose)
    val snapshot by model.chatAutomations.collectAsStateWithLifecycle()
    val workflowState by model.state.collectAsStateWithLifecycle()
    val state =
        retainLivePageContent(
            LocalDestinationInteractive.current || snapshot.threadId == threadId,
            snapshot.takeIf { it.threadId == threadId } ?: ChatAutomationState(),
        )
    val rules = state.rules
    val groups = state.groups.orEmpty()
    val sources = remember(rules) { workflowEventSources(rules.orEmpty()) }
    val position = rememberLazyListState()
    val focus = remember(threadId) { DirectoryReturnFocus() }
    val inputMode = LocalInputModeManager.current
    val rowFocus = remember { FocusRequester() }
    val backFocus = remember { FocusRequester() }
    LaunchedWhenInteractive(focus, returnRow) {
        if (returnRow != null) {
            focus.returningFrom(returnRow, inputMode.inputMode, keyboardOnly = false)
            onFocusRestored()
        }
    }
    val target = focus.pending?.rowKey?.let { groups.values.returnPosition(it) }
    val loading = rememberContentReadSkeleton(state.startedAt.takeIf { rules == null })
    Column(
        Modifier.fillMaxSize()
            .pageGround(LocalOkouColors.current.groupedBackground)
            .testTag("chat_automations")
            .restoreDirectoryFocus(
                focus,
                rules != null || state.failure != null,
                position,
                rowFocus,
                backFocus,
                target != null && enabled,
                revealRow = target,
                refreshInProgress = state.startedAt != null,
            ),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        WorkspaceDetailTopBar(
            title = stringResource(R.string.workflow_automations),
            onBack = onClose,
            horizontalInset = if (wide) 28.dp else 12.dp,
            backModifier = Modifier.focusRequester(backFocus),
            containerColor = LocalOkouColors.current.groupedBackground,
        )
        val bottomInset = rememberPageBottomInset()
        BoxWithConstraints(
            Modifier.widthIn(max = WorkspaceDetailMaxContentWidth)
                .weight(1f)
                .fillMaxSize()
                .then(bottomInset.modifier),
            contentAlignment = Alignment.TopCenter,
        ) {
            when {
                rules == null && state.failure != null ->
                    WorkflowReadFailureContent(
                        Modifier.fillMaxSize().pageBottomInset().padding(horizontal = 16.dp),
                    )
                loading -> ChatAutomationsSkeleton()
                rules?.isEmpty() == true ->
                    ContentEmpty(
                        R.string.workflow_no_rules,
                        maxHeight - bottomInset.height,
                        Modifier.padding(horizontal = 16.dp),
                        icon = UiR.drawable.okou_ic_account_tree,
                    )
                rules != null ->
                    LazyColumn(
                        state = position,
                        modifier = Modifier.fillMaxSize().testTag("chat_automation_list"),
                        contentPadding = bottomInset.contentPadding(bottom = 24.dp),
                    ) {
                        groups.forEach { (workflow, group) ->
                            val id = workflow.id
                            item(key = "heading:$id") {
                                WorkspaceSearchGroupHeading(
                                    workflowDisplayTitle(workflow.name, workflow.displayName),
                                    Modifier.padding(horizontal = 16.dp),
                                )
                            }
                            itemsIndexed(group, key = { _, rule -> rule.id }) { index, rule ->
                                OkouSegmentedItem(SegmentedRowPosition(index, group.size)) {
                                    WorkflowRuleContent(
                                        rule,
                                        sources[rule.id],
                                        timezone,
                                        rule.needsConnection(workflowState.connections),
                                        showLastRun = true,
                                    ) {
                                        WorkflowAction(
                                            stringResource(R.string.workflow_view_rule),
                                            { onOpenRule(id, rule.id) },
                                            if (target?.key == rule.id)
                                                PreserveReturnRowPosition.focusRequester(
                                                    rowFocus,
                                                )
                                            else Modifier,
                                            enabled = enabled,
                                        )
                                        WorkflowAction(
                                            stringResource(R.string.workflow_run_now),
                                            { model.runChatAutomation(threadId, rule.id) },
                                            Modifier.testTag("chat_run_${rule.id}"),
                                            enabled = enabled,
                                            pendingStatus =
                                                R.string.workflow_queueing.takeIf {
                                                    rule.id in state.pending
                                                },
                                        )
                                    }
                                }
                            }
                        }
                    }
            }
            Box(Modifier.align(Alignment.BottomCenter).pageBottomInset()) {
                ChatAutomationFeedback(state, workflowState, model::clearChatRunOutcome)
            }
        }
    }
}

private fun Collection<List<WorkflowAutomation>>.returnPosition(ruleId: String): RowPosition? {
    var offset = 0
    for (group in this) {
        val index = group.indexOfFirst { it.id == ruleId && it.official == null }
        if (index >= 0) return RowPosition(ruleId, offset + 1 + index)
        offset += group.size + 1
    }
    return null
}

@Composable
private fun ChatAutomationFeedback(
    state: ChatAutomationState,
    workflows: WorkflowState,
    onDismiss: (FeedbackReceipt<ChatRunOutcome>) -> Unit,
) {
    val snackbar = remember { SnackbarHostState() }
    val announced = remember { PaneReadAnnouncements() }
    val notices =
        listOfNotNull(
            state.failure.notice().takeIf { state.rules != null },
            workflows.connectionReadNotice().takeIf {
                state.rules?.any { it.source.connector != null } == true
            },
        )
    announced.RetireOnExit(notices.map { it.order })
    val receipt = state.outcome
    val commandError =
        receipt
            ?.takeUnless { it.value == ChatRunOutcome.Queued }
            ?.let { error ->
                PaneFeedbackError(error.order) {
                    val message =
                        if (error.value == ChatRunOutcome.Unconfirmed)
                            R.string.workflow_run_unconfirmed
                        else R.string.workflow_run_rejected
                    PaneFeedbackFailure(snackbar, error, stringResource(message)) {
                        onDismiss(error)
                    }
                }
            }
    PaneFeedback(workflowReadErrors(notices, announced, snackbar) + commandError, snackbar) {
        if (receipt?.value == ChatRunOutcome.Queued) {
            PaneFeedbackResult(snackbar, receipt, stringResource(R.string.workflow_queued)) {
                onDismiss(receipt)
            }
        }
    }
    WorkspaceFeedbackTimeout(snackbar)
    WorkflowSnackbarHost(snackbar, manageTimeout = false)
}
