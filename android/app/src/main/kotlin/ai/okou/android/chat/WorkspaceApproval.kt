package ai.okou.android.chat

import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.R
import ai.okou.android.auth.FeatureSwitchSnapshot
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.mail.R as MailR
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.JsonPrimitive

private val persistentChoices =
    setOf(
        "ALLOW_RESOURCE_ALWAYS",
        "ALLOW_TOOL_ALWAYS",
        "ALLOW_AUDIENCE_ALWAYS",
        "ALLOW_OWNER_ALWAYS",
    )

internal const val GmailMcp = "google-gmail-mcp"

internal data class WorkspaceApproval(
    val context: String,
    val field: McpElicitationField,
    val choices: List<McpElicitationOption>,
    val action: WorkspaceAction?,
)

internal fun String.isGmailConnector(): Boolean = this == GmailMcp || this == "gmail"

internal data class WorkspaceAction(val name: String, val source: String) {
    val gmail: Boolean
        get() = source.isGmailConnector()
}

private val readOperations =
    setOf(
        "get_thread",
        "get_message",
        "get_draft",
        "search_threads",
        "get_file",
        "read_file",
        "list_files",
        "search_files",
        "get_document",
        "get_spreadsheet",
        "get_presentation",
    )

private fun workspaceAction(source: String, context: String): WorkspaceAction? {
    val parts = context.split(" · ")
    if (parts.size != 4 || parts.any { it.isEmpty() }) return null
    val (slug, name) = parts
    val gmail = source.isGmailConnector() && slug.isGmailConnector()
    if (source != slug && !(gmail && source == "gmail" && name == "forward")) return null
    return WorkspaceAction(name, source)
}

/** Only a signed-in member form can provide tool context. Never promote a chat-supplied prompt. */
internal fun McpElicitationPayload.workspaceApproval(
    switches: FeatureSwitchSnapshot,
): WorkspaceApproval? {
    if (!requiresMemberConfirmation || grant != null || toolContext.isNullOrBlank()) return null
    if (source == null || !workspaceElicitationSource.matches(source)) return null
    if (source != GmailMcp && switches["_googleOAuthRemediation"] != true) return null
    if (schema.fields.size != 1) return null
    val field = schema.fields["approval_choice"] ?: return null
    val options = (field.kind as? ElicitationFieldKind.SingleChoice)?.options ?: return null
    val allow = options.singleOrNull { it.value == "ALLOW_ONCE" } ?: return null
    val deny = options.singleOrNull { it.value == "DENY_ONCE" } ?: return null
    val persistent = options.filter { it.value in persistentChoices }
    if (options.size != persistent.size + 2) return null
    return WorkspaceApproval(
        toolContext,
        field,
        listOf(allow) + persistent + deny,
        workspaceAction(source, toolContext),
    )
}

private const val GmailPolicyMessage =
    "This agent needs your permission to read content from outside its approved list based on your organization's policy. Do you want to allow this?"

@Composable
internal fun WorkspaceApprovalSummary(payload: McpElicitationPayload, approval: WorkspaceApproval) {
    if (payload.source == GmailMcp) {
        GmailApprovalSummary(payload, approval)
    } else {
        ConversationActionText(approval.context)
        ConversationActionText(payload.message)
        approval.field.title?.let { Text(it, style = MaterialTheme.typography.titleSmall) }
        approval.field.description?.let { ConversationActionText(it) }
    }
}

@Composable
private fun GmailApprovalSummary(payload: McpElicitationPayload, approval: WorkspaceApproval) {
    val parts = approval.context.split(" · ")
    val known = parts.size == 4 && parts.first() == GmailMcp
    val account = if (known) parts[3] else approval.context
    val tool = if (known) parts[1] else null
    val titleStyle = MaterialTheme.typography.titleMedium
    val lineHeight = with(LocalDensity.current) { titleStyle.lineHeight.toDp() }
    val supportingColor = MaterialTheme.colorScheme.onSurfaceVariant
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(
            painterResource(UiR.drawable.okou_ic_mail),
            contentDescription = null,
            modifier = Modifier.height(lineHeight).wrapContentHeight().size(18.dp),
            tint = supportingColor,
        )
        Column {
            Text(
                gmailHeading(tool, approval.field.title)
                    ?: approval.field.title
                    ?: stringResource(R.string.elicitation_gmail_review_request),
                modifier = Modifier.semantics { heading() },
                style = titleStyle,
            )
            Text(
                "${stringResource(MailR.string.mail_review_gmail)} · $account",
                modifier = Modifier.padding(top = 2.dp),
                style = MaterialTheme.typography.bodySmall,
                color = supportingColor,
            )
            Text(
                if (payload.message.replace('’', '\'') == GmailPolicyMessage)
                    stringResource(R.string.elicitation_gmail_policy_reason)
                else payload.message,
                modifier = Modifier.padding(top = 8.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = supportingColor,
            )
            approval.field.description?.let { ConversationActionText(it) }
        }
    }
}

@Composable
private fun gmailHeading(tool: String?, prompt: String?): String? {
    if (tool == null) return null
    if (
        prompt != null &&
            prompt != "Allow Okou to use $tool?" &&
            prompt != "Allow okou-cli to use $tool?"
    )
        return null
    return gmailActionName(tool)
}

@Composable
internal fun WorkspaceApprovalButtons(
    approval: WorkspaceApproval,
    state: ElicitationCardState,
    enabled: Boolean,
    choose: (McpElicitationOption) -> Unit,
) {
    val submitting = stringResource(UiR.string.okou_action_submitting)
    ConversationActionButtons {
        for (option in approval.choices) {
            val pending =
                state.pendingAction == ElicitationPendingAction.Submit &&
                    state.inlineDraft["approval_choice"] == JsonPrimitive(option.value)
            val label = approval.optionLabel(option)
            OkouActionButton(
                label = if (pending) submitting else label,
                modifier = Modifier.fillMaxWidth(),
                onClick = { choose(option) },
                enabled = enabled,
                treatment =
                    when (option.value) {
                        "ALLOW_ONCE" -> OkouActionTreatment.Primary
                        "DENY_ONCE" -> OkouActionTreatment.Text
                        else -> OkouActionTreatment.Outline
                    },
                layoutLabels = listOf(label, submitting),
                labelLineBreak = LineBreak.Heading,
                pending = pending,
            )
        }
    }
}

@Composable
internal fun gmailActionName(tool: String?): String? =
    when (tool) {
        "get_draft" -> stringResource(MailR.string.mail_review_read_draft)
        "trash_message" -> stringResource(R.string.elicitation_gmail_trash_email)
        "trash_thread" -> stringResource(R.string.elicitation_gmail_trash_conversation)
        "get_thread" -> stringResource(R.string.elicitation_gmail_read_conversation)
        "get_message" -> stringResource(R.string.elicitation_gmail_read_email)
        "search_threads" -> stringResource(R.string.elicitation_gmail_search_emails)
        "create_label" -> stringResource(R.string.elicitation_gmail_create_label)
        "create_filter" -> stringResource(R.string.elicitation_gmail_create_filter)
        else -> null
    }

// Only change the presentation of a known value/label pair. Choose the original option.
@Composable
private fun WorkspaceApproval.optionLabel(option: McpElicitationOption): String {
    val operation = action ?: return option.label
    return when (option.value to option.label) {
        "ALLOW_ONCE" to "Allow once" -> stringResource(MailR.string.mail_review_allow_once)
        "DENY_ONCE" to "Don't allow" -> stringResource(MailR.string.mail_review_deny_send)
        "ALLOW_TOOL_ALWAYS" to "Always allow this tool" ->
            if (
                operation.gmail &&
                    choices.singleOrNull { it.value in persistentChoices } == option &&
                    gmailHeading(operation.name, field.title) != null
            ) {
                stringResource(MailR.string.mail_review_always_allow)
            } else operation.persistentLabel()
        "ALLOW_AUDIENCE_ALWAYS" to "Always allow for this recipient" ->
            operation.audienceLabel(single = true) ?: option.label
        "ALLOW_AUDIENCE_ALWAYS" to "Always allow for these recipients" ->
            operation.audienceLabel(single = false) ?: option.label
        else -> if (operation.name in readOperations) option.readLabel() else option.label
    }
}

@Composable
private fun McpElicitationOption.readLabel(): String =
    when (value to label) {
        "ALLOW_RESOURCE_ALWAYS" to "Always allow for this file" ->
            stringResource(R.string.elicitation_allow_file)
        "ALLOW_RESOURCE_ALWAYS" to "Always allow for these files" ->
            stringResource(R.string.elicitation_allow_files)
        "ALLOW_OWNER_ALWAYS" to "Always allow for this owner" ->
            stringResource(MailR.string.mail_review_allow_owner)
        "ALLOW_OWNER_ALWAYS" to "Always allow for these owners" ->
            stringResource(MailR.string.mail_review_allow_owners)
        else -> label
    }

@Composable
private fun WorkspaceAction.audienceLabel(single: Boolean): String? =
    when {
        gmail && name == "send_message" ->
            stringResource(
                if (single) MailR.string.mail_review_allow_recipient
                else MailR.string.mail_review_allow_recipients,
            )
        gmail && name == "forward" ->
            stringResource(
                if (single) R.string.elicitation_allow_forward_recipient
                else R.string.elicitation_allow_forward_recipients,
            )
        source == "google-calendar" && name == "create_event" ->
            stringResource(
                if (single) R.string.elicitation_allow_invite_recipient
                else R.string.elicitation_allow_invite_recipients,
            )
        else -> null
    }

@Composable
private fun WorkspaceAction.persistentLabel(): String {
    if (gmail) {
        when (name) {
            "get_draft" -> return stringResource(MailR.string.mail_review_allow_draft)
            "get_thread" -> return stringResource(R.string.elicitation_gmail_allow_conversation)
            "get_message" -> return stringResource(R.string.elicitation_gmail_allow_email)
            "search_threads" -> return stringResource(R.string.elicitation_gmail_allow_search)
            "forward" -> return stringResource(R.string.elicitation_gmail_allow_forward)
            "send_message" -> return stringResource(MailR.string.mail_review_allow_any_recipient)
        }
    }
    val action = if (gmail) gmailActionName(name) ?: name else name
    return stringResource(R.string.elicitation_allow_action, action)
}
