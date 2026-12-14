package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouConfirmationDialog
import ai.okou.android.R
import ai.okou.android.SettingsRow
import ai.okou.android.SettingsSheet
import ai.okou.android.SettingsSheetBackPreview
import ai.okou.android.SettingsSheetFeedback
import ai.okou.android.api.generated.MailDraftBatch
import ai.okou.android.api.generated.MailDraftBatchDraftsItem
import ai.okou.android.api.generated.MailDraftBatchDraftsItemStatus
import ai.okou.android.chat.MailDraftModel.BatchEntry
import ai.okou.android.chat.MailDraftModel.Entry
import ai.okou.android.chat.MailDraftModel.Error
import ai.okou.android.connectors.ConnectorMark
import ai.okou.android.openMailLink
import ai.okou.android.openWebLink
import ai.okou.android.rememberDestinationActivated
import ai.okou.android.showFeedbackResult
import ai.okou.android.updateFocusOutline
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import androidx.annotation.StringRes
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch

internal val LocalMailDrafts = staticCompositionLocalOf<MailDraftModel?> { null }

private val MailPanelRowShape = RoundedCornerShape(12.dp)
private const val MailBatchPageSize = 20

@Composable
internal fun ObserveMailSwitches(model: MailDraftModel, reviewing: Boolean = false) {
    if (!rememberDestinationActivated(model)) return
    DisposableEffect(model) {
        model.mountSwitches()
        onDispose { model.unmountSwitches() }
    }
    if (!LocalDestinationInteractive.current) return
    LifecycleResumeEffect(model, reviewing) {
        model.observeSwitches(reviewing)
        onPauseOrDispose { model.stopObservingSwitches() }
    }
}

@Composable
internal fun MailBatchCapabilityPanel(model: MailDraftModel, id: String, dismiss: () -> Unit) {
    ObserveMailSwitches(model, reviewing = true)
    val capability by model.switches.collectAsStateWithLifecycle()
    SettingsSheet(
        title = stringResource(R.string.mail_review_batch),
        onDismiss = dismiss,
        showBack = true,
    ) {
        if (capability.failed) MailReviewNotice(R.string.chat_list_first_load_failed)
        else ConversationActionSkeleton(id, "mail-review-batch-skeleton")
    }
}

@Composable
private fun observeMailDrafts(
    model: MailDraftModel,
    ids: List<String>,
    reviewing: Boolean = false,
): Map<String, Entry> {
    val interactive = LocalDestinationInteractive.current
    val active = remember(model) { linkedSetOf<String>() }
    DisposableEffect(model) {
        onDispose {
            if (active.isNotEmpty()) {
                model.deactivate(active.toList())
                active.clear()
            }
        }
    }
    DisposableEffect(model, ids, reviewing, interactive) {
        if (interactive) {
            val target = ids.toSet()
            val removed = active.filter { it !in target }
            if (removed.isNotEmpty()) {
                active.removeAll(removed.toSet())
                model.deactivate(removed)
            }
            val added = ids.filter { active.add(it) }
            if (added.isNotEmpty()) {
                model.activate(added, reviewing)
            }
        }
        onDispose {}
    }
    var resumed by remember(model, ids, reviewing) { mutableStateOf(false) }
    LifecycleResumeEffect(model, ids, reviewing) {
        // A pause keeps mounted entries and their shared resources readable.
        if (resumed) model.resumeDrafts(ids)
        resumed = true
        onPauseOrDispose {}
    }
    val state = model.state.collectAsStateWithLifecycle()
    if (ids.isEmpty()) return emptyMap()
    val visible = remember(ids) { ids.toSet() }
    val entries by
        remember(state, visible) {
            derivedStateOf(structuralEqualityPolicy()) {
                state.value.filterKeys { it in visible }
            }
        }
    return entries
}

@Composable
private fun observeMailBatch(
    model: MailDraftModel,
    id: String,
    reviewing: Boolean = false,
): BatchEntry? {
    if (rememberDestinationActivated(model, id, reviewing)) {
        DisposableEffect(model, id, reviewing) {
            model.activateBatch(id, reviewing)
            onDispose { model.deactivateBatch(id) }
        }
    }
    var resumed by remember(model, id, reviewing) { mutableStateOf(false) }
    LifecycleResumeEffect(model, id, reviewing) {
        if (resumed) model.resumeBatch(id)
        resumed = true
        onPauseOrDispose {}
    }
    val batches = model.batches.collectAsStateWithLifecycle()
    val batch by
        remember(batches, id) {
            derivedStateOf(structuralEqualityPolicy()) { batches.value[id] }
        }
    return batch
}

@Composable
internal fun MailReviewCard(
    block: ConversationActionBlock.Mail,
    focusKey: String,
    links: ConversationLinkActions?,
    modifier: Modifier = Modifier,
    unavailable: @Composable () -> Unit,
) {
    val model = LocalMailDrafts.current
    if (model == null && !LocalConversationCardModelsPending.current) {
        unavailable()
        return
    }
    val batchLink = block.review as? MailReviewLink.Batch
    val single = block.review as? MailReviewLink.Single
    val entry =
        if (model != null && single != null) observeMailDrafts(model, listOf(single.id))[single.id]
        else null
    if (model != null && !entry?.draft?.bounces.isNullOrEmpty()) ObserveMailSwitches(model)
    val switches = model?.switches?.collectAsStateWithLifecycle()?.value
    val batchEnabled = switches?.batchEnabled
    val showBounces = switches?.bounceEnabled == true
    if (
        batchLink != null &&
            (batchEnabled == false || model?.isBatchUnavailable(batchLink.id) == true)
    ) {
        unavailable()
        return
    }
    val batchEntry =
        if (model != null && batchLink != null && batchEnabled == true) {
            observeMailBatch(model, batchLink.id)
        } else null
    if (batchEntry?.unavailable == true) {
        unavailable()
        return
    }
    val batch = batchEntry?.batch
    val switchFailed = batchLink != null && batchEnabled == null && switches?.failed == true
    val action = conversationLink(block.originalUrl)
    val enabled =
        model != null &&
            action != null &&
            links?.canOpen(action) == true &&
            if (batchLink != null) batchEnabled == true
            else entry?.unavailable != true && entry?.draft?.status != MailDraftStatus.DELETED
    val focus = remember { FocusRequester() }
    val keyboard = LocalInputModeManager.current.inputMode == InputMode.Keyboard
    LaunchedWhenInteractive(links?.restoreKey, enabled) {
        if (links?.restoreKey == focusKey) {
            if (keyboard) focus.requestFocus()
            links.restored()
        }
    }
    val colors = MaterialTheme.colorScheme
    val provider = if (batchLink == null) entry?.draft?.provider else batch?.commonProvider
    val icon = model?.icons?.collectAsStateWithLifecycle()?.value?.get(provider)
    val title =
        if (batchLink != null) batch?.title ?: stringResource(R.string.mail_review_batch)
        else entry?.draft?.subjectLabel() ?: stringResource(R.string.mail_review_draft)
    ConversationResourceCard(
        modifier,
        contentModifier = Modifier.focusRequester(focus).testTag("mail-review-card"),
        onClick =
            when {
                switchFailed -> model::retrySwitches
                enabled -> ({ checkNotNull(links).open(checkNotNull(action), focusKey) })
                else -> null
            },
    ) { cardContent ->
        ConversationResourceCardHeader(
            modifier = cardContent,
            leading = {
                if (icon == null)
                    Icon(painterResource(R.drawable.ic_mail), null, Modifier.size(20.dp))
                else ConnectorMark(icon, 20.dp)
            },
            trailing = {
                if (enabled) ConversationResourceCardTrailingIcon(R.drawable.ic_chevron_right)
            },
        ) {
            if (batchEntry == null && entry == null && !switchFailed) {
                ConversationActionSkeleton(block.review, "mail-review-skeleton")
            } else {
                ConversationResourceCardTitle(title)
                if (batch != null) {
                    val count = batch.drafts.size
                    Text(
                        pluralStringResource(R.plurals.mail_review_email_count, count, count),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                    MailBatchProgress(
                        batch,
                        MaterialTheme.typography.bodySmall,
                        showBounces,
                        onCard = true,
                    )
                } else if (batchLink != null) {
                    Text(
                        stringResource(R.string.chat_list_first_load_failed),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                } else {
                    entry?.draft?.let { draft ->
                        MailRecipientSummary(draft)
                    }
                    val status = mailDraftStatusLabel(entry, showBounces)
                    Text(
                        stringResource(status),
                        style = MaterialTheme.typography.bodySmall,
                        color =
                            if (mailDraftStatusIsError(status)) colors.error
                            else colors.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun MailBatchProgress(
    batch: MailDraftBatch,
    style: TextStyle,
    showBounces: Boolean,
    onCard: Boolean = false,
) {
    val count = batch.drafts.size
    val sent = batch.drafts.count { it.status == MailDraftBatchDraftsItemStatus.SENT }
    val queued = batch.drafts.count { it.status == MailDraftBatchDraftsItemStatus.QUEUED }
    val bounced = if (showBounces) batch.drafts.count { it.bounced == true } else 0
    val colors = MaterialTheme.colorScheme
    if (count == 1 && bounced == 1) {
        // In the panel the sole row already carries this status.
        if (onCard)
            Text(stringResource(R.string.mail_review_bounced), style = style, color = colors.error)
        return
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            pluralStringResource(R.plurals.mail_review_progress, sent, sent, count),
            style = style,
            color = colors.onSurfaceVariant,
        )
        if (queued > 0) {
            Text(
                if (queued == count) stringResource(R.string.mail_review_queued)
                else pluralStringResource(R.plurals.mail_review_queued_count, queued, queued),
                style = style,
                color = colors.onSurfaceVariant,
            )
        }
        if (bounced > 0) {
            Text(
                pluralStringResource(R.plurals.mail_review_bounced_count, bounced, bounced),
                style = style,
                color = colors.error,
            )
        }
    }
}

@Composable
private fun MailRecipientSummary(draft: MailDraft) {
    val recipients =
        if (draft.to.isNotEmpty()) listOf(R.string.mail_review_to to draft.to)
        else listOf(R.string.mail_review_cc to draft.cc, R.string.mail_review_bcc to draft.bcc)
    val labels = recipients.mapNotNull { (label, addresses) ->
        if (addresses.isEmpty()) return@mapNotNull null
        if (label == R.string.mail_review_to) {
            return@mapNotNull if (addresses.size == 1)
                stringResource(R.string.mail_review_to_summary, addresses.first())
            else stringResource(R.string.mail_review_to_more, addresses.first(), addresses.size - 1)
        }
        val field = stringResource(label)
        if (addresses.size == 1) {
            stringResource(R.string.mail_review_recipient_summary, field, addresses.first())
        } else {
            stringResource(
                R.string.mail_review_recipient_more,
                field,
                addresses.first(),
                addresses.size - 1,
            )
        }
    }
    val summary =
        if (labels.isNotEmpty()) labels.joinToString(" · ")
        else if (draft.detailAvailable && !draft.needsReconnect)
            stringResource(R.string.mail_review_no_recipients)
        else return
    Text(
        summary,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
internal fun MailReviewPanel(
    model: MailDraftModel,
    review: MailReviewLink,
    onUnavailable: (() -> Unit)? = null,
    dismiss: () -> Unit,
) {
    val batchLink = review as? MailReviewLink.Batch
    val batchEntry = batchLink?.let { observeMailBatch(model, it.id, reviewing = true) }
    val batch = batchEntry?.batch
    var openedBatch by remember(review) { mutableStateOf(batch != null) }
    LaunchedEffect(review, batch != null) {
        if (batch != null) openedBatch = true
    }
    LaunchedWhenInteractive(review, batch != null, batchEntry?.unavailable) {
        if (batch == null && batchEntry?.unavailable == true && !openedBatch)
            (onUnavailable ?: dismiss)()
    }
    val backFocus = remember { FocusRequester() }
    var selected by remember(review) { mutableStateOf((review as? MailReviewLink.Single)?.id) }
    var requestedPage by remember(review) { mutableStateOf(0) }
    val members = batch?.drafts.orEmpty()
    val pageCount = (members.size + MailBatchPageSize - 1) / MailBatchPageSize
    val page = requestedPage.coerceAtMost((pageCount - 1).coerceAtLeast(0))
    val pageStart = page * MailBatchPageSize
    val pageMembers =
        members.subList(pageStart, (pageStart + MailBatchPageSize).coerceAtMost(members.size))
    val batchScroll = key(page) { rememberScrollState() }
    var returnRow by remember(review) { mutableStateOf<String?>(null) }
    var focusedBatchOpen by remember(review) { mutableStateOf(false) }
    val id = selected
    val member = members.firstOrNull { it.mailDraftId == id }
    val ids =
        remember(review, pageMembers, member) {
            if (batchLink == null) listOf(review.id)
            else
                (pageMembers + listOfNotNull(member))
                    .filter { it.available }
                    .map { it.mailDraftId }
                    .distinct()
        }
    val entries = observeMailDrafts(model, ids, reviewing = true)
    val entry = id?.let { if (it in ids) entries[it] else Entry(unavailable = true) }
    val draft = entry?.draft
    if (batchLink != null || !draft?.bounces.isNullOrEmpty()) {
        ObserveMailSwitches(model, reviewing = true)
    }
    val switches by model.switches.collectAsStateWithLifecycle()
    val effectiveStatus = member.effectiveStatus(draft)
    val draftStatusAllowsWrite = effectiveStatus == MailDraftStatus.DRAFT
    var deleteConfirmation by remember(id) { mutableStateOf<MailDraft?>(null) }
    var attachment by remember(id) { mutableStateOf<MailDraftAttachment?>(null) }
    val reconnect by model.reconnect.collectAsStateWithLifecycle()
    val overlayBusy by
        remember(model) { model.overlayOccupiedByOtherOwner }
            .collectAsStateWithLifecycle(remember(model) { model.isOverlayOccupiedByOtherOwner() })
    val reconnectDraftId = id.takeUnless { entry?.unavailable == true }
    DisposableEffect(model, reconnectDraftId) {
        onDispose { reconnectDraftId?.let(model::hideReconnect) }
    }
    val title =
        when {
            id == null -> batch?.title ?: stringResource(R.string.mail_review_batch)
            effectiveStatus == MailDraftStatus.SENT ->
                stringResource(R.string.mail_review_sent_email)
            else -> stringResource(R.string.mail_review_draft)
        }
    val context = LocalContext.current
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val cannotOpenBrowser = stringResource(R.string.browser_unavailable)
    val cannotOpenMail = stringResource(R.string.mail_app_unavailable)
    val cannotOpenDialer = stringResource(R.string.mail_review_dialer_unavailable)
    val openLink: (String) -> Unit = { url ->
        val failure =
            when {
                url.startsWith("mailto:") ->
                    cannotOpenMail.takeUnless { openMailLink(context, url) }
                url.startsWith("tel:") ->
                    cannotOpenDialer.takeUnless { openMailDialer(context, url) }
                else -> cannotOpenBrowser.takeUnless { openWebLink(context, url) }
            }
        if (failure != null) {
            scope.launch { snackbar.showFeedbackResult(failure) }
        }
    }
    val detailBack =
        if (batchLink != null && id != null) {
            {
                if (model.closeReconnect(id)) {
                    returnRow = id
                    selected = null
                }
            }
        } else null
    val writeActions: (@Composable () -> Unit)? =
        if (id != null && draft != null && draftStatusAllowsWrite && entry.showWriteActions) {
            {
                FlowRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TextButton(
                        onClick = { deleteConfirmation = draft },
                        enabled = entry.canDelete,
                    ) {
                        Text(stringResource(R.string.mail_review_delete))
                    }
                    Button(onClick = { model.send(id, draft) }, enabled = entry.canSend) {
                        Text(stringResource(R.string.composer_send))
                    }
                }
            }
        } else null

    SettingsSheet(
        title = title,
        onDismiss = { if (id == null || model.closeReconnect(id)) dismiss() },
        modifier = Modifier.testTag("mail-review-panel"),
        actions = writeActions,
        pinActions = true,
        retainedScroll = batchScroll.takeIf { id == null },
        contentKey = id ?: review,
        showBack = true,
        onBack = detailBack,
        backFocus = backFocus,
        animateSize = true,
        navigationDepth = batchLink?.let { if (id == null) 0 else 1 },
        backPreview = batchLink?.let { SettingsSheetBackPreview(review.takeIf { id != null }) },
        feedback = SettingsSheetFeedback(snackbar),
    ) {
        if (batchLink != null && !focusedBatchOpen) {
            val inputMode = LocalInputModeManager.current
            LaunchedEffect(review) {
                focusedBatchOpen = true
                if (inputMode.inputMode == InputMode.Keyboard) backFocus.requestFocus()
            }
        }
        if (id != null) {
            val keyboard = LocalInputModeManager.current.inputMode == InputMode.Keyboard
            LaunchedEffect(id) { if (keyboard) backFocus.requestFocus() }
            MailDraftDetails(
                model,
                id,
                entry,
                member,
                showBounces = switches.bounceEnabled,
                reconnect = { model.openReconnect(id, it) },
                reconnectEnabled =
                    !overlayBusy && reconnect?.let { it.draftId == id && !it.presented } != false,
                openAttachment = { attachment = it },
                openLink = openLink,
            )
        } else {
            val pendingReturn = returnRow
            if (pendingReturn != null && pageMembers.none { it.mailDraftId == pendingReturn }) {
                val inputMode = LocalInputModeManager.current
                LaunchedEffect(pendingReturn) {
                    if (inputMode.inputMode == InputMode.Keyboard) backFocus.requestFocus()
                    returnRow = null
                }
            }
            if (batch != null) {
                MailBatchProgress(
                    batch,
                    MaterialTheme.typography.bodyMedium,
                    switches.bounceEnabled,
                )
                if (pageCount > 1) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = { requestedPage = page - 1 }, enabled = page > 0) {
                            Text(stringResource(R.string.mail_review_previous_page))
                        }
                        TextButton(
                            onClick = { requestedPage = page + 1 },
                            enabled = page + 1 < pageCount,
                        ) {
                            Text(stringResource(R.string.mail_review_next_page))
                        }
                    }
                    Text(
                        stringResource(R.string.mail_review_batch_page, page + 1, pageCount),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                for (member in pageMembers) {
                    val mailId = member.mailDraftId
                    key(mailId) {
                        val item = entries[mailId]
                        val available = member.available && item?.unavailable != true
                        val selectedRow = returnRow == mailId
                        val rowFocus = remember(mailId) { FocusRequester() }
                        val keyboard = LocalInputModeManager.current.inputMode == InputMode.Keyboard
                        if (selectedRow) {
                            LaunchedEffect(mailId) {
                                if (keyboard) rowFocus.requestFocus()
                                returnRow = null
                            }
                        }
                        val rowStatus = mailDraftStatusLabel(item, switches.bounceEnabled, member)
                        SettingsRow(
                            title =
                                item?.draft?.subjectLabel()
                                    ?: stringResource(R.string.mail_review_draft),
                            leading = {},
                            supportingText = stringResource(rowStatus),
                            supportingTextColor =
                                if (mailDraftStatusIsError(rowStatus))
                                    MaterialTheme.colorScheme.error
                                else Color.Unspecified,
                            modifier =
                                Modifier.clip(MailPanelRowShape)
                                    .testTag("mail-review-batch-row")
                                    .then(
                                        if (available) Modifier.focusRequester(rowFocus)
                                        else
                                            Modifier.updateFocusOutline(
                                                    MailPanelRowShape,
                                                    MaterialTheme.colorScheme.onSurface,
                                                    keyboardOnly = true,
                                                )
                                                .focusRequester(rowFocus)
                                                .focusable()
                                                .semantics(mergeDescendants = true) {},
                                    ),
                            onClick =
                                if (available) {
                                    {
                                        model.refreshOnReviewEntry(mailId)
                                        selected = mailId
                                    }
                                } else null,
                        )
                    }
                }
            } else if (batchEntry?.failed == true) {
                MailReviewNotice(
                    if (batchEntry.unavailable) R.string.conversation_action_unavailable_title
                    else R.string.chat_list_first_load_failed,
                )
            } else {
                ConversationActionSkeleton(review, "mail-review-batch-skeleton")
            }
        }
    }
    deleteConfirmation?.let { reviewed ->
        if (id != null) {
            OkouConfirmationDialog(
                title = stringResource(R.string.mail_review_delete_title),
                confirm = stringResource(R.string.mail_review_delete),
                onDismiss = { deleteConfirmation = null },
                onConfirm = {
                    deleteConfirmation = null
                    model.delete(id, reviewed)
                },
                destructive = true,
                confirmEnabled =
                    draftStatusAllowsWrite && entry?.canDelete == true && draft == reviewed,
            ) {
                Text(stringResource(R.string.mail_review_delete_description))
            }
        }
    }
    val previewAttachment = attachment?.takeIf {
        id != null &&
            draft?.detailAvailable == true &&
            !draft.needsReconnect &&
            effectiveStatus != MailDraftStatus.DELETED &&
            it in draft.attachments
    }
    LaunchedEffect(attachment, previewAttachment) {
        if (attachment != null && previewAttachment == null) attachment = null
    }
    if (id != null && draft != null && previewAttachment != null) {
        key(draft.gmailMessageId) {
            MailPartPreview(model, id, previewAttachment) { attachment = null }
        }
    }
}

@Composable
internal fun MailReconnectAuthorizationHost(model: MailDraftModel) {
    val authorization = model.authorization ?: return
    val reconnect by model.reconnect.collectAsStateWithLifecycle()
    val request = reconnect ?: return
    ConnectorAccountAuthorizationHost(
        authorization,
        request.slug,
        request.connectionId,
        close = {
            if (model.closeReconnect(request.draftId)) model.refresh(request.draftId)
        },
        presented = request.presented,
    )
}

@Composable
private fun MailDraftDetails(
    model: MailDraftModel,
    id: String,
    entry: Entry?,
    member: MailDraftBatchDraftsItem?,
    showBounces: Boolean,
    reconnect: (MailDraft) -> Unit,
    reconnectEnabled: Boolean,
    openAttachment: (MailDraftAttachment) -> Unit,
    openLink: (String) -> Unit,
) {
    val draft = entry?.draft
    val unavailable = entry?.unavailable == true
    val status = mailDraftStatusLabel(entry, showBounces, member)
    if (draft != null || unavailable || member != null) {
        MailReviewNotice(status, isError = mailDraftStatusIsError(status))
    }
    val problem = entry?.error
    val error =
        when (problem) {
            Error.ReadFailed -> R.string.mail_review_read_failed
            Error.RateLimited -> R.string.mail_review_rate_limited
            Error.SendTemporarilyRejected -> R.string.mail_review_send_temporarily_rejected
            Error.ReviewChanged -> R.string.mail_review_changed
            Error.WriteRejected -> R.string.mail_review_write_rejected
            Error.SendUnconfirmed -> R.string.mail_review_send_unconfirmed
            Error.DeleteUnconfirmed -> R.string.mail_review_delete_unconfirmed
            null -> null
        }
    val effectiveStatus = member.effectiveStatus(draft)
    val reconnectRequired = member.needsReconnect(draft)
    val unconfirmed = problem == Error.SendUnconfirmed || problem == Error.DeleteUnconfirmed
    if (error != null && (!unavailable || unconfirmed)) {
        MailReviewNotice(error, isError = problem == Error.WriteRejected)
    }
    if (
        !unavailable &&
            effectiveStatus == MailDraftStatus.QUEUED &&
            !unconfirmed &&
            !reconnectRequired
    ) {
        MailReviewNotice(R.string.mail_review_queued_detail)
    }
    if (unconfirmed || (!unavailable && effectiveStatus?.isInFlight == true)) {
        TextButton(onClick = { model.refresh(id) }) {
            Text(stringResource(R.string.mail_review_check_status))
        }
    }
    if (entry == null && effectiveStatus != MailDraftStatus.DELETED) {
        ConversationActionSkeleton(id, "mail-review-detail-skeleton")
    }
    if (draft == null || effectiveStatus == MailDraftStatus.DELETED) return
    if (reconnectRequired && model.authorization != null) {
        Button(onClick = { reconnect(draft) }, enabled = reconnectEnabled) {
            Text(stringResource(R.string.mail_review_reconnect))
        }
    }
    val provider =
        when (draft.provider) {
            MailDraftProvider.GMAIL -> R.string.mail_review_gmail
            MailDraftProvider.OUTLOOK -> R.string.mail_review_outlook
        }
    val from =
        draft.fromName?.takeIf { it.isNotBlank() }?.let { "$it <${draft.from}>" } ?: draft.from
    MailDetailField(R.string.mail_review_from, "$from · ${stringResource(provider)}")
    if (draft.to.isNotEmpty()) MailDetailField(R.string.mail_review_to, draft.to.joinToString(", "))
    if (draft.cc.isNotEmpty()) MailDetailField(R.string.mail_review_cc, draft.cc.joinToString(", "))
    if (draft.bcc.isNotEmpty())
        MailDetailField(R.string.mail_review_bcc, draft.bcc.joinToString(", "))
    if (status == R.string.mail_review_bounced) key(id) { MailBounceDetails(draft) }
    MailDetailField(R.string.mail_review_subject, draft.subjectLabel())
    val providerLink = effectiveStatus?.let { draft.providerReviewUrl(it) }
    if (providerLink != null) {
        TextButton(onClick = { openLink(providerLink.toString()) }) {
            Text(stringResource(R.string.mail_review_open_provider, stringResource(provider)))
        }
    }
    if (!draft.detailAvailable || reconnectRequired) {
        MailReviewNotice(
            if (effectiveStatus == MailDraftStatus.SENT)
                R.string.mail_review_sent_detail_unavailable
            else R.string.mail_review_detail_unavailable,
        )
        return
    }
    HorizontalDivider()
    MailDraftBody(model, id, draft, openLink)
    for (part in draft.attachments) {
        val clickable = part.partId != null
        val type = part.resolvedContentType()
        SettingsRow(
            title = part.filename,
            leading = { Icon(painterResource(attachmentIcon(type)), null) },
            supportingText = attachmentSummary(type, part.size),
            modifier =
                Modifier.clip(MailPanelRowShape)
                    .then(
                        if (clickable) Modifier else Modifier.semantics(mergeDescendants = true) {},
                    ),
            onClick = if (clickable) ({ openAttachment(part) }) else null,
        )
    }
}

private fun openMailDialer(context: Context, url: String): Boolean =
    try {
        context.startActivity(Intent(Intent.ACTION_DIAL, url.toUri()))
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }

private val MailDraftBatchDraftsItem.available: Boolean
    get() = provider != null && status != null

@StringRes
private fun mailDraftStatusLabel(
    entry: Entry?,
    showBounces: Boolean,
    member: MailDraftBatchDraftsItem? = null,
): Int {
    val draft = entry?.draft
    val status = member.effectiveStatus(draft)
    return when {
        entry?.unavailable == true || member?.available == false -> R.string.mail_review_unavailable
        entry?.writing == MailDraftModel.Write.Send -> R.string.mail_review_sending
        entry?.writing == MailDraftModel.Write.Delete -> R.string.mail_review_deleting
        status == null ->
            if (entry == null) R.string.mail_review_loading else R.string.mail_review_read_failed
        showBounces &&
            status == MailDraftStatus.SENT &&
            (member?.bounced == true || !draft?.bounces.isNullOrEmpty()) ->
            R.string.mail_review_bounced
        member.needsReconnect(draft) -> R.string.mail_review_reconnect_required
        else ->
            when (status) {
                MailDraftStatus.DRAFT -> R.string.mail_review_draft_status
                MailDraftStatus.QUEUED -> R.string.mail_review_queued
                MailDraftStatus.SENDING -> R.string.mail_review_sending
                MailDraftStatus.SENT -> R.string.mail_review_sent
                MailDraftStatus.DELETED -> R.string.mail_review_deleted
            }
    }
}

private fun mailDraftStatusIsError(@StringRes label: Int): Boolean =
    label == R.string.mail_review_bounced || label == R.string.mail_review_reconnect_required

@Composable
private fun MailReviewNotice(@StringRes label: Int, isError: Boolean = false) {
    Text(
        stringResource(label),
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.bodyMedium,
        color =
            if (isError) MaterialTheme.colorScheme.error
            else MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun MailDetailField(label: Int, value: String) {
    Column {
        Text(
            stringResource(label),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun MailDraft.subjectLabel(): String = subject.ifBlank {
    stringResource(R.string.mail_review_no_subject)
}
