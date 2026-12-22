package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.connectors.ConnectorEntry
import ai.okou.android.connectors.ConnectorUiState
import ai.okou.android.core.ui.R as UiR
import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.StateFlow

internal val LocalWorkflowRecapCatalog =
    staticCompositionLocalOf<StateFlow<ConnectorUiState>?> { null }

@Composable
private fun recapConnectorNames(slugs: List<String>): Map<String, String> {
    if (slugs.isEmpty()) return emptyMap()
    val catalog = LocalWorkflowRecapCatalog.current
    val state = key(catalog) { catalog?.collectAsStateWithLifecycle()?.value }
    return remember(slugs, state) {
        val names = slugs.associateWithTo(mutableMapOf(), ::connectorLabel)
        // Recaps identify public services by slug. A custom connector can use the same slug.
        fun useName(entry: ConnectorEntry) {
            if (!entry.isCustom && entry.slug in names && entry.name.isNotBlank()) {
                names[entry.slug] = entry.name
            }
        }
        state?.selectedPreview?.let(::useName)
        state?.connected?.data?.values?.forEach { useName(it.entry) }
        state?.browse?.data?.entries?.forEach(::useName)
        state?.matches?.entries?.data?.entries?.forEach(::useName)
        state?.detail?.data?.entry?.let(::useName)
        names
    }
}

@Composable
internal fun WorkflowRecapCard(
    recap: HistoryWorkflowRecap,
    messageId: String,
    links: ConversationLinkActions?,
) {
    val key = triggerFocusKey(messageId)
    val link = recap.workflowId?.let { ConversationLink.Workflow(it) }
    val open: (() -> Unit)? =
        if (link != null && links != null && links.canOpen(link) && links.canOpenTrigger(link)) {
            { links.open(link, key) }
        } else null
    val focus = remember(key) { FocusRequester() }
    if (links?.restoreKey == key) {
        val input = LocalInputModeManager.current
        LaunchedWhenInteractive(key) {
            if (input.inputMode == InputMode.Touch || focus.requestFocus()) links.restored()
        }
    }
    ConversationResourceCard(
        modifier = Modifier.fillMaxWidth().conversationFrame(),
        contentModifier = Modifier.focusRequester(focus),
        onClick = open,
        headerOnly = true,
    ) { header ->
        Column {
            ConversationResourceCardHeader(
                leading = {
                    Icon(
                        painterResource(workflowIcon(recap.icon)),
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                    )
                },
                trailing = {
                    if (open != null)
                        ConversationResourceCardTrailingIcon(UiR.drawable.okou_ic_chevron_right)
                },
                modifier = if (links != null) header else Modifier,
            ) {
                ConversationResourceCardTitle(recap.title)
                recap.subtitle?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Column(
                Modifier.padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                val names = recapConnectorNames(recap.connectors)
                if (names.isNotEmpty()) RecapLabels(names.values.toList())
                for ((index, step) in recap.steps.withIndex()) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            "${index + 1}.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Column(
                            Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                step.title,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            val connectors = step.connectors
                            if (!connectors.isNullOrEmpty()) {
                                RecapLabels(connectors.map(names::getValue), compact = true)
                            }
                            step.description?.let {
                                Text(
                                    it,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
                if (recap.outputs.isNotEmpty()) {
                    HorizontalDivider()
                    RecapLabels(recap.outputs, outputs = true)
                }
            }
        }
    }
}

@Composable
private fun RecapLabels(values: List<String>, compact: Boolean = false, outputs: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        for (value in values) {
            Surface(
                shape = MaterialTheme.shapes.small,
                color = colors.surfaceContainerHigh,
                contentColor = colors.onSurface,
            ) {
                Row(
                    Modifier.padding(
                        horizontal = if (compact) 4.dp else 8.dp,
                        vertical = if (compact) 2.dp else 4.dp,
                    ),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (outputs)
                        Icon(
                            painterResource(UiR.drawable.okou_ic_check),
                            null,
                            Modifier.size(16.dp),
                        )
                    Text(
                        value,
                        style =
                            if (compact) MaterialTheme.typography.bodySmall
                            else MaterialTheme.typography.labelMedium,
                    )
                }
            }
        }
    }
}

@DrawableRes
private fun workflowIcon(icon: String?): Int =
    when (icon) {
        "bell" -> UiR.drawable.okou_ic_notifications
        "bot" -> UiR.drawable.okou_ic_smart_toy
        "calendar" -> UiR.drawable.okou_ic_event
        "chart-column" -> UiR.drawable.okou_ic_bar_chart
        "code" -> UiR.drawable.okou_ic_code
        "database" -> UiR.drawable.okou_ic_database
        "file-text" -> UiR.drawable.okou_ic_description
        "globe" -> UiR.drawable.okou_ic_language
        "layout-grid" -> UiR.drawable.okou_ic_grid_view
        "mail" -> UiR.drawable.okou_ic_mail
        "message-square" -> UiR.drawable.okou_ic_chat_bubble
        "palette" -> UiR.drawable.okou_ic_palette
        "search" -> UiR.drawable.okou_ic_search
        "sparkles" -> UiR.drawable.okou_ic_auto_awesome
        "trending-up" -> UiR.drawable.okou_ic_monitoring
        "users" -> UiR.drawable.okou_ic_group
        "zap" -> UiR.drawable.okou_ic_bolt
        else -> UiR.drawable.okou_ic_account_tree
    }
