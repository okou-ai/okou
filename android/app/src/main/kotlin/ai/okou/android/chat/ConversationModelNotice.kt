package ai.okou.android.chat

import ai.okou.android.R
import ai.okou.android.api.generated.ChatArchiveChatThreadsItemServiceTier
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.settings.R as SettingsR
import ai.okou.android.settings.DefaultModelOptions
import ai.okou.android.settings.isAutoDefaultModel
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

@Composable
internal fun ConversationModelNotice(
    label: String,
    modifier: Modifier = Modifier,
    preview: Boolean = false,
) {
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    Box(
        modifier
            .fillMaxWidth()
            .testTag(if (preview) "conversation_next_model" else "conversation_model_change")
            .semantics(mergeDescendants = true) {
                if (preview) liveRegion = LiveRegionMode.Polite
            },
        contentAlignment = Alignment.Center,
    ) {
        Row(
            Modifier.heightIn(min = 24.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                painterResource(UiR.drawable.okou_ic_memory),
                null,
                Modifier.size(16.dp),
                tint = color,
            )
            Text(
                label,
                Modifier.weight(1f, fill = false),
                color = color,
                style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
internal fun conversationModelNoticeLabel(
    change: HistoryModelChange,
    options: DefaultModelOptions?,
    preview: Boolean,
): String {
    val selection = change.selection
    if (change.kind == HistoryModelChangeKind.FastMode) {
        return stringResource(
            when {
                preview && selection.fast -> R.string.conversation_fast_will_be_on
                preview -> R.string.conversation_fast_will_be_off
                selection.fast -> R.string.conversation_fast_on
                else -> R.string.conversation_fast_off
            },
        )
    }
    if (!preview && change.kind == HistoryModelChangeKind.Speed) {
        val speed =
            stringResource(
                when (selection.serviceTier) {
                    ChatArchiveChatThreadsItemServiceTier.ULTRAFAST ->
                        R.string.conversation_speed_ultrafast
                    ChatArchiveChatThreadsItemServiceTier.PRIORITY ->
                        R.string.conversation_speed_fast
                    null -> R.string.conversation_speed_standard
                },
            )
        return stringResource(R.string.conversation_speed_changed, speed)
    }
    val model =
        if (isAutoDefaultModel(selection.selectedModel))
            stringResource(SettingsR.string.settings_auto_model)
        else
            options?.choices?.firstOrNull { it.id == selection.selectedModel }?.label
                ?: checkNotNull(selection.selectedModel)
    val display =
        when (selection.serviceTier) {
            ChatArchiveChatThreadsItemServiceTier.ULTRAFAST ->
                stringResource(R.string.conversation_model_ultrafast, model)
            ChatArchiveChatThreadsItemServiceTier.PRIORITY ->
                stringResource(R.string.conversation_model_fast, model)
            null -> model
        }
    return stringResource(
        if (preview) R.string.conversation_next_model else R.string.conversation_model_changed,
        display,
    )
}
