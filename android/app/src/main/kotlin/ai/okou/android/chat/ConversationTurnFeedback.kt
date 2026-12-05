package ai.okou.android.chat

import ai.okou.android.R
import ai.okou.android.updates.updateFocusOutline
import android.content.res.Resources
import android.text.format.DateFormat
import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MinimumInteractiveTopAlignmentLine
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.SuggestionChipDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.layout.HorizontalAlignmentLine
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import java.text.SimpleDateFormat
import java.util.Date
import java.util.TimeZone
import kotlinx.coroutines.delay

@Composable
internal fun ConversationReplySummary(
    summary: ReplySummary,
    steps: Int,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    val locales = LocalConfiguration.current.locales
    val resources = LocalResources.current
    val elapsed =
        if (summary.phase == ReplyPhase.Replying && summary.startedAtMillis != null) {
            val lifecycle = LocalLifecycleOwner.current.lifecycle
            val now by
                produceState(System.currentTimeMillis(), summary, lifecycle) {
                    lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                        while (true) {
                            value = System.currentTimeMillis()
                            delay(1_000L)
                        }
                    }
                }
            summary.elapsedMillis(now)
        } else summary.elapsedMillis(0L)
    val roundedDuration = elapsed?.let(::workDuration)
    val duration =
        remember(roundedDuration, locales, resources) {
            roundedDuration?.let { formatWorkDuration(resources, it) }
        }
    val elapsedLabel = duration?.let {
        stringResource(
            if (summary.phase == ReplyPhase.Replying) R.string.conversation_work_elapsed
            else R.string.conversation_work_total,
            it,
        )
    }
    val stepLabel =
        if (steps > 0) pluralStringResource(R.plurals.conversation_reply_steps, steps, steps)
        else null
    val label =
        when {
            elapsedLabel != null && stepLabel != null ->
                stringResource(R.string.conversation_feedback_pair, elapsedLabel, stepLabel)
            elapsedLabel != null -> elapsedLabel
            stepLabel != null -> stepLabel
            else ->
                stringResource(
                    when (summary.phase) {
                        ReplyPhase.Unknown,
                        ReplyPhase.Replying -> R.string.conversation_work_ongoing
                        ReplyPhase.Continued,
                        ReplyPhase.Completed,
                        ReplyPhase.Failed,
                        ReplyPhase.Stopped -> R.string.conversation_turn_done
                    },
                )
        }
    val (icon, phaseLabelId) =
        when (summary.phase) {
            ReplyPhase.Unknown -> R.drawable.ic_chat_bubble to R.string.conversation_reply_summary
            ReplyPhase.Continued -> R.drawable.ic_schedule to R.string.conversation_turn_continued
            ReplyPhase.Replying -> R.drawable.ic_manufacturing to R.string.conversation_replying
            ReplyPhase.Completed -> R.drawable.ic_check_circle to R.string.conversation_turn_done
            ReplyPhase.Failed -> R.drawable.ic_error to R.string.history_run_failed
            ReplyPhase.Stopped -> R.drawable.ic_stop to R.string.history_cancelled
        }
    val phaseLabel = stringResource(phaseLabelId)
    val summaryTag = Modifier.testTag("conversation_reply_summary")
    if (steps > 0) {
        val disclosure =
            stringResource(
                if (expanded) R.string.conversation_replies_expanded
                else R.string.conversation_replies_collapsed,
            )
        ConversationTextAction(
            onClick = onToggle,
            modifier = summaryTag.semantics { stateDescription = "$phaseLabel, $disclosure" },
        ) { foreground ->
            ReplySummaryLabel(icon, label, expanded, foreground)
        }
    } else {
        Box(
            summaryTag.heightIn(min = 32.dp).padding(vertical = 4.dp).semantics(
                mergeDescendants = true,
            ) {
                if (phaseLabel != label) stateDescription = phaseLabel
            },
            contentAlignment = Alignment.CenterStart,
        ) {
            ReplySummaryLabel(icon, label, null, MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun ReplySummaryLabel(
    @DrawableRes icon: Int,
    label: String,
    expanded: Boolean?,
    foreground: Color,
) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painterResource(icon),
            null,
            Modifier.size(16.dp),
            tint = foreground,
        )
        Text(
            label,
            Modifier.weight(1f, fill = false),
            color = foreground,
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 16.sp),
        )
        if (expanded != null) {
            Icon(
                painterResource(
                    if (expanded) R.drawable.ic_expand_more else R.drawable.ic_chevron_right,
                ),
                null,
                Modifier.size(16.dp),
                tint = foreground,
            )
        }
    }
}

@Composable
internal fun ConversationReplyTimeline(content: @Composable ColumnScope.() -> Unit) {
    val line = MaterialTheme.colorScheme.outlineVariant
    Column(
        Modifier.fillMaxWidth()
            .padding(top = 4.dp, bottom = 16.dp)
            .drawBehind {
                val inset = 8.dp.toPx()
                val x = if (layoutDirection == LayoutDirection.Ltr) inset else size.width - inset
                drawLine(line, Offset(x, 0f), Offset(x, size.height), 1.dp.toPx())
            }
            .padding(start = 20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        content = content,
    )
}

internal val ConversationTaskEndSpace = 24.dp - ChatComposerTopInset
internal val ConversationCompletionEndInset = 8.dp
internal val ConversationActivityEndInset = 2.dp

private val ConversationFrameBottom = HorizontalAlignmentLine(::maxOf)

internal fun Modifier.conversationFrame() = layout { measurable, constraints ->
    val frame = measurable.measure(constraints)
    layout(frame.width, frame.height, mapOf(ConversationFrameBottom to frame.height)) {
        frame.placeRelative(0, 0)
    }
}

/** An outlined frame ends at its layout bounds. Text already has lower leading. */
internal fun Modifier.spaceAfterFinalFrame() = layout { measurable, constraints ->
    val message = measurable.measure(constraints)
    val extra = if (message[ConversationFrameBottom] == message.height) 6.dp.roundToPx() else 0
    layout(message.width, constraints.constrainHeight(message.height + extra)) {
        message.placeRelative(0, 0)
    }
}

@Composable
internal fun ConversationCompletionRow(
    followup: ConversationFollowup?,
    modifier: Modifier = Modifier,
    completedAtMillis: Long? = null,
    onFollowup: ((String) -> Unit)?,
) {
    Layout(
        modifier = modifier.fillMaxWidth().testTag(ConversationCompletionKey),
        content = {
            ConversationFinishMark(completedAtMillis)
            if (followup != null && onFollowup != null) {
                SuggestionChip(
                    onClick = { onFollowup(followup.prompt) },
                    label = {
                        Text(followup.prompt, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    },
                    modifier = Modifier.testTag("conversation_followup"),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                    icon = {
                        Icon(
                            painterResource(R.drawable.ic_lightbulb),
                            contentDescription = null,
                            modifier = Modifier.size(SuggestionChipDefaults.IconSize),
                        )
                    },
                )
            }
        },
    ) { measurables, constraints ->
        val itemConstraints = constraints.copy(minWidth = 0, minHeight = 0)
        val finish = measurables.first().measure(itemConstraints)
        val chip = measurables.getOrNull(1)?.measure(itemConstraints)
        val finishRowHeight = maxOf(finish.height, 24.dp.roundToPx())
        val finishTop = (finishRowHeight - finish.height + 1) / 2
        val finishBottom = finishTop + finish.height
        // The native chip centers its outline inside the minimum touch target.
        val touchInset = chip?.get(MinimumInteractiveTopAlignmentLine)?.coerceAtLeast(0) ?: 0
        val chipTop = finishBottom + 24.dp.roundToPx() - touchInset
        val visibleBottomGap = ConversationCompletionEndInset.roundToPx()
        val height =
            if (chip == null) {
                finishBottom + visibleBottomGap
            } else {
                chipTop + chip.height + (visibleBottomGap - touchInset).coerceAtLeast(0)
            }
        layout(finish.width, constraints.constrainHeight(height)) {
            finish.placeRelative(0, finishTop)
            chip?.placeRelative(0, chipTop)
        }
    }
}

@Composable
private fun ConversationFinishMark(completedAtMillis: Long?) {
    val colors = MaterialTheme.colorScheme
    val time = completedAtMillis?.let { completionTimeLabel(it) }
    Row(
        Modifier.fillMaxWidth().testTag("conversation_finish_row"),
        horizontalArrangement = Arrangement.spacedBy(9.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        HorizontalDivider(Modifier.width(18.dp), color = colors.outlineVariant)
        Icon(
            painterResource(R.drawable.okou_logomark),
            contentDescription = null,
            modifier = Modifier.size(16.dp).testTag("conversation_finish_mark"),
            tint = colors.onSurfaceVariant,
        )
        if (time != null) {
            Text(
                time,
                Modifier.weight(1f, fill = false).testTag("conversation_finish_time"),
                color = colors.onSurfaceVariant,
                textAlign = TextAlign.Center,
                style =
                    MaterialTheme.typography.bodySmall.copy(
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                        fontWeight = FontWeight.Normal,
                        fontFeatureSettings = null,
                    ),
            )
        }
        HorizontalDivider(Modifier.width(18.dp), color = colors.outlineVariant)
    }
}

@Composable
private fun completionTimeLabel(completedAtMillis: Long): String {
    val locale = LocalConfiguration.current.locales[0]
    val twentyFourHours = DateFormat.is24HourFormat(LocalContext.current)
    val timeZoneId = TimeZone.getDefault().id
    return remember(completedAtMillis, locale, twentyFourHours, timeZoneId) {
        val skeleton = if (twentyFourHours) "MMMdHm" else "MMMdhm"
        SimpleDateFormat(DateFormat.getBestDateTimePattern(locale, skeleton), locale)
            .apply { timeZone = TimeZone.getTimeZone(timeZoneId) }
            .format(Date(completedAtMillis))
    }
}

@Composable
internal fun ConversationTextAction(
    onClick: () -> Unit,
    modifier: Modifier,
    enabled: Boolean = true,
    role: Role? = null,
    endAligned: Boolean = false,
    content: @Composable (Color) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val interactions = remember { MutableInteractionSource() }
    val hovered by interactions.collectIsHoveredAsState()
    val focused by interactions.collectIsFocusedAsState()
    val keyboardFocused = focused && LocalInputModeManager.current.inputMode == InputMode.Keyboard
    val active = hovered || keyboardFocused
    val foreground = if (active) colors.onSecondaryContainer else colors.onSurfaceVariant
    val shape = RoundedCornerShape(12.dp)
    Box(
        Modifier.layout { measurable, constraints ->
                val outset = 8.dp.roundToPx()
                val action = measurable.measure(constraints.offset(horizontal = outset))
                layout(constraints.constrainWidth(action.width - outset), action.height) {
                    action.placeRelative(if (endAligned) 0 else -outset, 0)
                }
            }
            .then(modifier)
            .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            .clip(shape)
            .background(if (active) colors.secondaryContainer else Color.Transparent)
            .updateFocusOutline(shape, colors.onSurface, keyboardOnly = true, outlineInset = 3.dp)
            .clickable(
                enabled = enabled,
                role = role,
                interactionSource = interactions,
                indication = ChatPressRipple,
                onClick = onClick,
            )
            .padding(horizontal = 8.dp, vertical = 4.dp),
        contentAlignment = if (endAligned) Alignment.CenterEnd else Alignment.CenterStart,
    ) {
        content(foreground)
    }
}

internal fun formatWorkDuration(resources: Resources, duration: WorkDuration): String =
    when {
        duration.hours > 0 && duration.minutes > 0 ->
            resources.getString(
                R.string.conversation_work_hours_minutes,
                duration.hours,
                duration.minutes,
            )
        duration.hours > 0 -> resources.getString(R.string.conversation_work_hours, duration.hours)
        duration.minutes > 0 && duration.seconds > 0 ->
            resources.getString(
                R.string.conversation_work_minutes_seconds,
                duration.minutes,
                duration.seconds,
            )
        duration.minutes > 0 ->
            resources.getString(R.string.conversation_work_minutes, duration.minutes)
        else -> resources.getString(R.string.conversation_work_seconds, duration.seconds)
    }
