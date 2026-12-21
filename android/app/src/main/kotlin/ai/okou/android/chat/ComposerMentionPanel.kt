package ai.okou.android.chat

import ai.okou.android.OkouTypography
import ai.okou.android.R
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.retainSearchResultsWhileComposing
import ai.okou.android.settingsRowRipple
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
private fun mentionRowHeight() =
    with(LocalDensity.current) { maxOf(56.dp, OkouTypography.labelLarge.lineHeight.toDp() + 16.dp) }

@Composable
internal fun mentionPanelHeight(anchor: IntRect, appBarHeight: Dp): Int? =
    composerSuggestionPanelHeight(anchor, appBarHeight, mentionRowHeight())

@Composable
internal fun currentComposerMentionSource(model: ChatComposerModel): ComposerMentionSource {
    val source = checkNotNull(model.mentionSource)
    val initial = remember(model) { model.currentMentionSource() }
    return source.collectAsStateWithLifecycle(initialValue = initial).value
}

@Composable
internal fun ComposerMentionPickerContent(
    model: ChatComposerModel,
    picker: ComposerSuggestionPickerState,
    select: (ComposerMentionTarget) -> Unit,
) {
    val source = currentComposerMentionSource(model)
    val query = picker.committedQuery.trim()
    val displayed =
        key(picker, query) {
            retainSearchResultsWhileComposing(source, picker.hasPendingInput)
        }
    val candidates = remember(displayed, query) { displayed.candidates(query) }
    ComposerSuggestionPickerLayout(
        picker,
        stringResource(R.string.composer_mention_search),
        "composer-mention-search",
        mentionRowHeight(),
    ) {
        ComposerMentionRows(
            displayed,
            candidates,
            picker.position,
            null,
            focusableRows = true,
            select = select,
        )
    }
}

@Composable
internal fun ComposerMentionRows(
    source: ComposerMentionSource,
    candidates: List<MentionCandidate>,
    position: LazyListState,
    highlighted: ComposerMentionTarget?,
    focusableRows: Boolean,
    interactive: Boolean = true,
    select: (ComposerMentionTarget) -> Unit,
) {
    if (candidates.isEmpty()) {
        val label =
            if (source.isEmpty) R.string.composer_mention_empty
            else R.string.composer_mention_no_match
        Text(
            stringResource(label),
            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 12.dp).semantics {
                liveRegion = LiveRegionMode.Polite
            },
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
        return
    }
    LazyColumn(Modifier.fillMaxWidth(), state = position) {
        items(
            candidates,
            key = {
                when (val target = it.target) {
                    is ComposerMentionTarget.Chat -> "chat:${target.threadId}"
                    is ComposerMentionTarget.Computer -> "computer:${target.deviceId}"
                    is ComposerMentionTarget.Project -> "project:${target.projectId}"
                }
            },
        ) { item ->
            MentionRow(item, item.target == highlighted, focusableRows, interactive, select)
        }
    }
}

@Composable
private fun MentionRow(
    candidate: MentionCandidate,
    highlighted: Boolean,
    focusable: Boolean,
    interactive: Boolean,
    select: (ComposerMentionTarget) -> Unit,
) {
    val target = candidate.target
    val project = target is ComposerMentionTarget.Project
    val description =
        stringResource(
            if (project) R.string.composer_mention_project_item
            else R.string.composer_mention_chat_item,
            target.title,
        )
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(8.dp)
    var focused by remember { mutableStateOf(false) }
    val active =
        LocalInputModeManager.current.inputMode == InputMode.Keyboard &&
            (highlighted || focusable && focused)
    val title =
        remember(candidate) {
            buildAnnotatedString {
                append(target.title.replace('\r', ' ').replace('\n', ' '))
                candidate.match?.let {
                    addStyle(SpanStyle(fontWeight = FontWeight.Bold), it.first, it.last + 1)
                }
            }
        }
    Surface(
        shape = shape,
        color = if (active) colors.secondaryContainer else Color.Transparent,
        contentColor = if (active) colors.onSecondaryContainer else colors.onSurface,
    ) {
        Row(
            Modifier.fillMaxWidth()
                .heightIn(min = 56.dp)
                .then(
                    if (active) Modifier.border(2.dp, colors.onSecondaryContainer, shape)
                    else Modifier,
                )
                .focusProperties { if (!focusable || !interactive) canFocus = false }
                .onFocusChanged { focused = it.isFocused }
                .then(
                    if (interactive) {
                        Modifier.clickable(
                            interactionSource = null,
                            indication = settingsRowRipple,
                            role = Role.Button,
                        ) {
                            select(target)
                        }
                    } else Modifier,
                )
                .semantics {
                    contentDescription = description
                    selected = active && highlighted
                }
                .padding(8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                painterResource(
                    if (project) UiR.drawable.okou_ic_folder else UiR.drawable.okou_ic_chat_bubble,
                ),
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = if (active) colors.onSecondaryContainer else colors.onSurfaceVariant,
            )
            Text(
                title,
                Modifier.clearAndSetSemantics {},
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
