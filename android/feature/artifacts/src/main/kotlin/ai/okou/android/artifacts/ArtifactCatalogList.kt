package ai.okou.android.artifacts

import ai.okou.android.ContentEmpty
import ai.okou.android.ContentReadFailure
import ai.okou.android.ContentReadFeedback
import ai.okou.android.DirectoryReturnFocus
import ai.okou.android.DirectoryReturnFocus.RowPosition
import ai.okou.android.LaunchedWhileInteractive
import ai.okou.android.LocalCalendarDay
import ai.okou.android.PreserveReturnRowPosition
import ai.okou.android.SegmentedRowPosition
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.WorkspaceSearchGroupHeading
import ai.okou.android.WorkspaceToolDirectoryRow
import ai.okou.android.WorkspaceToolDirectoryRowSkeleton
import ai.okou.android.WorkspaceToolDirectorySkeletonLine
import ai.okou.android.WorkspaceToolFilterButton
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.artifacts.R
import ai.okou.android.rememberContentPresentationSkeleton
import ai.okou.android.rememberLocalActivityDates
import ai.okou.android.restoreDirectoryFocus
import ai.okou.android.retainSearchResultsWhileComposing
import ai.okou.android.workspaceHubListBottomPadding
import ai.okou.android.workspaceSearchEmptyBottomPadding
import ai.okou.android.workspaceSearchFocusOutline
import android.graphics.Bitmap
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.abs

private data class ArtifactCatalogListState(
    val page: ArtifactPage?,
    val failure: ArtifactCatalogFailure?,
    val reading: ArtifactCatalogRead?,
)

@Composable
fun ArtifactTypeFilterButton(
    filter: ArtifactFilter,
    onFilter: (ArtifactFilter) -> Unit,
    onMenuOpened: () -> Unit,
    focusRequester: FocusRequester = remember { FocusRequester() },
    enabled: Boolean = true,
) {
    WorkspaceToolFilterButton(
        active = filter != ArtifactFilter.All,
        stateDescription = stringResource(filter.label()),
        contentDescription = R.string.artifact_type_filter,
        testTag = "artifact_type_filter",
        onMenuOpened = onMenuOpened,
        focusRequester = focusRequester,
        enabled = enabled,
    ) { close ->
        ArtifactFilter.entries.map { option ->
            WorkspaceMenuItem(
                stringResource(option.label()),
                selected = filter == option,
            ) {
                onFilter(option)
                close()
            }
        }
    }
}

@Composable
fun ArtifactCatalogBody(
    model: ArtifactCatalogModel?,
    state: ArtifactCatalogState,
    refreshSnackbar: SnackbarHostState,
    query: ArtifactQuery,
    hasPendingInput: Boolean,
    onFilter: (ArtifactFilter) -> Unit,
    onClearQuery: () -> Unit,
    position: LazyListState,
    selectedId: String?,
    returnFocus: DirectoryReturnFocus,
    fallbackFocus: FocusRequester,
    filterFocus: FocusRequester,
    onSelect: (ArtifactItem, ArtifactPreviewVisit?) -> Unit,
    modifier: Modifier = Modifier,
    startupRecovery: (@Composable () -> Unit)? = null,
) {
    val filter = query.filter
    val returnRequest = returnFocus.pending
    val current = state.takeIf { it.query == query }
    val listState = ArtifactCatalogListState(current?.page, current?.failedRead, current?.reading)
    val (page, failure, reading) =
        when (state.failedRead) {
            ArtifactCatalogFailure.Denied,
            ArtifactCatalogFailure.Missing,
            ArtifactCatalogFailure.ChatUnavailable -> listState
            else ->
                key(query) {
                    retainSearchResultsWhileComposing(listState, hasPendingInput)
                }
        }
    val localDates = rememberLocalActivityDates()
    val groups =
        remember(page, localDates) {
            localDates.groupByDay(page?.items.orEmpty()) { checkNotNull(it.createdAt) }
        }
    val rowFocus = remember { FocusRequester() }
    val returnRow = returnRequest?.let { request ->
        request.refreshRow?.let { groups.returnRow(it.key, null) }
            ?: groups.returnRow(
                request.rowKey,
                request.previousIndex.takeIf { request.rowOffset != null },
            )
    }
    val canChooseAlternative =
        returnRequest != null && returnRow == null && page?.items?.isNotEmpty() == true

    if (model != null) {
        LoadNextArtifactPage(
            position,
            page.takeIf { failure == null && reading == null },
            model::loadNext,
        )
    }
    Column(
        modifier
            .fillMaxSize()
            .restoreDirectoryFocus(
                returnFocus,
                page != null || failure != null,
                position,
                rowFocus,
                fallbackFocus,
                rowEnabled = returnRow != null,
                requestMissingRowAlternative = { request ->
                    returnFocus.requestNearestVisibleRow(position, request.previousIndex)
                },
                revealRow = returnRow,
                refreshInProgress = reading == ArtifactCatalogRead.Refreshing,
            )
            .testTag("artifact_catalog"),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (page == null && failure != null) {
            ArtifactInitialReadFailure(
                failure,
                Modifier.fillMaxWidth().weight(1f),
            )
            return@Column
        }
        if (page == null && startupRecovery != null) {
            Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                startupRecovery()
            }
            return@Column
        }
        val showSkeleton =
            page == null &&
                key(query) {
                    rememberArtifactCatalogSkeleton(current, preparing = model == null)
                }
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
            val empty = page?.items?.isEmpty() == true && page.nextCursor == null
            val bottomPadding =
                if (empty) workspaceSearchEmptyBottomPadding else workspaceHubListBottomPadding
            val viewport = (maxHeight - bottomPadding).coerceAtLeast(0.dp)
            LazyColumn(
                modifier =
                    Modifier.fillMaxSize().align(Alignment.TopCenter).testTag("artifact_list"),
                state = position,
                contentPadding = PaddingValues(bottom = bottomPadding),
            ) {
                if (showSkeleton) {
                    val count = 4
                    items(count) { index ->
                        ArtifactRowPlaceholder(
                            segmented = SegmentedRowPosition(index, count),
                            topOffset = 8.dp,
                        )
                    }
                }
                if (empty) {
                    item {
                        ArtifactEmpty(
                            viewport,
                            hasKeyword = query.keyword.isNotBlank(),
                            filtered = filter != ArtifactFilter.All,
                            onClear = onClearQuery,
                            onShowAll = {
                                onFilter(ArtifactFilter.All)
                                filterFocus.requestFocus()
                            },
                        )
                    }
                }
                val loadingMoreInLastGroup =
                    failure != ArtifactCatalogFailure.More &&
                        reading == ArtifactCatalogRead.More &&
                        groups.isNotEmpty()
                groups.entries.forEachIndexed { index, (groupDay, rows) ->
                    val day = checkNotNull(groupDay)
                    item(key = "artifact_day_${day.julianDay}") {
                        WorkspaceSearchGroupHeading(
                            localDates.dayLabel(day),
                            Modifier.padding(horizontal = 16.dp),
                            topPadding = if (index == 0) 8.dp else 12.dp,
                        )
                    }
                    val segmentCount =
                        rows.size + if (loadingMoreInLastGroup && index == groups.size - 1) 1 else 0
                    itemsIndexed(rows, key = { _, it -> it.id }) { rowIndex, item ->
                        val focusModifier =
                            when {
                                returnRequest != null && item.id == returnRow?.key ->
                                    Modifier.artifactReturnRowFocus(
                                        returnFocus,
                                        returnRequest,
                                        rowFocus,
                                        item.id,
                                        model,
                                        query,
                                    )
                                canChooseAlternative ->
                                    with(returnFocus) {
                                        PreserveReturnRowPosition.alternativeRow(item.id)
                                    }
                                else -> Modifier
                            }
                        ArtifactRow(
                            item = item,
                            date = localDates.clockTime(checkNotNull(item.createdAt)),
                            selected = item.id == selectedId,
                            model = model,
                            segmented = SegmentedRowPosition(rowIndex, segmentCount),
                            modifier = focusModifier,
                        ) {
                            val visit =
                                groups.values
                                    .flatten()
                                    .artifactVisit(item.id, query, page?.nextCursor)
                            onSelect(item, visit)
                        }
                    }
                }
                if (
                    failure == ArtifactCatalogFailure.More ||
                        reading == ArtifactCatalogRead.More ||
                        page?.items?.isEmpty() == true && page.nextCursor != null
                ) {
                    item(key = "catalog-page-feedback") {
                        val lastRowsSize = groups.values.lastOrNull()?.size ?: 0
                        ArtifactRowPlaceholder(
                            pageFailed = failure == ArtifactCatalogFailure.More,
                            segmented =
                                if (loadingMoreInLastGroup) {
                                    SegmentedRowPosition(lastRowsSize, lastRowsSize + 1)
                                } else {
                                    SegmentedRowPosition(0, 1)
                                },
                            topOffset =
                                when {
                                    loadingMoreInLastGroup -> 0.dp
                                    page?.items.isNullOrEmpty() -> 8.dp
                                    else -> ListItemDefaults.SegmentedGap
                                },
                        )
                    }
                }
            }
            ArtifactRefreshFeedback(refreshSnackbar, Modifier.align(Alignment.BottomCenter))
        }
    }
}

private fun Map<LocalCalendarDay?, List<ArtifactItem>>.returnRow(
    openingKey: String,
    openingIndex: Int?,
): RowPosition? {
    var firstRowIndex = 0
    var nearest: RowPosition? = null
    for (rows in values) {
        firstRowIndex++
        val index = rows.indexOfFirst { it.id == openingKey }
        if (index >= 0) return RowPosition(openingKey, firstRowIndex + index)
        if (openingIndex != null) {
            val candidate = openingIndex.coerceIn(firstRowIndex, firstRowIndex + rows.lastIndex)
            if (
                nearest == null || abs(candidate - openingIndex) < abs(nearest.index - openingIndex)
            ) {
                nearest = RowPosition(rows[candidate - firstRowIndex].id, candidate)
            }
        }
        firstRowIndex += rows.size
    }
    return nearest
}

fun Modifier.artifactReturnRowFocus(
    returnFocus: DirectoryReturnFocus,
    request: DirectoryReturnFocus.Request,
    requester: FocusRequester,
    rowKey: String,
    model: ArtifactCatalogModel?,
    query: ArtifactQuery,
): Modifier =
    then(PreserveReturnRowPosition).focusRequester(requester).onFocusChanged {
        if (!it.hasFocus && request.refreshRow?.key == rowKey) {
            val latest = model?.observeCatalog(query)?.value
            // A row removed by refresh still needs a focus handoff.
            if (latest?.page?.items?.any { it.id == rowKey } == true) {
                returnFocus.finish(request)
            }
        }
    }

@Composable
fun rememberArtifactCatalogSkeleton(
    state: ArtifactCatalogState?,
    preparing: Boolean = false,
): Boolean {
    val round = state?.initialReadRound?.takeIf { state.catalog == null }
    return rememberContentPresentationSkeleton(round?.startedAt, preparing, readScope = round)
}

@Composable
private fun ArtifactRow(
    item: ArtifactItem,
    date: String,
    selected: Boolean,
    model: ArtifactCatalogModel?,
    segmented: SegmentedRowPosition,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    WorkspaceToolDirectoryRow(
        title = item.title,
        selected = selected,
        onClick = onClick,
        modifier = modifier.testTag("artifact_row"),
        segmented = segmented,
        leading = { ArtifactThumbnail(item, model) },
    ) {
        Text(stringResource(UiR.string.artifact_metadata, stringResource(item.kind.label()), date))
    }
}

@Composable
fun ArtifactCatalogModel.rememberThumbnail(
    url: String,
    item: ArtifactItem?,
    accessVersion: String? = null,
    cacheOnly: Boolean = false,
): Bitmap? =
    key(this, url, item?.id, item?.catalogImageIdentity, thumbnailRevision, accessVersion) {
        // A live Back preview can become interactive without leaving composition.
        var image by remember { mutableStateOf(cachedThumbnail(url, item)) }
        if (!cacheOnly) LaunchedWhileInteractive(Unit) { image = thumbnail(url, item) }
        image
    }

@Composable
private fun ArtifactThumbnail(
    item: ArtifactItem,
    model: ArtifactCatalogModel?,
) {
    val image = item.thumbnail?.let { model?.rememberThumbnail(it, item) }
    if (image != null) {
        Image(image.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
    } else {
        Icon(
            painterResource(item.kind.icon()),
            null,
            Modifier.size(20.dp),
        )
    }
}

@Composable
fun ArtifactRowPlaceholder(
    segmented: SegmentedRowPosition,
    chatResources: Boolean = false,
    hasSubtitle: Boolean = true,
    pageFailed: Boolean = false,
    topOffset: Dp = 0.dp,
) {
    val minimumHeight = if (hasSubtitle) 72.dp else 56.dp
    val titleLineHeight = MaterialTheme.typography.bodyLarge.lineHeight
    val subtitleLineHeight = MaterialTheme.typography.bodyMedium.lineHeight
    val (titleSlot, subtitleSlot) =
        with(LocalDensity.current) {
            maxOf(14.dp, titleLineHeight.toDp()) to maxOf(14.dp, subtitleLineHeight.toDp())
        }
    val verticalPadding =
        ListItemDefaults.ContentPadding.run { calculateTopPadding() + calculateBottomPadding() }
    val textHeight = titleSlot + if (hasSubtitle) subtitleSlot else 0.dp
    val extraVerticalPadding =
        (if (segmented.index == 0) topOffset else 0.dp) +
            (if (segmented.index < segmented.count - 1) ListItemDefaults.SegmentedGap else 0.dp)
    val bounds =
        Modifier.fillMaxWidth()
            .heightIn(
                min = maxOf(minimumHeight, verticalPadding + textHeight) + extraVerticalPadding,
            )
    if (pageFailed) {
        // Reserve the same space after a failed page so the lower scroll bound stays stable.
        Box(bounds) {
            ArtifactPageFailureNotice(Modifier.padding(horizontal = 16.dp))
        }
        return
    }
    val title: @Composable () -> Unit = {
        WorkspaceToolDirectorySkeletonLine(titleLineHeight, Modifier.width(144.dp))
    }
    val subtitle: @Composable () -> Unit = {
        WorkspaceToolDirectorySkeletonLine(subtitleLineHeight, Modifier.width(80.dp))
    }
    WorkspaceToolDirectoryRowSkeleton(
        Modifier.testTag("artifact_row_skeleton"),
        segmented = segmented,
        topOffset = topOffset,
        supportingContent = subtitle.takeIf { !chatResources || hasSubtitle },
        content = title,
    )
}

@Composable
private fun ArtifactEmpty(
    viewportHeight: Dp,
    hasKeyword: Boolean,
    filtered: Boolean,
    onClear: () -> Unit,
    onShowAll: () -> Unit,
) {
    val label =
        when {
            hasKeyword -> R.string.artifact_no_matches
            filtered -> R.string.artifact_empty_type
            else -> R.string.artifact_empty
        }
    val recovery: (@Composable () -> Unit)? =
        if (!hasKeyword && !filtered) null
        else {
            {
                TextButton(
                    onClick = if (hasKeyword) onClear else onShowAll,
                    modifier =
                        Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                            .workspaceSearchFocusOutline(ButtonDefaults.textShape),
                ) {
                    Text(
                        stringResource(
                            if (hasKeyword) R.string.artifact_clear_keyword
                            else R.string.artifact_show_all,
                        ),
                    )
                }
            }
        }
    ContentEmpty(
        label,
        viewportHeight,
        modifier = Modifier.padding(horizontal = 16.dp),
        action = recovery,
    )
}

@Composable
fun ArtifactInitialReadFailure(
    failure: ArtifactCatalogFailure,
    modifier: Modifier = Modifier,
) {
    val area = modifier.fillMaxWidth().testTag("artifact_read_error_area")
    if (failure == ArtifactCatalogFailure.Initial) {
        BoxWithConstraints(area) {
            ContentReadFailure(
                UiR.string.chat_list_first_load_failed,
                Modifier.fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .heightIn(min = maxHeight)
                    .padding(horizontal = 16.dp)
                    .testTag("artifact_read_failure"),
            )
        }
    } else {
        Box(area) {
            ArtifactReadNotice(
                failure.label(),
                Modifier.padding(start = 16.dp, end = 16.dp, top = 24.dp),
            )
        }
    }
}

@StringRes
fun ArtifactCatalogFailure.label(chatResources: Boolean = false): Int =
    when (this) {
        ArtifactCatalogFailure.Initial ->
            if (chatResources) R.string.chat_resources_load_failed
            else R.string.artifact_catalog_load_failed
        ArtifactCatalogFailure.Refresh -> R.string.artifact_catalog_refresh_failed
        ArtifactCatalogFailure.More -> R.string.artifact_catalog_page_failed
        ArtifactCatalogFailure.Denied -> R.string.artifact_catalog_access_denied
        ArtifactCatalogFailure.Missing -> R.string.artifact_catalog_missing
        ArtifactCatalogFailure.ChatUnavailable -> UiR.string.history_missing
    }

@Composable
fun ArtifactReadNotice(@StringRes label: Int, modifier: Modifier = Modifier) {
    ContentReadFeedback(label, modifier.fillMaxWidth())
}

fun ArtifactFilter.label(): Int =
    when (this) {
        ArtifactFilter.All -> R.string.artifact_all
        ArtifactFilter.Files -> R.string.artifact_filter_files
        ArtifactFilter.Websites -> R.string.artifact_filter_sites
        ArtifactFilter.Images -> R.string.artifact_filter_images
        ArtifactFilter.Presentations -> R.string.artifact_filter_presentations
    }

fun ArtifactKind.label(): Int =
    when (this) {
        ArtifactKind.File -> R.string.artifact_file
        ArtifactKind.Pdf -> R.string.artifact_pdf
        ArtifactKind.Zip -> R.string.artifact_zip
        ArtifactKind.Database -> R.string.artifact_database
        ArtifactKind.Website -> R.string.artifact_site
        ArtifactKind.Image -> R.string.artifact_image
        ArtifactKind.Presentation,
        ArtifactKind.PresentationFile -> MediaR.string.artifact_presentation
        ArtifactKind.Video -> MediaR.string.artifact_video
        ArtifactKind.Audio -> R.string.artifact_audio
        ArtifactKind.Avatar -> MediaR.string.artifact_avatar
        ArtifactKind.SharedConversation -> R.string.artifact_shared_chat
    }

fun ArtifactKind.icon(): Int =
    when (this) {
        ArtifactKind.File,
        ArtifactKind.Pdf -> UiR.drawable.okou_ic_description
        ArtifactKind.Zip -> UiR.drawable.okou_ic_folder_zip
        ArtifactKind.Database -> UiR.drawable.okou_ic_database
        ArtifactKind.Website -> UiR.drawable.okou_ic_language
        ArtifactKind.Image -> UiR.drawable.okou_ic_image
        ArtifactKind.Presentation,
        ArtifactKind.PresentationFile -> UiR.drawable.okou_ic_slideshow
        ArtifactKind.Video,
        ArtifactKind.Avatar -> MediaR.drawable.ic_videocam
        ArtifactKind.SharedConversation -> UiR.drawable.okou_ic_chat
        ArtifactKind.Audio -> UiR.drawable.okou_ic_audio_file
    }
