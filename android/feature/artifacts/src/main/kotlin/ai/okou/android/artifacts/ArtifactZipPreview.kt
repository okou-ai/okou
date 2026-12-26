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
import ai.okou.android.feature.artifacts.R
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
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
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
) {
    val interactiveActive = active && LocalDestinationInteractive.current
    val inputMode = LocalInputModeManager.current
    val currentOnReturnFocusConsumed by rememberUpdatedState(onReturnFocusConsumed)
    val flatIndexByKey =
        remember(index) { index.entries.withIndex().associate { (i, entry) -> entry.key to i } }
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
    val hasReturnFocusRow =
        returnFocusKey != null &&
            filteredGroups.any { group -> group.entries.any { it.key == returnFocusKey } }
    if (active && filterSettled && returnFocusKey != null && !hasReturnFocusRow) {
        LaunchedWhenInteractive(returnFocusKey, filterQuery) { currentOnReturnFocusConsumed() }
    }
    val colors = MaterialTheme.colorScheme
    val okouColors = LocalOkouColors.current
    val sectionHeaderStyle =
        MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium)
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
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
        for (group in filteredGroups) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (!group.isRoot) {
                    Row(
                        modifier =
                            Modifier.fillMaxWidth()
                                .padding(top = 4.dp)
                                .semantics(mergeDescendants = true) { heading() }
                                .testTag("artifact_zip_dir_${group.directoryPath}"),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        // iOS `okouSectionHeader()`: 15sp medium in the text colour, with the
                        // folder as a quiet mark before it.
                        Icon(
                            painterResource(UiR.drawable.okou_ic_folder),
                            contentDescription = null,
                            modifier = Modifier.size(OkouIconSize.inline),
                            tint = okouColors.quietMark,
                        )
                        if (activeHighlightQuery.isBlank()) {
                            Text(
                                group.directoryPath,
                                style = sectionHeaderStyle,
                                color = colors.onSurface,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        } else {
                            val highlightedDir =
                                remember(
                                    group.directoryPath,
                                    activeHighlightQuery,
                                    colors.secondaryContainer,
                                    colors.onSecondaryContainer,
                                ) {
                                    highlightInlineMatches(
                                        group.directoryPath,
                                        activeHighlightQuery,
                                        colors.secondaryContainer,
                                        colors.onSecondaryContainer,
                                    )
                                }
                            Text(
                                highlightedDir,
                                style = sectionHeaderStyle,
                                color = colors.onSurface,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
                    group.entries.forEachIndexed { indexInGroup, entry ->
                        key(entry.key) {
                            val flatIndex = flatIndexByKey[entry.key] ?: 0
                            val focusRequester = remember { FocusRequester() }
                            val bringIntoView = remember { BringIntoViewRequester() }
                            if (active && filterSettled && returnFocusKey == entry.key) {
                                LaunchedWhenInteractive(entry.key) {
                                    bringIntoView.bringIntoView()
                                    focusRequester.restoreFocusIfKeyboard(inputMode)
                                    currentOnReturnFocusConsumed()
                                }
                            }
                            OkouSegmentedItem(
                                position = SegmentedRowPosition(indexInGroup, group.entries.size),
                                onClick = { if (interactiveActive) onOpenEntry(flatIndex) },
                                modifier =
                                    Modifier.bringIntoViewRequester(bringIntoView)
                                        .focusRequester(focusRequester)
                                        .testTag("artifact_zip_entry_${entry.index}"),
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
                                if (activeHighlightQuery.isBlank()) {
                                    Text(
                                        entry.filename,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                        style = MaterialTheme.typography.bodyLarge,
                                    )
                                } else {
                                    val highlightedName =
                                        remember(
                                            entry.filename,
                                            activeHighlightQuery,
                                            colors.secondaryContainer,
                                            colors.onSecondaryContainer,
                                        ) {
                                            highlightInlineMatches(
                                                entry.filename,
                                                activeHighlightQuery,
                                                colors.secondaryContainer,
                                                colors.onSecondaryContainer,
                                            )
                                        }
                                    Text(
                                        highlightedName,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                        style = MaterialTheme.typography.bodyLarge,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
