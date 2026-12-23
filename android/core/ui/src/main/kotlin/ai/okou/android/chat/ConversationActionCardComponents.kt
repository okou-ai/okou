package ai.okou.android.chat

import ai.okou.android.OkouSkeletonBlock
import ai.okou.android.ProvideDetailsCardWidth
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.content.ChatCardActions
import ai.okou.android.designsystem.components.content.ChatCardDefaults
import ai.okou.android.designsystem.components.content.ChatCardDetails
import ai.okou.android.designsystem.components.content.ChatCardHeader
import ai.okou.android.designsystem.components.content.ChatCardSurface
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.rememberPreparationSkeleton
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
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

/** The tone of a card's status line, as iOS `OkouApprovalStatusRow.Tone`. */
enum class ConversationNoteTone {
    Muted,
    Success,
    Warning,
    Error,
}

data class ActionStatusNote(
    @get:StringRes val labelRes: Int,
    val error: Boolean = false,
    val tone: ConversationNoteTone =
        if (error) ConversationNoteTone.Error else ConversationNoteTone.Muted,
)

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

/**
 * A transcript action card, iOS `ChatActionCard` on [ChatCardSurface] (Material `OutlinedCard`: the
 * card fill, a hairline edge, 16 dp corners), 16 × 12 dp inside. The heading is iOS
 * `ChatCardHeader`'s: with an [icon], a 16 dp muted glyph on the title's first line and the
 * description and [details] under the title; without one, the title and its details alone. The
 * [content] (notes, fields, `ConversationActionButtons`) follows at the card's full width.
 */
@Composable
fun ConversationActionCard(
    @StringRes title: Int?,
    modifier: Modifier = Modifier,
    @StringRes description: Int? = null,
    testTag: String = "conversation_action_card",
    titleText: String? = null,
    @DrawableRes icon: Int? = null,
    details: (@Composable ColumnScope.() -> Unit)? = null,
    content: @Composable () -> Unit = {},
) {
    ChatCardSurface(modifier.fillMaxWidth().conversationFrame().testTag(testTag)) {
        ProvideDetailsCardWidth {
            Column(Modifier.fillMaxWidth().padding(ChatCardDefaults.contentPadding)) {
                val heading = titleText ?: title?.let { stringResource(it) }
                if (heading != null && icon != null) {
                    ChatCardHeader(heading, icon) {
                        if (description != null) Text(stringResource(description))
                        details?.invoke(this)
                    }
                } else {
                    if (heading != null) {
                        Text(
                            heading,
                            style = ChatCardDefaults.titleStyle(),
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    if (description != null) {
                        Text(
                            stringResource(description),
                            modifier = Modifier.padding(top = ChatCardDefaults.detailGap),
                            style = ChatCardDefaults.detailStyle(),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (details != null) {
                        Column(Modifier.padding(top = ChatCardDefaults.detailGap)) {
                            ChatCardDetails(details)
                        }
                    }
                }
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
        icon = UiR.drawable.okou_ic_circle_alert,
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

/**
 * A card's status line in the detail style: muted, or in the success, warning or error tone (iOS
 * `OkouApprovalStatusRow` tones). An [announced] note is a polite live region.
 */
@Composable
fun ConversationActionNote(
    text: String,
    error: Boolean = false,
    announced: Boolean = error,
    tone: ConversationNoteTone =
        if (error) ConversationNoteTone.Error else ConversationNoteTone.Muted,
) {
    val okou = LocalOkouColors.current
    Text(
        text,
        modifier =
            Modifier.padding(top = OkouSpace.sm)
                .then(
                    if (announced) Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                    else Modifier,
                ),
        style = ChatCardDefaults.detailStyle(),
        color =
            when (tone) {
                ConversationNoteTone.Muted -> MaterialTheme.colorScheme.onSurfaceVariant
                ConversationNoteTone.Success -> okou.success
                ConversationNoteTone.Warning -> okou.warning
                ConversationNoteTone.Error -> MaterialTheme.colorScheme.error
            },
    )
}

@Composable
fun ConversationActionNote(note: ActionStatusNote) {
    ConversationActionNote(
        stringResource(note.labelRes),
        error = note.error,
        announced = true,
        tone = note.tone,
    )
}

/** A detail line on a card: muted Subheadline (iOS `ChatCardHeader` details). */
@Composable
fun ConversationActionText(text: String) {
    Text(
        text,
        Modifier.padding(top = OkouSpace.xs),
        style = ChatCardDefaults.detailStyle(),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/**
 * A card's actions, 12 dp under its information, laid out as iOS `ChatCardButtonStyle` buttons:
 * sharing one row 12 dp apart when every label fits, otherwise stacked full width 8 dp apart.
 */
@Composable
fun ConversationActionButtons(content: @Composable () -> Unit) {
    ChatCardActions(Modifier.fillMaxWidth().padding(top = OkouSpace.md), content = content)
}

@Composable
fun ConversationActionSkeleton(
    readScope: Any?,
    testTag: String,
    @StringRes loadingLabel: Int = UiR.string.conversation_action_checking,
    topPadding: Dp = 4.dp,
    lineStyle: TextStyle = ChatCardDefaults.detailStyle(),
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
