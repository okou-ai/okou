package ai.okou.android.chat

import ai.okou.android.OkouConfirmationDialog
import ai.okou.android.R
import ai.okou.android.SettingsSheet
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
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
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

internal val LocalMailDrafts = staticCompositionLocalOf<MailDraftModel?> { null }

@Composable
private fun observeMailDrafts(
    model: MailDraftModel,
    ids: List<String>,
    reviewing: Boolean = false,
): List<Entry?> {
    DisposableEffect(model, ids, reviewing) {
        model.activate(ids, reviewing)
        onDispose { model.deactivate(ids) }
    }
    val entries =
        remember(model, ids) {
            model.state.map { state -> ids.map(state::get) }.distinctUntilChanged()
        }
    return entries.collectAsStateWithLifecycle(remember(ids) { List(ids.size) { null } }).value
}

@Composable
internal fun MailReviewCard(
    block: ConversationActionBlock.Mail,
    focusKey: String,
    links: ConversationLinkActions?,
    modifier: Modifier = Modifier,
) {
    val model = LocalMailDrafts.current ?: return
    val entries = observeMailDrafts(model, block.review.ids)
    val entry = entries.singleOrNull()
    val batch = block.review as? MailReviewLink.Batch
    val action = conversationLink(block.originalUrl)
    val enabled =
        action != null &&
            links != null &&
            (batch != null || entry?.draft?.status != MailDraftStatus.DELETED)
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
    val ready = entries.mapNotNull { it?.draft }
    val provider = ready.map(MailDraft::provider).distinct().singleOrNull()
    val icons by model.icons.collectAsStateWithLifecycle()
    val icon = icons[provider].takeIf { ready.size == entries.size }
    val title =
        if (batch != null) batch.title ?: stringResource(R.string.mail_review_batch)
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
                if (batch == null && entry == null) {
                    ConversationActionSkeleton(block.review, "mail-review-skeleton")
                } else {
                    Text(
                        title,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    if (batch != null) {
                        val count = batch.ids.size
                        val sent = ready.count { it.status == MailDraftStatus.SENT }
                        Text(
                            pluralStringResource(R.plurals.mail_review_email_count, count, count),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                        )
                        if (entries.any { it == null })
                            ConversationActionSkeleton(block.review, "mail-review-skeleton")
                        else
                            Text(
                                pluralStringResource(
                                    R.plurals.mail_review_progress,
                                    sent,
                                    sent,
                                    count,
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant,
                            )
                    } else {
                        entry?.draft?.let { draft ->
                            val label =
                                when (draft.to.size) {
                                    0 ->
                                        if (draft.cc.isEmpty() && draft.bcc.isEmpty())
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
internal fun MailReviewPanel(model: MailDraftModel, review: MailReviewLink, dismiss: () -> Unit) {
    val entries = observeMailDrafts(model, review.ids, reviewing = true)
    val batch = review as? MailReviewLink.Batch
    val batchScroll = rememberScrollState()
    var selected by remember(review) { mutableStateOf((review as? MailReviewLink.Single)?.id) }
    var returnRow by remember(review) { mutableStateOf<String?>(null) }
    val id = selected
    val entry = id?.let { entries[review.ids.indexOf(it)] }
    val draft = entry?.draft
    var deleteConfirmation by remember(id) { mutableStateOf<MailDraft?>(null) }
    var attachment by remember(id) { mutableStateOf<MailDraftAttachment?>(null) }
    var reconnect by remember(id) { mutableStateOf<MailDraft?>(null) }
    val title =
        if (id != null) stringResource(R.string.mail_review_draft)
        else batch?.title ?: stringResource(R.string.mail_review_batch)
    val detailBack =
        if (batch != null && id != null) {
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
                if (entry?.showWriteActions == true && draft != null) {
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
            MailDraftDetails(model, id, entry, { reconnect = it }, { attachment = it })
        } else {
            val sent = entries.count { it?.draft?.status == MailDraftStatus.SENT }
            Text(pluralStringResource(R.plurals.mail_review_progress, sent, sent, review.ids.size))
            for ((index, mailId) in review.ids.withIndex()) {
                val item = entries[index]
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
                        .clickable(role = Role.Button) {
                            model.refreshFailedRead(mailId)
                            selected = mailId
                        }
                        .testTag("mail-review-batch-row")
                        .heightIn(min = 48.dp)
                        .padding(vertical = 8.dp),
                ) {
                    Text(item?.draft?.subjectLabel() ?: stringResource(R.string.mail_review_draft))
                    MailDraftStatusText(item)
                }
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
                confirmEnabled = entry?.canDelete == true && draft == reviewed,
            ) {
                Text(stringResource(R.string.mail_review_delete_description))
            }
        }
    }
    if (
        id != null &&
            draft?.detailAvailable == true &&
            !draft.needsReconnect &&
            draft.status != MailDraftStatus.DELETED
    ) {
        attachment
            ?.takeIf { it in draft.attachments }
            ?.let {
                MailPartPreview(model, id, it) { attachment = null }
            }
    }
    val repair = reconnect
    val authorization = model.authorization
    if (id != null && repair != null && authorization != null) {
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
        LaunchedEffect(result) {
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
    reconnect: (MailDraft) -> Unit,
    openAttachment: (MailDraftAttachment) -> Unit,
) {
    val draft = entry?.draft
    if (entry == null) {
        ConversationActionSkeleton(id, "mail-review-detail-skeleton")
        return
    }
    if (draft != null || entry.unavailable) MailDraftStatusText(entry)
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
    if (error != null && !entry.unavailable) {
        Text(stringResource(error), color = MaterialTheme.colorScheme.error)
        if (entry.error == Error.SendUnconfirmed || entry.error == Error.DeleteUnconfirmed) {
            TextButton(onClick = { model.refresh(id) }) {
                Text(stringResource(R.string.mail_review_check_status))
            }
        }
    }
    if (draft == null || draft.status == MailDraftStatus.DELETED) return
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

@Composable
private fun MailDraftStatusText(entry: Entry?) {
    val draft = entry?.draft
    val label =
        when {
            entry == null -> R.string.mail_review_loading
            entry.unavailable -> R.string.mail_review_unavailable
            draft == null -> R.string.mail_review_read_failed
            draft.status != MailDraftStatus.DELETED && draft.needsReconnect ->
                R.string.mail_review_reconnect_required
            else ->
                when (draft.status) {
                    MailDraftStatus.DRAFT -> R.string.mail_review_draft_status
                    MailDraftStatus.SENDING -> R.string.mail_review_sending
                    MailDraftStatus.SENT -> R.string.mail_review_sent
                    MailDraftStatus.DELETED -> R.string.mail_review_deleted
                }
        }
    Text(
        stringResource(label),
        style = MaterialTheme.typography.bodySmall,
        color =
            if (draft?.needsReconnect == true) MaterialTheme.colorScheme.error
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
