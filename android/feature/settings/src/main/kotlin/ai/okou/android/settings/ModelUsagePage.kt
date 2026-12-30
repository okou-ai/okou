package ai.okou.android.settings

import ai.okou.android.LocalOkouDarkMode
import ai.okou.android.OkouSkeletonBlock
import ai.okou.android.OkouSkeletonLine
import ai.okou.android.SettingsDivider
import ai.okou.android.SettingsGroup
import ai.okou.android.SettingsRowPlaceholder
import ai.okou.android.SettingsSection
import ai.okou.android.WorkspaceFilterRow
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.listsandrows.OkouListDefaults
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.feature.settings.R
import ai.okou.android.rememberContentPresentationSkeleton
import ai.okou.android.rememberDestinationActivated
import ai.okou.android.rememberDestinationResumed
import ai.okou.android.settingsDetailsStacked
import ai.okou.android.settingsRowRipple
import ai.okou.android.updateFocusOutline
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@get:StringRes
val ModelUsageRange.labelRes: Int
    get() =
        when (this) {
            ModelUsageRange.Today -> UiR.string.artifact_today
            ModelUsageRange.Yesterday -> UiR.string.artifact_yesterday
            ModelUsageRange.Last24Hours -> R.string.settings_model_usage_range_24h
            ModelUsageRange.Last7Days -> R.string.settings_model_usage_range_7d
            ModelUsageRange.BillingPeriod -> R.string.settings_model_usage_range_billing_period
        }

@Composable
fun ColumnScope.ModelUsagePage(
    workspaceName: String,
    model: ModelUsageSettings?,
    timezone: String,
    startupReadFailed: Boolean = false,
    state: ModelUsageState =
        model?.state?.collectAsStateWithLifecycle()?.value ?: remember { ModelUsageState() },
) {
    val activated = rememberDestinationActivated(model)
    val active = rememberDestinationResumed()
    if (activated && model != null) {
        DisposableEffect(model) { onDispose { model.hide() } }
        DisposableEffect(model, active) {
            if (active) {
                model.show(timezone = timezone, foreground = true)
            } else {
                model.setForeground(false)
            }
            onDispose { model.setForeground(false) }
        }
        LaunchedEffect(model, timezone) { model.setTimezone(timezone) }
    }
    ModelUsageContent(
        workspaceName = workspaceName,
        state = state,
        waitingForAccess = model == null,
        startupReadFailed = startupReadFailed,
        onSelectRange = { model?.selectRange(it) },
    )
}

@Composable
internal fun ColumnScope.ModelUsageContent(
    workspaceName: String,
    state: ModelUsageState,
    waitingForAccess: Boolean = false,
    startupReadFailed: Boolean = false,
    onSelectRange: (ModelUsageRange) -> Unit,
) {
    SettingsDetailStatus(stringResource(R.string.settings_model_usage_scope, workspaceName))
    WorkspaceFilterRow(
        options = ModelUsageRange.entries,
        selected = state.selectedRange,
        role = Role.RadioButton,
        label = { stringResource(it.labelRes) },
        modifier = Modifier.fillMaxWidth(),
        enabled = !waitingForAccess,
        ground = LocalOkouColors.current.groupedBackground,
        onSelect = onSelectRange,
    )

    val usage = state.data.value
    when {
        usage == null && (startupReadFailed || state.data.unavailable) -> SettingsReadError()
        usage == null -> {
            val showSkeleton =
                rememberContentPresentationSkeleton(
                    state.data.initialReadStartedAt,
                    preparing = waitingForAccess,
                )
            ModelUsageSkeleton(visible = showSkeleton)
        }
        else -> {
            val locale = LocalLocale.current.platformLocale
            val formats = remember(locale) { ModelUsageNumberFormats(locale) }
            val dark = LocalOkouDarkMode.current
            val series = remember(usage.models, dark) { buildModelSeries(usage.models, dark) }
            var selectedBucketKey by
                remember(state.selectedRange, state.timezone) { mutableStateOf<String?>(null) }
            var highlightedModelKey by
                remember(state.selectedRange, state.timezone) { mutableStateOf<String?>(null) }
            val selectedBucketIndex = selectedBucketKey?.let { key ->
                usage.buckets.indexOfFirst { it.bucketKey == key }.takeIf { it >= 0 }
            }
            val activeHighlightedModelKey = highlightedModelKey?.takeIf { key ->
                usage.models.any { it.modelKey == key }
            }

            val noBillingPeriod =
                state.selectedRange == ModelUsageRange.BillingPeriod && usage.period == null
            val hasUsage =
                !noBillingPeriod &&
                    usage.totals.totalTokens > 0.0 &&
                    usage.buckets.isNotEmpty() &&
                    series.isNotEmpty()

            SettingsGroup {
                ModelUsageSummaryHeader(totals = usage.totals, formats = formats)
                SettingsDivider(startInset = OkouListDefaults.DividerInset)
                Box(Modifier.fillMaxWidth().padding(16.dp)) {
                    when {
                        noBillingPeriod -> {
                            Text(
                                stringResource(R.string.settings_model_usage_empty_billing_period),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        !hasUsage -> {
                            Text(
                                stringResource(R.string.settings_model_usage_empty_range),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        else -> {
                            ModelUsageChart(
                                rangeLabel = stringResource(state.selectedRange.labelRes),
                                totalTokens = usage.totals.totalTokens,
                                buckets = usage.buckets,
                                series = series,
                                formats = formats,
                                selectedBucketIndex = selectedBucketIndex,
                                highlightedModelKey = activeHighlightedModelKey,
                                onSelectBucket = { idx ->
                                    selectedBucketKey = idx?.let {
                                        usage.buckets.getOrNull(it)?.bucketKey
                                    }
                                },
                            )
                        }
                    }
                }
            }

            if (hasUsage) {
                SettingsSection(stringResource(R.string.settings_model_usage_by_model)) {
                    SettingsGroup {
                        val dividerInset =
                            if (settingsDetailsStacked()) OkouListDefaults.DividerInset
                            else OkouListDefaults.RowEdge + UsageDotSize + UsageDotGap
                        series.forEachIndexed { index, entry ->
                            key(entry.model.modelKey) {
                                if (index > 0) SettingsDivider(startInset = dividerInset)
                                val isHighlighted =
                                    activeHighlightedModelKey == entry.model.modelKey
                                ModelUsageModelRow(
                                    item = entry.model,
                                    dotColor = entry.color,
                                    highlighted = isHighlighted,
                                    formats = formats,
                                    onClick = {
                                        highlightedModelKey =
                                            if (isHighlighted) null else entry.model.modelKey
                                    },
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
private fun ModelUsageSummaryHeader(totals: ModelUsageTotals, formats: ModelUsageNumberFormats) {
    val stacked = settingsDetailsStacked()
    val totalValue = formats.tokenCount(totals.totalTokens)
    val breakdown =
        stringResource(
            R.string.settings_model_usage_breakdown,
            formats.tokenCount(totals.inputTokens),
            formats.tokenCount(totals.outputTokens),
            formats.tokenCount(totals.cacheTokens()),
        )
    val cacheRate = totals.cacheHitRate()
    val cacheRateValue = formats.cacheHitRate(cacheRate)
    val cacheSummary =
        if (cacheRate != null) {
            stringResource(
                R.string.settings_model_usage_cache_summary,
                formats.tokenCount(totals.cacheReadTokens),
                formats.tokenCount(totals.totalInputTokens()),
            )
        } else null

    if (stacked) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            UsageMetricBlock(
                label = stringResource(R.string.settings_model_usage_total_tokens),
                value = totalValue,
                supporting = breakdown,
                modifier = Modifier.fillMaxWidth(),
            )
            UsageMetricBlock(
                label = stringResource(R.string.settings_model_usage_cache_hit_rate),
                value = cacheRateValue,
                supporting = cacheSummary,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    } else {
        Row(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.Top,
        ) {
            UsageMetricBlock(
                label = stringResource(R.string.settings_model_usage_total_tokens),
                value = totalValue,
                supporting = breakdown,
                modifier = Modifier.weight(1f),
            )
            UsageMetricBlock(
                label = stringResource(R.string.settings_model_usage_cache_hit_rate),
                value = cacheRateValue,
                supporting = cacheSummary,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun UsageMetricBlock(
    label: String,
    value: String,
    supporting: String?,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier = modifier.semantics(mergeDescendants = true) {},
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            label,
            modifier = Modifier.fillMaxWidth(),
            style = MaterialTheme.typography.labelMedium,
            color = colors.onSurfaceVariant,
        )
        Text(
            value,
            modifier = Modifier.fillMaxWidth(),
            style =
                MaterialTheme.typography.headlineSmall.copy(
                    fontWeight = FontWeight.Medium,
                    fontFeatureSettings = "tnum",
                ),
            color = colors.onSurface,
        )
        if (supporting != null) {
            Text(
                supporting,
                modifier = Modifier.fillMaxWidth(),
                style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                color = colors.onSurfaceVariant,
            )
        }
    }
}

/** A model's colour dot and its gap to the name: the rows' divider starts on the names' edge. */
private val UsageDotSize = 10.dp
private val UsageDotGap = 12.dp

@Composable
private fun ModelUsageModelRow(
    item: ModelUsageModelSummary,
    dotColor: Color,
    highlighted: Boolean,
    formats: ModelUsageNumberFormats,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val stacked = settingsDetailsStacked()
    val shape = RoundedCornerShape(12.dp)
    val totalText = formats.tokenCount(item.totalTokens)
    val breakdownText =
        stringResource(
            R.string.settings_model_usage_breakdown,
            formats.tokenCount(item.inputTokens),
            formats.tokenCount(item.outputTokens),
            formats.tokenCount(item.cacheTokens()),
        )
    val cacheShortText =
        stringResource(
            R.string.settings_model_usage_cache_short,
            formats.cacheHitRate(item.cacheHitRate()),
        )
    val rowModifier =
        Modifier.fillMaxWidth()
            .updateFocusOutline(shape, colors.onSurface)
            // The web's selected state layer, visible on the white grouped row in both themes.
            .then(
                if (highlighted) {
                    Modifier.background(LocalOkouColors.current.tokens.stateSelected)
                } else Modifier,
            )
            .semantics(mergeDescendants = true) { selected = highlighted }
            .clickable(
                interactionSource = null,
                indication = settingsRowRipple,
                role = Role.Button,
                onClick = onClick,
            )
            .heightIn(min = 56.dp)
            .padding(horizontal = 16.dp, vertical = 12.dp)

    if (stacked) {
        Column(rowModifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(Modifier.size(UsageDotSize).background(dotColor, CircleShape))
                Text(
                    item.label,
                    modifier = Modifier.weight(1f),
                    style =
                        MaterialTheme.typography.bodyLarge.copy(
                            fontWeight = if (highlighted) FontWeight.Medium else FontWeight.Normal,
                        ),
                    color = colors.onSurface,
                )
            }
            Text(
                "$totalText · $cacheShortText",
                modifier = Modifier.fillMaxWidth(),
                style =
                    MaterialTheme.typography.bodyMedium.copy(
                        fontWeight = FontWeight.Medium,
                        fontFeatureSettings = "tnum",
                    ),
                color = colors.onSurface,
            )
            Text(
                breakdownText,
                modifier = Modifier.fillMaxWidth(),
                style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                color = colors.onSurfaceVariant,
            )
        }
    } else {
        Row(
            rowModifier,
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(UsageDotGap),
        ) {
            Box(Modifier.size(UsageDotSize).background(dotColor, CircleShape))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    item.label,
                    modifier = Modifier.fillMaxWidth(),
                    style =
                        MaterialTheme.typography.bodyLarge.copy(
                            fontWeight = if (highlighted) FontWeight.Medium else FontWeight.Normal,
                        ),
                    color = colors.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    breakdownText,
                    modifier = Modifier.fillMaxWidth(),
                    style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                    color = colors.onSurfaceVariant,
                )
            }
            Column(
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    totalText,
                    style =
                        MaterialTheme.typography.bodyLarge.copy(
                            fontWeight = FontWeight.Medium,
                            fontFeatureSettings = "tnum",
                        ),
                    color = colors.onSurface,
                )
                Text(
                    cacheShortText,
                    style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                    color = colors.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun ModelUsageSkeleton(visible: Boolean) {
    val stacked = settingsDetailsStacked()
    val loadingLabel = stringResource(R.string.settings_refreshing_model_usage)
    val semantics =
        if (visible) Modifier.semantics { contentDescription = loadingLabel } else Modifier
    Column(
        Modifier.alpha(if (visible) 1f else 0f).then(semantics),
        verticalArrangement = Arrangement.spacedBy(24.dp),
    ) {
        SettingsGroup {
            if (stacked) {
                Column(
                    Modifier.fillMaxWidth().padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    UsageMetricSkeletonBlock(
                        valueWidth = 104.dp,
                        supportingWidth = 132.dp,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    UsageMetricSkeletonBlock(
                        valueWidth = 72.dp,
                        supportingWidth = 110.dp,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            } else {
                Row(
                    Modifier.fillMaxWidth().padding(16.dp),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    UsageMetricSkeletonBlock(
                        valueWidth = 104.dp,
                        supportingWidth = 132.dp,
                        modifier = Modifier.weight(1f),
                    )
                    UsageMetricSkeletonBlock(
                        valueWidth = 72.dp,
                        supportingWidth = 110.dp,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            SettingsDivider(startInset = OkouListDefaults.DividerInset)
            Box(Modifier.fillMaxWidth().padding(16.dp)) {
                OkouSkeletonBlock(
                    Modifier.fillMaxWidth().height(200.dp),
                    cornerRadius = OkouRadius.control,
                )
            }
        }
        SettingsGroup { SettingsRowPlaceholder() }
    }
}

@Composable
private fun UsageMetricSkeletonBlock(
    valueWidth: Dp,
    supportingWidth: Dp,
    modifier: Modifier = Modifier,
) {
    val typography = MaterialTheme.typography
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        OkouSkeletonLine(typography.labelMedium.lineHeight, barModifier = Modifier.width(84.dp))
        OkouSkeletonLine(
            typography.headlineSmall.lineHeight,
            barModifier = Modifier.width(valueWidth),
        )
        OkouSkeletonLine(
            typography.bodySmall.lineHeight,
            barModifier = Modifier.width(supportingWidth),
        )
    }
}
