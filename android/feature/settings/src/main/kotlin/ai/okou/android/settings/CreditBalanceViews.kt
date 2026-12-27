package ai.okou.android.settings

import ai.okou.android.LocalOkouDarkMode
import ai.okou.android.OkouCategoricalPalette
import ai.okou.android.OkouMonogramAvatar
import ai.okou.android.OkouSkeletonBlock
import ai.okou.android.OkouSkeletonLine
import ai.okou.android.SettingsDivider
import ai.okou.android.SettingsGroup
import ai.okou.android.SettingsIcon
import ai.okou.android.SettingsRow
import ai.okou.android.SettingsSection
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.listsandrows.OkouListDefaults
import ai.okou.android.designsystem.components.listsandrows.OkouRowChevron
import ai.okou.android.designsystem.components.listsandrows.okouFoldTurn
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouAvatarSize
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.settings.R
import ai.okou.android.okouAnimateContentSize
import ai.okou.android.rememberContentPresentationSkeleton
import ai.okou.android.rememberShortDate
import ai.okou.android.settingsDetailsStacked
import ai.okou.android.settingsRowClickable
import ai.okou.android.state.SettingsDestination
import androidx.annotation.StringRes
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlin.time.Instant

internal data class CreditBarSegment(
    val key: String,
    val credits: Double,
    val color: Color,
)

private data class CreditAdditionRowData(
    val id: String,
    val label: String,
    val amount: Number,
    val remaining: Number,
    val createdAt: String,
    val expiresAt: String,
    val neverExpires: Boolean,
    val overdraftApplied: Long? = null,
)

@Composable
internal fun ColumnScope.CreditBalance(
    workspace: String,
    state: CreditBalanceState,
    waitingForWorkspace: Boolean,
    onOpenMemberBalances: () -> Unit,
    rowFocusModifier: (SettingsDestination) -> Modifier = { Modifier },
    nowMillis: () -> Long = System::currentTimeMillis,
) {
    val member = state.usagePack.value
    val shared = state.workspaceCredits.value
    val dark = LocalOkouDarkMode.current
    val currentTime = nowMillis()

    SettingsDetailStatus(stringResource(R.string.settings_credit_scope, workspace))

    if (member != null) {
        PersonalUsagePack(
            member = member,
            dark = dark,
            nowMillis = currentTime,
            showMemberBalances = state.showMemberCreditBalances,
            onOpenMemberBalances = onOpenMemberBalances,
            rowFocusModifier = rowFocusModifier,
        )
    } else {
        SettingsSection(stringResource(R.string.settings_credit_member)) {
            CreditReadState(state.usagePack, waitingForWorkspace)
        }
    }

    if (state.showWorkspaceCredits) {
        if (shared != null) {
            WorkspaceBalance(
                summary = shared,
                dark = dark,
                nowMillis = currentTime,
            )
        } else {
            SettingsSection(stringResource(R.string.settings_credit_workspace)) {
                CreditReadState(state.workspaceCredits, waitingForWorkspace)
            }
        }
    }
}

@Composable
internal fun ColumnScope.MemberCreditBalancesPage(
    workspace: String,
    state: CreditBalanceState,
    waitingForWorkspace: Boolean,
    nowMillis: () -> Long = System::currentTimeMillis,
) {
    val members = state.orgMembers.value
    val memberCredits = state.memberCredits.value
    val dark = LocalOkouDarkMode.current
    val currentTime = nowMillis()

    SettingsDetailStatus(
        stringResource(R.string.settings_credit_member_balances_scope, workspace),
    )

    when {
        state.orgMembers.initialFailure || state.memberCredits.initialFailure -> SettingsReadError()
        members == null || memberCredits == null -> {
            val startedAt =
                state.orgMembers.initialReadStartedAt ?: state.memberCredits.initialReadStartedAt
            val showSkeleton =
                rememberContentPresentationSkeleton(
                    startedAt,
                    preparing = waitingForWorkspace || startedAt == null,
                    readScope = Unit,
                )
            repeat(2) { BalanceCardSkeleton(visible = showSkeleton, member = true) }
        }
        else -> {
            val entries =
                remember(members, memberCredits) {
                    mergeMemberCreditBalances(members, memberCredits)
                }
            var expandedMembers by remember { mutableStateOf(emptySet<String>()) }
            entries.forEach { entry ->
                key(entry.memberId) {
                    MemberCreditBalanceCard(
                        entry = entry,
                        dark = dark,
                        nowMillis = currentTime,
                        expanded = entry.memberId in expandedMembers,
                        onToggleExpanded = {
                            expandedMembers =
                                if (entry.memberId in expandedMembers) {
                                    expandedMembers - entry.memberId
                                } else {
                                    expandedMembers + entry.memberId
                                }
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun ColumnScope.PersonalUsagePack(
    member: UsagePackCredits,
    dark: Boolean,
    nowMillis: Long,
    showMemberBalances: Boolean,
    onOpenMemberBalances: () -> Unit,
    rowFocusModifier: (SettingsDestination) -> Modifier,
) {
    val purchasedColor = usagePackCategoryColor(UsagePackGrantType.PURCHASED, dark)
    val bonusColor = usagePackCategoryColor(UsagePackGrantType.BONUS, dark)
    val segments = buildList {
        if (member.purchasedCredits > 0L) {
            add(CreditBarSegment("purchased", member.purchasedCredits.toDouble(), purchasedColor))
        }
        if (member.bonusCredits > 0L) {
            add(CreditBarSegment("bonus", member.bonusCredits.toDouble(), bonusColor))
        }
    }
    val purchasedExpiry =
        remember(member.creditGrants, nowMillis) {
            earliestUsagePackExpiry(member.creditGrants, UsagePackGrantType.PURCHASED, nowMillis)
        }
    val bonusExpiry =
        remember(member.creditGrants, nowMillis) {
            earliestUsagePackExpiry(member.creditGrants, UsagePackGrantType.BONUS, nowMillis)
        }
    val additions =
        member.creditGrants.map { grant ->
            val labelRes =
                when (grant.grantType) {
                    UsagePackGrantType.PURCHASED -> R.string.settings_credit_grant_purchased
                    UsagePackGrantType.BONUS -> R.string.settings_credit_grant_bonus
                }
            CreditAdditionRowData(
                id = grant.id,
                label = stringResource(labelRes),
                amount = grant.amount,
                remaining = grant.remaining,
                createdAt = grant.createdAt,
                expiresAt = grant.expiresAt,
                neverExpires =
                    isCreditGrantNeverExpires(
                        source = null,
                        expiresAt = grant.expiresAt,
                        nowMillis = nowMillis,
                    ),
            )
        }

    SettingsSection(stringResource(R.string.settings_credit_member)) {
        SettingsGroup {
            BalanceCardContent {
                CreditBalanceHeadline(balance = member.totalCredits)
                CreditSegmentBar(total = member.totalCredits.toDouble(), segments = segments)
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    CreditBreakdownRow(
                        dotColor = purchasedColor,
                        label = stringResource(R.string.settings_credit_purchased),
                        supporting =
                            purchasedExpiry?.let {
                                stringResource(
                                    R.string.settings_credit_earliest_expiry,
                                    rememberShortDate(it.toEpochMilliseconds()),
                                )
                            },
                        value = formatBalance(member.purchasedCredits),
                    )
                    CreditBreakdownRow(
                        dotColor = bonusColor,
                        label = stringResource(R.string.settings_credit_bonus),
                        supporting =
                            bonusExpiry?.let {
                                stringResource(
                                    R.string.settings_credit_earliest_expiry,
                                    rememberShortDate(it.toEpochMilliseconds()),
                                )
                            },
                        value = formatBalance(member.bonusCredits),
                    )
                }
            }
        }
    }
    if (additions.isNotEmpty()) CreditAdditionsCard(additions)
    if (showMemberBalances) {
        SettingsGroup {
            SettingsRow(
                title = stringResource(R.string.settings_credit_member_balances),
                leading = { SettingsIcon(UiR.drawable.okou_ic_group) },
                modifier = rowFocusModifier(SettingsDestination.MemberCreditBalances),
                onClick = onOpenMemberBalances,
            )
        }
    }
}

@Composable
private fun ColumnScope.WorkspaceBalance(
    summary: WorkspaceCreditSummary,
    dark: Boolean,
    nowMillis: Long,
) {
    val breakdown =
        remember(summary.creditBreakdown) { mergeWorkspaceBreakdownItems(summary.creditBreakdown) }
    val segments = breakdown.map { item ->
        CreditBarSegment(
            key = "${item.category.name}:${item.tier.orEmpty()}",
            credits = item.credits,
            color = creditBalanceCategoryColor(item.category, item.tier, dark),
        )
    }
    val visibleAutoRecharge =
        summary.autoRecharge?.takeIf {
            it.enabled ||
                it.disabledReason == WorkspaceAutoRechargeDisabledReason.CONSECUTIVE_FAILURES
        }
    val additions =
        summary.creditGrants.map { grant ->
            CreditAdditionRowData(
                id = grant.id,
                label = grant.label,
                amount = grant.amount,
                remaining = grant.remaining,
                createdAt = grant.createdAt,
                expiresAt = grant.expiresAt,
                neverExpires =
                    isCreditGrantNeverExpires(
                        source = grant.source,
                        expiresAt = grant.expiresAt,
                        nowMillis = nowMillis,
                    ),
                overdraftApplied = grant.overdraftApplied,
            )
        }

    SettingsSection(stringResource(R.string.settings_credit_workspace)) {
        SettingsGroup {
            BalanceCardContent {
                CreditBalanceHeadline(balance = summary.credits)
                CreditSegmentBar(total = summary.credits, segments = segments)
                if (breakdown.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        breakdown.forEach { item ->
                            CreditBreakdownRow(
                                dotColor =
                                    creditBalanceCategoryColor(item.category, item.tier, dark),
                                label = stringResource(workspaceBreakdownLabelRes(item)),
                                supporting =
                                    stringResource(
                                        workspaceBreakdownDescriptionRes(item, summary.tier),
                                    ),
                                value = formatBalance(item.credits),
                            )
                        }
                    }
                }
            }
            if (visibleAutoRecharge != null) {
                SettingsDivider(startInset = OkouListDefaults.DividerInset)
                AutoRechargeStatusRow(autoRecharge = visibleAutoRecharge)
            }
        }
    }
    if (additions.isNotEmpty()) CreditAdditionsCard(additions)
}

/** The grants behind the balance above them: a titled card of their own, one row per grant. */
@Composable
private fun CreditAdditionsCard(additions: List<CreditAdditionRowData>) {
    SettingsSection(stringResource(R.string.settings_credit_additions)) {
        SettingsGroup { CreditAdditionRows(additions) }
    }
}

@Composable
private fun MemberCreditBalanceCard(
    entry: MemberCreditBalanceEntry,
    dark: Boolean,
    nowMillis: Long,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val purchasedColor = usagePackCategoryColor(UsagePackGrantType.PURCHASED, dark)
    val bonusColor = usagePackCategoryColor(UsagePackGrantType.BONUS, dark)
    val segments = buildList {
        if (entry.purchasedCredits > 0L) {
            add(CreditBarSegment("purchased", entry.purchasedCredits.toDouble(), purchasedColor))
        }
        if (entry.bonusCredits > 0L) {
            add(CreditBarSegment("bonus", entry.bonusCredits.toDouble(), bonusColor))
        }
    }
    val additions =
        entry.creditGrants.map { grant ->
            val labelRes =
                when (grant.grantType) {
                    UsagePackGrantType.PURCHASED -> R.string.settings_credit_grant_purchased
                    UsagePackGrantType.BONUS -> R.string.settings_credit_grant_bonus
                }
            CreditAdditionRowData(
                id = grant.id,
                label = stringResource(labelRes),
                amount = grant.amount,
                remaining = grant.remaining,
                createdAt = grant.createdAt,
                expiresAt = grant.expiresAt,
                neverExpires =
                    isCreditGrantNeverExpires(
                        source = null,
                        expiresAt = grant.expiresAt,
                        nowMillis = nowMillis,
                    ),
            )
        }

    SettingsGroup {
        BalanceCardContent {
            Row(
                Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                MemberMonogramAvatar(
                    memberId = entry.memberId,
                    displayName = entry.displayName,
                    email = entry.secondaryEmail.orEmpty(),
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        entry.displayName,
                        modifier = Modifier.fillMaxWidth(),
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                        color = colors.onSurface,
                    )
                    if (entry.secondaryEmail != null) {
                        Text(
                            entry.secondaryEmail,
                            modifier = Modifier.fillMaxWidth(),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                        )
                    }
                }
            }
            CreditBalanceHeadline(balance = entry.totalCredits)
            if (entry.totalCredits > 0L) {
                CreditSegmentBar(total = entry.totalCredits.toDouble(), segments = segments)
                Text(
                    stringResource(
                        R.string.settings_credit_member_summary,
                        formatBalance(entry.purchasedCredits),
                        formatBalance(entry.bonusCredits),
                    ),
                    modifier = Modifier.fillMaxWidth(),
                    style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                    color = colors.onSurfaceVariant,
                )
            } else {
                Text(
                    stringResource(R.string.settings_credit_member_empty),
                    modifier = Modifier.fillMaxWidth(),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            }
        }
        if (additions.isNotEmpty()) {
            SettingsDivider(startInset = OkouListDefaults.DividerInset)
            val expansionState =
                stringResource(
                    if (expanded) UiR.string.okou_expanded else UiR.string.okou_collapsed,
                )
            Row(
                modifier =
                    Modifier.fillMaxWidth()
                        .settingsRowClickable(enabled = true, onClick = onToggleExpanded)
                        .semantics { stateDescription = expansionState }
                        .padding(OkouListDefaults.RowContentPadding),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    stringResource(R.string.settings_credit_member_additions_count, additions.size),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyLarge,
                    color = colors.onSurface,
                )
                OkouRowChevron(
                    Modifier.okouFoldTurn(expanded, degrees = 180f),
                    icon = UiR.drawable.okou_ic_expand_more,
                )
            }
            Column(Modifier.fillMaxWidth().okouAnimateContentSize()) {
                if (expanded) {
                    SettingsDivider(startInset = OkouListDefaults.DividerInset)
                    CreditAdditionRows(additions)
                }
            }
        }
    }
}

@Composable
internal fun CreditBalanceHeadline(balance: Number) {
    val typography = MaterialTheme.typography
    FlowRow(
        modifier = Modifier.semantics(mergeDescendants = true) {},
        itemVerticalAlignment = Alignment.Bottom,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            formatBalance(balance),
            style = typography.headlineSmall.copy(fontFeatureSettings = "tnum"),
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            stringResource(R.string.settings_credit_unit),
            Modifier.padding(bottom = 2.dp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = typography.bodyLarge,
        )
    }
}

@Composable
internal fun CreditSegmentBar(
    total: Double,
    segments: List<CreditBarSegment>,
    modifier: Modifier = Modifier,
) {
    val positive = segments.filter { it.credits > 0.0 }
    if (total <= 0.0 || positive.isEmpty()) return
    val weightSum = positive.sumOf { it.credits }
    if (weightSum <= 0.0) return
    Row(
        modifier = modifier.fillMaxWidth().height(8.dp).clearAndSetSemantics {},
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        positive.forEachIndexed { index, segment ->
            val shape =
                when {
                    positive.size == 1 -> CircleShape
                    index == 0 -> RoundedCornerShape(topStartPercent = 50, bottomStartPercent = 50)
                    index == positive.lastIndex ->
                        RoundedCornerShape(topEndPercent = 50, bottomEndPercent = 50)
                    else -> RectangleShape
                }
            Box(
                Modifier.weight((segment.credits / weightSum).toFloat().coerceAtLeast(0.01f))
                    .fillMaxHeight()
                    .background(segment.color, shape),
            )
        }
    }
}

@Composable
private fun AutoRechargeStatusRow(autoRecharge: WorkspaceAutoRechargeSummary) {
    val colors = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val stacked = settingsDetailsStacked()
    val paused =
        autoRecharge.disabledReason == WorkspaceAutoRechargeDisabledReason.CONSECUTIVE_FAILURES
    val statusText =
        stringResource(
            if (paused) R.string.settings_credit_auto_recharge_paused
            else R.string.settings_credit_auto_recharge_on,
        )
    val statusColor = if (paused) colors.error else LocalOkouColors.current.trailingValue
    val supporting =
        when {
            paused -> stringResource(R.string.settings_credit_auto_recharge_paused_detail)
            autoRecharge.amount != null && autoRecharge.threshold != null ->
                stringResource(
                    R.string.settings_credit_auto_recharge_rule,
                    formatBalance(autoRecharge.amount),
                    formatBalance(autoRecharge.threshold),
                )
            else -> null
        }

    Column(
        Modifier.fillMaxWidth().padding(OkouListDefaults.RowContentPadding).semantics(
            mergeDescendants = true,
        ) {},
        verticalArrangement = Arrangement.spacedBy(OkouSpace.two),
    ) {
        CreditLabelValue(
            stacked = stacked,
            verticalAlignment = Alignment.CenterVertically,
        ) { label, value, align ->
            Text(
                stringResource(R.string.settings_credit_auto_recharge),
                modifier = label,
                style = typography.bodyLarge,
                color = colors.onSurface,
            )
            Text(
                statusText,
                modifier = value,
                style = typography.bodyLarge,
                color = statusColor,
                textAlign = align,
            )
        }
        if (supporting != null) {
            Text(
                supporting,
                modifier = Modifier.fillMaxWidth(),
                style = typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                color = if (paused) colors.error else colors.onSurfaceVariant,
            )
        }
    }
}

/** One row per grant, separated like every other pair of rows in a card. */
@Composable
private fun CreditAdditionRows(additions: List<CreditAdditionRowData>) {
    val stacked = settingsDetailsStacked()
    additions.forEachIndexed { index, addition ->
        key(addition.id) {
            if (index > 0) SettingsDivider(startInset = OkouListDefaults.DividerInset)
            CreditAdditionItemRow(addition = addition, stacked = stacked)
        }
    }
}

@Composable
private fun CreditAdditionItemRow(addition: CreditAdditionRowData, stacked: Boolean) {
    val colors = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val createdText = creditDate(addition.createdAt)
    val expiryText =
        if (addition.neverExpires) {
            stringResource(R.string.settings_credit_grant_never_expires)
        } else {
            creditDate(addition.expiresAt)?.let {
                stringResource(R.string.settings_credit_grant_expires, it)
            }
        }
    val metaText =
        when {
            createdText != null && expiryText != null ->
                stringResource(R.string.settings_credit_grant_meta, createdText, expiryText)
            createdText != null -> createdText
            else -> expiryText
        }
    val addedText =
        stringResource(R.string.settings_credit_grant_amount, formatBalance(addition.amount))
    val leftText =
        stringResource(R.string.settings_credit_grant_left, formatBalance(addition.remaining))

    Column(
        Modifier.fillMaxWidth().padding(OkouListDefaults.RowContentPadding).semantics(
            mergeDescendants = true,
        ) {},
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        CreditLabelValue(stacked) { label, value, align ->
            Text(
                addition.label,
                modifier = label,
                style = typography.bodyLarge,
                color = colors.onSurface,
            )
            Text(
                addedText,
                modifier = value,
                style = typography.bodyLarge.copy(fontFeatureSettings = "tnum"),
                color = colors.onSurface,
                textAlign = align,
            )
        }
        val metaStyle = typography.bodySmall.copy(fontFeatureSettings = "tnum")
        CreditLabelValue(stacked) { label, value, align ->
            if (metaText != null || !stacked) {
                Text(
                    metaText.orEmpty(),
                    modifier = label,
                    style = metaStyle,
                    color = colors.onSurfaceVariant,
                )
            }
            Text(
                leftText,
                modifier = value,
                style = metaStyle,
                color = colors.onSurfaceVariant,
                textAlign = align,
            )
        }
        val overdraft = addition.overdraftApplied
        if (overdraft != null && overdraft > 0L) {
            Text(
                stringResource(R.string.settings_credit_grant_overdraft, formatBalance(overdraft)),
                modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                style = typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                color = colors.onSurfaceVariant,
            )
        }
    }
}

@Composable
internal fun MemberMonogramAvatar(
    memberId: String,
    displayName: String,
    email: String,
    modifier: Modifier = Modifier,
) {
    val dark = LocalOkouDarkMode.current
    val colors = MaterialTheme.colorScheme
    val background =
        remember(memberId, dark) { OkouCategoricalPalette.monogramColor(memberId, dark) }
    val foreground = OkouCategoricalPalette.foregroundColor(dark, colors)
    val initial = remember(displayName, email) { memberMonogramInitial(displayName, email) }
    OkouMonogramAvatar(
        initial = initial,
        size = OkouAvatarSize.account,
        contentColor = foreground,
        containerColor = background,
        modifier = modifier,
    )
}

@Composable
private fun BalanceCardContent(content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.padding(OkouSpace.lg),
        verticalArrangement = Arrangement.spacedBy(OkouSpace.md),
        content = content,
    )
}

@Composable
private fun BalanceCardSkeleton(visible: Boolean, member: Boolean = false) {
    val type = MaterialTheme.typography
    Box(Modifier.alpha(if (visible) 1f else 0f)) {
        SettingsGroup {
            BalanceCardContent {
                if (member) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(OkouSpace.md),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OkouSkeletonBlock(
                            Modifier.size(OkouAvatarSize.account),
                            cornerRadius = OkouAvatarSize.account / 2,
                        )
                        Column(verticalArrangement = Arrangement.spacedBy(OkouSpace.two)) {
                            OkouSkeletonLine(type.bodyLarge.lineHeight, Modifier.width(112.dp))
                            OkouSkeletonLine(type.bodySmall.lineHeight, Modifier.width(164.dp))
                        }
                    }
                }
                OkouSkeletonLine(type.headlineSmall.lineHeight, Modifier.width(128.dp))
                OkouSkeletonBlock(Modifier.fillMaxWidth().height(OkouSpace.sm))
                if (member) {
                    OkouSkeletonLine(type.bodySmall.lineHeight, Modifier.fillMaxWidth(.75f))
                } else {
                    val stacked = settingsDetailsStacked()
                    Column(verticalArrangement = Arrangement.spacedBy(OkouSpace.ten)) {
                        repeat(2) {
                            CreditLabelValue(stacked) { label, value, _ ->
                                Row(
                                    label,
                                    horizontalArrangement =
                                        Arrangement.spacedBy(if (stacked) 8.dp else 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    OkouSkeletonBlock(Modifier.size(10.dp))
                                    OkouSkeletonLine(
                                        type.bodyLarge.lineHeight,
                                        Modifier.width(112.dp),
                                    )
                                }
                                OkouSkeletonLine(
                                    type.bodyLarge.lineHeight,
                                    if (stacked) value.padding(start = 18.dp) else value,
                                    Modifier.width(56.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CreditReadState(state: SettingsRead<*>, waitingForWorkspace: Boolean) {
    if (state.initialFailure) {
        SettingsReadError()
    } else {
        BalanceCardSkeleton(
            visible =
                rememberContentPresentationSkeleton(
                    state.initialReadStartedAt,
                    preparing = waitingForWorkspace,
                ),
        )
    }
}

@StringRes
private fun workspaceBreakdownLabelRes(item: WorkspaceCreditBreakdownItem): Int =
    when (item.category) {
        WorkspaceBillingCategory.PLAN ->
            when (item.tier?.lowercase()) {
                "team" -> R.string.settings_credit_team_plan
                "pro" -> R.string.settings_credit_pro_plan
                else -> R.string.settings_credit_plan
            }
        WorkspaceBillingCategory.FREE -> R.string.settings_credit_free
        WorkspaceBillingCategory.PROMOTIONAL -> R.string.settings_credit_promotional
        WorkspaceBillingCategory.PAYASYOUGO -> R.string.settings_credit_top_up
    }

@StringRes
private fun workspaceBreakdownDescriptionRes(
    item: WorkspaceCreditBreakdownItem,
    workspaceTier: String,
): Int {
    val normalizedWorkspaceTier = workspaceTier.lowercase()
    return when (item.category) {
        WorkspaceBillingCategory.PLAN -> {
            val itemTier = item.tier?.lowercase()
            if (
                itemTier != null &&
                    normalizedWorkspaceTier.isNotEmpty() &&
                    itemTier != normalizedWorkspaceTier
            ) {
                R.string.settings_credit_desc_previous_plan
            } else {
                R.string.settings_credit_desc_current_plan
            }
        }
        WorkspaceBillingCategory.FREE -> R.string.settings_credit_desc_free_plan
        WorkspaceBillingCategory.PROMOTIONAL -> R.string.settings_credit_desc_promotional
        WorkspaceBillingCategory.PAYASYOUGO -> R.string.settings_credit_desc_pay_as_you_go
    }
}

@Composable
private fun creditDate(iso: String): String? {
    val instant = remember(iso) { Instant.parseOrNull(iso) } ?: return null
    return rememberShortDate(instant.toEpochMilliseconds())
}
