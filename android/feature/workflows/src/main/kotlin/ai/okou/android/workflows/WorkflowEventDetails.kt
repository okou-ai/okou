package ai.okou.android.workflows

import ai.okou.android.api.generated.workflows.WorkflowAutomation
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant1
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant11
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant12
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant13
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant14
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant16
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant17
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant18
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant18EventConfigScopeVariant1
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant18EventConfigScopeVariant2
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant19
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant2
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant2EventConfigRunStatusesItem as RunStatus
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant3
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant4
import ai.okou.android.feature.workflows.R
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource

internal data class WorkflowEventSource(@StringRes val label: Int, val value: String)

private class SourceReference(@StringRes val label: Int, val title: String?, val id: String) {
    // Notion data source names can include trailing spaces that are invisible in the row.
    val titleKey = label to title?.trim()
}

private fun WorkflowAutomation.sourceReference(): SourceReference? =
    when (this) {
        is WorkflowAutomationVariant14 ->
            with(eventConfig.form) { SourceReference(R.string.workflow_forms, title, id) }
        is WorkflowAutomationVariant16 ->
            with(eventConfig.parentPage) {
                SourceReference(R.string.workflow_parent_page, title, id)
            }
        is WorkflowAutomationVariant17 ->
            with(eventConfig.dataSource) {
                SourceReference(R.string.workflow_data_source, title, id)
            }
        is WorkflowAutomationVariant18 ->
            when (val scope = eventConfig.scope) {
                is WorkflowAutomationVariant18EventConfigScopeVariant1 ->
                    with(scope.page) { SourceReference(R.string.workflow_page, title, id) }
                is WorkflowAutomationVariant18EventConfigScopeVariant2 ->
                    with(scope.dataSource) {
                        SourceReference(R.string.workflow_data_source, title, id)
                    }
            }
        else -> null
    }

internal fun workflowEventSources(
    rules: List<WorkflowAutomation>,
): Map<String, WorkflowEventSource> {
    val sources = rules.mapNotNull { rule -> rule.sourceReference()?.let { rule.id to it } }.toMap()
    // Multiple rules watching the same object do not make its title ambiguous.
    val counts =
        sources.values.distinctBy { it.titleKey to it.id }.groupingBy { it.titleKey }.eachCount()
    return sources.mapValues { (_, source) ->
        val value =
            when {
                source.title.isNullOrBlank() -> source.id
                counts.getValue(source.titleKey) > 1 -> "${source.title} · ${source.id}"
                else -> source.title
            }
        WorkflowEventSource(source.label, value)
    }
}

@Composable
internal fun WorkflowEventDetails(rule: WorkflowAutomation, namedSource: WorkflowEventSource?) {
    if (namedSource != null) {
        WorkflowCondition(namedSource.label, namedSource.value)
        return
    }
    when (rule) {
        is WorkflowAutomationVariant1 -> Unit
        is WorkflowAutomationVariant2 -> {
            val config = rule.eventConfig
            WorkflowCondition(R.string.workflow_watched_chat, config.chatThreadId)
            val outcomes =
                (config.runStatuses ?: RunStatus.entries).distinct().map {
                    stringResource(
                        when (it) {
                            RunStatus.COMPLETED -> R.string.workflow_run_completed
                            RunStatus.FAILED -> R.string.workflow_run_failed
                            RunStatus.CANCELLED -> R.string.workflow_run_canceled
                        },
                    )
                }
            WorkflowCondition(R.string.workflow_run_outcome, outcomes.joinToString())
            config.outputPattern?.let { WorkflowCondition(R.string.workflow_output_pattern, it) }
        }
        is WorkflowAutomationVariant3 -> WorkflowGmailConditions(rule.eventConfig)
        is WorkflowAutomationVariant4 -> WorkflowSecondary(rule.eventConfig.labelName, small = true)
        is WorkflowAutomationVariant11 ->
            WorkflowSecondary(rule.eventConfig.calendarId, small = true)
        is WorkflowAutomationVariant12 ->
            WorkflowSecondary(rule.eventConfig.calendarId, small = true)
        is WorkflowAutomationVariant13 ->
            WorkflowSecondary(rule.eventConfig.calendarId, small = true)
        is WorkflowAutomationVariant19 -> WorkflowCondition(R.string.workflow_rule_id, rule.id)
        else ->
            if (rule.source == RuleSource.Github) WorkflowGithubConditions(rule)
            else WorkflowSecondary(stringResource(rule.source.label), small = true)
    }
}

@Composable
private fun WorkflowCondition(@StringRes label: Int, value: String) {
    WorkflowSecondary("${stringResource(label)} · $value", small = true)
}
