package ai.okou.android.chat

import ai.okou.android.OkouSkeletonBlock
import ai.okou.android.ProvideDetailsCardWidth
import ai.okou.android.core.ui.R as UiR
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
import androidx.compose.ui.layout.HorizontalAlignmentLine
import androidx.compose.ui.layout.layout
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
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp

private val ConversationFrameBottom = HorizontalAlignmentLine(::maxOf)

fun Modifier.conversationFrame() = layout { measurable, constraints ->
    val frame = measurable.measure(constraints)
    layout(frame.width, frame.height, mapOf(ConversationFrameBottom to frame.height)) {
        frame.placeRelative(0, 0)
    }
}

/** An outlined frame ends at its layout bounds. Text already has lower leading. */
fun Modifier.spaceAfterFinalFrame() = layout { measurable, constraints ->
    val message = measurable.measure(constraints)
    val extra = if (message[ConversationFrameBottom] == message.height) 4.dp.roundToPx() else 0
    layout(message.width, constraints.constrainHeight(message.height + extra)) {
        message.placeRelative(0, 0)
    }
}

val LocalConversationCardModelsPending = compositionLocalOf { false }

val LocalConversationBrowserUnavailable = compositionLocalOf<(() -> Unit)?> { null }

data class ActionStatusNote(@get:StringRes val labelRes: Int, val error: Boolean = false)

fun followupStatusCopy(
    followup: FollowupState,
    @StringRes failedRes: Int? = null,
): ActionStatusNote? =
    when (followup) {
        FollowupState.Sending -> null
        FollowupState.Failed -> failedRes?.let { ActionStatusNote(it, error = true) }
        FollowupState.Sent -> ActionStatusNote(UiR.string.conversation_action_followup_sent)
        FollowupState.Rejected -> ActionStatusNote(UiR.string.chat_followup_rejected, error = true)
        FollowupState.Revoked -> ActionStatusNote(UiR.string.chat_followup_revoked, error = true)
        FollowupState.Idle -> null
    }

@Composable
fun ConversationActionCard(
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
fun ConversationUnavailableActionCard(
    modifier: Modifier = Modifier,
    retiredRemoteAccess: Boolean = false,
) {
    ConversationActionCard(
        title = UiR.string.conversation_action_unavailable_title,
        modifier = modifier,
        description =
            if (retiredRemoteAccess) UiR.string.chat_remote_authorization_unavailable
            else UiR.string.conversation_action_unavailable_description,
        testTag = "conversation_unavailable_action_card",
    )
}

@Composable
fun ConversationActionWithoutModel(modifier: Modifier) {
    if (LocalConversationCardModelsPending.current) {
        ConversationActionCard(title = null, modifier = modifier) {
            ConversationActionSkeleton(Unit, "conversation-action-model-skeleton")
        }
    } else {
        ConversationUnavailableActionCard(modifier)
    }
}

@Composable
fun ConversationActionNote(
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
fun ConversationActionNote(note: ActionStatusNote) {
    ConversationActionNote(
        stringResource(note.labelRes),
        error = note.error,
        announced = true,
    )
}

@Composable
fun ConversationActionText(text: String) {
    Text(
        text,
        Modifier.padding(top = 4.dp),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
fun ConversationActionButtons(content: @Composable () -> Unit) {
    FlowRow(
        Modifier.padding(top = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        content()
    }
}

@Composable
fun ConversationActionSkeleton(
    readScope: Any?,
    testTag: String,
    @StringRes loadingLabel: Int = UiR.string.conversation_action_checking,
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
