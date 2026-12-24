package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.OkouMonoFontFamily
import ai.okou.android.connectors.ConnectorEntry
import ai.okou.android.connectors.ConnectorUiState
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.restoreFocusIfKeyboard
import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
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
            if (focus.restoreFocusIfKeyboard(input)) links.restored()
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
                    // iOS `ChatCardHeader`'s glyph: 16 dp in muted text, no tile behind it.
                    Icon(
                        painterResource(workflowIcon(recap.icon)),
                        contentDescription = null,
                        modifier = Modifier.size(OkouIconSize.inline),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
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
                        style = MaterialTheme.typography.bodyMedium,
                        fontFamily = OkouMonoFontFamily,
                    )
                }
            }
            // The body shares the heading's 16 dp inset; steps read as the card's details.
            Column(
                Modifier.padding(
                    start = OkouSpace.lg,
                    end = OkouSpace.lg,
                    bottom = OkouSpace.md,
                ),
                verticalArrangement = Arrangement.spacedBy(OkouSpace.md),
            ) {
                val names = recapConnectorNames(recap.connectors)
                if (names.isNotEmpty()) RecapLabels(names.values.toList())
                for ((index, step) in recap.steps.withIndex()) {
                    Row(horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm)) {
                        Text(
                            "${index + 1}.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Column(
                            Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(OkouSpace.two),
                        ) {
                            Text(
                                step.title,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurface,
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
                    HorizontalDivider(
                        thickness = OkouSpace.hairline,
                        color = LocalOkouColors.current.tokens.border,
                    )
                    RecapLabels(recap.outputs, outputs = true)
                }
            }
        }
    }
}

/**
 * The recap's connector and output tags: quiet labels on the neutral `state-hover` fill at the
 * thumbnail corner, in muted caption text; outputs lead with a check.
 */
@Composable
private fun RecapLabels(values: List<String>, compact: Boolean = false, outputs: Boolean = false) {
    val okou = LocalOkouColors.current
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(OkouSpace.six),
        verticalArrangement = Arrangement.spacedBy(OkouSpace.xs),
    ) {
        for (value in values) {
            Surface(
                shape = RoundedCornerShape(OkouRadius.thumbnail),
                color = if (outputs) okou.fillSelected else okou.fillHover,
                contentColor = if (outputs) okou.tokens.foreground else okou.tokens.mutedForeground,
            ) {
                Row(
                    Modifier.padding(
                        horizontal = if (compact) OkouSpace.six else OkouSpace.sm,
                        vertical = if (compact) OkouSpace.two else OkouSpace.xs,
                    ),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(OkouSpace.xs),
                ) {
                    if (outputs)
                        Icon(
                            painterResource(UiR.drawable.okou_ic_check),
                            null,
                            Modifier.size(OkouIconSize.badge),
                        )
                    Text(
                        value,
                        style = MaterialTheme.typography.labelMedium,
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
