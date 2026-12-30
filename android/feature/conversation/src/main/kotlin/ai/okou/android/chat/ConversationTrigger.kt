package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.conversation.R
import ai.okou.android.restoreFocusIfKeyboard
import ai.okou.android.workflowLabel
import androidx.annotation.DrawableRes
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow

private const val TriggerFocusPrefix = "trigger_source_"

fun triggerFocusKey(messageId: String) = TriggerFocusPrefix + messageId

fun triggerFocusMessage(key: String?): String? =
    key?.takeIf { it.startsWith(TriggerFocusPrefix) }?.removePrefix(TriggerFocusPrefix)

fun HistoryTriggerOrigin.destination(): ConversationLink? =
    when (this) {
        is HistoryTriggerOrigin.Workflow -> workflowId?.let { ConversationLink.Workflow(it) }
        is HistoryTriggerOrigin.Chat -> source.link()
        is HistoryTriggerOrigin.Integration -> source.sourceLink()
    }

@Composable
fun ConversationTriggerSource(
    messageId: String,
    origin: HistoryTriggerOrigin,
    links: ConversationLinkActions?,
) {
    val key = triggerFocusKey(messageId)
    val candidate = remember(origin) { origin.destination() }
    val destination = candidate?.takeIf {
        links != null && links.canOpen(it) && links.canOpenTrigger(it)
    }
    val (label, icon) =
        when (origin) {
            is HistoryTriggerOrigin.Workflow -> {
                val labelId =
                    when (origin.kind) {
                        WorkflowTriggerKind.Scheduled -> R.string.workflow_history_scheduled
                        WorkflowTriggerKind.Loop -> R.string.conversation_trigger_loop
                        WorkflowTriggerKind.Once -> R.string.conversation_trigger_once
                        WorkflowTriggerKind.Manual -> R.string.conversation_trigger_manual
                        WorkflowTriggerKind.Debug -> R.string.conversation_trigger_debug
                        WorkflowTriggerKind.Event -> R.string.conversation_trigger_event
                        WorkflowTriggerKind.Unknown ->
                            workflowLabel(
                                R.string.conversation_trigger_workflow,
                                R.string.conversation_trigger_skill,
                            )
                    }
                val iconId =
                    when (origin.kind) {
                        WorkflowTriggerKind.Scheduled,
                        WorkflowTriggerKind.Once -> UiR.drawable.okou_ic_event
                        WorkflowTriggerKind.Loop -> UiR.drawable.okou_ic_update
                        WorkflowTriggerKind.Manual,
                        WorkflowTriggerKind.Debug,
                        WorkflowTriggerKind.Event,
                        WorkflowTriggerKind.Unknown -> UiR.drawable.okou_ic_account_tree
                    }
                namedTrigger(stringResource(labelId), origin.name) to iconId
            }
            is HistoryTriggerOrigin.Chat -> {
                val title =
                    origin.title?.takeIf { it.isNotBlank() }
                        ?: stringResource(UiR.string.composer_new)
                if (origin.source.eventId != null)
                    stringResource(R.string.conversation_fork_from, title) to
                        R.drawable.okou_ic_fork_right
                else
                    namedTrigger(stringResource(R.string.conversation_trigger_chat), title) to
                        UiR.drawable.okou_ic_chat_bubble
            }
            is HistoryTriggerOrigin.Integration -> {
                val source = origin.source
                if (source.kind == "mcp") {
                    namedTrigger(
                        stringResource(R.string.conversation_trigger_external, "MCP"),
                        source.clientName,
                    ) to UiR.drawable.okou_ic_extension
                } else {
                    val name = source.displayName()
                    val label =
                        if (name == null)
                            stringResource(R.string.conversation_trigger_external_unknown)
                        else stringResource(R.string.conversation_trigger_external, name)
                    label to (source.mark()?.icon ?: UiR.drawable.okou_ic_chat_bubble)
                }
            }
        }
    val tinted = (origin as? HistoryTriggerOrigin.Integration)?.source?.mark()?.tinted ?: true
    val navigable = destination != null && links != null
    val currentNavigable by rememberUpdatedState(navigable)
    val inputMode = LocalInputModeManager.current
    val focus = remember(key) { FocusRequester() }
    var focused by remember(key) { mutableStateOf(false) }
    var heldNavigableFocus by remember(key) { mutableStateOf(false) }
    val restore = links?.restoreKey == key
    if (navigable) {
        ConversationTextAction(
            onClick = { links.open(destination, key) },
            modifier =
                Modifier.testTag(key).focusRequester(focus).onFocusChanged {
                    if (currentNavigable) {
                        focused = it.isFocused
                        heldNavigableFocus = it.isFocused
                    }
                },
            role = Role.Button,
            endAligned = true,
        ) { foreground ->
            TriggerSourceLabel(
                icon,
                tinted,
                label,
                foreground,
                opens =
                    if (origin is HistoryTriggerOrigin.Integration) UiR.drawable.okou_ic_open_in_new
                    else UiR.drawable.okou_ic_chevron_right,
            )
        }
    } else {
        val staticFocus =
            if (restore || focused || heldNavigableFocus) Modifier.focusable() else Modifier
        TriggerSourceLabel(
            icon,
            tinted,
            label,
            MaterialTheme.colorScheme.onSurfaceVariant,
            opens = null,
            modifier =
                Modifier.testTag(key)
                    .focusRequester(focus)
                    .onFocusChanged { if (!currentNavigable) focused = it.isFocused }
                    .then(staticFocus),
        )
    }
    if (restore) {
        LaunchedWhenInteractive(key) {
            if (focus.restoreFocusIfKeyboard(inputMode)) links.restored()
        }
    }
    LaunchedEffect(key, navigable) {
        if (navigable) heldNavigableFocus = false
    }
    LaunchedWhenInteractive(key, navigable, heldNavigableFocus) {
        if (!navigable && heldNavigableFocus) {
            if (!restore) focus.restoreFocusIfKeyboard(inputMode)
            heldNavigableFocus = false
        }
    }
}

private data class SourceMark(@DrawableRes val icon: Int, val tinted: Boolean = false)

/**
 * The app a message came from, as iOS `UserMessageAnnotation` marks it: in the app's own colors,
 * except the single-color GitHub and Slack marks, which take the label's color.
 */
private fun ChatResourceOrigin.External.mark(): SourceMark? =
    when (kind) {
        "slack" -> SourceMark(R.drawable.okou_message_source_slack, tinted = true)
        "github" -> SourceMark(R.drawable.okou_message_source_github, tinted = true)
        "discord" -> SourceMark(R.drawable.okou_message_source_discord)
        "wechat" -> SourceMark(R.drawable.okou_message_source_wechat)
        "feishu",
        "lark" -> SourceMark(R.drawable.okou_message_source_feishu)
        "teams" -> SourceMark(R.drawable.okou_message_source_teams)
        "telegram" -> SourceMark(R.drawable.okou_message_source_telegram)
        // The same kind carries WhatsApp, which has no mark of its own.
        "agentphone" ->
            if (isWhatsApp()) null else SourceMark(R.drawable.okou_message_source_agentphone)
        else -> null
    }

/** iOS `UserMessageAnnotation.label`: a caption that says where the message came from. */
@Composable
private fun TriggerSourceLabel(
    @DrawableRes icon: Int,
    tinted: Boolean,
    label: String,
    foreground: Color,
    @DrawableRes opens: Int?,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier.padding(horizontal = OkouSpace.six, vertical = OkouSpace.xs),
        horizontalArrangement = Arrangement.spacedBy(OkouSpace.six, Alignment.End),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painterResource(icon),
            null,
            Modifier.size(OkouIconSize.reference),
            tint = if (tinted) foreground else Color.Unspecified,
        )
        SingleLineTriggerText(
            label,
            MaterialTheme.typography.labelMedium,
            foreground,
            Modifier.weight(1f, fill = false),
        )
        if (opens != null)
            Icon(
                painterResource(opens),
                null,
                Modifier.size(OkouIconSize.accessory),
                tint = foreground,
            )
    }
}

@Composable
private fun namedTrigger(label: String, title: String?): String =
    if (title.isNullOrBlank()) label else stringResource(UiR.string.okou_metadata, label, title)

@Composable
internal fun ConversationTriggerBody(
    original: String,
    template: HistoryTriggerTemplate?,
    style: TextStyle,
    color: Color,
    wrap: Boolean,
) {
    val localized =
        when (template) {
            HistoryTriggerTemplate.Scheduled -> R.string.conversation_trigger_body_scheduled
            HistoryTriggerTemplate.Loop -> R.string.conversation_trigger_body_loop
            HistoryTriggerTemplate.Once -> R.string.conversation_trigger_body_once
            HistoryTriggerTemplate.Manual -> R.string.conversation_trigger_body_manual
            HistoryTriggerTemplate.Debug -> R.string.conversation_trigger_body_debug
            HistoryTriggerTemplate.Webhook -> R.string.conversation_trigger_body_webhook
            HistoryTriggerTemplate.GoogleMeet -> R.string.conversation_trigger_body_meet
            HistoryTriggerTemplate.ChatCompleted ->
                R.string.conversation_trigger_body_chat_completed
            HistoryTriggerTemplate.ChatFailed -> R.string.conversation_trigger_body_chat_failed
            HistoryTriggerTemplate.ChatCancelled ->
                R.string.conversation_trigger_body_chat_cancelled
            null -> null
        }
    val text = localized?.let { stringResource(it) } ?: original
    if (wrap) Text(text, style = style, color = color)
    else SingleLineTriggerText(text, style, color)
}

@Composable
private fun SingleLineTriggerText(
    value: String,
    style: TextStyle,
    color: Color,
    modifier: Modifier = Modifier,
) {
    val line = remember(value) { value.replace("\r\n", " ").replace('\n', ' ').replace('\r', ' ') }
    val fullText =
        if (line == value) Modifier
        else Modifier.clearAndSetSemantics { text = AnnotatedString(value) }
    Text(
        line,
        modifier.then(fullText),
        style = style,
        color = color,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}
