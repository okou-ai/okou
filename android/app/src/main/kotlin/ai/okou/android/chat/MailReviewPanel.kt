package ai.okou.android.chat

import ai.okou.android.OkouConfirmationDialog
import ai.okou.android.R
import ai.okou.android.SettingsSheet
import ai.okou.android.api.generated.MailDraftBatchDraftsItem
import ai.okou.android.chat.MailDraftModel.BatchEntry
import ai.okou.android.chat.MailDraftModel.Entry
import ai.okou.android.chat.MailDraftModel.Error
import ai.okou.android.connectors.ConnectorMark
import ai.okou.android.connectors.ConnectorResult
import ai.okou.android.workspaceSearchFocusOutline
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

internal val LocalMailDrafts = staticCompositionLocalOf<MailDraftModel?> { null }

@Composable
private fun observeMailDrafts(
    model: MailDraftModel,
    ids: List<String>,
    reviewing: Boolean = false,
): Map<String, Entry> {
    val active = remember(model) { linkedSetOf<String>() }
    DisposableEffect(model) {
        onDispose {
            if (active.isNotEmpty()) {
                model.deactivate(active.toList())
                active.clear()
            }
        }
    }
    DisposableEffect(model, ids, reviewing) {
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
        onDispose {}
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
    DisposableEffect(model, id, reviewing) {
        model.activateBatch(id, reviewing)
        onDispose { model.deactivateBatch(id) }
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
    if (model == null) {
        unavailable()
        return
    }
    val batchLink = block.review as? MailReviewLink.Batch
    val batchEntry = batchLink?.let { observeMailBatch(model, it.id) }
    if (batchEntry?.unavailable == true) {
        unavailable()
        return
    }
    val entry =
        (block.review as? MailReviewLink.Single)?.let {
            observeMailDrafts(model, listOf(it.id))[it.id]
        }
    val batch = batchEntry?.batch
    val action = conversationLink(block.originalUrl)
    val enabled =
        action != null &&
            links != null &&
            (batchLink != null || entry?.draft?.status != MailDraftStatus.DELETED)
    val focus = remember { FocusRequester() }
    val keyboard = LocalInputModeManager.current.inputMode == InputMode.Keyboard
    LaunchedEffect(links?.restoreKey, enabled) {
        if (links?.restoreKey == focusKey) {
            if (keyboard) focus.requestFocus()
            links.restored()
        }
    }
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(16.dp)
    val provider = if (batchLink == null) entry?.draft?.provider else batch?.commonProvider
    val icons by model.icons.collectAsStateWithLifecycle()
    val icon = icons[provider]
    val title =
        if (batchLink != null) batch?.title ?: stringResource(R.string.mail_review_batch)
        else entry?.draft?.subjectLabel() ?: stringResource(R.string.mail_review_draft)
    Surface(modifier, shape = shape, border = BorderStroke(1.dp, colors.outlineVariant)) {
        Row(
            Modifier.fillMaxWidth()
                .heightIn(min = 60.dp)
                .clip(shape)
                .workspaceSearchFocusOutline(shape)
                .focusRequester(focus)
                .then(
                    if (enabled)
                        Modifier.clickable(role = Role.Button) {
                            checkNotNull(links).open(checkNotNull(action), focusKey)
                        }
                    else Modifier.focusable(),
                )
                .testTag("mail-review-card")
                .padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (icon == null) Icon(painterResource(R.drawable.ic_mail), null, Modifier.size(20.dp))
            else ConnectorMark(icon, 20.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                if (batchEntry == null && entry == null) {
                    ConversationActionSkeleton(block.review, "mail-review-skeleton")
                } else {
                    Text(
                        title,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    if (batch != null) {
                        val count = batch.drafts.size
                        val sent = batch.drafts.count { it.draftStatus == MailDraftStatus.SENT }
                        Text(
                            pluralStringResource(R.plurals.mail_review_email_count, count, count),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                        )
                        Text(
                            pluralStringResource(R.plurals.mail_review_progress, sent, sent, count),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                        )
                    } else if (batchLink != null) {
                        Text(
                            stringResource(R.string.chat_list_first_load_failed),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                        )
                    } else {
                        entry?.draft?.let { draft ->
                            val label =
                                when (draft.to.size) {
                                    0 ->
                                        if (
                                            draft.detailAvailable &&
                                                !draft.needsReconnect &&
                                                draft.cc.isEmpty() &&
                                                draft.bcc.isEmpty()
                                        )
                                            stringResource(R.string.mail_review_no_recipients)
                                        else null
                                    1 ->
                                        stringResource(
                                            R.string.mail_review_to_summary,
                                            draft.to[0],
                                        )
                                    else ->
                                        stringResource(
                                            R.string.mail_review_to_more,
                                            draft.to[0],
                                            draft.to.size - 1,
                                        )
                                }
                            if (label != null)
                                Text(
                                    label,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurfaceVariant,
                                )
                        }
                        MailDraftStatusText(entry)
                    }
                }
            }
            if (enabled) Icon(painterResource(R.drawable.ic_chevron_right), null)
        }
    }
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
    LaunchedEffect(review, batch != null, batchEntry?.unavailable) {
        if (batch != null) openedBatch = true
        else if (batchEntry?.unavailable == true && !openedBatch) (onUnavailable ?: dismiss)()
    }
    val ids =
        remember(review, batch) {
            if (batchLink == null) listOf(review.id)
            else batch?.drafts.orEmpty().filter { it.available }.map { it.mailDraftId }
        }
    val entries = observeMailDrafts(model, ids, reviewing = true)
    val batchScroll = rememberScrollState()
    var selected by remember(review) { mutableStateOf((review as? MailReviewLink.Single)?.id) }
    var returnRow by remember(review) { mutableStateOf<String?>(null) }
    val id = selected
    val member = batch?.drafts?.firstOrNull { it.mailDraftId == id }
    val entry = id?.let { if (it in ids) entries[it] else Entry(unavailable = true) }
    val draft = entry?.draft
    val effectiveStatus = member.effectiveStatus(draft)
    val batchAllowsWrite = member?.draftStatus?.isTerminal != true
    var deleteConfirmation by remember(id) { mutableStateOf<MailDraft?>(null) }
    var attachment by remember(id) { mutableStateOf<MailDraftAttachment?>(null) }
    var reconnect by remember(id) { mutableStateOf<MailDraft?>(null) }
    val title =
        if (id != null) stringResource(R.string.mail_review_draft)
        else batch?.title ?: stringResource(R.string.mail_review_batch)
    val detailBack =
        if (batchLink != null && id != null) {
            {
                returnRow = id
                selected = null
            }
        } else null
    SettingsSheet(
        title = title,
        onDismiss = dismiss,
        modifier = Modifier.testTag("mail-review-panel"),
        retainedScroll = batchScroll.takeIf { id == null },
        contentKey = id ?: review,
        fullScreenInShortWindow = true,
        onBack = detailBack,
        pinActions = true,
        actions = {
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                TextButton(onClick = dismiss) {
                    Text(stringResource(R.string.chat_feedback_dismiss))
                }
                if (batchAllowsWrite && entry?.showWriteActions == true && draft != null) {
                    TextButton(
                        onClick = { deleteConfirmation = draft },
                        enabled = entry.canDelete,
                    ) {
                        Text(stringResource(R.string.mail_review_delete))
                    }
                    Button(
                        onClick = { model.send(checkNotNull(id), draft) },
                        enabled = entry.canSend,
                    ) {
                        Text(stringResource(R.string.composer_send))
                    }
                }
            }
        },
    ) {
        if (id != null) {
            MailDraftDetails(
                model,
                id,
                entry,
                member,
                reconnect = {
                    model.authorization?.dismissAction()
                    reconnect = it
                },
                openAttachment = { attachment = it },
            )
        } else if (batch != null) {
            val sent = batch.drafts.count { it.draftStatus == MailDraftStatus.SENT }
            Text(
                pluralStringResource(R.plurals.mail_review_progress, sent, sent, batch.drafts.size),
            )
            for (member in batch.drafts) {
                val mailId = member.mailDraftId
                key(mailId) {
                    val item = entries[mailId]
                    val selectedRow = returnRow == mailId
                    val rowFocus = remember(mailId) { FocusRequester() }
                    val keyboard = LocalInputModeManager.current.inputMode == InputMode.Keyboard
                    if (selectedRow) {
                        LaunchedEffect(mailId) {
                            if (keyboard) rowFocus.requestFocus()
                            returnRow = null
                        }
                    }
                    Column(
                        Modifier.fillMaxWidth()
                            .focusRequester(rowFocus)
                            .then(
                                if (member.available)
                                    Modifier.clickable(role = Role.Button) {
                                        model.refreshOnReviewEntry(mailId)
                                        selected = mailId
                                    }
                                else Modifier.focusable(),
                            )
                            .testTag("mail-review-batch-row")
                            .heightIn(min = 48.dp)
                            .padding(vertical = 8.dp),
                    ) {
                        Text(
                            item?.draft?.subjectLabel()
                                ?: stringResource(R.string.mail_review_draft),
                        )
                        MailDraftStatusText(item, member)
                    }
                }
            }
        } else if (batchEntry?.failed == true) {
            Text(
                stringResource(
                    if (batchEntry.unavailable) R.string.conversation_action_unavailable_title
                    else R.string.chat_list_first_load_failed,
                ),
            )
        } else {
            ConversationActionSkeleton(review, "mail-review-batch-skeleton")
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
                confirmEnabled = batchAllowsWrite && entry?.canDelete == true && draft == reviewed,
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
    LaunchedEffect(reconnect, entry?.unavailable) {
        if (reconnect != null && entry?.unavailable == true) reconnect = null
    }
    val repair = reconnect
    val authorization = model.authorization
    if (id != null && repair != null && authorization != null && entry?.unavailable != true) {
        val slug = repair.provider.connectorSlug
        val connectionId = repair.reconnectConnectionId
        DisposableEffect(authorization, slug, connectionId) {
            authorization.dismissAction()
            authorization.setOpen(true, loadBrowse = false)
            authorization.select(slug)
            onDispose {
                authorization.dismissAction()
                authorization.setOpen(false)
            }
        }
        val auth by authorization.uiState.collectAsStateWithLifecycle()
        val result = auth.action
        val close = {
            reconnect = null
            model.refresh(id)
        }
        LaunchedEffect(result, slug, connectionId) {
            if (
                result?.result == ConnectorResult.Authorized &&
                    result.target.slug == slug &&
                    (connectionId == null || result.target.connectionId == connectionId)
            )
                close()
        }
        ConnectorAccountAuthorizationHost(authorization, slug, connectionId, close)
    }
}

@Composable
private fun MailDraftDetails(
    model: MailDraftModel,
    id: String,
    entry: Entry?,
    member: MailDraftBatchDraftsItem?,
    reconnect: (MailDraft) -> Unit,
    openAttachment: (MailDraftAttachment) -> Unit,
) {
    val draft = entry?.draft
    if (entry == null) {
        ConversationActionSkeleton(id, "mail-review-detail-skeleton")
        return
    }
    if (draft != null || entry.unavailable || member != null) MailDraftStatusText(entry, member)
    val error =
        when (entry.error) {
            Error.ReadFailed -> R.string.mail_review_read_failed
            Error.RateLimited -> R.string.mail_review_rate_limited
            Error.ReviewChanged -> R.string.mail_review_changed
            Error.WriteRejected -> R.string.mail_review_write_rejected
            Error.SendUnconfirmed -> R.string.mail_review_send_unconfirmed
            Error.DeleteUnconfirmed -> R.string.mail_review_delete_unconfirmed
            null -> null
        }
    val effectiveStatus = member.effectiveStatus(draft)
    val unconfirmed = entry.error == Error.SendUnconfirmed || entry.error == Error.DeleteUnconfirmed
    if (error != null && (!entry.unavailable || unconfirmed)) {
        Text(stringResource(error), color = MaterialTheme.colorScheme.error)
    }
    if (unconfirmed || (!entry.unavailable && effectiveStatus?.isInFlight == true)) {
        TextButton(onClick = { model.refresh(id) }) {
            Text(stringResource(R.string.mail_review_check_status))
        }
    }
    if (draft == null || effectiveStatus == MailDraftStatus.DELETED) return
    if (draft.needsReconnect && model.authorization != null) {
        Button(onClick = { reconnect(draft) }) {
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
    MailDetailField(R.string.mail_review_subject, draft.subjectLabel())
    if (!draft.detailAvailable || draft.needsReconnect) {
        Text(stringResource(R.string.mail_review_detail_unavailable))
        return
    }
    HorizontalDivider()
    MailDraftBody(model, id, draft)
    for (part in draft.attachments) {
        val enabled = part.partId != null
        Row(
            Modifier.fillMaxWidth()
                .then(if (enabled) Modifier.clickable { openAttachment(part) } else Modifier)
                .heightIn(min = 48.dp)
                .padding(vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(painterResource(attachmentIcon(part.contentType)), null, Modifier.size(20.dp))
            Column(Modifier.weight(1f)) {
                Text(part.filename)
                Text(
                    attachmentSummary(part.contentType, part.size),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (enabled) Icon(painterResource(R.drawable.ic_chevron_right), null)
        }
    }
}

private val MailDraftBatchDraftsItem.available: Boolean
    get() = provider != null && status != null

@Composable
private fun MailDraftStatusText(entry: Entry?, member: MailDraftBatchDraftsItem? = null) {
    val draft = entry?.draft
    val status = member.effectiveStatus(draft)
    val label =
        when {
            entry?.unavailable == true || member?.available == false ->
                R.string.mail_review_unavailable
            status == null ->
                if (entry == null) R.string.mail_review_loading
                else R.string.mail_review_read_failed
            status != MailDraftStatus.DELETED && draft?.needsReconnect == true ->
                R.string.mail_review_reconnect_required
            else ->
                when (status) {
                    MailDraftStatus.DRAFT -> R.string.mail_review_draft_status
                    MailDraftStatus.QUEUED -> R.string.mail_review_sending
                    MailDraftStatus.SENDING -> R.string.mail_review_sending
                    MailDraftStatus.SENT -> R.string.mail_review_sent
                    MailDraftStatus.DELETED -> R.string.mail_review_deleted
                }
        }
    Text(
        stringResource(label),
        style = MaterialTheme.typography.bodySmall,
        color =
            if (label == R.string.mail_review_reconnect_required) MaterialTheme.colorScheme.error
            else MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun MailDetailField(label: Int, value: String) {
    Column {
        Text(
            stringResource(label),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun MailDraft.subjectLabel(): String = subject.ifBlank {
    stringResource(R.string.mail_review_no_subject)
}
