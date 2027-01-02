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
import ai.okou.android.core.actioncards.R as CardsR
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
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.first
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

    val active: ApprovalReview?
        @Composable
        get() {
            val cards = LocalConversationActionCards.current ?: return null
            val state by cards.overlayState.collectAsStateWithLifecycle()
            return (state.active as? ApprovalReview)?.takeIf { it.threadId == interaction.threadId }
        }

    @Composable
    fun Sheet(
        target: ApprovalReview,
        onLink: ((ConversationLink, ConversationLinkSource) -> Unit)?,
    ) {
        key(target) { ApprovalReviewSheet(target, this, onLink) }
    }
}

internal val LocalApprovalReviewHost = compositionLocalOf<ApprovalReviewHost?> { null }

/** The conversation owns the review even when every transcript copy is recycled. */
internal class ApprovalReview(
    val action: ExternalConversationActionBlock.Approval,
    val threadId: String,
    val focusKey: String,
    model: ApprovalModel,
) : ConversationCardOverlay.Review() {
    val card = model.Card(action.id, action.threadId)
    private val reviewingPending = card.current.pending != null

    override fun open(): Boolean {
        card.mount()
        return true
    }

    override suspend fun awaitInvalidation(): Boolean {
        card.state.first { !canReview(it) }
        return true
    }

    fun canReview(state: ApprovalState): Boolean {
        val view = state.view ?: return state.canCheckStatus
        if (view.threadId != null && view.threadId != threadId) return false
        if (!allowNativeApproval(view.request.actionType)) return false
        val pending = state.pending ?: return !reviewingPending
        return pending.request.actionType != "connector.authorize" && pending.mailReview() == null
    }

    override fun onClosed() = card.unmount()

    override fun onDismissed() = card.unmount()
}

private fun ChatActionView.mailReview(): MailReviewLink? {
    if (request.actionType != "email.review") return null
    val draft = request.arguments?.draftId
    val batch = request.arguments?.batchId
    return when {
        draft != null && batch == null -> MailReviewLink.Single(draft)
        batch != null && draft == null -> MailReviewLink.Batch(batch)
        else -> null
    }
}

private val ApprovalState.errorNote
    get() =
        when (error) {
            ApprovalError.LoadFailed -> ActionStatusNote(UiR.string.chat_list_first_load_failed)
            ApprovalError.RefreshFailed ->
                ActionStatusNote(CardsR.string.conversation_action_check_failed)
            ApprovalError.Expired -> ActionStatusNote(R.string.chat_approval_expired)
            ApprovalError.Unavailable ->
                ActionStatusNote(CardsR.string.conversation_action_unavailable_title)
            ApprovalError.StatusUnknown -> ActionStatusNote(R.string.chat_approval_unavailable)
            ApprovalError.Changed -> ActionStatusNote(R.string.chat_approval_changed, error = true)
            ApprovalError.VerificationFailed ->
                ActionStatusNote(R.string.chat_approval_verification_failed, error = true)
            ApprovalError.NotSent -> ActionStatusNote(R.string.chat_approval_not_sent, error = true)
            ApprovalError.Unconfirmed ->
                ActionStatusNote(R.string.chat_approval_failed, error = true)
            null -> null
        }

private val ApprovalState.statusLabel
    get() =
        when (view?.status) {
            ChatActionViewStatus.APPROVED -> R.string.chat_approval_approved
            ChatActionViewStatus.DENIED -> R.string.chat_approval_denied
            ChatActionViewStatus.COMPLETED -> R.string.chat_approval_completed
            ChatActionViewStatus.CANCELLED -> R.string.chat_approval_cancelled
            ChatActionViewStatus.EXPIRED -> R.string.chat_approval_expired
            ChatActionViewStatus.PENDING -> null
            null -> R.string.chat_approval_loading
        }

internal val ApprovalState.statusIcon
    get() =
        when {
            error == ApprovalError.Unavailable -> UiR.drawable.okou_ic_circle_alert
            error == ApprovalError.Expired || view?.status == ChatActionViewStatus.EXPIRED ->
                UiR.drawable.okou_ic_hourglass
            view?.status == ChatActionViewStatus.APPROVED ||
                view?.status == ChatActionViewStatus.COMPLETED -> UiR.drawable.okou_ic_circle_check
            view?.status == ChatActionViewStatus.DENIED ||
                view?.status == ChatActionViewStatus.CANCELLED -> UiR.drawable.okou_ic_circle_x
            else -> UiR.drawable.okou_ic_shield_check
        }

@Composable
private fun ApprovalState.decisionLabel(): String =
    if (pending?.request?.actionType == "subscription.reset")
        stringResource(R.string.chat_approval_reset)
    else allowLabel(duration)

@Composable
private fun ApprovalModel.Card.observe(): ApprovalState {
    if (rememberDestinationResumed()) {
        DisposableEffect(this) {
            resume()
            onDispose { pause() }
        }
    }
    return state.collectAsStateWithLifecycle(current).value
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
        ApprovalCardContent(action, model, card, modifier, links, focusKey, unavailable)
    }
}

@Composable
private fun ApprovalCardContent(
    action: ExternalConversationActionBlock.Approval,
    model: ApprovalModel,
    card: ApprovalModel.Card,
    modifier: Modifier,
    links: ConversationLinkActions?,
    focusKey: String,
    unavailable: @Composable () -> Unit,
) {
    val state = card.observe()
    val view = state.view
    val pending = state.pending
    val busy = state.busy
    val error = state.errorNote
    if (view != null && !allowNativeApproval(view.request.actionType)) {
        ConversationRequestFallback(modifier) { unavailable() }
        return
    }
    val status = state.statusLabel
    val icon = state.statusIcon
    val description =
        when {
            error != null -> stringResource(error.labelRes)
            status == null -> view?.dialog?.description.orEmpty()
            view?.continued == true ->
                stringResource(status) + " · " + stringResource(R.string.chat_approval_queued)
            else -> stringResource(status)
        }
    pending?.mailReview()?.let { review ->
        VerifiedMailCard(action, review, links, focusKey, modifier, unavailable)
        return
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
    val cards = checkNotNull(LocalConversationActionCards.current)
    val host = LocalApprovalReviewHost.current
    fun canAct(): Boolean {
        val interaction = host?.interaction ?: return false
        return card.isCurrent(state) &&
            (view?.threadId == null || view.threadId == interaction.threadId) &&
            interaction.canAct()
    }

    fun open(focus: CardOverlayFocus) {
        val thread = host?.interaction?.threadId ?: return
        if (canAct()) focus.open(ApprovalReview(action, thread, focusKey, model))
    }
    val title = view?.dialog?.title ?: stringResource(R.string.chat_approval_title)
    val enabled = state.canInteract && host?.interaction?.threadId != null
    val summary = rememberCardOverlayFocus(cards, card, busy, enabled)
    val decisionLabel = state.decisionLabel()
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val details = stringResource(R.string.chat_approval_details)
        val quick =
            state.showInlineApproval &&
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
            contentModifier =
                Modifier.testTag("chat-action-card")
                    .then(summary.modifier)
                    .focusProperties { if (!enabled) canFocus = false }
                    .semantics { if (!enabled) disabled() },
            onOpen = if (enabled) ({ open(summary) }) else null,
            separateActions = quick,
        ) {
            if (quick) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.End,
                ) {
                    val detailFocus = rememberCardOverlayFocus(cards, card, busy, enabled)
                    OkouActionButton(
                        label = details,
                        modifier = detailFocus.modifier,
                        onClick = { open(detailFocus) },
                        enabled = enabled,
                        treatment = OkouActionTreatment.Text,
                    )
                    ApprovalDecisions(card, state, ::canAct, enabled = enabled)
                }
            } else if (view != null || state.canCheckStatus) {
                val action =
                    when {
                        state.canCheckStatus -> stringResource(R.string.chat_approval_check)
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
}

@Composable
private fun ApprovalDecisions(
    card: ApprovalModel.Card,
    state: ApprovalState,
    canAct: () -> Boolean,
    enabled: Boolean,
    onDecided: (() -> Unit)? = null,
) {
    val scope = rememberCoroutineScope()
    var submitting by remember { mutableStateOf<Boolean?>(null) }
    fun decide(allow: Boolean) {
        scope.launch {
            if (!canAct()) return@launch
            submitting = allow
            try {
                if (card.decide(state, allow)) onDecided?.invoke()
            } finally {
                submitting = null
            }
        }
    }
    if (onDecided != null && state.canDeny)
        OkouActionButton(
            label = stringResource(R.string.chat_approval_deny),
            onClick = { decide(false) },
            enabled = enabled,
            pending = submitting == false,
            treatment = OkouActionTreatment.Text,
        )
    ApprovalAllow(
        state.durations,
        state.duration,
        state.decisionLabel(),
        !enabled,
        submitting == true,
        { if (canAct()) card.selectDuration(state, it) },
        { decide(true) },
    )
}

@Composable
private fun ApprovalReviewSheet(
    target: ApprovalReview,
    host: ApprovalReviewHost,
    onLink: ((ConversationLink, ConversationLinkSource) -> Unit)?,
) {
    val cards = checkNotNull(LocalConversationActionCards.current)
    val card = target.card
    val state = card.observe()
    val view = state.view
    val pending = state.pending
    val error = state.errorNote
    val status = state.statusLabel
    val icon = state.statusIcon
    if (!target.canReview(state)) return
    fun canAct(): Boolean = card.isCurrent(state) && host.interaction.canActIn(target)

    fun close() {
        if (!card.current.busy) cards.closeOverlay(target)
    }
    ConversationApprovalSheet(
        title = stringResource(R.string.chat_approval_title),
        onDismiss = ::close,
        dismissible = !state.busy,
        feedback = host.feedback,
        footer =
            if (pending == null) null
            else {
                {
                    if (!state.canApprove) {
                        val link =
                            remember(target) {
                                ConversationLink.Web(target.action.originalUrl.toHttpUrl())
                            }
                        val open by rememberUpdatedState(onLink)
                        OkouActionButton(
                            label = stringResource(R.string.chat_approval_review),
                            enabled = open != null,
                            onClick = {
                                if (canAct())
                                    open?.invoke(
                                        link,
                                        ConversationLinkSource(target.focusKey, null),
                                    )
                            },
                        )
                    } else {
                        ConversationApprovalActions {
                            ApprovalDecisions(
                                card,
                                state,
                                ::canAct,
                                enabled = !state.busy,
                                onDecided = ::close,
                            )
                        }
                    }
                }
            },
    ) {
        if (error != null) {
            ConversationApprovalStatus(error)
        } else if (view == null) {
            Text(stringResource(R.string.chat_approval_loading))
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
        if (state.canCheckStatus) {
            OkouActionButton(
                label = stringResource(R.string.chat_approval_check),
                onClick = { if (canAct()) card.refresh() },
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
