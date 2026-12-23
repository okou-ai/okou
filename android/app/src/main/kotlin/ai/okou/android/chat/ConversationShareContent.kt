package ai.okou.android.chat

import ai.okou.android.ConfirmedShareLink
import ai.okou.android.LatestCopyJob
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LiveTransitionContent
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouLinearProgressIndicator
import ai.okou.android.OkouMotion
import ai.okou.android.R
import ai.okou.android.SettingsSheet
import ai.okou.android.SettingsSheetScroll
import ai.okou.android.ShareLinkAccess
import ai.okou.android.ShareLinkChoice
import ai.okou.android.ShareLinkNote
import ai.okou.android.ShareLinkPanelActions
import ai.okou.android.ShareLinkScopeChoices
import ai.okou.android.ShareLinkTextInset
import ai.okou.android.WithButtonFocusOutline
import ai.okou.android.api.generated.ConversationShareVisibilityAudience
import ai.okou.android.copyPlainTextWithFeedback
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.rememberReducedMotion
import ai.okou.android.shareLinkScopeLabel
import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.annotation.StringRes
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.layout.layoutBounds
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.ensureActive

@Composable
internal fun ConversationShareSelectAll(visit: ConversationShareVisit) {
    val state by visit.state.collectAsStateWithLifecycle()
    val all = state.rows.isNotEmpty() && state.rows.size == state.selected.size
    OkouActionButton(
        label =
            stringResource(
                if (all) R.string.conversation_share_clear else R.string.conversation_share_all,
            ),
        onClick = visit::toggleAll,
        enabled = state.rows.isNotEmpty() && state.progress == null && state.panel == null,
        treatment = OkouActionTreatment.Text,
    )
}

@Composable
internal fun ConversationShareChoice(
    message: HistoryMessage,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    optionsText: OptionsText? = null,
) {
    val colors = MaterialTheme.colorScheme
    val shape = MaterialTheme.shapes.medium
    WithButtonFocusOutline(if (selected) colors.onSecondaryContainer else colors.onSurface) {
        Surface(
            modifier
                .fillMaxWidth()
                .clip(shape)
                .heightIn(min = 48.dp)
                .toggleable(
                    value = selected,
                    interactionSource = null,
                    indication = ripple(focusRingShape = shape),
                    role = Role.Checkbox,
                    onValueChange = { onClick() },
                )
                .testTag("conversation_share_choice_${message.id}"),
            color = if (selected) colors.secondaryContainer else colors.background,
            contentColor = if (selected) colors.onSecondaryContainer else colors.onBackground,
            shape = shape,
        ) {
            Row(
                Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Checkbox(checked = selected, onCheckedChange = null)
                ConversationShareMessage(
                    message,
                    Modifier.weight(1f),
                    selected = selected,
                    optionsText = optionsText,
                )
            }
        }
    }
}

@Composable
internal fun ConversationShareMessage(
    message: HistoryMessage,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    sharedNames: Map<String, String> = emptyMap(),
    optionsText: OptionsText? = null,
    htmlPreviewEnabled: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    val foreground = if (selected) colors.onSecondaryContainer else colors.onSurface
    val mutedForeground = if (selected) colors.onSecondaryContainer else colors.onSurfaceVariant
    val quoteBorderColor = if (selected) colors.onSecondaryContainer else colors.outlineVariant
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            stringResource(
                if (message.role == HistoryRole.User) R.string.conversation_find_you
                else UiR.string.app_name,
            ),
            style = MaterialTheme.typography.titleSmall,
            color = foreground,
        )
        if (message.role == HistoryRole.User) {
            if (message.blocks.any { it.kind != HistoryBlockKind.Attachment }) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    UserMessageBlocks(
                        blocks = message.blocks,
                        style = MaterialTheme.typography.bodyLarge,
                        foreground = foreground,
                        mutedForeground = mutedForeground,
                        quoteBorderColor = quoteBorderColor,
                        trigger = message.trigger,
                        forShare = true,
                    )
                }
            } else if (message.blocks.isNotEmpty()) {
                // With only attachments and no brief, the public projection uses the workflow name.
                val workflow = message.trigger?.origin as? HistoryTriggerOrigin.Workflow
                workflow
                    ?.name
                    ?.trim(Char::isWebWhitespace)
                    ?.takeIf { it.isNotEmpty() }
                    ?.let {
                        Text(it, style = MaterialTheme.typography.bodyLarge, color = foreground)
                    }
            }
            for (block in message.blocks) {
                if (block.kind == HistoryBlockKind.Attachment) {
                    block.sharedFilename(sharedNames)?.takeIf(String::isNotBlank)?.let { title ->
                        Text(
                            title,
                            style = MaterialTheme.typography.bodyMedium,
                            color = mutedForeground,
                        )
                    }
                }
            }
        } else {
            for ((index, block) in message.blocks.withIndex()) {
                when (block.kind) {
                    HistoryBlockKind.WorkflowRecap ->
                        WorkflowRecapCard(
                            checkNotNull(block.workflowRecap),
                            message.id,
                            links = null,
                        )
                    HistoryBlockKind.Text ->
                        if (message.role == HistoryRole.Assistant) {
                            HistoryMarkdown(
                                block.text,
                                MaterialTheme.typography.bodyLarge.copy(color = foreground),
                                artifacts = null,
                                messageId = "${message.id}/$index",
                                artifactTurnKey = message.id,
                                compactReply = true,
                                readOnlyLabels = true,
                                readOnlyOptions = optionsText,
                                readOnlyHtmlPreview = htmlPreviewEnabled,
                                onHighlightedContainer = selected,
                            )
                        } else {
                            Text(
                                block.text,
                                style = MaterialTheme.typography.bodyLarge,
                                color = foreground,
                            )
                        }
                    HistoryBlockKind.Attachment ->
                        block.title?.takeIf(String::isNotBlank)?.let { title ->
                            Text(
                                title,
                                style = MaterialTheme.typography.bodyMedium,
                                color = mutedForeground,
                            )
                        }
                    HistoryBlockKind.Reference,
                    HistoryBlockKind.Feedback ->
                        ConversationMeta(
                            block.title ?: stringResource(R.string.history_reference),
                            color = mutedForeground,
                        )
                    HistoryBlockKind.QuestionAnswer ->
                        Text(
                            block.text,
                            style = MaterialTheme.typography.bodyLarge,
                            color = foreground,
                        )
                    HistoryBlockKind.Voice,
                    HistoryBlockKind.Error,
                    HistoryBlockKind.Unsupported -> Unit
                }
            }
        }
    }
}

@Composable
internal fun ConversationShareActions(
    visit: ConversationShareVisit,
    workspaceName: String?,
    chatFormsEnabled: Boolean = false,
    onDone: () -> Unit,
) {
    val state = visit.state.collectAsStateWithLifecycle().value
    val inputMode = LocalInputModeManager.current
    val previewFocus = remember { FocusRequester() }
    var previewFocused by remember { mutableStateOf(false) }
    var restorePreviewFocus by remember { mutableStateOf(false) }
    LaunchedWhenInteractive(state.panel, restorePreviewFocus) {
        if (state.panel == null && restorePreviewFocus) {
            restorePreviewFocus = false
            previewFocus.requestFocus()
        }
    }
    Column(Modifier.widthIn(max = ConversationContentMaxWidth).fillMaxWidth()) {
        HorizontalDivider()
        if (state.progress == ConversationShareProgress.Preparing) {
            OkouLinearProgressIndicator(
                Modifier.fillMaxWidth().height(4.dp).semantics {
                    liveRegion = LiveRegionMode.Polite
                },
            )
        }
        if (state.panel == null) {
            val issue =
                state.problem?.label()
                    ?: R.string.conversation_share_empty.takeIf {
                        state.rows.isEmpty() && state.progress == null
                    }
            issue?.let {
                Text(
                    stringResource(it),
                    Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp).semantics {
                        liveRegion = LiveRegionMode.Polite
                    },
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                stringResource(R.string.conversation_share_selected, state.selected.size),
                Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodyMedium,
            )
            OkouActionButton(
                label = stringResource(R.string.conversation_share_preview),
                onClick = {
                    restorePreviewFocus =
                        previewFocused && inputMode.inputMode == InputMode.Keyboard
                    visit.review()
                },
                modifier =
                    Modifier.focusRequester(previewFocus)
                        .onFocusChanged { previewFocused = it.isFocused }
                        .testTag("conversation_share_preview"),
                enabled = state.selected.isNotEmpty() && state.progress == null,
            )
        }
    }
    ConversationShareSheet(visit, workspaceName, chatFormsEnabled, onDone)
}

@Composable
internal fun ConversationShareChrome(
    conversationId: String?,
    sharing: Boolean,
    alignment: Alignment,
    transitionKey: Any? = conversationId,
    content: @Composable (Boolean) -> Unit,
) {
    val viewport = LocalWindowInfo.current.containerSize
    val reducedMotion = rememberReducedMotion()
    val activeSharing = sharing && conversationId != null
    val transition =
        key(transitionKey, viewport, reducedMotion) {
            updateTransition(activeSharing, label = "Conversation share selection")
        }
    LiveTransitionContent(
        transition,
        enterMillis = OkouMotion.Short3,
        enterDelayMillis = 0,
        exitMillis = OkouMotion.Short3,
        contentAlignment = alignment,
        fillMaxSize = false,
        content = content,
    )
}

@Composable
internal fun ConversationShareSheet(
    visit: ConversationShareVisit,
    workspaceName: String?,
    chatFormsEnabled: Boolean = false,
    onDone: () -> Unit,
) {
    val state = visit.state.collectAsStateWithLifecycle().value
    val panel = state.panel ?: return
    val options = LocalConversationActionCards.current?.optionsActions
    val optionsText =
        remember(visit, options, chatFormsEnabled) {
            options.textFor(visit.threadId, chatFormsEnabled)
        }
    val selected =
        remember(state.rows, state.selected) {
            state.rows.filter { it.message.id in state.selected }
        }
    val inputMode = LocalInputModeManager.current
    val panelFocus = remember { FocusRequester() }
    val busy = state.progress != null
    val close =
        if (
            panel == ConversationSharePanel.Link ||
                panel == ConversationSharePanel.Access ||
                state.outcomeUnconfirmed ||
                panel == ConversationSharePanel.Review && visit.replyId != null
        )
            onDone
        else visit::backFromPanel
    val back = if (panel == ConversationSharePanel.Access) visit::backFromPanel else null
    var linkNotice by remember(panel, state.link?.id) { mutableStateOf<ShareLinkNotice?>(null) }
    val actionLabels =
        when (panel) {
            ConversationSharePanel.Review ->
                listOf(
                    R.string.conversation_share_create,
                    R.string.conversation_share_creating,
                    UiR.string.chat_project_checking,
                )
            ConversationSharePanel.Link -> listOf(R.string.chat_attachment_done)
            ConversationSharePanel.Access ->
                listOf(UiR.string.instructions_save, UiR.string.settings_saving)
        }
    val statusLabels =
        when (panel) {
            ConversationSharePanel.Review ->
                buildList {
                    add(R.string.conversation_share_too_large)
                    add(R.string.conversation_share_failed)
                    add(R.string.conversation_share_unconfirmed)
                    if (visit.replyId != null) {
                        add(R.string.conversation_share_selection_changed)
                        add(UiR.string.okou_link_unavailable)
                    }
                }
            ConversationSharePanel.Link ->
                listOf(
                    UiR.string.okou_link_copied,
                    UiR.string.okou_link_copy_failed,
                    UiR.string.okou_link_handoff_failed,
                    UiR.string.okou_link_unavailable,
                )
            ConversationSharePanel.Access ->
                listOf(
                    UiR.string.okou_link_save_failed,
                    R.string.conversation_share_access_changed,
                )
        }
    val label =
        when {
            panel == ConversationSharePanel.Review &&
                state.progress == ConversationShareProgress.Checking ->
                UiR.string.chat_project_checking
            panel == ConversationSharePanel.Review &&
                state.progress == ConversationShareProgress.Creating ->
                R.string.conversation_share_creating
            panel == ConversationSharePanel.Access &&
                state.progress == ConversationShareProgress.Saving -> UiR.string.settings_saving
            else -> actionLabels.first()
        }
    SettingsSheet(
        page = panel,
        pageDepth = { if (it == ConversationSharePanel.Access) 1 else 0 },
        title =
            stringResource(
                when (panel) {
                    ConversationSharePanel.Review -> R.string.conversation_share_preview
                    ConversationSharePanel.Link ->
                        if (state.link != null) R.string.conversation_share_link_ready
                        else R.string.conversation_share_title
                    ConversationSharePanel.Access -> UiR.string.okou_manage_access
                },
            ),
        onDismiss = close,
        showBack = true,
        onBack = back,
        dismissible = !busy,
        fullScreenInShortWindow = true,
        animateSize = true,
        pageScroll = {
            if (it == ConversationSharePanel.Review) SettingsSheetScroll.None
            else SettingsSheetScroll.Body
        },
        pinActions = true,
        backFocus = panelFocus,
        modifier = Modifier.testTag("conversation_share_panel"),
        actions = {
            ShareLinkPanelActions(
                action = label,
                actionLabels = actionLabels,
                status = state.problem?.label() ?: linkNotice?.message,
                statusLabels = statusLabels,
                statusIsError =
                    if (state.problem != null)
                        !state.outcomeUnconfirmed && state.link?.accessConfirmed != false
                    else linkNotice?.isError == true,
                pending = busy,
                onClick =
                    when (panel) {
                        ConversationSharePanel.Review -> visit::create
                        ConversationSharePanel.Link -> onDone
                        ConversationSharePanel.Access -> visit::saveAccess
                    },
                enabled =
                    !busy &&
                        when (panel) {
                            ConversationSharePanel.Review -> state.canCreate
                            ConversationSharePanel.Link -> true
                            ConversationSharePanel.Access -> state.canSaveAccess
                        },
            )
        },
    ) { entryPanel ->
        when (entryPanel) {
            ConversationSharePanel.Review -> {
                val markdownTimeFormat = rememberMarkdownTimeFormat()
                val sharedNames = remember(selected) { selected.sharedAttachmentNames() }
                val position = rememberLazyListState()
                val host = LocalMarkdownHtmlPreview.current
                val htmlViewport =
                    remember(host, position) {
                        host?.let {
                            ConversationHtmlViewport(
                                isScrolling = { position.isScrollInProgress },
                                heights = it.heights,
                                start = it::start,
                            )
                        }
                    }
                // The opening focus belongs to Preview even when the scope rows scroll away.
                ShareAudienceOptions(
                    state.audience,
                    state.canSelectAudience,
                    workspaceName,
                    visit::selectAudience,
                ) { scopeChoices ->
                    LazyColumn(
                        Modifier.weight(1f, fill = false)
                            .testTag("conversation_share_review_content")
                            .then(
                                if (htmlViewport == null) Modifier
                                else Modifier.layoutBounds(htmlViewport.bounds),
                            ),
                        state = position,
                    ) {
                        item { scopeChoices() }
                        item {
                            HorizontalDivider()
                            ShareLinkNote(
                                stringResource(R.string.conversation_share_snapshot_hint),
                                Modifier.padding(vertical = 8.dp),
                            )
                        }
                        items(selected, key = { it.message.id }) { row ->
                            CompositionLocalProvider(
                                LocalMarkdownTimeFormat provides markdownTimeFormat,
                                LocalHtmlViewport provides htmlViewport,
                            ) {
                                ConversationShareMessage(
                                    row.message,
                                    Modifier.fillMaxWidth()
                                        .padding(horizontal = ShareLinkTextInset, vertical = 8.dp),
                                    sharedNames = sharedNames,
                                    optionsText = optionsText,
                                    htmlPreviewEnabled = htmlViewport != null,
                                )
                            }
                            HorizontalDivider()
                        }
                    }
                }
            }
            ConversationSharePanel.Link -> {
                LaunchedWhenInteractive(busy) {
                    if (!busy && inputMode.inputMode == InputMode.Keyboard)
                        panelFocus.requestFocus()
                }
                state.link?.let { link ->
                    key(link.id) {
                        ConversationShareResult(
                            link,
                            workspaceName,
                            visit::manageAccess,
                            showNotice = { linkNotice = it },
                        )
                    }
                }
            }
            ConversationSharePanel.Access -> {
                state.link?.let { link ->
                    ShareLinkAccess(link.scopeLabel(workspaceName), link.accessConfirmed)
                    ShareAudienceOptions(
                        state.audience,
                        state.canSelectAudience,
                        workspaceName,
                        visit::selectAudience,
                    )
                }
            }
        }
    }
}

@Composable
private fun ShareAudienceOptions(
    audience: ConversationShareVisibilityAudience,
    enabled: Boolean,
    workspaceName: String?,
    select: (ConversationShareVisibilityAudience) -> Unit,
    content: @Composable (scopeChoices: @Composable () -> Unit) -> Unit = { it() },
) {
    ShareLinkScopeChoices(
        heading = R.string.conversation_share_who_can_view,
        choices =
            listOf(
                ShareLinkChoice(
                    ConversationShareVisibilityAudience.PRIVATE,
                    UiR.string.okou_access_only_me,
                    stringResource(R.string.conversation_share_private_hint),
                ),
                ShareLinkChoice(
                    ConversationShareVisibilityAudience.ORGANIZATION,
                    R.string.conversation_share_workspace,
                    if (workspaceName.isNullOrBlank())
                        stringResource(R.string.conversation_share_workspace_hint)
                    else
                        stringResource(
                            R.string.conversation_share_named_workspace_hint,
                            workspaceName,
                        ),
                ),
                ShareLinkChoice(
                    ConversationShareVisibilityAudience.PUBLIC,
                    UiR.string.okou_link_public,
                    stringResource(UiR.string.okou_public_link_hint),
                ),
            ),
        selected = audience,
        enabled = enabled,
        onSelect = select,
        content = content,
    )
}

private data class ShareLinkNotice(@param:StringRes val message: Int, val isError: Boolean)

@Composable
private fun ConversationShareResult(
    link: ConversationShareLink,
    workspaceName: String?,
    manage: () -> Unit,
    showNotice: (ShareLinkNotice?) -> Unit,
) {
    val clipboard = LocalClipboard.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val copyJob = remember { LatestCopyJob() }
    val reportNotice by rememberUpdatedState(showNotice)
    val url = remember(link.id) { conversationShareUrl(link.id).toString() }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        ShareLinkAccess(link.scopeLabel(workspaceName), link.accessConfirmed)
        if (link.accessConfirmed) {
            ConfirmedShareLink(url)
            if (link.audience == ConversationShareVisibilityAudience.PRIVATE) {
                ShareLinkNote(stringResource(R.string.conversation_share_private_hint))
            }
            OkouActionButton(
                label = stringResource(UiR.string.okou_copy_link),
                onClick = {
                    copyJob.launch(scope) {
                        val notice =
                            clipboard.copyPlainTextWithFeedback(
                                url,
                                UiR.string.okou_link_copied,
                                UiR.string.okou_link_copy_failed,
                            )
                        ensureActive()
                        reportNotice(notice?.let { ShareLinkNotice(it.message, it.isError) })
                    }
                },
                treatment = OkouActionTreatment.Text,
            )
            if (link.audience != ConversationShareVisibilityAudience.PRIVATE)
                OkouActionButton(
                    label = stringResource(UiR.string.okou_share_link),
                    onClick = {
                        copyJob.cancel()
                        val intent =
                            Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_TEXT, url)
                            }
                        val handoffFailed =
                            try {
                                context.startActivity(Intent.createChooser(intent, null))
                                false
                            } catch (_: ActivityNotFoundException) {
                                true
                            } catch (_: SecurityException) {
                                true
                            }
                        reportNotice(
                            if (handoffFailed) {
                                ShareLinkNotice(
                                    UiR.string.okou_link_handoff_failed,
                                    isError = true,
                                )
                            } else null,
                        )
                    },
                    treatment = OkouActionTreatment.Text,
                )
        }
        OkouActionButton(
            label = stringResource(UiR.string.okou_manage_access),
            onClick = {
                copyJob.cancel()
                manage()
            },
            treatment = OkouActionTreatment.Text,
        )
    }
}

@Composable
private fun ConversationShareLink.scopeLabel(workspaceName: String?): String {
    val label =
        when (audience) {
            ConversationShareVisibilityAudience.PRIVATE -> UiR.string.okou_access_only_me
            ConversationShareVisibilityAudience.ORGANIZATION ->
                R.string.conversation_share_workspace
            ConversationShareVisibilityAudience.PUBLIC -> UiR.string.okou_link_public
        }
    return shareLinkScopeLabel(
        label,
        workspaceName.takeIf { audience == ConversationShareVisibilityAudience.ORGANIZATION },
    )
}

@StringRes
private fun ConversationShareProblem.label() =
    when (this) {
        ConversationShareProblem.ChangedSelection -> R.string.conversation_share_selection_changed
        ConversationShareProblem.TooLarge -> R.string.conversation_share_too_large
        ConversationShareProblem.CreateFailed -> R.string.conversation_share_failed
        ConversationShareProblem.Unconfirmed -> R.string.conversation_share_unconfirmed
        ConversationShareProblem.Unavailable -> UiR.string.okou_link_unavailable
        ConversationShareProblem.AccessChanged -> R.string.conversation_share_access_changed
        ConversationShareProblem.AccessFailed -> UiR.string.okou_link_save_failed
    }
