package ai.okou.android.workflows

import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant11
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant11EventConfig
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant11EventConfigEvent
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant11EventConfigProvider
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant11EventType
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant11Kind
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant1ScheduleVariant1
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant1ScheduleVariant1Type
import ai.okou.android.api.generated.workflows.WorkflowDetail
import ai.okou.android.api.generated.workflows.WorkflowDetailVisibility
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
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

    @Test
    fun calendarRuleSessionPreservesWhitespaceEditsAcrossReadbacks() {
        fun detail(calendarId: String): WorkflowDetail {
            val automation =
                WorkflowAutomationVariant11(
                    id = "cal-rule",
                    ownerUserId = "user-1",
                    enabled = false,
                    chatThreadId = null,
                    nextRunAt = null,
                    lastRunAt = null,
                    official = null,
                    kind = WorkflowAutomationVariant11Kind.EVENT,
                    eventType = WorkflowAutomationVariant11EventType.GOOGLE_CALENDAR_EVENT_CREATED,
                    eventConfig =
                        WorkflowAutomationVariant11EventConfig(
                            provider =
                                WorkflowAutomationVariant11EventConfigProvider.GOOGLE_CALENDAR,
                            event = WorkflowAutomationVariant11EventConfigEvent.EVENT_CREATED,
                            calendarId = calendarId,
                        ),
                    schedule = JsonNull,
                    scheduleSummary = JsonNull,
                )
            return WorkflowDetail(
                id = "wf-1",
                name = "release-check",
                displayName = "Release check",
                description = null,
                visibility = WorkflowDetailVisibility.PRIVATE,
                ownerUserId = "user-1",
                createdAt = "2026-01-01T00:00:00Z",
                canManage = true,
                canPublish = false,
                official = null,
                importSource = null,
                createdByUserId = "user-1",
                updatedByUserId = "user-1",
                updatedAt = "2026-01-01T00:00:00Z",
                instruction = "Run checks",
                files = null,
                recap = null,
                fileContents = null,
                automations = listOf(automation),
            )
        }

        val initial = checkNotNull(detail("primary").automations.single().editableRule("UTC"))
        val session = WorkflowEditSession.Rule(initial)
        session.calendarId.edit { replace(0, length, "  primary  ") }
        assertFalse(session.draft.changed)
        assertFalse(session.draft.canSave)
        assertTrue(session.draft.hasRawInputChange)

        assertTrue(session.receiveConfirmed(detail("team@group.calendar.google.com")))
        assertEquals("  primary  ", session.calendarId.text.toString())
        assertEquals("team@group.calendar.google.com", session.draft.original.calendarId)
        assertTrue(session.draft.changed)
        assertTrue(session.draft.canSave)

        session.calendarId.edit { replace(0, length, "team@group.calendar.google.com") }
        assertFalse(session.draft.hasRawInputChange)
        assertTrue(session.receiveConfirmed(detail("ops@group.calendar.google.com")))
        assertEquals("ops@group.calendar.google.com", session.calendarId.text.toString())
        assertFalse(session.draft.canSave)
    }
}
