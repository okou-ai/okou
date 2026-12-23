package ai.okou.android.chat

import ai.okou.android.R
import ai.okou.android.SettingsDivider
import ai.okou.android.SettingsGroup
import ai.okou.android.SettingsRow
import ai.okou.android.SettingsSheet
import ai.okou.android.api.generated.SettledRunUsage
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.listsandrows.OkouListDefaults
import ai.okou.android.settings.CreditUsageDisplayEntry
import ai.okou.android.settings.CreditUsageDisplayLabel
import ai.okou.android.settings.CreditUsageManagedLabel
import ai.okou.android.settings.buildCreditUsageDisplayRows
import androidx.annotation.StringRes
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
        title = stringResource(R.string.conversation_credit_usage),
        onDismiss = onDismiss,
        fullScreenInShortWindow = true,
        titleFocus = titleFocus,
        keyboardReadingBody = true,
        modifier = Modifier.testTag("conversation_credit_usage_panel"),
    ) {
        LaunchedEffect(Unit) {
            if (inputMode.inputMode == InputMode.Keyboard) titleFocus.requestFocus()
        }
        SettingsGroup {
            SettingsRow(
                stringResource(R.string.conversation_total_credits),
                leading = null,
                value = formatRunCredits(usage.totalCredits),
            )
        }
        if (rows.isNotEmpty()) {
            SettingsGroup {
                rows.forEachIndexed { index, row ->
                    if (index > 0) SettingsDivider(startInset = OkouListDefaults.DividerInset)
                    SettingsRow(
                        when (val label = row.label) {
                            is CreditUsageLabel.Resource -> stringResource(label.id)
                            is CreditUsageLabel.Name -> label.value
                        },
                        leading = null,
                        value = formatRunCredits(row.credits),
                    )
                }
            }
        }
    }
}

internal sealed interface CreditUsageLabel {
    data class Resource(@StringRes val id: Int) : CreditUsageLabel

    data class Name(val value: String) : CreditUsageLabel
}

internal data class CreditUsageRow(val label: CreditUsageLabel, val credits: Long)

/** Match the Web UsageChip's grouping and order for the settled ledger's kinds. */
internal fun creditUsageRows(usage: SettledRunUsage): List<CreditUsageRow> {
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
    return buildCreditUsageDisplayRows(entries).map { row ->
        val label =
            when (val display = row.label) {
                is CreditUsageDisplayLabel.Name -> CreditUsageLabel.Name(display.value)
                is CreditUsageDisplayLabel.Managed ->
                    CreditUsageLabel.Resource(
                        when (display.label) {
                            CreditUsageManagedLabel.AppName -> UiR.string.app_name
                            CreditUsageManagedLabel.Avatar -> R.string.conversation_usage_avatar
                            CreditUsageManagedLabel.DataSearch ->
                                R.string.conversation_usage_data_search
                            CreditUsageManagedLabel.ImageRecognition ->
                                R.string.conversation_usage_image_recognition
                            CreditUsageManagedLabel.Translation ->
                                R.string.conversation_usage_translation
                            CreditUsageManagedLabel.Unspecified ->
                                R.string.conversation_usage_unspecified
                        },
                    )
            }
        CreditUsageRow(label, row.credits.roundToLong())
    }
}
