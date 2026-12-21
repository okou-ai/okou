package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.R
import ai.okou.android.SegmentedRowPosition
import ai.okou.android.WorkspaceToolDirectoryRow
import ai.okou.android.core.ui.R as UiR
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val cardShape = RoundedCornerShape(16.dp)
private val iconShape = RoundedCornerShape(8.dp)
private val cardGap = 8.dp
private val cardPadding = 8.dp

internal enum class WorkspaceSearchDirectory(
    val type: WorkspaceSearchType,
    @DrawableRes val icon: Int,
    @StringRes val staticSubtitle: Int,
) {
    Workflows(
        WorkspaceSearchType.Workflows,
        UiR.drawable.okou_ic_account_tree,
        R.string.chat_search_directory_workflows,
    ),
    Connectors(
        WorkspaceSearchType.Connectors,
        R.drawable.ic_extension,
        R.string.chat_search_directory_connectors,
    ),
    Artifacts(
        WorkspaceSearchType.Artifacts,
        UiR.drawable.okou_ic_description,
        R.string.chat_search_directory_artifacts,
    ),
    Computers(
        WorkspaceSearchType.Computers,
        UiR.drawable.okou_ic_computer,
        R.string.chat_search_directory_computers,
    ),
}

@Composable
internal fun WorkspaceSearchDirectoryEntries(
    directories: List<WorkspaceSearchDirectory>,
    workflowCount: Int?,
    connectedServiceCount: Int?,
    computerCount: Int? = null,
    enabled: Boolean,
    returnType: WorkspaceSearchType?,
    onReturnHandled: () -> Unit,
    onSelect: (WorkspaceSearchType) -> Unit,
) {
    val titles = directories.map { stringResource(it.type.label) }
    val titleStyle = MaterialTheme.typography.labelLarge
    val density = LocalDensity.current
    val input = LocalInputModeManager.current
    val columns = if (directories.size >= 4) 2 else directories.size.coerceAtLeast(1)
    // Directory rows own their horizontal insets. Reserve the same width when sizing the cards.
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val contentWidth = maxWidth - 32.dp
        val stacked =
            if (contentWidth < with(density) { 16.sp.toDp() * 19 }) true
            else {
                val measurer = rememberTextMeasurer()
                val textWidth = (contentWidth - cardGap * (columns - 1)) / columns - cardPadding * 2
                titles.any {
                    measurer
                        .measure(it, style = titleStyle, maxLines = 1, softWrap = false)
                        .size
                        .width > with(density) { textWidth.roundToPx() }
                }
            }
        @Composable
        fun directoryItem(index: Int, entry: WorkspaceSearchDirectory, entryModifier: Modifier) {
            key(entry) {
                val focusRequester = remember { FocusRequester() }
                val target =
                    entryModifier
                        .focusRequester(focusRequester)
                        .testTag("search_directory_${entry.type.name}")
                if (enabled && returnType == entry.type) {
                    LaunchedWhenInteractive(Unit) {
                        if (input.inputMode == InputMode.Keyboard) focusRequester.requestFocus()
                        onReturnHandled()
                    }
                }
                val subtitle =
                    when (entry) {
                        WorkspaceSearchDirectory.Workflows ->
                            workflowCount?.let {
                                pluralStringResource(
                                    R.plurals.chat_search_directory_workflow_count,
                                    it,
                                    it,
                                )
                            }
                        WorkspaceSearchDirectory.Connectors ->
                            connectedServiceCount?.let {
                                pluralStringResource(
                                    R.plurals.chat_search_directory_connected_count,
                                    it,
                                    it,
                                )
                            }
                        WorkspaceSearchDirectory.Artifacts -> null
                        WorkspaceSearchDirectory.Computers ->
                            computerCount?.let {
                                pluralStringResource(
                                    R.plurals.chat_search_directory_computer_count,
                                    it,
                                    it,
                                )
                            }
                    } ?: stringResource(entry.staticSubtitle)
                if (stacked) {
                    WorkspaceToolDirectoryRow(
                        title = titles[index],
                        selected = false,
                        onClick = { onSelect(entry.type) },
                        modifier = target,
                        enabled = enabled,
                        segmented = SegmentedRowPosition(index, directories.size),
                        topOffset = 8.dp,
                        leading = {
                            Icon(
                                painterResource(entry.icon),
                                contentDescription = null,
                                modifier = Modifier.size(20.dp),
                            )
                        },
                        supportingContent = {
                            Text(subtitle, style = MaterialTheme.typography.bodySmall)
                        },
                    )
                } else {
                    WorkspaceSearchDirectoryCard(
                        entry = entry,
                        title = titles[index],
                        subtitle = subtitle,
                        enabled = enabled,
                        onClick = { onSelect(entry.type) },
                        modifier = target,
                    )
                }
            }
        }
        if (stacked) {
            Column(Modifier.fillMaxWidth()) {
                directories.forEachIndexed { index, entry -> directoryItem(index, entry, Modifier) }
            }
        } else if (columns == directories.size) {
            Row(
                Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(cardGap),
            ) {
                directories.forEachIndexed { index, entry ->
                    directoryItem(index, entry, Modifier.weight(1f))
                }
            }
        } else {
            val rows = directories.withIndex().chunked(columns)
            Column(
                Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp),
                verticalArrangement = Arrangement.spacedBy(cardGap),
            ) {
                for (row in rows) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(cardGap),
                    ) {
                        for ((index, entry) in row) {
                            directoryItem(index, entry, Modifier.weight(1f))
                        }
                        repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
        }
    }
}

@Composable
private fun WorkspaceSearchDirectoryCard(
    entry: WorkspaceSearchDirectory,
    title: String,
    subtitle: String,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier,
) {
    val colors = MaterialTheme.colorScheme
    Card(
        onClick = onClick,
        modifier = modifier.semantics { role = Role.Button },
        enabled = enabled,
        shape = cardShape,
        colors = CardDefaults.cardColors(containerColor = colors.surfaceContainerLow),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(cardPadding),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(
                Modifier.size(28.dp).background(colors.secondaryContainer, iconShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painterResource(entry.icon),
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                    tint =
                        if (enabled) colors.onSecondaryContainer
                        else colors.onSurface.copy(alpha = 0.38f),
                )
            }
            Spacer(Modifier.height(4.dp))
            Text(title, style = MaterialTheme.typography.labelLarge, maxLines = 1)
            Text(
                subtitle,
                color = if (enabled) colors.onSurfaceVariant else Color.Unspecified,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
