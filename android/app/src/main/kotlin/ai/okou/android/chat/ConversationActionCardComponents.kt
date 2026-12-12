package ai.okou.android.chat

import ai.okou.android.R
import ai.okou.android.rememberPreparationSkeleton
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

internal val LocalConversationCardModelsPending = compositionLocalOf { false }
internal val LocalConversationInputReceipts =
    compositionLocalOf<Map<String, FollowupDelivery>> { emptyMap() }

/** Derive the controls and label together. A queued row cannot undo a final receipt. */
@Composable
internal fun <T> T.withRecordedFollowup(
    eventId: String?,
    sent: T,
    rejected: T,
    revoked: T,
): T {
    if (eventId == null) return this
    val recorded =
        when (LocalConversationInputReceipts.current[eventId]) {
            FollowupDelivery.Rejected -> rejected
            FollowupDelivery.Revoked -> revoked
            FollowupDelivery.Sent -> sent
            else -> null
        }
    return reconcileFollowup(recorded, rejected, revoked)
}

@Composable
internal fun ConversationActionWithoutModel(modifier: Modifier) {
    if (LocalConversationCardModelsPending.current) {
        FailureFeedbackCard(title = null, modifier = modifier) {
            ConversationActionSkeleton(Unit, "conversation-action-model-skeleton")
        }
    } else {
        ConversationUnavailableActionCard(modifier)
    }
}

@Composable
internal fun ConversationActionText(text: String) {
    Text(
        text,
        Modifier.padding(top = 4.dp),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
internal fun ConversationActionButtons(content: @Composable () -> Unit) {
    FlowRow(
        Modifier.padding(top = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        content()
    }
}

@Composable
internal fun ConversationActionSkeleton(
    readScope: Any?,
    testTag: String,
    @StringRes loadingLabel: Int = R.string.chat_remote_checking,
) {
    val lineHeight =
        with(LocalDensity.current) { MaterialTheme.typography.bodyMedium.lineHeight.toDp() }
    val visible = rememberPreparationSkeleton(preparing = true, preparationScope = readScope)
    Box(
        Modifier.padding(top = 4.dp).heightIn(min = lineHeight),
        contentAlignment = Alignment.CenterStart,
    ) {
        if (visible) {
            val label = stringResource(loadingLabel)
            ChatSkeletonBlock(
                Modifier.fillMaxWidth(0.48f)
                    .height(14.dp)
                    .semantics {
                        contentDescription = label
                        liveRegion = LiveRegionMode.Polite
                    }
                    .testTag(testTag),
            )
        }
    }
}
