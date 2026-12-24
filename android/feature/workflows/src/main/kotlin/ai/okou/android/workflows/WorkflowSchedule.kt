package ai.okou.android.workflows

import ai.okou.android.api.generated.workflows.CreateWorkflowAutomationRequestVariant1Schedule
import ai.okou.android.api.generated.workflows.CreateWorkflowAutomationRequestVariant1ScheduleVariant1
import ai.okou.android.api.generated.workflows.CreateWorkflowAutomationRequestVariant1ScheduleVariant1Type
import ai.okou.android.api.generated.workflows.CreateWorkflowAutomationRequestVariant1ScheduleVariant2
import ai.okou.android.api.generated.workflows.CreateWorkflowAutomationRequestVariant1ScheduleVariant2Type
import ai.okou.android.api.generated.workflows.CreateWorkflowAutomationRequestVariant1ScheduleVariant3
import ai.okou.android.api.generated.workflows.CreateWorkflowAutomationRequestVariant1ScheduleVariant3Type
import ai.okou.android.api.generated.workflows.UpdateWorkflowAutomationRequestVariant1Schedule
import ai.okou.android.api.generated.workflows.UpdateWorkflowAutomationRequestVariant1ScheduleVariant1
import ai.okou.android.api.generated.workflows.UpdateWorkflowAutomationRequestVariant1ScheduleVariant1Type
import ai.okou.android.api.generated.workflows.UpdateWorkflowAutomationRequestVariant1ScheduleVariant2
import ai.okou.android.api.generated.workflows.UpdateWorkflowAutomationRequestVariant1ScheduleVariant2Type
import ai.okou.android.api.generated.workflows.UpdateWorkflowAutomationRequestVariant1ScheduleVariant3
import ai.okou.android.api.generated.workflows.UpdateWorkflowAutomationRequestVariant1ScheduleVariant3Type
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant1Schedule
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant1ScheduleVariant1
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant1ScheduleVariant2
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant1ScheduleVariant3
import ai.okou.android.preferences.timezoneOptionId
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatterBuilder
import java.util.Locale

// Server-side Intl accepts case-insensitive IANA identifiers. Never infer an offset
// from a zone that this device's time zone database does not recognize.
private val scheduleZoneParser =
    DateTimeFormatterBuilder().parseCaseInsensitive().appendZoneId().toFormatter(Locale.ROOT)

internal fun scheduleZone(id: String): ZoneId? =
    try {
        scheduleZoneParser.parse(id, ZoneId::from)
    } catch (_: DateTimeException) {
        null
    }

// Each frequency starts with its own defaults until the first confirmed value arrives.
internal class ScheduleDraft(val baseline: ScheduleFields, input: ScheduleFields = baseline) {
    // The picker has minute precision. Only the confirmed occurrence owns hidden seconds.
    val input =
        when {
            input.frequency != RuleFrequency.Once -> input
            input.sameEditorInput(baseline) -> baseline
            else -> input.copy(subMinuteNanos = 0)
        }

    fun edit(next: ScheduleFields): ScheduleDraft {
        if (next.frequency != RuleFrequency.Once) return ScheduleDraft(baseline, next)
        val moved =
            next.date != input.date || next.time != input.time || next.timezone != input.timezone
        return ScheduleDraft(baseline, if (moved) next.copy(offset = null) else next)
    }
}

internal data class ScheduleFields(
    val timezone: String,
    val frequency: RuleFrequency = RuleFrequency.Weekdays,
    // Use Monday-first weekday numbers, with Sunday as 7.
    val weeklyDays: Set<Int> = emptySet(),
    val monthDay: Int? = null,
    val time: String = "09:00",
    val expression: String = "",
    val interval: String = "15",
    val intervalUnit: IntervalUnit = IntervalUnit.Minutes,
    val date: LocalDate? = null,
    val offset: ZoneOffset? = null,
    val subMinuteNanos: Long = 0,
) {
    val once = if (frequency == RuleFrequency.Once) OnceTime(this) else null
    val request = submittedSchedule()
    val valid
        get() = request != null && (once == null || once.instant?.isAfter(Instant.now()) == true)

    private fun zoneOption() = timezoneOptionId(scheduleZone(timezone)?.id ?: timezone)

    // Reselecting the same picker row can return another ID (UTC -> Etc/UTC).
    private fun sameZone(other: ScheduleFields): Boolean {
        if (timezone == other.timezone) return true
        val option = zoneOption() ?: return false
        return option == other.zoneOption()
    }

    fun withConfirmedZone(confirmed: ScheduleFields): ScheduleFields =
        if (timezone != confirmed.timezone && sameZone(confirmed))
            copy(timezone = confirmed.timezone)
        else this

    // A preset may generate a different spelling from the cron stored by the service.
    // Custom cron can submit either spelling without changing the confirmed schedule.
    fun matchesDraft(draft: ScheduleFields): Boolean =
        sameSchedule(draft) ||
            (draft.frequency == RuleFrequency.Custom &&
                draft.request != null &&
                expression == draft.expression &&
                timezone == draft.timezone)

    private fun sameSchedule(other: ScheduleFields): Boolean =
        if (request == null) this == other else request == other.request

    // Once exposes minutes and an explicit offset only for repeated times. Matching
    // that selection restores the confirmed instant, including its hidden precision.
    fun sameEditorInput(other: ScheduleFields): Boolean =
        frequency == other.frequency &&
            when (frequency) {
                RuleFrequency.Interval ->
                    interval == other.interval && intervalUnit == other.intervalUnit
                RuleFrequency.Once ->
                    date == other.date &&
                        time == other.time &&
                        sameZone(other) &&
                        (once?.offsets?.size == 1 || offset == other.offset)
                else -> sameSchedule(other)
            }

    // A duration and a single instant each have to stay together. Calendar controls
    // and the custom expression can follow independent confirmed changes.
    fun refreshed(
        before: ScheduleFields,
        next: ScheduleFields,
        composing: Boolean,
    ): ScheduleFields {
        val zone = if (sameZone(before)) next.timezone else timezone
        return when (frequency) {
            RuleFrequency.Interval -> if (!composing && sameEditorInput(before)) next else this
            RuleFrequency.Once -> if (sameEditorInput(before)) next else this
            RuleFrequency.Custom ->
                next.copy(
                    timezone = zone,
                    expression =
                        if (composing || expression != before.expression) expression
                        else next.expression,
                )
            else ->
                next.copy(
                    timezone = zone,
                    time = if (time == before.time) next.time else time,
                    weeklyDays =
                        if (weeklyDays == before.weeklyDays) next.weeklyDays else weeklyDays,
                    monthDay = if (monthDay == before.monthDay) next.monthDay else monthDay,
                )
        }
    }
}

internal enum class IntervalUnit(val seconds: Long) {
    Seconds(1),
    Minutes(60),
    Hours(3600),
}

internal val ScheduleFields.intervalSeconds: Long?
    get() =
        interval
            .toIntOrNull()
            ?.takeIf { it > 0 }
            ?.let { it * intervalUnit.seconds }
            ?.takeIf { it <= Int.MAX_VALUE }

private val ruleTime = Regex("(?:[01][0-9]|2[0-3]):[0-5][0-9]")

internal class OnceTime(fields: ScheduleFields) {
    private val local =
        fields.date
            ?.takeIf { ruleTime.matches(fields.time) }
            ?.atTime(LocalTime.parse(fields.time))
            ?.plusNanos(fields.subMinuteNanos)
    val offsets = local?.let { scheduleZone(fields.timezone)?.rules?.getValidOffsets(it) }.orEmpty()
    private val chosen = offsets.singleOrNull() ?: fields.offset?.takeIf { it in offsets }
    val instant = chosen?.let { local?.toInstant(it) }
}

internal fun WorkflowAutomationVariant1Schedule.scheduleFields(
    defaultZone: String,
): ScheduleFields? =
    when (this) {
        is WorkflowAutomationVariant1ScheduleVariant1 ->
            calendarPreset()
                ?: ScheduleFields(
                    timezone = timezone,
                    frequency = RuleFrequency.Custom,
                    expression = cronExpression,
                )
        is WorkflowAutomationVariant1ScheduleVariant2 -> {
            val unit = IntervalUnit.entries.last { intervalSeconds % it.seconds == 0L }
            ScheduleFields(
                timezone = defaultZone,
                frequency = RuleFrequency.Interval,
                interval = (intervalSeconds / unit.seconds).toString(),
                intervalUnit = unit,
            )
        }
        is WorkflowAutomationVariant1ScheduleVariant3 ->
            try {
                scheduleZone(timezone)?.let { zone ->
                    val local = Instant.parse(atTime).atZone(zone)
                    ScheduleFields(
                        timezone = timezone,
                        frequency = RuleFrequency.Once,
                        date = local.toLocalDate(),
                        time = local.toLocalTime().withSecond(0).withNano(0).toString(),
                        offset = local.offset,
                        subMinuteNanos = local.second * 1_000_000_000L + local.nano,
                    )
                }
            } catch (_: DateTimeException) {
                null
            }
    }

// Compare the same schedule we submit. A partially filled preset has no request yet.
private fun ScheduleFields.submittedSchedule(): UpdateWorkflowAutomationRequestVariant1Schedule? {
    if (frequency == RuleFrequency.Interval) {
        return UpdateWorkflowAutomationRequestVariant1ScheduleVariant2(
            UpdateWorkflowAutomationRequestVariant1ScheduleVariant2Type.LOOP,
            intervalSeconds ?: return null,
        )
    }
    if (timezone.isBlank()) return null
    if (frequency == RuleFrequency.Once) {
        return UpdateWorkflowAutomationRequestVariant1ScheduleVariant3(
            UpdateWorkflowAutomationRequestVariant1ScheduleVariant3Type.ONCE,
            once?.instant?.toString() ?: return null,
            timezone,
        )
    }
    return UpdateWorkflowAutomationRequestVariant1ScheduleVariant1(
        UpdateWorkflowAutomationRequestVariant1ScheduleVariant1Type.CRON,
        cronExpression() ?: return null,
        timezone,
    )
}

private fun ScheduleFields.cronExpression(): String? {
    if (frequency == RuleFrequency.Custom)
        return expression.takeIf { it.isNotBlank() && it.length <= 100 }
    if (!ruleTime.matches(time)) return null
    val (hour, minute) = time.split(":").map(String::toInt)
    return when (frequency) {
        RuleFrequency.Weekdays -> "$minute $hour * * 1-5"
        RuleFrequency.Daily -> "$minute $hour * * *"
        RuleFrequency.Weekly -> {
            if (weeklyDays.isEmpty() || weeklyDays.any { it !in 1..7 }) return null
            "$minute $hour * * ${weeklyDays.sorted().joinToString(",") { (it % 7).toString() }}"
        }
        RuleFrequency.Monthly -> monthDay?.takeIf { it in 1..31 }?.let { "$minute $hour $it * *" }
        else -> null
    }
}

internal fun UpdateWorkflowAutomationRequestVariant1Schedule.forCreation():
    CreateWorkflowAutomationRequestVariant1Schedule =
    when (this) {
        is UpdateWorkflowAutomationRequestVariant1ScheduleVariant2 ->
            CreateWorkflowAutomationRequestVariant1ScheduleVariant2(
                CreateWorkflowAutomationRequestVariant1ScheduleVariant2Type.LOOP,
                intervalSeconds,
            )
        is UpdateWorkflowAutomationRequestVariant1ScheduleVariant3 ->
            CreateWorkflowAutomationRequestVariant1ScheduleVariant3(
                CreateWorkflowAutomationRequestVariant1ScheduleVariant3Type.ONCE,
                atTime,
                timezone,
            )
        is UpdateWorkflowAutomationRequestVariant1ScheduleVariant1 ->
            CreateWorkflowAutomationRequestVariant1ScheduleVariant1(
                CreateWorkflowAutomationRequestVariant1ScheduleVariant1Type.CRON,
                cronExpression,
                timezone,
            )
    }
