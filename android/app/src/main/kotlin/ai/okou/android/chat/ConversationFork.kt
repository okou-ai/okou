package ai.okou.android.chat

import ai.okou.android.R
import ai.okou.android.SettingsSheet
import ai.okou.android.SettingsSheetFeedback
import ai.okou.android.SettingsSheetScroll
import ai.okou.android.SettingsSheetSidePadding
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.composer.R as ComposerR
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
internal fun ConversationForkSheet(
    key: String,
    title: String,
    sending: Boolean,
    rejected: Boolean,
    onDismiss: () -> Unit,
    modifier: Modifier,
    feedback: SettingsSheetFeedback?,
    editor: @Composable ColumnScope.() -> Unit,
) {
    SettingsSheet(
        title = stringResource(R.string.conversation_fork_title),
        onDismiss = onDismiss,
        modifier = modifier,
        contentKey = key,
        feedback = feedback,
        scroll = SettingsSheetScroll.None,
        contentHandlesHorizontalPadding = true,
        containerColor = MaterialTheme.colorScheme.background,
    ) {
        val textPadding = Modifier.padding(horizontal = SettingsSheetSidePadding)
        Row(
            Modifier.fillMaxWidth().then(textPadding),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                painterResource(R.drawable.ic_fork_right),
                null,
                Modifier.size(20.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                stringResource(R.string.conversation_fork_from, title),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (rejected || sending) {
            Text(
                stringResource(
                    if (sending) UiR.string.composer_sending
                    else ComposerR.string.composer_first_send_rejected,
                ),
                modifier =
                    textPadding.padding(bottom = 8.dp).semantics {
                        liveRegion = LiveRegionMode.Polite
                    },
                style = MaterialTheme.typography.bodyMedium,
                color =
                    if (sending) MaterialTheme.colorScheme.onSurfaceVariant
                    else MaterialTheme.colorScheme.error,
            )
        }
        editor()
    }
}
