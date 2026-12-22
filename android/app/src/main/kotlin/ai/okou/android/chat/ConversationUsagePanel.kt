package ai.okou.android.chat

import ai.okou.android.SettingsDetailRow
import ai.okou.android.SettingsSheet
import ai.okou.android.api.generated.SettledRunUsage
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.settings.CreditUsageDisplayEntry
import ai.okou.android.settings.CreditUsageDisplayRow
import ai.okou.android.settings.buildCreditUsageDisplayRows
import ai.okou.android.settings.resolveCreditUsageDisplayLabel
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import java.text.NumberFormat
import kotlin.math.roundToLong

@Composable
internal fun formatRunCredits(credits: Long): String {
    val locale = LocalLocale.current.platformLocale
    val format = remember(locale) { NumberFormat.getIntegerInstance(locale) }
    return remember(credits, format) { format.format(credits) }
}

@Composable
internal fun ConversationUsagePanel(usage: SettledRunUsage, onDismiss: () -> Unit) {
    val rows = remember(usage) { creditUsageRows(usage) }
    val inputMode = LocalInputModeManager.current
    val titleFocus = remember { FocusRequester() }
    SettingsSheet(
        title = stringResource(UiR.string.okou_credit_usage),
        onDismiss = onDismiss,
        fullScreenInShortWindow = true,
        titleFocus = titleFocus,
        keyboardReadingBody = true,
        modifier = Modifier.testTag("conversation_credit_usage_panel"),
    ) {
        LaunchedEffect(Unit) {
            if (inputMode.inputMode == InputMode.Keyboard) titleFocus.requestFocus()
        }
        SettingsDetailRow(
            stringResource(UiR.string.okou_total_credits),
            formatRunCredits(usage.totalCredits),
        )
        if (rows.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                rows.forEach { row ->
                    SettingsDetailRow(
                        resolveCreditUsageDisplayLabel(row.label),
                        formatRunCredits(row.credits.roundToLong()),
                    )
                }
            }
        }
    }
}

/** Match the Web UsageChip's grouping and order for the settled ledger's kinds. */
internal fun creditUsageRows(usage: SettledRunUsage): List<CreditUsageDisplayRow> {
    val entries =
        usage.breakdown.flatMap { kind ->
            kind.providers.map { entry ->
                CreditUsageDisplayEntry(
                    kind = kind.kind,
                    provider = entry.provider,
                    displayName = entry.displayName,
                    credits = entry.credits.toDouble(),
                )
            }
        }
    return buildCreditUsageDisplayRows(entries)
}
