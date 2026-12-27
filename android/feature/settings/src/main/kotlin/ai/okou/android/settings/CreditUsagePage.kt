package ai.okou.android.settings

import ai.okou.android.EqualWidthTabs
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LocalActivityDates
import ai.okou.android.LocalOkouDarkMode
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouCircularProgressIndicator
import ai.okou.android.OkouSkeletonBlock
import ai.okou.android.OkouSkeletonLine
import ai.okou.android.SettingsDetailRow
import ai.okou.android.SettingsDivider
import ai.okou.android.SettingsGroup
import ai.okou.android.SettingsSheet
import ai.okou.android.SettingsSheetDescription
import ai.okou.android.WorkspaceFilterRow
import ai.okou.android.core.ui.R as UiR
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
import androidx.annotation.StringRes
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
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
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.key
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
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter

private val CreditUsageTailThreshold = 240.dp

@Immutable
private sealed interface CreditUsageSelectionKey {
    data class Thread(val threadId: String) : CreditUsageSelectionKey

    data object UnavailableThread : CreditUsageSelectionKey

    data class Member(val userId: String) : CreditUsageSelectionKey
}

private data class CreditUsageRowDetail(
    val key: CreditUsageSelectionKey,
    val title: String,
    val subtitle: String?,
    val totalCredits: Double,
    val segments: List<CreditUsageDisplaySegment>,
    val threadId: String? = null,
)

@Composable
fun ColumnScope.CreditUsagePage(
    workspaceName: String,
    model: CreditUsageSettings?,
    timezone: String,
    showTeamTab: Boolean,
    orgMembers: List<WorkspaceMemberProfile>,
    scroll: ScrollState,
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
    val tailThresholdPx = with(LocalDensity.current) { CreditUsageTailThreshold.roundToPx() }
    if (activated && active && model != null) {
        LaunchedEffect(
            model,
            scroll,
            state.selectedTab,
            state.myRange,
            state.timezone,
            state.mySyncPending,
            state.myData.value?.rows?.size,
            state.myData.value?.hasMore,
            state.loadingMore,
            state.loadMoreFailed,
        ) {
            if (
                state.selectedTab != CreditUsageTab.Mine ||
                    state.mySyncPending ||
                    state.loadingMore ||
                    state.loadMoreFailed ||
                    state.myData.value?.hasMore != true
            ) {
                return@LaunchedEffect
            }
            // The previous page's scroll limit can still be at the tail until the new rows lay out.
            withFrameNanos {}
            snapshotFlow {
                val max = scroll.maxValue
                scroll.viewportSize > 0 &&
                    (max == 0 || scroll.value >= (max - tailThresholdPx).coerceAtLeast(0))
            }
                .distinctUntilChanged()
                .filter { it }
                .collect { model.loadMore() }
        }
    }
    CreditUsageContent(
        workspaceName = workspaceName,
        state = state,
        showTeamTab = showTeamTab,
        orgMembers = orgMembers,
        myRowPositions = rememberUsageRowPositions(model, scroll, state),
        waitingForWorkspace = model == null,
        startupReadFailed = startupReadFailed,
        onSelectTab = { model?.selectTab(it) },
        onSelectRange = { model?.selectRange(it) },
        onOpenChat = onOpenChat,
    )
}

@Composable
internal fun ColumnScope.CreditUsageContent(
    workspaceName: String,
    state: CreditUsageState,
    showTeamTab: Boolean,
    orgMembers: List<WorkspaceMemberProfile>,
    myRowPositions: UsageRowPositions? = null,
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
    var selectedKey by
        remember(activeTab, activeRange, state.timezone) {
            mutableStateOf<CreditUsageSelectionKey?>(null)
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
    val selectedPersonalRow = selectedKey?.let { key ->
        personalRows.firstOrNull { key.matches(it) }
    }
    val selectedTeamMember =
        (selectedKey as? CreditUsageSelectionKey.Member)?.let { key ->
            teamMembers.firstOrNull { it.userId == key.userId }
        }
    val hasSelection = selectedPersonalRow != null || selectedTeamMember != null
    if (selectedKey != null && !hasSelection) {
        SideEffect { selectedKey = null }
    }
    var returning by remember(selectedKey) { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    val rowModifier: (CreditUsageSelectionKey) -> Modifier = { key ->
        if (returning && key == selectedKey) Modifier.focusRequester(focus) else Modifier
    }
    SettingsDetailStatus(stringResource(R.string.settings_credit_usage_scope, workspaceName))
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
    when (activeTab) {
        CreditUsageTab.Mine ->
            MyCreditUsageBody(
                range = state.myRange,
                read = state.myData,
                dates = dates,
                positions = myRowPositions,
                loadingMore = state.loadingMore,
                loadMoreFailed = state.loadMoreFailed,
                waitingForWorkspace = waitingForWorkspace,
                startupReadFailed = startupReadFailed,
                rowModifier = rowModifier,
                onSelectDetail = { selectedKey = it },
            )
        CreditUsageTab.Team ->
            TeamCreditUsageBody(
                range = state.teamRange,
                read = state.teamData,
                members = teamMembers,
                profilesById = profilesById,
                waitingForWorkspace = waitingForWorkspace,
                startupReadFailed = startupReadFailed,
                rowModifier = rowModifier,
                onSelectDetail = { selectedKey = it },
            )
    }
    if (hasSelection && returning) {
        val input = LocalInputModeManager.current
        LaunchedWhenInteractive(selectedKey, enabled = LocalWindowInfo.current.isWindowFocused) {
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

private fun CreditUsageRecordRow.selectionKey(): CreditUsageSelectionKey =
    if (threadId == null) CreditUsageSelectionKey.UnavailableThread
    else CreditUsageSelectionKey.Thread(threadId)

private fun CreditUsageSelectionKey.matches(row: CreditUsageRecordRow): Boolean =
    when (this) {
        is CreditUsageSelectionKey.Thread -> row.threadId == threadId
        CreditUsageSelectionKey.UnavailableThread -> row.threadId == null
        is CreditUsageSelectionKey.Member -> false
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
            key = row.selectionKey(),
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
            key = CreditUsageSelectionKey.Member(member.userId),
            title = header.first,
            subtitle = header.second,
            totalCredits = member.creditsCharged,
            segments = segments,
        )
    }
}

@Composable
private fun MyCreditUsageBody(
    range: ModelUsageRange,
    read: SettingsRead<CreditUsageRecordPage>,
    dates: LocalActivityDates?,
    positions: UsageRowPositions?,
    loadingMore: Boolean,
    loadMoreFailed: Boolean,
    waitingForWorkspace: Boolean,
    startupReadFailed: Boolean,
    rowModifier: (CreditUsageSelectionKey) -> Modifier,
    onSelectDetail: (CreditUsageSelectionKey) -> Unit,
) {
    val page = read.value
    when {
        page == null && (startupReadFailed || read.unavailable) -> SettingsReadError()
        page == null -> {
            val showSkeleton =
                rememberContentPresentationSkeleton(
                    read.initialReadStartedAt,
                    preparing = waitingForWorkspace,
                )
            CreditUsageSkeleton(visible = showSkeleton)
        }
        page.rows.isEmpty() -> {
            CreditUsageEmptyState(
                title =
                    stringResource(
                        if (range == ModelUsageRange.BillingPeriod) {
                            R.string.settings_credit_usage_empty_billing_period_title
                        } else {
                            R.string.settings_credit_usage_empty_range_title
                        },
                    ),
                body = stringResource(R.string.settings_credit_usage_empty_mine_body),
            )
        }
        else -> {
            DisposableEffect(positions, page.rows) {
                positions?.capture()
                onDispose { positions?.release() }
            }
            val locale = LocalLocale.current.platformLocale
            val unavailableTitle = stringResource(R.string.settings_credit_usage_unavailable_thread)
            val untitledTitle = stringResource(R.string.settings_credit_usage_untitled)
            val maxCredits =
                remember(page.rows) {
                    page.rows.maxOfOrNull { it.credits }?.coerceAtLeast(1.0) ?: 1.0
                }
            val count = page.pagination.total.coerceAtLeast(page.rows.size)
            val countText =
                pluralStringResource(
                    R.plurals.settings_credit_usage_thread_count,
                    count,
                    remember(locale) { NumberFormat.getIntegerInstance(locale) }.format(count),
                )
            SettingsGroup {
                CreditUsageSummaryHeader(totalCredits = page.totalCredits, countLabel = countText)
                SettingsDivider(startInset = OkouListDefaults.DividerInset)
                page.rows.forEachIndexed { index, row ->
                    val rowKey = row.selectionKey()
                    key(rowKey) {
                        if (index > 0)
                            SettingsDivider(startInset = OkouListDefaults.DividerInsetWithAccount)
                        val title =
                            remember(row.threadId, row.title, unavailableTitle, untitledTitle) {
                                personalRowTitle(
                                    row,
                                    unavailableTitle = unavailableTitle,
                                    untitledTitle = untitledTitle,
                                )
                            }
                        val timestamp =
                            remember(row.lastActivityAt, dates) {
                                dates?.let { formatCreditUsageTimestamp(row.lastActivityAt, it) }
                            }
                        val barSegments =
                            remember(row.breakdown) { buildCreditUsageBarSegments(row.breakdown) }
                        val onRowClick =
                            remember(onSelectDetail, rowKey) { { onSelectDetail(rowKey) } }
                        CreditUsageRow(
                            modifier = rowModifier(rowKey),
                            positions = positions,
                            title = title,
                            subtitle = timestamp,
                            unavailable = row.threadId == null,
                            credits = row.credits,
                            maxCredits = maxCredits,
                            segments = barSegments,
                            onClick = onRowClick,
                        )
                    }
                }
                if (loadingMore) {
                    SettingsDivider(startInset = OkouListDefaults.DividerInset)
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
                } else if (loadMoreFailed) {
                    SettingsDivider(startInset = OkouListDefaults.DividerInset)
                    Text(
                        stringResource(UiR.string.okou_load_more_failed),
                        modifier =
                            Modifier.fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 14.dp)
                                .semantics { liveRegion = LiveRegionMode.Polite },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }
    }
}

@Composable
private fun TeamCreditUsageBody(
    range: ModelUsageRange,
    read: SettingsRead<TeamUsageSnapshot>,
    members: List<TeamMemberUsageItem>,
    profilesById: Map<String, WorkspaceMemberProfile>,
    waitingForWorkspace: Boolean,
    startupReadFailed: Boolean,
    rowModifier: (CreditUsageSelectionKey) -> Modifier,
    onSelectDetail: (CreditUsageSelectionKey) -> Unit,
) {
    val snapshot = read.value
    when {
        snapshot == null && (startupReadFailed || read.unavailable) -> SettingsReadError()
        snapshot == null -> {
            val showSkeleton =
                rememberContentPresentationSkeleton(
                    read.initialReadStartedAt,
                    preparing = waitingForWorkspace,
                )
            CreditUsageSkeleton(visible = showSkeleton)
        }
        range == ModelUsageRange.BillingPeriod && snapshot.period == null -> {
            CreditUsageEmptyState(
                title = stringResource(R.string.settings_credit_usage_no_billing_period_title),
                body = stringResource(R.string.settings_credit_usage_no_billing_period_body),
            )
        }
        members.isEmpty() -> {
            CreditUsageEmptyState(
                title =
                    stringResource(
                        if (range == ModelUsageRange.BillingPeriod) {
                            R.string.settings_credit_usage_empty_billing_period_title
                        } else {
                            R.string.settings_credit_usage_empty_range_title
                        },
                    ),
                body = stringResource(R.string.settings_credit_usage_empty_team_body),
            )
        }
        else -> {
            val locale = LocalLocale.current.platformLocale
            val totalCredits = remember(members) { members.sumOf { it.creditsCharged } }
            val maxCredits =
                remember(members) {
                    members.maxOfOrNull { it.creditsCharged }?.coerceAtLeast(1.0) ?: 1.0
                }
            val count = members.size
            val countText =
                pluralStringResource(
                    R.plurals.settings_credit_usage_member_count,
                    count,
                    remember(locale) { NumberFormat.getIntegerInstance(locale) }.format(count),
                )
            SettingsGroup {
                CreditUsageSummaryHeader(totalCredits = totalCredits, countLabel = countText)
                SettingsDivider(startInset = OkouListDefaults.DividerInset)
                members.forEachIndexed { index, member ->
                    val memberKey = CreditUsageSelectionKey.Member(member.userId)
                    key(memberKey) {
                        if (index > 0)
                            SettingsDivider(startInset = OkouListDefaults.DividerInsetWithAccount)
                        val profile = profilesById[member.userId]
                        val (displayName, secondaryEmail) =
                            remember(member.userId, member.email, profile) {
                                formatTeamMemberHeader(member, profile)
                            }
                        val barSegments =
                            remember(member.breakdown) {
                                buildCreditUsageBarSegments(member.breakdown)
                            }
                        val onRowClick =
                            remember(onSelectDetail, memberKey) { { onSelectDetail(memberKey) } }
                        CreditUsageRow(
                            modifier = rowModifier(memberKey),
                            title = displayName,
                            subtitle = secondaryEmail,
                            memberId = member.userId,
                            credits = member.creditsCharged,
                            maxCredits = maxCredits,
                            segments = barSegments,
                            onClick = onRowClick,
                        )
                    }
                }
            }
        }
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
    positions: UsageRowPositions? = null,
    memberId: String? = null,
    unavailable: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val stacked = settingsDetailsStacked()
    val creditsText = formatBalance(credits)
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .heightIn(min = 72.dp)
                .settingsRowClickable(enabled = true, onClick = onClick)
                .semantics(mergeDescendants = true) {}
                .padding(
                    16.dp,
                ) // A moved row can skip placing its layout modifiers when its size is unchanged.
                .then(positions?.modifier ?: Modifier),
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
