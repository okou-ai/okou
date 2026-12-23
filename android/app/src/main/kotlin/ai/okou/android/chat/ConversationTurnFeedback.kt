package ai.okou.android.chat

import ai.okou.android.R
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouMotion
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.rememberReducedMotion
import ai.okou.android.rememberSystemTimeFormatRevision
import android.content.res.Resources
import android.text.format.DateFormat
import androidx.annotation.DrawableRes
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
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
    modifier: Modifier = Modifier,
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
                stringResource(UiR.string.artifact_metadata, elapsedLabel, stepLabel)
            else -> elapsedLabel ?: stepLabel ?: return
        }
    // iOS `ConversationWorkHeader` leads with one hourglass whatever the phase; the phase stays in
    // the label and the state description.
    val icon = UiR.drawable.okou_ic_hourglass
    val phaseLabelId =
        when (summary.phase) {
            ReplyPhase.Unknown -> R.string.conversation_reply_summary
            ReplyPhase.Continued -> R.string.conversation_turn_continued
            ReplyPhase.Replying -> R.string.conversation_replying
            ReplyPhase.Completed -> R.string.conversation_turn_done
            ReplyPhase.Failed -> R.string.history_run_failed
            ReplyPhase.Stopped -> R.string.history_cancelled
        }
    val phaseLabel = stringResource(phaseLabelId)
    val summaryTag = modifier.testTag("conversation_reply_summary")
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
            Modifier.size(OkouIconSize.inline),
            tint = foreground,
        )
        // iOS `ConversationWorkHeader`: subheadline in muted-foreground, and one chevron that turns
        // to point down while the work is open.
        Text(
            label,
            Modifier.weight(1f, fill = false),
            color = foreground,
            style = MaterialTheme.typography.bodyMedium,
        )
        if (expanded != null) {
            val reduced = rememberReducedMotion()
            val turn by
                animateFloatAsState(
                    if (expanded) 1f else 0f,
                    if (reduced) snap() else OkouMotion.disclosure(),
                    label = "work-disclosure",
                )
            val direction = if (LocalLayoutDirection.current == LayoutDirection.Ltr) 1f else -1f
            Icon(
                painterResource(UiR.drawable.okou_ic_chevron_right),
                null,
                Modifier.size(OkouIconSize.inline).graphicsLayer {
                    rotationZ = 90f * turn * direction
                },
                tint = foreground,
            )
        }
    }
}

@Composable
internal fun ConversationReplyTimeline(content: @Composable ColumnScope.() -> Unit) {
    // iOS work history: a 1dp `divider` rule at 80 % under the avatar's centre, the steps indented
    // by the avatar's width.
    val line = LocalOkouColors.current.tokens.divider.copy(alpha = 0.8f)
    Column(
        Modifier.fillMaxWidth()
            .padding(top = 4.dp, bottom = 16.dp)
            .drawBehind {
                val inset = (ReplyAvatarSize / 2).toPx()
                val x = if (layoutDirection == LayoutDirection.Ltr) inset else size.width - inset
                drawLine(line, Offset(x, 0f), Offset(x, size.height), OkouSpace.one.toPx())
            }
            .padding(start = ReplyAvatarSize + ReplyBodyInset),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        content = content,
    )
}

internal val ConversationTaskEndSpace = 24.dp - ChatComposerTopInset
internal val ConversationCompletionEndInset = 8.dp
internal val ConversationActivityEndInset = 2.dp

@Composable
internal fun ConversationCompletionRow(
    completedAtMillis: Long?,
    phraseSeed: Int,
    modifier: Modifier = Modifier,
) {
    ConversationFinishMark(
        completedAtMillis,
        phraseSeed,
        modifier
            .testTag(ConversationCompletionKey)
            .padding(top = OkouSpace.two, bottom = ConversationCompletionEndInset),
    )
}

/** iOS finished row: the label at the leading edge, then a rule to the end. */
@Composable
private fun ConversationFinishMark(
    completedAtMillis: Long?,
    phraseSeed: Int,
    modifier: Modifier = Modifier,
) {
    val label =
        if (completedAtMillis == null) stringResource(R.string.conversation_turn_done)
        else {
            val phrases = stringArrayResource(R.array.conversation_finish_phrases)
            val phrase = phrases[phraseSeed.mod(phrases.size)]
            String.format(
                LocalConfiguration.current.locales[0],
                phrase,
                completionTimeLabel(completedAtMillis),
            )
        }
    ConversationDivider(
        label,
        modifier.padding(start = ReplyBodyInset),
        labelModifier = Modifier.testTag("conversation_finish_mark"),
    )
}

/** iOS puts a new calendar day on a centred label between two rules. */
@Composable
internal fun ConversationDayDivider(label: String, modifier: Modifier = Modifier) {
    ConversationDivider(
        label,
        modifier.testTag("conversation_day"),
        labelModifier = Modifier.semantics { heading() },
        centered = true,
    )
}

/**
 * iOS `ConversationDivider`: serif italic subheadline and a 1dp `divider` rule at 40 %. The label
 * is muted-foreground at 80 % where iOS uses 50 %, the lightest step that keeps 4.5:1 on the page.
 */
@Composable
private fun ConversationDivider(
    label: String,
    modifier: Modifier,
    labelModifier: Modifier,
    centered: Boolean = false,
) {
    val rule = LocalOkouColors.current.tokens.divider.copy(alpha = 0.4f)
    Row(
        modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(if (centered) OkouSpace.md else OkouSpace.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (centered) HorizontalDivider(Modifier.weight(1f), OkouSpace.one, rule)
        Text(
            label,
            // Unweighted, so the rule takes whatever width the label leaves.
            labelModifier,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
            style =
                MaterialTheme.typography.bodyMedium.copy(
                    fontFamily = FontFamily.Serif,
                    fontStyle = FontStyle.Italic,
                ),
        )
        HorizontalDivider(Modifier.weight(1f), OkouSpace.one, rule)
    }
}

@Composable
private fun completionTimeLabel(completedAtMillis: Long): String {
    val context = LocalContext.current
    val locale = LocalConfiguration.current.locales[0]
    val revision = rememberSystemTimeFormatRevision()
    return remember(context, completedAtMillis, locale, revision) {
        val skeleton = if (DateFormat.is24HourFormat(context)) "MMMdHm" else "MMMdhm"
        SimpleDateFormat(DateFormat.getBestDateTimePattern(locale, skeleton), locale)
            .apply { timeZone = TimeZone.getDefault() }
            .format(Date(completedAtMillis))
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
        duration.minutes > 0 ->
            resources.getString(R.string.conversation_work_minutes, duration.minutes)
        else -> resources.getString(R.string.conversation_work_seconds, duration.seconds)
    }
