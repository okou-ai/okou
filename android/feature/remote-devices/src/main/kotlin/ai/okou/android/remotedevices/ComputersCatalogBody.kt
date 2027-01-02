package ai.okou.android.remotedevices

import ai.okou.android.ContentEmpty
import ai.okou.android.ContentEmptyIcon
import ai.okou.android.ContentIllustrationLayout
import ai.okou.android.ContentReadFailure
import ai.okou.android.ContentReadFeedback
import ai.okou.android.DirectoryReturnFocus
import ai.okou.android.DirectoryReturnFocus.RowPosition
import ai.okou.android.FeedbackReceipt
import ai.okou.android.LocalActivityDates
import ai.okou.android.LocalListPaneFocusObserver
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionSurface
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouSegmentedItem
import ai.okou.android.OkouSkeletonBlock
import ai.okou.android.OkouStatusBadge
import ai.okou.android.PaneFeedbackError
import ai.okou.android.PaneFeedbackFailure
import ai.okou.android.PaneReadAnnouncements
import ai.okou.android.PaneReadFeedbackHost
import ai.okou.android.PaneReadNotice
import ai.okou.android.SegmentedRowPosition
import ai.okou.android.WorkspaceSearchGroupHeading
import ai.okou.android.WorkspaceToolDirectorySkeletonLine
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.listsandrows.OkouInsetGroup
import ai.okou.android.designsystem.components.listsandrows.OkouListItem
import ai.okou.android.designsystem.components.listsandrows.OkouRowChevron
import ai.okou.android.designsystem.components.listsandrows.OkouSurfaceCard
import ai.okou.android.designsystem.components.listsandrows.okouRowClickable
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.directoryReturnRowFocus
import ai.okou.android.feature.remotedevices.R
import ai.okou.android.pageBottomInset
import ai.okou.android.rememberContentPresentationSkeleton
import ai.okou.android.rememberDestinationResumed
import ai.okou.android.rememberExpiryClock
import ai.okou.android.rememberLocalActivityDates
import ai.okou.android.rememberPageBottomInset
import ai.okou.android.restoreDirectoryFocus
import ai.okou.android.restoreFocusIfKeyboard
import ai.okou.android.retainSearchResultsWhileComposing
import ai.okou.android.state.ComputersDirectoryScope
import ai.okou.android.workspaceHubListBottomPadding
import ai.okou.android.workspaceSearchEmptyBottomPadding
import android.icu.text.Collator
import android.icu.text.RuleBasedCollator
import android.os.Build
import androidx.annotation.DrawableRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import androidx.compose.ui.draw.alpha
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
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
import kotlin.time.Instant

const val CloudComputersItemKey = "cloud-computers"
private const val PreparingKey = "computers-preparing"
private const val ThisPhoneSectionKey = "section-this-phone"
private const val SetupEntryKey = "section-mine"

fun activeCloudChatRowKey(id: String): String = "cloud-active-chat-$id"

fun computerRowKey(id: String): String = "computer:$id"

data class ActiveCloudChat(val id: String, val title: String)

data class ComputersCatalogSections(
    val mine: List<ComputerCatalogItem>,
    val shared: List<RemoteDeviceItem>,
) {
    val isEmpty: Boolean
        get() = mine.isEmpty() && shared.isEmpty()
}

private val computerNames by lazy {
    android.os.Trace.beginSection("pc:icu")
    (Collator.getInstance() as RuleBasedCollator).apply {
        numericCollation = true
        freeze()
        android.os.Trace.endSection()
    }
}

var captureBaseline = false

fun computersCatalogSections(
    state: RemoteDeviceDirectoryUiState,
    scope: ComputersDirectoryScope,
    query: String,
): ComputersCatalogSections? {
    if (state.directoryFailure == RemoteDeviceReadFailure.Unavailable) return null
    android.os.Trace.beginSection("pc:scan")
    val devices = state.devices
    val order =
        compareByDescending<ComputerCatalogItem> { state.recentAccess[it.id] }
            .thenByDescending { (it as? RemoteDeviceItem)?.lastAccessedAt }
            .thenComparator { a, b -> computerNames.compare(a.displayName, b.displayName) }
            .thenBy { it.id }
    val mine =
        if (scope == ComputersDirectoryScope.SharedWithMe) emptyList()
        else
            (devices ?: state.savedComputers).filter { !it.sharedWithMe && it.matchesSearch(query) }
    // Personal titles alone cannot confirm an empty search or a shared directory.
    if (devices == null && mine.isEmpty()) {
        android.os.Trace.endSection()
        return null
    }
    val shared =
        if (scope == ComputersDirectoryScope.Mine) emptyList()
        else devices.orEmpty().filter { it.sharedWithMe && it.matchesSearch(query) }
    android.os.Trace.endSection()
    android.os.Trace.beginSection("pc:sort")
    return ComputersCatalogSections(
        mine = mine.sortedWith(order),
        shared = shared.sortedWith(order),
    ).also { android.os.Trace.endSection() }
}

private val computerOrder =
    compareByDescending<ComputerCatalogItem> { (it as? RemoteDeviceItem)?.lastAccessedAt }
        .thenComparator { a, b -> computerNames.compare(a.displayName, b.displayName) }
        .thenBy { it.id }

private inline fun <T> measuredCatalog(part: String, block: () -> T): T {
    android.os.Trace.beginSection("pc:$part")
    return try { block() } finally { android.os.Trace.endSection() }
}

private class ComputerRows<T : ComputerCatalogItem>(private val rows: List<T>) {
    private val ordered = lazy { measuredCatalog("sort") { rows.sortedWith(computerOrder) } }

    fun matches(query: String, recentAccess: Map<String, Int>): List<T> {
        // A first search can match just one connection. Only order the whole section when used.
        val matches =
            when {
                query.isEmpty() -> ordered.value
                ordered.isInitialized() -> measuredCatalog("scan") { ordered.value.filter { it.matchesSearch(query) } }
                else -> {
                    val hits = measuredCatalog("scan") { rows.filter { it.matchesSearch(query) } }
                    if (hits.size == rows.size) ordered.value else measuredCatalog("sort") { hits.sortedWith(computerOrder) }
                }
            }
        // Stable sort promotes local visits without comparing names again.
        return if (recentAccess.isEmpty()) matches
        else measuredCatalog("sort") { matches.sortedByDescending { recentAccess[it.id] } }
    }
}

internal class ComputersCatalog(state: RemoteDeviceDirectoryUiState) {
    private val live = state.devices != null
    private val mine =
        ComputerRows(state.devices?.filterNot { it.sharedWithMe } ?: state.savedComputers)
    private val shared = ComputerRows(state.devices.orEmpty().filter { it.sharedWithMe })

    fun sections(
        scope: ComputersDirectoryScope,
        query: String,
        recentAccess: Map<String, Int>,
    ): ComputersCatalogSections? {
        val keyword = query.trim()
        val personal =
            if (scope == ComputersDirectoryScope.SharedWithMe) emptyList()
            else mine.matches(keyword, recentAccess)
        // Personal titles alone cannot confirm an empty search or a shared directory.
        if (!live && personal.isEmpty()) return null
        return ComputersCatalogSections(
            mine = personal,
            shared =
                if (scope == ComputersDirectoryScope.Mine) emptyList()
                else shared.matches(keyword, recentAccess),
        )
    }
}

fun RemoteDeviceDirectoryUiState.containsComputer(
    id: String,
    scope: ComputersDirectoryScope,
    query: String,
): Boolean {
    if (directoryFailure == RemoteDeviceReadFailure.Unavailable) return false
    val row = (devices ?: savedComputers).firstOrNull { it.id == id } ?: return false
    return when (scope) {
        ComputersDirectoryScope.All -> true
        ComputersDirectoryScope.Mine -> !row.sharedWithMe
        ComputersDirectoryScope.SharedWithMe -> row.sharedWithMe
    } && row.matchesSearch(query)
}

@Composable
fun rememberComputersCatalogSections(
    state: RemoteDeviceDirectoryUiState,
    scope: ComputersDirectoryScope,
    query: String,
): ComputersCatalogSections? {
    if (state.directoryFailure == RemoteDeviceReadFailure.Unavailable) return null
    val catalog = remember(state.devices, state.savedComputers.takeIf { state.devices == null }) {
        measuredCatalog("scan") { ComputersCatalog(state) }
    }
    return remember(catalog, scope, query, state.recentAccess) {
        catalog.sections(scope, query, state.recentAccess)
    }
}

internal data class ComputersCatalogPlan(
    val preparingPhone: Boolean,
    val showPhone: Boolean,
    val matchedPhone: ComputerCatalogItem?,
    val remoteSections: ComputersCatalogSections?,
)

internal fun planComputersCatalog(
    directory: RemoteDeviceDirectoryUiState,
    sections: ComputersCatalogSections?,
    link: PhoneLink?,
    showConnect: Boolean,
): ComputersCatalogPlan {
    val phoneEligible = link != null && showConnect
    val preparingPhone = phoneEligible && link == PhoneLink.Loading
    val showPhone = phoneEligible && link != PhoneLink.Loading
    val matchedPhone = sections?.mine?.firstOrNull { it.routeId(link) == ThisPhoneId }
    val remoteSections =
        if (showPhone && sections != null && matchedPhone != null) {
            sections.copy(mine = sections.mine.filterNot { it.id == matchedPhone.id }).takeUnless {
                directory.devices == null && it.isEmpty
            }
        } else {
            sections
        }
    return ComputersCatalogPlan(
        preparingPhone = preparingPhone,
        showPhone = showPhone,
        matchedPhone = matchedPhone,
        remoteSections = remoteSections,
    )
}

internal fun defaultPhoneDisplayName(fallback: String, model: String? = Build.MODEL): String =
    model?.trim()?.takeIf { it.isNotEmpty() }?.take(RemoteDeviceNameMaxLength) ?: fallback

internal fun computersReturnRowPosition(
    sections: ComputersCatalogSections?,
    showCloudCard: Boolean,
    key: String,
    activeChats: List<ActiveCloudChat> = emptyList(),
    showConnect: Boolean = false,
    showPhone: Boolean = false,
    link: PhoneLink? = null,
): RowPosition? {
    if (showPhone && key == computerRowKey(ThisPhoneId)) return RowPosition(key, 1)
    var offset = if (showPhone) 2 else 0
    if (sections != null) {
        if (showConnect && key == SetupEntryKey) return RowPosition(key, offset)
        if (sections.mine.isNotEmpty() || showConnect) {
            offset++ // section-mine heading, or the empty state that takes its place
            val mineIndex = sections.mine.indexOfFirst { computerRowKey(it.routeId(link)) == key }
            if (mineIndex >= 0) return RowPosition(key, offset + mineIndex)
            offset += sections.mine.size
        } else if (sections.shared.isEmpty()) {
            offset++ // computers-empty
        }
        if (sections.shared.isNotEmpty()) {
            offset++ // section-shared heading
            val sharedIndex = sections.shared.indexOfFirst { computerRowKey(it.id) == key }
            if (sharedIndex >= 0) return RowPosition(key, offset + sharedIndex)
            offset += sections.shared.size
        }
    } else {
        offset++ // the skeleton, the failure or the recovery that takes the computers' place
    }
    if (showCloudCard) {
        offset += 2 // CloudComputersItemKey + section-active-chats heading
        val chatIndex = activeChats.indexOfFirst { activeCloudChatRowKey(it.id) == key }
        if (chatIndex >= 0) return RowPosition(key, offset + chatIndex)
    }
    return null
}

@Composable
fun rememberComputersCatalogState(
    state: RemoteDeviceDirectoryUiState,
    scope: ComputersDirectoryScope,
    query: String,
    hasPendingInput: Boolean,
): RemoteDeviceDirectoryUiState {
    if (state.directoryFailure == RemoteDeviceReadFailure.Unavailable) return state
    val displayed = key(scope, query) { retainSearchResultsWhileComposing(state, hasPendingInput) }
    if (displayed === state) return state
    return remember(displayed, state) {
        val visible = (state.devices ?: state.savedComputers).mapTo(mutableSetOf()) { it.id }
        state.copy(
            devices = state.devices?.let { displayed.devices?.filter { row -> row.id in visible } },
            savedComputers = displayed.savedComputers.filter { it.id in visible },
        )
    }
}

@Composable
fun ComputersCatalogBody(
    model: RemoteDeviceDirectoryModel?,
    state: RemoteDeviceDirectoryUiState,
    scope: ComputersDirectoryScope,
    query: String,
    hasPendingInput: Boolean,
    currentUserId: String?,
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
    workspaceReady: Boolean,
    onClearQuery: () -> Unit,
    onScope: (ComputersDirectoryScope) -> Unit,
    onSelectDevice: (String) -> Unit,
    onOpenChat: (String) -> Unit,
    onManageLimit: (() -> Boolean)?,
    modifier: Modifier = Modifier,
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
    val directory = rememberComputersCatalogState(state, scope, query, hasPendingInput)
    val sections = if (captureBaseline) {
        remember(
            directory.devices,
            directory.savedComputers,
            directory.directoryFailure,
            directory.recentAccess,
            scope,
            query,
        ) {
            computersCatalogSections(directory, scope, query)
        }
    } else rememberComputersCatalogSections(directory, scope, query)
    val showCloudCard = scope == ComputersDirectoryScope.All && query.isEmpty()
    val input = LocalInputModeManager.current
    val showConnect =
        query.isEmpty() && scope != ComputersDirectoryScope.SharedWithMe && model != null
    val localState = model?.phone?.uiState()
    val link = localState?.link
    val plan =
        planComputersCatalog(
            directory = directory,
            sections = sections,
            link = link,
            showConnect = showConnect,
        )
    val remoteSections = plan.remoteSections
    val connect: () -> Unit = { model?.openComputerSetup() }
    val visibleDevices =
        remember(plan.showPhone, plan.matchedPhone, remoteSections) {
            buildList<RemoteDeviceItem> {
                if (plan.showPhone) (plan.matchedPhone as? RemoteDeviceItem)?.let(::add)
                if (remoteSections != null) {
                    remoteSections.mine.filterIsInstanceTo(this)
                    addAll(remoteSections.shared)
                }
            }
        }
    val expiries = remember(visibleDevices) { visibleDevices.flatMap { it.timedExpiries() } }
    val now = rememberExpiryClock(expiries)
    val dates = rememberLocalActivityDates()
    val showDirectorySkeleton =
        remoteSections == null &&
            (directory.directoryFailure == null || directory.directoryRefreshing) &&
            key(scope, query) {
                rememberContentPresentationSkeleton(
                    directory.directoryStartedAt,
                    preparing = model == null,
                )
            }
    val showCloudSkeleton =
        showCloudCard &&
            directory.cloudUsage == null &&
            !directory.cloudFailed &&
            rememberContentPresentationSkeleton(directory.cloudStartedAt, preparing = model == null)
    val notices =
        listOfNotNull(
            directory.directoryFailureRound
                ?.takeIf {
                    remoteSections != null &&
                        directory.directoryFailure != RemoteDeviceReadFailure.Unavailable
                }
                ?.let { PaneReadNotice(it, R.string.computers_refresh_failed) },
            directory.cloudFailureRound
                ?.takeIf { showCloudCard && directory.cloudUsage != null }
                ?.let { PaneReadNotice(it, R.string.computers_cloud_refresh_failed) },
        )
    val cloudMine = directory.cloudUsage?.activeFor(currentUserId) ?: 0
    val showEmptyActiveChats = showCloudCard && activeChats.isEmpty() && cloudMine == 0
    val latestActiveChats by rememberUpdatedState(activeChats)
    val restoreFocus = remember { FocusRequester() }
    val returnRequest = returnFocus.pending
    val restoreRow = returnRequest?.rowKey
    val returnRow =
        if (plan.preparingPhone) {
            null
        } else {
            restoreRow?.let { key ->
                computersReturnRowPosition(
                    sections = remoteSections,
                    showCloudCard = showCloudCard,
                    key = key,
                    activeChats = activeChats,
                    showConnect = showConnect,
                    showPhone = plan.showPhone,
                    link = link,
                )
            }
        }
    val hasFocusableRows =
        plan.showPhone ||
            (remoteSections != null && !remoteSections.isEmpty) ||
            (showCloudCard && activeChats.isNotEmpty())
    val canChooseAlternative = returnRequest != null && returnRow == null && hasFocusableRows
    val returnReady =
        !plan.preparingPhone &&
            (returnRow != null || remoteSections != null || directory.directoryFailure != null)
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
                !plan.showPhone &&
                !plan.preparingPhone &&
                remoteSections == null &&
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
                        .pageBottomInset()
                        .padding(horizontal = 16.dp)
                        .testTag("computers-directory"),
                layout = ContentIllustrationLayout.Viewport,
            )
            return@directoryContent
        }
        val bottomInset = rememberPageBottomInset()
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().then(bottomInset.modifier)) {
            val bottomPadding =
                if (!showCloudCard && !plan.showPhone && remoteSections?.isEmpty == true)
                    workspaceSearchEmptyBottomPadding
                else workspaceHubListBottomPadding
            val bodyHeight = (maxHeight - bottomPadding - bottomInset.height).coerceAtLeast(0.dp)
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
            fun rowModifier(device: ComputerCatalogItem): Modifier =
                focusableRowModifier(computerRowKey(device.routeId(link))) {
                    rowStillPresent(device.id)
                }
            LazyColumn(
                modifier = Modifier.fillMaxSize().testTag("computers-directory"),
                state = position,
                contentPadding = bottomInset.contentPadding(bottom = bottomPadding),
            ) {
                if (plan.preparingPhone) {
                    // Hold index 0 under a separate key until local link resolution finishes so
                    // LazyColumn does not anchor onto computers-skeleton and push This phone above
                    // the viewport.
                    item(key = PreparingKey) {
                        ComputersDirectorySkeleton(
                            topOffset = OkouSpace.sm,
                            visible = showDirectorySkeleton,
                        )
                    }
                } else {
                    if (plan.showPhone && localState != null) {
                        item(key = ThisPhoneSectionKey) {
                            WorkspaceSearchGroupHeading(
                                stringResource(R.string.phone_title),
                                Modifier.padding(horizontal = 16.dp),
                                topPadding = OkouSpace.sm,
                            )
                        }
                        val key = computerRowKey(ThisPhoneId)
                        item(key = key) {
                            val entry =
                                plan.matchedPhone
                                    ?: phoneEntry(
                                        defaultPhoneDisplayName(
                                            stringResource(R.string.phone_title),
                                        ),
                                    )
                            ComputerCard(
                                device = entry,
                                state = directory,
                                onOpenSession = null,
                                now = now,
                                dates = dates,
                                selected = selectedId == ThisPhoneId,
                                rowModifier = focusableRowModifier(key) { true },
                                onOpen = { onSelectDevice(ThisPhoneId) },
                                modifier =
                                    Modifier.padding(
                                        start = OkouSpace.lg,
                                        end = OkouSpace.lg,
                                        bottom = OkouSpace.ten,
                                    ),
                                localState = localState,
                                showLocalSuffix = false,
                            )
                        }
                    }
                    when {
                        remoteSections == null &&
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
                        remoteSections == null -> {
                            // Its room is held before it shows: were the cloud card first in the
                            // list, the list would stay on it as the computers arrive above.
                            item(key = "computers-skeleton") {
                                ComputersDirectorySkeleton(
                                    topOffset = OkouSpace.sm,
                                    visible = showDirectorySkeleton,
                                )
                            }
                        }
                        remoteSections.isEmpty -> {
                            item(key = if (showConnect) SetupEntryKey else "computers-empty") {
                                val emptyLayout =
                                    if (showCloudCard || plan.showPhone)
                                        ContentIllustrationLayout.Section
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
                                            icon = UiR.drawable.okou_ic_computer,
                                            viewportHeight = bodyHeight,
                                            layout = emptyLayout,
                                            action = R.string.computers_show_all,
                                            onAction = {
                                                onScope(ComputersDirectoryScope.All)
                                                filterFocus.restoreFocusIfKeyboard(input)
                                            },
                                        )
                                    else ->
                                        ComputersDirectoryEmpty(
                                            title = R.string.computers_empty_mine,
                                            detail = R.string.computers_empty_detail,
                                            icon = UiR.drawable.okou_ic_computer,
                                            picture = { ComputerSetupPicture(linux = false) },
                                            viewportHeight = bodyHeight,
                                            layout = emptyLayout,
                                            action =
                                                R.string.computers_setup_title.takeIf {
                                                    showConnect
                                                },
                                            actionEnabled = workspaceReady,
                                            primaryAction = true,
                                            modifier = focusableRowModifier(SetupEntryKey) { true },
                                            onAction = connect,
                                        )
                                }
                            }
                        }
                        else -> {
                            if (remoteSections.mine.isNotEmpty() || showConnect) {
                                item(key = SetupEntryKey) {
                                    ComputersSectionHeading(
                                        title = stringResource(R.string.computers_scope_mine),
                                        trailingLabel = null,
                                        topPadding =
                                            if (plan.showPhone) OkouSpace.md else OkouSpace.sm,
                                        action =
                                            if (showConnect) {
                                                {
                                                    ConnectComputerButton(
                                                        enabled = workspaceReady,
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
                                items(
                                    remoteSections.mine,
                                    key = { computerRowKey(it.routeId(link)) },
                                ) { device ->
                                    val route = device.routeId(link)
                                    ComputerCard(
                                        device = device,
                                        state = directory,
                                        onOpenSession =
                                            model?.let { owner ->
                                                { mode ->
                                                    owner.openSession(
                                                        device.id,
                                                        mode,
                                                        ComputerSessionOrigin.Catalog,
                                                    )
                                                }
                                            },
                                        sessionsEnabled = workspaceReady,
                                        now = now,
                                        dates = dates,
                                        selected = selectedId == route,
                                        localState = localState?.takeIf { route == ThisPhoneId },
                                        rowModifier = rowModifier(device),
                                        onOpen = { onSelectDevice(route) },
                                        modifier =
                                            Modifier.padding(
                                                start = OkouSpace.lg,
                                                end = OkouSpace.lg,
                                                bottom = OkouSpace.ten,
                                            ),
                                    )
                                }
                            }
                            if (remoteSections.shared.isNotEmpty()) {
                                item(key = "section-shared") {
                                    WorkspaceSearchGroupHeading(
                                        stringResource(R.string.computers_scope_shared),
                                        Modifier.padding(horizontal = 16.dp),
                                        topPadding = OkouSpace.sm,
                                    )
                                }
                                items(remoteSections.shared, key = { computerRowKey(it.id) }) {
                                    device ->
                                    ComputerCard(
                                        device = device,
                                        state = directory,
                                        onOpenSession =
                                            model?.let { owner ->
                                                { mode ->
                                                    owner.openSession(
                                                        device.id,
                                                        mode,
                                                        ComputerSessionOrigin.Catalog,
                                                    )
                                                }
                                            },
                                        sessionsEnabled = workspaceReady,
                                        now = now,
                                        dates = dates,
                                        selected = selectedId == device.id,
                                        rowModifier = rowModifier(device),
                                        onOpen = { onSelectDevice(device.id) },
                                        modifier =
                                            Modifier.padding(
                                                start = OkouSpace.lg,
                                                end = OkouSpace.lg,
                                                bottom = OkouSpace.ten,
                                            ),
                                    )
                                }
                            }
                        }
                    }
                }
                if (showCloudCard) {
                    item(key = CloudComputersItemKey) {
                        CloudComputersCard(
                            usage = directory.cloudUsage,
                            failed = directory.cloudFailed,
                            showSkeleton = showCloudSkeleton,
                            currentUserId = currentUserId,
                            isWorkspaceAdmin = isWorkspaceAdmin,
                            onManageLimit =
                                onManageLimit?.let { manage ->
                                    {
                                        if (!manage()) {
                                            browserUnavailable =
                                                FeedbackReceipt(UiR.string.browser_unavailable)
                                        }
                                    }
                                },
                        )
                    }
                    item(key = "section-active-chats") {
                        ComputersSectionHeading(
                            title = stringResource(R.string.computers_cloud_active_chats),
                            trailingLabel = activeChats.size.toString(),
                            topPadding = OkouSpace.xxl,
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
                                    Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
                                        runningIndicator(index)
                                    }
                                },
                                trailingContent = { OkouRowChevron() },
                            ) {
                                Text(chat.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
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
                }
            }
            key(scope, query) {
                PaneReadFeedbackHost(
                    notices = notices,
                    announcements = announcements,
                    modifier =
                        Modifier.align(Alignment.BottomCenter)
                            .pageBottomInset()
                            .padding(bottom = 8.dp),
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
            now = now,
            dates = dates,
            onDismiss = {
                model.dismissComputerSetup()
                returnFocus.returningFrom(SetupEntryKey)
            },
            onSelect = {
                model.dismissComputerSetup()
                onSelectDevice(it.id)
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
    onManageLimit: (() -> Unit)?,
) {
    val colors = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val mine = usage?.activeFor(currentUserId) ?: 0
    val others = usage?.othersActiveFor(currentUserId) ?: 0
    val hasFiniteLimit = usage != null && usage.limit > 0
    val available = usage?.available?.takeIf { it >= 0 }
    val showManageLimit = isWorkspaceAdmin && hasFiniteLimit
    OkouSurfaceCard(
        modifier =
            Modifier.padding(start = OkouSpace.lg, end = OkouSpace.lg, top = OkouSpace.xxl)
                .testTag("cloud-computers-section"),
    ) {
        Column(
            Modifier.fillMaxWidth().padding(OkouSpace.lg),
            verticalArrangement = Arrangement.spacedBy(OkouSpace.md),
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
                            painterResource(R.drawable.okou_ic_cloud),
                            contentDescription = null,
                            modifier = Modifier.size(OkouIconSize.standard),
                            tint = colors.onSurfaceVariant,
                        )
                        Text(
                            stringResource(R.string.computers_cloud_title),
                            style = typography.titleMedium,
                            color = colors.onSurface,
                        )
                    }
                    if (showManageLimit && onManageLimit != null) {
                        OkouActionSurface(
                            treatment = OkouActionTreatment.Text,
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
                                    modifier = Modifier.size(OkouIconSize.inline),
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
                    CloudConcurrencyKpis(mine = mine, others = others, available = available)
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
                        // A status line in the flow (iOS OkouBanner .status): a tonal card at
                        // chat radius, a 16 dp muted glyph and one footnote sentence; no tint.
                        Surface(
                            modifier = Modifier.fillMaxWidth().testTag("cloud-busy-callout"),
                            shape = MaterialTheme.shapes.medium,
                            color = LocalOkouColors.current.tonalFill,
                        ) {
                            Row(
                                Modifier.fillMaxWidth().padding(OkouSpace.md),
                                horizontalArrangement = Arrangement.spacedBy(OkouSpace.ten),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    painterResource(UiR.drawable.okou_ic_schedule),
                                    contentDescription = null,
                                    modifier = Modifier.size(OkouIconSize.inline),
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
private fun CloudConcurrencyKpis(mine: Int, others: Int, available: Int?) {
    val colors = MaterialTheme.colorScheme
    val okou = LocalOkouColors.current
    val typography = MaterialTheme.typography
    val fontScale = LocalDensity.current.fontScale
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val stacked = maxWidth < 260.dp || fontScale > 1.3f
        val metrics = buildList {
            add(
                CloudConcurrencyMetric(
                    label = stringResource(R.string.computers_cloud_working_for_you),
                    count = mine,
                    dotColor = okou.running,
                ),
            )
            add(
                CloudConcurrencyMetric(
                    label = stringResource(R.string.computers_cloud_other_members),
                    count = others,
                    dotColor = okou.quietMark,
                ),
            )
            if (available != null) {
                add(
                    CloudConcurrencyMetric(
                        label = stringResource(R.string.computers_cloud_available_now),
                        count = available,
                        dotColor = okou.fillSelected,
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
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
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
private fun CloudLegendDot(color: Color, borderColor: Color?) {
    Box(
        Modifier.size(OkouSpace.sm).background(color, CircleShape).let {
            if (borderColor != null) it.border(OkouSpace.hairline, borderColor, CircleShape) else it
        },
    )
}

internal data class CloudBarSegment(val left: Float, val width: Float)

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
private fun CloudConcurrencyBar(mine: Int, others: Int, available: Int) {
    // The iOS meter's capsule: working for you in the running sky, other members in the quiet
    // grey, and what is free left as the neutral track.
    val okou = LocalOkouColors.current
    Canvas(
        modifier =
            Modifier.fillMaxWidth()
                .height(OkouControl.meterHeight)
                .clip(CircleShape)
                .background(okou.fillSelected)
                .testTag("cloud-concurrency-bar"),
    ) {
        val segments = buildList {
            if (mine > 0) add(mine to okou.running)
            if (others > 0) add(others to okou.quietMark)
            if (available > 0) add(available to okou.fillSelected)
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
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            repeat(3) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    OkouSkeletonBlock(Modifier.width(36.dp).height(22.dp))
                    OkouSkeletonBlock(Modifier.fillMaxWidth().height(12.dp))
                }
            }
        }
        OkouSkeletonBlock(
            Modifier.fillMaxWidth().height(OkouControl.meterHeight),
            cornerRadius = OkouControl.meterHeight / 2,
        )
    }
}

@Composable
private fun ConnectComputerButton(enabled: Boolean, onClick: () -> Unit, modifier: Modifier) {
    OkouActionButton(
        label = stringResource(R.string.computers_connect),
        enabled = enabled,
        onClick = onClick,
        treatment = OkouActionTreatment.Text,
        contentPadding = PaddingValues(horizontal = 0.dp),
        modifier = modifier,
        leadingIcon = {
            Icon(
                painterResource(UiR.drawable.okou_ic_add),
                contentDescription = null,
                modifier = Modifier.size(OkouIconSize.inline),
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
        FlowRow(
            modifier = if (action == null) Modifier.fillMaxWidth() else Modifier,
            horizontalArrangement =
                if (action == null) Arrangement.SpaceBetween else Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            WorkspaceSearchGroupHeading(
                title,
                topPadding = 0.dp,
                bottomPadding = 0.dp,
            )
            if (trailingLabel != null) {
                Text(
                    trailingLabel,
                    style =
                        MaterialTheme.typography.labelMedium.copy(
                            fontFeatureSettings = "tnum",
                            textDirection = TextDirection.ContentOrLtr,
                        ),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        action?.invoke()
    }
}

/**
 * iOS's computer card: its picture, name and status open its page, the sessions it offers start
 * from here, and what the agent may do on its own stands under them. The card is `cardFill` with no
 * line.
 */
@Composable
private fun ComputerCard(
    device: ComputerCatalogItem,
    state: RemoteDeviceDirectoryUiState,
    onOpenSession: ((ComputerMode) -> Unit)?,
    now: Instant,
    dates: LocalActivityDates,
    selected: Boolean,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
    rowModifier: Modifier = Modifier,
    sessionsEnabled: Boolean = true,
    localState: PhoneUiState? = null,
    showLocalSuffix: Boolean = true,
) {
    val colors = MaterialTheme.colorScheme
    val live = device as? RemoteDeviceItem
    val presence = live?.let(state::presenceFor)
    val status =
        when {
            localState == null -> live?.let { remoteDeviceStatusLine(it, presence, dates) }
            device.id == ThisPhoneId &&
                localState.link.linkedId == null &&
                localState.status == AndroidNodeHostStatus.Idle ->
                stringResource(R.string.phone_entry)
            else -> stringResource(localState.status.phoneLabel())
        }
    val access = live?.let { remoteDeviceActiveAccessText(it, now, dates) }
    val updating = live != null && state.isUpdating(live)
    val interactive = live != null || localState != null
    OkouInsetGroup(
        modifier,
        color =
            if (selected) LocalOkouColors.current.tokens.gray300
            else LocalOkouColors.current.cardFill,
        shape = MaterialTheme.shapes.large,
    ) {
        Column(
            Modifier.padding(OkouSpace.md).then(LocalListPaneFocusObserver.current),
            verticalArrangement = Arrangement.spacedBy(OkouSpace.md),
        ) {
            Row(
                rowModifier
                    .fillMaxWidth()
                    .clip(MaterialTheme.shapes.small)
                    .then(
                        if (interactive) Modifier.clickable(role = Role.Button, onClick = onOpen)
                        else Modifier,
                    )
                    .semantics(mergeDescendants = true) { if (selected) this.selected = true }
                    .heightIn(min = OkouControl.minimumTarget),
                horizontalArrangement = Arrangement.spacedBy(OkouSpace.md),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ComputerPicture(device, ComputerRowPictureWidth)
                Column(
                    Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(OkouSpace.xs),
                ) {
                    Text(
                        if (localState != null && showLocalSuffix && device.id != ThisPhoneId)
                            stringResource(R.string.phone_local_name, device.displayName)
                        else device.displayName,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    // Keep one line in the same font while the directory checks the host.
                    RemoteDeviceStatusText(
                        text = status.orEmpty(),
                        dotColor =
                            when {
                                status == null -> null
                                localState == null ->
                                    live?.let { remoteDeviceStatusDotColor(it, presence) }
                                device.id == ThisPhoneId && localState.link.linkedId == null -> null
                                else -> localState.dotColor()
                            },
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                    if (live != null && (updating || state.hasAvailableUpdate(live))) {
                        Text(
                            stringResource(
                                if (updating) R.string.computers_updating
                                else R.string.computers_update_available,
                            ), // Status, not a commit: ink for news, muted while it runs.
                            color = if (updating) colors.onSurfaceVariant else colors.onSurface,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                if (interactive) OkouRowChevron() else Spacer(Modifier.width(OkouIconSize.inline))
            }
            if (live != null && onOpenSession != null) {
                ComputerSessionActions(live, state, onOpenSession, enabled = sessionsEnabled)
            }
            if (access != null) {
                Row(
                    Modifier.fillMaxWidth()
                        .clip(MaterialTheme.shapes.small)
                        .clickable(onClick = onOpen),
                    horizontalArrangement = Arrangement.spacedBy(OkouSpace.six),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        painterResource(UiR.drawable.okou_ic_shield_check),
                        contentDescription = null,
                        modifier = Modifier.size(OkouIconSize.inline),
                        tint = colors.onSurfaceVariant,
                    )
                    Text(
                        access,
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/** A computer as one row of a sheet's grouped card. */
@Composable
internal fun ComputerDirectoryRow(
    device: RemoteDeviceItem,
    presence: RemoteDeviceHostPresence?,
    hasUpdate: Boolean,
    updating: Boolean,
    now: Instant,
    dates: LocalActivityDates,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val dotColor = remoteDeviceStatusDotColor(device, presence)
    val summary = remoteDeviceSummaryText(device, presence, now, dates)
    val showUpdateBadge = !device.sharedWithMe && (updating || hasUpdate)
    // iOS `ComputerLabel`: the computer's own picture leads the row, without a tile.
    OkouListItem(
        modifier = modifier.fillMaxWidth().okouRowClickable(enabled = true, onClick = onClick),
        leadingContent = { ComputerPicture(device, ComputerRowPictureWidth) },
        trailingContent = { OkouRowChevron() },
        supportingContent =
            if (summary.isNotEmpty() || showUpdateBadge) {
                {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        if (summary.isNotEmpty()) {
                            OkouStatusBadge(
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
                                ), // Status, not a commit: ink for news, muted while it runs.
                                color = if (updating) colors.onSurfaceVariant else colors.onSurface,
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            } else null,
    ) {
        Text(device.displayName)
    }
}

@Composable
private fun ComputersDirectorySkeleton(topOffset: Dp, visible: Boolean) {
    val label = stringResource(R.string.computers_loading)
    val type = MaterialTheme.typography
    Column(
        Modifier.fillMaxWidth()
            .padding(start = OkouSpace.lg, end = OkouSpace.lg, top = topOffset)
            .then(
                if (visible) Modifier.semantics { contentDescription = label }
                else Modifier.alpha(0f).clearAndSetSemantics {},
            ),
        verticalArrangement = Arrangement.spacedBy(OkouSpace.ten),
    ) {
        repeat(3) {
            OkouInsetGroup(
                Modifier.testTag("computers-directory-skeleton-row"),
                color = LocalOkouColors.current.cardFill,
                shape = MaterialTheme.shapes.large,
            ) {
                Column(
                    Modifier.padding(OkouSpace.md),
                    verticalArrangement = Arrangement.spacedBy(OkouSpace.md),
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(OkouSpace.md),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OkouSkeletonBlock(
                            Modifier.width(ComputerRowPictureWidth)
                                .aspectRatio(COMPUTER_PICTURE_RATIO),
                        )
                        Column(verticalArrangement = Arrangement.spacedBy(OkouSpace.xs)) {
                            WorkspaceToolDirectorySkeletonLine(
                                type.titleMedium.lineHeight,
                                Modifier.width(108.dp),
                            )
                            WorkspaceToolDirectorySkeletonLine(
                                type.bodySmall.lineHeight,
                                Modifier.width(156.dp),
                            )
                        }
                    }
                    OkouSkeletonBlock(
                        Modifier.fillMaxWidth().height(OkouControl.minimumTarget),
                        cornerRadius = OkouRadius.control,
                    )
                }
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
        ContentReadFeedback(R.string.computers_load_failed_notice, modifier.padding(top = 24.dp))
    } else {
        ContentReadFailure(R.string.computers_load_failed, modifier, failureLayout = layout)
    }
}

@Composable
private fun ComputersDirectoryEmpty(
    title: Int,
    viewportHeight: Dp,
    layout: ContentIllustrationLayout,
    modifier: Modifier = Modifier,
    detail: Int? = null,
    @DrawableRes icon: Int = ContentEmptyIcon,
    picture: (@Composable () -> Unit)? = null,
    action: Int? = null,
    actionEnabled: Boolean = true,
    primaryAction: Boolean = false,
    onAction: () -> Unit = {},
) {
    // As iOS: an empty state's recovery is an outline action; connecting the first computer is
    // the page's one commit and takes the primary fill.
    val recovery: (@Composable () -> Unit)? =
        if (action == null) null
        else {
            {
                OkouActionButton(
                    label = stringResource(action),
                    enabled = actionEnabled,
                    modifier = modifier,
                    onClick = onAction,
                    treatment =
                        if (primaryAction) OkouActionTreatment.Primary
                        else OkouActionTreatment.Outline,
                )
            }
        }
    ContentEmpty(
        message = title,
        viewportHeight = viewportHeight,
        modifier = Modifier.padding(horizontal = 16.dp),
        illustrationLayout = layout,
        supportingText = detail,
        icon = icon,
        picture = picture,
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
            val dotWidth = with(density) { (OkouSpace.six + OkouSpace.six).toSp() }
            val dotHeight = with(density) { OkouSpace.six.toSp() }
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
                            Box(Modifier.size(OkouSpace.six).background(dotColor, CircleShape))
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

/**
 * iOS `ComputerStatus`: a 6 dp dot, status green when the computer is online and muted in every
 * other state; the text beside it always names the state. Shared computers show no dot.
 */
@Composable
internal fun remoteDeviceStatusDotColor(
    device: RemoteDeviceItem,
    presence: RemoteDeviceHostPresence?,
): Color? =
    when {
        device.sharedWithMe -> null
        presence?.state == RemoteDeviceHostLiveState.Online -> LocalOkouColors.current.success
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
