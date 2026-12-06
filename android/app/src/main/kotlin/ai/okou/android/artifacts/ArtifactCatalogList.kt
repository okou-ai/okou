package ai.okou.android.artifacts

import ai.okou.android.ContentEmpty
import ai.okou.android.ContentReadFailure
import ai.okou.android.DirectoryReturnFocus
import ai.okou.android.DirectoryReturnFocus.RowPosition
import ai.okou.android.PreserveReturnRowPosition
import ai.okou.android.R
import ai.okou.android.SegmentedRowPosition
import ai.okou.android.WorkspaceFilterRow
import ai.okou.android.WorkspaceSearchGroupHeading
import ai.okou.android.WorkspaceSearchInput
import ai.okou.android.WorkspaceToolDirectoryControls
import ai.okou.android.WorkspaceToolDirectoryRow
import ai.okou.android.WorkspaceToolDirectoryRowSkeleton
import ai.okou.android.chat.ChatSkeletonBlock
import ai.okou.android.hasPendingSearchText
import ai.okou.android.rememberContentPresentationSkeleton
import ai.okou.android.restoreDirectoryFocus
import ai.okou.android.retainSearchResultsWhileComposing
import ai.okou.android.searchClearAction
import ai.okou.android.workspaceSearchFocusOutline
import ai.okou.android.workspaceSegmentedListItemColors
import ai.okou.android.workspaceSegmentedRowPadding
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.icu.util.Calendar
import android.icu.util.GregorianCalendar
import android.icu.util.TimeZone as IcuTimeZone
import android.text.format.DateFormat
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.maxLengthReject
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleStartEffect
import java.text.SimpleDateFormat
import java.util.Date
import java.util.TimeZone
import kotlin.math.abs

private data class ArtifactCatalogListState(
    val page: ArtifactPage?,
    val failure: ArtifactCatalogFailure?,
    val reading: ArtifactCatalogRead?,
)

@Composable
internal fun ArtifactCatalogList(
    model: ArtifactCatalogModel?,
    state: ArtifactCatalogState,
    refreshSnackbar: SnackbarHostState,
    input: TextFieldState,
    query: ArtifactQuery,
    onFilter: (ArtifactFilter) -> Unit,
    position: LazyListState,
    selectedId: String?,
    returnFocus: DirectoryReturnFocus,
    onSelect: (ArtifactItem, ArtifactPreviewVisit?) -> Unit,
    onClose: () -> Unit,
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
                key(input, query) {
                    retainSearchResultsWhileComposing(
                        listState,
                        hasPendingSearchText(input.text, input.composition, query.keyword),
                    )
                }
        }
    val localDates = rememberArtifactDates()
    val groups =
        remember(page, query, localDates.today, localDates.yesterday) {
            page
                ?.items
                ?.groupBy { item ->
                    if (query.keyword.isBlank()) localDates.group(checkNotNull(item.createdAt))
                    else ArtifactDay.Search
                }
                .orEmpty()
        }
    val searchFocus = remember { FocusRequester() }
    val clearQuery = searchClearAction(searchFocus) { input.clearText() }
    val allFilterFocus = remember { FocusRequester() }
    val rowFocus = remember { FocusRequester() }
    val layoutDirection = LocalLayoutDirection.current
    val rowStartPadding = ListItemDefaults.ContentPadding.calculateStartPadding(layoutDirection)
    val rowEndPadding = ListItemDefaults.ContentPadding.calculateEndPadding(layoutDirection)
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
            .fillMaxHeight()
            .restoreDirectoryFocus(
                returnFocus,
                page != null || failure != null,
                position,
                rowFocus,
                searchFocus,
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
        ArtifactToolbar(
            R.string.artifact_title,
            R.string.artifact_return_workspace,
            onClose,
            showDivider = false,
        )
        WorkspaceToolDirectoryControls(
            Modifier.widthIn(max = 730.dp),
            search = {
                WorkspaceSearchInput(
                    state = input,
                    label = stringResource(R.string.artifact_search),
                    onClear = clearQuery,
                    modifier =
                        Modifier.fillMaxWidth()
                            .focusRequester(searchFocus)
                            .testTag("artifact_query"),
                    inputTransformation = InputTransformation.maxLengthReject(256),
                )
            },
            filters = {
                WorkspaceFilterRow(
                    ArtifactFilter.entries,
                    filter,
                    Role.RadioButton,
                    label = { stringResource(it.label()) },
                    modifier = Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = 16.dp),
                    optionModifier = {
                        if (it == ArtifactFilter.All) Modifier.focusRequester(allFilterFocus)
                        else Modifier
                    },
                    onSelect = onFilter,
                )
            },
        )
        if (page == null && failure != null) {
            ArtifactInitialReadFailure(
                failure,
                Modifier.widthIn(max = 730.dp).weight(1f),
            )
            return@Column
        }
        if (page == null && startupRecovery != null) {
            Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) { startupRecovery() }
            return@Column
        }
        val showSkeleton =
            page == null &&
                key(query) {
                    rememberArtifactCatalogSkeleton(current, preparing = model == null)
                }
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
            val viewport = (maxHeight - 20.dp).coerceAtLeast(0.dp)
            LazyColumn(
                modifier =
                    Modifier.widthIn(max = 730.dp)
                        .fillMaxWidth()
                        .fillMaxHeight()
                        .align(Alignment.TopCenter)
                        .testTag("artifact_list"),
                state = position,
                contentPadding = PaddingValues(bottom = 20.dp),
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
                if (page?.items?.isEmpty() == true && page.nextCursor == null) {
                    item {
                        ArtifactEmpty(
                            viewport,
                            hasKeyword = query.keyword.isNotBlank(),
                            filtered = filter != ArtifactFilter.All,
                            onClear = clearQuery,
                            onShowAll = {
                                onFilter(ArtifactFilter.All)
                                allFilterFocus.requestFocus()
                            },
                        )
                    }
                }
                groups.entries.forEachIndexed { index, (day, rows) ->
                    if (day != ArtifactDay.Search) {
                        item(key = day.name) {
                            WorkspaceSearchGroupHeading(
                                stringResource(day.label),
                                Modifier.padding(start = rowStartPadding, end = rowEndPadding),
                                topPadding = if (index == 0) 8.dp else 12.dp,
                            )
                        }
                    }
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
                            date =
                                localDates.timestamp(
                                    checkNotNull(item.createdAt),
                                    showDay = day == ArtifactDay.Search,
                                ),
                            selected = item.id == selectedId,
                            model = model,
                            segmented = SegmentedRowPosition(rowIndex, rows.size),
                            topOffset = if (day == ArtifactDay.Search) 8.dp else 0.dp,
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
                        ArtifactRowPlaceholder(
                            pageFailed = failure == ArtifactCatalogFailure.More,
                            segmented = SegmentedRowPosition(0, 1),
                            topOffset =
                                if (page?.items.isNullOrEmpty()) 8.dp
                                else ListItemDefaults.SegmentedGap,
                        )
                    }
                }
            }
            ArtifactRefreshFeedback(refreshSnackbar, Modifier.align(Alignment.BottomCenter))
        }
    }
}

private fun Map<ArtifactDay, List<ArtifactItem>>.returnRow(
    openingKey: String,
    openingIndex: Int?,
): RowPosition? {
    var firstRowIndex = 0
    var nearest: RowPosition? = null
    for ((day, rows) in this) {
        if (day != ArtifactDay.Search) firstRowIndex++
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

internal fun Modifier.artifactReturnRowFocus(
    returnFocus: DirectoryReturnFocus,
    request: DirectoryReturnFocus.Request,
    requester: FocusRequester,
    rowKey: String,
    model: ArtifactCatalogModel?,
    query: ArtifactQuery,
): Modifier =
    then(PreserveReturnRowPosition).focusRequester(requester).onFocusChanged {
        if (!it.hasFocus && request.refreshRow?.key == rowKey) {
            val latest = model?.state?.value
            // A row removed by refresh still needs a focus handoff.
            if (latest?.query == query && latest.page?.items?.any { it.id == rowKey } == true) {
                returnFocus.finish(request)
            }
        }
    }

@Composable
internal fun rememberArtifactCatalogSkeleton(
    state: ArtifactCatalogState?,
    preparing: Boolean = false,
): Boolean {
    val round = state?.initialReadRound?.takeIf { state.catalog == null }
    return rememberContentPresentationSkeleton(round?.startedAt, preparing, readScope = round)
}

@Composable
internal fun ArtifactToolbar(
    @StringRes title: Int,
    @StringRes back: Int,
    onBack: () -> Unit,
    horizontalPadding: Dp = 12.dp,
    backFocus: FocusRequester? = null,
    showDivider: Boolean = true,
) {
    val backModifier = backFocus?.let { Modifier.focusRequester(it) } ?: Modifier
    val titleLineHeight = MaterialTheme.typography.titleLarge.lineHeight
    val minimum = with(LocalDensity.current) { maxOf(64.dp, titleLineHeight.toDp() + 16.dp) }
    Row(
        Modifier.fillMaxWidth().heightIn(min = minimum).padding(horizontal = horizontalPadding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        IconButton(
            onClick = onBack,
            modifier = backModifier.workspaceSearchFocusOutline(CircleShape),
        ) {
            Icon(painterResource(R.drawable.ic_arrow_back), stringResource(back))
        }
        Text(
            stringResource(title),
            Modifier.weight(1f).semantics { heading() },
            style = MaterialTheme.typography.titleLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
    if (showDivider) {
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    }
}

@Composable
private fun ArtifactRow(
    item: ArtifactItem,
    date: String,
    selected: Boolean,
    model: ArtifactCatalogModel?,
    segmented: SegmentedRowPosition,
    topOffset: Dp,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    WorkspaceToolDirectoryRow(
        title = item.title,
        selected = selected,
        onClick = onClick,
        modifier = modifier.testTag("artifact_row"),
        segmented = segmented,
        topOffset = topOffset,
        leading = { ArtifactThumbnail(item, model) },
    ) {
        Text(stringResource(R.string.artifact_metadata, stringResource(item.kind.label()), date))
    }
}

@Composable
private fun ArtifactThumbnail(
    item: ArtifactItem,
    model: ArtifactCatalogModel?,
) {
    val image =
        item.thumbnail?.let { url ->
            key(model, url, item.catalogImageIdentity, model?.thumbnailRevision) {
                val bitmap by
                    produceState(model?.cachedThumbnail(url, item)) {
                        value = model?.thumbnail(url, item = item)
                    }
                bitmap
            }
        }
    if (image != null) {
        Image(image.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
    } else {
        Icon(
            painterResource(item.kind.icon()),
            null,
            Modifier.size(20.dp),
            tint = MaterialTheme.colorScheme.onBackground,
        )
    }
}

@Composable
internal fun ArtifactRowPlaceholder(
    chatResources: Boolean = false,
    hasSubtitle: Boolean = true,
    pageFailed: Boolean = false,
    segmented: SegmentedRowPosition? = null,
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
        if (segmented == null) 0.dp
        else {
            (if (segmented.index == 0) topOffset else 0.dp) +
                (if (segmented.index < segmented.count - 1) ListItemDefaults.SegmentedGap else 0.dp)
        }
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
        Box(Modifier.height(titleSlot), contentAlignment = Alignment.CenterStart) {
            ChatSkeletonBlock(Modifier.width(144.dp).height(14.dp))
        }
    }
    val subtitle: @Composable () -> Unit = {
        Box(Modifier.height(subtitleSlot), contentAlignment = Alignment.CenterStart) {
            ChatSkeletonBlock(Modifier.width(80.dp).height(14.dp))
        }
    }
    val skeleton = Modifier.testTag("artifact_row_skeleton")
    if (chatResources) {
        if (segmented != null) {
            SegmentedListItem(
                shapes = ListItemDefaults.segmentedShapes(segmented.index, segmented.count),
                colors = workspaceSegmentedListItemColors(),
                modifier =
                    Modifier.fillMaxWidth()
                        .workspaceSegmentedRowPadding(segmented, topOffset)
                        .then(skeleton),
                leadingContent = { ChatSkeletonBlock(Modifier.size(40.dp), cornerRadius = 12.dp) },
                trailingContent = { Box(Modifier.size(24.dp)) },
                supportingContent = subtitle.takeIf { hasSubtitle },
                content = title,
            )
        } else {
            ListItem(
                modifier = skeleton.fillMaxWidth(),
                leadingContent = { ChatSkeletonBlock(Modifier.size(40.dp), cornerRadius = 12.dp) },
                trailingContent = { Box(Modifier.size(24.dp)) },
                supportingContent = subtitle.takeIf { hasSubtitle },
                content = title,
            )
        }
    } else {
        WorkspaceToolDirectoryRowSkeleton(
            skeleton,
            segmented = segmented,
            topOffset = topOffset,
            supportingContent = subtitle,
            content = title,
        )
    }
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
internal fun ArtifactInitialReadFailure(
    failure: ArtifactCatalogFailure,
    modifier: Modifier = Modifier,
) {
    val area = modifier.fillMaxWidth().testTag("artifact_read_error_area")
    if (failure == ArtifactCatalogFailure.Initial) {
        BoxWithConstraints(area) {
            ContentReadFailure(
                R.string.chat_list_first_load_failed,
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
                Modifier.padding(start = 12.dp, end = 12.dp, top = 24.dp),
            )
        }
    }
}

@StringRes
internal fun ArtifactCatalogFailure.label(chatResources: Boolean = false): Int =
    when (this) {
        ArtifactCatalogFailure.Initial ->
            if (chatResources) R.string.chat_resources_load_failed
            else R.string.artifact_catalog_load_failed
        ArtifactCatalogFailure.Refresh -> R.string.artifact_catalog_refresh_failed
        ArtifactCatalogFailure.More -> R.string.artifact_catalog_page_failed
        ArtifactCatalogFailure.Denied -> R.string.artifact_catalog_access_denied
        ArtifactCatalogFailure.Missing -> R.string.artifact_catalog_missing
        ArtifactCatalogFailure.ChatUnavailable -> R.string.history_missing
    }

@Composable
internal fun ArtifactReadNotice(@StringRes label: Int, modifier: Modifier = Modifier) {
    Text(
        stringResource(label),
        modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

internal enum class ArtifactDay(@param:StringRes val label: Int) {
    Today(R.string.artifact_today),
    Yesterday(R.string.artifact_yesterday),
    Earlier(R.string.artifact_earlier),
    Search(R.string.artifact_search),
}

internal class ArtifactDates(
    nowMillis: Long,
    zone: TimeZone,
    private val formatTime: java.text.DateFormat,
    private val formatDate: java.text.DateFormat,
    private val formatMonthDay: java.text.DateFormat,
    private val todayLabel: String,
    private val yesterdayLabel: String,
) {
    val today: Long
    val yesterday: Long
    private val startOfYear: Long

    init {
        val calendar =
            GregorianCalendar(IcuTimeZone.getTimeZone(zone.id)).apply {
                timeInMillis = nowMillis
                // A local date begins at its first valid instant, even when midnight repeats or is
                // skipped.
                repeatedWallTimeOption = Calendar.WALLTIME_FIRST
                skippedWallTimeOption = Calendar.WALLTIME_NEXT_VALID
            }
        val localDay = calendar.get(Calendar.JULIAN_DAY)
        val firstDayOfYear = localDay - (calendar.get(Calendar.DAY_OF_YEAR) - 1)
        today = calendar.startOfDayMillis(localDay)
        yesterday = calendar.startOfDayMillis(localDay - 1)
        startOfYear = calendar.startOfDayMillis(firstDayOfYear)
        formatTime.timeZone = zone
        formatDate.timeZone = zone
        formatMonthDay.timeZone = zone
    }

    fun group(time: Long): ArtifactDay =
        when {
            time >= today -> ArtifactDay.Today
            time >= yesterday -> ArtifactDay.Yesterday
            else -> ArtifactDay.Earlier
        }

    fun timestamp(time: Long, showDay: Boolean): String {
        val value = Date(time)
        val day = group(time)
        if (day == ArtifactDay.Earlier) {
            return if (time >= startOfYear) formatMonthDay.format(value)
            else formatDate.format(value)
        }
        val clock = formatTime.format(value)
        return if (showDay) "${if (day == ArtifactDay.Today) todayLabel else yesterdayLabel} $clock"
        else clock
    }
}

@Composable
internal fun rememberArtifactDates(): ArtifactDates {
    val context = LocalContext.current
    val locale = LocalConfiguration.current.locales[0]
    var calendarRevision by remember { mutableIntStateOf(0) }
    LifecycleStartEffect(context) {
        val receiver =
            object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    calendarRevision++
                }
            }
        val filter =
            IntentFilter(Intent.ACTION_DATE_CHANGED).apply {
                addAction(Intent.ACTION_TIME_CHANGED)
                addAction(Intent.ACTION_TIMEZONE_CHANGED)
            }
        ContextCompat.registerReceiver(
            context,
            receiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        calendarRevision++
        onStopOrDispose { context.unregisterReceiver(receiver) }
    }
    val todayLabel = stringResource(R.string.artifact_today)
    val yesterdayLabel = stringResource(R.string.artifact_yesterday)
    return remember(context, locale, calendarRevision, todayLabel, yesterdayLabel) {
        ArtifactDates(
            nowMillis = System.currentTimeMillis(),
            zone = TimeZone.getDefault(),
            formatTime = DateFormat.getTimeFormat(context),
            formatDate = DateFormat.getMediumDateFormat(context),
            formatMonthDay =
                SimpleDateFormat(DateFormat.getBestDateTimePattern(locale, "MMMd"), locale),
            todayLabel = todayLabel,
            yesterdayLabel = yesterdayLabel,
        )
    }
}

private fun Calendar.startOfDayMillis(localDay: Int): Long {
    clear()
    set(Calendar.JULIAN_DAY, localDay)
    set(Calendar.MILLISECONDS_IN_DAY, 0)
    return timeInMillis
}

internal fun ArtifactFilter.label(): Int =
    when (this) {
        ArtifactFilter.All -> R.string.artifact_all
        ArtifactFilter.Files -> R.string.artifact_filter_files
        ArtifactFilter.Websites -> R.string.artifact_filter_sites
        ArtifactFilter.Images -> R.string.artifact_filter_images
        ArtifactFilter.Presentations -> R.string.artifact_filter_presentations
    }

internal fun ArtifactKind.label(): Int =
    when (this) {
        ArtifactKind.File -> R.string.artifact_file
        ArtifactKind.Website -> R.string.artifact_site
        ArtifactKind.Image -> R.string.artifact_image
        ArtifactKind.Presentation -> R.string.artifact_presentation
        ArtifactKind.Video -> R.string.artifact_video
        ArtifactKind.Audio -> R.string.artifact_audio
        ArtifactKind.Avatar -> R.string.artifact_avatar
        ArtifactKind.SharedConversation -> R.string.artifact_shared_chat
    }

internal fun ArtifactKind.icon(): Int =
    when (this) {
        ArtifactKind.File -> R.drawable.ic_description
        ArtifactKind.Website -> R.drawable.ic_language
        ArtifactKind.Image -> R.drawable.ic_image
        ArtifactKind.Presentation -> R.drawable.ic_slideshow
        ArtifactKind.Video,
        ArtifactKind.Avatar -> R.drawable.ic_videocam
        ArtifactKind.SharedConversation -> R.drawable.ic_chat
        ArtifactKind.Audio -> R.drawable.ic_audio_file
    }
