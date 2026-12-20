package ai.okou.android.settings

import ai.okou.android.LocalOkouDarkMode
import ai.okou.android.LocalSystemTimeFormatRevision
import ai.okou.android.OkouCategoricalPalette
import ai.okou.android.SettingsGroup
import ai.okou.android.SettingsIcon
import ai.okou.android.SettingsRow
import ai.okou.android.SettingsSection
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.settings.R
import ai.okou.android.okouAnimateContentSize
import ai.okou.android.rememberContentPresentationSkeleton
import ai.okou.android.rememberReducedMotion
import ai.okou.android.rememberSystemTimeFormatRevision
import ai.okou.android.rememberSystemTimeFormatRevisionState
import ai.okou.android.settingsDetailsStacked
import ai.okou.android.settingsRowRipple
import ai.okou.android.state.SettingsDestination
import ai.okou.android.updateFocusOutline
import android.text.format.DateFormat as AndroidDateFormat
import androidx.annotation.StringRes
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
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
private fun ProvideSystemTimeFormatRevision(content: @Composable () -> Unit) {
    if (LocalSystemTimeFormatRevision.current != null) {
        content()
    } else {
        val timeFormatRevision = rememberSystemTimeFormatRevisionState()
        CompositionLocalProvider(
            LocalSystemTimeFormatRevision provides timeFormatRevision,
            content = content,
        )
    }
}

@Composable
internal fun CreditBalance(
    workspace: String,
    state: CreditBalanceState,
    waitingForWorkspace: Boolean,
    onOpenMemberBalances: () -> Unit,
    onOpenCreditUsage: () -> Unit,
    rowFocusModifier: (SettingsDestination) -> Modifier = { Modifier },
    nowMillis: () -> Long = System::currentTimeMillis,
) {
    val member = state.usagePack.value
    val shared = state.workspaceCredits.value
    val dark = LocalOkouDarkMode.current
    val currentTime = nowMillis()

    ProvideSystemTimeFormatRevision {
        SettingsDetailStatus(stringResource(R.string.settings_credit_scope, workspace))

        SettingsSection(stringResource(R.string.settings_credit_member)) {
            if (member != null) {
                PersonalUsagePackCard(
                    member = member,
                    dark = dark,
                    nowMillis = currentTime,
                    showMemberBalances = state.showMemberCreditBalances,
                    onOpenMemberBalances = onOpenMemberBalances,
                    rowFocusModifier = rowFocusModifier,
                )
            } else {
                CreditReadState(state.usagePack, waitingForWorkspace)
            }
        }

        if (state.showWorkspaceCredits) {
            SettingsSection(stringResource(R.string.settings_credit_workspace)) {
                if (shared != null) {
                    WorkspaceBalanceCard(
                        summary = shared,
                        dark = dark,
                        nowMillis = currentTime,
                    )
                } else {
                    CreditReadState(state.workspaceCredits, waitingForWorkspace)
                }
            }
        }

        SettingsGroup {
            SettingsRow(
                title = stringResource(R.string.settings_credit_usage),
                leading = { SettingsIcon(UiR.drawable.okou_ic_history) },
                modifier = rowFocusModifier(SettingsDestination.CreditUsage),
                onClick = onOpenCreditUsage,
            )
        }
    }
}

@Composable
internal fun MemberCreditBalancesPage(
    workspace: String,
    state: CreditBalanceState,
    waitingForWorkspace: Boolean,
    nowMillis: () -> Long = System::currentTimeMillis,
) {
    val members = state.orgMembers.value
    val memberCredits = state.memberCredits.value
    val dark = LocalOkouDarkMode.current
    val currentTime = nowMillis()

    ProvideSystemTimeFormatRevision {
        SettingsDetailStatus(
            stringResource(R.string.settings_credit_member_balances_scope, workspace),
        )

        when {
            state.orgMembers.initialFailure || state.memberCredits.initialFailure ->
                SettingsReadError()
            members == null || memberCredits == null -> {
                val startedAt =
                    state.orgMembers.initialReadStartedAt
                        ?: state.memberCredits.initialReadStartedAt
                val showSkeleton =
                    rememberContentPresentationSkeleton(
                        startedAt,
                        preparing = waitingForWorkspace || startedAt == null,
                    )
                repeat(2) { SettingsPlaceholder(visible = showSkeleton) }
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
}

@Composable
private fun PersonalUsagePackCard(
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

    SettingsGroup {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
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
                                formatShortDate(it),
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
                                formatShortDate(it),
                            )
                        },
                    value = formatBalance(member.bonusCredits),
                )
            }
        }
        if (additions.isNotEmpty()) {
            HorizontalDivider()
            CreditAdditionsSection(additions = additions, showHeading = true)
        }
        if (showMemberBalances) {
            HorizontalDivider()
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
private fun WorkspaceBalanceCard(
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

    SettingsGroup {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            CreditBalanceHeadline(balance = summary.credits)
            CreditSegmentBar(total = summary.credits, segments = segments)
            if (breakdown.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    breakdown.forEach { item ->
                        CreditBreakdownRow(
                            dotColor = creditBalanceCategoryColor(item.category, item.tier, dark),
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
            HorizontalDivider()
            AutoRechargeStatusRow(autoRecharge = visibleAutoRecharge)
        }
        if (additions.isNotEmpty()) {
            HorizontalDivider()
            CreditAdditionsSection(additions = additions, showHeading = true)
        }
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
    val stacked = settingsDetailsStacked()
    val reducedMotion = rememberReducedMotion()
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
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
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
                            style = MaterialTheme.typography.bodyMedium,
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
                    style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                    color = colors.onSurfaceVariant,
                )
            } else {
                Text(
                    stringResource(R.string.settings_credit_member_empty),
                    modifier = Modifier.fillMaxWidth(),
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant,
                )
            }
        }
        if (additions.isNotEmpty()) {
            HorizontalDivider()
            val chevronRotation by
                animateFloatAsState(
                    targetValue = if (expanded) 180f else 0f,
                    label = "MemberCreditAdditionsChevron",
                )
            val shape = RoundedCornerShape(12.dp)
            val expansionState =
                stringResource(
                    if (expanded) R.string.settings_credit_additions_expanded
                    else R.string.settings_credit_additions_collapsed,
                )
            Row(
                modifier =
                    Modifier.fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clip(shape)
                        .updateFocusOutline(shape, colors.onSurface, keyboardOnly = true)
                        .clickable(
                            interactionSource = null,
                            indication = settingsRowRipple,
                            role = Role.Button,
                            onClick = onToggleExpanded,
                        )
                        .semantics { stateDescription = expansionState }
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    stringResource(R.string.settings_credit_member_additions_count, additions.size),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    color = colors.onSurface,
                )
                Icon(
                    painterResource(UiR.drawable.okou_ic_expand_more),
                    contentDescription = null,
                    modifier =
                        Modifier.rotate(
                            if (reducedMotion) (if (expanded) 180f else 0f) else chevronRotation,
                        ),
                    tint = colors.onSurfaceVariant,
                )
            }
            Column(Modifier.fillMaxWidth().okouAnimateContentSize()) {
                if (expanded) {
                    HorizontalDivider()
                    CreditAdditionsSection(
                        additions = additions,
                        showHeading = false,
                        stackedOverride = stacked,
                    )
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
            style = typography.bodyMedium,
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
                    positive.size == 1 -> RoundedCornerShape(999.dp)
                    index == 0 -> RoundedCornerShape(topStart = 999.dp, bottomStart = 999.dp)
                    index == positive.lastIndex ->
                        RoundedCornerShape(topEnd = 999.dp, bottomEnd = 999.dp)
                    else -> RoundedCornerShape(0.dp)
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
private fun CreditBreakdownRow(
    dotColor: Color,
    label: String,
    supporting: String?,
    value: String,
) {
    val colors = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val stacked = settingsDetailsStacked()
    val valueStyle =
        typography.bodyMedium.copy(fontWeight = FontWeight.Medium, fontFeatureSettings = "tnum")

    if (stacked) {
        Column(
            Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(Modifier.size(10.dp).background(dotColor, CircleShape))
                Text(
                    label,
                    modifier = Modifier.weight(1f),
                    style = typography.bodyMedium,
                    color = colors.onSurface,
                )
            }
            if (supporting != null) {
                Text(
                    supporting,
                    modifier = Modifier.fillMaxWidth().padding(start = 18.dp),
                    style = typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                    color = colors.onSurfaceVariant,
                )
            }
            Text(
                value,
                modifier = Modifier.fillMaxWidth().padding(start = 18.dp),
                style = valueStyle,
                color = colors.onSurface,
            )
        }
    } else {
        Row(
            Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                Modifier.weight(1f),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(Modifier.padding(top = 5.dp).size(10.dp).background(dotColor, CircleShape))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        label,
                        modifier = Modifier.fillMaxWidth(),
                        style = typography.bodyMedium,
                        color = colors.onSurface,
                    )
                    if (supporting != null) {
                        Text(
                            supporting,
                            modifier = Modifier.fillMaxWidth(),
                            style = typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                            color = colors.onSurfaceVariant,
                        )
                    }
                }
            }
            Text(
                value,
                style = valueStyle,
                color = colors.onSurface,
                textAlign = TextAlign.End,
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
    val statusColor = if (paused) colors.error else colors.onSurface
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
        Modifier.fillMaxWidth().padding(16.dp).semantics(mergeDescendants = true) {},
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (stacked) {
            Text(
                stringResource(R.string.settings_credit_auto_recharge),
                modifier = Modifier.fillMaxWidth(),
                style = typography.bodyMedium,
                color = colors.onSurface,
            )
            Text(
                statusText,
                modifier = Modifier.fillMaxWidth(),
                style = typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = statusColor,
            )
        } else {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    stringResource(R.string.settings_credit_auto_recharge),
                    modifier = Modifier.weight(1f),
                    style = typography.bodyMedium,
                    color = colors.onSurface,
                )
                Text(
                    statusText,
                    style = typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    color = statusColor,
                    textAlign = TextAlign.End,
                )
            }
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

@Composable
private fun CreditAdditionsSection(
    additions: List<CreditAdditionRowData>,
    showHeading: Boolean,
    stackedOverride: Boolean? = null,
) {
    val colors = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val stacked = stackedOverride ?: settingsDetailsStacked()
    Column(
        Modifier.fillMaxWidth().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (showHeading) {
            Text(
                stringResource(R.string.settings_credit_additions),
                modifier = Modifier.fillMaxWidth(),
                style = typography.titleSmall,
                color = colors.onSurfaceVariant,
            )
        }
        additions.forEachIndexed { index, addition ->
            key(addition.id) {
                if (index > 0) {
                    HorizontalDivider(color = colors.outlineVariant)
                }
                CreditAdditionItemRow(addition = addition, stacked = stacked)
            }
        }
    }
}

@Composable
private fun CreditAdditionItemRow(addition: CreditAdditionRowData, stacked: Boolean) {
    val colors = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val createdText = formatShortDate(addition.createdAt)
    val expiryText =
        if (addition.neverExpires) {
            stringResource(R.string.settings_credit_grant_never_expires)
        } else {
            formatShortDate(addition.expiresAt)?.let {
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
        Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        if (stacked) {
            Text(
                addition.label,
                modifier = Modifier.fillMaxWidth(),
                style = typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = colors.onSurface,
            )
            Text(
                addedText,
                modifier = Modifier.fillMaxWidth(),
                style =
                    typography.bodyMedium.copy(
                        fontWeight = FontWeight.Medium,
                        fontFeatureSettings = "tnum",
                    ),
                color = colors.onSurface,
            )
            if (metaText != null) {
                Text(
                    metaText,
                    modifier = Modifier.fillMaxWidth(),
                    style = typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                    color = colors.onSurfaceVariant,
                )
            }
            Text(
                leftText,
                modifier = Modifier.fillMaxWidth(),
                style = typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                color = colors.onSurfaceVariant,
            )
        } else {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.Top,
            ) {
                Text(
                    addition.label,
                    modifier = Modifier.weight(1f),
                    style = typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    color = colors.onSurface,
                )
                Text(
                    addedText,
                    style =
                        typography.bodyMedium.copy(
                            fontWeight = FontWeight.Medium,
                            fontFeatureSettings = "tnum",
                        ),
                    color = colors.onSurface,
                    textAlign = TextAlign.End,
                )
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.Top,
            ) {
                Text(
                    metaText.orEmpty(),
                    modifier = Modifier.weight(1f),
                    style = typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                    color = colors.onSurfaceVariant,
                )
                Text(
                    leftText,
                    style = typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                    color = colors.onSurfaceVariant,
                    textAlign = TextAlign.End,
                )
            }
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
    val background = remember(memberId, dark) { memberMonogramColor(memberId, dark) }
    val foreground = OkouCategoricalPalette.foregroundColor(dark, colors)
    val initial = remember(displayName, email) { memberMonogramInitial(displayName, email) }
    val avatarSize = 40.dp
    val fontSize = with(LocalDensity.current) { (avatarSize * 0.45f).toSp() }
    Box(
        modifier =
            modifier
                .size(avatarSize)
                .clip(CircleShape)
                .background(background)
                .clearAndSetSemantics {},
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = initial,
            color = foreground,
            fontSize = fontSize,
            lineHeight = fontSize,
            fontWeight = FontWeight.Medium,
            letterSpacing = 0.sp,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
private fun CreditReadState(state: SettingsRead<*>, waitingForWorkspace: Boolean) {
    if (state.initialFailure) {
        SettingsReadError()
    } else {
        SettingsPlaceholder(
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
internal fun formatShortDate(iso: String): String? {
    val instant = remember(iso) { parseIsoInstantOrNull(iso) } ?: return null
    return formatShortDate(instant)
}

@Composable
internal fun formatShortDate(instant: Instant): String {
    val locale = LocalLocale.current.platformLocale
    val revision = rememberSystemTimeFormatRevision()
    return remember(instant, locale, revision) {
        formatShortDateValue(instant.toEpochMilliseconds(), locale, TimeZone.getDefault())
    }
}

private fun formatShortDateValue(epochMillis: Long, locale: Locale, zone: TimeZone): String {
    val pattern = AndroidDateFormat.getBestDateTimePattern(locale, "yMMMd")
    return SimpleDateFormat(pattern, locale).apply { timeZone = zone }.format(Date(epochMillis))
}
