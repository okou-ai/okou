package ai.okou.android.settings

import ai.okou.android.LocalOkouDarkMode
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouCircularProgressIndicator
import ai.okou.android.OkouSkeletonBlock
import ai.okou.android.SettingsDetailRow
import ai.okou.android.SettingsGroup
import ai.okou.android.SettingsSheet
import ai.okou.android.WorkspaceFilterRow
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.settings.R
import ai.okou.android.rememberContentPresentationSkeleton
import ai.okou.android.rememberDestinationActivated
import ai.okou.android.rememberDestinationResumed
import ai.okou.android.rememberLocalActivityDates
import ai.okou.android.settingsDetailsStacked
import ai.okou.android.settingsRowClickable
import androidx.annotation.StringRes
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryScrollableTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRowDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalLocale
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
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.text.NumberFormat
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch

private val CreditUsageTabLabelInset = 16.dp
private val CreditUsageTailThreshold = 240.dp

private data class CreditUsageDetailSelection(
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
        myRowPositions =
            if (
                state.selectedTab == CreditUsageTab.Mine &&
                    !state.myData.value?.rows.isNullOrEmpty()
            ) {
                val scope = rememberCoroutineScope()
                remember(model, scroll, state.myRange, state.timezone) {
                    UsageRowPositions(scroll, scope)
                }
            } else null,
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
    val hasPersonalRows =
        activeTab == CreditUsageTab.Mine && !state.myData.value?.rows.isNullOrEmpty()
    var selectedDetail by
        remember(activeTab, activeRange, state.timezone, hasPersonalRows) {
            mutableStateOf<CreditUsageDetailSelection?>(null)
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
        onSelect = onSelectRange,
    )

    when (activeTab) {
        CreditUsageTab.Mine ->
            MyCreditUsageBody(
                range = state.myRange,
                read = state.myData,
                positions = myRowPositions,
                loadingMore = state.loadingMore,
                loadMoreFailed = state.loadMoreFailed,
                waitingForWorkspace = waitingForWorkspace,
                startupReadFailed = startupReadFailed,
                onSelectDetail = { selectedDetail = it },
            )
        CreditUsageTab.Team ->
            TeamCreditUsageBody(
                range = state.teamRange,
                read = state.teamData,
                orgMembers = orgMembers,
                waitingForWorkspace = waitingForWorkspace,
                startupReadFailed = startupReadFailed,
                onSelectDetail = { selectedDetail = it },
            )
    }

    selectedDetail?.let { detail ->
        CreditUsageBreakdownSheet(
            detail = detail,
            onDismiss = { selectedDetail = null },
            onOpenChat = onOpenChat,
        )
    }
}

@Composable
private fun CreditUsageTabBar(
    current: CreditUsageTab,
    onSelect: (CreditUsageTab) -> Unit,
) {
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
    val style = MaterialTheme.typography.labelLarge
    val measurer = rememberTextMeasurer(cacheSize = tabs.size)
    val widestLabel = labels.maxOf { label ->
        measurer.measure(label, style, constraints = Constraints()).size.width
    }
    val tabFocus = remember { tabs.map { FocusRequester() } }
    val stepRight = if (LocalLayoutDirection.current == LayoutDirection.Ltr) 1 else -1

    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val viewportWidth = constraints.maxWidth
        val tabWidth =
            with(LocalDensity.current) {
                val labelWidth = widestLabel + 2 * CreditUsageTabLabelInset.roundToPx()
                maxOf(viewportWidth / tabs.size, labelWidth).coerceAtMost(viewportWidth).toDp()
            }
        val tabScroll = remember(viewportWidth, tabWidth) { ScrollState(0) }
        PrimaryScrollableTabRow(
            selectedTabIndex = current.ordinal,
            scrollState = tabScroll,
            containerColor = colors.background,
            edgePadding = 0.dp,
            minTabWidth = tabWidth,
            indicator = {
                TabRowDefaults.PrimaryIndicator(
                    Modifier.tabIndicatorOffset(current.ordinal, matchContentSize = true),
                    width = Dp.Unspecified,
                    shape = RoundedCornerShape(topStart = 3.dp, topEnd = 3.dp),
                )
            },
        ) {
            tabs.forEachIndexed { index, tab ->
                Tab(
                    selected = tab == current,
                    onClick = { onSelect(tab) },
                    modifier =
                        Modifier.widthIn(max = tabWidth)
                            .focusRequester(tabFocus[index])
                            .onPreviewKeyEvent { event ->
                                val next =
                                    when (event.key) {
                                        Key.DirectionLeft ->
                                            (index - stepRight + tabs.size) % tabs.size
                                        Key.DirectionRight ->
                                            (index + stepRight + tabs.size) % tabs.size
                                        Key.MoveHome -> 0
                                        Key.MoveEnd -> tabs.lastIndex
                                        else -> return@onPreviewKeyEvent false
                                    }
                                if (event.type == KeyEventType.KeyDown) {
                                    tabFocus[next].requestFocus()
                                    onSelect(tabs[next])
                                }
                                true
                            },
                    text = { Text(labels[index]) },
                    unselectedContentColor = colors.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun MyCreditUsageBody(
    range: ModelUsageRange,
    read: SettingsRead<CreditUsageRecordPage>,
    positions: UsageRowPositions?,
    loadingMore: Boolean,
    loadMoreFailed: Boolean,
    waitingForWorkspace: Boolean,
    startupReadFailed: Boolean,
    onSelectDetail: (CreditUsageDetailSelection) -> Unit,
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
            CreditUsageEmptyCard(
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
            val dates = rememberLocalActivityDates()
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
                HorizontalDivider()
                page.rows.forEachIndexed { index, row ->
                    val rowKey = row.threadId ?: "unavailable"
                    key(rowKey) {
                        if (index > 0) HorizontalDivider()
                        val segments =
                            remember(row.breakdown) {
                                buildCreditUsageDisplaySegments(row.breakdown)
                            }
                        val displayTitle =
                            if (row.threadId == null) {
                                stringResource(R.string.settings_credit_usage_unavailable_thread)
                            } else {
                                row.title?.trim()?.takeIf(String::isNotEmpty)
                                    ?: stringResource(R.string.settings_credit_usage_untitled)
                            }
                        val timestamp =
                            remember(row.lastActivityAt, dates) {
                                Instant.parseOrNull(row.lastActivityAt)?.let {
                                    dates.timestamp(it.toEpochMilliseconds())
                                }
                            }
                        CreditUsageRow(
                            modifier = Modifier.onPlaced { positions?.placed(it) },
                            title = displayTitle,
                            subtitle = timestamp,
                            unavailable = row.threadId == null,
                            credits = row.credits,
                            maxCredits = maxCredits,
                            segments = segments,
                            onClick = {
                                onSelectDetail(
                                    CreditUsageDetailSelection(
                                        key = rowKey,
                                        title = displayTitle,
                                        subtitle = timestamp,
                                        totalCredits = row.credits,
                                        segments = segments,
                                        threadId = row.threadId,
                                    ),
                                )
                            },
                        )
                    }
                }
                if (loadingMore) {
                    HorizontalDivider()
                    val loadingLabel = stringResource(R.string.settings_credit_usage_loading_more)
                    Box(
                        Modifier.fillMaxWidth().padding(vertical = 16.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        OkouCircularProgressIndicator(
                            Modifier.size(20.dp).semantics {
                                contentDescription = loadingLabel
                                liveRegion = LiveRegionMode.Polite
                            },
                            strokeWidth = 2.dp,
                        )
                    }
                } else if (loadMoreFailed) {
                    HorizontalDivider()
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
    orgMembers: List<WorkspaceMemberProfile>,
    waitingForWorkspace: Boolean,
    startupReadFailed: Boolean,
    onSelectDetail: (CreditUsageDetailSelection) -> Unit,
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
            CreditUsageEmptyCard(
                title = stringResource(R.string.settings_credit_usage_no_billing_period_title),
                body = stringResource(R.string.settings_credit_usage_no_billing_period_body),
            )
        }
        snapshot.members.isEmpty() -> {
            CreditUsageEmptyCard(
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
            val profilesById = remember(orgMembers) { orgMembers.associateBy { it.userId } }
            val totalCredits =
                remember(snapshot.members) { snapshot.members.sumOf { it.creditsCharged } }
            val maxCredits =
                remember(snapshot.members) {
                    snapshot.members.maxOfOrNull { it.creditsCharged }?.coerceAtLeast(1.0) ?: 1.0
                }
            val count = snapshot.members.size
            val countText =
                pluralStringResource(
                    R.plurals.settings_credit_usage_member_count,
                    count,
                    remember(locale) { NumberFormat.getIntegerInstance(locale) }.format(count),
                )

            SettingsGroup {
                CreditUsageSummaryHeader(totalCredits = totalCredits, countLabel = countText)
                HorizontalDivider()
                snapshot.members.forEachIndexed { index, member ->
                    key(member.userId) {
                        if (index > 0) HorizontalDivider()
                        val profile = profilesById[member.userId]
                        val displayName =
                            profile?.let(::formatMemberDisplayName)
                                ?: member.email.trim().ifEmpty { member.userId }
                        val secondaryEmail = formatMemberSecondaryEmail(displayName, member.email)
                        val segments =
                            remember(member.breakdown) {
                                buildCreditUsageDisplaySegments(member.breakdown)
                            }
                        CreditUsageRow(
                            title = displayName,
                            subtitle = secondaryEmail,
                            memberId = member.userId,
                            credits = member.creditsCharged,
                            maxCredits = maxCredits,
                            segments = segments,
                            onClick = {
                                onSelectDetail(
                                    CreditUsageDetailSelection(
                                        key = member.userId,
                                        title = displayName,
                                        subtitle = secondaryEmail,
                                        totalCredits = member.creditsCharged,
                                        segments = segments,
                                    ),
                                )
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CreditUsageSummaryHeader(
    totalCredits: Double,
    countLabel: String,
) {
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

// The Settings column scrolls in pixels. Keyed rows keep their coordinates across insertions.
internal class UsageRowPositions(
    private val scroll: ScrollState,
    private val scope: CoroutineScope,
) {
    private val rows = mutableSetOf<LayoutCoordinates>()
    private var anchor: LayoutCoordinates? = null
    private var top = 0f

    // After composition the removed rows have detached, but survivors still have their old bounds.
    fun capture() {
        rows.removeAll { !it.isAttached }
        if (scroll.value == 0 || scroll.isScrollInProgress) return
        val first =
            rows
                .asSequence()
                .filter { !it.boundsInWindow().isEmpty }
                .minByOrNull { it.positionInRoot().y } ?: return
        anchor = first
        top = first.positionInRoot().y
    }

    fun release() {
        anchor = null
    }

    fun placed(coordinates: LayoutCoordinates) {
        rows.add(coordinates)
        if (anchor !== coordinates) return
        release()
        val delta = coordinates.positionInRoot().y - top
        if (delta != 0f && !scroll.isScrollInProgress) {
            scope.launch(start = CoroutineStart.UNDISPATCHED) { scroll.scrollBy(delta) }
        }
    }
}

@Composable
private fun CreditUsageRow(
    title: String,
    subtitle: String?,
    credits: Double,
    maxCredits: Double,
    segments: List<CreditUsageDisplaySegment>,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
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
            Box(
                Modifier.size(40.dp)
                    .background(colors.surfaceContainerHigh, RoundedCornerShape(12.dp))
                    .clearAndSetSemantics {},
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painterResource(UiR.drawable.okou_ic_chat_bubble),
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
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
            CreditUsageRelativeBar(
                credits = credits,
                maxCredits = maxCredits,
                segments = segments,
            )
        }
    }
}

@Composable
private fun CreditUsageRelativeBar(
    credits: Double,
    maxCredits: Double,
    segments: List<CreditUsageDisplaySegment>,
) {
    if (credits <= 0.0 || maxCredits <= 0.0 || segments.isEmpty()) return
    val dark = LocalOkouDarkMode.current
    val trackColor = MaterialTheme.colorScheme.surfaceContainerHighest
    val fraction = (credits / maxCredits).toFloat().coerceIn(0.02f, 1f)
    val segmentTotal = segments.sumOf { it.credits }
    if (segmentTotal <= 0.0) return

    Box(
        Modifier.fillMaxWidth()
            .height(6.dp)
            .clip(RoundedCornerShape(999.dp))
            .background(trackColor)
            .clearAndSetSemantics {},
    ) {
        Row(
            Modifier.fillMaxWidth(fraction).fillMaxHeight().clip(RoundedCornerShape(999.dp)),
        ) {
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
private fun CreditUsageEmptyCard(title: String, body: String) {
    val colors = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    SettingsGroup {
        Column(
            Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                title,
                modifier = Modifier.fillMaxWidth(),
                style = typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                color = colors.onSurface,
            )
            Text(
                body,
                modifier = Modifier.fillMaxWidth(),
                style = typography.bodyMedium,
                color = colors.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun CreditUsageBreakdownSheet(
    detail: CreditUsageDetailSelection,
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
                        onClick = {
                            val id = detail.threadId
                            onDismiss()
                            onOpenChat(id)
                        },
                        treatment = OkouActionTreatment.Primary,
                    )
                }
            }
        },
    ) {
        LaunchedEffect(detail.key) {
            if (inputMode.inputMode == InputMode.Keyboard) titleFocus.requestFocus()
        }
        if (detail.subtitle != null) {
            Text(
                detail.subtitle,
                modifier = Modifier.fillMaxWidth(),
                style = typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                color = colors.onSurfaceVariant,
            )
        }
        SettingsDetailRow(
            stringResource(UiR.string.okou_total_credits),
            formatBalance(detail.totalCredits),
        )
        detail.segments.forEach { segment ->
            HorizontalDivider(color = colors.outlineVariant)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                CreditBreakdownRow(
                    dotColor = creditUsageKindColor(segment.kind, dark),
                    label = stringResource(segment.kind.labelRes),
                    value = formatBalance(segment.credits),
                    isHeading = true,
                )
                segment.rows.forEach { row ->
                    SettingsDetailRow(
                        label = resolveCreditUsageDisplayLabel(row.label),
                        value = formatBalance(row.credits),
                    )
                }
            }
        }
    }
}

@Composable
private fun CreditUsageSkeleton(visible: Boolean) {
    val loadingLabel = stringResource(R.string.settings_refreshing_credit_usage)
    val semantics =
        if (visible) Modifier.semantics { contentDescription = loadingLabel } else Modifier
    SettingsGroup {
        Column(
            Modifier.fillMaxWidth().alpha(if (visible) 1f else 0f).then(semantics),
        ) {
            Column(
                Modifier.fillMaxWidth().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OkouSkeletonBlock(Modifier.width(96.dp).height(12.dp), cornerRadius = 6.dp)
                OkouSkeletonBlock(Modifier.width(128.dp).height(24.dp))
                OkouSkeletonBlock(Modifier.width(84.dp).height(12.dp), cornerRadius = 6.dp)
            }
            repeat(3) {
                HorizontalDivider()
                Row(
                    Modifier.fillMaxWidth().padding(16.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OkouSkeletonBlock(Modifier.size(40.dp), cornerRadius = 12.dp)
                    Column(
                        Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OkouSkeletonBlock(
                            Modifier.fillMaxWidth(0.7f).height(14.dp),
                            cornerRadius = 7.dp,
                        )
                        OkouSkeletonBlock(
                            Modifier.fillMaxWidth(0.45f).height(6.dp),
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
