package ai.okou.android.chat

import ai.okou.android.OkouCircularProgressIndicator
import ai.okou.android.R
import ai.okou.android.SettingsChoicePanel
import ai.okou.android.SettingsChoiceRow
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.keyboardReadingScroll
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

private data class StatusChoice(val emoji: String?, @StringRes val label: Int) {
    val key: String
        get() = emoji ?: "clear"
}

private val statusChoices =
    listOf(
        StatusChoice("✅", R.string.chat_status_done),
        StatusChoice("🔥", R.string.chat_status_urgent),
        StatusChoice("❌", R.string.chat_status_no),
        StatusChoice("⚠️", R.string.chat_status_risk),
        StatusChoice("💡", R.string.chat_status_idea),
        StatusChoice("❓", R.string.chat_status_question),
        StatusChoice("⏳", R.string.chat_status_waiting),
        StatusChoice("👀", R.string.chat_status_watching),
        StatusChoice("🚀", R.string.chat_status_shipped),
    )

private fun ChatStatusTitle.choices() = buildList {
    if (emoji != null && statusChoices.none { it.emoji == emoji }) {
        add(StatusChoice(emoji, R.string.chat_status_current))
    }
    addAll(statusChoices)
    if (emoji != null && text.isNotEmpty()) {
        val label =
            if (hasAnotherEmoji) R.string.chat_status_remove_first else R.string.chat_status_clear
        add(StatusChoice(null, label))
    }
}

@Composable
internal fun ChatStatusSheet(
    title: String,
    enabled: Boolean,
    pending: ChatStatusSubmission?,
    failed: Boolean,
    dismiss: () -> Unit,
    select: (String?) -> Unit,
) {
    val parts = remember(title) { chatStatusTitle(title) }
    val options = remember(parts) { parts.choices() }
    val initialKey = parts.emoji ?: options.first().key
    val scroll =
        rememberLazyListState(
            initialFirstVisibleItemIndex = options.indexOfFirst { it.key == initialKey },
        )
    val saving = stringResource(UiR.string.settings_saving)
    SettingsChoicePanel(
        title = stringResource(R.string.chat_status),
        dismiss = dismiss,
        initialKey = initialKey,
        isAvailable = { key -> options.any { it.key == key } },
        selectionPending = pending != null,
    ) { position ->
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            LazyColumn(
                Modifier.fillMaxWidth().weight(1f, fill = false).selectableGroup(),
                state = scroll,
            ) {
                items(options, key = { it.key }) { option ->
                    val selected = option.emoji != null && option.emoji == parts.emoji
                    val savingChoice = pending != null && pending.emoji == option.emoji
                    SettingsChoiceRow(
                        label = stringResource(option.label),
                        selected = selected,
                        enabled = enabled,
                        onClick = { if (selected) dismiss() else select(option.emoji) },
                        modifier = position(option.key),
                        leading = { StatusIcon(option) },
                        // Only radio rows reserve a trailing slot by default.
                        selectionIndicator =
                            if (savingChoice || option.emoji == null) {
                                {
                                    if (savingChoice) {
                                        OkouCircularProgressIndicator(
                                            Modifier.size(20.dp).semantics {
                                                contentDescription = saving
                                                liveRegion = LiveRegionMode.Polite
                                            },
                                            strokeWidth = 2.dp,
                                        )
                                    }
                                }
                            } else null,
                        selectable = option.emoji != null,
                    )
                }
            }
            StatusFeedback(failed)
        }
    }
}

@Composable
private fun StatusFeedback(failed: Boolean) {
    val message = stringResource(R.string.chat_status_failed)
    val style = MaterialTheme.typography.bodyMedium
    val inset = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
    Box(Modifier.fillMaxWidth()) {
        // Measure real lines at the current font scale without creating a hidden scroll target.
        Text(message, inset.clearAndSetSemantics {}.alpha(0f), maxLines = 2, style = style)
        if (failed) {
            Text(
                message,
                Modifier.matchParentSize()
                    .semantics { liveRegion = LiveRegionMode.Polite }
                    .keyboardReadingScroll(rememberScrollState())
                    .then(inset),
                color = MaterialTheme.colorScheme.error,
                style = style,
            )
        }
    }
}

@Composable
private fun StatusIcon(option: StatusChoice) {
    if (option.emoji == null) {
        Icon(painterResource(UiR.drawable.okou_ic_close), contentDescription = null)
        return
    }
    // Preset labels already name the emoji. Let TalkBack read a custom marker as well.
    val modifier =
        if (option.label == R.string.chat_status_current) Modifier
        else Modifier.clearAndSetSemantics {}
    Text(
        option.emoji,
        modifier.widthIn(min = 24.dp),
        textAlign = TextAlign.Center,
        style = MaterialTheme.typography.bodyLarge,
    )
}
