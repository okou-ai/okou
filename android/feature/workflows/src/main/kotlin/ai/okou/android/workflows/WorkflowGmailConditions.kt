package ai.okou.android.workflows

import ai.okou.android.api.generated.workflows.GmailTriggerReviewEventConfigVariant1
import ai.okou.android.api.generated.workflows.GmailTriggerReviewEventConfigVariant2
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant3EventConfig
import ai.okou.android.chat.ConversationActionText
import ai.okou.android.chat.GmailTriggerProposal
import ai.okou.android.feature.workflows.R
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource

@Composable
fun GmailTriggerRule(proposal: GmailTriggerProposal) {
    when (val rule = proposal.review.eventConfig) {
        is GmailTriggerReviewEventConfigVariant1 -> {
            ConversationActionText(stringResource(R.string.workflow_mail_received))
            val conditions = remember(rule) { mailConditions(rule.threadId, rule.match) }
            if (conditions.isEmpty())
                ConversationActionText(stringResource(R.string.workflow_all_mail))
            for ((condition, terms) in conditions) {
                ConversationActionText(condition.label(terms.joinToString { "“$it”" }))
            }
        }
        is GmailTriggerReviewEventConfigVariant2 -> {
            ConversationActionText(stringResource(R.string.workflow_mail_labeled))
            ConversationActionText(rule.labelName)
        }
    }
}

@Composable
internal fun WorkflowGmailConditions(config: WorkflowAutomationVariant3EventConfig) {
    val conditions = remember(config) { config.mailConditions() }
    if (conditions.isEmpty())
        WorkflowSecondary(stringResource(R.string.workflow_all_mail), small = true)
    for ((condition, terms) in conditions) {
        val text =
            if (condition.field == MailField.From && condition.operator == MailOperator.Contains)
                stringResource(R.string.workflow_mail_from_contains, terms.single())
            else condition.label(terms.joinToString { "“$it”" })
        WorkflowSecondary(text, small = true)
    }
}

@Composable
internal fun MailCondition.label(value: String = "…"): String =
    if (this == threadCondition) stringResource(R.string.workflow_mail_thread_id, value)
    else stringResource(operator.label, stringResource(field.label), value)
