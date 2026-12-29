package ai.okou.android.workflows

import ai.okou.android.api.generated.workflows.*
import ai.okou.android.api.httpError
import ai.okou.android.state.WorkflowTab
import androidx.compose.ui.text.TextRange
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

internal class WorkflowRuleRefreshTest : WorkflowModelTestFixture() {
    @Test
    fun aNewlySelectedWeeklyScheduleAdoptsMissingDaysWithoutLosingItsTime() = workflowTest {
        val (rule, editing) = editCron("0 9 * * *")
        editing.selectFrequency(RuleFrequency.Weekly)
        editing.editSchedule { it.copy(time = "10:00") }
        assertFalse(editing.draft.canSave)
        refreshRule(rule.copy(schedule = cronSchedule("0 9 * * 2")))
        assertEquals(setOf(2), editing.draft.value.schedule.weeklyDays)
        assertEquals("10:00", editing.draft.value.schedule.time)
        assertTrue(editing.draft.canSave)
    }

    @Test
    fun aLocalSetOfDaysAndAnUpdatedTimeAndZoneStayTogether() = workflowTest {
        val (rule, editing) = editCron("0 9 * * 1")
        editing.editSchedule { it.copy(weeklyDays = setOf(1, 3)) }
        refreshRule(
            rule.copy(schedule = cronSchedule("30 11 * * 2").copy(timezone = "Asia/Shanghai")),
        )
        val expected = cronSchedule("30 11 * * 1,3").copy(timezone = "Asia/Shanghai")
        assertSchedule(expected, editing.draft.value.updateRequest())
    }

    @Test
    fun customCronRetainsTheExpressionAndAdoptsAnUpdatedTimezone() = workflowTest {
        val (rule, editing) = editCron("*/10 * * * *")
        editing.expression.edit {
            replace(0, length, "*/13 * * * *")
            selection = TextRange(3)
        }
        val latest = cronSchedule("*/15 * * * *").copy(timezone = "Europe/London")
        refreshRule(rule.copy(schedule = latest))
        assertEquals(TextRange(3), editing.expression.selection)
        val expected = latest.copy(cronExpression = "*/13 * * * *")
        assertSchedule(expected, editing.draft.value.updateRequest())
    }

    @Test
    fun intervalFollowsLaterReadsOnceItsNumberAndUnitMatch() = workflowTest {
        val (_, editing) = editCron("30 10 * * *")
        editing.selectFrequency(RuleFrequency.Interval)
        editing.interval.edit { replace(0, length, "37") }
        assertTrue(editing.draft.canSave)
        refreshRule(service.intervalRule(37 * 60L))
        assertFalse(editing.draft.canSave)
        refreshRule(service.intervalRule(39 * 60L))
        assertEquals("39", editing.interval.text.toString())
        assertFalse(editing.draft.canSave)
    }

    @Test
    fun aPreviousClockTimeDoesNotPinAnAlreadyConfirmedCron() = workflowTest {
        val (daily, editing) = editCron("30 10 * * *")
        editing.selectFrequency(RuleFrequency.Custom)
        editing.expression.edit { replace(0, length, "*/13 * * * *") }
        refreshRule(daily.copy(schedule = cronSchedule("*/13 * * * *")))
        assertFalse(editing.draft.canSave)
        refreshRule(daily.copy(schedule = cronSchedule("*/17 * * * *")))
        assertEquals("*/17 * * * *", editing.expression.text.toString())
        assertFalse(editing.draft.canSave)
    }

    private fun WorkflowTestScope.editCron(
        cron: String,
    ): Pair<WorkflowAutomationVariant1, WorkflowEditSession.Rule> {
        val rule = openRule(service.weeklyRule().copy(schedule = cronSchedule(cron)))
        return rule to editRule(rule)
    }

    private fun WorkflowTestScope.refreshRule(rule: WorkflowAutomation) {
        service.setSingleRule(rule)
        reforeground()
    }

    private fun WorkflowTestScope.refreshMail(match: String) = refreshRule(service.mailRule(match))

    private fun Service.mailRule(match: String) =
        gmailRule(Json.decodeFromString<WorkflowAutomationVariant3EventConfigMatch>(match))

    private fun WorkflowTestScope.editMail(match: String): WorkflowEditSession.Rule {
        val rule = service.mailRule(match)
        service.setSingleRule(rule, setOf("gmail"))
        openWorkflow(tab = WorkflowTab.Automations)
        return editRule(rule)
    }

    @Test
    fun lostUpdateResponseStopsShowingAnErrorWhenTheSavedTimeArrives() = workflowTest {
        val (rule, editing) = editCron("0 9 * * 1")
        editing.editSchedule { it.copy(time = "10:00") }
        service.updateRule = { _, _ -> throw networkError() }
        saveAndRun(editing.draft)
        assertEquals(WorkflowWriteFailure.Network, ui.issue?.failure)
        assertTrue(ui.hasUnsavedEdits)

        refreshRule(rule.copy(schedule = cronSchedule("0 10 * * 1")))
        assertSame(editing, ui.editing)
        assertFalse(ui.hasUnsavedEdits)
        assertNull(ui.issue)
    }

    @Test
    fun rejectedDefaultScheduleHasNoConfirmedRuleToClearItsError() = workflowTest {
        openWorkflow()
        service.createRule = { _, _ -> throw httpError(400) }
        val editor = WorkflowEdit.Rule(id = null, original = RuleFields(ScheduleFields("UTC")))
        editAndSave(editor)

        assertEquals(WorkflowWriteFailure.Failed, ui.issue?.failure)
        assertEquals(editor, ui.issue?.rejectedDraft)
    }

    @Test
    fun rejectedSubjectFollowsSenderRefreshesUntilTheServerConfirmsTheSubject() = workflowTest {
        val editing = editMail("""{"from":{"contains":"alpha"}}""")
        editing.subject.edit { replace(0, length, "local") }
        service.updateRule = { _, _ -> throw httpError(400) }
        service.setSingleRule(service.mailRule("""{"from":{"contains":"beta"}}"""))
        saveAndRun(editing.draft)

        val sender = MailCondition(MailField.From, MailOperator.Contains)
        assertEquals("beta", editing.conditions.getValue(sender).single().text.toString())
        assertEquals("local", editing.subject.text.toString())
        val issue = ui.issue
        assertEquals(WorkflowWriteFailure.Failed, issue?.failure)
        assertEquals(editing.draft, issue?.rejectedDraft)
        reforeground()
        assertSame(issue, ui.issue)

        refreshMail("""{"from":{"contains":"beta"},"subject":{"contains":"local"}}""")
        assertFalse(ui.hasUnsavedEdits)
        assertNull(ui.issue)
    }
}

// The picker resolves zone aliases with Android ICU.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class WorkflowZoneRefreshTest : WorkflowModelTestFixture() {
    @Test
    fun customCronUsesTheConfirmedZoneEvenWhenItStartedInAnotherZone() = workflowTest {
        val stored = cronSchedule("00 09 * * 1")
        val rule = openRule(service.weeklyRule().copy(schedule = stored))
        val editing = editRule(rule)
        editing.editSchedule { it.copy(timezone = "Asia/Tokyo") }
        editing.selectFrequency(RuleFrequency.Custom)
        editing.expression.edit { replace(0, length, stored.cronExpression) }
        assertTrue(editing.draft.canSave)
        editing.editSchedule { it.copy(timezone = "Etc/UTC") }
        assertFalse(editing.draft.changed)
        editing.expression.edit { replace(0, length, "0 9 * * 1") }
        assertFalse(editing.draft.canSave)

        val expected = cronSchedule("*/17 * * * *")
        editing.expression.edit { replace(0, length, expected.cronExpression) }
        service.updateRule = { _, request ->
            assertSchedule(expected, request)
            rule.copy(schedule = expected)
        }
        saveAndRun(editing.draft)
        assertNull(ui.editor)
    }

    @Test
    fun customCronAdoptsAConfirmedAliasFromARefreshedPreset() = workflowTest {
        val stored = cronSchedule("0 9 * * *")
        val rule =
            openRule(service.weeklyRule().copy(schedule = stored.copy(timezone = "Asia/Tokyo")))
        val editing = editRule(rule)
        editing.selectFrequency(RuleFrequency.Custom)
        editing.expression.edit { replace(0, length, stored.cronExpression) }
        editing.editSchedule { it.copy(timezone = "Etc/UTC") }
        assertTrue(editing.draft.canSave)

        service.setSingleRule(rule.copy(schedule = stored))
        reforeground()
        assertFalse(editing.draft.canSave)
        editing.editSchedule { it.copy(timezone = "Africa/Dakar") }
        assertTrue(editing.draft.canSave)
    }
}

internal inline fun <reified T> assertSchedule(
    expected: T,
    request: UpdateWorkflowAutomationRequest,
) =
    assertEquals(
        Json.encodeToJsonElement(expected),
        Json.encodeToJsonElement(request).jsonObject["schedule"],
    )
