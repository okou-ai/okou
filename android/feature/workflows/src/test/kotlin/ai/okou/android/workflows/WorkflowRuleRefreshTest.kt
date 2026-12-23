package ai.okou.android.workflows

import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant1ScheduleVariant2
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant1ScheduleVariant2Type
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant1ScheduleVariant3
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant1ScheduleVariant3Type
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant3EventConfigMatch
import ai.okou.android.state.WorkflowTab
import androidx.compose.ui.text.TextRange
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

internal class WorkflowRuleRefreshTest : WorkflowModelTestFixture() {
    @Test
    fun savingAChangedTimeIncludesTheWeekdayReceivedWhileAnotherFrequencyWasOpen() = workflowTest {
        val rule = openRule(service.weeklyRule().copy(schedule = cronSchedule("0 9 * * 1")))
        model.edit(checkNotNull(rule.editableRule("UTC")))
        val editing = ui.editing as WorkflowEditSession.Rule
        editing.editSchedule { it.copy(time = "10:00") }
        editing.selectFrequency(RuleFrequency.Interval)
        service.setSingleRule(rule.copy(schedule = cronSchedule("0 9 * * 2")))
        reforeground()
        assertEquals(RuleFrequency.Interval, editing.draft.value.schedule.frequency)
        editing.selectFrequency(RuleFrequency.Weekly)
        val expected = cronSchedule("0 10 * * 2")
        assertEquals(setOf(2), editing.draft.value.schedule.weeklyDays)
        assertEquals("10:00", editing.draft.value.schedule.time)
        service.updateRule = { _, request ->
            assertEquals(
                Json.encodeToJsonElement(expected),
                Json.encodeToJsonElement(request).jsonObject["schedule"],
            )
            rule.copy(schedule = expected)
        }
        saveAndRun(editing.draft)
        assertNull(ui.editor)
    }

    @Test
    fun aLocalTimeCanBeRevertedOrConfirmedAlongsideANewWeekday() = workflowTest {
        val rule = openRule(service.weeklyRule().copy(schedule = cronSchedule("0 9 * * 1")))
        model.edit(checkNotNull(rule.editableRule("UTC")))
        val editing = ui.editing as WorkflowEditSession.Rule
        fun pick(time: String) {
            editing.editSchedule { it.copy(time = time) }
        }
        pick("10:00")
        service.setSingleRule(rule.copy(schedule = cronSchedule("0 9 * * 2")))
        reforeground()
        assertEquals(setOf(2), editing.draft.value.schedule.weeklyDays)
        assertEquals("10:00", editing.draft.value.schedule.time)
        pick("09:00")
        assertFalse(editing.draft.canSave)
        assertFalse(ui.hasUnsavedEdits)

        pick("10:00")
        service.setSingleRule(rule.copy(schedule = cronSchedule("0 10 * * 3")))
        reforeground()
        assertEquals(setOf(3), editing.draft.value.schedule.weeklyDays)
        assertFalse(editing.draft.canSave)
        service.setSingleRule(rule.copy(schedule = cronSchedule("0 11 * * 3")))
        reforeground()
        assertEquals("11:00", editing.draft.value.schedule.time)
        assertFalse(ui.hasUnsavedEdits)
    }

    @Test
    fun selectingAnIntervalDoesNotTurnItsDefaultIntoAnEdit() = workflowTest {
        val rule = openRule(service.weeklyRule().copy(schedule = cronSchedule("0 9 * * *")))
        model.edit(checkNotNull(rule.editableRule("UTC")))
        val editing = ui.editing as WorkflowEditSession.Rule
        editing.selectFrequency(RuleFrequency.Interval)
        assertEquals("15", editing.interval.text.toString())
        service.setSingleRule(service.intervalRule(41 * 60L))
        reforeground()
        assertEquals("41", editing.interval.text.toString())
        assertFalse(editing.draft.canSave)
        editing.interval.edit { replace(0, length, "15") }
        service.setSingleRule(service.intervalRule(3600))
        reforeground()
        assertEquals("15", editing.interval.text.toString())
        assertEquals(IntervalUnit.Minutes, editing.draft.value.schedule.intervalUnit)
        assertEquals(900L, editing.draft.value.schedule.intervalSeconds)
        assertTrue(editing.draft.canSave)
    }

    @Test
    fun aNewlySelectedWeeklyScheduleAdoptsMissingDaysWithoutLosingItsTime() = workflowTest {
        val rule = openRule(service.weeklyRule().copy(schedule = cronSchedule("0 9 * * *")))
        model.edit(checkNotNull(rule.editableRule("UTC")))
        val editing = ui.editing as WorkflowEditSession.Rule
        editing.selectFrequency(RuleFrequency.Weekly)
        editing.editSchedule { it.copy(time = "10:00") }
        assertFalse(editing.draft.canSave)
        service.setSingleRule(rule.copy(schedule = cronSchedule("0 9 * * 2")))
        reforeground()
        assertEquals(setOf(2), editing.draft.value.schedule.weeklyDays)
        assertEquals("10:00", editing.draft.value.schedule.time)
        assertTrue(editing.draft.canSave)
    }

    @Test
    fun aLocalSetOfDaysAndAnUpdatedTimeAndZoneStayTogether() = workflowTest {
        val rule = openRule(service.weeklyRule().copy(schedule = cronSchedule("0 9 * * 1")))
        model.edit(checkNotNull(rule.editableRule("UTC")))
        val editing = ui.editing as WorkflowEditSession.Rule
        editing.editSchedule { it.copy(weeklyDays = setOf(1, 3)) }
        service.setSingleRule(
            rule.copy(schedule = cronSchedule("30 11 * * 2").copy(timezone = "Asia/Shanghai")),
        )
        reforeground()
        val expected = cronSchedule("30 11 * * 1,3").copy(timezone = "Asia/Shanghai")
        assertEquals(
            Json.encodeToJsonElement(expected),
            Json.encodeToJsonElement(editing.draft.value.updateRequest()).jsonObject["schedule"],
        )
    }

    @Test
    fun customCronRetainsTheExpressionAndAdoptsAnUpdatedTimezone() = workflowTest {
        val rule = openRule(service.weeklyRule().copy(schedule = cronSchedule("*/10 * * * *")))
        model.edit(checkNotNull(rule.editableRule("UTC")))
        val editing = ui.editing as WorkflowEditSession.Rule
        editing.expression.edit {
            replace(0, length, "*/13 * * * *")
            selection = TextRange(3)
        }
        val latest = cronSchedule("*/15 * * * *").copy(timezone = "Europe/London")
        service.setSingleRule(rule.copy(schedule = latest))
        reforeground()
        assertEquals(TextRange(3), editing.expression.selection)
        assertEquals(
            Json.encodeToJsonElement(latest.copy(cronExpression = "*/13 * * * *")),
            Json.encodeToJsonElement(editing.draft.value.updateRequest()).jsonObject["schedule"],
        )
    }

    @Test
    fun refreshingDailyKeepsEachOtherFrequencyDraftOutOfTheSubmittedSchedule() = workflowTest {
        val rule = openRule(service.weeklyRule().copy(schedule = cronSchedule("0 9 * * *")))
        model.edit(checkNotNull(rule.editableRule("UTC")))
        val editing = ui.editing as WorkflowEditSession.Rule

        editing.selectFrequency(RuleFrequency.Interval)
        editing.interval.edit {
            replace(0, length, "37")
            selection = TextRange(1)
        }
        editing.editSchedule { it.copy(intervalUnit = IntervalUnit.Hours) }
        editing.selectFrequency(RuleFrequency.Custom)
        editing.expression.edit { replace(0, length, "*/13 * * * *") }
        editing.selectFrequency(RuleFrequency.Once)
        val date = LocalDate.of(2099, 4, 22)
        editing.editSchedule { it.copy(date = date, time = "11:45") }
        editing.selectFrequency(RuleFrequency.Daily)
        assertFalse(editing.draft.canSave)

        val latest = rule.copy(schedule = cronSchedule("0 10 * * *"))
        service.setSingleRule(latest)
        reforeground()
        assertSame(editing, ui.editing)
        assertEquals("10:00", editing.draft.value.schedule.time)
        assertFalse(editing.draft.canSave)

        editing.selectFrequency(RuleFrequency.Once)
        assertEquals(date, editing.draft.value.schedule.date)
        assertEquals("11:45", editing.draft.value.schedule.time)
        editing.selectFrequency(RuleFrequency.Custom)
        assertEquals("*/13 * * * *", editing.expression.text.toString())
        editing.selectFrequency(RuleFrequency.Interval)
        assertEquals("37", editing.interval.text.toString())
        assertEquals(TextRange(1), editing.interval.selection)
        assertEquals(IntervalUnit.Hours, editing.draft.value.schedule.intervalUnit)
        assertTrue(editing.draft.canSave)
        service.updateRule = { _, request ->
            val schedule =
                WorkflowAutomationVariant1ScheduleVariant2(
                    WorkflowAutomationVariant1ScheduleVariant2Type.LOOP,
                    37 * 3600L,
                )
            assertEquals(
                Json.encodeToJsonElement(schedule),
                Json.encodeToJsonElement(request).jsonObject["schedule"],
            )
            latest.copy(schedule = schedule)
        }
        saveAndRun(editing.draft)
        assertNull(ui.editor)
    }

    @Test
    fun visitingAnIntervalDoesNotOverrideANewlyConfirmedDuration() = workflowTest {
        val daily = openRule(service.weeklyRule().copy(schedule = cronSchedule("0 9 * * *")))
        model.edit(checkNotNull(daily.editableRule("UTC")))
        val editing = ui.editing as WorkflowEditSession.Rule
        editing.selectFrequency(RuleFrequency.Interval)
        assertEquals("15", editing.interval.text.toString())
        editing.selectFrequency(RuleFrequency.Custom)
        editing.expression.edit { replace(0, length, "0 9 * * *") }
        assertFalse(editing.draft.canSave)

        service.setSingleRule(service.intervalRule(41 * 60L))
        reforeground()
        assertEquals(RuleFrequency.Custom, editing.draft.value.schedule.frequency)
        assertTrue(editing.draft.canSave)
        editing.selectFrequency(RuleFrequency.Interval)
        assertEquals("41", editing.interval.text.toString())
        assertFalse(editing.draft.canSave)

        // Typing the same number as the old default is now an edit against 41.
        editing.interval.edit { replace(0, length, "15") }
        editing.selectFrequency(RuleFrequency.Custom)
        service.setSingleRule(service.intervalRule(43 * 60L))
        reforeground()
        editing.selectFrequency(RuleFrequency.Interval)
        assertEquals("15", editing.interval.text.toString())
        assertTrue(editing.draft.canSave)
    }

    @Test
    fun returningToTheConfirmedFrequencyFollowsRefreshUnlessItsInputWasEdited() = workflowTest {
        val initial = openRule(service.intervalRule(3600))
        model.edit(checkNotNull(initial.editableRule("UTC")))
        val editing = ui.editing as WorkflowEditSession.Rule
        editing.selectFrequency(RuleFrequency.Daily)
        service.setSingleRule(service.intervalRule(7200))
        reforeground()
        assertEquals(RuleFrequency.Daily, editing.draft.value.schedule.frequency)
        editing.selectFrequency(RuleFrequency.Interval)
        assertEquals("2", editing.interval.text.toString())
        assertFalse(editing.draft.canSave)

        editing.interval.edit { replace(0, length, "3") }
        editing.selectFrequency(RuleFrequency.Daily)
        service.setSingleRule(service.intervalRule(14400))
        reforeground()
        editing.selectFrequency(RuleFrequency.Interval)
        assertEquals("3", editing.interval.text.toString())
        assertTrue(editing.draft.canSave)

        editing.selectFrequency(RuleFrequency.Daily)
        service.setSingleRule(service.intervalRule(10800))
        reforeground()
        service.setSingleRule(service.intervalRule(18000))
        reforeground()
        assertEquals(RuleFrequency.Daily, editing.draft.value.schedule.frequency)
        editing.selectFrequency(RuleFrequency.Interval)
        assertEquals("5", editing.interval.text.toString())
        assertFalse(editing.draft.canSave)
    }

    @Test
    fun intervalFollowsLaterReadsOnceItsNumberAndUnitMatch() = workflowTest {
        val daily = openRule(service.weeklyRule().copy(schedule = cronSchedule("30 10 * * *")))
        model.edit(checkNotNull(daily.editableRule("UTC")))
        val editing = ui.editing as WorkflowEditSession.Rule
        editing.selectFrequency(RuleFrequency.Interval)
        editing.interval.edit { replace(0, length, "37") }
        assertTrue(editing.draft.canSave)
        service.setSingleRule(service.intervalRule(37 * 60L))
        reforeground()
        assertFalse(editing.draft.canSave)
        service.setSingleRule(service.intervalRule(39 * 60L))
        reforeground()
        assertEquals("39", editing.interval.text.toString())
        assertFalse(editing.draft.canSave)
    }

    @Test
    fun aPreviousClockTimeDoesNotPinAnAlreadyConfirmedCron() = workflowTest {
        val daily = openRule(service.weeklyRule().copy(schedule = cronSchedule("30 10 * * *")))
        model.edit(checkNotNull(daily.editableRule("UTC")))
        val editing = ui.editing as WorkflowEditSession.Rule
        editing.selectFrequency(RuleFrequency.Custom)
        editing.expression.edit { replace(0, length, "*/13 * * * *") }
        service.setSingleRule(daily.copy(schedule = cronSchedule("*/13 * * * *")))
        reforeground()
        assertFalse(editing.draft.canSave)
        service.setSingleRule(daily.copy(schedule = cronSchedule("*/17 * * * *")))
        reforeground()
        assertEquals("*/17 * * * *", editing.expression.text.toString())
        assertFalse(editing.draft.canSave)
    }

    @Test
    fun revertingAOnceTimeRestoresPrecisionAndFollowsTheNextUpdate() = workflowTest {
        fun once(hour: String) =
            service
                .weeklyRule()
                .copy(
                    schedule =
                        WorkflowAutomationVariant1ScheduleVariant3(
                            WorkflowAutomationVariant1ScheduleVariant3Type.ONCE,
                            "2099-06-02T${hour}:00:47.123Z",
                            "UTC",
                        ),
                )
        val initial = openRule(once("09"))
        model.edit(checkNotNull(initial.editableRule("UTC")))
        val editing = ui.editing as WorkflowEditSession.Rule
        fun pick(time: String) {
            editing.editSchedule { it.copy(time = time) }
        }
        pick("10:00")
        assertTrue(editing.draft.canSave)
        assertEquals("2099-06-02T10:00:00Z", editing.draft.value.schedule.once?.instant.toString())
        pick("09:00")
        assertEquals(
            "2099-06-02T09:00:47.123Z",
            editing.draft.value.schedule.once?.instant.toString(),
        )
        assertFalse(editing.draft.canSave)
        pick("10:00")
        service.setSingleRule(once("10"))
        reforeground()
        assertEquals(
            "2099-06-02T10:00:47.123Z",
            editing.draft.value.schedule.once?.instant.toString(),
        )
        assertFalse(editing.draft.canSave)
        service.setSingleRule(once("11"))
        reforeground()
        assertEquals("11:00", editing.draft.value.schedule.time)
        assertFalse(editing.draft.canSave)
    }

    @Test
    fun equivalentCustomCronKeepsItsInputAndComparesWithTheLatestPreset() = workflowTest {
        val cron = "00 09 * * *"
        val rule = openRule(service.weeklyRule().copy(schedule = cronSchedule("0 8 * * *")))
        model.edit(checkNotNull(rule.editableRule("UTC")))
        val editing = ui.editing as WorkflowEditSession.Rule
        editing.selectFrequency(RuleFrequency.Custom)
        editing.expression.edit { replace(0, length, cron) }
        assertTrue(editing.draft.canSave)
        service.setSingleRule(rule.copy(schedule = cronSchedule(cron)))
        reforeground()
        assertEquals(cron, editing.expression.text.toString())
        assertFalse(editing.draft.canSave)
        service.setSingleRule(rule.copy(schedule = cronSchedule("0 11 * * *")))
        reforeground()
        assertEquals(RuleFrequency.Custom, editing.draft.value.schedule.frequency)
        assertEquals(cron, editing.expression.text.toString())
        assertTrue(editing.draft.canSave)
        editing.selectFrequency(RuleFrequency.Daily)
        assertEquals("11:00", editing.draft.value.schedule.time)
        assertFalse(editing.draft.canSave)
    }

    private fun Service.mailRule(match: String) =
        gmailRule(Json.decodeFromString<WorkflowAutomationVariant3EventConfigMatch>(match))

    private fun WorkflowTestScope.editMail(match: String): WorkflowEditSession.Rule {
        val rule = service.mailRule(match)
        service.setSingleRule(rule, setOf("gmail"))
        openWorkflow(tab = WorkflowTab.Automations)
        model.edit(checkNotNull(rule.editableRule("UTC")))
        return ui.editing as WorkflowEditSession.Rule
    }

    @Test
    fun lostUpdateResponseStopsShowingAnErrorWhenTheSavedTimeArrives() = workflowTest {
        val rule = openRule(service.weeklyRule().copy(schedule = cronSchedule("0 9 * * 1")))
        model.edit(checkNotNull(rule.editableRule("UTC")))
        val editing = ui.editing as WorkflowEditSession.Rule
        editing.editSchedule { it.copy(time = "10:00") }
        service.updateRule = { _, _ -> throw networkError() }
        saveAndRun(editing.draft)
        assertEquals(WorkflowWriteFailure.Network, ui.issue?.failure)
        assertTrue(ui.hasUnsavedEdits)

        service.setSingleRule(rule.copy(schedule = cronSchedule("0 10 * * 1")))
        reforeground()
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

        service.setSingleRule(
            service.mailRule("""{"from":{"contains":"beta"},"subject":{"contains":"local"}}"""),
        )
        reforeground()
        assertFalse(ui.hasUnsavedEdits)
        assertNull(ui.issue)
    }

    @Test
    fun savingSenderIncludesTheExclusionReceivedDuringEditing() = workflowTest {
        val editing = editMail("""{"from":{"contains":"alpha"}}""")
        val sender = MailCondition(MailField.From, MailOperator.Contains)
        val input = editing.conditions.getValue(sender).single()
        input.edit {
            replace(0, length, "beta")
            selection = TextRange(1, 3)
        }
        service.setSingleRule(
            service.mailRule(
                """{"from":{"contains":"alpha"},"body":{"doesNotContain":"internal"}}""",
            ),
        )
        reforeground()

        assertSame(input, editing.conditions.getValue(sender).single())
        assertEquals(TextRange(1, 3), input.selection)
        val exclusion = MailCondition(MailField.Body, MailOperator.Excludes)
        assertEquals("internal", editing.conditions.getValue(exclusion).single().text.toString())
        val expected =
            service.mailRule(
                """{"from":{"contains":"beta"},"body":{"doesNotContain":"internal"}}""",
            )
        service.updateRule = { _, request ->
            assertEquals(
                Json.encodeToJsonElement(expected.eventConfig),
                Json.encodeToJsonElement(request).jsonObject["eventConfig"],
            )
            expected
        }
        saveAndRun(editing.draft)
        assertNull(ui.editor)
    }

    @Test
    fun refreshMergesEditsAndRemovalsPerConditionUntilTheServerCatchesUp() = workflowTest {
        val editing =
            editMail(
                """{"subject":{"contains":"old"},"from":{"contains":"remove"},"body":{"containsAny":["a","b"]},"cc":{"contains":"team"}}""",
            )
        val from = MailCondition(MailField.From, MailOperator.Contains)
        val body = MailCondition(MailField.Body, MailOperator.AnyOf)
        editing.changeTerms(from, emptyList())
        editing.conditions.getValue(body).last().edit { replace(0, length, "mine") }
        service.setSingleRule(
            service.mailRule(
                """{"subject":{"contains":"new"},"from":{"contains":"changed"},"body":{"containsAny":["other"]}}""",
            ),
        )
        reforeground()
        assertEquals("new", editing.subject.text.toString())
        assertEquals(mapOf(body to listOf("a", "mine")), editing.draft.value.conditions)
        assertTrue(editing.draft.canSave)

        service.setSingleRule(
            service.mailRule(
                """{"subject":{"contains":"new"},"body":{"containsAny":["a","mine"]}}""",
            ),
        )
        reforeground()
        assertFalse(editing.draft.canSave)
        editing.subject.edit { replace(0, length, "local") }
        service.setSingleRule(service.mailRule("""{"subject":{"contains":"remote"}}"""))
        reforeground()
        assertEquals("local", editing.draft.value.subject)
        assertTrue(editing.conditions.isEmpty())
    }

    @Test
    fun removingTheLastConditionNeverOptsIntoAllMailOnRefresh() = workflowTest {
        val editing = editMail("""{"from":{"contains":"old"}}""")
        editing.changeTerms(MailCondition(MailField.From, MailOperator.Contains), emptyList())
        service.setSingleRule(service.gmailRule(null))
        reforeground()
        assertFalse(editing.draft.value.allMail)
        assertFalse(editing.draft.canSave)

        service.setSingleRule(service.mailRule("""{"to":{"contains":"team"}}"""))
        reforeground()
        assertFalse(editing.draft.value.allMail)
        assertFalse(editing.draft.canSave)
        assertEquals(1, editing.conditions.size)
        editing.changeTerms(MailCondition(MailField.To, MailOperator.Contains), emptyList())
        model.editRuleOptions(editing) { it.copy(value = it.value.copy(allMail = true)) }
        service.setSingleRule(service.mailRule("""{"subject":{"contains":"remote"}}"""))
        reforeground()
        assertTrue(editing.draft.value.allMail)
        assertEquals("", editing.subject.text.toString())
        assertTrue(editing.draft.canSave)
    }
}

// The picker resolves zone aliases with Android ICU.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class WorkflowZoneRefreshTest : WorkflowModelTestFixture() {
    @Test
    fun switchingRepeatedTimesDropsSecondsAndReturningRestoresTheConfirmedPrecision() =
        workflowTest {
            val initial =
                WorkflowAutomationVariant1ScheduleVariant3(
                    WorkflowAutomationVariant1ScheduleVariant3Type.ONCE,
                    "2099-11-01T05:30:25.123Z",
                    "America/New_York",
                )
            val rule = openRule(service.weeklyRule().copy(schedule = initial))
            model.edit(checkNotNull(rule.editableRule("UTC")))
            val editing = ui.editing as WorkflowEditSession.Rule

            fun chooseOccurrence(hours: Int, expected: String) {
                editing.editSchedule { it.copy(offset = ZoneOffset.ofHours(hours)) }
                assertEquals(
                    Json.encodeToJsonElement(initial.copy(atTime = expected)),
                    Json.encodeToJsonElement(editing.draft.value.updateRequest())
                        .jsonObject["schedule"],
                )
                assertEquals(expected != initial.atTime, editing.draft.canSave)
            }

            chooseOccurrence(-5, "2099-11-01T06:30:00Z")
            chooseOccurrence(-4, initial.atTime)
            editing.editSchedule { it.copy(time = "02:30") }
            editing.editSchedule { it.copy(time = "01:30") }
            assertNull(editing.draft.value.schedule.once?.instant)
            assertFalse(editing.draft.canSave)
            chooseOccurrence(-5, "2099-11-01T06:30:00Z")
            chooseOccurrence(-4, initial.atTime)

            editing.editSchedule { it.copy(timezone = "UTC") }
            assertEquals(
                "2099-11-01T01:30:00Z",
                editing.draft.value.schedule.once?.instant.toString(),
            )
            editing.editSchedule { it.copy(timezone = initial.timezone) }
            assertFalse(editing.draft.canSave)
            chooseOccurrence(-4, initial.atTime)
        }

    @Test
    fun customCronUsesTheConfirmedZoneEvenWhenItStartedInAnotherZone() = workflowTest {
        val stored = cronSchedule("00 09 * * 1")
        val rule = openRule(service.weeklyRule().copy(schedule = stored))
        model.edit(checkNotNull(rule.editableRule("UTC")))
        val editing = ui.editing as WorkflowEditSession.Rule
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
            assertEquals(
                Json.encodeToJsonElement(expected),
                Json.encodeToJsonElement(request).jsonObject["schedule"],
            )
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
        model.edit(checkNotNull(rule.editableRule("UTC")))
        val editing = ui.editing as WorkflowEditSession.Rule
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
