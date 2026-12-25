package ai.okou.android.chat

import ai.okou.android.api.generated.SettledRunUsage
import ai.okou.android.connectors.ConnectorEntry
import ai.okou.android.connectors.ConnectorUiState
import ai.okou.android.settings.CreditUsageDisplayEntry
import ai.okou.android.settings.CreditUsageDisplayRow
import ai.okou.android.settings.DefaultModelOptions
import ai.okou.android.settings.buildCreditUsageDisplayRows
import ai.okou.android.settings.resolveCreditUsageDisplayLabel
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.math.roundToLong
import kotlinx.coroutines.flow.StateFlow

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

@Composable
internal fun workspaceConversationUsageRows(usage: SettledRunUsage): List<ConversationUsageRow> {
    val rows = remember(usage) { creditUsageRows(usage) }
    return rows.map { row ->
        ConversationUsageRow(
            key = row.key,
            label = resolveCreditUsageDisplayLabel(row.label),
            credits = row.credits.roundToLong(),
        )
    }
}

internal fun DefaultModelOptions?.toModelLabelMap(): Map<String, String> =
    this?.choices?.associate { it.id to it.label }.orEmpty()

internal fun workflowRecapConnectorNames(
    catalog: StateFlow<ConnectorUiState>?,
): WorkflowRecapConnectorNames? =
    catalog?.let { flow ->
        WorkflowRecapConnectorNames {
            val state = key(flow) { flow.collectAsStateWithLifecycle().value }
            remember(state) {
                buildMap {
                    // Recaps identify public services by slug. A custom connector can share a slug.
                    fun record(entry: ConnectorEntry) {
                        if (!entry.isCustom && entry.name.isNotBlank()) {
                            put(entry.slug, entry.name)
                        }
                    }
                    state.selectedPreview?.let(::record)
                    state.connected?.data?.values?.forEach { record(it.entry) }
                    state.browse?.data?.entries?.forEach(::record)
                    state.matches?.entries?.data?.entries?.forEach(::record)
                    state.detail?.data?.entry?.let(::record)
                }
            }
        }
    }
