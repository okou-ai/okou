package ai.okou.android.chat

import ai.okou.android.SettingsDivider
import ai.okou.android.SettingsGroup
import ai.okou.android.SettingsSheet
import ai.okou.android.SettingsSheetFeedback
import ai.okou.android.SettingsSheetScroll
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.currentSettingsSheetSnackbarClearance
import ai.okou.android.currentWindowSizeDp
import ai.okou.android.designsystem.components.actions.OkouFloatingSurface
import ai.okou.android.designsystem.components.listsandrows.OkouListDefaults
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.conversation.R
import ai.okou.android.isShortWindowHeight
import ai.okou.android.restoreFocusIfKeyboard
import ai.okou.android.workflowLabel
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first

private data class QueueFocus(
    val id: String,
    val index: Int,
    val entries: List<ConversationMessage>,
) {
    fun adjacentIndexIn(remaining: List<ConversationMessage>): Int {
        val indexById = remaining.withIndex().associate { it.value.message.id to it.index }
        return (index + 1..entries.lastIndex).firstNotNullOfOrNull {
            indexById[entries[it].message.id]
        }
            ?: (index - 1 downTo 0).firstNotNullOfOrNull { indexById[entries[it].message.id] }
            ?: index.coerceAtMost(remaining.lastIndex)
    }
}

@Composable
fun ConversationQueueButton(
    count: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val label = stringResource(R.string.conversation_queue_count, count)
    val badge = if (count > 99) "99+" else count.toString()
    // It sits beside the chat's floating "…" control, so it is the same floating circle; its count
    // is neutral ink, since amber is kept for a primary commit.
    OkouFloatingSurface(
        onClick,
        modifier
            .padding(horizontal = 4.dp)
            .size(OkouControl.minimumTarget)
            .semantics { contentDescription = label }
            .testTag("open_conversation_queue"),
    ) {
        Box(contentAlignment = Alignment.Center) {
            BadgedBox(
                badge = {
                    Badge(
                        containerColor = MaterialTheme.colorScheme.onSurface,
                        contentColor = MaterialTheme.colorScheme.surface,
                    ) {
                        Text(
                            badge,
                            Modifier.semantics { hideFromAccessibility() },
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                },
            ) {
                Icon(
                    painterResource(UiR.drawable.okou_ic_schedule),
                    null,
                    Modifier.size(OkouIconSize.toolbar),
                )
            }
        }
    }
}

@Composable
fun ConversationQueueModal(
    entries: List<ConversationMessage>,
    controls: ConversationRunControls?,
    snackbar: SnackbarHostState?,
    position: LazyListState,
    onDismiss: () -> Unit,
) {
    val window = currentWindowSizeDp()
    val fullScreen = isShortWindowHeight(window.height)
    val density = LocalDensity.current
    val titleFocus = remember { FocusRequester() }
    // Restoration can show an empty queue before history loads. Hold the first populated height.
    var openedHeight by remember(window, density) { mutableIntStateOf(0) }
    val panelHeight =
        when {
            fullScreen -> Modifier.fillMaxHeight()
            openedHeight > 0 -> Modifier.height(with(density) { openedHeight.toDp() })
            entries.isNotEmpty() ->
                Modifier.onSizeChanged { if (openedHeight == 0) openedHeight = it.height }
            else -> Modifier
        }
    SettingsSheet(
        title = stringResource(R.string.conversation_queue_count, entries.size),
        onDismiss = onDismiss,
        modifier = panelHeight,
        scroll = SettingsSheetScroll.None,
        fullScreenInShortWindow = true,
        showBack = true,
        titleFocus = titleFocus,
        feedback =
            snackbar?.let {
                SettingsSheetFeedback(
                    it,
                    modifier = Modifier.testTag("queue_control_feedback"),
                    manageTimeout = false,
                )
            },
    ) {
        if (entries.isEmpty())
            Text(
                stringResource(R.string.conversation_queue_empty),
                Modifier.padding(horizontal = OkouSpace.xxxl, vertical = OkouSpace.xl),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
        ConversationQueue(entries, controls, titleFocus, position)
    }
}

@Composable
private fun ConversationQueue(
    entries: List<ConversationMessage>,
    controls: ConversationRunControls?,
    titleFocus: FocusRequester,
    position: LazyListState,
) {
    var focused by remember { mutableStateOf<QueueFocus?>(null) }
    val input = LocalInputModeManager.current
    val latestEntries by rememberUpdatedState(entries)
    val requesters = remember { mutableStateMapOf<String, FocusRequester>() }
    LaunchedEffect(entries) {
        val previous = focused ?: return@LaunchedEffect
        val currentIndex = entries.indexOfFirst { it.message.id == previous.id }
        if (currentIndex >= 0) {
            focused = previous.copy(index = currentIndex, entries = entries)
            return@LaunchedEffect
        }
        if (entries.isEmpty()) {
            focused = null
            titleFocus.restoreFocusIfKeyboard(input)
            return@LaunchedEffect
        }
        val nextIndex = previous.adjacentIndexIn(entries)
        val nextId = entries[nextIndex].message.id
        if (position.layoutInfo.visibleItemsInfo.none { it.key == nextId }) {
            position.scrollToItem(nextIndex)
        }
        val nextFocus = snapshotFlow { requesters[nextId] }.filterNotNull().first()
        if (focused !== previous) return@LaunchedEffect
        focused = null
        if (!nextFocus.restoreFocusIfKeyboard(input)) {
            titleFocus.restoreFocusIfKeyboard(input)
        }
    }
    if (entries.isEmpty()) return
    val label = stringResource(R.string.conversation_queue)
    SettingsGroup {
        LazyColumn(
            Modifier.fillMaxWidth().testTag("conversation_queue").semantics {
                contentDescription = label
            },
            state = position,
            contentPadding = PaddingValues(bottom = currentSettingsSheetSnackbarClearance()),
        ) {
            itemsIndexed(entries, key = { _, entry -> entry.message.id }) { index, entry ->
                val id = entry.message.id
                val focus = remember { FocusRequester() }
                DisposableEffect(id, focus) {
                    requesters[id] = focus
                    onDispose { requesters.remove(id, focus) }
                }
                if (index > 0)
                    SettingsDivider(startInset = OkouListDefaults.DividerInsetWithLeading)
                QueueRow(
                    entry,
                    controls,
                    modifier =
                        Modifier.focusRequester(focus)
                            .onFocusChanged { state ->
                                if (state.hasFocus) focused = QueueFocus(id, index, entries)
                                else if (
                                    focused?.id == id && latestEntries.any { it.message.id == id }
                                )
                                    focused = null
                            }
                            .focusable(),
                    beforeAction = { if (focused?.id == id) focus.restoreFocusIfKeyboard(input) },
                )
            }
        }
    }
}

@Composable
private fun QueueRow(
    entry: ConversationMessage,
    controls: ConversationRunControls?,
    modifier: Modifier,
    beforeAction: () -> Unit,
) {
    val message = entry.message
    val skip = controls?.skip(message.id)
    val summary =
        remember(message) {
            message.queuedWorkflow?.name ?: message.blocks.userSummaryText()
        }
    val metadata =
        stringResource(
            workflowLabel(
                R.string.conversation_queue_automation,
                R.string.conversation_queue_skill_automation,
            ),
        )
    val action = stringResource(R.string.conversation_skip_automation)
    ListItem(
        modifier = modifier.fillMaxWidth().testTag("message_${message.id}"),
        colors =
            ListItemDefaults.colors(
                containerColor = Color.Transparent,
                disabledContainerColor = Color.Transparent,
            ),
        leadingContent = {
            Icon(
                painterResource(UiR.drawable.okou_ic_schedule),
                null,
                Modifier.size(OkouIconSize.standard),
            )
        },
        supportingContent =
            if (summary.isNotBlank()) {
                { Text(metadata) }
            } else null,
        trailingContent = {
            IconButton(
                onClick = {
                    beforeAction()
                    skip?.invoke()
                },
                enabled = skip != null,
                modifier =
                    Modifier.size(OkouControl.minimumTarget).semantics {
                        contentDescription = "$action, ${summary.ifBlank { metadata }}"
                    },
            ) {
                Icon(
                    painterResource(UiR.drawable.okou_ic_close),
                    null,
                    Modifier.size(OkouIconSize.toolbar),
                )
            }
        },
    ) {
        Text(summary.ifBlank { metadata }, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}
