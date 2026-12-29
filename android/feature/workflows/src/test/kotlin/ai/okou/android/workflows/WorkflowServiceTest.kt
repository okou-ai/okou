package ai.okou.android.workflows

import ai.okou.android.*
import ai.okou.android.api.generated.workflows.*
import ai.okou.android.preferences.timezoneOffsetLabel
import java.time.Instant
import java.time.LocalDate
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test

class WorkflowServiceTest {
    private val date = "2026-12-18T00:00:00.000Z"

    @Test
    fun newScheduleIsPausedAndUsesLocalWallTime() {
        val rule = RuleFields(ScheduleFields(time = "09:35", timezone = "Asia/Shanghai"))
        val body = Json.encodeToJsonElement(rule.createRequest())
        assertEquals(
            Json.parseToJsonElement(
                """{"schedule":{"type":"cron","cronExpression":"35 9 * * 1-5","timezone":"Asia/Shanghai"},"enabled":false}""",
            ),
            body,
        )
    }

    @Test
    fun intervalUsesSecondsAndRejectsOverflow() {
        val fields =
            ScheduleFields(
                timezone = "UTC",
                frequency = RuleFrequency.Interval,
                interval = "2",
                intervalUnit = IntervalUnit.Hours,
            )
        assertEquals(
            Json.parseToJsonElement(
                """{"schedule":{"type":"loop","intervalSeconds":7200},"enabled":false}""",
            ),
            Json.encodeToJsonElement(RuleFields(fields).createRequest()),
        )
        assertTrue(
            fields.matchesDraft(
                fields.copy(
                    timezone = "Europe/Paris",
                    interval = "120",
                    intervalUnit = IntervalUnit.Minutes,
                ),
            ),
        )
        for (bad in listOf("0", "-1", "1.5", "2147483647")) assertFalse(
            fields.copy(interval = bad).valid,
        )
    }

    @Test
    fun onceRejectsGapsAndRoundTripsBothRepeatedInstantsWithSeconds() {
        val zone = "america/new_york"
        val gap =
            ScheduleFields(
                timezone = zone,
                frequency = RuleFrequency.Once,
                date = LocalDate.of(2030, 3, 10),
                time = "02:15",
            )
        assertNull(gap.once?.instant)
        val london =
            gap.copy(timezone = "Europe/London", date = LocalDate.of(2030, 10, 27), time = "01:15")
        val expectedList = listOf("UTC+1", "UTC+0")
        assertEquals(expectedList, checkNotNull(london.once).offsets.map(::timezoneOffsetLabel))
        val shanghai = gap.copy(timezone = "asia/shanghai")
        assertEquals(Instant.parse("2030-03-09T18:15:00Z"), shanghai.once?.instant)
        assertNull(shanghai.copy(timezone = "Unknown/Region").once?.instant)
        for (at in listOf("2030-11-03T05:30:25.123Z", "2030-11-03T06:30:25.123Z")) {
            val schedule =
                WorkflowAutomationVariant1ScheduleVariant3(
                    WorkflowAutomationVariant1ScheduleVariant3Type.ONCE,
                    at,
                    zone,
                )
            val fields = checkNotNull(schedule.scheduleFields("UTC"))
            assertEquals("01:30", fields.time)
            assertNull(fields.copy(offset = null).once?.instant)
            assertEquals(Instant.parse(at), fields.once?.instant)
            assertSchedule(schedule, RuleFields(fields).updateRequest())
        }
    }

    @Test
    fun switchingToTheSameSubmittedCronDoesNotEnableSave() {
        for (cron in listOf("0 9 * * 1-5", "15 7 * * *", "5 23 31 * *", "20 17 * * 1,3")) {
            val preset = checkNotNull(storedSchedule(cron).calendarPreset())
            val custom = preset.copy(frequency = RuleFrequency.Custom, expression = cron)
            val edit = WorkflowEdit.Rule("existing", RuleFields(preset), RuleFields(custom))
            assertEquals(edit.original.updateRequest(), edit.value.updateRequest())
            assertEquals(edit.original.createRequest(), edit.value.createRequest())
            assertAllFalse(edit.changed, edit.canSave)

            assertTrue(edit.withSchedule(custom.copy(timezone = "UTC")).canSave)
            assertTrue(edit.withSchedule(custom.copy(expression = "0 12 * * *")).canSave)
            val blank = edit.withSchedule(custom.copy(expression = ""))
            assertTrue(blank.changed)
            assertFalse(blank.canSave)
        }
    }

    private fun storedSchedule(expression: String) =
        WorkflowAutomationVariant1ScheduleVariant1(
            WorkflowAutomationVariant1ScheduleVariant1Type.CRON,
            expression,
            "Asia/Kathmandu",
        )
}
