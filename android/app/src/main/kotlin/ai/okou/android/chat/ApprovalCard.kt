package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.R
import ai.okou.android.SettingsSheet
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
import ai.okou.android.api.generated.ChatActionViewStatus
import ai.okou.android.connectors.ConnectorMark
import ai.okou.android.connectors.ConnectorTarget
import ai.okou.android.connectors.ConnectorVisual
import ai.okou.android.connectors.ConnectorVisualMark
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.feature.connectors.R as ConnectorsR
import ai.okou.android.rememberDestinationResumed
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import okhttp3.HttpUrl.Companion.toHttpUrl

class ApprovalService(private val transport: ApiTransport, private val verify: suspend () -> Unit) {
    private val api = transport.createService<CanonicalApi>()

    internal suspend fun read(id: String): ChatActionView =
        transport.read(api) { getChatAction(it, id) }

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
        selected = null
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
            ChatActionViewStatus.APPROVED ->
                if (view.continued) R.string.chat_approval_queued
                else R.string.chat_approval_approved
            ChatActionViewStatus.DENIED -> R.string.chat_approval_denied
            ChatActionViewStatus.COMPLETED -> R.string.chat_approval_completed
            ChatActionViewStatus.CANCELLED -> R.string.chat_approval_cancelled
            ChatActionViewStatus.EXPIRED -> R.string.chat_approval_expired
            ChatActionViewStatus.PENDING -> null
            null -> R.string.chat_approval_loading
        }
    val description =
        (error ?: status)?.let { stringResource(it) } ?: view?.dialog?.description.orEmpty()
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
    if (view?.request?.actionType == "connector.authorize") {
        val pending = view.status == ChatActionViewStatus.PENDING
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
                pending &&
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
            status = if (pending) null else description,
            action = action,
            links = links,
            focusKey = focusKey,
        )
        return
    }
    ConversationApprovalCard(
        title = view?.dialog?.title ?: stringResource(R.string.chat_approval_title),
        icon = UiR.drawable.okou_ic_shield_check,
        status = description,
        testTag = "chat-action-card",
        modifier = modifier,
        onOpen = { open = true },
    )
    if (!open) return
    SettingsSheet(
        title = view?.dialog?.title ?: stringResource(R.string.chat_approval_title),
        onDismiss = { open = false },
        dismissible = !busy,
    ) {
        Column(Modifier.fillMaxWidth()) {
            Text(description)
            view?.dialog?.details?.forEach { Text(it, Modifier.padding(vertical = 6.dp)) }
            if (view != null && view.status == ChatActionViewStatus.PENDING) {
                val approve = view.dialog.actions.find { it.id == "approve" }
                val durations = approve?.durations.orEmpty()
                val duration = selected ?: durations.firstOrNull()
                fun decide(allow: Boolean) {
                    if (busy) return
                    busy = true
                    error = null
                    scope.launch {
                        try {
                            update(service.decide(view, allow, duration))
                            open = false
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (failure: Exception) {
                            error =
                                if ((failure as? ApiFailure.Http)?.status == 409)
                                    R.string.chat_approval_changed
                                else R.string.chat_approval_failed
                            refresh()
                        } finally {
                            busy = false
                        }
                    }
                }
                if (approve == null) {
                    OkouActionButton(
                        label = stringResource(R.string.chat_approval_review),
                        onClick = { browser.openUri(action.originalUrl) },
                    )
                } else {
                    if (durations.size > 1)
                        durations.forEach { option ->
                            Row(
                                Modifier.fillMaxWidth().clickable(enabled = !busy) {
                                    selected = option
                                },
                            ) {
                                RadioButton(selected = option == duration, onClick = null)
                                Text(option, Modifier.padding(8.dp))
                            }
                        }
                    Row {
                        if (view.dialog.actions.any { it.id == "deny" })
                            OkouActionButton(
                                label = stringResource(R.string.chat_approval_deny),
                                onClick = { decide(false) },
                                enabled = !busy,
                                treatment = OkouActionTreatment.Text,
                            )
                        OkouActionButton(
                            label =
                                stringResource(R.string.chat_approval_allow) +
                                    (duration?.let { " · $it" } ?: ""),
                            onClick = { decide(true) },
                            enabled = !busy,
                        )
                    }
                }
            }
        }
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
        title = stringResource(ConnectorsR.string.connector_connect),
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
