package ai.okou.android.workflows

import ai.okou.android.api.generated.WorkflowAutomationVariant1ScheduleVariant1
import ai.okou.android.api.generated.WorkflowAutomationVariant1ScheduleVariant1Type
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkflowRulesTest {
    @Test
    fun newScheduleIsPausedAndUsesLocalWallTime() {
        val rule = RuleFields(time = "09:35", timezone = "Asia/Shanghai")
        val body = Json.encodeToJsonElement(rule.createRequest())
        assertEquals(
            Json.parseToJsonElement(
                """{"schedule":{"type":"cron","cronExpression":"35 9 * * 1-5","timezone":"Asia/Shanghai"},"enabled":false}""",
            ),
            body,
        )
    }

    @Test
    fun existingCalendarPresetsRoundTripTheClockTimeAndTimezone() {
        val cases =
            listOf(
                Triple("5 23 * * *", RuleFrequency.Daily, "5 23 * * *"),
                Triple("005 023 * * *", RuleFrequency.Daily, "5 23 * * *"),
                Triple("5 23 * * 1-5", RuleFrequency.Weekdays, "5 23 * * 1-5"),
                Triple("05 23 * * 7", RuleFrequency.Weekly, "5 23 * * 0"),
                Triple("5 23 * * 01,006-007", RuleFrequency.Weekly, "5 23 * * 1,6,0"),
                Triple("5 23 * * 6-7,3,0", RuleFrequency.Weekly, "5 23 * * 3,6,0"),
                Triple("5 23 * * 1,2,3,4,5", RuleFrequency.Weekly, "5 23 * * 1,2,3,4,5"),
                Triple("5 23 * * 0-7", RuleFrequency.Weekly, "5 23 * * 1,2,3,4,5,6,0"),
                Triple("5 23 29 * *", RuleFrequency.Monthly, "5 23 29 * *"),
                Triple("5 23 31 * *", RuleFrequency.Monthly, "5 23 31 * *"),
                Triple("5 23 031 * *", RuleFrequency.Monthly, "5 23 31 * *"),
            )
        for ((storedCron, frequency, submittedCron) in cases) {
            val preset = checkNotNull(storedSchedule(storedCron).calendarPreset())
            assertEquals(frequency, preset.frequency)
            assertEquals("23:05", preset.time)
            assertTrue(preset.valid)
            val schedule =
                Json.encodeToJsonElement(preset.updateRequest())
                    .jsonObject
                    .getValue("schedule")
                    .jsonObject
            assertEquals(submittedCron, schedule.getValue("cronExpression").jsonPrimitive.content)
            assertEquals("Asia/Kathmandu", schedule.getValue("timezone").jsonPrimitive.content)
        }
    }

    @Test
    fun schedulesOutsideThePresetsCannotBeRewrittenByTheEditor() {
        val otherExpressions =
            listOf(
                "*/30 9 * * 1-5",
                "0 9 31 12 *",
                "0 9 12 * 1",
                "0 0 9 * * 1",
                "0 9 * * 5-1",
                "0 9 * * 2#1",
                "0 9 L * *",
                "0 9 32 * *",
            )
        for (expression in otherExpressions) {
            assertNull(expression, storedSchedule(expression).calendarPreset())
        }
    }

    @Test
    fun saveChecksOnlyTheActiveFrequencyValues() {
        val baseline = checkNotNull(storedSchedule("0 9 * * 1,4,0").calendarPreset())
        val editor = WorkflowEdit.Rule(id = "weekly", original = baseline)
        val sameDays = baseline.copy(weeklyDays = setOf(7, 4, 1), monthDay = 31)
        assertFalse(editor.copy(value = sameDays).changed)
        assertFalse(editor.copy(value = sameDays).canSave)
        assertTrue(editor.copy(value = sameDays.copy(timezone = "UTC")).canSave)

        val noDays = editor.copy(value = baseline.copy(weeklyDays = emptySet()))
        assertTrue(noDays.changed)
        assertFalse(noDays.canSave)
        val monthly = baseline.copy(frequency = RuleFrequency.Monthly)
        val newMonthly = WorkflowEdit.Rule(id = null, original = monthly)
        assertFalse(newMonthly.canSave)
        assertTrue(newMonthly.copy(value = monthly.copy(monthDay = 31)).canSave)
    }

    private fun storedSchedule(expression: String) =
        WorkflowAutomationVariant1ScheduleVariant1(
            WorkflowAutomationVariant1ScheduleVariant1Type.CRON,
            expression,
            "Asia/Kathmandu",
        )

    @Test
    fun eventRuleUpdatesSendOnlyTheEditableConfiguration() {
        val gmail =
            RuleFields(trigger = EditableTrigger.Gmail, subject = " Release ", timezone = "UTC")
        assertEquals(
            Json.parseToJsonElement(
                """{"eventConfig":{"provider":"gmail","event":"new_message","match":{"subject":{"contains":" Release "}}}}""",
            ),
            Json.encodeToJsonElement(gmail.updateRequest()),
        )

        val calendar =
            RuleFields(trigger = EditableTrigger.Calendar, calendarId = "primary", timezone = "UTC")
        assertEquals(
            Json.parseToJsonElement(
                """{"eventConfig":{"provider":"google-calendar","event":"event_created","calendarId":"primary"}}""",
            ),
            Json.encodeToJsonElement(calendar.updateRequest()),
        )
    }

    @Test
    fun workflowMetadataCanBeEditedWithoutAnInstruction() {
        assertTrue(
            InstructionsFields(title = "Release review", purpose = "Check copy", instruction = "")
                .valid,
        )
    }
}
