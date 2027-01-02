package ai.okou.android.artifacts

import ai.okou.android.ContentEmpty
import ai.okou.android.ContentEmptyIcon
import ai.okou.android.ContentReadFailure
import ai.okou.android.ContentReadFeedback
import ai.okou.android.DirectoryReturnFocus
import ai.okou.android.DirectoryReturnFocus.RowPosition
import ai.okou.android.LaunchedWhileInteractive
import ai.okou.android.LocalActivityDates
import ai.okou.android.LocalCalendarDay
import ai.okou.android.OkouSegmentedItem
import ai.okou.android.SegmentedRowPosition
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.WorkspaceSearchGroupHeading
import ai.okou.android.WorkspaceToolDirectoryMedia
import ai.okou.android.WorkspaceToolDirectoryRowSkeleton
import ai.okou.android.WorkspaceToolDirectorySkeletonLine
import ai.okou.android.WorkspaceToolFilterButton
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.directoryReturnRowFocus
import ai.okou.android.feature.artifacts.R
import ai.okou.android.pageBottomInset
import ai.okou.android.rememberContentPresentationSkeleton
import ai.okou.android.rememberLocalActivityDates
import ai.okou.android.rememberPageBottomInset
import ai.okou.android.restoreDirectoryFocus
import ai.okou.android.restoreFocusIfKeyboard
import ai.okou.android.retainSearchResultsWhileComposing
import ai.okou.android.showFeedbackFailure
import ai.okou.android.workspaceHubListBottomPadding
import ai.okou.android.workspaceSearchEmptyBottomPadding
import android.graphics.Bitmap
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlinx.coroutines.launch

private data class ArtifactCatalogListState(
    val page: ArtifactPage?,
    val failure: ArtifactCatalogFailure?,
    val reading: ArtifactCatalogRead?,
)

private fun ArtifactPage.whileComposing(latest: ArtifactPage): ArtifactPage {
    // Edits and withdrawals keep the latest IDs in their committed order.
    var matched = 0
    for (item in items) {
        if (matched == latest.items.size) break
        if (item.id == latest.items[matched].id) matched++
    }
    if (matched == latest.items.size) return latest
    if (matched == items.size) return copy(items = latest.items.subList(0, matched))

    val rows = latest.items.associateBy { it.id }
    return copy(items = items.mapNotNull { rows[it.id] })
}

/** Keep just the last window's local day lookups. Rows always come from the current page. */
private class ArtifactDays(dates: LocalActivityDates) {
    private class Entry(val time: Long, val day: LocalCalendarDay)

    private val dayOf = dates.dayLookup()
    private var previous: List<Entry> = emptyList()

    fun group(items: List<ArtifactItem>): Map<LocalCalendarDay, List<ArtifactItem>> {
        val next = ArrayList<Entry>(items.size)
        var index = 0
        val groups = items.groupBy { item ->
            val time = item.listedAt
            // Both windows are newest first. Even if a held row moves, only exact times hit.
            while (index < previous.size && previous[index].time > time) index++
            val entry =
                previous.getOrNull(index)?.takeIf { it.time == time } ?: Entry(time, dayOf(time))
            next.add(entry)
            entry.day
        }
        previous = next
        return groups
    }
}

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
) {
    val inputMode = LocalInputModeManager.current
    val filter = query.filter
    val feedbackScope = rememberCoroutineScope()
    val favoriteFailure = stringResource(R.string.artifact_favorite_failed)
    val returnRequest = returnFocus.pending
    val current = state.takeIf { it.query == query }
    val listState = ArtifactCatalogListState(current?.page, current?.failedRead, current?.reading)
    val (displayedPage, failure, reading) =
        when (state.failedRead) {
            ArtifactCatalogFailure.Denied,
            ArtifactCatalogFailure.Missing,
            ArtifactCatalogFailure.ChatUnavailable -> listState
            else ->
                key(model, query) {
                    retainSearchResultsWhileComposing(listState, hasPendingInput)
                }
        }
    // Hold the order while the IME composes, but only show rows the current catalog allows.
    val probeStart = android.os.SystemClock.elapsedRealtimeNanos()
    val bytes0 = android.os.Debug.getRuntimeStat("art.gc.bytes-allocated")!!.toLong()
    val cpu0 = android.os.Debug.threadCpuTimeNanos()
    val latest = current?.page
    val page =
        when {
            latest == null || displayedPage == null -> null
            displayedPage === latest -> latest
            else -> remember(displayedPage, latest) { displayedPage.whileComposing(latest) }
        }
    val localDates = rememberLocalActivityDates()
    val cpu1 = android.os.Debug.threadCpuTimeNanos()
    val bytes1 = android.os.Debug.getRuntimeStat("art.gc.bytes-allocated")!!.toLong()
    val cpu2 = android.os.Debug.threadCpuTimeNanos()
    val groups =
        if (page == null || page.items.isEmpty()) emptyMap()
        else {
            val days = remember(model, query, localDates) { ArtifactDays(localDates) }
            remember(days, page.items) { days.group(page.items) }
        }
    val cpu3 = android.os.Debug.threadCpuTimeNanos()
    val bytes2 = android.os.Debug.getRuntimeStat("art.gc.bytes-allocated")!!.toLong()
    android.util.Log.i(
        "CatalogProbe",
        "$probeStart ${page?.items?.size} ${cpu1-cpu0} ${bytes1-bytes0} ${cpu3-cpu2} ${bytes2-bytes1}",
    )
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
                Modifier.fillMaxWidth().weight(1f).pageBottomInset(),
            )
            return@Column
        }
        val showSkeleton =
            page == null &&
                key(query) {
                    rememberArtifactCatalogSkeleton(current, preparing = model == null)
                }
        val bottomInset = rememberPageBottomInset()
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f).then(bottomInset.modifier)) {
            // While composing, every held row may disappear before new matches are shown.
            val empty = page != null && latest?.items?.isEmpty() == true && page.nextCursor == null
            val bottomPadding =
                if (empty) workspaceSearchEmptyBottomPadding else workspaceHubListBottomPadding
            val viewport = (maxHeight - bottomPadding - bottomInset.height).coerceAtLeast(0.dp)
            LazyColumn(
                modifier =
                    Modifier.fillMaxSize().align(Alignment.TopCenter).testTag("artifact_list"),
                state = position,
                contentPadding = bottomInset.contentPadding(bottom = bottomPadding),
            ) {
                if (showSkeleton) {
                    item {
                        WorkspaceSearchGroupHeading(
                            label = null,
                            Modifier.padding(horizontal = 16.dp),
                            topPadding = 8.dp,
                        )
                    }
                    val count = 4
                    items(count) { index ->
                        ArtifactRowPlaceholder(
                            segmented = SegmentedRowPosition(index, count),
                            // The list item's padding contributes to the menu's touch target.
                            trailingSize = IconButtonDefaults.smallContainerSize().width,
                        )
                    }
                }
                if (empty) {
                    item {
                        ArtifactEmpty(
                            viewport,
                            hasKeyword = query.keyword.isNotBlank(),
                            filter = filter,
                            onClear = onClearQuery,
                            onShowAll = {
                                onFilter(ArtifactFilter.All)
                                filterFocus.restoreFocusIfKeyboard(inputMode)
                            },
                        )
                    }
                }
                val loadingMoreInLastGroup =
                    failure != ArtifactCatalogFailure.More &&
                        reading == ArtifactCatalogRead.More &&
                        groups.isNotEmpty()
                groups.entries.forEachIndexed { index, (day, rows) ->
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
                            Modifier.directoryReturnRowFocus(
                                returnFocus = returnFocus,
                                rowKey = item.id,
                                returnRowKey = returnRow?.key,
                                requester = rowFocus,
                                canChooseAlternative = canChooseAlternative,
                                request = returnRequest,
                                rowStillPresent = {
                                    // A row removed by refresh still needs a focus handoff.
                                    model?.observeCatalog(query)?.value?.page?.items?.any {
                                        it.id == item.id
                                    } == true
                                },
                            )
                        ArtifactRow(
                            item = item,
                            date = localDates.clockTime(item.listedAt),
                            selected = item.id == selectedId,
                            model = model,
                            segmented = SegmentedRowPosition(rowIndex, segmentCount),
                            modifier = focusModifier,
                            onFavoriteFailure = {
                                feedbackScope.launch {
                                    refreshSnackbar.showFeedbackFailure(favoriteFailure)
                                }
                            },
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
            ArtifactRefreshFeedback(
                refreshSnackbar,
                Modifier.align(Alignment.BottomCenter).pageBottomInset(),
            )
        }
    }
}

private fun Map<LocalCalendarDay, List<ArtifactItem>>.returnRow(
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

@Composable
fun rememberArtifactCatalogSkeleton(
    state: ArtifactCatalogState?,
    preparing: Boolean = false,
): Boolean {
    val round = state?.initialReadRound?.takeIf { state.catalog == null }
    return rememberContentPresentationSkeleton(round?.startedAt, preparing, readScope = round)
}

@Composable
internal fun ArtifactRow(
    item: ArtifactItem,
    date: String,
    selected: Boolean,
    model: ArtifactCatalogModel?,
    segmented: SegmentedRowPosition,
    modifier: Modifier,
    onFavoriteFailure: () -> Unit,
    onClick: () -> Unit,
) {
    val media: @Composable () -> Unit = {
        Box {
            WorkspaceToolDirectoryMedia { ArtifactThumbnail(item, model) }
            if (model?.actions?.favorite(item) == true) {
                Icon(
                    painterResource(R.drawable.okou_ic_star),
                    stringResource(R.string.artifact_favorites),
                    Modifier.align(Alignment.BottomEnd)
                        .background(MaterialTheme.colorScheme.primary, CircleShape)
                        .size(18.dp)
                        .padding(2.dp),
                    tint = MaterialTheme.colorScheme.onPrimary,
                )
            }
        }
    }
    val menu: @Composable () -> Unit = {
        if (model != null) {
            ViewerOverflowMenu(
                label = R.string.artifact_actions,
                overflowActions =
                    artifactMenuActions(model, item, onFavoriteFailure = onFavoriteFailure),
            )
        }
    }
    OkouSegmentedItem(
        position = segmented,
        selected = selected,
        onClick = onClick,
        modifier = modifier.testTag("artifact_row"),
        leadingContent = media,
        supportingContent = {
            Text(
                stringResource(
                    UiR.string.okou_metadata,
                    stringResource(item.kind.label()),
                    date,
                ),
            )
        },
        trailingContent = menu,
    ) {
        Text(item.title)
    }
}

@Composable
internal fun ArtifactCatalogModel.rememberThumbnail(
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
            Modifier.size(OkouIconSize.standard),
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
    trailingSize: Dp = OkouIconSize.inline,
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
        trailingContent = {
            Spacer(Modifier.size(trailingSize).testTag("artifact_row_trailing"))
        },
        content = title,
    )
}

@Composable
private fun ArtifactEmpty(
    viewportHeight: Dp,
    hasKeyword: Boolean,
    filter: ArtifactFilter,
    onClear: () -> Unit,
    onShowAll: () -> Unit,
) {
    val filtered = filter != ArtifactFilter.All
    val label =
        when {
            hasKeyword -> R.string.artifact_no_matches
            filter == ArtifactFilter.Favorites -> R.string.artifact_favorites_empty
            filtered -> R.string.artifact_empty_type
            else -> R.string.artifact_empty
        }
    val recovery: (@Composable () -> Unit)? =
        if (!hasKeyword && !filtered) null
        else {
            {
                // iOS `OkouEmptyState` offers its recovery as a compact outline action.
                PreviewOutlineButton(
                    label =
                        stringResource(
                            if (hasKeyword) R.string.artifact_clear_keyword
                            else R.string.artifact_show_all,
                        ),
                    onClick = if (hasKeyword) onClear else onShowAll,
                )
            }
        }
    ContentEmpty(
        label,
        viewportHeight,
        modifier = Modifier.padding(horizontal = 16.dp),
        icon = if (hasKeyword || filtered) ContentEmptyIcon else UiR.drawable.okou_ic_layers,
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
        ArtifactCatalogFailure.More -> UiR.string.okou_load_more_failed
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
        ArtifactFilter.All -> UiR.string.chat_search_all
        ArtifactFilter.Favorites -> R.string.artifact_favorites
        ArtifactFilter.Files -> R.string.artifact_filter_files
        ArtifactFilter.Websites -> R.string.artifact_filter_sites
        ArtifactFilter.Images -> R.string.artifact_filter_images
        ArtifactFilter.Presentations -> R.string.artifact_filter_presentations
    }

fun ArtifactKind.label(): Int =
    when (this) {
        ArtifactKind.File -> MediaR.string.artifact_file
        ArtifactKind.Pdf -> MediaR.string.artifact_pdf
        ArtifactKind.Zip -> MediaR.string.artifact_zip
        ArtifactKind.Database -> MediaR.string.artifact_database
        ArtifactKind.Website -> MediaR.string.artifact_site
        ArtifactKind.Image -> MediaR.string.artifact_image
        ArtifactKind.Presentation,
        ArtifactKind.PresentationFile -> MediaR.string.artifact_presentation
        ArtifactKind.Video -> MediaR.string.artifact_video
        ArtifactKind.Audio -> MediaR.string.artifact_audio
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
        ArtifactKind.Avatar -> MediaR.drawable.okou_ic_videocam
        ArtifactKind.SharedConversation -> UiR.drawable.okou_ic_chat
        ArtifactKind.Audio -> UiR.drawable.okou_ic_audio_file
    }
