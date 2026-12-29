package ai.okou.android.chat

import ai.okou.android.OkouActionSurface
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouCircularProgressIndicator
import ai.okou.android.WorkspaceMenu
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.auth.FeatureSwitchSnapshot
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.content.ChatCardActions
import ai.okou.android.designsystem.components.content.ChatCardDefaults
import ai.okou.android.designsystem.components.content.ChatCardHeader
import ai.okou.android.designsystem.components.content.ChatCardSurface
import ai.okou.android.designsystem.components.identity.OkouLogoTile
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.conversation.R
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import kotlinx.serialization.json.JsonPrimitive

private val persistentChoices =
    setOf(
        "ALLOW_RESOURCE_ALWAYS",
        "ALLOW_TOOL_ALWAYS",
        "ALLOW_AUDIENCE_ALWAYS",
        "ALLOW_OWNER_ALWAYS",
    )

internal const val GmailMcp = "google-gmail-mcp"

data class WorkspaceApproval(
    val context: String,
    val field: McpElicitationField,
    val allow: McpElicitationOption,
    val persistent: List<McpElicitationOption>,
    val deny: McpElicitationOption,
    val action: WorkspaceAction?,
) {
    val choices = listOf(allow) + persistent + deny
}

internal fun String.isGmailConnector(): Boolean = this == GmailMcp || this == "gmail"

data class WorkspaceAction(val name: String, val source: String, val account: String) {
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
        "download_file_content",
        "get_file_metadata",
        "get_file_permissions",
        "get_shared_drive_metadata",
        "list_file_revisions",
        "list_recent_files",
        "list_shared_drives",
        "read_file_content",
        "read_presentation",
        "read_slide_page",
        "read_slide_page_thumbnail",
        "get_document",
        "read_doc",
        "get_values",
        "get_spreadsheet",
        "get_presentation",
    )

private fun workspaceAction(source: String, context: String): WorkspaceAction? {
    val parts = context.split(" · ")
    if (parts.size != 4 || parts.any { it.isEmpty() }) return null
    val (slug, name) = parts
    val gmail = source.isGmailConnector() && slug.isGmailConnector()
    if (source != slug && !(gmail && source == "gmail" && name == "forward")) return null
    return WorkspaceAction(name, source, parts[3])
}

/** Only a signed-in member form can provide tool context. Never promote a chat-supplied prompt. */
fun McpElicitationPayload.workspaceApproval(
    switches: FeatureSwitchSnapshot,
): WorkspaceApproval? {
    if (!requiresMemberConfirmation || grant != null || toolContext.isNullOrBlank()) return null
    if (source == null || !workspaceElicitationSource.matches(source)) return null
    val rollout =
        when (source) {
            "google-drive",
            "google-workspace-drive-mcp" -> "_googleDriveOAuthRemediation"
            "google-slides",
            "google-workspace-slides-mcp" -> "_googleSlidesOAuthRemediation"
            "google-docs",
            "google-workspace-docs-mcp" -> "_googleDocsOAuthRemediation"
            "google-sheets",
            "google-workspace-sheets-mcp" -> "_googleSheetsOAuthRemediation"
            else -> "_googleOAuthRemediation"
        }
    if (switches[rollout] != true) return null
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
        allow,
        persistent,
        deny,
        workspaceAction(source, toolContext),
    )
}

/** A connector's request to act for the member: who asks and for what, over every answer to it. */
@Composable
internal fun WorkspaceApprovalCard(
    payload: McpElicitationPayload,
    approval: WorkspaceApproval,
    note: ActionStatusNote?,
    presentation: ConversationApprovalPresentation? = null,
    modifier: Modifier,
    actions: @Composable () -> Unit,
) {
    ChatCardSurface(
        modifier.fillMaxWidth().conversationFrame().testTag("elicitation-action-card"),
    ) {
        Column(
            Modifier.fillMaxWidth().padding(ChatCardDefaults.contentPadding),
            verticalArrangement = Arrangement.spacedBy(OkouSpace.md),
        ) {
            val action = approval.action
            if (action != null && action.gmail) {
                GmailApprovalSummary(payload, approval, action, presentation)
            } else
                ChatCardHeader(
                    payload.title?.let(::approvalPrompt)
                        ?: stringResource(R.string.elicitation_answer),
                    UiR.drawable.okou_ic_description,
                ) {
                    Text(approval.context)
                    Text(approvalPrompt(payload.message))
                    approval.field.title?.let { Text(approvalPrompt(it)) }
                }
            approval.field.description?.let {
                Text(
                    approvalPrompt(it),
                    style = ChatCardDefaults.detailStyle(),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (note != null) ConversationActionNote(note)
            actions()
        }
    }
}

@Composable
private fun GmailApprovalSummary(
    payload: McpElicitationPayload,
    approval: WorkspaceApproval,
    action: WorkspaceAction,
    presentation: ConversationApprovalPresentation?,
) {
    val prompt = approval.field.title
    val heading =
        gmailHeading(action.name, prompt)
            ?: prompt?.let(::approvalPrompt)
            ?: stringResource(R.string.elicitation_gmail_review_request)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(OkouSpace.ten)) {
        GmailApprovalLogo(presentation)
        ChatCardHeader(heading, icon = null, modifier = Modifier.weight(1f)) {
            Text("${stringResource(UiR.string.mail_review_gmail)} · ${action.account}")
        }
    }
    val reason =
        remember(action.name, payload.message) {
            gmailApprovalReason(action.name, payload.message)
        }
    when (reason) {
        GmailApprovalReason.Policy ->
            Text(
                stringResource(R.string.elicitation_gmail_policy_reason),
                style = ChatCardDefaults.detailStyle(),
            )
        is GmailApprovalReason.ExternalSender ->
            Text(
                stringResource(R.string.elicitation_gmail_external_sender, reason.subject),
                style = ChatCardDefaults.detailStyle(),
            )
        is GmailApprovalReason.ExternalResults -> ExternalResults(reason.subjects)
        is GmailApprovalReason.Message -> Text(reason.text, style = ChatCardDefaults.detailStyle())
    }
}

@Composable
private fun GmailApprovalLogo(presentation: ConversationApprovalPresentation?) {
    if (presentation != null) {
        presentation.GmailProviderLogo()
    } else {
        OkouLogoTile(OkouSpace.section) {
            Icon(
                painterResource(UiR.drawable.okou_ic_mail),
                contentDescription = null,
                modifier = Modifier.size(OkouIconSize.partnerLogo),
            )
        }
    }
}

@Composable
private fun ExternalResults(subjects: List<String>) {
    var expanded by remember(subjects) { mutableStateOf(false) }
    val status =
        stringResource(if (expanded) UiR.string.okou_expanded else UiR.string.okou_collapsed)
    Column(verticalArrangement = Arrangement.spacedBy(OkouSpace.sm)) {
        Row(
            Modifier.fillMaxWidth()
                .heightIn(min = OkouControl.minimumTarget)
                .semantics { stateDescription = status }
                .clickable(role = Role.Button) { expanded = !expanded },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                stringResource(R.string.elicitation_gmail_external_results, subjects.size),
                Modifier.weight(1f),
                style = ChatCardDefaults.detailStyle(),
            )
            Icon(
                painterResource(UiR.drawable.okou_ic_expand_more),
                null,
                Modifier.size(OkouIconSize.inline).rotate(if (expanded) 180f else 0f),
            )
        }
        if (expanded)
            for (subject in subjects) Text(subject, style = ChatCardDefaults.detailStyle())
    }
}

@Composable
private fun gmailHeading(tool: String, prompt: String?): String? {
    if (prompt != null) {
        val question =
            if (prompt.startsWith("Allow okou-cli to use ")) prompt.replaceFirst("okou-cli", "Okou")
            else prompt
        val base = "Allow Okou to use $tool"
        val read = tool == "get_thread" || tool == "get_message"
        val standard =
            question == "$base?" ||
                (read && question == "$base for this email?") ||
                (tool == "get_thread" && question == "$base for this conversation?")
        if (!standard) return null
    }
    return when (tool) {
        "get_thread" -> stringResource(R.string.elicitation_gmail_ask_thread)
        "get_message" -> stringResource(R.string.elicitation_gmail_ask_email)
        "search_threads" -> stringResource(R.string.elicitation_gmail_ask_search)
        else -> gmailActionName(tool)
    }
}

@Composable
private fun ApprovalButton(
    label: String,
    enabled: Boolean,
    pending: Boolean,
    onClick: () -> Unit,
    primary: Boolean = false,
    menu: Boolean = false,
) {
    val submitting = stringResource(UiR.string.okou_action_submitting)
    OkouActionSurface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        enabled = enabled,
        treatment = if (primary) OkouActionTreatment.Primary else OkouActionTreatment.Outline,
        pending = pending,
    ) {
        // Reserve the label's width so submitting never switches the row to a column.
        Box(contentAlignment = Alignment.Center) {
            Row(
                Modifier.alpha(if (pending) 0f else 1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(OkouSpace.xs),
            ) {
                Text(label, Modifier.weight(1f, fill = false), textAlign = TextAlign.Center)
                if (menu) {
                    Icon(
                        painterResource(UiR.drawable.okou_ic_expand_more),
                        null,
                        Modifier.size(OkouIconSize.inline),
                    )
                }
            }
            if (pending) {
                OkouCircularProgressIndicator(
                    Modifier.size(OkouIconSize.inline).semantics { stateDescription = submitting },
                    strokeWidth = OkouSpace.two,
                )
            }
        }
    }
}

@Composable
internal fun WorkspaceApprovalButtons(
    approval: WorkspaceApproval,
    state: ElicitationCardState,
    enabled: Boolean,
    choose: (McpElicitationOption) -> Unit,
) {
    val submitting =
        if (state.pendingAction == ElicitationPendingAction.Submit)
            state.inlineDraft["approval_choice"]
        else null
    ChatCardActions(Modifier.fillMaxWidth(), horizontalGap = OkouSpace.sm) {
        ApprovalButton(
            label = approval.optionLabel(approval.deny),
            onClick = { choose(approval.deny) },
            enabled = enabled,
            pending = submitting == JsonPrimitive(approval.deny.value),
        )
        if (approval.persistent.isNotEmpty()) {
            var expanded by remember(approval) { mutableStateOf(false) }
            Box {
                ApprovalButton(
                    label = stringResource(R.string.elicitation_gmail_always),
                    onClick = { expanded = true },
                    enabled = enabled,
                    menu = true,
                    pending = approval.persistent.any { submitting == JsonPrimitive(it.value) },
                )
                WorkspaceMenu(
                    expanded = expanded && enabled,
                    close = { expanded = false },
                    items =
                        approval.persistent.map { option ->
                            WorkspaceMenuItem(
                                label = approval.optionLabel(option),
                                key = option.value,
                            ) {
                                expanded = false
                                choose(option)
                            }
                        },
                )
            }
        }
        ApprovalButton(
            label = approval.optionLabel(approval.allow),
            primary = true,
            onClick = { choose(approval.allow) },
            enabled = enabled,
            pending = submitting == JsonPrimitive(approval.allow.value),
        )
    }
}

@Composable
internal fun gmailActionName(tool: String?): String? =
    when (tool) {
        "create_draft" -> stringResource(R.string.elicitation_gmail_create_draft)
        "forward" -> stringResource(R.string.elicitation_gmail_forward)
        "send_message" -> stringResource(R.string.elicitation_gmail_send)
        "get_draft" -> stringResource(UiR.string.mail_review_read_draft)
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
        "ALLOW_ONCE" to "Allow once" -> stringResource(UiR.string.mail_review_allow_once)
        "DENY_ONCE" to "Don't allow" -> stringResource(R.string.elicitation_decline)
        "ALLOW_TOOL_ALWAYS" to "Always allow this tool" -> operation.persistentLabel()
        "ALLOW_RESOURCE_ALWAYS" to "Always allow for this email" ->
            if (operation.gmail) stringResource(R.string.elicitation_gmail_allow_this_email)
            else option.label
        "ALLOW_RESOURCE_ALWAYS" to "Always allow for this conversation" ->
            if (operation.gmail) stringResource(R.string.elicitation_gmail_allow_this_thread)
            else option.label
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
            stringResource(UiR.string.mail_review_allow_owner)
        "ALLOW_OWNER_ALWAYS" to "Always allow for these owners" ->
            stringResource(UiR.string.mail_review_allow_owners)
        else -> label
    }

@Composable
private fun WorkspaceAction.audienceLabel(single: Boolean): String? =
    when {
        gmail && name == "send_message" ->
            stringResource(
                if (single) UiR.string.mail_review_allow_recipient
                else UiR.string.mail_review_allow_recipients,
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
            "get_draft" -> return stringResource(UiR.string.mail_review_allow_draft)
            "get_thread" -> return stringResource(R.string.elicitation_gmail_allow_conversation)
            "get_message" -> return stringResource(R.string.elicitation_gmail_allow_email)
            "search_threads" -> return stringResource(R.string.elicitation_gmail_allow_search)
            "forward" -> return stringResource(R.string.elicitation_gmail_allow_forward)
            "send_message" -> return stringResource(UiR.string.mail_review_allow_any_recipient)
        }
    }
    val action = if (gmail) gmailActionName(name) ?: name else name
    return stringResource(R.string.elicitation_allow_action, action)
}
