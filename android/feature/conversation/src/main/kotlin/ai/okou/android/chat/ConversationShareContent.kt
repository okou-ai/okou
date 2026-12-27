package ai.okou.android.chat

import ai.okou.android.ConfirmedShareLink
import ai.okou.android.LatestCopyJob
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LiveTransitionContent
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.SettingsDivider
import ai.okou.android.SettingsGroup
import ai.okou.android.SettingsRow
import ai.okou.android.SettingsSheet
import ai.okou.android.SettingsSheetScroll
import ai.okou.android.ShareLinkAccess
import ai.okou.android.ShareLinkChoice
import ai.okou.android.ShareLinkNote
import ai.okou.android.ShareLinkPanelActions
import ai.okou.android.ShareLinkScopeChoices
import ai.okou.android.WithButtonFocusOutline
import ai.okou.android.WorkspaceMenu
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.api.generated.ConversationShareVisibilityAudience
import ai.okou.android.copyPlainTextWithFeedback
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.listsandrows.OkouActionRow
import ai.okou.android.designsystem.components.listsandrows.OkouGroupedItem
import ai.okou.android.designsystem.components.listsandrows.OkouListDefaults
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouAvatarSize
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouMotion
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.conversation.R
import ai.okou.android.rememberReducedMotion
import ai.okou.android.shareLinkScopeLabel
import ai.okou.android.state.rememberSavedKey
import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.layoutBounds
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.ensureActive

@Composable
fun ConversationShareSelectAll(visit: ConversationShareVisit) {
    val state by visit.state.collectAsStateWithLifecycle()
    val all = state.rows.isNotEmpty() && state.rows.size == state.selected.size
    OkouActionButton(
        label =
            stringResource(
                if (all) R.string.conversation_share_clear else R.string.conversation_share_all,
            ),
        onClick = visit::toggleAll,
        enabled = state.rows.isNotEmpty() && state.canChoose,
        treatment = OkouActionTreatment.Text,
    )
}

/**
 * iOS `ChatSharingRow`: the message as it stands in the chat, with a selection mark where the
 * avatar was. The whole row is one checkbox, so nothing inside it can be opened while choosing.
 */
@Composable
fun ConversationShareChoice(
    message: HistoryMessage,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    entry: ConversationMessage = ConversationMessage(message),
    artifacts: ConversationArtifactPresentation? = null,
    optionsText: OptionsText? = null,
) {
    val okou = LocalOkouColors.current
    val shape = RoundedCornerShape(OkouRadius.chat)
    val speaker =
        stringResource(
            if (message.role == HistoryRole.User) R.string.conversation_find_you
            else UiR.string.app_name,
        )
    val description =
        remember(message, speaker) {
            (listOf(speaker) +
                    message.blocks.mapNotNull { block ->
                        block.text.ifBlank { block.title }?.takeIf(String::isNotBlank)
                    })
                .joinToString("\n")
        }
    Box(modifier.fillMaxWidth().padding(bottom = OkouSpace.sm)) {
        // The selected ground reaches past the message, so the text keeps the page's margin.
        if (selected)
            Box(
                Modifier.matchParentSize()
                    .extendBy(OkouSpace.sm)
                    .background(okou.fillSelected, shape),
            )
        val markInset = OkouAvatarSize.message + OkouSpace.sm
        val markBesideBody = !LocalShowReplyAvatars.current && message.role != HistoryRole.User
        Box(
            Modifier.fillMaxWidth()
                .padding(start = if (markBesideBody) markInset else 0.dp)
                .heightIn(min = OkouControl.minimumTarget)
                .focusProperties { canFocus = false }
                .clearAndSetSemantics {},
        ) {
            ConversationMessageRow(
                entry,
                artifacts = artifacts,
                optionsText = optionsText,
                avatarInset = markInset,
            )
        }
        WithButtonFocusOutline(MaterialTheme.colorScheme.onSurface) {
            Box(
                Modifier.matchParentSize()
                    .clip(shape)
                    .toggleable(
                        value = selected,
                        interactionSource = null,
                        indication = ripple(focusRingShape = shape),
                        enabled = enabled,
                        role = Role.Checkbox,
                        onValueChange = { onClick() },
                    )
                    .semantics { contentDescription = description }
                    .testTag("conversation_share_choice_${message.id}"),
            )
        }
        // Keep the decorative check above the row ripple to preserve its 3:1 contrast.
        Box(Modifier.size(OkouAvatarSize.message), contentAlignment = Alignment.Center) {
            ConversationShareMark(selected)
        }
    }
}

/** Draws past the measured bounds by [space] on every side. */
private fun Modifier.extendBy(space: Dp): Modifier = layout { measurable, constraints ->
    val extra = space.roundToPx()
    val placeable = measurable.measure(constraints.offset(extra * 2, extra * 2))
    layout(constraints.maxWidth, constraints.maxHeight) { placeable.place(-extra, -extra) }
}

/** Round selection mark with the workspace action colors when checked. */
@Composable
private fun ConversationShareMark(selected: Boolean) {
    val okou = LocalOkouColors.current
    Box(
        Modifier.size(OkouControl.selectionMark)
            .background(
                if (selected) okou.primaryAction else MaterialTheme.colorScheme.background,
                CircleShape,
            )
            .border(
                OkouSpace.hairline,
                if (selected) okou.primaryAction else okou.tokens.controlBorder,
                CircleShape,
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (selected)
            Icon(
                painterResource(UiR.drawable.okou_ic_check),
                null,
                Modifier.size(OkouIconSize.badge),
                tint = okou.onPrimaryAction,
            )
    }
}

@Composable
fun ConversationShareMessage(
    message: HistoryMessage,
    modifier: Modifier = Modifier,
    sharedNames: Map<String, String> = emptyMap(),
    optionsText: OptionsText? = null,
    htmlPreviewEnabled: Boolean = false,
    artifactParser: ConversationArtifactParser? = null,
) {
    val colors = MaterialTheme.colorScheme
    val foreground = colors.onSurface
    val mutedForeground = colors.onSurfaceVariant
    val quoteBorderColor = colors.outlineVariant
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
                                artifactParser = artifactParser,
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

/**
 * iOS `ChatSharingFooter`: who can open the link and the button that makes it, on the selection
 * itself. The created link opens over it.
 */
@Composable
fun ConversationShareActions(
    visit: ConversationShareVisit,
    workspaceName: String?,
    chatFormsEnabled: Boolean = false,
    artifactParser: ConversationArtifactParser? = null,
    onDone: () -> Unit,
) {
    val state = visit.state.collectAsStateWithLifecycle().value
    val creating =
        state.panel == null &&
            (state.progress == ConversationShareProgress.Creating ||
                state.progress == ConversationShareProgress.Checking)
    val note =
        state.problem?.label()
            ?: when {
                state.rows.isEmpty() && state.progress == null -> R.string.conversation_share_empty
                else -> R.string.conversation_share_only_selected
            }
    Column(
        Modifier.widthIn(max = ConversationContentMaxWidth)
            .fillMaxWidth()
            .padding(horizontal = OkouSpace.lg, vertical = OkouSpace.sm),
        verticalArrangement = Arrangement.spacedBy(OkouSpace.sm),
    ) {
        Text(
            stringResource(note),
            Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.labelMedium,
            color =
                if (state.problem != null && !state.outcomeUnconfirmed)
                    MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm),
        ) {
            ConversationShareAudienceMenu(
                state.audience,
                enabled = state.canSelectAudience,
                visit::selectAudience,
                Modifier.weight(1f),
            )
            OkouActionButton(
                label =
                    stringResource(
                        when {
                            creating -> R.string.conversation_share_creating
                            state.outcomeUnconfirmed -> R.string.conversation_share_create
                            else -> R.string.conversation_share_action
                        },
                    ),
                onClick = visit::create,
                modifier = Modifier.testTag("conversation_share_create"),
                enabled = state.canCreate,
                pending = creating,
            )
        }
    }
    ConversationShareSheet(visit, workspaceName, chatFormsEnabled, artifactParser, onDone)
}

@Composable
private fun ConversationShareAudienceMenu(
    audience: ConversationShareVisibilityAudience,
    enabled: Boolean,
    select: (ConversationShareVisibilityAudience) -> Unit,
    modifier: Modifier = Modifier,
) {
    var open by remember { mutableStateOf(false) }
    Box(modifier) {
        OkouActionButton(
            label = stringResource(audience.label()),
            onClick = { open = true },
            modifier = Modifier.testTag("conversation_share_audience"),
            enabled = enabled,
            treatment = OkouActionTreatment.Text,
            contentPadding = PaddingValues(),
            leadingIcon = {
                Icon(painterResource(audience.icon()), null, Modifier.size(OkouIconSize.inline))
            },
        )
        WorkspaceMenu(
            open && enabled,
            ConversationShareVisibilityAudience.entries.reversed().map { choice ->
                WorkspaceMenuItem(
                    stringResource(choice.label()),
                    choice.icon(),
                    selected = choice == audience,
                ) {
                    open = false
                    select(choice)
                }
            },
            close = { open = false },
            alignment = Alignment.Start,
        )
    }
}

@StringRes
private fun ConversationShareVisibilityAudience.label() =
    when (this) {
        ConversationShareVisibilityAudience.PRIVATE -> UiR.string.okou_access_only_me
        ConversationShareVisibilityAudience.ORGANIZATION -> R.string.conversation_share_workspace
        ConversationShareVisibilityAudience.PUBLIC -> UiR.string.okou_link_public
    }

@DrawableRes
private fun ConversationShareVisibilityAudience.icon() =
    when (this) {
        ConversationShareVisibilityAudience.PRIVATE -> UiR.drawable.okou_ic_lock
        ConversationShareVisibilityAudience.ORGANIZATION -> UiR.drawable.okou_ic_group
        ConversationShareVisibilityAudience.PUBLIC -> UiR.drawable.okou_ic_language
    }

@Composable
fun ConversationShareChrome(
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
        enterMillis = OkouMotion.pressMillis,
        enterDelayMillis = 0,
        exitMillis = OkouMotion.pressMillis,
        contentAlignment = alignment,
        fillMaxSize = false,
        content = content,
    )
}

@Composable
fun ConversationShareSheet(
    visit: ConversationShareVisit,
    workspaceName: String?,
    chatFormsEnabled: Boolean = false,
    artifactParser: ConversationArtifactParser? = null,
    onDone: () -> Unit,
) {
    val state = visit.state.collectAsStateWithLifecycle().value
    val panel = state.panel ?: return
    val options = LocalConversationBuiltInCards.current?.optionsActions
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
    var copiedLink by rememberSavedKey()
    var linkNotice by remember(panel, state.link?.id) { mutableStateOf<ShareLinkNotice?>(null) }
    val actionLabels =
        when (panel) {
            ConversationSharePanel.Review ->
                listOf(
                    R.string.conversation_share_create,
                    R.string.conversation_share_creating,
                    UiR.string.chat_project_checking,
                )
            ConversationSharePanel.Link -> listOf(UiR.string.chat_attachment_done)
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
                listOf(UiR.string.okou_link_save_failed, R.string.conversation_share_access_changed)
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
                        else R.string.conversation_share_chat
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
                            ShareLinkNote(
                                stringResource(R.string.conversation_share_snapshot_hint),
                                Modifier.padding(vertical = 8.dp),
                            )
                        }
                        itemsIndexed(selected, key = { _, it -> it.message.id }) { index, row ->
                            OkouGroupedItem(index, selected.size) {
                                CompositionLocalProvider(
                                    LocalMarkdownTimeFormat provides markdownTimeFormat,
                                    LocalHtmlViewport provides htmlViewport,
                                ) {
                                    ConversationShareMessage(
                                        row.message,
                                        Modifier.fillMaxWidth()
                                            .padding(horizontal = OkouSpace.lg)
                                            .padding(vertical = OkouSpace.md),
                                        sharedNames = sharedNames,
                                        optionsText = optionsText,
                                        htmlPreviewEnabled = htmlViewport != null,
                                        artifactParser = artifactParser,
                                    )
                                }
                            }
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
                            copyOnOpen = copiedLink != link.id,
                            visit::manageAccess,
                            showNotice = {
                                copiedLink = link.id
                                linkNotice = it
                            },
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
    copyOnOpen: Boolean,
    manage: () -> Unit,
    showNotice: (ShareLinkNotice?) -> Unit,
) {
    val clipboard = LocalClipboard.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val copyJob = remember { LatestCopyJob() }
    val reportNotice by rememberUpdatedState(showNotice)
    val url = remember(link.id) { conversationShareUrl(link.id).toString() }
    fun copy() {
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
    }
    // iOS puts a new link on the clipboard as soon as it exists.
    LaunchedEffect(link.id, copyOnOpen) { if (copyOnOpen) copy() }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(OkouSpace.md)) {
        if (link.accessConfirmed) ConfirmedShareLink(url)
        else ShareLinkAccess(link.scopeLabel(workspaceName), confirmed = false)
        SettingsGroup {
            SettingsRow(
                stringResource(R.string.conversation_share_who_can_view),
                leading = null,
                value = link.scopeLabel(workspaceName).takeIf { link.accessConfirmed },
                onClick = {
                    copyJob.cancel()
                    manage()
                },
                modifier = Modifier.testTag("conversation_share_access"),
            )
            if (link.accessConfirmed) {
                SettingsDivider(startInset = OkouListDefaults.DividerInset)
                OkouActionRow(
                    stringResource(UiR.string.okou_copy_link),
                    UiR.drawable.okou_ic_content_copy,
                    onClick = ::copy,
                )
                if (link.audience != ConversationShareVisibilityAudience.PRIVATE) {
                    SettingsDivider(startInset = OkouListDefaults.DividerInset)
                    OkouActionRow(
                        stringResource(UiR.string.okou_share_link),
                        UiR.drawable.okou_ic_share,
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
                    )
                }
            }
        }
        ShareLinkNote(stringResource(R.string.conversation_share_snapshot_hint))
    }
}

@Composable
private fun ConversationShareLink.scopeLabel(workspaceName: String?): String {
    return shareLinkScopeLabel(
        audience.label(),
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
