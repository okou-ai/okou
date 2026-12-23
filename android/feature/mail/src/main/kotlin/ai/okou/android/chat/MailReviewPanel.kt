package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouConfirmationDialog
import ai.okou.android.OkouFilterChip
import ai.okou.android.OkouFormFooter
import ai.okou.android.SettingsDivider
import ai.okou.android.SettingsGroup
import ai.okou.android.SettingsRow
import ai.okou.android.SettingsSheet
import ai.okou.android.SettingsSheetFeedback
import ai.okou.android.WorkspaceMenu
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.chat.MailDraftModel.BatchEntry
import ai.okou.android.chat.MailDraftModel.BatchMemberReview
import ai.okou.android.chat.MailDraftModel.Entry
import ai.okou.android.chat.MailDraftModel.Error
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.content.OkouApprovalDetailRow
import ai.okou.android.designsystem.components.content.OkouApprovalLinkRow
import ai.okou.android.designsystem.components.content.OkouApprovalSection
import ai.okou.android.designsystem.components.listsandrows.OkouListDefaults
import ai.okou.android.designsystem.components.listsandrows.OkouSectionHeader
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.mail.R as MailR
import ai.okou.android.okouFormFooterAllowance
import ai.okou.android.openMailLink
import ai.okou.android.openWebLink
import ai.okou.android.rememberDestinationActivated
import ai.okou.android.rememberDestinationResumed
import ai.okou.android.retainLivePageContent
import ai.okou.android.showFeedbackResult
import ai.okou.android.updateFocusOutline
import ai.okou.android.web.LocalAuthenticatedWebOpener
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.triStateToggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionState
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TriStateCheckbox
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch

private val MailPanelRowShape = RoundedCornerShape(12.dp)
private val MailBatchTileSize = 40.dp
private const val MailBatchPageSize = 20
private const val MailBatchConfirmPreviewLimit = 3

private data class MailReviewPage(val draftId: String?)

@Composable
private fun observeMailDrafts(
    model: MailDraftModel,
    ids: List<String>,
    reviewing: Boolean = false,
): Map<String, Entry> {
    val resumedNow = rememberDestinationResumed()
    val active = remember(model) { linkedSetOf<String>() }
    DisposableEffect(model) {
        onDispose {
            if (active.isNotEmpty()) {
                model.deactivate(active.toList())
                active.clear()
            }
        }
    }
    DisposableEffect(model, ids, reviewing, resumedNow) {
        if (resumedNow) {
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
    val resumedIds = remember(model) { linkedSetOf<String>() }
    val currentIds by rememberUpdatedState(ids)
    var isResumed by remember(model) { mutableStateOf(false) }
    var pausedBefore by remember(model) { mutableStateOf(false) }
    if (LocalDestinationInteractive.current) {
        LifecycleResumeEffect(model) {
            // A pause keeps mounted entries and their shared resources readable while stopping
            // reads.
            isResumed = true
            val refresh = pausedBefore
            pausedBefore = false
            val added = currentIds.filter { resumedIds.add(it) }
            if (added.isNotEmpty()) {
                model.observeDraftsResumed(added, refresh = refresh)
            }
            onPauseOrDispose {
                isResumed = false
                pausedBefore = true
                if (resumedIds.isNotEmpty()) {
                    model.pauseDrafts(resumedIds.toList())
                    resumedIds.clear()
                }
            }
        }
    }
    DisposableEffect(model, ids, isResumed) {
        if (isResumed) {
            val target = ids.toSet()
            val removed = resumedIds.filter { it !in target }
            if (removed.isNotEmpty()) {
                resumedIds.removeAll(removed.toSet())
                model.pauseDrafts(removed)
            }
            val added = ids.filter { resumedIds.add(it) }
            if (added.isNotEmpty()) {
                model.observeDraftsResumed(added, refresh = false)
            }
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
    if (rememberDestinationActivated(model, id, reviewing)) {
        DisposableEffect(model, id, reviewing) {
            model.activateBatch(id, reviewing)
            onDispose { model.deactivateBatch(id) }
        }
    }
    var resumed by remember(model, id, reviewing) { mutableStateOf(false) }
    if (LocalDestinationInteractive.current) {
        LifecycleResumeEffect(model, id, reviewing) {
            model.observeBatchResumed(id, refresh = resumed)
            resumed = true
            onPauseOrDispose { model.pauseBatch(id) }
        }
    }
    val batches = model.batches.collectAsStateWithLifecycle()
    val batch by
        remember(batches, id) {
            derivedStateOf(structuralEqualityPolicy()) { batches.value[id] }
        }
    return batch
}

@Composable
fun MailReviewCard(
    review: MailReviewLink,
    model: MailDraftModel?,
    canOpen: Boolean,
    onOpen: () -> Unit,
    focusKey: String,
    restoreFocusKey: String?,
    onFocusRestored: () -> Unit,
    modifier: Modifier = Modifier,
    renderProviderMark: (@Composable (MailProviderMark, Dp) -> Unit)? = null,
    unavailable: @Composable () -> Unit,
) {
    if (model == null && !LocalConversationCardModelsPending.current) {
        unavailable()
        return
    }
    val batchLink = review as? MailReviewLink.Batch
    val single = review as? MailReviewLink.Single
    val entry =
        if (model != null && single != null) observeMailDrafts(model, listOf(single.id))[single.id]
        else null
    val retrying =
        if (model != null && single != null) {
            val retryingIds = model.retrying.collectAsStateWithLifecycle()
            val checkingIds = model.checking.collectAsStateWithLifecycle()
            val isRetrying by
                remember(retryingIds, checkingIds, single.id) {
                    derivedStateOf {
                        single.id in retryingIds.value || single.id in checkingIds.value
                    }
                }
            isRetrying
        } else false
    val timeoutId =
        if (single != null && entry?.error == Error.GmailReadTimeout) single.id else null
    if (batchLink != null && model?.isBatchUnavailable(batchLink.id) == true) {
        unavailable()
        return
    }
    val batchEntry =
        if (model != null && batchLink != null) {
            observeMailBatch(model, batchLink.id)
        } else null
    if (batchEntry?.unavailable == true) {
        unavailable()
        return
    }
    val batch = batchEntry?.batch
    val enabled =
        model != null &&
            canOpen &&
            (batchLink != null ||
                (entry?.unavailable != true && entry?.draft?.status != MailDraftStatus.DELETED))
    val focus = remember { FocusRequester() }
    val keyboard = LocalInputModeManager.current.inputMode == InputMode.Keyboard
    LaunchedWhenInteractive(restoreFocusKey, enabled) {
        if (restoreFocusKey == focusKey) {
            if (keyboard) focus.requestFocus()
            onFocusRestored()
        }
    }
    val colors = MaterialTheme.colorScheme
    val provider = if (batchLink == null) entry?.draft?.provider else batch?.commonProvider
    val icon = model?.icons?.collectAsStateWithLifecycle()?.value?.get(provider)
    val title =
        if (batchLink != null) batch?.title ?: stringResource(MailR.string.mail_review_batch)
        else
            entry?.draft?.subjectLabel()
                ?: stringResource(
                    if (timeoutId != null) MailR.string.mail_review_load_failed
                    else MailR.string.mail_review_draft,
                )
    ConversationResourceCard(
        modifier,
        contentModifier = Modifier.focusRequester(focus).testTag("mail-review-card"),
        onClick = if (enabled) onOpen else null,
        headerOnly = timeoutId != null,
    ) { cardContent ->
        val header: @Composable () -> Unit = {
            ConversationResourceCardHeader(
                modifier = cardContent,
                leading = {
                    if (batchLink != null) {
                        // iOS `MailBatchHeader`: the provider logo on a 40 dp `OkouLogoTile`, a
                        // quiet neutral tile with a hairline whose corner is 27 % of its size.
                        val shape = RoundedCornerShape(MailBatchTileSize * 0.27f)
                        Box(
                            Modifier.size(MailBatchTileSize)
                                .background(LocalOkouColors.current.fillHover, shape)
                                .border(OkouSpace.hairline, colors.outlineVariant, shape),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (icon != null && renderProviderMark != null) {
                                renderProviderMark(icon, OkouIconSize.partnerLogo)
                            } else {
                                Icon(
                                    painterResource(UiR.drawable.okou_ic_mail),
                                    null,
                                    Modifier.size(OkouIconSize.standard),
                                    tint = colors.onSurfaceVariant,
                                )
                            }
                        }
                    } else {
                        // iOS `ChatCardHeader`: a 16 dp glyph in supporting grey, no tile.
                        Icon(
                            painterResource(UiR.drawable.okou_ic_mail),
                            null,
                            Modifier.size(OkouIconSize.inline),
                            tint = colors.onSurfaceVariant,
                        )
                    }
                },
                trailing = {
                    // iOS: a 16 dp chevron in supporting grey.
                    if (enabled)
                        ConversationResourceCardTrailingIcon(
                            UiR.drawable.okou_ic_chevron_right,
                            OkouIconSize.inline,
                        )
                },
            ) {
                if (batchEntry == null && entry == null) {
                    ConversationActionSkeleton(
                        review,
                        "mail-review-skeleton",
                        loadingLabel = MailR.string.mail_review_loading,
                        topPadding = 0.dp,
                        lineStyle = MaterialTheme.typography.bodyMedium,
                    )
                } else if (batch != null) {
                    MailBatchCardSummary(batch)
                } else {
                    ConversationResourceCardTitle(title)
                    if (batchLink != null) {
                        Text(
                            stringResource(MailR.string.mail_review_batch_read_failed),
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.onSurfaceVariant,
                        )
                    } else if (timeoutId != null) {
                        entry?.draft?.let { draft -> MailRecipientSummary(draft) }
                        Text(
                            stringResource(
                                if (retrying) MailR.string.mail_review_loading
                                else MailR.string.mail_review_gmail_timeout,
                            ),
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.onSurfaceVariant,
                        )
                    } else {
                        entry?.draft?.let { draft -> MailRecipientSummary(draft) }
                        // As iOS `ChatCardHeader`, every detail line keeps the one supporting
                        // style (Bounced too); the review panel carries the status colour.
                        Text(
                            stringResource(mailDraftStatusLabel(entry)),
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.onSurfaceVariant,
                        )
                    }
                }
            }
        }
        if (timeoutId != null && model != null && entry != null) {
            Column(Modifier.fillMaxWidth()) {
                header()
                Row(
                    Modifier.fillMaxWidth()
                        .padding(start = OkouSpace.md, end = OkouSpace.md, bottom = OkouSpace.sm),
                    horizontalArrangement = Arrangement.Start,
                ) {
                    // As iOS: the timed-out card's Try again is the filled compact primary.
                    OkouActionButton(
                        label = stringResource(UiR.string.okou_retry),
                        onClick = { model.retryTimedOutDraft(timeoutId) },
                        enabled = !retrying && !entry.busy,
                        pending = retrying || entry.busy,
                        modifier = Modifier.testTag("mail-review-timeout-retry"),
                    )
                }
            }
        } else {
            header()
        }
    }
}

@Composable
private fun MailBatchCardSummary(batch: MailDraftBatch) {
    val count = batch.drafts.size
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalArrangement = Arrangement.spacedBy(2.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.padding(end = 12.dp)) { ConversationResourceCardTitle(batch.title) }
        val allDrafts =
            count > 0 &&
                batch.drafts.all {
                    it.status == MailDraftStatus.DRAFT && it.bounced != true
                }
        if (allDrafts) {
            Text(
                pluralStringResource(MailR.plurals.mail_review_drafts_action, count, count),
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            MailBatchProgress(batch, MaterialTheme.typography.bodyMedium, onCard = true)
        }
    }
}

@Composable
private fun MailBatchProgress(
    batch: MailDraftBatch,
    style: TextStyle,
    onCard: Boolean = false,
) {
    val count = batch.drafts.size
    val sent = batch.drafts.count { it.status == MailDraftStatus.SENT }
    val queued = batch.drafts.count { it.status == MailDraftStatus.QUEUED }
    val bounced = batch.drafts.count { it.bounced == true }
    val colors = MaterialTheme.colorScheme
    if (count == 1 && bounced == 1) {
        // In the panel the sole row already carries this status.
        if (onCard) {
            Text(
                pluralStringResource(MailR.plurals.mail_review_email_count, count, count),
                style = style,
                color = colors.onSurfaceVariant,
            )
            Text(
                stringResource(MailR.string.mail_review_bounced),
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                style = style,
                color = colors.onSurfaceVariant,
            )
        }
        return
    }
    FlowRow(
        Modifier.semantics(mergeDescendants = !onCard) { liveRegion = LiveRegionMode.Polite },
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            pluralStringResource(MailR.plurals.mail_review_progress, sent, sent, count),
            style = style,
            color = colors.onSurfaceVariant,
        )
        if (queued > 0) {
            Text(
                if (queued == count) stringResource(MailR.string.mail_review_queued)
                else pluralStringResource(MailR.plurals.mail_review_queued_count, queued, queued),
                style = style,
                color = colors.onSurfaceVariant,
            )
        }
        if (bounced > 0) {
            Text(
                pluralStringResource(MailR.plurals.mail_review_bounced_count, bounced, bounced),
                style = style,
                color = if (onCard) colors.onSurfaceVariant else colors.error,
            )
        }
    }
}

@Composable
private fun mailRecipientSummaryText(
    to: List<String>,
    cc: List<String>,
    bcc: List<String>,
    detailAvailable: Boolean,
    needsReconnect: Boolean,
): String? {
    val recipients =
        if (to.isNotEmpty()) listOf(MailR.string.mail_review_to to to)
        else listOf(MailR.string.mail_review_cc to cc, MailR.string.mail_review_bcc to bcc)
    val labels = recipients.mapNotNull { (label, addresses) ->
        if (addresses.isEmpty()) return@mapNotNull null
        if (label == MailR.string.mail_review_to) {
            return@mapNotNull if (addresses.size == 1)
                stringResource(MailR.string.mail_review_to_summary, addresses.first())
            else
                stringResource(
                    MailR.string.mail_review_to_more,
                    addresses.first(),
                    addresses.size - 1,
                )
        }
        val field = stringResource(label)
        if (addresses.size == 1) {
            stringResource(MailR.string.mail_review_recipient_summary, field, addresses.first())
        } else {
            stringResource(
                MailR.string.mail_review_recipient_more,
                field,
                addresses.first(),
                addresses.size - 1,
            )
        }
    }
    return when {
        labels.isNotEmpty() -> labels.joinToString(" · ")
        detailAvailable && !needsReconnect -> stringResource(MailR.string.mail_review_no_recipients)
        else -> null
    }
}

@Composable
private fun mailRecipientSummaryText(draft: MailDraft): String? =
    mailRecipientSummaryText(
        draft.to,
        draft.cc,
        draft.bcc,
        draft.detailAvailable,
        draft.needsReconnect,
    )

@Composable
private fun mailRecipientSummaryText(draft: MailReviewDraft): String? =
    mailRecipientSummaryText(
        draft.to,
        draft.cc,
        draft.bcc,
        draft.detailAvailable,
        draft.needsReconnect,
    )

@Composable
private fun MailRecipientSummary(draft: MailDraft) {
    val summary = mailRecipientSummaryText(draft) ?: return
    Text(
        summary,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
fun MailReviewPanel(
    model: MailDraftModel,
    review: MailReviewLink,
    attachmentHost: MailAttachmentHost,
    onUnavailable: (() -> Unit)? = null,
    selectionModifier:
        (@Composable
        (SelectionState, String, MailDraftStatus?, String?) -> Modifier)? =
        null,
    dismiss: () -> Unit,
) {
    val activated = rememberDestinationActivated(model)
    val batchLink = review as? MailReviewLink.Batch
    val batchEntry = batchLink?.let { observeMailBatch(model, it.id, reviewing = true) }
    val batch = batchEntry?.batch
    val allBatchReviews = model.batchReviews.collectAsStateWithLifecycle()
    val batchReview by
        remember(allBatchReviews, batchLink?.id) {
            derivedStateOf(structuralEqualityPolicy()) {
                batchLink?.let { allBatchReviews.value[it.id] } ?: MailDraftModel.BatchReviewState()
            }
        }
    val closePanel = {
        when (review) {
            is MailReviewLink.Single -> model.closeDraftReview(review.id)
            is MailReviewLink.Batch -> model.closeBatchReview(review.id)
        }
        dismiss()
    }
    val handleUnavailable = {
        when (review) {
            is MailReviewLink.Single -> model.closeDraftReview(review.id)
            is MailReviewLink.Batch -> model.closeBatchReview(review.id)
        }
        (onUnavailable ?: dismiss)()
    }
    val openedBatch = batchReview.openedBatch || batch != null
    LaunchedWhenInteractive(review, batch != null, batchEntry?.unavailable, openedBatch) {
        if (batch == null && batchEntry?.unavailable == true && !openedBatch) handleUnavailable()
    }
    val backFocus = remember { FocusRequester() }
    val selected = (review as? MailReviewLink.Single)?.id ?: batchReview.selectedDraftId
    val filter = batchReview.filter
    val requestedPage = batchReview.requestedPage
    val selectedIds = batchReview.selectedIds
    val batchConfirmation = batchReview.confirmation
    val checkingGmailReview = batchReview.checkingGmailReview
    val gmailReviewCheckFailed = batchReview.gmailReviewCheckFailed
    val members = batch?.drafts.orEmpty()
    val memberById = remember(members) { members.associateBy { it.mailDraftId } }
    val allState = model.state.collectAsStateWithLifecycle()
    val checkingIds by model.checking.collectAsStateWithLifecycle()
    val retryingIds by model.retrying.collectAsStateWithLifecycle()
    val allBatchMemberReviews = model.batchMemberReviews.collectAsStateWithLifecycle()
    val batchMemberReviews by
        remember(allBatchMemberReviews, batchLink?.id) {
            derivedStateOf(structuralEqualityPolicy()) {
                batchLink?.let { allBatchMemberReviews.value[it.id] }.orEmpty()
            }
        }
    val memberEntries by
        remember(allState, memberById) {
            derivedStateOf(structuralEqualityPolicy()) {
                if (memberById.isEmpty()) emptyMap()
                else allState.value.filterKeys { it in memberById }
            }
        }
    val memberReviews by
        remember(memberById, batchMemberReviews, memberEntries) {
            derivedStateOf(structuralEqualityPolicy()) {
                if (memberById.isEmpty()) emptyMap()
                else
                    buildMap {
                        for (mailId in memberById.keys) {
                            val resolved =
                                resolveBatchRowReview(
                                    batchMemberReviews[mailId],
                                    memberEntries[mailId],
                                )
                            if (resolved != null) put(mailId, resolved)
                        }
                    }
            }
        }
    val allCount = members.size
    val draftCount = members.count {
        it.matchesFilter(MailBatchFilter.Drafts, memberReviews[it.mailDraftId])
    }
    val sentCount = members.count {
        it.matchesFilter(MailBatchFilter.Sent, memberReviews[it.mailDraftId])
    }
    val filteredMembers =
        remember(members, filter, memberReviews) {
            if (filter == MailBatchFilter.All) members
            else members.filter { it.matchesFilter(filter, memberReviews[it.mailDraftId]) }
        }
    val pageCount = (filteredMembers.size + MailBatchPageSize - 1) / MailBatchPageSize
    val page = requestedPage.coerceAtMost((pageCount - 1).coerceAtLeast(0))
    val pageStart = page * MailBatchPageSize
    val pageMembers =
        filteredMembers.subList(
            pageStart,
            (pageStart + MailBatchPageSize).coerceAtMost(filteredMembers.size),
        )
    val batchScroll = key(review, filter, page) { rememberScrollState() }
    var returnRow by remember(review) { mutableStateOf<String?>(null) }
    var focusedBatchOpen by remember(review) { mutableStateOf(false) }
    val id = selected
    val member = id?.let(memberById::get)
    val ids =
        remember(review, member) {
            if (batchLink == null) listOf(review.id)
            else listOfNotNull(member?.takeIf { it.isAvailable }?.mailDraftId)
        }
    val entries = observeMailDrafts(model, ids, reviewing = true)
    val streamingBatches by model.batchReviewStreaming.collectAsStateWithLifecycle()
    val batchStreaming = batchLink != null && batchLink.id in streamingBatches
    val batchActions by model.batchActions.collectAsStateWithLifecycle()
    val bulkAction = batchLink?.let { batchActions[it.id] }
    val bulkBusy = bulkAction?.busy == true
    val bulkResult = bulkAction?.result
    val readyIds =
        remember(members, memberReviews) {
            members
                .filter { row ->
                    val item = memberReviews[row.mailDraftId]
                    row.isAvailable &&
                        item != null &&
                        item.canSend &&
                        row.effectiveReviewStatus(item.summary) == MailDraftStatus.DRAFT
                }
                .mapTo(linkedSetOf()) { it.mailDraftId }
        }
    val effectiveSelectedIds =
        remember(members, selectedIds, readyIds) {
            members.mapNotNull { row ->
                row.mailDraftId.takeIf { it in selectedIds && it in readyIds }
            }
        }
    val entry = id?.let { if (it in ids) entries[it] else Entry(unavailable = true) }
    val draft = entry?.draft
    val effectiveStatus = member.effectiveStatus(draft)
    val draftStatusAllowsWrite = effectiveStatus == MailDraftStatus.DRAFT
    val allDraftReviews = model.draftReviews.collectAsStateWithLifecycle()
    val draftReview by
        remember(allDraftReviews, id) {
            derivedStateOf(structuralEqualityPolicy()) {
                id?.let { allDraftReviews.value[it] } ?: MailDraftModel.DraftReviewState()
            }
        }
    val deleteConfirmation = draftReview.deleteConfirmation
    val attachment = draftReview.attachmentPreview
    val reconnect by model.reconnect.collectAsStateWithLifecycle()
    val overlayBusy by
        remember(model) { model.overlayOccupiedByOtherOwner }
            .collectAsStateWithLifecycle(remember(model) { model.isOverlayOccupiedByOtherOwner() })
    val reconnectDraftId = id.takeUnless { entry?.unavailable == true }
    if (activated) {
        DisposableEffect(model, reconnectDraftId) {
            onDispose { reconnectDraftId?.let(model::hideReconnect) }
        }
    }
    val title =
        when {
            id == null -> batch?.title ?: stringResource(MailR.string.mail_review_batch)
            effectiveStatus == MailDraftStatus.SENT ->
                stringResource(MailR.string.mail_review_sent_email)
            else -> stringResource(MailR.string.mail_review_draft)
        }
    val context = LocalContext.current
    val opener = LocalAuthenticatedWebOpener.current
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val cannotOpenBrowser = stringResource(UiR.string.browser_unavailable)
    val cannotOpenMail = stringResource(UiR.string.mail_app_unavailable)
    val cannotOpenDialer = stringResource(MailR.string.mail_review_dialer_unavailable)
    val openLink: (String) -> Unit = { url ->
        val failure =
            when {
                url.startsWith("mailto:") ->
                    cannotOpenMail.takeUnless { openMailLink(context, url) }
                url.startsWith("tel:") ->
                    cannotOpenDialer.takeUnless { openMailDialer(context, url) }
                else -> cannotOpenBrowser.takeUnless { openWebLink(context, url, opener) }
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
                    model.selectBatchDraft(batchLink.id, null)
                }
            }
        } else null
    val showBatchFooter =
        id == null &&
            batch != null &&
            (draftCount > 0 || bulkBusy || bulkResult != null || gmailReviewCheckFailed)
    val gmailReviews by model.gmailReviews.collectAsStateWithLifecycle()
    val reviewPrompt =
        gmailReviews.values.firstOrNull {
            if (it.batchId != null) it.batchId == batchLink?.id && (id == null || it.id == id)
            else it.id == id
        }
    val writeActions: (@Composable () -> Unit)? =
        when {
            reviewPrompt != null -> {
                {
                    key(reviewPrompt.approval.requestId) {
                        GmailApprovalFooter(reviewPrompt) { model.chooseGmail(reviewPrompt, it) }
                    }
                }
            }
            id != null && draft?.gmailReview == GmailReviewState.APPROVAL -> {
                {
                    OkouActionButton(
                        label = stringResource(MailR.string.mail_review_gmail_read),
                        onClick = { model.requestRead(id, draft) },
                    )
                }
            }
            id != null && draft != null && draftStatusAllowsWrite && entry.showWriteActions -> {
                {
                    val deleting = entry.writing == MailDraftModel.Write.Delete
                    val sending = entry.writing == MailDraftModel.Write.Send
                    val trash = draft.gmailReview == GmailReviewState.READY
                    val deleteLabel =
                        stringResource(
                            if (trash) MailR.string.mail_review_gmail_trash
                            else MailR.string.mail_review_discard,
                        )
                    val deletingLabel =
                        stringResource(
                            if (trash) UiR.string.okou_action_deleting
                            else MailR.string.mail_review_discarding,
                        )
                    val sendLabel = stringResource(UiR.string.composer_send)
                    val sendingLabel = stringResource(UiR.string.composer_sending)
                    val footerError = mailDraftErrorLabel(entry.error)
                    OkouFormFooter(
                        statusLabels = mailDraftFooterStatusLabels,
                        status = {
                            if (footerError != null) {
                                MailReviewNotice(
                                    footerError,
                                    isError = entry.error == Error.WriteRejected,
                                )
                            }
                        },
                    ) {
                        FlowRow(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            // A destructive verb keeps the outline with a red label (iOS).
                            OkouActionButton(
                                label = if (deleting) deletingLabel else deleteLabel,
                                onClick = {
                                    if (trash) model.delete(id, draft)
                                    else model.openDeleteConfirmation(id, draft)
                                },
                                enabled = entry.canDelete,
                                treatment = OkouActionTreatment.Outline,
                                destructive = true,
                                layoutLabels = listOf(deleteLabel, deletingLabel),
                                pending = deleting,
                            )
                            OkouActionButton(
                                label = if (sending) sendingLabel else sendLabel,
                                onClick = { model.send(id, draft) },
                                enabled = entry.canSend,
                                layoutLabels = listOf(sendLabel, sendingLabel),
                                pending = sending,
                            )
                        }
                    }
                }
            }
            showBatchFooter -> {
                {
                    val colors = MaterialTheme.colorScheme
                    OkouFormFooter(
                        statusLabels = mailBatchFooterStatusLabels,
                        status = {
                            when {
                                bulkAction?.active == MailDraftModel.Write.Delete -> {
                                    val total = bulkAction.total.coerceAtLeast(1)
                                    val step = (bulkAction.completed + 1).coerceAtMost(total)
                                    Text(
                                        stringResource(
                                            MailR.string.mail_review_batch_discarding_progress,
                                            step,
                                            total,
                                        ),
                                        modifier =
                                            Modifier.semantics {
                                                liveRegion = LiveRegionMode.Polite
                                            },
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = colors.onSurfaceVariant,
                                    )
                                }
                                gmailReviewCheckFailed -> {
                                    MailReviewNotice(
                                        MailR.string.mail_review_batch_switch_check_failed,
                                    )
                                }
                                bulkResult != null -> {
                                    MailBatchOutcomeNotice(bulkResult)
                                }
                            }
                        },
                        actions =
                            if (draftCount > 0 || bulkBusy) {
                                {
                                    val selectedCount = effectiveSelectedIds.size
                                    val sendCount =
                                        if (bulkAction?.active == MailDraftModel.Write.Send)
                                            bulkAction.total
                                        else selectedCount
                                    val canAct = selectedCount > 0 && !bulkBusy
                                    val discarding =
                                        bulkAction?.active == MailDraftModel.Write.Delete
                                    val sending = bulkAction?.active == MailDraftModel.Write.Send
                                    val discardLabel =
                                        stringResource(MailR.string.mail_review_discard)
                                    val discardingLabel =
                                        stringResource(MailR.string.mail_review_discarding)
                                    val sendLabel =
                                        if (sendCount > 0)
                                            pluralStringResource(
                                                MailR.plurals.mail_review_send_count,
                                                sendCount,
                                                sendCount,
                                            )
                                        else stringResource(UiR.string.composer_send)
                                    val sendingLabel = stringResource(UiR.string.composer_sending)
                                    FlowRow(
                                        Modifier.fillMaxWidth(),
                                        horizontalArrangement =
                                            Arrangement.spacedBy(8.dp, Alignment.End),
                                        verticalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        OkouActionButton(
                                            label =
                                                if (discarding) discardingLabel else discardLabel,
                                            onClick = {
                                                val snapshot =
                                                    effectiveSelectedIds.mapNotNull { mailId ->
                                                        memberReviews[mailId]?.summary?.let {
                                                            mailId to it
                                                        }
                                                    }
                                                model.openBatchConfirmation(
                                                    batchLink.id,
                                                    MailDraftModel.Write.Delete,
                                                    snapshot,
                                                )
                                            },
                                            enabled = canAct,
                                            treatment = OkouActionTreatment.Outline,
                                            destructive = true,
                                            layoutLabels = listOf(discardLabel, discardingLabel),
                                            pending = discarding,
                                        )
                                        OkouActionButton(
                                            label = if (sending) sendingLabel else sendLabel,
                                            onClick = {
                                                val snapshot =
                                                    effectiveSelectedIds.mapNotNull { mailId ->
                                                        memberReviews[mailId]?.summary?.let {
                                                            mailId to it
                                                        }
                                                    }
                                                model.openBatchConfirmation(
                                                    batchLink.id,
                                                    MailDraftModel.Write.Send,
                                                    snapshot,
                                                )
                                            },
                                            enabled = canAct,
                                            layoutLabels = listOf(sendLabel, sendingLabel),
                                            pending = sending,
                                        )
                                    }
                                }
                            } else null,
                    )
                }
            }
            else -> null
        }

    val reviewPage = MailReviewPage(id)
    SettingsSheet(
        page = reviewPage,
        pageKey = { it.draftId ?: review },
        pageDepth = { if (batchLink == null) null else if (it.draftId == null) 0 else 1 },
        title = title,
        onDismiss = { if (id == null || model.closeReconnect(id)) closePanel() },
        modifier = Modifier.testTag("mail-review-panel"),
        actions = writeActions,
        pinActions = true,
        actionStatusHeight = if (writeActions != null) okouFormFooterAllowance() else 0.dp,
        pageRetainedScroll = { if (it.draftId == null) batchScroll else null },
        showBack = true,
        onBack = detailBack,
        backFocus = backFocus,
        animateSize = true,
        feedback = SettingsSheetFeedback(snackbar),
    ) { entryPage ->
        if (batchLink != null && !focusedBatchOpen) {
            val inputMode = LocalInputModeManager.current
            LaunchedWhenInteractive(review) {
                focusedBatchOpen = true
                if (inputMode.inputMode == InputMode.Keyboard) backFocus.requestFocus()
            }
        }
        val detailId = entryPage.draftId
        if (detailId != null) {
            val pageInteractive = LocalDestinationInteractive.current
            val keyboard = LocalInputModeManager.current.inputMode == InputMode.Keyboard
            LaunchedWhenInteractive(detailId) { if (keyboard) backFocus.requestFocus() }
            val pageMember = retainLivePageContent(pageInteractive, memberById[detailId])
            val pageEntry =
                retainLivePageContent(
                    pageInteractive,
                    if (detailId in ids) entries[detailId] else Entry(unavailable = true),
                )
            val pageChecking = retainLivePageContent(pageInteractive, detailId in checkingIds)
            val pageRetrying = retainLivePageContent(pageInteractive, detailId in retryingIds)
            val reconnectFocus = remember(detailId) { FocusRequester() }
            var pendingReconnectFocus by remember(detailId) { mutableStateOf(false) }
            val reconnectPresented =
                reconnect?.let { it.draftId == detailId && it.presented } == true
            val pageEffectiveStatus = pageMember.effectiveStatus(pageEntry?.draft)
            val pageReconnectRequired = pageMember.needsReconnect(pageEntry?.draft)
            val pageReconnectButtonMounted =
                pageEntry?.draft != null &&
                    pageEffectiveStatus != MailDraftStatus.DELETED &&
                    pageReconnectRequired &&
                    model.canReconnect
            val pageReconnectEnabled =
                !overlayBusy && reconnect?.let { it.draftId == detailId && !it.presented } != false
            LaunchedWhenInteractive(
                detailId,
                pendingReconnectFocus,
                reconnectPresented,
                pageReconnectButtonMounted,
                pageReconnectEnabled,
            ) {
                if (reconnectPresented) {
                    pendingReconnectFocus = true
                } else if (pendingReconnectFocus) {
                    if (pageReconnectButtonMounted) {
                        if (pageReconnectEnabled) {
                            if (keyboard) reconnectFocus.requestFocus()
                            pendingReconnectFocus = false
                        }
                    } else {
                        pendingReconnectFocus = false
                    }
                }
            }
            val pageErrorInFooter =
                pageEntry?.draft != null &&
                    pageEffectiveStatus == MailDraftStatus.DRAFT &&
                    pageEntry.showWriteActions
            MailDraftDetails(
                model,
                detailId,
                pageEntry,
                pageMember,
                checking = pageChecking,
                retrying = pageRetrying,
                showErrorInFooter = pageErrorInFooter,
                reconnect = { model.openReconnect(detailId, it) },
                reconnectEnabled = pageReconnectEnabled,
                reconnectFocus = reconnectFocus,
                attachmentHost = attachmentHost,
                openAttachment = { model.openAttachmentPreview(detailId, it) },
                openLink = openLink,
                selectionModifier = selectionModifier,
            )
        } else {
            val pendingReturn = returnRow
            if (pendingReturn != null && pageMembers.none { it.mailDraftId == pendingReturn }) {
                val inputMode = LocalInputModeManager.current
                LaunchedWhenInteractive(pendingReturn) {
                    if (inputMode.inputMode == InputMode.Keyboard) backFocus.requestFocus()
                    returnRow = null
                }
            }
            if (batch != null) {
                val colors = MaterialTheme.colorScheme
                MailBatchProgress(
                    batch,
                    MaterialTheme.typography.bodyMedium,
                )
                FlowRow(
                    Modifier.fillMaxWidth().selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    val filters =
                        listOf(
                            Triple(
                                MailBatchFilter.All,
                                MailR.string.mail_review_filter_all,
                                allCount,
                            ),
                            Triple(
                                MailBatchFilter.Drafts,
                                MailR.string.mail_review_filter_drafts,
                                draftCount,
                            ),
                            Triple(
                                MailBatchFilter.Sent,
                                MailR.string.mail_review_filter_sent,
                                sentCount,
                            ),
                        )
                    for ((option, labelRes, count) in filters) {
                        val isSelected = filter == option
                        OkouFilterChip(
                            selected = isSelected,
                            onClick = { model.setBatchFilter(batchLink.id, option) },
                            label = {
                                Text(
                                    stringResource(
                                        MailR.string.mail_review_filter_count,
                                        stringResource(labelRes),
                                        count,
                                    ),
                                )
                            },
                            modifier =
                                Modifier.testTag("mail-review-filter-${option.name.lowercase()}")
                                    .semantics { role = Role.Tab },
                        )
                    }
                }
                if (filter != MailBatchFilter.Sent && draftCount > 0) {
                    val filterReadyIds = filteredMembers.mapNotNull { row ->
                        row.mailDraftId.takeIf { it in readyIds }
                    }
                    val selectedInFilter = filterReadyIds.count { it in selectedIds }
                    val selectAllState =
                        when {
                            filterReadyIds.isEmpty() || selectedInFilter == 0 -> ToggleableState.Off
                            selectedInFilter == filterReadyIds.size -> ToggleableState.On
                            else -> ToggleableState.Indeterminate
                        }
                    val selectAllEnabled = filterReadyIds.isNotEmpty() && !bulkBusy
                    SettingsGroup {
                        Row(
                            Modifier.fillMaxWidth()
                                .clip(MailPanelRowShape)
                                .triStateToggleable(
                                    state = selectAllState,
                                    interactionSource = null,
                                    indication = ripple(focusRingShape = MailPanelRowShape),
                                    enabled = selectAllEnabled,
                                    role = Role.Checkbox,
                                    onClick = {
                                        model.toggleBatchSelectAll(
                                            batchLink.id,
                                            filterReadyIds,
                                            selectAll = selectAllState != ToggleableState.On,
                                        )
                                    },
                                )
                                .heightIn(min = 56.dp)
                                .testTag("mail-review-select-all"),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                                TriStateCheckbox(
                                    state = selectAllState,
                                    onClick = null,
                                    enabled = selectAllEnabled,
                                )
                            }
                            FlowRow(
                                Modifier.weight(1f)
                                    .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                                itemVerticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    stringResource(MailR.string.mail_review_select_all_ready),
                                    style = MaterialTheme.typography.bodyLarge,
                                    color =
                                        if (selectAllEnabled) colors.onSurface
                                        else colors.onSurface.copy(alpha = 0.38f),
                                )
                                if (effectiveSelectedIds.isNotEmpty()) {
                                    Text(
                                        pluralStringResource(
                                            MailR.plurals.mail_review_selected_count,
                                            effectiveSelectedIds.size,
                                            effectiveSelectedIds.size,
                                        ),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color =
                                            if (selectAllEnabled) colors.onSurfaceVariant
                                            else colors.onSurface.copy(alpha = 0.38f),
                                    )
                                }
                            }
                        }
                    }
                }
                if (pageCount > 1) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OkouActionButton(
                            label = stringResource(MailR.string.mail_review_previous_page),
                            onClick = { model.setBatchPage(batchLink.id, page - 1) },
                            enabled = page > 0,
                            treatment = OkouActionTreatment.Text,
                        )
                        OkouActionButton(
                            label = stringResource(MailR.string.mail_review_next_page),
                            onClick = { model.setBatchPage(batchLink.id, page + 1) },
                            enabled = page + 1 < pageCount,
                            treatment = OkouActionTreatment.Text,
                        )
                    }
                    Text(
                        stringResource(MailR.string.mail_review_batch_page, page + 1, pageCount),
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.onSurfaceVariant,
                    )
                }
                if (filteredMembers.isEmpty()) {
                    val noDraftsLeft =
                        filter == MailBatchFilter.Drafts &&
                            members.isNotEmpty() &&
                            members.all { row ->
                                val status =
                                    row.effectiveReviewStatus(
                                        memberReviews[row.mailDraftId]?.summary,
                                    )
                                status == MailDraftStatus.SENT || status == MailDraftStatus.DELETED
                            }
                    MailReviewNotice(
                        if (noDraftsLeft) MailR.string.mail_review_filter_no_drafts
                        else MailR.string.mail_review_filter_empty,
                    )
                }
                if (pageMembers.isNotEmpty())
                    SettingsGroup {
                        pageMembers.forEachIndexed { index, rowMember ->
                            if (index > 0)
                                SettingsDivider(startInset = OkouListDefaults.DividerInset)
                            val mailId = rowMember.mailDraftId
                            key(mailId) {
                                val item = memberReviews[mailId]
                                val available = rowMember.isAvailable && item?.unavailable != true
                                val rowEffectiveStatus =
                                    rowMember.effectiveReviewStatus(item?.summary)
                                val showCheckbox =
                                    available &&
                                        rowEffectiveStatus != MailDraftStatus.SENT &&
                                        rowEffectiveStatus != MailDraftStatus.DELETED
                                val ready = mailId in readyIds
                                val checked = (ready || item?.busy == true) && mailId in selectedIds
                                val selectedRow = returnRow == mailId
                                val rowFocus = remember(mailId) { FocusRequester() }
                                val keyboard =
                                    LocalInputModeManager.current.inputMode == InputMode.Keyboard
                                if (selectedRow) {
                                    LaunchedWhenInteractive(mailId) {
                                        if (keyboard) rowFocus.requestFocus()
                                        returnRow = null
                                    }
                                }
                                val rowTitle =
                                    item?.summary?.subjectLabel()
                                        ?: stringResource(MailR.string.mail_review_draft)
                                val rowStatus =
                                    mailBatchRowStatusLabel(
                                        item,
                                        rowMember,
                                        streaming = batchStreaming,
                                    )
                                val selectLabel =
                                    stringResource(MailR.string.mail_review_select_email, rowTitle)
                                Row(
                                    Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    if (showCheckbox) {
                                        Checkbox(
                                            checked = checked,
                                            onCheckedChange = { isChecked ->
                                                model.toggleBatchSelection(
                                                    batchLink.id,
                                                    mailId,
                                                    isChecked,
                                                )
                                            },
                                            enabled = ready && !bulkBusy,
                                            modifier =
                                                Modifier.testTag(
                                                        "mail-review-batch-checkbox-$mailId",
                                                    )
                                                    .semantics { contentDescription = selectLabel },
                                        )
                                    }
                                    SettingsRow(
                                        title = rowTitle,
                                        leading = null,
                                        supportingText = stringResource(rowStatus),
                                        supportingTextColor =
                                            mailStatusColor(rowStatus, Color.Unspecified),
                                        modifier =
                                            Modifier.weight(1f)
                                                .testTag("mail-review-batch-row")
                                                .then(
                                                    if (available) Modifier.focusRequester(rowFocus)
                                                    else
                                                        Modifier.clip(MailPanelRowShape)
                                                            .updateFocusOutline(
                                                                MailPanelRowShape,
                                                                colors.onSurface,
                                                            )
                                                            .focusRequester(rowFocus)
                                                            .focusable()
                                                            .semantics(mergeDescendants = true) {},
                                                ),
                                        onClick =
                                            if (available) {
                                                {
                                                    model.refreshOnReviewEntry(mailId)
                                                    model.selectBatchDraft(batchLink.id, mailId)
                                                }
                                            } else null,
                                    )
                                }
                            }
                        }
                    }
            } else if (batchEntry?.failed == true) {
                MailReviewNotice(
                    if (batchEntry.unavailable) UiR.string.conversation_action_unavailable_title
                    else MailR.string.mail_review_batch_read_failed,
                )
            } else {
                ConversationActionSkeleton(
                    review,
                    "mail-review-batch-skeleton",
                    loadingLabel = MailR.string.mail_review_loading,
                )
            }
        }
    }
    deleteConfirmation?.let { reviewed ->
        if (id != null) {
            OkouConfirmationDialog(
                title = stringResource(MailR.string.mail_review_delete_title),
                confirm = stringResource(MailR.string.mail_review_discard),
                onDismiss = { model.dismissDeleteConfirmation(id) },
                onConfirm = { model.delete(id, reviewed) },
                destructive = true,
                confirmEnabled =
                    draftStatusAllowsWrite && entry?.canDelete == true && draft == reviewed,
            ) {
                Text(stringResource(MailR.string.mail_review_delete_description))
            }
        }
    }
    batchConfirmation?.let { confirmation ->
        if (id == null && batchLink != null) {
            val count = confirmation.drafts.size
            val confirmValid =
                !bulkBusy &&
                    count > 0 &&
                    confirmation.drafts.all { (mailId, reviewed) ->
                        val item = memberReviews[mailId]
                        val currentMember = memberById[mailId]
                        item != null &&
                            item.summary == reviewed &&
                            currentMember.effectiveReviewStatus(item.summary) ==
                                MailDraftStatus.DRAFT &&
                            if (confirmation.action == MailDraftModel.Write.Send) item.canSend
                            else item.canDelete
                    }
            if (confirmation.action == MailDraftModel.Write.Send) {
                OkouConfirmationDialog(
                    title =
                        pluralStringResource(
                            MailR.plurals.mail_review_batch_send_title,
                            count,
                            count,
                        ),
                    confirm =
                        pluralStringResource(MailR.plurals.mail_review_send_count, count, count),
                    pendingConfirmLabel = stringResource(UiR.string.composer_sending),
                    confirmPending = checkingGmailReview,
                    confirmEnabled = confirmValid,
                    dismissEnabled = !checkingGmailReview,
                    onDismiss = { model.dismissBatchConfirmation(batchLink.id) },
                    onConfirm = { model.confirmAndSendBatch(batchLink.id) },
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (count == 1) {
                            val sole = confirmation.drafts.first().second
                            if (sole.to.isNotEmpty()) {
                                Text(
                                    "${stringResource(MailR.string.mail_review_to)}: ${sole.to.joinToString(", ")}",
                                )
                            }
                            if (sole.cc.isNotEmpty()) {
                                Text(
                                    "${stringResource(MailR.string.mail_review_cc)}: ${sole.cc.joinToString(", ")}",
                                )
                            }
                            if (sole.bcc.isNotEmpty()) {
                                Text(
                                    "${stringResource(MailR.string.mail_review_bcc)}: ${sole.bcc.joinToString(", ")}",
                                )
                            }
                            Text(sole.subjectLabel())
                        } else {
                            for ((_, itemDraft) in
                                confirmation.drafts.take(MailBatchConfirmPreviewLimit)) {
                                val recipients = mailRecipientSummaryText(itemDraft)
                                val subjectLabel = itemDraft.subjectLabel()
                                Text(
                                    if (recipients != null) "$recipients · $subjectLabel"
                                    else subjectLabel,
                                )
                            }
                            if (count > MailBatchConfirmPreviewLimit) {
                                val remaining = count - MailBatchConfirmPreviewLimit
                                Text(
                                    pluralStringResource(
                                        MailR.plurals.mail_review_batch_send_more,
                                        remaining,
                                        remaining,
                                    ),
                                )
                            }
                            Text(stringResource(MailR.string.mail_review_batch_send_separate))
                        }
                    }
                }
            } else {
                val trash =
                    confirmation.drafts.all { it.second.gmailReview == GmailReviewState.READY }
                OkouConfirmationDialog(
                    title =
                        if (trash) stringResource(MailR.string.mail_review_gmail_trash)
                        else
                            pluralStringResource(
                                MailR.plurals.mail_review_batch_discard_title,
                                count,
                                count,
                            ),
                    confirm =
                        stringResource(
                            if (trash) MailR.string.mail_review_gmail_trash
                            else MailR.string.mail_review_discard,
                        ),
                    destructive = true,
                    confirmEnabled = confirmValid,
                    onDismiss = { model.dismissBatchConfirmation(batchLink.id) },
                    onConfirm = { model.confirmAndDiscardBatch(batchLink.id) },
                ) {
                    Text(
                        stringResource(
                            if (confirmation.drafts.any { it.second.gmailReview != null })
                                MailR.string.mail_review_gmail_trash_description
                            else MailR.string.mail_review_batch_discard_description,
                        ),
                    )
                }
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
    if (id != null && draft != null && previewAttachment != null) {
        MailPartPreview(
            model = model,
            id = id,
            part = previewAttachment,
            attachmentHost = attachmentHost,
            close = { model.closeAttachmentPreview(id) },
            revision = draft.gmailMessageId,
        )
    }
}

// Send reviews can include a separate read challenge or custom policy text.
private enum class GmailReviewAction {
    ReadDraft,
    Send,
}

@Composable
private fun GmailChoice.reviewLabel(
    action: GmailReviewAction?,
    approval: GmailSendResult.Approval,
): String {
    if (action == null) return label
    return when (value to label) {
        "ALLOW_ONCE" to "Allow once" -> stringResource(MailR.string.mail_review_allow_once)
        "DENY_ONCE" to "Don't allow" -> stringResource(MailR.string.mail_review_deny_send)
        "ALLOW_AUDIENCE_ALWAYS" to "Always allow for this recipient" ->
            if (action == GmailReviewAction.Send)
                stringResource(MailR.string.mail_review_allow_recipient)
            else label
        "ALLOW_AUDIENCE_ALWAYS" to "Always allow for these recipients" ->
            if (action == GmailReviewAction.Send)
                stringResource(MailR.string.mail_review_allow_recipients)
            else label
        "ALLOW_OWNER_ALWAYS" to "Always allow for this owner" ->
            if (action == GmailReviewAction.ReadDraft)
                stringResource(MailR.string.mail_review_allow_owner)
            else label
        "ALLOW_OWNER_ALWAYS" to "Always allow for these owners" ->
            if (action == GmailReviewAction.ReadDraft)
                stringResource(MailR.string.mail_review_allow_owners)
            else label
        "ALLOW_TOOL_ALWAYS" to "Always allow this tool" ->
            when (action) {
                GmailReviewAction.ReadDraft ->
                    stringResource(
                        if (approval.persistent.size == 1) MailR.string.mail_review_always_allow
                        else MailR.string.mail_review_allow_draft,
                    )
                GmailReviewAction.Send ->
                    stringResource(MailR.string.mail_review_allow_any_recipient)
            }
        else -> label
    }
}

@Composable
private fun GmailApprovalFooter(review: GmailReview, choose: (GmailChoice) -> Unit) {
    val approval = review.approval
    val action =
        when (approval.title) {
            "Allow Okou to use get_draft?" -> GmailReviewAction.ReadDraft
            "Allow Okou to use send_message?",
            "Allow Okou to use send_message for this recipient?",
            "Allow Okou to use send_message for these recipients?" -> GmailReviewAction.Send
            else -> null
        }
    val draft = review.draft
    val busy = review.submitting != null
    OkouFormFooter(
        statusLabels = emptyList(),
        status = {
            Column(
                Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (review.batchId != null) {
                    Text(draft.subjectLabel(), style = MaterialTheme.typography.titleSmall)
                    Text(
                        draft.from + " → " + (draft.to + draft.cc + draft.bcc).joinToString(", "),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                approval.title?.let {
                    Text(
                        when (action) {
                            GmailReviewAction.ReadDraft ->
                                stringResource(MailR.string.mail_review_read_draft)
                            GmailReviewAction.Send ->
                                stringResource(MailR.string.mail_review_send_email)
                            null -> it
                        },
                        style = MaterialTheme.typography.titleSmall,
                    )
                }
                Text(approval.message, style = MaterialTheme.typography.bodyMedium)
                approval.description?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
    ) {
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OkouActionButton(
                label = approval.deny.reviewLabel(action, approval),
                onClick = { choose(approval.deny) },
                enabled = !busy,
                treatment = OkouActionTreatment.Outline,
                destructive = true,
                pending = review.submitting == approval.deny,
            )
            OkouActionButton(
                label = approval.allow.reviewLabel(action, approval),
                onClick = { choose(approval.allow) },
                enabled = !busy,
                pending = review.submitting == approval.allow,
            )
            if (approval.persistent.isNotEmpty()) {
                var expanded by remember { mutableStateOf(false) }
                Box {
                    OkouActionButton(
                        label = stringResource(UiR.string.chat_more_actions),
                        onClick = { expanded = true },
                        enabled = !busy,
                        treatment = OkouActionTreatment.Text,
                        pending =
                            review.submitting != null && review.submitting in approval.persistent,
                    )
                    WorkspaceMenu(
                        expanded = expanded && !busy,
                        close = { expanded = false },
                        items =
                            approval.persistent.map { option ->
                                WorkspaceMenuItem(
                                    label = option.reviewLabel(action, approval),
                                    key = option.value,
                                ) {
                                    expanded = false
                                    choose(option)
                                }
                            },
                    )
                }
            }
        }
    }
}

@Composable
private fun MailDraftDetails(
    model: MailDraftModel,
    id: String,
    entry: Entry?,
    member: MailDraftBatchMember?,
    checking: Boolean,
    retrying: Boolean,
    showErrorInFooter: Boolean,
    reconnect: (MailDraft) -> Unit,
    reconnectEnabled: Boolean,
    reconnectFocus: FocusRequester,
    attachmentHost: MailAttachmentHost,
    openAttachment: (MailDraftAttachment) -> Unit,
    openLink: (String) -> Unit,
    selectionModifier:
        (@Composable
        (SelectionState, String, MailDraftStatus?, String?) -> Modifier)? =
        null,
) {
    val draft = entry?.draft
    val unavailable = entry?.unavailable == true
    val problem = entry?.error
    val timedOut = problem == Error.GmailReadTimeout && !unavailable
    val status = mailDraftStatusLabel(entry, member)
    // The Status row alone says that a draft waits, is being sent or is being deleted, as on iOS.
    val showsStatusRow = draft != null && member.effectiveStatus(draft) != MailDraftStatus.DELETED
    if (
        (draft != null || unavailable || (member != null && !timedOut)) &&
            !(showsStatusRow &&
                (status == MailR.string.mail_review_draft_status ||
                    status == UiR.string.composer_sending ||
                    status == MailR.string.mail_review_discarding))
    ) {
        ConversationApprovalStatus(
            stringResource(status),
            when (status) {
                MailR.string.mail_review_sent -> ConversationNoteTone.Success
                MailR.string.mail_review_bounced -> ConversationNoteTone.Error
                else -> ConversationNoteTone.Muted
            },
        )
    }
    val error = mailDraftErrorLabel(problem)
    val effectiveStatus = member.effectiveStatus(draft)
    val reconnectRequired = member.needsReconnect(draft)
    val unconfirmed = problem == Error.SendUnconfirmed || problem == Error.DeleteUnconfirmed
    if (error != null && (!unavailable || unconfirmed) && !showErrorInFooter) {
        ConversationApprovalStatus(
            stringResource(error),
            if (problem == Error.WriteRejected) ConversationNoteTone.Error
            else ConversationNoteTone.Muted,
        )
    }
    if (timedOut) {
        if (draft == null) {
            Text(
                stringResource(MailR.string.mail_review_load_failed),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
        MailReviewNotice(
            if (retrying) MailR.string.mail_review_loading
            else MailR.string.mail_review_gmail_timeout,
        )
        OkouActionButton(
            label = stringResource(UiR.string.okou_retry),
            onClick = { model.retryTimedOutDraft(id) },
            enabled = !retrying && !checking && !entry.busy,
            pending = retrying || checking || entry.busy,
            modifier = Modifier.testTag("mail-review-timeout-retry"),
        )
    }
    if (
        !unavailable &&
            effectiveStatus == MailDraftStatus.QUEUED &&
            !unconfirmed &&
            !reconnectRequired
    ) {
        MailReviewNotice(MailR.string.mail_review_queued_detail)
    }
    if (unconfirmed || (!unavailable && effectiveStatus?.isInFlight == true)) {
        val checkLabel = stringResource(UiR.string.conversation_action_check_status)
        val checkingLabel = stringResource(UiR.string.chat_project_checking)
        OkouActionButton(
            label = if (checking) checkingLabel else checkLabel,
            onClick = { model.checkStatus(id) },
            enabled = !checking && !retrying,
            treatment = OkouActionTreatment.Text,
            layoutLabels = listOf(checkLabel, checkingLabel),
            pending = checking || retrying,
        )
    }
    if (entry == null && effectiveStatus != MailDraftStatus.DELETED) {
        ConversationActionSkeleton(
            id,
            "mail-review-detail-skeleton",
            loadingLabel = MailR.string.mail_review_loading,
        )
    }
    if (draft == null || effectiveStatus == MailDraftStatus.DELETED) return
    if (reconnectRequired && model.canReconnect) {
        OkouActionButton(
            label = stringResource(UiR.string.okou_action_reconnect),
            onClick = { reconnect(draft) },
            modifier = Modifier.focusRequester(reconnectFocus),
            enabled = reconnectEnabled,
        )
    }
    val provider =
        when (draft.provider) {
            MailDraftProvider.GMAIL -> MailR.string.mail_review_gmail
            MailDraftProvider.OUTLOOK -> MailR.string.mail_review_outlook
        }
    val from =
        draft.fromName?.takeIf { it.isNotBlank() }?.let { "$it <${draft.from}>" } ?: draft.from
    OkouApprovalSection {
        OkouApprovalDetailRow(
            stringResource(MailR.string.mail_review_from),
            "$from · ${stringResource(provider)}",
        )
        if (draft.to.isNotEmpty())
            OkouApprovalDetailRow(
                stringResource(MailR.string.mail_review_to),
                draft.to.joinToString(", "),
            )
        if (draft.cc.isNotEmpty())
            OkouApprovalDetailRow(
                stringResource(MailR.string.mail_review_cc),
                draft.cc.joinToString(", "),
            )
        if (draft.bcc.isNotEmpty())
            OkouApprovalDetailRow(
                stringResource(MailR.string.mail_review_bcc),
                draft.bcc.joinToString(", "),
            )
        OkouApprovalDetailRow(
            stringResource(MailR.string.mail_review_subject),
            draft.subjectLabel(),
        )
        OkouApprovalDetailRow(
            stringResource(MailR.string.mail_review_status),
            stringResource(status),
            Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
    if (
        draft.gmailReview == GmailReviewState.APPROVAL ||
            draft.gmailReview == GmailReviewState.TRASHING
    )
        return
    if (status == MailR.string.mail_review_bounced)
        key(id) {
            OkouApprovalSection {
                Box(Modifier.padding(horizontal = OkouSpace.lg, vertical = OkouSpace.md)) {
                    MailBounceDetails(draft)
                }
            }
        }
    if (!draft.detailAvailable || reconnectRequired) {
        MailReviewNotice(
            if (effectiveStatus == MailDraftStatus.SENT)
                MailR.string.mail_review_sent_detail_unavailable
            else MailR.string.mail_review_detail_unavailable,
        )
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(OkouSpace.sm)) {
            OkouSectionHeader(stringResource(MailR.string.mail_review_message))
            OkouApprovalSection {
                Box(
                    Modifier.fillMaxWidth()
                        .padding(horizontal = OkouSpace.lg, vertical = OkouSpace.md),
                ) {
                    MailDraftBody(
                        model = model,
                        id = id,
                        draft = draft,
                        effectiveStatus = effectiveStatus,
                        selectionModifier = selectionModifier,
                        openLink = openLink,
                    )
                }
            }
        }
        if (draft.attachments.isNotEmpty())
            OkouApprovalSection {
                for (part in draft.attachments) MailAttachmentRow(
                    part,
                    attachmentHost,
                    openAttachment,
                )
            }
    }
    effectiveStatus
        ?.let { draft.providerReviewUrl(it) }
        ?.let { link ->
            OkouApprovalSection {
                OkouApprovalLinkRow(
                    stringResource(
                        MailR.string.mail_review_open_provider,
                        stringResource(provider),
                    ),
                    onClick = { openLink(link.toString()) },
                )
            }
        }
}

@Composable
private fun MailAttachmentRow(
    part: MailDraftAttachment,
    attachmentHost: MailAttachmentHost,
    openAttachment: (MailDraftAttachment) -> Unit,
) {
    val clickable = part.partId != null
    SettingsRow(
        title = part.filename,
        leading = {
            Icon(painterResource(attachmentHost.icon(part.contentType, part.filename)), null)
        },
        supportingText = attachmentHost.summary(part.contentType, part.size, part.filename),
        modifier = if (clickable) Modifier else Modifier.semantics(mergeDescendants = true) {},
        onClick = if (clickable) ({ openAttachment(part) }) else null,
    )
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

private fun MailDraftBatchMember.matchesFilter(
    filter: MailBatchFilter,
    item: BatchMemberReview?,
): Boolean {
    val effective = effectiveReviewStatus(item?.summary)
    return when (filter) {
        MailBatchFilter.All -> true
        MailBatchFilter.Drafts ->
            isAvailable && item?.unavailable != true && effective == MailDraftStatus.DRAFT
        MailBatchFilter.Sent ->
            isAvailable && item?.unavailable != true && effective == MailDraftStatus.SENT
    }
}

@StringRes
private fun mailBatchRowStatusLabel(
    item: BatchMemberReview?,
    member: MailDraftBatchMember,
    streaming: Boolean = false,
): Int {
    val summary = item?.summary
    val status = member.effectiveReviewStatus(summary)
    val unconfirmed = item?.error == Error.SendUnconfirmed || item?.error == Error.DeleteUnconfirmed
    val knownBounced =
        status == MailDraftStatus.SENT &&
            (member.bounced == true || !summary?.bounces.isNullOrEmpty())
    return when {
        item?.unavailable == true || !member.isAvailable -> MailR.string.mail_review_unavailable
        item?.writing == MailDraftModel.Write.Send -> UiR.string.composer_sending
        item?.writing == MailDraftModel.Write.Delete -> MailR.string.mail_review_discarding
        item?.failed == true ->
            if (unconfirmed) MailR.string.mail_review_batch_row_unconfirmed
            else MailR.string.mail_review_read_failed
        knownBounced -> MailR.string.mail_review_bounced
        item == null && streaming && status != MailDraftStatus.DELETED ->
            MailR.string.mail_review_loading
        status == null ->
            if (unconfirmed) MailR.string.mail_review_batch_row_unconfirmed
            else MailR.string.mail_review_read_failed
        summary?.gmailReview == GmailReviewState.APPROVAL ->
            MailR.string.mail_review_gmail_read_required
        summary?.gmailReview == GmailReviewState.TRASHING ->
            MailR.string.mail_review_gmail_trash_unknown
        summary?.gmailReview == GmailReviewState.TRASHED -> MailR.string.mail_review_gmail_trashed
        member.reviewNeedsReconnect(summary) -> UiR.string.settings_account_reconnect
        unconfirmed -> MailR.string.mail_review_batch_row_unconfirmed
        status == MailDraftStatus.DRAFT && item?.error == Error.RateLimited ->
            MailR.string.mail_review_batch_row_rate_limited
        status == MailDraftStatus.DRAFT && item?.error == Error.WriteRejected ->
            MailR.string.mail_review_batch_row_failed
        status == MailDraftStatus.DRAFT &&
            summary != null &&
            summary.detailAvailable &&
            !summary.hasRecipients() -> MailR.string.mail_review_no_recipients
        else ->
            when (status) {
                MailDraftStatus.DRAFT -> MailR.string.mail_review_draft_status
                MailDraftStatus.QUEUED -> MailR.string.mail_review_queued
                MailDraftStatus.SENDING -> UiR.string.composer_sending
                MailDraftStatus.SENT -> MailR.string.mail_review_sent
                MailDraftStatus.DELETED -> MailR.string.mail_review_deleted
            }
    }
}

/**
 * Red only for a delivery the reader started that failed (Bounced, Failed), as iOS draws a bounce
 * in `destructive`; anything else, a needed reconnect included, keeps [neutral].
 */
@Composable
private fun mailStatusColor(@StringRes label: Int, neutral: Color): Color =
    when (label) {
        MailR.string.mail_review_bounced,
        MailR.string.mail_review_batch_row_failed -> MaterialTheme.colorScheme.error
        else -> neutral
    }

@Composable
private fun MailBatchOutcomeNotice(result: MailDraftModel.BatchActionResult) {
    val parts = buildList {
        if (result.sent > 0) {
            add(
                pluralStringResource(
                    MailR.plurals.mail_review_result_sent,
                    result.sent,
                    result.sent,
                ),
            )
        }
        if (result.queued > 0) {
            add(
                pluralStringResource(
                    MailR.plurals.mail_review_queued_count,
                    result.queued,
                    result.queued,
                ),
            )
        }
        if (result.discarded > 0) {
            add(
                pluralStringResource(
                    MailR.plurals.mail_review_result_discarded,
                    result.discarded,
                    result.discarded,
                ),
            )
        }
        if (result.deleted > 0) {
            add(
                pluralStringResource(
                    MailR.plurals.mail_review_result_deleted,
                    result.deleted,
                    result.deleted,
                ),
            )
        }
        if (result.failed > 0) {
            add(
                pluralStringResource(
                    MailR.plurals.mail_review_result_failed,
                    result.failed,
                    result.failed,
                ),
            )
        }
        if (result.awaitingConfirmation > 0) {
            add(
                pluralStringResource(
                    MailR.plurals.mail_review_result_unconfirmed,
                    result.awaitingConfirmation,
                    result.awaitingConfirmation,
                ),
            )
        }
        if (result.notStarted > 0) {
            val plural =
                if (result.action == MailDraftModel.Write.Send)
                    MailR.plurals.mail_review_result_not_sent
                else MailR.plurals.mail_review_result_not_discarded
            add(pluralStringResource(plural, result.notStarted, result.notStarted))
        }
        if (result.skipped > 0) {
            add(
                pluralStringResource(
                    MailR.plurals.mail_review_result_skipped,
                    result.skipped,
                    result.skipped,
                ),
            )
        }
    }
    val colors = MaterialTheme.colorScheme
    Column(
        Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (parts.isNotEmpty()) {
            Text(
                parts.joinToString(" · "),
                style = MaterialTheme.typography.bodyMedium,
                color = if (result.failed > 0) colors.error else colors.onSurfaceVariant,
            )
        }
        if (result.rateLimited) {
            Text(
                stringResource(MailR.string.mail_review_rate_limited),
                style = MaterialTheme.typography.bodyMedium,
                color = colors.onSurfaceVariant,
            )
        }
    }
}

@StringRes
private fun mailDraftStatusLabel(
    entry: Entry?,
    member: MailDraftBatchMember? = null,
): Int {
    val draft = entry?.draft
    val status = member.effectiveStatus(draft)
    return when {
        entry?.unavailable == true || member?.isAvailable == false ->
            MailR.string.mail_review_unavailable
        entry?.writing == MailDraftModel.Write.Send -> UiR.string.composer_sending
        entry?.writing == MailDraftModel.Write.Delete -> MailR.string.mail_review_discarding
        status == null ->
            if (entry == null) MailR.string.mail_review_loading
            else MailR.string.mail_review_read_failed
        status == MailDraftStatus.SENT &&
            (member?.bounced == true || !draft?.bounces.isNullOrEmpty()) ->
            MailR.string.mail_review_bounced
        draft?.gmailReview == GmailReviewState.APPROVAL ->
            MailR.string.mail_review_gmail_read_required
        draft?.gmailReview == GmailReviewState.TRASHING ->
            MailR.string.mail_review_gmail_trash_unknown
        draft?.gmailReview == GmailReviewState.TRASHED -> MailR.string.mail_review_gmail_trashed
        member.needsReconnect(draft) -> UiR.string.settings_account_reconnect
        else ->
            when (status) {
                MailDraftStatus.DRAFT -> MailR.string.mail_review_draft_status
                MailDraftStatus.QUEUED -> MailR.string.mail_review_queued
                MailDraftStatus.SENDING -> UiR.string.composer_sending
                MailDraftStatus.SENT -> MailR.string.mail_review_sent
                MailDraftStatus.DELETED -> MailR.string.mail_review_deleted
            }
    }
}

@Composable
private fun MailReviewNotice(
    @StringRes label: Int,
    isError: Boolean = false,
) {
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
private fun MailDraft.subjectLabel(): String = subject.ifBlank {
    stringResource(MailR.string.mail_review_no_subject)
}

@Composable
private fun MailReviewDraft.subjectLabel(): String = subject.ifBlank {
    stringResource(MailR.string.mail_review_no_subject)
}

@StringRes
private fun mailDraftErrorLabel(problem: Error?): Int? =
    when (problem) {
        Error.ReadFailed -> MailR.string.mail_review_read_failed
        Error.GmailReadTimeout -> null
        Error.RateLimited -> MailR.string.mail_review_rate_limited
        Error.SendTemporarilyRejected -> MailR.string.mail_review_send_temporarily_rejected
        Error.ReviewChanged -> MailR.string.mail_review_changed
        Error.WriteRejected -> MailR.string.mail_review_write_rejected
        Error.SendUnconfirmed -> MailR.string.mail_review_send_unconfirmed
        Error.DeleteUnconfirmed -> MailR.string.mail_review_delete_unconfirmed
        null -> null
    }

private val mailDraftFooterStatusLabels =
    listOf(
        MailR.string.mail_review_read_failed,
        MailR.string.mail_review_rate_limited,
        MailR.string.mail_review_send_temporarily_rejected,
        MailR.string.mail_review_changed,
        MailR.string.mail_review_write_rejected,
    )

private val mailBatchFooterStatusLabels =
    listOf(
        MailR.string.mail_review_batch_switch_check_failed,
        MailR.string.mail_review_rate_limited,
    )
