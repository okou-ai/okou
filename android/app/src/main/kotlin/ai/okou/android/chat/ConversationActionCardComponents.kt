package ai.okou.android.chat

import ai.okou.android.OkouSkeletonBlock
import ai.okou.android.ProvideDetailsCardWidth
import ai.okou.android.R
import ai.okou.android.rememberPreparationSkeleton
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

internal val LocalConversationCardModelsPending = compositionLocalOf { false }

internal data class ActionStatusNote(@get:StringRes val labelRes: Int, val error: Boolean = false)

internal fun followupStatusCopy(
    followup: FollowupState,
    @StringRes sendingRes: Int? = null,
    @StringRes failedRes: Int? = null,
): ActionStatusNote? =
    when (followup) {
        FollowupState.Sending -> sendingRes?.let(::ActionStatusNote)
        FollowupState.Failed -> failedRes?.let { ActionStatusNote(it, error = true) }
        FollowupState.Sent -> ActionStatusNote(R.string.conversation_action_followup_sent)
        FollowupState.Rejected -> ActionStatusNote(R.string.chat_followup_rejected, error = true)
        FollowupState.Revoked -> ActionStatusNote(R.string.chat_followup_revoked, error = true)
        FollowupState.Idle -> null
    }

@Composable
internal fun ConversationActionCard(
    @StringRes title: Int?,
    modifier: Modifier = Modifier,
    @StringRes description: Int? = null,
    testTag: String = "conversation_action_card",
    titleText: String? = null,
    content: @Composable () -> Unit = {},
) {
    Surface(
        modifier.fillMaxWidth().conversationFrame().testTag(testTag),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        ProvideDetailsCardWidth {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                val heading = titleText ?: title?.let { stringResource(it) }
                if (heading != null) Text(heading, style = MaterialTheme.typography.titleMedium)
                if (description != null)
                    Text(
                        stringResource(description),
                        modifier = Modifier.padding(top = 4.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                content()
            }
        }
    }
}

@Composable
internal fun ConversationUnavailableActionCard(
    modifier: Modifier = Modifier,
    retiredRemoteAccess: Boolean = false,
) {
    ConversationActionCard(
        title = R.string.conversation_action_unavailable_title,
        modifier = modifier,
        description =
            if (retiredRemoteAccess) R.string.chat_remote_authorization_unavailable
            else R.string.conversation_action_unavailable_description,
        testTag = "conversation_unavailable_action_card",
    )
}

@Composable
internal fun ConversationActionWithoutModel(modifier: Modifier) {
    if (LocalConversationCardModelsPending.current) {
        ConversationActionCard(title = null, modifier = modifier) {
            ConversationActionSkeleton(Unit, "conversation-action-model-skeleton")
        }
    } else {
        ConversationUnavailableActionCard(modifier)
    }
}

@Composable
internal fun ConversationActionNote(
    text: String,
    error: Boolean = false,
    announced: Boolean = error,
) {
    Text(
        text,
        modifier =
            Modifier.padding(top = 8.dp)
                .then(
                    if (announced) Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                    else Modifier,
                ),
        style = MaterialTheme.typography.bodyMedium,
        color =
            if (error) MaterialTheme.colorScheme.error
            else MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
internal fun ConversationActionNote(note: ActionStatusNote) {
    ConversationActionNote(
        stringResource(note.labelRes),
        error = note.error,
        announced = true,
    )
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
    @StringRes loadingLabel: Int = R.string.conversation_action_checking,
    topPadding: Dp = 4.dp,
    lineStyle: TextStyle = MaterialTheme.typography.bodyMedium,
) {
    val textMeasurer = rememberTextMeasurer(cacheSize = 1)
    val mergedStyle = LocalTextStyle.current.merge(lineStyle)
    // Measure the slot's typography using the same font metrics and nonlinear scaling as Text.
    val lineHeight =
        with(LocalDensity.current) {
            textMeasurer.measure("M", style = mergedStyle, maxLines = 1).size.height.toDp()
        }
    val visible = rememberPreparationSkeleton(preparing = true, preparationScope = readScope)
    Box(
        Modifier.padding(top = topPadding).heightIn(min = lineHeight),
        contentAlignment = Alignment.CenterStart,
    ) {
        if (visible) {
            val label = stringResource(loadingLabel)
            OkouSkeletonBlock(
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
