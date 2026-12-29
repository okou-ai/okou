package ai.okou.android.settings

import ai.okou.android.EqualWidthTabs
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LazySettingsPage
import ai.okou.android.LocalActivityDates
import ai.okou.android.LocalOkouDarkMode
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouCircularProgressIndicator
import ai.okou.android.OkouSkeletonBlock
import ai.okou.android.OkouSkeletonLine
import ai.okou.android.PreserveReturnRowPosition
import ai.okou.android.SettingsDetailRow
import ai.okou.android.SettingsDivider
import ai.okou.android.SettingsGroup
import ai.okou.android.SettingsPageColumn
import ai.okou.android.SettingsSheet
import ai.okou.android.SettingsSheetDescription
import ai.okou.android.WorkspaceFilterRow
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.listsandrows.OkouGroupedItem
import ai.okou.android.designsystem.components.listsandrows.OkouListDefaults
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouAvatarSize
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.settings.R
import ai.okou.android.rememberContentPresentationSkeleton
import ai.okou.android.rememberDestinationActivated
import ai.okou.android.rememberDestinationResumed
import ai.okou.android.rememberLocalActivityDates
import ai.okou.android.restoreFocusIfKeyboard
import ai.okou.android.settingsDetailsStacked
import ai.okou.android.settingsRowClickable
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryScrollableTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRowDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.text.NumberFormat
import kotlin.time.Instant
import kotlinx.coroutines.flow.first

// Temporary device-only counters for the capture commit.
object UsageRowProbe {
    lateinit var list: LazyListState
    val active = mutableSetOf<Any>()
    val measured = mutableSetOf<Any>()
    var measures = 0
}

private val CreditUsageTailThreshold = 240.dp
private val CreditUsageRowMinHeight = 72.dp

// The controls and the summary precede the first data row in either tab.
private const val FirstUsageRow = 2

private val CreditUsageRecordRow.rowKey: String
    get() = threadId?.let { "thread:$it" } ?: "unavailable"

private val TeamMemberUsageItem.rowKey: String
    get() = "member:$userId"

private data class CreditUsageRowDetail(
    val key: String,
    val title: String,
    val subtitle: String?,
    val totalCredits: Double,
    val segments: List<CreditUsageDisplaySegment>,
    val threadId: String? = null,
)

@Composable
fun CreditUsagePage(
    workspaceName: String,
    model: CreditUsageSettings?,
    timezone: String,
    showTeamTab: Boolean,
    orgMembers: List<WorkspaceMemberProfile>,
    progress: @Composable () -> Unit = {},
    onOpenChat: (String) -> Unit,
    startupReadFailed: Boolean = false,
) {
    val modelState = model?.state?.collectAsStateWithLifecycle()
    val state = modelState?.value ?: remember { CreditUsageState() }
    val activated = rememberDestinationActivated(model)
    val active = rememberDestinationResumed()
    if (activated && model != null) {
        DisposableEffect(model) { onDispose { model.hide() } }
        DisposableEffect(model, active) {
            if (active) {
                model.show(timezone = timezone, isAdmin = showTeamTab, foreground = true)
            } else {
                model.setForeground(false)
            }
            onDispose { model.setForeground(false) }
        }
        LaunchedEffect(model, timezone) { model.setTimezone(timezone) }
        LaunchedEffect(model, showTeamTab) { model.setAdmin(showTeamTab) }
    }
    CreditUsageContent(
        workspaceName = workspaceName,
        state = state,
        showTeamTab = showTeamTab,
        orgMembers = orgMembers,
        progress = progress,
        onLoadMore = if (activated && active && model != null) model::loadMore else null,
        waitingForWorkspace = model == null,
        startupReadFailed = startupReadFailed,
        onSelectTab = { model?.selectTab(it) },
        onSelectRange = { model?.selectRange(it) },
        onOpenChat = onOpenChat,
    )
}

@Composable
internal fun CreditUsageContent(
    workspaceName: String,
    state: CreditUsageState,
    showTeamTab: Boolean,
    orgMembers: List<WorkspaceMemberProfile>,
    progress: @Composable () -> Unit = {},
    onLoadMore: (() -> Unit)? = null,
    waitingForWorkspace: Boolean = false,
    startupReadFailed: Boolean = false,
    onSelectTab: (CreditUsageTab) -> Unit,
    onSelectRange: (ModelUsageRange) -> Unit,
    onOpenChat: (String) -> Unit,
) {
    val activeTab = if (showTeamTab) state.selectedTab else CreditUsageTab.Mine
    val activeRange =
        when (activeTab) {
            CreditUsageTab.Mine -> state.myRange
            CreditUsageTab.Team -> state.teamRange
        }
    val list = key(activeTab, activeRange, state.timezone) { rememberLazyListState() }
    SideEffect { UsageRowProbe.list = list }
    var selectedKey by
        remember(activeTab, activeRange, state.timezone) {
            mutableStateOf<String?>(null)
        }
    val personalRows =
        if (activeTab == CreditUsageTab.Mine) state.myData.value?.rows.orEmpty() else emptyList()
    val teamMembers =
        if (activeTab == CreditUsageTab.Team) {
            val snapshot = state.teamData.value
            val hasPeriod =
                state.teamRange != ModelUsageRange.BillingPeriod || snapshot?.period != null
            if (hasPeriod) snapshot?.members.orEmpty() else emptyList()
        } else {
            emptyList()
        }
    val dates = if (personalRows.isNotEmpty()) rememberLocalActivityDates() else null
    val profilesById =
        if (teamMembers.isNotEmpty()) {
            remember(orgMembers) { orgMembers.associateBy { it.userId } }
        } else {
            emptyMap()
        }
    val personalIndex =
        selectedKey?.let { key -> personalRows.indexOfFirst { it.rowKey == key } } ?: -1
    val memberIndex =
        selectedKey?.let { key -> teamMembers.indexOfFirst { it.rowKey == key } } ?: -1
    val selectedPersonalRow = personalRows.getOrNull(personalIndex)
    val selectedTeamMember = teamMembers.getOrNull(memberIndex)
    val hasSelection = selectedPersonalRow != null || selectedTeamMember != null
    if (selectedKey != null && !hasSelection) {
        SideEffect { selectedKey = null }
    }
    var returning by remember(selectedKey) { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    val rowModifier: (String) -> Modifier = { key ->
        if (key == selectedKey) Modifier.focusRequester(focus).then(PreserveReturnRowPosition)
        else Modifier
    }
    val page = state.myData.value
    if (state.selectedTab == CreditUsageTab.Mine && page != null) {
        KeepUsageAnchor(list, personalRows)
        if (
            onLoadMore != null &&
                page.hasMore &&
                !state.mySyncPending &&
                !state.loadingMore &&
                !state.loadMoreFailed
        ) {
            LoadMoreUsage(list, page, onLoadMore)
        }
    }
    val maxCredits =
        remember(personalRows, teamMembers) {
            (personalRows.maxOfOrNull { it.credits }
                    ?: teamMembers.maxOfOrNull { it.creditsCharged }
                    ?: 1.0)
                .coerceAtLeast(1.0)
        }
    val teamTotal = remember(teamMembers) { teamMembers.sumOf { it.creditsCharged } }
    LazySettingsPage(list, progress) {
        item(key = "controls") {
            SettingsPageColumn(Modifier.padding(bottom = 24.dp)) {
                SettingsDetailStatus(
                    stringResource(R.string.settings_credit_usage_scope, workspaceName),
                )
                if (showTeamTab) {
                    CreditUsageTabBar(current = activeTab, onSelect = onSelectTab)
                }
                WorkspaceFilterRow(
                    options = ModelUsageRange.entries,
                    selected = activeRange,
                    role = Role.RadioButton,
                    label = { stringResource(it.labelRes) },
                    modifier = Modifier.fillMaxWidth(),
                    ground = LocalOkouColors.current.groupedBackground,
                    onSelect = onSelectRange,
                )
            }
        }
        when {
            personalRows.isNotEmpty() && page != null -> {
                val footer = state.loadingMore || state.loadMoreFailed
                usageGroup(
                    rows = personalRows,
                    key = { it.rowKey },
                    totalCredits = page.totalCredits,
                    count = page.pagination.total.coerceAtLeast(personalRows.size),
                    countRes = R.plurals.settings_credit_usage_thread_count,
                    footer =
                        if (footer) {
                            { UsagePagingFooter(state.loadingMore) }
                        } else null,
                ) { row ->
                    PersonalUsageRow(row, dates, maxCredits, rowModifier(row.rowKey)) {
                        selectedKey = row.rowKey
                    }
                }
            }
            teamMembers.isNotEmpty() -> {
                usageGroup(
                    rows = teamMembers,
                    key = { it.rowKey },
                    totalCredits = teamTotal,
                    count = teamMembers.size,
                    countRes = R.plurals.settings_credit_usage_member_count,
                ) { member ->
                    TeamUsageRow(
                        member,
                        profilesById[member.userId],
                        maxCredits,
                        rowModifier(member.rowKey),
                    ) {
                        selectedKey = member.rowKey
                    }
                }
            }
            else ->
                item {
                    CreditUsageStatus(
                        state,
                        activeTab,
                        activeRange,
                        waitingForWorkspace,
                        startupReadFailed,
                    )
                }
        }
    }
    if (hasSelection && returning) {
        val input = LocalInputModeManager.current
        val index = FirstUsageRow + maxOf(personalIndex, memberIndex)
        LaunchedWhenInteractive(
            selectedKey,
            index,
            enabled = LocalWindowInfo.current.isWindowFocused,
        ) {
            if (
                list.layoutInfo.visibleItemsInfo.none { it.key == selectedKey && it.index == index }
            ) {
                list.scrollToItem(index)
            }
            focus.restoreFocusIfKeyboard(input)
            selectedKey = null
        }
    } else {
        val detail =
            when {
                selectedPersonalRow != null ->
                    rememberSelectedPersonalCreditUsageDetail(selectedPersonalRow, dates)
                selectedTeamMember != null ->
                    rememberSelectedTeamCreditUsageDetail(
                        selectedTeamMember,
                        profilesById[selectedTeamMember.userId],
                    )
                else -> return
            }
        CreditUsageBreakdownSheet(
            detail = detail,
            onDismiss = { returning = true },
            onOpenChat = {
                selectedKey = null
                onOpenChat(it)
            },
        )
    }
}

@Composable
private fun CreditUsageTabBar(current: CreditUsageTab, onSelect: (CreditUsageTab) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val tabs = CreditUsageTab.entries
    val labels = tabs.map { tab ->
        stringResource(
            when (tab) {
                CreditUsageTab.Mine -> R.string.settings_credit_usage_tab_mine
                CreditUsageTab.Team -> R.string.settings_credit_usage_tab_team
            },
        )
    }
    EqualWidthTabs(labels, onSelect = { onSelect(tabs[it]) }) { tabWidth, tabScroll, tabModifier ->
        // Material tabs keep their mechanics; the look follows iOS: no band of its own on the
        // grouped ground, and the selection in ink, since amber is only for a primary commit.
        PrimaryScrollableTabRow(
            selectedTabIndex = current.ordinal,
            scrollState = tabScroll,
            containerColor = Color.Transparent,
            contentColor = colors.onSurface,
            edgePadding = 0.dp,
            minTabWidth = tabWidth,
            indicator = {
                TabRowDefaults.PrimaryIndicator(
                    Modifier.tabIndicatorOffset(current.ordinal, matchContentSize = true),
                    width = Dp.Unspecified,
                    color = colors.onSurface,
                    shape =
                        RoundedCornerShape(topStart = OkouSpace.three, topEnd = OkouSpace.three),
                )
            },
        ) {
            tabs.forEachIndexed { index, tab ->
                Tab(
                    selected = tab == current,
                    onClick = { onSelect(tab) },
                    modifier = tabModifier(index),
                    text = { Text(labels[index]) },
                    selectedContentColor = colors.onSurface,
                    unselectedContentColor = colors.onSurfaceVariant,
                )
            }
        }
    }
}

private fun personalRowTitle(
    row: CreditUsageRecordRow,
    unavailableTitle: String,
    untitledTitle: String,
): String =
    if (row.threadId == null) {
        unavailableTitle
    } else {
        row.title?.trim()?.takeIf(String::isNotEmpty) ?: untitledTitle
    }

private fun formatCreditUsageTimestamp(
    lastActivityAt: String,
    dates: LocalActivityDates,
): String? = Instant.parseOrNull(lastActivityAt)?.let { dates.timestamp(it.toEpochMilliseconds()) }

private fun formatTeamMemberHeader(
    member: TeamMemberUsageItem,
    profile: WorkspaceMemberProfile?,
): Pair<String, String?> {
    val displayName =
        profile?.let(::formatMemberDisplayName) ?: member.email.trim().ifEmpty { member.userId }
    return displayName to formatMemberSecondaryEmail(displayName, member.email)
}

@Composable
private fun rememberSelectedPersonalCreditUsageDetail(
    row: CreditUsageRecordRow,
    dates: LocalActivityDates?,
): CreditUsageRowDetail {
    val unavailableTitle = stringResource(R.string.settings_credit_usage_unavailable_thread)
    val untitledTitle = stringResource(R.string.settings_credit_usage_untitled)
    val segments = remember(row.breakdown) { buildCreditUsageDisplaySegments(row.breakdown) }
    val title =
        remember(row.threadId, row.title, unavailableTitle, untitledTitle) {
            personalRowTitle(
                row,
                unavailableTitle = unavailableTitle,
                untitledTitle = untitledTitle,
            )
        }
    val subtitle =
        remember(row.lastActivityAt, dates) {
            dates?.let { formatCreditUsageTimestamp(row.lastActivityAt, it) }
        }
    return remember(row.threadId, title, subtitle, row.credits, segments) {
        CreditUsageRowDetail(
            key = row.rowKey,
            title = title,
            subtitle = subtitle,
            totalCredits = row.credits,
            segments = segments,
            threadId = row.threadId,
        )
    }
}

@Composable
private fun rememberSelectedTeamCreditUsageDetail(
    member: TeamMemberUsageItem,
    profile: WorkspaceMemberProfile?,
): CreditUsageRowDetail {
    val segments = remember(member.breakdown) { buildCreditUsageDisplaySegments(member.breakdown) }
    val header =
        remember(member.userId, member.email, profile) { formatTeamMemberHeader(member, profile) }
    return remember(member.userId, header, member.creditsCharged, segments) {
        CreditUsageRowDetail(
            key = member.rowKey,
            title = header.first,
            subtitle = header.second,
            totalCredits = member.creditsCharged,
            segments = segments,
        )
    }
}

@Composable
private fun KeepUsageAnchor(list: LazyListState, rows: List<CreditUsageRecordRow>) {
    SideEffect {
        if (list.isScrollInProgress || !list.canScrollBackward) return@SideEffect
        // An insertion can move a thread beyond the lazy list's nearby key map. Use the
        // previous layout before the next measure and retain the first surviving row.
        for (item in list.layoutInfo.visibleItemsInfo) {
            if (item.index < FirstUsageRow) continue
            val oldIndex = item.index - FirstUsageRow
            if (rows.getOrNull(oldIndex)?.rowKey == item.key) break
            val index = rows.indexOfFirst { it.rowKey == item.key }
            if (index >= 0) {
                list.requestScrollToItem(FirstUsageRow + index, -item.offset)
                break
            }
        }
    }
}

@Composable
private fun LoadMoreUsage(
    list: LazyListState,
    page: CreditUsageRecordPage,
    onLoadMore: () -> Unit,
) {
    val threshold = with(LocalDensity.current) { CreditUsageTailThreshold.roundToPx() }
    val minHeight = with(LocalDensity.current) { CreditUsageRowMinHeight.roundToPx() }
    val count = FirstUsageRow + page.rows.size
    LaunchedEffect(list, page.pagination.page, count, threshold, minHeight, onLoadMore) {
        snapshotFlow {
            val layout = list.layoutInfo
            val last = layout.visibleItemsInfo.lastOrNull() ?: return@snapshotFlow false
            // The previous page can still occupy the viewport while the new items are pending.
            if (
                layout.totalItemsCount != count ||
                    last.index < FirstUsageRow ||
                    last.key == "paging"
            )
                return@snapshotFlow false
            val hidden =
                last.offset + last.size + layout.afterContentPadding - layout.viewportEndOffset
            hidden + (count - last.index - 1) * minHeight <= threshold
        }
            .first { it }
        onLoadMore()
    }
}

@Composable
private fun CreditUsageStatus(
    state: CreditUsageState,
    tab: CreditUsageTab,
    range: ModelUsageRange,
    waitingForWorkspace: Boolean,
    startupReadFailed: Boolean,
) {
    val mine = tab == CreditUsageTab.Mine
    val read = if (mine) state.myData else state.teamData
    when {
        read.value == null && (startupReadFailed || read.unavailable) -> SettingsReadError()
        read.value == null ->
            CreditUsageSkeleton(
                visible =
                    rememberContentPresentationSkeleton(
                        read.initialReadStartedAt,
                        preparing = waitingForWorkspace,
                    ),
            )
        !mine && range == ModelUsageRange.BillingPeriod && state.teamData.value?.period == null ->
            CreditUsageEmptyState(
                title = stringResource(R.string.settings_credit_usage_no_billing_period_title),
                body = stringResource(R.string.settings_credit_usage_no_billing_period_body),
            )
        else ->
            CreditUsageEmptyState(
                title =
                    stringResource(
                        if (range == ModelUsageRange.BillingPeriod)
                            R.string.settings_credit_usage_empty_billing_period_title
                        else R.string.settings_credit_usage_empty_range_title,
                    ),
                body =
                    stringResource(
                        if (mine) R.string.settings_credit_usage_empty_mine_body
                        else R.string.settings_credit_usage_empty_team_body,
                    ),
            )
    }
}

private fun <T> LazyListScope.usageGroup(
    rows: List<T>,
    key: (T) -> String,
    totalCredits: Double,
    count: Int,
    @PluralsRes countRes: Int,
    footer: (@Composable () -> Unit)? = null,
    rowContent: @Composable (T) -> Unit,
) {
    val groupSize = 1 + rows.size + if (footer == null) 0 else 1
    item(key = "summary", contentType = "summary") {
        val locale = LocalLocale.current.platformLocale
        val countText =
            pluralStringResource(
                countRes,
                count,
                remember(locale) { NumberFormat.getIntegerInstance(locale) }.format(count),
            )
        OkouGroupedItem(0, groupSize) {
            CreditUsageSummaryHeader(totalCredits, countText)
        }
    }
    itemsIndexed(
        rows,
        key = { _, row -> key(row) },
        contentType = { _, _ -> "usage" },
    ) { index, row ->
        OkouGroupedItem(
            index + 1,
            groupSize,
            dividerInset =
                if (index == rows.lastIndex) OkouListDefaults.DividerInset
                else OkouListDefaults.DividerInsetWithAccount,
        ) {
            rowContent(row)
        }
    }
    if (footer != null) {
        item(key = "paging") { OkouGroupedItem(groupSize - 1, groupSize, content = footer) }
    }
}

@Composable
private fun PersonalUsageRow(
    row: CreditUsageRecordRow,
    dates: LocalActivityDates?,
    maxCredits: Double,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    val title =
        personalRowTitle(
            row,
            unavailableTitle = stringResource(R.string.settings_credit_usage_unavailable_thread),
            untitledTitle = stringResource(R.string.settings_credit_usage_untitled),
        )
    val timestamp =
        remember(row.lastActivityAt, dates) {
            dates?.let { formatCreditUsageTimestamp(row.lastActivityAt, it) }
        }
    CreditUsageRow(
        modifier = modifier,
        title = title,
        subtitle = timestamp,
        unavailable = row.threadId == null,
        credits = row.credits,
        maxCredits = maxCredits,
        segments = remember(row.breakdown) { buildCreditUsageBarSegments(row.breakdown) },
        onClick = onClick,
    )
}

@Composable
private fun TeamUsageRow(
    member: TeamMemberUsageItem,
    profile: WorkspaceMemberProfile?,
    maxCredits: Double,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    val (displayName, secondaryEmail) =
        remember(member.userId, member.email, profile) {
            formatTeamMemberHeader(member, profile)
        }
    CreditUsageRow(
        modifier = modifier,
        title = displayName,
        subtitle = secondaryEmail,
        memberId = member.userId,
        credits = member.creditsCharged,
        maxCredits = maxCredits,
        segments = remember(member.breakdown) { buildCreditUsageBarSegments(member.breakdown) },
        onClick = onClick,
    )
}

@Composable
private fun UsagePagingFooter(loading: Boolean) {
    if (loading) {
        val loadingLabel = stringResource(R.string.settings_credit_usage_loading_more)
        Box(
            Modifier.fillMaxWidth().padding(vertical = 16.dp),
            contentAlignment = Alignment.Center,
        ) {
            OkouCircularProgressIndicator(
                Modifier.size(OkouIconSize.standard).semantics {
                    contentDescription = loadingLabel
                    liveRegion = LiveRegionMode.Polite
                },
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                strokeWidth = 2.dp,
            )
        }
    } else {
        Text(
            stringResource(UiR.string.okou_load_more_failed),
            modifier =
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp).semantics {
                    liveRegion = LiveRegionMode.Polite
                },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun CreditUsageSummaryHeader(totalCredits: Double, countLabel: String) {
    val colors = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val dark = LocalOkouDarkMode.current
    val stacked = settingsDetailsStacked()
    Column(
        Modifier.fillMaxWidth().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(
            Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                stringResource(UiR.string.okou_total_credits),
                modifier = Modifier.fillMaxWidth(),
                style = typography.labelMedium,
                color = colors.onSurfaceVariant,
            )
            CreditBalanceHeadline(balance = totalCredits)
            Text(
                countLabel,
                modifier = Modifier.fillMaxWidth(),
                style = typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                color = colors.onSurfaceVariant,
            )
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            CreditUsageKind.entries.forEach { kind ->
                val item = if (stacked) Modifier.fillMaxWidth() else Modifier
                Row(
                    item.semantics(mergeDescendants = true) {},
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(if (stacked) 8.dp else 6.dp),
                ) {
                    Box(
                        Modifier.size(8.dp)
                            .background(creditUsageKindColor(kind, dark), CircleShape),
                    )
                    Text(
                        stringResource(kind.labelRes),
                        modifier = if (stacked) Modifier.weight(1f) else Modifier,
                        style = typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun CreditUsageRow(
    modifier: Modifier,
    title: String,
    subtitle: String?,
    credits: Double,
    maxCredits: Double,
    segments: List<CreditUsageBarSegment>,
    onClick: () -> Unit,
    memberId: String? = null,
    unavailable: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val stacked = settingsDetailsStacked()
    val creditsText = formatBalance(credits)
    val instance = remember(title) { Any() }
    DisposableEffect(instance) {
        UsageRowProbe.active.add(instance)
        onDispose { UsageRowProbe.active.remove(instance) }
    }
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .layout { measurable, constraints ->
                    UsageRowProbe.measured.add(instance)
                    UsageRowProbe.measures++
                    val placeable = measurable.measure(constraints)
                    layout(placeable.width, placeable.height) { placeable.place(0, 0) }
                }
                .heightIn(min = CreditUsageRowMinHeight)
                .settingsRowClickable(enabled = true, onClick = onClick)
                .semantics(mergeDescendants = true) {}
                .padding(16.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (memberId != null) {
            MemberMonogramAvatar(
                memberId = memberId,
                displayName = title,
                email = subtitle.orEmpty(),
            )
        } else {
            val tileShape = RoundedCornerShape(percent = 27)
            Box(
                Modifier.size(OkouAvatarSize.account)
                    .background(LocalOkouColors.current.fieldFill, tileShape)
                    .clearAndSetSemantics {},
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painterResource(UiR.drawable.okou_ic_chat_bubble),
                    contentDescription = null,
                    modifier = Modifier.size(OkouIconSize.standard),
                    tint = colors.onSurfaceVariant,
                )
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            CreditLabelValue(stacked, stackedSpacing = 6.dp) { label, value, align ->
                val textModifier = if (stacked) Modifier.fillMaxWidth() else Modifier
                Column(
                    label,
                    verticalArrangement = Arrangement.spacedBy(if (stacked) 6.dp else 2.dp),
                ) {
                    Text(
                        title,
                        modifier = textModifier,
                        style = typography.bodyLarge,
                        color = if (unavailable) colors.onSurfaceVariant else colors.onSurface,
                        maxLines = if (stacked) Int.MAX_VALUE else 2,
                        overflow = if (stacked) TextOverflow.Clip else TextOverflow.Ellipsis,
                    )
                    if (subtitle != null) {
                        val truncateEmail = memberId != null && !stacked
                        Text(
                            subtitle,
                            modifier = textModifier,
                            style =
                                if (memberId == null)
                                    typography.bodySmall.copy(fontFeatureSettings = "tnum")
                                else typography.bodySmall,
                            color = colors.onSurfaceVariant,
                            maxLines = if (truncateEmail) 1 else Int.MAX_VALUE,
                            overflow =
                                if (truncateEmail) TextOverflow.Ellipsis else TextOverflow.Clip,
                        )
                    }
                }
                val creditStyle = if (stacked) typography.bodyMedium else typography.bodyLarge
                Text(
                    creditsText,
                    modifier = value,
                    style =
                        creditStyle.copy(
                            fontWeight = FontWeight.Medium,
                            fontFeatureSettings = "tnum",
                        ),
                    color = colors.onSurface,
                    textAlign = align,
                )
            }
            CreditUsageRelativeBar(credits = credits, maxCredits = maxCredits, segments = segments)
        }
    }
}

@Composable
private fun CreditUsageRelativeBar(
    credits: Double,
    maxCredits: Double,
    segments: List<CreditUsageBarSegment>,
) {
    if (credits <= 0.0 || maxCredits <= 0.0 || segments.isEmpty()) return
    val dark = LocalOkouDarkMode.current
    val trackColor = LocalOkouColors.current.tokens.nestedFill
    val fraction = (credits / maxCredits).toFloat().coerceIn(0.02f, 1f)
    val segmentTotal = segments.sumOf { it.credits }
    if (segmentTotal <= 0.0) return
    Box(
        Modifier.fillMaxWidth()
            .height(OkouControl.meterHeight)
            .clip(CircleShape)
            .background(trackColor)
            .clearAndSetSemantics {},
    ) {
        Row(Modifier.fillMaxWidth(fraction).fillMaxHeight().clip(CircleShape)) {
            segments.forEach { segment ->
                Box(
                    Modifier.weight((segment.credits / segmentTotal).toFloat().coerceAtLeast(0.01f))
                        .fillMaxHeight()
                        .background(creditUsageKindColor(segment.kind, dark)),
                )
            }
        }
    }
}

@Composable
private fun CreditUsageEmptyState(title: String, body: String) {
    SettingsEmptyState(icon = UiR.drawable.okou_ic_history, title = title, description = body)
}

@Composable
private fun CreditUsageBreakdownSheet(
    detail: CreditUsageRowDetail,
    onDismiss: () -> Unit,
    onOpenChat: (String) -> Unit,
) {
    val dark = LocalOkouDarkMode.current
    val colors = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val inputMode = LocalInputModeManager.current
    val titleFocus = remember { FocusRequester() }
    SettingsSheet(
        title = detail.title,
        onDismiss = onDismiss,
        contentKey = detail.key,
        fullScreenInShortWindow = true,
        titleFocus = titleFocus,
        keyboardReadingBody = true,
        actions = {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OkouActionButton(
                    label = stringResource(UiR.string.updates_close),
                    onClick = onDismiss,
                    treatment = OkouActionTreatment.Text,
                )
                if (detail.threadId != null) {
                    OkouActionButton(
                        label = stringResource(R.string.settings_credit_usage_open_chat),
                        onClick = { onOpenChat(detail.threadId) },
                        treatment = OkouActionTreatment.Primary,
                    )
                }
            }
        },
    ) {
        LaunchedEffect(detail.key) {
            if (inputMode.inputMode == InputMode.Keyboard) titleFocus.requestFocus()
        }
        if (detail.subtitle != null) SettingsSheetDescription(detail.subtitle)
        SettingsGroup {
            SettingsCardBlock {
                SettingsDetailRow(
                    stringResource(UiR.string.okou_total_credits),
                    formatBalance(detail.totalCredits),
                )
            }
        }
        // One card per kind of use, under the kind and its total.
        detail.segments.forEach { segment ->
            Column(
                Modifier.padding(top = OkouSpace.sm),
                verticalArrangement = Arrangement.spacedBy(OkouListDefaults.HeaderSpacing),
            ) {
                Box(Modifier.padding(horizontal = OkouListDefaults.RowEdge)) {
                    CreditBreakdownRow(
                        dotColor = creditUsageKindColor(segment.kind, dark),
                        label = stringResource(segment.kind.labelRes),
                        value = formatBalance(segment.credits),
                        isHeading = true,
                    )
                }
                SettingsGroup {
                    segment.rows.forEachIndexed { index, row ->
                        if (index > 0) SettingsDivider(startInset = OkouListDefaults.DividerInset)
                        SettingsCardBlock {
                            SettingsDetailRow(
                                label = resolveCreditUsageDisplayLabel(row.label),
                                value = formatBalance(row.credits),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CreditUsageSkeleton(visible: Boolean) {
    val loadingLabel = stringResource(R.string.settings_refreshing_credit_usage)
    val typography = MaterialTheme.typography
    val semantics =
        if (visible) Modifier.semantics { contentDescription = loadingLabel } else Modifier
    SettingsGroup {
        Column(Modifier.fillMaxWidth().alpha(if (visible) 1f else 0f).then(semantics)) {
            // The summary's three lines and its legend, then the rows' own graphic, lines and bar.
            Column(
                Modifier.fillMaxWidth().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    OkouSkeletonLine(
                        typography.labelMedium.lineHeight,
                        barModifier = Modifier.width(96.dp),
                    )
                    OkouSkeletonLine(
                        typography.headlineSmall.lineHeight,
                        barModifier = Modifier.width(128.dp),
                    )
                    OkouSkeletonLine(
                        typography.bodyMedium.lineHeight,
                        barModifier = Modifier.width(84.dp),
                    )
                }
                OkouSkeletonLine(
                    typography.bodySmall.lineHeight,
                    barModifier = Modifier.fillMaxWidth(0.8f),
                )
            }
            repeat(3) { index ->
                SettingsDivider(
                    startInset =
                        if (index == 0) OkouListDefaults.DividerInset
                        else OkouListDefaults.DividerInsetWithAccount,
                )
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 72.dp).padding(16.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    OkouSkeletonBlock(Modifier.size(OkouAvatarSize.account), cornerRadius = 11.dp)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            OkouSkeletonLine(
                                typography.bodyLarge.lineHeight,
                                barModifier = Modifier.fillMaxWidth(0.7f),
                            )
                            OkouSkeletonLine(
                                typography.bodySmall.lineHeight,
                                barModifier = Modifier.fillMaxWidth(0.4f),
                            )
                        }
                        OkouSkeletonBlock(
                            Modifier.fillMaxWidth().height(OkouControl.meterHeight),
                            cornerRadius = 3.dp,
                        )
                    }
                }
            }
        }
    }
}

@get:StringRes
private val CreditUsageKind.labelRes: Int
    get() =
        when (this) {
            CreditUsageKind.MODEL -> R.string.settings_credit_usage_kind_model
            CreditUsageKind.IMAGE -> R.string.settings_credit_usage_kind_image
            CreditUsageKind.VIDEO -> R.string.settings_credit_usage_kind_video
            CreditUsageKind.CONNECTOR -> R.string.settings_credit_usage_kind_connector
            CreditUsageKind.OTHER -> R.string.settings_credit_usage_kind_other
        }

@Composable
fun resolveCreditUsageDisplayLabel(label: CreditUsageDisplayLabel): String =
    when (label) {
        is CreditUsageDisplayLabel.Name -> label.value
        is CreditUsageDisplayLabel.Managed ->
            stringResource(
                when (label.label) {
                    CreditUsageManagedLabel.AppName -> UiR.string.app_name
                    CreditUsageManagedLabel.Avatar -> UiR.string.okou_usage_avatar
                    CreditUsageManagedLabel.DataSearch -> UiR.string.okou_usage_data_search
                    CreditUsageManagedLabel.ImageRecognition ->
                        UiR.string.okou_usage_image_recognition
                    CreditUsageManagedLabel.Translation -> UiR.string.okou_usage_translation
                    CreditUsageManagedLabel.Unspecified -> UiR.string.okou_usage_unspecified
                },
            )
    }
