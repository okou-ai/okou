package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.R
import ai.okou.android.SettingsMenuTrigger
import ai.okou.android.SettingsSheetFeedback
import ai.okou.android.WorkspaceMenu
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.api.generated.ChatActionView
import ai.okou.android.api.generated.ChatActionViewDialogConnectorTargetVariant1
import ai.okou.android.api.generated.ChatActionViewDialogConnectorTargetVariant2
import ai.okou.android.api.generated.ChatActionViewDialogGroupsItem
import ai.okou.android.api.generated.ChatActionViewStatus
import ai.okou.android.connectors.ConnectorMark
import ai.okou.android.connectors.ConnectorPermissionCatalog
import ai.okou.android.connectors.ConnectorTarget
import ai.okou.android.connectors.ConnectorVisual
import ai.okou.android.connectors.ConnectorVisualMark
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.content.ChatCardDefaults
import ai.okou.android.designsystem.components.content.OkouApprovalSection
import ai.okou.android.designsystem.components.content.OkouApprovalStatusRow
import ai.okou.android.designsystem.components.content.OkouApprovalTone
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.connectors.R as ConnectorsR
import ai.okou.android.feature.remotedevices.R as RemoteR
import ai.okou.android.rememberDestinationResumed
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrl

internal fun allowNativeApproval(actionType: String): Boolean =
    financialActions != null ||
        actionType !in setOf("bank.access", "wallet.approval", "wallet.connect")

internal class ApprovalReviewHost(
    val interaction: ConversationInteraction,
    snackbar: SnackbarHostState,
) {
    val feedback =
        SettingsSheetFeedback(
            snackbar,
            modifier = Modifier.testTag("conversation_feedback"),
            manageTimeout = false,
        )
    var activeSheet by mutableStateOf<Any?>(null)
}

internal val LocalApprovalReviewHost = compositionLocalOf<ApprovalReviewHost?> { null }

private enum class ApprovalControl {
    Inline,
    Approve,
    Deny,
}

@Composable
internal fun ApprovalCard(
    action: ExternalConversationActionBlock.Approval,
    model: ApprovalModel,
    modifier: Modifier,
    links: ConversationLinkActions?,
    focusKey: String,
    unavailable: @Composable () -> Unit,
) {
    key(model, action, focusKey) {
        val card = remember { model.Card(action.id, action.threadId) }
        DisposableEffect(card) {
            card.mount()
            onDispose { card.unmount() }
        }
        if (rememberDestinationResumed()) {
            DisposableEffect(card) {
                card.resume()
                onDispose { card.pause() }
            }
        }
        ApprovalCardContent(action, card, modifier, links, focusKey, unavailable)
    }
}

@Composable
private fun ApprovalCardContent(
    action: ExternalConversationActionBlock.Approval,
    card: ApprovalModel.Card,
    modifier: Modifier,
    links: ConversationLinkActions?,
    focusKey: String,
    unavailable: @Composable () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var openSheet by remember { mutableStateOf<Any?>(null) }
    val sheet = openSheet
    val state = card.state.collectAsStateWithLifecycle(card.current).value
    val view = state.view
    val pending = state.pending
    val busy = state.busy
    val error =
        when (state.error) {
            ApprovalError.Unavailable -> R.string.chat_approval_unavailable
            ApprovalError.Changed -> R.string.chat_approval_changed
            ApprovalError.Failed -> R.string.chat_approval_failed
            null -> null
        }
    if (view != null && !allowNativeApproval(view.request.actionType)) {
        ConversationRequestFallback(modifier) { unavailable() }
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
    val icon =
        when (view?.status) {
            ChatActionViewStatus.APPROVED,
            ChatActionViewStatus.COMPLETED -> UiR.drawable.okou_ic_circle_check
            ChatActionViewStatus.DENIED,
            ChatActionViewStatus.CANCELLED -> UiR.drawable.okou_ic_circle_x
            ChatActionViewStatus.EXPIRED -> UiR.drawable.okou_ic_hourglass
            else -> UiR.drawable.okou_ic_shield_check
        }
    val description =
        when {
            error != null -> stringResource(error)
            status == null -> view?.dialog?.description.orEmpty()
            view?.continued == true ->
                stringResource(status) + " · " + stringResource(R.string.chat_approval_queued)
            else -> stringResource(status)
        }
    if (pending?.request?.actionType == "email.review") {
        val args = pending.request.arguments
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
    if (pending?.request?.actionType == "connector.authorize") {
        val target =
            when (val verified = pending.dialog.connectorTarget) {
                is ChatActionViewDialogConnectorTargetVariant1 ->
                    ConnectorTarget.Builtin(verified.connectorSlug)
                is ChatActionViewDialogConnectorTargetVariant2 ->
                    ConnectorTarget.Custom(verified.customConnectorId)
                null -> null
            }
        val loadVisual = LocalConversationActionCards.current?.confirmationVisual
        val visual =
            if (target != null && loadVisual != null && LocalDestinationInteractive.current) {
                key(loadVisual, action, target) {
                    val source = remember { loadVisual(target) }
                    source.collectAsStateWithLifecycle(initialValue = null).value
                }
            } else null
        ApprovalSummary(
            modifier = modifier,
            visual = visual,
            connector = pending.dialog.details.firstOrNull(),
            action = action,
            links = links,
            focusKey = focusKey,
        )
        return
    }
    val host = LocalApprovalReviewHost.current
    var submitting by remember { mutableStateOf<ApprovalControl?>(null) }
    fun canAct(): Boolean {
        if (sheet !== openSheet || !card.isCurrent(state)) return false
        val interaction = host?.interaction ?: return true
        return (pending?.threadId == null || pending.threadId == interaction.threadId) &&
            interaction.canAct()
    }

    fun decide(control: ApprovalControl) {
        scope.launch {
            if (!canAct()) return@launch
            submitting = control
            try {
                if (card.decide(state, allow = control != ApprovalControl.Deny)) openSheet = null
            } finally {
                submitting = null
            }
        }
    }
    val decisionLabel =
        if (pending?.request?.actionType == "subscription.reset")
            stringResource(R.string.chat_approval_reset)
        else allowLabel(state.duration)
    val allow: @Composable (ApprovalControl) -> Unit = { control ->
        ApprovalAllow(
            state.durations,
            state.duration,
            decisionLabel,
            busy,
            submitting == control,
            { if (canAct()) card.selectDuration(state, it) },
            { decide(control) },
        )
    }
    val title = view?.dialog?.title ?: stringResource(R.string.chat_approval_title)
    val canQuickApprove =
        pending != null &&
            state.canApprove &&
            !pending.dialog.reviewRequired &&
            pending.dialog.groups.isNullOrEmpty() &&
            error == null
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val details = stringResource(R.string.chat_approval_details)
        val quick =
            canQuickApprove &&
                quickApprovalFits(
                    constraints.maxWidth,
                    title,
                    description,
                    details,
                    decisionLabel,
                    state.durations.size > 1,
                )
        ConversationRequestCard(
            title = title,
            icon = icon,
            detail = description,
            contentModifier = Modifier.testTag("chat-action-card"),
            onOpen =
                if (busy || (view == null && error == null)) null
                else {
                    { openSheet = Any() }
                },
            separateActions = quick,
        ) {
            if (quick) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.End,
                ) {
                    OkouActionButton(
                        label = details,
                        onClick = { openSheet = Any() },
                        enabled = !busy,
                        treatment = OkouActionTreatment.Text,
                    )
                    allow(ApprovalControl.Inline)
                }
            } else if (view != null || error != null) {
                val action =
                    when {
                        error != null -> stringResource(R.string.chat_approval_check)
                        pending != null -> stringResource(R.string.chat_approval_review)
                        else -> details
                    }
                Text(
                    action,
                    style = ChatCardDefaults.detailStyle(),
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
    if (sheet == null) return
    val reviewHost =
        if (pending != null && !state.canApprove)
            host?.takeIf {
                pending.threadId == null || pending.threadId == it.interaction.threadId
            }
        else null
    if (reviewHost != null) {
        // The modal covers the transcript, so only this sheet should display its Snackbar.
        DisposableEffect(reviewHost, sheet) {
            reviewHost.activeSheet = sheet
            onDispose {
                if (reviewHost.activeSheet === sheet) reviewHost.activeSheet = null
            }
        }
    }
    ConversationApprovalSheet(
        title = stringResource(R.string.chat_approval_title),
        onDismiss = { if (openSheet === sheet) openSheet = null },
        dismissible = !busy,
        feedback = reviewHost?.feedback?.takeIf { reviewHost.activeSheet === sheet },
        footer =
            if (pending == null) null
            else {
                {
                    if (!state.canApprove) {
                        val link =
                            remember(action) {
                                ConversationLink.Web(action.originalUrl.toHttpUrl())
                            }
                        val target by rememberUpdatedState(links?.takeIf { it.canOpen(link) })
                        OkouActionButton(
                            label = stringResource(R.string.chat_approval_review),
                            enabled = reviewHost != null && target != null,
                            onClick = {
                                if (canAct() && reviewHost?.activeSheet === sheet)
                                    target?.open(link, focusKey)
                            },
                        )
                    } else {
                        ConversationApprovalActions {
                            if (state.canDeny)
                                OkouActionButton(
                                    label = stringResource(R.string.chat_approval_deny),
                                    onClick = { decide(ApprovalControl.Deny) },
                                    enabled = !busy,
                                    pending = submitting == ApprovalControl.Deny,
                                    treatment = OkouActionTreatment.Text,
                                )
                            allow(ApprovalControl.Approve)
                        }
                    }
                }
            },
    ) {
        if (error != null) {
            OkouApprovalStatusRow(
                description,
                UiR.drawable.okou_ic_circle_alert,
                tone = OkouApprovalTone.Destructive,
            )
        } else if (view == null) {
            Text(description)
        }
        if (view != null) {
            val dialog = view.dialog
            val groups = dialog.groups.orEmpty()
            val items =
                if (view.request.actionType == "connector.permission")
                    view.request.arguments?.items.orEmpty()
                else emptyList()
            val single = items.singleOrNull()?.takeIf { groups.none { it.icon == "connector" } }
            ApprovalHeader(view, single?.connectorSlug, single?.permission)
            if (status != null) {
                OkouApprovalSection {
                    val success =
                        view.status == ChatActionViewStatus.APPROVED ||
                            view.status == ChatActionViewStatus.COMPLETED
                    OkouApprovalStatusRow(
                        stringResource(status),
                        icon,
                        tone = if (success) OkouApprovalTone.Success else OkouApprovalTone.Muted,
                    )
                    if (view.continued)
                        OkouApprovalStatusRow(
                            stringResource(R.string.chat_approval_queued),
                            UiR.drawable.okou_ic_hourglass,
                        )
                }
            }
            dialog.details.forEach { Text(it) }
            groups.forEach { group ->
                val catalog =
                    if (group.icon == "connector" && items.any { it.connectorSlug == group.title })
                        permissionCatalog(group.title)
                    else null
                ApprovalGroup(group, catalog)
            }
        }
        if (view == null && error != null) {
            OkouActionButton(
                label = stringResource(R.string.chat_approval_check),
                onClick = card::refresh,
            )
        }
    }
}

/** Never put a one-tap decision below an ellipsis or a clipped duration. */
@Composable
private fun quickApprovalFits(
    widthPx: Int,
    title: String,
    description: String,
    details: String,
    allow: String,
    durationMenu: Boolean,
): Boolean {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    // The header rounds each inset, icon and Row gap separately, including the chevron inset.
    val available = widthPx - with(density) { OkouSpace.lg.roundToPx() * 2 }
    val textWidth =
        with(density) {
            available -
                OkouIconSize.inline.roundToPx() * 2 -
                ChatCardDefaults.glyphGap.roundToPx() * 2 -
                ChatCardDefaults.trailingIconInset.roundToPx()
        }
    val buttonStyle = ChatCardDefaults.detailStyle().copy(fontWeight = FontWeight.Medium)
    fun fits(text: String, style: TextStyle, lines: Int): Boolean {
        // Match the actual summary. A single ellipsized line can still fit its layout bounds.
        val layout =
            measurer.measure(
                text,
                style,
                maxLines = lines,
                overflow = TextOverflow.Ellipsis,
                constraints = Constraints(maxWidth = textWidth.coerceAtLeast(0)),
            )
        return !layout.hasVisualOverflow && !layout.isLineEllipsized(layout.lineCount - 1)
    }
    fun buttonWidth(text: String): Int =
        with(density) {
            maxOf(
                ButtonDefaults.MinWidth.roundToPx(),
                measurer.measure(text, buttonStyle).size.width + OkouSpace.md.roundToPx() * 2,
            )
        }
    val menu = if (durationMenu) with(density) { OkouControl.minimumTarget.roundToPx() } else 0
    return fits(title, ChatCardDefaults.titleStyle(), 1) &&
        fits(description, ChatCardDefaults.detailStyle(), ChatCardDefaults.detailLines()) &&
        buttonWidth(details) + buttonWidth(allow) + menu <= available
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
    decisionLabel: String,
    busy: Boolean,
    submitting: Boolean,
    select: (String) -> Unit,
    submit: () -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        OkouActionButton(
            label = decisionLabel,
            onClick = submit,
            enabled = !busy,
            pending = submitting,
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
private fun ApprovalHeader(view: ChatActionView, slug: String?, permission: String?) {
    val catalog = permissionCatalog(slug)
    val explanation = permission?.let { catalog?.description(it) }
    val dialog = view.dialog
    Column(verticalArrangement = Arrangement.spacedBy(OkouSpace.sm)) {
        if (catalog != null && explanation != null) {
            Text(catalog.label, style = MaterialTheme.typography.titleMedium)
            Text(explanation)
            Text(
                dialog.title,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            Text(dialog.title, style = MaterialTheme.typography.titleMedium)
        }
        Text(dialog.description, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun permissionCatalog(slug: String?): ConnectorPermissionCatalog? {
    val load = LocalConversationActionCards.current?.permissionCatalog
    if (
        slug == null ||
            !isValidConnectorSlug(slug) ||
            load == null ||
            !LocalDestinationInteractive.current
    )
        return null
    return key(load, slug) {
        val source = remember { load(slug) }
        source.collectAsStateWithLifecycle(initialValue = null).value
    }
}

@Composable
private fun ApprovalGroup(
    group: ChatActionViewDialogGroupsItem,
    catalog: ConnectorPermissionCatalog?,
) {
    var expanded by remember(group) { mutableStateOf(group.previewCount > 0) }
    var more by remember(group) { mutableStateOf(false) }
    val count =
        if (group.previewCount <= 0) group.items.size
        else group.previewCount.coerceAtMost(group.items.size.toLong()).toInt()
    OkouApprovalSection {
        ApprovalRow(group.icon, catalog?.label ?: group.title, group.description, expanded) {
            expanded = !expanded
        }
        if (expanded) {
            group.items.take(if (more) group.items.size else count).forEach { item ->
                val explanation = catalog?.description(item.label)
                if (item.description == null && explanation != null) {
                    ApprovalRow(item.icon, explanation, item.label)
                } else {
                    ApprovalRow(item.icon, item.label, item.description)
                }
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
    ConversationRequestCard(
        title = stringResource(ConnectorsR.string.connector_connect),
        icon = UiR.drawable.okou_ic_link,
        detail = connector.orEmpty(),
        leading =
            if (visual == null) null
            else {
                { ConnectorConfirmationLogo(visual) }
            },
        modifier = modifier,
        contentModifier = Modifier.testTag("chat-action-card").focusRequester(focus),
        onOpen =
            if (enabled) {
                { links.open(link, focusKey) }
            } else null,
    ) {
        Text(
            status ?: stringResource(ConnectorsR.string.connector_connect_button),
            style = ChatCardDefaults.detailStyle(),
            color =
                if (enabled) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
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
