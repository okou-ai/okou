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
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatterBuilder
import java.util.Locale

// Server-side Intl accepts case-insensitive IANA identifiers. Never infer an offset
// from a zone that this device's time zone database does not recognize.
private val scheduleZoneParser =
    DateTimeFormatterBuilder().parseCaseInsensitive().appendZoneId().toFormatter(Locale.ROOT)

internal fun scheduleZone(id: String): ZoneId = scheduleZoneParser.parse(id, ZoneId::from)

internal enum class IntervalUnit(val seconds: Long) {
    Seconds(1),
    Minutes(60),
    Hours(3600),
}

internal val RuleFields.intervalSeconds: Long?
    get() =
        interval
            .toIntOrNull()
            ?.takeIf { it > 0 }
            ?.let { it * intervalUnit.seconds }
            ?.takeIf { it <= Int.MAX_VALUE }

private val RuleFields.localDateTime: LocalDateTime?
    get() = date?.atTime(LocalTime.parse(time))?.plusNanos(subMinuteNanos)

internal val RuleFields.offsets: List<ZoneOffset>
    get() {
        val local = localDateTime ?: return emptyList()
        return try {
            scheduleZone(timezone).rules.getValidOffsets(local)
        } catch (_: DateTimeException) {
            emptyList()
        }
    }

internal val RuleFields.onceInstant: Instant?
    get() {
        val choices = offsets
        val chosen = choices.singleOrNull() ?: offset?.takeIf { it in choices } ?: return null
        return localDateTime?.toInstant(chosen)
    }

internal fun WorkflowAutomationVariant1Schedule.scheduleFields(defaultZone: String): RuleFields? =
    when (this) {
        is WorkflowAutomationVariant1ScheduleVariant1 ->
            calendarPreset()
                ?: RuleFields(
                    timezone = timezone,
                    frequency = RuleFrequency.Custom,
                    expression = cronExpression,
                )
        is WorkflowAutomationVariant1ScheduleVariant2 -> {
            val unit = IntervalUnit.entries.last { intervalSeconds % it.seconds == 0L }
            RuleFields(
                timezone = defaultZone,
                frequency = RuleFrequency.Interval,
                interval = (intervalSeconds / unit.seconds).toString(),
                intervalUnit = unit,
            )
        }
        is WorkflowAutomationVariant1ScheduleVariant3 ->
            try {
                val local = Instant.parse(atTime).atZone(scheduleZone(timezone))
                RuleFields(
                    timezone = timezone,
                    frequency = RuleFrequency.Once,
                    date = local.toLocalDate(),
                    time = local.toLocalTime().withSecond(0).withNano(0).toString(),
                    offset = local.offset,
                    subMinuteNanos = local.second * 1_000_000_000L + local.nano,
                )
            } catch (_: DateTimeException) {
                null
            }
    }

internal fun RuleFields.createSchedule(): CreateWorkflowAutomationRequestVariant1Schedule =
    when (frequency) {
        RuleFrequency.Interval ->
            CreateWorkflowAutomationRequestVariant1ScheduleVariant2(
                CreateWorkflowAutomationRequestVariant1ScheduleVariant2Type.LOOP,
                checkNotNull(intervalSeconds),
            )
        RuleFrequency.Once ->
            CreateWorkflowAutomationRequestVariant1ScheduleVariant3(
                CreateWorkflowAutomationRequestVariant1ScheduleVariant3Type.ONCE,
                checkNotNull(onceInstant).toString(),
                timezone,
            )
        else ->
            CreateWorkflowAutomationRequestVariant1ScheduleVariant1(
                CreateWorkflowAutomationRequestVariant1ScheduleVariant1Type.CRON,
                cron(),
                timezone,
            )
    }

internal fun RuleFields.updateSchedule(): UpdateWorkflowAutomationRequestVariant1Schedule =
    when (frequency) {
        RuleFrequency.Interval ->
            UpdateWorkflowAutomationRequestVariant1ScheduleVariant2(
                UpdateWorkflowAutomationRequestVariant1ScheduleVariant2Type.LOOP,
                checkNotNull(intervalSeconds),
            )
        RuleFrequency.Once ->
            UpdateWorkflowAutomationRequestVariant1ScheduleVariant3(
                UpdateWorkflowAutomationRequestVariant1ScheduleVariant3Type.ONCE,
                checkNotNull(onceInstant).toString(),
                timezone,
            )
        else ->
            UpdateWorkflowAutomationRequestVariant1ScheduleVariant1(
                UpdateWorkflowAutomationRequestVariant1ScheduleVariant1Type.CRON,
                cron(),
                timezone,
            )
    }
