package ai.okou.android.remotedevices

import ai.okou.android.ContentEmpty
import ai.okou.android.ContentIllustrationLayout
import ai.okou.android.ContentReadFailure
import ai.okou.android.ContentReadFeedback
import ai.okou.android.DirectoryReturnFocus
import ai.okou.android.DirectoryReturnFocus.RowPosition
import ai.okou.android.FeedbackReceipt
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LocalActivityDates
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouSegmentedItem
import ai.okou.android.OkouSkeletonBlock
import ai.okou.android.PaneFeedbackError
import ai.okou.android.PaneFeedbackFailure
import ai.okou.android.PaneReadAnnouncements
import ai.okou.android.PaneReadFeedbackHost
import ai.okou.android.PaneReadNotice
import ai.okou.android.SegmentedRowPosition
import ai.okou.android.WorkspaceSearchGroupHeading
import ai.okou.android.WorkspaceToolDirectoryRow
import ai.okou.android.WorkspaceToolDirectoryRowSkeleton
import ai.okou.android.WorkspaceToolDirectorySkeletonLine
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.directoryReturnRowFocus
import ai.okou.android.feature.remotedevices.R
import ai.okou.android.rememberContentPresentationSkeleton
import ai.okou.android.rememberDestinationResumed
import ai.okou.android.rememberExpiryClock
import ai.okou.android.rememberLocalActivityDates
import ai.okou.android.restoreDirectoryFocus
import ai.okou.android.retainSearchResultsWhileComposing
import ai.okou.android.state.ComputersDirectoryScope
import ai.okou.android.workspaceHubListBottomPadding
import ai.okou.android.workspaceSearchEmptyBottomPadding
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.time.Instant

const val CloudComputersItemKey = "cloud-computers"
private const val SetupEntryKey = "section-mine"

fun activeCloudChatRowKey(id: String): String = "cloud-active-chat-$id"

fun computerRowKey(id: String): String = "computer:$id"

data class ActiveCloudChat(
    val id: String,
    val title: String,
)

data class ComputersCatalogSections(
    val mine: List<RemoteDeviceItem>,
    val shared: List<RemoteDeviceItem>,
) {
    val isEmpty: Boolean
        get() = mine.isEmpty() && shared.isEmpty()

    fun containsId(id: String): Boolean = mine.any { it.id == id } || shared.any { it.id == id }
}

fun computersCatalogSections(
    state: RemoteDeviceDirectoryUiState,
    scope: ComputersDirectoryScope,
    query: String,
): ComputersCatalogSections? {
    val devices = state.devices ?: return null
    val mine =
        if (scope == ComputersDirectoryScope.SharedWithMe) emptyList()
        else devices.filter { !it.sharedWithMe && it.matchesSearch(query) }
    val shared =
        if (scope == ComputersDirectoryScope.Mine) emptyList()
        else devices.filter { it.sharedWithMe && it.matchesSearch(query) }
    return ComputersCatalogSections(mine = mine, shared = shared)
}

internal fun computersReturnRowPosition(
    sections: ComputersCatalogSections?,
    showCloudCard: Boolean,
    key: String,
    activeChats: List<ActiveCloudChat> = emptyList(),
    showEmptyActiveChats: Boolean = false,
    showActiveChatsScopeHint: Boolean = false,
    showConnect: Boolean = false,
): RowPosition? {
    var offset = 0
    if (showCloudCard) {
        offset += 2 // CloudComputersItemKey + section-active-chats heading
        if (activeChats.isNotEmpty()) {
            val chatIndex = activeChats.indexOfFirst { activeCloudChatRowKey(it.id) == key }
            if (chatIndex >= 0) return RowPosition(key, offset + chatIndex)
            offset += activeChats.size
        } else if (showEmptyActiveChats) {
            offset++ // cloud-active-chats-empty
        }
        if (showActiveChatsScopeHint) {
            offset++ // cloud-scope-hint
        }
    }
    if (sections == null) return null
    if (showConnect && key == SetupEntryKey) return RowPosition(key, offset)
    if (sections.mine.isNotEmpty() || showConnect) {
        offset++ // section-mine heading
        val mineIndex = sections.mine.indexOfFirst { computerRowKey(it.id) == key }
        if (mineIndex >= 0) return RowPosition(key, offset + mineIndex)
        offset += sections.mine.size
    }
    if (sections.shared.isNotEmpty()) {
        offset++ // section-shared heading
        val sharedIndex = sections.shared.indexOfFirst { computerRowKey(it.id) == key }
        if (sharedIndex >= 0) return RowPosition(key, offset + sharedIndex)
    }
    return null
}

@Composable
fun ComputersCatalogBody(
    model: RemoteDeviceDirectoryModel?,
    state: RemoteDeviceDirectoryUiState,
    scope: ComputersDirectoryScope,
    query: String,
    hasPendingInput: Boolean,
    currentUserId: String?,
    computerLimit: Int?,
    isWorkspaceAdmin: Boolean,
    activeChats: List<ActiveCloudChat>,
    runningIndicator: @Composable (Int) -> Unit,
    position: LazyListState,
    announcements: PaneReadAnnouncements,
    selectedId: String?,
    returnFocus: DirectoryReturnFocus,
    fallbackFocus: FocusRequester,
    filterFocus: FocusRequester,
    rowStillPresent: (String) -> Boolean,
    waitingForWorkspace: Boolean,
    onClearQuery: () -> Unit,
    onScope: (ComputersDirectoryScope) -> Unit,
    onSelectDevice: (RemoteDeviceItem) -> Unit,
    onOpenChat: (String) -> Unit,
    onManageLimit: () -> Boolean,
    modifier: Modifier = Modifier,
    startupRecovery: (@Composable () -> Unit)? = null,
) {
    val resumed = rememberDestinationResumed()
    SideEffect {
        if (resumed) {
            announcements.retain(
                listOfNotNull(state.directoryFailureRound, state.cloudFailureRound),
            )
        }
    }
    var browserUnavailable by remember(scope, query) { mutableStateOf<FeedbackReceipt<Int>?>(null) }
    val directory =
        key(scope, query, state.directoryFailure == RemoteDeviceReadFailure.Unavailable) {
            retainSearchResultsWhileComposing(state, hasPendingInput)
        }
    val sections =
        remember(directory.devices, scope, query) {
            computersCatalogSections(directory, scope, query)
        }
    val showCloudCard =
        scope == ComputersDirectoryScope.All && query.isEmpty() && startupRecovery == null
    val input = LocalInputModeManager.current
    if (model != null) {
        LaunchedWhenInteractive(model) { model.refreshSessionSwitches() }
    }
    val showConnect =
        query.isEmpty() &&
            scope != ComputersDirectoryScope.SharedWithMe &&
            model != null &&
            model.sessionSwitches.collectAsStateWithLifecycle().value["computers"] == true
    val connect: () -> Unit = { model?.openComputerSetup() }
    val visibleDevices =
        remember(sections) {
            if (sections == null) emptyList() else sections.mine + sections.shared
        }
    val expiries = remember(visibleDevices) { visibleDevices.flatMap { it.timedExpiries() } }
    val now = rememberExpiryClock(expiries)
    val dates = rememberLocalActivityDates()

    val showDirectorySkeleton =
        sections == null &&
            (directory.directoryFailure == null || directory.directoryRefreshing) &&
            startupRecovery == null &&
            key(scope, query) {
                rememberContentPresentationSkeleton(
                    directory.directoryStartedAt,
                    preparing = waitingForWorkspace,
                )
            }
    val showCloudSkeleton =
        showCloudCard &&
            directory.cloudUsage == null &&
            !directory.cloudFailed &&
            rememberContentPresentationSkeleton(
                directory.cloudStartedAt,
                preparing = waitingForWorkspace,
            )

    val notices =
        listOfNotNull(
            directory.directoryFailureRound
                ?.takeIf {
                    sections != null &&
                        directory.directoryFailure != RemoteDeviceReadFailure.Unavailable
                }
                ?.let { PaneReadNotice(it, R.string.computers_refresh_failed) },
            directory.cloudFailureRound
                ?.takeIf { showCloudCard && directory.cloudUsage != null }
                ?.let { PaneReadNotice(it, R.string.computers_cloud_refresh_failed) },
        )

    val cloudMine = directory.cloudUsage?.activeFor(currentUserId) ?: 0
    val showEmptyActiveChats = showCloudCard && activeChats.isEmpty() && cloudMine == 0
    val showActiveChatsScopeHint =
        showCloudCard && directory.cloudUsage != null && cloudMine != activeChats.size
    val latestActiveChats by rememberUpdatedState(activeChats)

    val restoreFocus = remember { FocusRequester() }
    val returnRequest = returnFocus.pending
    val restoreRow = returnRequest?.rowKey
    val returnRow = restoreRow?.let { key ->
        computersReturnRowPosition(
            sections = sections,
            showCloudCard = showCloudCard,
            key = key,
            activeChats = activeChats,
            showEmptyActiveChats = showEmptyActiveChats,
            showActiveChatsScopeHint = showActiveChatsScopeHint,
            showConnect = showConnect,
        )
    }
    val hasFocusableRows =
        (sections != null && !sections.isEmpty) || (showCloudCard && activeChats.isNotEmpty())
    val canChooseAlternative = returnRequest != null && returnRow == null && hasFocusableRows
    val returnReady =
        sections != null ||
            directory.directoryFailure != null ||
            (showCloudCard && returnRow != null)

    Column(
        modifier
            .fillMaxSize()
            .restoreDirectoryFocus(
                returnFocus,
                returnReady,
                position,
                restoreFocus,
                fallbackFocus,
                rowEnabled = returnRow != null,
                requestMissingRowAlternative = { request ->
                    canChooseAlternative &&
                        returnFocus.requestNearestVisibleRow(position, request.previousIndex)
                },
                revealRow = returnRow,
                refreshInProgress = directory.directoryRefreshing,
            ),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) directoryContent@{
        if (
            !showCloudCard &&
                startupRecovery == null &&
                sections == null &&
                directory.directoryFailure != null &&
                !directory.directoryRefreshing
        ) {
            val isUnavailable = directory.directoryFailure == RemoteDeviceReadFailure.Unavailable
            val viewport = if (isUnavailable) Modifier else Modifier.weight(1f)
            ComputersReadFailure(
                failure = directory.directoryFailure,
                modifier =
                    viewport
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .testTag("computers-directory"),
                layout = ContentIllustrationLayout.Viewport,
            )
            return@directoryContent
        }

        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val bottomPadding =
                if (!showCloudCard && sections?.isEmpty == true) workspaceSearchEmptyBottomPadding
                else workspaceHubListBottomPadding
            val bodyHeight = (maxHeight - bottomPadding).coerceAtLeast(0.dp)

            @Composable
            fun focusableRowModifier(rowKey: String, stillPresent: () -> Boolean): Modifier =
                Modifier.directoryReturnRowFocus(
                        returnFocus = returnFocus,
                        rowKey = rowKey,
                        returnRowKey = returnRow?.key,
                        requester = restoreFocus,
                        canChooseAlternative = canChooseAlternative,
                        request = returnRequest,
                        rowStillPresent = stillPresent,
                    )
                    .testTag(rowKey)

            @Composable
            fun rowModifier(device: RemoteDeviceItem): Modifier =
                focusableRowModifier(computerRowKey(device.id)) { rowStillPresent(device.id) }

            LazyColumn(
                modifier = Modifier.fillMaxSize().testTag("computers-directory"),
                state = position,
                contentPadding = PaddingValues(bottom = bottomPadding),
            ) {
                if (showCloudCard) {
                    item(key = CloudComputersItemKey) {
                        CloudComputersCard(
                            usage = directory.cloudUsage,
                            failed = directory.cloudFailed,
                            showSkeleton = showCloudSkeleton,
                            currentUserId = currentUserId,
                            isWorkspaceAdmin = isWorkspaceAdmin,
                            onManageLimit = {
                                if (!onManageLimit()) {
                                    browserUnavailable =
                                        FeedbackReceipt(UiR.string.browser_unavailable)
                                }
                            },
                        )
                    }
                    item(key = "section-active-chats") {
                        ComputersSectionHeading(
                            title = stringResource(R.string.computers_cloud_active_chats),
                            trailingLabel = activeChats.size.toString(),
                            topPadding = 12.dp,
                        )
                    }
                    if (activeChats.isNotEmpty()) {
                        itemsIndexed(
                            activeChats,
                            key = { _, chat -> activeCloudChatRowKey(chat.id) },
                        ) { index, chat ->
                            val rowKey = activeCloudChatRowKey(chat.id)
                            OkouSegmentedItem(
                                position = SegmentedRowPosition(index, activeChats.size),
                                onClick = { onOpenChat(chat.id) },
                                modifier =
                                    focusableRowModifier(rowKey) {
                                        latestActiveChats.any { it.id == chat.id }
                                    },
                                leadingContent = {
                                    Box(
                                        Modifier.size(24.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        runningIndicator(index)
                                    }
                                },
                                trailingContent = {
                                    Icon(
                                        painterResource(UiR.drawable.okou_ic_chevron_right),
                                        contentDescription = null,
                                        modifier = Modifier.size(24.dp),
                                    )
                                },
                            ) {
                                Text(
                                    chat.title,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    } else if (showEmptyActiveChats) {
                        item(key = "cloud-active-chats-empty") {
                            Text(
                                stringResource(R.string.computers_cloud_no_active_chats),
                                Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    if (showActiveChatsScopeHint) {
                        item(key = "cloud-scope-hint") {
                            Text(
                                stringResource(R.string.computers_cloud_scope_hint),
                                Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                                    .testTag("cloud-scope-hint"),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                when {
                    sections == null && startupRecovery != null -> {
                        item(key = "computers-recovery") {
                            Box(Modifier.padding(horizontal = 16.dp)) { startupRecovery() }
                        }
                    }
                    sections == null &&
                        directory.directoryFailure != null &&
                        !directory.directoryRefreshing -> {
                        item(key = "computers-failure") {
                            ComputersReadFailure(
                                failure = directory.directoryFailure,
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                                layout = ContentIllustrationLayout.Section,
                            )
                        }
                    }
                    sections == null -> {
                        if (showDirectorySkeleton) {
                            item(key = "computers-skeleton") {
                                ComputersDirectorySkeleton(
                                    topOffset = if (showCloudCard) 12.dp else 8.dp,
                                )
                            }
                        }
                    }
                    sections.isEmpty -> {
                        item(key = if (showConnect) SetupEntryKey else "computers-empty") {
                            val emptyLayout =
                                if (showCloudCard) ContentIllustrationLayout.Section
                                else ContentIllustrationLayout.Viewport
                            when {
                                query.isNotEmpty() ->
                                    ComputersDirectoryEmpty(
                                        title = R.string.computers_empty_search,
                                        viewportHeight = bodyHeight,
                                        layout = emptyLayout,
                                        action = UiR.string.chat_search_clear,
                                        onAction = onClearQuery,
                                    )
                                scope == ComputersDirectoryScope.SharedWithMe ->
                                    ComputersDirectoryEmpty(
                                        title = R.string.computers_empty_shared,
                                        viewportHeight = bodyHeight,
                                        layout = emptyLayout,
                                        action = R.string.computers_show_all,
                                        onAction = {
                                            onScope(ComputersDirectoryScope.All)
                                            filterFocus.requestFocus()
                                        },
                                    )
                                else ->
                                    ComputersDirectoryEmpty(
                                        title = R.string.computers_empty_mine,
                                        viewportHeight = bodyHeight,
                                        layout = emptyLayout,
                                        action =
                                            R.string.computers_setup_title.takeIf { showConnect },
                                        actionModifier =
                                            focusableRowModifier(SetupEntryKey) { true },
                                        onAction = connect,
                                    )
                            }
                        }
                    }
                    else -> {
                        if (sections.mine.isNotEmpty() || showConnect) {
                            item(key = SetupEntryKey) {
                                val quota =
                                    computerLimit
                                        ?.takeIf { query.isEmpty() }
                                        ?.let { limit ->
                                            stringResource(
                                                R.string.computers_quota_value,
                                                directory.linkedComputerCount,
                                                limit,
                                            )
                                        }
                                ComputersSectionHeading(
                                    title = stringResource(R.string.computers_scope_mine),
                                    trailingLabel = quota,
                                    topPadding = if (showCloudCard) 12.dp else 8.dp,
                                    action =
                                        if (showConnect) {
                                            {
                                                ConnectComputerButton(
                                                    onClick = connect,
                                                    modifier =
                                                        focusableRowModifier(SetupEntryKey) {
                                                            true
                                                        },
                                                )
                                            }
                                        } else null,
                                )
                            }
                            itemsIndexed(
                                sections.mine,
                                key = { _, it -> computerRowKey(it.id) },
                            ) { index, device ->
                                ComputerDirectoryRow(
                                    device = device,
                                    presence = directory.presenceFor(device),
                                    hasUpdate = directory.hasAvailableUpdate(device),
                                    updating = directory.isUpdating(device),
                                    now = now,
                                    dates = dates,
                                    selected = selectedId == device.id,
                                    segmented = SegmentedRowPosition(index, sections.mine.size),
                                    modifier = rowModifier(device),
                                    onClick = { onSelectDevice(device) },
                                )
                            }
                        }
                        if (sections.shared.isNotEmpty()) {
                            item(key = "section-shared") {
                                WorkspaceSearchGroupHeading(
                                    stringResource(R.string.computers_scope_shared),
                                    Modifier.padding(horizontal = 16.dp),
                                    topPadding =
                                        if (sections.mine.isEmpty() && !showCloudCard) 8.dp
                                        else 12.dp,
                                )
                            }
                            itemsIndexed(
                                sections.shared,
                                key = { _, it -> computerRowKey(it.id) },
                            ) { index, device ->
                                ComputerDirectoryRow(
                                    device = device,
                                    presence = null,
                                    hasUpdate = false,
                                    updating = false,
                                    now = now,
                                    dates = dates,
                                    selected = selectedId == device.id,
                                    segmented = SegmentedRowPosition(index, sections.shared.size),
                                    modifier = rowModifier(device),
                                    onClick = { onSelectDevice(device) },
                                )
                            }
                        }
                    }
                }
            }

            key(scope, query) {
                PaneReadFeedbackHost(
                    notices = notices,
                    announcements = announcements,
                    modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp),
                    retainOrders = null,
                    extraErrors = { snackbar ->
                        val receipt = browserUnavailable
                        if (receipt == null) {
                            emptyList()
                        } else {
                            val message = stringResource(receipt.value)
                            listOf(
                                PaneFeedbackError(receipt.order) {
                                    PaneFeedbackFailure(snackbar, receipt, message) {
                                        if (browserUnavailable === receipt) {
                                            browserUnavailable = null
                                        }
                                    }
                                },
                            )
                        }
                    },
                )
            }
        }
    }

    if (model != null && state.setup != null && showConnect) {
        ComputerSetupSheet(
            model = model,
            state = state,
            setup = state.setup,
            computerLimit = computerLimit,
            now = now,
            dates = dates,
            onDismiss = {
                model.dismissComputerSetup()
                returnFocus.returningFrom(SetupEntryKey, input.inputMode)
            },
            onSelect = {
                model.dismissComputerSetup()
                onSelectDevice(it)
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CloudComputersCard(
    usage: CloudComputersUsage?,
    failed: Boolean,
    showSkeleton: Boolean,
    currentUserId: String?,
    isWorkspaceAdmin: Boolean,
    onManageLimit: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val mine = usage?.activeFor(currentUserId) ?: 0
    val others = usage?.othersActiveFor(currentUserId) ?: 0
    val hasFiniteLimit = usage != null && usage.limit > 0
    val available = usage?.available?.takeIf { it >= 0 }
    val showManageLimit = isWorkspaceAdmin && hasFiniteLimit

    Surface(
        modifier =
            Modifier.fillMaxWidth()
                .padding(start = 16.dp, end = 16.dp, top = 8.dp)
                .testTag("cloud-computers-section"),
        shape = RoundedCornerShape(16.dp),
        color = colors.surfaceContainerLow,
    ) {
        Column(
            Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier =
                            Modifier.padding(vertical = 4.dp).semantics(mergeDescendants = true) {
                                heading()
                            },
                    ) {
                        Icon(
                            painterResource(R.drawable.ic_cloud),
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                            tint = colors.onSurfaceVariant,
                        )
                        Text(
                            stringResource(R.string.computers_cloud_title),
                            style = typography.titleMedium,
                            color = colors.onSurface,
                        )
                    }
                    if (showManageLimit) {
                        TextButton(
                            onClick = onManageLimit,
                            modifier =
                                Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                                    .testTag("cloud-manage-limit"),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        ) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(stringResource(R.string.computers_cloud_manage_limit))
                                Icon(
                                    painterResource(UiR.drawable.okou_ic_open_in_new),
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    }
                }
                Text(
                    stringResource(R.string.computers_cloud_description),
                    style = typography.bodyMedium,
                    color = colors.onSurfaceVariant,
                )
            }

            when {
                usage != null -> {
                    CloudConcurrencyKpis(
                        mine = mine,
                        others = others,
                        available = available,
                    )
                    if (hasFiniteLimit) {
                        CloudConcurrencyBar(
                            mine = mine,
                            others = others,
                            available = usage.available.coerceAtLeast(0),
                        )
                    }
                    Text(
                        stringResource(R.string.computers_cloud_isolation_note),
                        style = typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                    if (hasFiniteLimit && usage.available == 0) {
                        Surface(
                            modifier = Modifier.fillMaxWidth().testTag("cloud-busy-callout"),
                            shape = RoundedCornerShape(12.dp),
                            color = colors.surfaceContainerHigh,
                        ) {
                            Row(
                                Modifier.fillMaxWidth().padding(12.dp),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    painterResource(UiR.drawable.okou_ic_schedule),
                                    contentDescription = null,
                                    modifier = Modifier.size(20.dp),
                                    tint = colors.onSurfaceVariant,
                                )
                                Text(
                                    stringResource(R.string.computers_cloud_busy_notice),
                                    style = typography.bodySmall,
                                    color = colors.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
                failed -> {
                    ContentReadFeedback(
                        R.string.computers_cloud_load_failed,
                        Modifier.fillMaxWidth().testTag("cloud-load-failed"),
                    )
                }
                showSkeleton -> {
                    CloudConcurrencySkeleton()
                }
            }
        }
    }
}

private data class CloudConcurrencyMetric(
    val label: String,
    val count: Int,
    val dotColor: Color,
    val dotBorderColor: Color? = null,
)

@Composable
private fun CloudConcurrencyKpis(
    mine: Int,
    others: Int,
    available: Int?,
) {
    val colors = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val fontScale = LocalDensity.current.fontScale
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val stacked = maxWidth < 260.dp || fontScale > 1.3f
        val metrics = buildList {
            add(
                CloudConcurrencyMetric(
                    label = stringResource(R.string.computers_cloud_working_for_you),
                    count = mine,
                    dotColor = colors.primary,
                ),
            )
            add(
                CloudConcurrencyMetric(
                    label = stringResource(R.string.computers_cloud_other_members),
                    count = others,
                    dotColor = colors.secondary,
                ),
            )
            if (available != null) {
                add(
                    CloudConcurrencyMetric(
                        label = stringResource(R.string.computers_cloud_available_now),
                        count = available,
                        dotColor = colors.surfaceVariant,
                        dotBorderColor = colors.outlineVariant,
                    ),
                )
            }
        }
        if (stacked) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for (metric in metrics) {
                    Row(
                        Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            Modifier.weight(1f),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CloudLegendDot(metric.dotColor, metric.dotBorderColor)
                            Text(
                                metric.label,
                                style = typography.bodyMedium,
                                color = colors.onSurfaceVariant,
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Text(
                            metric.count.toString(),
                            style =
                                typography.titleMedium.copy(
                                    fontWeight = FontWeight.Medium,
                                    fontFeatureSettings = "tnum",
                                ),
                            color = colors.onSurface,
                        )
                    }
                }
            }
        } else {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                for (metric in metrics) {
                    Column(
                        Modifier.weight(1f).semantics(mergeDescendants = true) {},
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            metric.count.toString(),
                            style =
                                typography.headlineSmall.copy(
                                    fontWeight = FontWeight.Medium,
                                    fontFeatureSettings = "tnum",
                                ),
                            color = colors.onSurface,
                        )
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CloudLegendDot(metric.dotColor, metric.dotBorderColor)
                            Text(
                                metric.label,
                                style = typography.bodySmall,
                                color = colors.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CloudLegendDot(
    color: Color,
    borderColor: Color?,
) {
    Box(
        Modifier.size(8.dp).background(color, CircleShape).let {
            if (borderColor != null) it.border(1.dp, borderColor, CircleShape) else it
        },
    )
}

internal data class CloudBarSegment(
    val left: Float,
    val width: Float,
)

internal fun layoutCloudConcurrencySegments(
    totalWidth: Float,
    gapPx: Float,
    counts: List<Int>,
    rtl: Boolean,
): List<CloudBarSegment> {
    if (totalWidth <= 0f || counts.isEmpty()) return emptyList()
    val total = counts.sum()
    if (total <= 0) return emptyList()
    val totalGap = gapPx * (counts.size - 1)
    val usableWidth = (totalWidth - totalGap).coerceAtLeast(0f)
    var x = 0f
    return buildList(counts.size) {
        for ((index, count) in counts.withIndex()) {
            val width =
                if (index == counts.lastIndex) (totalWidth - x).coerceAtLeast(0f)
                else usableWidth * (count.toFloat() / total.toFloat())
            val left = if (rtl) (totalWidth - x - width).coerceAtLeast(0f) else x
            add(CloudBarSegment(left = left, width = width))
            x += width + gapPx
        }
    }
}

@Composable
private fun CloudConcurrencyBar(
    mine: Int,
    others: Int,
    available: Int,
) {
    val colors = MaterialTheme.colorScheme
    Canvas(
        modifier =
            Modifier.fillMaxWidth()
                .height(8.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(colors.surfaceVariant)
                .testTag("cloud-concurrency-bar"),
    ) {
        val segments = buildList {
            if (mine > 0) add(mine to colors.primary)
            if (others > 0) add(others to colors.secondary)
            if (available > 0) add(available to colors.surfaceVariant)
        }
        if (segments.isEmpty()) return@Canvas
        val bounds =
            layoutCloudConcurrencySegments(
                totalWidth = size.width,
                gapPx = 2.dp.toPx(),
                counts = segments.map { it.first },
                rtl = layoutDirection == LayoutDirection.Rtl,
            )
        for ((index, bound) in bounds.withIndex()) {
            drawRect(
                color = segments[index].second,
                topLeft = Offset(bound.left, 0f),
                size = Size(bound.width, size.height),
            )
        }
    }
}

@Composable
private fun CloudConcurrencySkeleton() {
    val label = stringResource(R.string.computers_cloud_loading)
    Column(
        Modifier.fillMaxWidth().semantics { contentDescription = label },
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            repeat(3) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    OkouSkeletonBlock(Modifier.width(36.dp).height(22.dp))
                    OkouSkeletonBlock(Modifier.fillMaxWidth().height(12.dp))
                }
            }
        }
        OkouSkeletonBlock(Modifier.fillMaxWidth().height(8.dp), cornerRadius = 4.dp)
    }
}

@Composable
private fun ConnectComputerButton(onClick: () -> Unit, modifier: Modifier) {
    OkouActionButton(
        label = stringResource(R.string.computers_connect),
        onClick = onClick,
        treatment = OkouActionTreatment.Text,
        contentPadding = PaddingValues(horizontal = 0.dp),
        modifier = modifier,
        leadingIcon = {
            Icon(
                painterResource(UiR.drawable.okou_ic_add),
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ComputersSectionHeading(
    title: String,
    trailingLabel: String?,
    topPadding: Dp,
    action: (@Composable () -> Unit)? = null,
) {
    FlowRow(
        Modifier.fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = topPadding, bottom = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = if (action == null) Modifier.fillMaxWidth() else Modifier,
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            WorkspaceSearchGroupHeading(
                title,
                Modifier.weight(1f, fill = action == null),
                topPadding = 0.dp,
                bottomPadding = 0.dp,
            )
            if (trailingLabel != null) {
                Text(
                    trailingLabel,
                    style =
                        MaterialTheme.typography.labelMedium.copy(
                            fontFeatureSettings = "tnum",
                            textDirection = TextDirection.Ltr,
                        ),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        action?.invoke()
    }
}

@Composable
internal fun ComputerDirectoryRow(
    device: RemoteDeviceItem,
    presence: RemoteDeviceHostPresence?,
    hasUpdate: Boolean,
    updating: Boolean,
    now: Instant,
    dates: LocalActivityDates,
    selected: Boolean,
    segmented: SegmentedRowPosition,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val dotColor =
        if (device.sharedWithMe) null
        else
            when (presence?.state) {
                RemoteDeviceHostLiveState.Online -> colors.primary
                RemoteDeviceHostLiveState.Offline -> colors.onSurfaceVariant
                else -> null
            }
    val summary = remoteDeviceSummaryText(device, presence, now, dates)
    val showUpdateBadge = !device.sharedWithMe && (updating || hasUpdate)

    WorkspaceToolDirectoryRow(
        title = device.displayName,
        selected = selected,
        onClick = onClick,
        modifier = modifier,
        segmented = segmented,
        leading = {
            Icon(
                painterResource(
                    if (device.sharedWithMe) UiR.drawable.okou_ic_group
                    else UiR.drawable.okou_ic_computer,
                ),
                contentDescription = null,
                modifier = Modifier.size(20.dp),
            )
        },
        supportingContent =
            if (summary.isNotEmpty() || showUpdateBadge) {
                {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        if (summary.isNotEmpty()) {
                            RemoteDeviceStatusText(
                                text = summary,
                                dotColor = dotColor,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (showUpdateBadge) {
                            Text(
                                stringResource(
                                    if (updating) R.string.computers_updating
                                    else R.string.computers_update_available,
                                ),
                                color = if (updating) colors.onSurfaceVariant else colors.primary,
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            } else null,
    )
}

@Composable
private fun ComputersDirectorySkeleton(topOffset: Dp) {
    val label = stringResource(R.string.computers_loading)
    val type = MaterialTheme.typography
    val count = 3
    Column(
        Modifier.fillMaxWidth().padding(top = topOffset).semantics { contentDescription = label },
    ) {
        repeat(count) { index ->
            WorkspaceToolDirectoryRowSkeleton(
                modifier = Modifier.testTag("computers-directory-skeleton-row"),
                segmented = SegmentedRowPosition(index, count),
                supportingContent = {
                    WorkspaceToolDirectorySkeletonLine(
                        type.bodyMedium.lineHeight,
                        Modifier.width(156.dp),
                    )
                },
            ) {
                WorkspaceToolDirectorySkeletonLine(
                    type.bodyLarge.lineHeight,
                    Modifier.width(108.dp),
                )
            }
        }
    }
}

@Composable
private fun ComputersReadFailure(
    failure: RemoteDeviceReadFailure,
    modifier: Modifier,
    layout: ContentIllustrationLayout,
) {
    if (failure == RemoteDeviceReadFailure.Unavailable) {
        ContentReadFeedback(
            R.string.computers_load_failed_notice,
            modifier.padding(top = 24.dp),
        )
    } else {
        ContentReadFailure(
            R.string.computers_load_failed,
            modifier,
            failureLayout = layout,
        )
    }
}

@Composable
private fun ComputersDirectoryEmpty(
    title: Int,
    viewportHeight: Dp,
    layout: ContentIllustrationLayout,
    action: Int? = null,
    actionModifier: Modifier = Modifier,
    onAction: () -> Unit = {},
) {
    val recovery: (@Composable () -> Unit)? =
        if (action == null) null
        else {
            {
                OkouActionButton(
                    label = stringResource(action),
                    modifier = actionModifier,
                    onClick = onAction,
                    treatment = OkouActionTreatment.Text,
                )
            }
        }
    ContentEmpty(
        message = title,
        viewportHeight = viewportHeight,
        modifier = Modifier.padding(horizontal = 16.dp),
        illustrationLayout = layout,
        action = recovery,
    )
}

@Composable
internal fun RemoteDeviceStatusText(
    text: String,
    dotColor: Color?,
    modifier: Modifier = Modifier,
    style: TextStyle = LocalTextStyle.current,
    color: Color = Color.Unspecified,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = TextOverflow.Clip,
) {
    if (dotColor == null) {
        Text(
            text = text,
            modifier = modifier,
            style = style,
            color = color,
            maxLines = maxLines,
            overflow = overflow,
        )
        return
    }
    val density = LocalDensity.current
    val dotId = "status-dot"
    val annotated =
        remember(text) {
            buildAnnotatedString {
                appendInlineContent(dotId, "\u2060")
                append(text)
            }
        }
    val inlineContent =
        remember(dotColor, density) {
            val dotWidth = with(density) { 12.dp.toSp() }
            val dotHeight = with(density) { 7.dp.toSp() }
            mapOf(
                dotId to
                    InlineTextContent(
                        Placeholder(
                            width = dotWidth,
                            height = dotHeight,
                            placeholderVerticalAlign = PlaceholderVerticalAlign.TextCenter,
                        ),
                    ) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.CenterStart) {
                            Box(Modifier.size(7.dp).background(dotColor, CircleShape))
                        }
                    },
            )
        }
    Text(
        text = annotated,
        inlineContent = inlineContent,
        modifier = modifier,
        style = style,
        color = color,
        maxLines = maxLines,
        overflow = overflow,
    )
}
