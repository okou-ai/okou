package ai.okou.android.workflows

import ai.okou.android.R
import ai.okou.android.api.generated.WorkflowAutomationVariant3EventConfig
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource

@Composable
internal fun WorkflowGmailConditions(config: WorkflowAutomationVariant3EventConfig) {
    config.match?.let { match ->
        match.from?.let { from ->
            from.contains?.let {
                WorkflowSecondary(
                    stringResource(R.string.workflow_mail_from_contains, it),
                    small = true,
                )
            }
            GmailTextConditions(
                R.string.workflow_mail_field_from,
                containsAny = from.containsAny,
                doesNotContain = from.doesNotContain,
                doesNotContainAny = from.doesNotContainAny,
            )
        }
        match.to?.let { to ->
            GmailTextConditions(
                R.string.workflow_mail_field_to,
                contains = to.contains,
                containsAny = to.containsAny,
                doesNotContain = to.doesNotContain,
                doesNotContainAny = to.doesNotContainAny,
            )
        }
        match.cc?.let { cc ->
            GmailTextConditions(
                R.string.workflow_mail_field_cc,
                contains = cc.contains,
                containsAny = cc.containsAny,
                doesNotContain = cc.doesNotContain,
                doesNotContainAny = cc.doesNotContainAny,
            )
        }
        match.subject?.let { subject ->
            // The single contains condition already appears in the rule title.
            GmailTextConditions(
                R.string.workflow_mail_field_subject,
                containsAny = subject.containsAny,
                doesNotContain = subject.doesNotContain,
                doesNotContainAny = subject.doesNotContainAny,
            )
        }
        match.body?.let { body ->
            GmailTextConditions(
                R.string.workflow_mail_field_body,
                contains = body.contains,
                containsAny = body.containsAny,
                doesNotContain = body.doesNotContain,
                doesNotContainAny = body.doesNotContainAny,
            )
        }
    }
    config.threadId?.let {
        WorkflowSecondary(
            stringResource(R.string.workflow_mail_thread_id, quotedTerm(it)),
            small = true,
        )
    }
}

@Composable
private fun GmailTextConditions(
    @StringRes field: Int,
    contains: String? = null,
    containsAny: List<String>?,
    doesNotContain: String?,
    doesNotContainAny: List<String>?,
) {
    contains?.let {
        GmailCondition(R.string.workflow_mail_match_contains, field, quotedTerm(it))
    }
    containsAny?.let {
        GmailCondition(
            R.string.workflow_mail_match_contains_any,
            field,
            it.joinToString(transform = ::quotedTerm),
        )
    }
    doesNotContain?.let {
        GmailCondition(R.string.workflow_mail_match_excludes, field, quotedTerm(it))
    }
    doesNotContainAny?.let {
        GmailCondition(
            R.string.workflow_mail_match_excludes_all_terms,
            field,
            it.joinToString(transform = ::quotedTerm),
        )
    }
}

@Composable
private fun GmailCondition(@StringRes condition: Int, @StringRes field: Int, value: String) {
    val fieldName = stringResource(field)
    WorkflowSecondary(stringResource(condition, fieldName, value), small = true)
}

private fun quotedTerm(value: String): String = "“$value”"
