package ai.okou.android.workflows

import ai.okou.android.api.generated.workflows.WorkflowAutomation
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant10
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant10EventConfigFiltersConclusionsItem as RunConclusion
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant5
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant5EventConfigFiltersStatesItem as DeploymentState
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant6
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant6EventConfigFiltersSubject as CommentSubject
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant7
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant7EventConfigAction as PullRequestAction
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant8
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant8EventConfigFiltersReviewStatesItem as ReviewState
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant9
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant9EventConfigFiltersConclusionsItem as JobConclusion
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.workflows.R
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource

@Composable
internal fun WorkflowGithubConditions(rule: WorkflowAutomation) {
    when (rule) {
        is WorkflowAutomationVariant5 ->
            with(rule.eventConfig.filters) {
                GithubCondition(R.string.workflow_github_filter_repositories, repositories)
                GithubCondition(R.string.workflow_github_filter_environments, environments)
                GithubCondition(
                    R.string.workflow_github_filter_deployment_states,
                    states?.map { stringResource(it.label()) },
                )
                GithubCondition(R.string.workflow_github_filter_refs, refs)
                productionEnvironment?.let { production ->
                    GithubCondition(
                        R.string.workflow_github_filter_production_environment,
                        stringResource(
                            if (production) R.string.workflow_github_value_production_only
                            else R.string.workflow_github_value_non_production_only,
                        ),
                    )
                }
                GithubCondition(R.string.workflow_github_filter_creators, creators)
                GithubCondition(R.string.workflow_github_filter_apps, apps)
            }
        is WorkflowAutomationVariant6 ->
            with(rule.eventConfig.filters) {
                GithubCondition(R.string.workflow_github_filter_repositories, repositories)
                subject.label()?.let {
                    GithubCondition(R.string.workflow_github_filter_subject, stringResource(it))
                }
                GithubCondition(R.string.workflow_github_filter_trusted_authors, trustedAuthors)
                GithubCondition(
                    R.string.workflow_github_filter_comment_prefixes,
                    commentPrefixes,
                )
            }
        is WorkflowAutomationVariant7 ->
            with(rule.eventConfig) {
                GithubCondition(R.string.workflow_github_filter_repository, repository)
                val actionLabel =
                    when (merged) {
                        true -> R.string.workflow_github_value_pull_request_merged_only
                        false ->
                            R.string.workflow_github_value_pull_request_closed_without_merge_only
                        null -> action.label()
                    }
                GithubCondition(
                    R.string.workflow_github_filter_pull_request_action,
                    stringResource(actionLabel),
                )
                GithubCondition(R.string.workflow_github_filter_base_branches, filters.baseBranches)
                GithubCondition(
                    R.string.workflow_github_filter_pull_request_authors,
                    filters.authors,
                )
                GithubCondition(
                    R.string.workflow_github_filter_pull_request_numbers,
                    filters.pullRequestNumbers,
                )
                GithubCondition(R.string.workflow_github_filter_pull_request_labels, filters.labels)
            }
        is WorkflowAutomationVariant8 ->
            with(rule.eventConfig.filters) {
                GithubCondition(R.string.workflow_github_filter_repositories, repositories)
                GithubCondition(
                    R.string.workflow_github_filter_review_states,
                    reviewStates?.map { stringResource(it.label()) },
                )
                GithubCondition(R.string.workflow_github_filter_base_branches, baseBranches)
                GithubCondition(R.string.workflow_github_filter_head_branches, headBranches)
                GithubCondition(R.string.workflow_github_filter_trusted_authors, trustedAuthors)
            }
        is WorkflowAutomationVariant9 ->
            with(rule.eventConfig.filters) {
                GithubCondition(R.string.workflow_github_filter_repositories, repositories)
                GithubCondition(R.string.workflow_github_filter_workflows, workflows)
                GithubCondition(R.string.workflow_github_filter_jobs, jobs)
                GithubCondition(
                    R.string.workflow_github_filter_conclusions,
                    conclusions?.map { stringResource(it.label()) },
                )
                GithubCondition(R.string.workflow_github_filter_branches, branches)
                GithubCondition(R.string.workflow_github_filter_runner_labels, runnerLabels)
                GithubCondition(R.string.workflow_github_filter_runner_groups, runnerGroups)
            }
        is WorkflowAutomationVariant10 ->
            with(rule.eventConfig.filters) {
                GithubCondition(R.string.workflow_github_filter_repositories, repositories)
                GithubCondition(R.string.workflow_github_filter_workflows, workflows)
                GithubCondition(
                    R.string.workflow_github_filter_conclusions,
                    conclusions?.map { stringResource(it.label()) },
                )
                GithubCondition(R.string.workflow_github_filter_branches, branches)
                GithubCondition(R.string.workflow_github_filter_events, events)
                GithubCondition(R.string.workflow_github_filter_actors, actors)
            }
        else -> Unit
    }
}

@Composable
private fun GithubCondition(@StringRes label: Int, values: List<String>?) {
    if (!values.isNullOrEmpty()) {
        val summary = values.joinToString { if (',' in it) "“$it”" else it }
        GithubCondition(label, summary)
    }
}

@Composable
private fun GithubCondition(@StringRes label: Int, value: String) {
    WorkflowSecondary(
        stringResource(UiR.string.artifact_metadata, stringResource(label), value),
        small = true,
    )
}

@StringRes
private fun DeploymentState.label(): Int =
    when (this) {
        DeploymentState.ERROR -> R.string.workflow_github_value_error
        DeploymentState.FAILURE -> R.string.workflow_github_value_failure
        DeploymentState.INACTIVE -> R.string.workflow_github_value_inactive
        DeploymentState.IN_PROGRESS -> R.string.workflow_github_value_in_progress
        DeploymentState.PENDING -> R.string.workflow_github_value_pending
        DeploymentState.QUEUED -> R.string.workflow_github_value_queued
        DeploymentState.SUCCESS -> R.string.workflow_github_value_success
        DeploymentState.WAITING -> R.string.workflow_github_value_waiting
    }

@StringRes
private fun CommentSubject.label(): Int? =
    when (this) {
        CommentSubject.BOTH -> null
        CommentSubject.ISSUES -> R.string.workflow_github_value_issues_only
        CommentSubject.PULL_REQUESTS -> R.string.workflow_github_value_pull_requests_only
    }

@StringRes
private fun PullRequestAction.label(): Int =
    when (this) {
        PullRequestAction.OPENED -> R.string.workflow_github_value_pull_request_action_opened
        PullRequestAction.REOPENED -> R.string.workflow_github_value_pull_request_action_reopened
        PullRequestAction.CLOSED -> R.string.workflow_github_value_pull_request_action_closed
        PullRequestAction.READY_FOR_REVIEW ->
            R.string.workflow_github_value_pull_request_action_ready_for_review
        PullRequestAction.CONVERTED_TO_DRAFT ->
            R.string.workflow_github_value_pull_request_action_converted_to_draft
        PullRequestAction.SYNCHRONIZE ->
            R.string.workflow_github_value_pull_request_action_synchronize
        PullRequestAction.ENQUEUED -> R.string.workflow_github_value_pull_request_action_enqueued
        PullRequestAction.DEQUEUED -> R.string.workflow_github_value_pull_request_action_dequeued
        PullRequestAction.LABELED -> R.string.workflow_github_value_pull_request_action_labeled
        PullRequestAction.UNLABELED -> R.string.workflow_github_value_pull_request_action_unlabeled
    }

@StringRes
private fun ReviewState.label(): Int =
    when (this) {
        ReviewState.APPROVED -> R.string.workflow_github_value_approved
        ReviewState.CHANGES_REQUESTED -> R.string.workflow_github_value_changes_requested
        ReviewState.COMMENTED -> R.string.workflow_github_value_commented
    }

@StringRes
private fun JobConclusion.label(): Int =
    when (this) {
        JobConclusion.ACTION_REQUIRED -> R.string.workflow_github_value_action_required
        JobConclusion.CANCELLED -> R.string.workflow_github_value_cancelled
        JobConclusion.FAILURE -> R.string.workflow_github_value_failure
        JobConclusion.NEUTRAL -> R.string.workflow_github_value_neutral
        JobConclusion.SKIPPED -> R.string.workflow_github_value_skipped
        JobConclusion.STALE -> R.string.workflow_github_value_stale
        JobConclusion.STARTUP_FAILURE -> R.string.workflow_github_value_startup_failure
        JobConclusion.SUCCESS -> R.string.workflow_github_value_success
        JobConclusion.TIMED_OUT -> R.string.workflow_github_value_timed_out
    }

@StringRes
private fun RunConclusion.label(): Int =
    when (this) {
        RunConclusion.ACTION_REQUIRED -> R.string.workflow_github_value_action_required
        RunConclusion.CANCELLED -> R.string.workflow_github_value_cancelled
        RunConclusion.FAILURE -> R.string.workflow_github_value_failure
        RunConclusion.NEUTRAL -> R.string.workflow_github_value_neutral
        RunConclusion.SKIPPED -> R.string.workflow_github_value_skipped
        RunConclusion.STALE -> R.string.workflow_github_value_stale
        RunConclusion.STARTUP_FAILURE -> R.string.workflow_github_value_startup_failure
        RunConclusion.SUCCESS -> R.string.workflow_github_value_success
        RunConclusion.TIMED_OUT -> R.string.workflow_github_value_timed_out
    }
