package ai.okou.android.chat

import ai.okou.android.OkouTypography
import ai.okou.android.committedSearchText
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.composer.R
import ai.okou.android.retainSearchResultsWhileComposing
import ai.okou.android.settingsRowRipple
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntRect

/** Make room for at least one title line and the resource type before opening the popup. */
@Composable
private fun mentionRowHeight() =
    with(LocalDensity.current) {
        maxOf(
            OkouControl.minimumTarget,
            messageLineHeight(OkouTypography.bodyLarge) +
                messageLineHeight(OkouTypography.bodySmall) +
                OkouSpace.sm * 2,
        )
    }

@Composable
internal fun mentionPanelHeight(anchor: IntRect, appBarHeight: Dp): Int? =
    composerSuggestionPanelHeight(anchor, appBarHeight, mentionRowHeight())

@Composable
internal fun ComposerMentionPickerContent(
    editor: ComposerTextController,
    projectId: String?,
    destination: MentionDestination,
    token: MentionToken,
    picker: ComposerSuggestionPickerState,
    select: (ComposerMentionTarget) -> Unit,
) {
    val query = picker.committedQuery.trim()
    val paths =
        workspaceMentions(
            editor,
            projectId,
            token.range.start,
            query.takeUnless { picker.hasPendingInput },
        )
    val choices = currentComposerMentionSource(editor, destination, query, paths)
    val source = choices.source
    val current = choices.candidates
    val candidates =
        key(editor, destination, picker, query) {
            val retained = retainSearchResultsWhileComposing(current, picker.hasPendingInput)
            if (retained === current) current
            else retained.mapNotNull { row -> current.firstOrNull { it == row } }
        }
    ComposerSuggestionPickerLayout(
        picker,
        stringResource(
            if (projectId != null) R.string.composer_paths_search
            else R.string.composer_mention_search,
        ),
        "composer-mention-search",
        mentionRowHeight(),
    ) {
        ComposerMentionRows(
            source,
            candidates,
            picker.position,
            null,
            focusableRows = true,
            select = { candidate ->
                // A committed edit can reach the field before its snapshotFlow collector runs.
                val latest = picker.input.committedSearchText() ?: picker.committedQuery
                val queryReady =
                    latest.trim() == query &&
                        (candidate.target !is ComposerMentionTarget.WorkspaceFile ||
                            !picker.hasPendingInput)
                if (queryReady && choices.accepts(candidate)) select(candidate.target)
            },
        )
    }
}

@Composable
fun ComposerMentionRows(
    source: ComposerMentionSource,
    candidates: List<MentionCandidate>,
    position: LazyListState,
    highlighted: ComposerMentionTarget?,
    focusableRows: Boolean,
    interactive: Boolean = true,
    select: (MentionCandidate) -> Unit,
) {
    val status =
        when {
            source.loading -> R.string.composer_mention_loading
            source.unavailable -> R.string.composer_mention_unavailable
            candidates.isNotEmpty() || source.workspace.status != null -> null
            source.isEmpty -> R.string.composer_mention_empty
            else -> R.string.composer_mention_no_match
        }
    LazyColumn(Modifier.fillMaxWidth(), state = position) {
        items(
            candidates,
            key = {
                when (val target = it.target) {
                    is ComposerMentionTarget.Chat -> "chat:${target.threadId}"
                    is ComposerMentionTarget.WorkspaceFile ->
                        "path:${target.workspaceId}:${target.entryKind}:${target.path}"
                    is ComposerMentionTarget.Computer -> "computer:${target.deviceId}"
                    is ComposerMentionTarget.Artifact -> "artifact:${target.artifactId}"
                }
            },
        ) { item ->
            MentionRow(item, item.target == highlighted, focusableRows, interactive, select)
        }
        for (label in listOfNotNull(source.workspace.status, status)) {
            item(key = label) {
                Text(
                    stringResource(label),
                    Modifier.fillMaxWidth().padding(OkouSpace.lg).semantics {
                        liveRegion = LiveRegionMode.Polite
                    },
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
    }
}

@Composable
private fun MentionRow(
    candidate: MentionCandidate,
    highlighted: Boolean,
    focusable: Boolean,
    interactive: Boolean,
    select: (MentionCandidate) -> Unit,
) {
    val target = candidate.target
    val path = target is ComposerMentionTarget.WorkspaceFile
    val kind = target.kind
    val type = stringResource(kind.label)
    val detail = candidate.sourceChat?.takeIf { it.isNotBlank() }?.let { "$type · $it" } ?: type
    val description =
        when (target) {
            is ComposerMentionTarget.Chat ->
                stringResource(R.string.composer_mention_chat_item, target.title)
            is ComposerMentionTarget.WorkspaceFile -> "$type, ${target.title}"
            else -> stringResource(R.string.composer_mention_resource_item, target.title, detail)
        }
    val colors = MaterialTheme.colorScheme
    val tokens = LocalOkouColors.current.tokens
    // iOS highlights a candidate with a `state-selected` fill at the control radius, inset 6 dp
    // from the panel's sides. Each row keeps the whole 48 dp touch target.
    val shape = RoundedCornerShape(OkouRadius.control)
    var focused by remember { mutableStateOf(false) }
    val active =
        LocalInputModeManager.current.inputMode == InputMode.Keyboard &&
            (highlighted || focusable && focused)
    val title =
        remember(candidate, type) {
            buildAnnotatedString {
                if (path) append("$type · ")
                val offset = length
                append(target.title.replace('\r', ' ').replace('\n', ' '))
                candidate.match?.let {
                    addStyle(
                        SpanStyle(fontWeight = FontWeight.SemiBold),
                        offset + it.first,
                        offset + it.last + 1,
                    )
                }
            }
        }
    Row(
        Modifier.fillMaxWidth()
            .padding(horizontal = OkouSpace.six)
            .clip(shape)
            .background(if (active) tokens.stateSelected else Color.Transparent)
            .heightIn(min = mentionRowHeight())
            .focusProperties { if (!focusable || !interactive) canFocus = false }
            .onFocusChanged { focused = it.isFocused }
            .then(
                if (interactive) {
                    Modifier.clickable(
                        interactionSource = null,
                        indication = settingsRowRipple,
                        role = Role.Button,
                    ) {
                        select(candidate)
                    }
                } else Modifier,
            )
            .semantics {
                contentDescription = description
                selected = active && highlighted
            }
            // With the 6 dp inset, the text starts 16 dp from the panel's edge (iOS).
            .padding(horizontal = OkouSpace.ten, vertical = OkouSpace.sm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm),
    ) {
        Icon(
            painterResource(kind.icon),
            contentDescription = null,
            modifier = Modifier.size(OkouIconSize.standard),
            tint = colors.onSurfaceVariant,
        )
        Column(Modifier.clearAndSetSemantics {}) {
            Text(
                title,
                style = MaterialTheme.typography.bodyLarge,
                color = colors.onSurface,
                maxLines = if (path) Int.MAX_VALUE else 2,
                overflow = if (path) TextOverflow.Clip else TextOverflow.Ellipsis,
            )
            if (!path)
                Text(
                    detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
        }
    }
}
