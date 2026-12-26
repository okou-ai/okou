package ai.okou.android.artifacts

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouSegmentedItem
import ai.okou.android.SegmentedRowPosition
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.listsandrows.OkouListDefaults
import ai.okou.android.designsystem.components.listsandrows.OkouRowChevron
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.artifacts.R
import ai.okou.android.rememberPageBottomInset
import ai.okou.android.restoreFocusIfKeyboard
import android.text.format.Formatter
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

@Composable
fun zipArchiveSummaryText(index: ZipArchiveIndex): String {
    val context = LocalContext.current
    val countLabel =
        pluralStringResource(
            R.plurals.artifact_zip_file_count,
            index.entries.size,
            index.entries.size,
        )
    val sizeLabel = Formatter.formatShortFileSize(context, index.totalUncompressedBytes)
    val base = stringResource(UiR.string.okou_metadata, countLabel, sizeLabel)
    return if (index.encryptedCount > 0) {
        val encryptedLabel =
            pluralStringResource(
                R.plurals.artifact_zip_encrypted_count,
                index.encryptedCount,
                index.encryptedCount,
            )
        stringResource(UiR.string.okou_metadata, base, encryptedLabel)
    } else {
        base
    }
}

@DrawableRes
internal fun ZipArchiveEntry.iconRes(): Int =
    if (isEncrypted) {
        UiR.drawable.okou_ic_lock
    } else {
        when (kind) {
            ZipEntryKind.Image -> UiR.drawable.okou_ic_image
            ZipEntryKind.Pdf,
            ZipEntryKind.Document,
            ZipEntryKind.Other -> UiR.drawable.okou_ic_description
            ZipEntryKind.Video -> MediaR.drawable.okou_ic_videocam
            ZipEntryKind.Audio -> UiR.drawable.okou_ic_audio_file
            ZipEntryKind.Zip -> UiR.drawable.okou_ic_folder_zip
            ZipEntryKind.Database -> UiR.drawable.okou_ic_database
        }
    }

@StringRes
private fun ZipArchiveEntry.typeLabelRes(): Int =
    if (isEncrypted) {
        R.string.artifact_zip_encrypted_label
    } else {
        when (kind) {
            ZipEntryKind.Image -> MediaR.string.artifact_image
            ZipEntryKind.Pdf -> MediaR.string.artifact_pdf
            ZipEntryKind.Video -> MediaR.string.artifact_video
            ZipEntryKind.Audio -> MediaR.string.artifact_audio
            ZipEntryKind.Zip -> MediaR.string.artifact_zip
            ZipEntryKind.Database -> MediaR.string.artifact_database
            ZipEntryKind.Document,
            ZipEntryKind.Other -> MediaR.string.artifact_file
        }
    }

@Composable
internal fun zipEntrySubtitle(entry: ZipArchiveEntry): String {
    val sizeLabel = Formatter.formatShortFileSize(LocalContext.current, entry.uncompressedSize)
    return stringResource(
        UiR.string.okou_metadata,
        stringResource(entry.typeLabelRes()),
        sizeLabel,
    )
}

// Keep the visible rows with their count when an entry temporarily replaces the directory.
private data class FilteredFiles(
    val index: ZipArchiveIndex,
    val query: String,
    val groups: List<ZipDirectoryGroup>,
) : PreviewFindStatus.Filtered {
    override val matched = groups.sumOf { it.entries.size }
    override val total = index.entries.size
}

@Composable
fun ArtifactZipArchiveBody(
    index: ZipArchiveIndex,
    active: Boolean,
    onOpenEntry: (Int) -> Unit,
    modifier: Modifier = Modifier,
    returnFocusKey: String? = null,
    onReturnFocusConsumed: () -> Unit = {},
    find: PreviewFindController? = null,
    problem: ArtifactProblem? = null,
    horizontalInset: Dp = 0.dp,
) {
    val interactiveActive = active && LocalDestinationInteractive.current
    val currentOnReturnFocusConsumed by rememberUpdatedState(onReturnFocusConsumed)
    BindPreviewFindMode(
        find = find,
        enabled = active && find != null && index.entries.isNotEmpty(),
        mode = PreviewFindMode.FilterFiles,
    )
    val activeFind = find?.takeIf { active && it.isOpen && it.debouncedQuery.isNotBlank() }
    val filterQuery = activeFind?.debouncedQuery.orEmpty()
    val filterState = (activeFind?.status as? FilteredFiles)?.takeIf { it.index == index }
    val filterSettled = activeFind == null || filterState?.query == filterQuery
    if (activeFind != null && !filterSettled) {
        LaunchedEffect(index, activeFind, filterQuery) {
            val result =
                withContext(Dispatchers.Default) {
                    FilteredFiles(
                        index,
                        filterQuery,
                        filterZipArchiveGroups(index.groups, filterQuery),
                    )
                }
            activeFind.updateStatus(result)
        }
    }
    val filteredGroups = filterState?.groups ?: index.groups
    val activeHighlightQuery = if (filterSettled) filterQuery else ""
    val position = rememberLazyListState()
    val returnKey = returnFocusKey.takeIf { active && filterSettled }
    if (returnKey != null) {
        // Paging within an entry can change the return target to a row we haven't composed.
        LaunchedWhenInteractive(returnKey, filteredGroups) {
            val layout = snapshotFlow { position.layoutInfo }.first { it.totalItemsCount > 0 }
            if (layout.visibleItemsInfo.none { it.key == returnKey }) {
                val target = filteredGroups.directoryItemIndex(returnKey)
                if (target == null) currentOnReturnFocusConsumed()
                else position.scrollToItem(target)
            }
        }
    }
    val bottomInset = rememberPageBottomInset()
    LazyColumn(
        modifier = modifier.fillMaxWidth().then(bottomInset.modifier),
        state = position,
        contentPadding =
            bottomInset.contentPadding(
                top = ReadingTopPadding,
                bottom = ReadingBottomPadding + LocalViewerCountHeight.current,
                horizontal = horizontalInset,
            ),
    ) {
        item(key = "summary", contentType = "summary") {
            val colors = MaterialTheme.colorScheme
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    zipArchiveSummaryText(index),
                    modifier = Modifier.testTag("artifact_zip_summary"),
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant,
                )
                if (index.allEncrypted) {
                    PreviewStatusBanner(
                        stringResource(R.string.artifact_zip_all_encrypted_notice),
                        textModifier = Modifier.testTag("artifact_zip_all_encrypted_notice"),
                    )
                }
                if (activeFind != null && filterSettled && filteredGroups.isEmpty()) {
                    Text(
                        stringResource(R.string.artifact_find_no_matching_files),
                        modifier =
                            Modifier.fillMaxWidth()
                                .padding(vertical = 24.dp)
                                .then(
                                    if (interactiveActive) {
                                        Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                                    } else Modifier,
                                )
                                .testTag("artifact_zip_empty_filter"),
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }
        for (group in filteredGroups) {
            itemsIndexed(group.entries, key = { _, entry -> entry.key }) { i, entry ->
                if (i == 0 && !group.isRoot) {
                    ZipDirectoryHeading(group.directoryPath, activeHighlightQuery)
                }
                val top =
                    when {
                        i > 0 -> ListItemDefaults.SegmentedGap
                        group.isRoot -> 12.dp
                        else -> 0.dp
                    }
                val focus =
                    if (entry.key == returnKey) {
                        val requester = remember { FocusRequester() }
                        val reveal = remember { BringIntoViewRequester() }
                        val inputMode = LocalInputModeManager.current
                        LaunchedWhenInteractive(entry.key) {
                            reveal.bringIntoView()
                            requester.restoreFocusIfKeyboard(inputMode)
                            currentOnReturnFocusConsumed()
                        }
                        Modifier.bringIntoViewRequester(reveal).focusRequester(requester)
                    } else Modifier
                ZipFileRow(
                    entry = entry,
                    position = SegmentedRowPosition(i, group.entries.size),
                    query = activeHighlightQuery,
                    modifier = Modifier.padding(top = top).then(focus),
                    onClick = {
                        // The pager uses the complete sorted sequence, even during Find.
                        if (interactiveActive) onOpenEntry(index.entries.indexOf(entry))
                    },
                )
            }
        }
        if (problem != null) {
            item(key = "feedback", contentType = "feedback") {
                PreviewFeedback(problem.previewLabel(), Modifier.padding(top = OkouSpace.sm))
            }
        }
    }
}

private fun List<ZipDirectoryGroup>.directoryItemIndex(key: String): Int? {
    // The summary is one item. A directory heading shares its first file's item.
    var offset = 1
    for (group in this) {
        val row = group.entries.indexOfFirst { it.key == key }
        if (row >= 0) return offset + row
        offset += group.entries.size
    }
    return null
}

@Composable
private fun ZipDirectoryHeading(path: String, query: String) {
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .padding(top = 16.dp, bottom = 6.dp)
                .semantics(mergeDescendants = true) { heading() }
                .testTag("artifact_zip_dir_$path"),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painterResource(UiR.drawable.okou_ic_folder),
            contentDescription = null,
            modifier = Modifier.size(OkouIconSize.inline),
            tint = LocalOkouColors.current.quietMark,
        )
        ZipLabel(
            path,
            query,
            MaterialTheme.typography.bodyMedium.copy(
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
            ),
        )
    }
}

@Composable
private fun ZipFileRow(
    entry: ZipArchiveEntry,
    position: SegmentedRowPosition,
    query: String,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    OkouSegmentedItem(
        position = position,
        onClick = onClick,
        modifier = modifier.testTag("artifact_zip_entry_${entry.index}"),
        applyRowPadding = false,
        // iOS archive row: a muted 20dp glyph in the 28dp leading slot, a
        // 17sp name over a muted 13sp size, and a muted 16dp chevron.
        leadingContent = {
            Box(
                Modifier.width(OkouListDefaults.LeadingSlot),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painterResource(entry.iconRes()),
                    contentDescription = null,
                    modifier = Modifier.size(OkouIconSize.standard),
                    tint = colors.onSurfaceVariant,
                )
            }
        },
        supportingContent = {
            Text(
                zipEntrySubtitle(entry),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
        },
        trailingContent = {
            OkouRowChevron()
        },
    ) {
        ZipLabel(entry.filename, query, MaterialTheme.typography.bodyLarge)
    }
}

@Composable
private fun ZipLabel(text: String, query: String, style: TextStyle) {
    if (query.isBlank()) {
        Text(text, style = style, maxLines = 2, overflow = TextOverflow.Ellipsis)
    } else {
        val colors = MaterialTheme.colorScheme
        val highlighted =
            remember(text, query, colors.secondaryContainer, colors.onSecondaryContainer) {
                highlightInlineMatches(
                    text,
                    query,
                    colors.secondaryContainer,
                    colors.onSecondaryContainer,
                )
            }
        Text(highlighted, style = style, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}
