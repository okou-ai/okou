package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.R
import ai.okou.android.SettingsMenuTrigger
import ai.okou.android.WorkspaceMenu
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.ApiTransport
import ai.okou.android.api.OkouJson
import ai.okou.android.api.generated.CanonicalApi
import ai.okou.android.api.generated.ChatActionDecision
import ai.okou.android.api.generated.ChatActionDecisionVariant1
import ai.okou.android.api.generated.ChatActionDecisionVariant1Choice
import ai.okou.android.api.generated.ChatActionDecisionVariant1Duration
import ai.okou.android.api.generated.ChatActionDecisionVariant2
import ai.okou.android.api.generated.ChatActionDecisionVariant2Choice
import ai.okou.android.api.generated.ChatActionView
import ai.okou.android.api.generated.ChatActionViewDialogConnectorTargetVariant1
import ai.okou.android.api.generated.ChatActionViewDialogConnectorTargetVariant2
import ai.okou.android.api.generated.ChatActionViewDialogGroupsItem
import ai.okou.android.api.generated.ChatActionViewStatus
import ai.okou.android.connectors.ConnectorMark
import ai.okou.android.connectors.ConnectorTarget
import ai.okou.android.connectors.ConnectorVisual
import ai.okou.android.connectors.ConnectorVisualMark
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.content.OkouApprovalSection
import ai.okou.android.designsystem.components.content.OkouApprovalSheet
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.connectors.R as ConnectorsR
import ai.okou.android.feature.remotedevices.R as RemoteR
import ai.okou.android.rememberDestinationResumed
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import okhttp3.HttpUrl.Companion.toHttpUrl

class ApprovalService(private val transport: ApiTransport, private val verify: suspend () -> Unit) {
    private val api = transport.createService<CanonicalApi>()

    internal suspend fun read(id: String): ChatActionView =
        transport.read(api) { getChatAction(it, id, "grouped") }

    internal suspend fun decide(
        view: ChatActionView,
        allow: Boolean,
        duration: String?,
    ): ChatActionView {
        val decision: ChatActionDecision =
            if (allow) {
                if (
                    view.request.actionType in
                        setOf("remote.access", "connector.account", "connector.permission")
                )
                    verify()
                ChatActionDecisionVariant1(
                    ChatActionDecisionVariant1Choice.APPROVE,
                    duration?.let {
                        OkouJson.decodeFromJsonElement<ChatActionDecisionVariant1Duration>(
                            JsonPrimitive(it),
                        )
                    },
                    reviewedPolicy =
                        if (view.request.actionType == "remote.access")
                            view.dialog.actions
                                .find { it.id == "approve" }
                                ?.durations
                                ?.joinToString(",")
                        else null,
                )
            } else ChatActionDecisionVariant2(ChatActionDecisionVariant2Choice.DENY)
        return OkouJson.decodeFromJsonElement(
            transport.write(api) { decideChatAction(it, view.actionId, decision) },
        )
    }
}

internal fun allowNativeApproval(actionType: String): Boolean =
    financialActions != null ||
        actionType !in setOf("bank.access", "wallet.approval", "wallet.connect")

@Composable
internal fun ApprovalCard(
    action: ExternalConversationActionBlock.Approval,
    service: ApprovalService,
    modifier: Modifier,
    links: ConversationLinkActions?,
    focusKey: String,
    unavailable: @Composable () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val browser = LocalUriHandler.current
    var current by remember(service, action) { mutableStateOf<ChatActionView?>(null) }
    var error by remember(service, action) { mutableStateOf<Int?>(null) }
    var busy by remember(service, action) { mutableStateOf(false) }
    var open by remember(service, action) { mutableStateOf(false) }
    var selected by remember(service, action) { mutableStateOf<String?>(null) }
    fun update(next: ChatActionView) {
        check(
            next.actionId == action.id &&
                (action.threadId == null ||
                    next.threadId == null ||
                    next.threadId == action.threadId),
        )
        current = next
        error = null
        val options = next.dialog.actions.find { it.id == "approve" }?.durations.orEmpty()
        selected = selected?.takeIf { it in options }
    }
    suspend fun refresh(onReturn: Boolean = false) {
        try {
            val next = service.read(action.id)
            if (onReturn && (busy || current?.status != ChatActionViewStatus.PENDING)) return
            update(next)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            if (onReturn && (busy || current?.status != ChatActionViewStatus.PENDING)) return
            current = null
            error = R.string.chat_approval_unavailable
        }
    }
    val resumed = rememberDestinationResumed()
    LaunchedEffect(action, service, resumed) {
        if (
            resumed && !busy && (current == null || current?.status == ChatActionViewStatus.PENDING)
        ) {
            error = null
            refresh(onReturn = current != null)
        }
    }
    val view = current
    if (view != null && !allowNativeApproval(view.request.actionType)) {
        unavailable()
        return
    }
    val status =
        when (view?.status) {
            ChatActionViewStatus.APPROVED -> R.string.chat_approval_approved
            ChatActionViewStatus.DENIED -> R.string.chat_approval_denied
            ChatActionViewStatus.COMPLETED -> R.string.chat_approval_completed
            ChatActionViewStatus.CANCELLED -> R.string.chat_approval_cancelled
            ChatActionViewStatus.EXPIRED -> R.string.chat_approval_expired
            ChatActionViewStatus.PENDING -> null
            null -> R.string.chat_approval_loading
        }
    val description =
        when {
            error != null -> stringResource(requireNotNull(error))
            status == null -> view?.dialog?.description.orEmpty()
            view?.continued == true ->
                stringResource(status) + " · " + stringResource(R.string.chat_approval_queued)
            else -> stringResource(status)
        }
    if (
        view?.request?.actionType == "email.review" && view.status == ChatActionViewStatus.PENDING
    ) {
        val args = view.request.arguments
        val draft = args?.draftId
        val batch = args?.batchId
        val review =
            when {
                draft != null && batch == null -> MailReviewLink.Single(draft)
                batch != null && draft == null -> MailReviewLink.Batch(batch)
                else -> null
            }
        if (review != null) {
            VerifiedMailCard(action, review, links, focusKey, modifier, unavailable)
            return
        }
    }
    if (
        view?.request?.actionType == "connector.authorize" &&
            view.status == ChatActionViewStatus.PENDING
    ) {
        val target =
            when (val verified = view.dialog.connectorTarget) {
                is ChatActionViewDialogConnectorTargetVariant1 ->
                    ConnectorTarget.Builtin(verified.connectorSlug)
                is ChatActionViewDialogConnectorTargetVariant2 ->
                    ConnectorTarget.Custom(verified.customConnectorId)
                null -> null
            }
        val loadVisual = LocalConversationActionCards.current?.confirmationVisual
        val visual =
            if (
                target != null &&
                    loadVisual != null &&
                    LocalDestinationInteractive.current
            ) {
                key(loadVisual, action, target) {
                    val source = remember { loadVisual(target) }
                    source.collectAsStateWithLifecycle(initialValue = null).value
                }
            } else null
        ApprovalSummary(
            modifier = modifier,
            visual = visual,
            connector = view.dialog.details.firstOrNull(),
            action = action,
            links = links,
            focusKey = focusKey,
        )
        return
    }
    val pending = view?.takeIf { it.status == ChatActionViewStatus.PENDING }
    val approve = pending?.dialog?.actions?.find { it.id == "approve" }
    val durations = approve?.durations.orEmpty()
    val duration = selected?.takeIf { it in durations } ?: durations.firstOrNull()
    fun decide(allow: Boolean) {
        if (busy || pending == null) return
        busy = true
        error = null
        scope.launch {
            try {
                update(service.decide(pending, allow, duration))
                open = false
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                refresh()
                if (current?.status == ChatActionViewStatus.PENDING) {
                    error =
                        if ((failure as? ApiFailure.Http)?.status == 409)
                            R.string.chat_approval_changed
                        else R.string.chat_approval_failed
                }
            } finally {
                busy = false
            }
        }
    }
    val allow: @Composable () -> Unit = {
        ApprovalAllow(
            durations,
            duration,
            pending?.request?.actionType == "subscription.reset",
            busy,
            { selected = it },
            { decide(true) },
        )
    }
    if (
        pending != null &&
            approve != null &&
            !pending.dialog.reviewRequired &&
            pending.dialog.groups.isNullOrEmpty() &&
            error == null
    ) {
        ConversationActionCard(
            title = null,
            titleText = pending.dialog.title,
            icon = UiR.drawable.okou_ic_shield_check,
            modifier = modifier,
            testTag = "chat-action-card",
            details = { Text(description, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        ) {
            Row(
                Modifier.fillMaxWidth().padding(top = OkouSpace.md),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.End,
            ) {
                OkouActionButton(
                    label = stringResource(R.string.chat_approval_details),
                    onClick = { open = true },
                    enabled = !busy,
                    treatment = OkouActionTreatment.Text,
                )
                allow()
            }
        }
    } else {
        ConversationApprovalCard(
            title = view?.dialog?.title ?: stringResource(R.string.chat_approval_title),
            icon = UiR.drawable.okou_ic_shield_check,
            status = description,
            testTag = "chat-action-card",
            modifier = modifier,
            onOpen = { open = true },
        )
    }
    if (!open) return
    OkouApprovalSheet(
        title = stringResource(R.string.chat_approval_title),
        closeLabel = stringResource(UiR.string.updates_close),
        onDismissRequest = { open = false },
        dismissible = !busy,
        footer =
            if (pending == null) null
            else {
                {
                    if (approve == null) {
                        OkouActionButton(
                            label = stringResource(R.string.chat_approval_review),
                            onClick = { browser.openUri(action.originalUrl) },
                        )
                    } else {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.End,
                        ) {
                            if (pending.dialog.actions.any { it.id == "deny" })
                                OkouActionButton(
                                    label = stringResource(R.string.chat_approval_deny),
                                    onClick = { decide(false) },
                                    enabled = !busy,
                                    treatment = OkouActionTreatment.Text,
                                )
                            allow()
                        }
                    }
                }
            },
    ) {
        view?.dialog?.let { dialog ->
            Column(verticalArrangement = Arrangement.spacedBy(OkouSpace.sm)) {
                Text(dialog.title, style = MaterialTheme.typography.titleMedium)
                Text(dialog.description, color = MaterialTheme.colorScheme.onSurfaceVariant)
                dialog.details.forEach { Text(it) }
            }
            dialog.groups?.forEach { ApprovalGroup(it) }
        }
        if (pending == null || error != null) Text(description)
        if (view == null && error != null) {
            OkouActionButton(
                label = stringResource(R.string.chat_approval_check),
                onClick = {
                    error = null
                    scope.launch { refresh() }
                },
            )
        }
    }
}

@Composable
private fun allowLabel(value: String?): String =
    when (value) {
        "1h" -> stringResource(UiR.string.okou_access_allow_hour)
        "24h" -> stringResource(UiR.string.okou_access_allow_day)
        "7d" -> stringResource(UiR.string.okou_access_allow_week)
        "14d" -> stringResource(RemoteR.string.computers_policy_allow_14d)
        "30d" -> stringResource(RemoteR.string.computers_policy_allow_30d)
        "always" -> stringResource(UiR.string.okou_access_allow_always)
        null -> stringResource(R.string.chat_approval_allow)
        else -> stringResource(R.string.chat_approval_allow) + " · " + value
    }

@Composable
private fun ApprovalAllow(
    options: List<String>,
    duration: String?,
    reset: Boolean,
    busy: Boolean,
    select: (String) -> Unit,
    submit: () -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        OkouActionButton(
            label =
                if (reset) stringResource(R.string.chat_approval_reset) else allowLabel(duration),
            onClick = submit,
            enabled = !busy,
            pending = busy,
            modifier = Modifier.weight(1f, fill = false),
        )
        if (options.size > 1) {
            Box {
                SettingsMenuTrigger(
                    enabled = !busy,
                    menu = { expanded, close ->
                        WorkspaceMenu(
                            expanded = expanded,
                            close = close,
                            items =
                                if (!expanded) emptyList()
                                else
                                    options.map { option ->
                                        WorkspaceMenuItem(
                                            allowLabel(option),
                                            selected = option == duration,
                                            key = option,
                                        ) {
                                            close()
                                            select(option)
                                        }
                                    },
                        )
                    },
                ) { trigger, open ->
                    IconButton(onClick = open, modifier = trigger, enabled = !busy) {
                        Icon(
                            painterResource(UiR.drawable.okou_ic_expand_more),
                            stringResource(UiR.string.access_duration),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ApprovalGroup(group: ChatActionViewDialogGroupsItem) {
    var expanded by remember(group) { mutableStateOf(group.previewCount > 0) }
    var more by remember(group) { mutableStateOf(false) }
    val count =
        if (group.previewCount <= 0) group.items.size
        else group.previewCount.coerceAtMost(group.items.size.toLong()).toInt()
    OkouApprovalSection {
        ApprovalRow(group.icon, group.title, group.description, expanded) { expanded = !expanded }
        if (expanded) {
            group.items.take(if (more) group.items.size else count).forEach { item ->
                ApprovalRow(item.icon, item.label, item.description)
            }
            if (count < group.items.size) {
                OkouActionButton(
                    label =
                        stringResource(
                            if (more) R.string.chat_approval_less else R.string.chat_approval_more,
                        ),
                    onClick = { more = !more },
                    treatment = OkouActionTreatment.Text,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun ApprovalRow(
    icon: String?,
    title: String,
    description: String?,
    expanded: Boolean = false,
    toggle: (() -> Unit)? = null,
) {
    val image =
        when (icon) {
            "connector" -> UiR.drawable.okou_ic_link
            "file" -> UiR.drawable.okou_ic_file
            "terminal",
            "server" -> UiR.drawable.okou_ic_terminal
            "monitor" -> UiR.drawable.okou_ic_computer
            "phone" -> UiR.drawable.okou_ic_smartphone
            "network" -> UiR.drawable.okou_ic_language
            else -> null
        }
    val click = if (toggle == null) Modifier else Modifier.clickable(onClick = toggle)
    Row(
        Modifier.fillMaxWidth().then(click).padding(OkouSpace.md),
        horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm),
    ) {
        if (image != null)
            Icon(
                painterResource(image),
                null,
                Modifier.size(OkouIconSize.inline),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        Column(Modifier.weight(1f)) {
            Text(
                title,
                style =
                    if (toggle == null) MaterialTheme.typography.bodyMedium
                    else MaterialTheme.typography.titleSmall,
            )
            if (description != null)
                Text(
                    description,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
        }
        if (toggle != null)
            Icon(
                painterResource(UiR.drawable.okou_ic_expand_more),
                stringResource(
                    if (expanded) R.string.chat_approval_less else R.string.chat_approval_more,
                ),
                Modifier.rotate(if (expanded) 180f else 0f),
            )
    }
}

@Composable
internal fun ApprovalSummary(
    action: ExternalConversationActionBlock.Approval,
    links: ConversationLinkActions?,
    focusKey: String,
    visual: ConnectorVisual?,
    modifier: Modifier = Modifier,
    status: String? = null,
    connector: String? = null,
) {
    val focus = remember { FocusRequester() }
    val keyboard = LocalInputModeManager.current.inputMode == InputMode.Keyboard
    val link = ConversationLink.Web(action.originalUrl.toHttpUrl())
    val enabled = status == null && links?.canOpen(link) == true
    LaunchedWhenInteractive(links?.restoreKey, enabled) {
        if (links?.restoreKey == focusKey) {
            if (enabled && keyboard) focus.requestFocus()
            links.restored()
        }
    }
    ConversationApprovalCard(
        title =
            stringResource(ConnectorsR.string.connector_connect) +
                (connector?.let { " · $it" } ?: ""),
        icon = UiR.drawable.okou_ic_link,
        leadingIcon =
            if (visual == null) null
            else {
                { ConnectorConfirmationLogo(visual) }
            },
        status = status ?: stringResource(ConnectorsR.string.connector_connect_button),
        testTag = "chat-action-card",
        modifier = modifier,
        focusRequester = focus,
        enabled = enabled,
        onOpen = { links?.open(link, focusKey) },
    )
}

@Composable
private fun ConnectorConfirmationLogo(visual: ConnectorVisual) {
    when (visual) {
        is ConnectorVisual.Custom -> ConnectorVisualMark(visual, OkouIconSize.inline)
        is ConnectorVisual.Brand ->
            ConnectorMark(visual.icon, OkouIconSize.inline) {
                Icon(
                    painterResource(UiR.drawable.okou_ic_link),
                    contentDescription = null,
                    modifier = Modifier.size(OkouIconSize.inline),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
    }
}
