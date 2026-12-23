package ai.okou.android.workflows

import ai.okou.android.api.generated.CanonicalOptional
import ai.okou.android.api.generated.workflows.CreateSkillImportSessionRequest
import ai.okou.android.api.generated.workflows.CreateSkillImportSessionRequestProvider
import ai.okou.android.api.generated.workflows.CreateWorkflowAutomationRequestVariant1
import ai.okou.android.api.generated.workflows.CreateWorkflowAutomationRequestVariant1ScheduleVariant1
import ai.okou.android.api.generated.workflows.CreateWorkflowAutomationRequestVariant1ScheduleVariant1Type
import ai.okou.android.api.generated.workflows.UpdateWorkflowAccessRequest
import ai.okou.android.api.generated.workflows.UpdateWorkflowAccessRequestOrganizationRole
import ai.okou.android.api.generated.workflows.UpdateWorkflowAccessRequestVisibility
import ai.okou.android.api.generated.workflows.UpdateWorkflowAutomationRequestVariant1
import ai.okou.android.api.generated.workflows.UpdateWorkflowAutomationRequestVariant1ScheduleVariant1
import ai.okou.android.api.generated.workflows.UpdateWorkflowAutomationRequestVariant1ScheduleVariant1Type
import ai.okou.android.api.generated.workflows.UpdateWorkflowRequest
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant11
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant11EventConfig
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant11EventConfigEvent
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant11EventConfigProvider
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant11EventType
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant11Kind
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant1ScheduleVariant1
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant1ScheduleVariant1Type
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant1ScheduleVariant3
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant1ScheduleVariant3Type
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant3EventConfig
import ai.okou.android.jsonResponse
import ai.okou.android.preferences.timezoneOffsetLabel
import ai.okou.android.requireRequest
import ai.okou.android.withMockApiTransport
import java.time.Instant
import java.time.LocalDate
import kotlin.time.TimeSource
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkflowServiceTest {
    private val date = "2026-12-18T00:00:00.000Z"
    private val workflowId = "a1111111-1111-4111-8111-111111111111"
    private val officialId = "a2222222-2222-4222-8222-222222222222"
    private val ruleId = "b1111111-1111-4111-8111-111111111111"

    @Test
    fun composerLoadsSuggestionsAndKeepsServerOrderAfterRecordingUse() =
        withService(
            jsonResponse(
                """[{"id":"$workflowId","name":"review","displayName":null,"description":"Review changes"}]""",
            ),
            jsonResponse("""{"workflowIds":null}"""),
            jsonResponse("""{"workflowIds":["$officialId","$workflowId"]}"""),
        ) { server, service ->
            val composer = service.composer
            assertEquals(
                listOf(ComposerWorkflow(workflowId, "review", null, "Review changes")),
                composer.composerWorkflows(),
            )
            assertEquals(emptyList<String>(), composer.recentComposerWorkflows())
            assertEquals(
                listOf(officialId, workflowId),
                composer.recordComposerWorkflowUse(listOf(workflowId)),
            )
            server.assertRequest("GET", "/api/workflows/for-composer")
            server.assertRequest("GET", "/api/workflows/recent")
            val request = server.requireRequest()
            assertEquals("POST", request.method)
            assertEquals("/api/workflows/recent/use", request.path)
            assertEquals("Bearer workspace-token", request.getHeader("Authorization"))
            assertEquals(
                Json.parseToJsonElement("""{"workflowIds":["$workflowId"]}"""),
                Json.parseToJsonElement(request.body.readUtf8()),
            )
        }

    @Test
    fun enableAutomationIfDisabledEnablesPausedRuleAndSkipsAlreadyEnabledRule() =
        withService(
            jsonResponse(scheduleJson(ruleId, enabled = false)),
            jsonResponse(scheduleJson(ruleId, enabled = true)),
            jsonResponse(scheduleJson(ruleId, enabled = true)),
        ) { server, service ->
            service.enableAutomationIfDisabled(ruleId)
            service.enableAutomationIfDisabled(ruleId)
            server.assertRequest("GET", "/api/workflow-automations/$ruleId")
            server.assertRequest("POST", "/api/workflow-automations/$ruleId/enable")
            server.assertRequest("GET", "/api/workflow-automations/$ruleId")
            assertEquals(3, server.requestCount)
        }

    @Test
    fun relatedWorkflowsFiltersRequestedIdsAndExcludesOfficialWorkflows() =
        withService(
            jsonResponse(
                "[${summaryJson(workflowId, "release-review", "Release checklist")}," +
                    "${summaryJson(officialId, "official-flow", "Official", official = """{"definitionName":"official-flow","installationState":"installed","definitionLifecycle":"active","readOnly":true}""")}]",
            ),
        ) { server, service ->
            val related = service.relatedWorkflows(setOf(workflowId, officialId))
            server.assertRequest("GET", "/api/workflows")
            assertEquals(1, related.size)
            assertEquals(workflowId, related.single().id)
            assertEquals("Release checklist", related.single().displayName)
            assertEquals(WorkflowVisibility.Private, related.single().visibility)
            assertTrue(related.single().canUse)
        }

    @Test
    fun operationsMapConnectionsUpdatesAndCreate201Responses() =
        withService(
            jsonResponse(
                """{"builtinConnectors":[{"slug":"gmail","label":"Gmail","icon":{"url":"/gmail.svg","invertInDarkMode":false},"hasPermissions":true}],"customConnectors":[]}""",
            ),
            jsonResponse(detailJson(workflowId, "Updated title")),
            jsonResponse(scheduleJson(ruleId, enabled = false)).setResponseCode(201),
        ) { server, service ->
            val ops = service.operations
            assertEquals(setOf("gmail"), ops.workflowConnections())
            val updated =
                ops.updateWorkflow(
                    workflowId,
                    UpdateWorkflowRequest(
                        displayName = CanonicalOptional.Present("Updated title"),
                    ),
                )
            assertEquals("Updated title", updated.displayName)
            val created =
                ops.createAutomation(
                    workflowId,
                    CreateWorkflowAutomationRequestVariant1(
                        schedule =
                            CreateWorkflowAutomationRequestVariant1ScheduleVariant1(
                                type =
                                    CreateWorkflowAutomationRequestVariant1ScheduleVariant1Type
                                        .CRON,
                                cronExpression = "0 9 * * 1-5",
                                timezone = "UTC",
                            ),
                        enabled = false,
                    ),
                )
            assertEquals(ruleId, created.id)
            assertFalse(created.enabled)
            server.assertRequest("GET", "/api/connectors/connected")
            server.assertRequest("PATCH", "/api/workflows/$workflowId")
            server.assertRequest("POST", "/api/workflows/$workflowId/automations")
        }

    @Test
    fun operationsReadDetailAutomationsUpdateAndDisableRules() =
        withService(
            jsonResponse(detailJson(workflowId, "Release checklist")),
            jsonResponse(
                """[{"workflow":${summaryJson(workflowId, "release-review", "Release checklist")},"automation":${scheduleJson(ruleId, enabled = true)}}]""",
            ),
            jsonResponse(scheduleJson(ruleId, enabled = true)),
            jsonResponse(scheduleJson(ruleId, enabled = false)),
        ) { server, service ->
            val ops = service.operations
            val detail = ops.workflow(workflowId)
            assertEquals(workflowId, detail.id)
            assertEquals("Release checklist", detail.displayName)
            val workspaceRules = ops.workflowAutomations()
            assertEquals(1, workspaceRules.size)
            assertEquals(ruleId, workspaceRules.single().automation.id)
            val updated =
                ops.updateAutomation(
                    ruleId,
                    UpdateWorkflowAutomationRequestVariant1(
                        schedule =
                            UpdateWorkflowAutomationRequestVariant1ScheduleVariant1(
                                type =
                                    UpdateWorkflowAutomationRequestVariant1ScheduleVariant1Type
                                        .CRON,
                                cronExpression = "30 10 * * 1-5",
                                timezone = "UTC",
                            ),
                    ),
                )
            assertEquals(ruleId, updated.id)
            val disabled = ops.setAutomationEnabled(ruleId, enabled = false)
            assertFalse(disabled.enabled)
            server.assertRequest("GET", "/api/workflows/$workflowId")
            server.assertRequest("GET", "/api/workflow-automations")
            server.assertRequest("PATCH", "/api/workflow-automations/$ruleId")
            server.assertRequest("POST", "/api/workflow-automations/$ruleId/disable")
        }

    @Test
    fun skillImportUsesMemberAuthForCreationAndResultsEvenAfterExpiry() =
        withService(
            jsonResponse(
                """{"sessionId":"$ruleId","uploadUrl":"https://example.org/upload","token":"upload-only","expiresAt":"2020-01-01T00:00:00Z","limits":{"maxSkillsPerSession":7,"maxInstructionBytes":111,"maxFilesPerSkill":22,"maxFileBytes":4444,"maxTotalFileBytes":55555,"maxRequestBytes":666666}}""",
            ),
            jsonResponse("[${summaryJson(workflowId, "review", "Review changes")}]"),
        ) { server, service ->
            val session =
                service.operations.createImport(
                    CreateSkillImportSessionRequest(
                        CreateSkillImportSessionRequestProvider.CLAUDECODE,
                    ),
                )
            val create = server.requireRequest()
            assertEquals("POST", create.method)
            assertEquals("/api/skill-import/sessions", create.path)
            assertEquals("Bearer workspace-token", create.getHeader("Authorization"))
            assertEquals(
                Json.parseToJsonElement("""{"provider":"claudeCode"}"""),
                Json.parseToJsonElement(create.body.readUtf8()),
            )
            assertFalse(session.toString().contains(session.token))

            assertEquals(
                workflowId,
                service.operations.importedSkills(session.sessionId).single().id,
            )
            val read = server.requireRequest()
            assertEquals("GET", read.method)
            assertEquals("/api/skill-import/sessions/$ruleId/skills", read.path)
            assertEquals("Bearer workspace-token", read.getHeader("Authorization"))
        }

    @Test
    fun managementUsesTheScopedRoutesAndAcceptsEmptyDeleteResponses() =
        withService(
            jsonResponse(
                """{"visibility":"organization","organizationRole":"viewer","canEdit":false,"canManage":false}""",
            ),
            jsonResponse(
                """{"visibility":"organization","organizationRole":"editor","canEdit":true,"canManage":true}""",
            ),
            MockResponse().setResponseCode(204),
            MockResponse().setResponseCode(204),
        ) { server, service ->
            val ops = service.operations
            assertFalse(ops.workflowAccess(workflowId).canEdit)
            server.assertRequest("GET", "/api/workflows/$workflowId/access")
            val access =
                ops.updateWorkflowAccess(
                    workflowId,
                    UpdateWorkflowAccessRequest(
                        UpdateWorkflowAccessRequestVisibility.ORGANIZATION,
                        UpdateWorkflowAccessRequestOrganizationRole.EDITOR,
                    ),
                )
            assertTrue(access.canEdit)
            val patch = server.requireRequest()
            assertEquals("PATCH", patch.method)
            assertEquals("/api/workflows/$workflowId/access", patch.requestUrl?.encodedPath)
            assertEquals(
                Json.parseToJsonElement(
                    """{"visibility":"organization","organizationRole":"editor"}""",
                ),
                Json.parseToJsonElement(patch.body.readUtf8()),
            )
            ops.deleteAutomation(ruleId)
            server.assertRequest("DELETE", "/api/workflow-automations/$ruleId")
            ops.deleteWorkflow(workflowId)
            server.assertRequest("DELETE", "/api/workflows/$workflowId")
        }

    @Test
    fun workflowStateEqualityHashCodeAndCopyCoverAllFields() {
        val mark = TimeSource.Monotonic.markNow()
        val item =
            WorkflowCatalogItem(
                command =
                    ComposerWorkflow(
                        workflowId,
                        "release-review",
                        "Release checklist",
                        "Check launch",
                    ),
                visibility = WorkflowVisibility.Private,
                canManage = true,
            )
        val base = WorkflowState(catalog = listOf(item), catalogStartedAt = mark)
        val same = base.copy()
        assertEquals(base, same)
        assertEquals(base.hashCode(), same.hashCode())
        assertTrue(base.catalogRefreshing)
        assertFalse(base.hasDetail)
        assertFalse(base.isEditing)
        assertFalse(base.hasUnsavedEdits)

        val detail =
            testWorkflowDetail(
                id = workflowId,
                name = "release-review",
                displayName = "Release checklist",
                description = "Check launch",
                ownerUserId = "user-a",
                createdAt = date,
                canPublish = true,
                instruction = "Check notes.",
            )
        val variants =
            listOf(
                WorkflowState(catalog = emptyList(), catalogStartedAt = mark),
                base.copy(catalogStartedAt = null),
                base.copy(rules = emptyMap()),
                base.copy(connections = setOf("gmail")),
                base.copy(detail = detail),
                base.copy(detailReadStart = WorkflowReadStart(workflowId, mark)),
                base.copy(catalogFailure = WorkflowReadFailure.Unavailable),
                base.copy(rulesFailure = WorkflowReadFailure.Unavailable),
                base.copy(connectionsFailure = WorkflowReadFailure.Unavailable),
                base.copy(detailFailure = WorkflowReadFailure.Unavailable),
                base.copy(writing = true),
                base.copy(
                    toggles = mapOf(ruleId to WorkflowToggle(true, WorkflowTogglePhase.Submitting)),
                ),
                base.copy(issue = WorkflowWriteIssue(WorkflowWriteFailure.Network)),
                base.copy(
                    editing =
                        WorkflowEditSession.Rule(
                            WorkflowEdit.Rule(
                                id = null,
                                original = RuleFields(ScheduleFields("UTC")),
                            ),
                        ),
                ),
                base.copy(savedRuleId = ruleId),
            )
        for (variant in variants) {
            assertNotEquals(base, variant)
        }
        assertTrue(variants[4].hasDetail)
        val editingState = variants[13]
        assertTrue(editingState.isEditing)
        assertFalse(editingState.hasUnsavedEdits)
    }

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
                Json.encodeToJsonElement(RuleFields(preset).updateRequest())
                    .jsonObject
                    .getValue("schedule")
                    .jsonObject
            assertEquals(submittedCron, schedule.getValue("cronExpression").jsonPrimitive.content)
            assertEquals("Asia/Kathmandu", schedule.getValue("timezone").jsonPrimitive.content)

            val edit = WorkflowEdit.Rule("existing", RuleFields(preset))
            for (expression in setOf(storedCron, submittedCron)) {
                val custom = preset.copy(frequency = RuleFrequency.Custom, expression = expression)
                assertFalse(expression, edit.withSchedule(custom).canSave)
                assertTrue(expression, edit.withSchedule(custom.copy(timezone = "UTC")).canSave)
            }
        }
    }

    @Test
    fun expressionsOutsideThePresetsRemainEditableAsCustomCron() {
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
            val custom = checkNotNull(storedSchedule(expression).scheduleFields("UTC"))
            assertEquals(RuleFrequency.Custom, custom.frequency)
            assertSchedule(storedSchedule(expression), RuleFields(custom).updateRequest())
            assertEquals("Asia/Kathmandu", custom.timezone)
        }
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
        assertEquals(
            listOf("UTC+1", "UTC+0"),
            checkNotNull(london.once).offsets.map(::timezoneOffsetLabel),
        )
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
    fun gmailKeepsEveryConditionAndRequiresExplicitOptInForUnfilteredMail() {
        val json =
            """{"provider":"gmail","event":"new_message","threadId":"thread","match":{"from":{"contains":"@example.org","doesNotContain":"noreply"},"to":{"containsAny":["alex","taylor"]},"cc":{"contains":"team"},"subject":{"contains":" Launch ","doesNotContainAny":["beta","test"]},"body":{"containsAny":["invoice","fee"],"doesNotContain":"unpaid"}}}"""
        val fields =
            Json.decodeFromString<WorkflowAutomationVariant3EventConfig>(json).mailFields("UTC")
        assertTrue(fields.valid)
        assertEquals(
            Json.parseToJsonElement(json),
            Json.encodeToJsonElement(fields.updateRequest()).jsonObject["eventConfig"],
        )
        assertEquals(
            Json.parseToJsonElement(json),
            Json.encodeToJsonElement(fields.createRequest()).jsonObject["eventConfig"],
        )
        val blank = fields.copy(subject = "", conditions = emptyMap())
        assertFalse(blank.valid)
        assertFalse(blank.copy(conditions = mapOf(threadCondition to listOf(" "))).valid)
        assertTrue(blank.copy(allMail = true).valid)
        val allMail = blank.copy(allMail = true)
        assertEquals(
            Json.parseToJsonElement("""{"provider":"gmail","event":"new_message"}"""),
            Json.encodeToJsonElement(allMail.createRequest()).jsonObject["eventConfig"],
        )
        assertNull(allMail.updateMatch())
    }

    @Test
    fun switchingToTheSameSubmittedCronDoesNotEnableSave() {
        for (cron in listOf("0 9 * * 1-5", "15 7 * * *", "5 23 31 * *", "20 17 * * 1,3")) {
            val preset = checkNotNull(storedSchedule(cron).calendarPreset())
            val custom = preset.copy(frequency = RuleFrequency.Custom, expression = cron)
            val edit = WorkflowEdit.Rule("existing", RuleFields(preset), RuleFields(custom))
            assertEquals(edit.original.updateRequest(), edit.value.updateRequest())
            assertEquals(edit.original.createRequest(), edit.value.createRequest())
            assertFalse(edit.changed)
            assertFalse(edit.canSave)

            assertTrue(edit.withSchedule(custom.copy(timezone = "UTC")).canSave)
            assertTrue(edit.withSchedule(custom.copy(expression = "0 12 * * *")).canSave)
            val blank = edit.withSchedule(custom.copy(expression = ""))
            assertTrue(blank.changed)
            assertFalse(blank.canSave)
        }
    }

    @Test
    fun saveChecksOnlyTheActiveFrequencyValues() {
        val baseline = checkNotNull(storedSchedule("0 9 * * 1,4,0").calendarPreset())
        val editor = WorkflowEdit.Rule(id = "weekly", original = RuleFields(baseline))
        val sameDays = baseline.copy(weeklyDays = setOf(7, 4, 1), monthDay = 31)
        assertFalse(editor.withSchedule(sameDays).changed)
        assertFalse(editor.withSchedule(sameDays).canSave)
        assertTrue(editor.withSchedule(sameDays.copy(timezone = "UTC")).canSave)

        val noDays = editor.withSchedule(baseline.copy(weeklyDays = emptySet()))
        assertTrue(noDays.changed)
        assertFalse(noDays.canSave)
        val monthly = baseline.copy(frequency = RuleFrequency.Monthly)
        val newMonthly = WorkflowEdit.Rule(id = null, original = RuleFields(monthly))
        assertFalse(newMonthly.canSave)
        assertTrue(newMonthly.withSchedule(monthly.copy(monthDay = 31)).canSave)
    }

    @Test
    fun eventRuleUpdatesSendOnlyTheEditableConfiguration() {
        val gmail =
            RuleFields(
                trigger = EditableTrigger.Gmail,
                subject = " Release ",
                schedule = ScheduleFields("UTC"),
            )
        assertEquals(
            Json.parseToJsonElement(
                """{"eventConfig":{"provider":"gmail","event":"new_message","match":{"subject":{"contains":" Release "}}}}""",
            ),
            Json.encodeToJsonElement(gmail.updateRequest()),
        )

        val calendar =
            RuleFields(
                trigger = EditableTrigger.Calendar,
                calendarId = "primary",
                schedule = ScheduleFields("UTC"),
            )
        assertEquals(
            Json.parseToJsonElement(
                """{"eventConfig":{"provider":"google-calendar","event":"event_created","calendarId":"primary"}}""",
            ),
            Json.encodeToJsonElement(calendar.updateRequest()),
        )
    }

    @Test
    fun calendarRuleSessionPreservesWhitespaceEditsAcrossReadbacks() {
        fun detail(calendarId: String) =
            testWorkflowDetail(
                displayName = "Release check",
                createdAt = "2026-01-01T00:00:00Z",
                instruction = "Run checks",
                automations =
                    listOf(
                        WorkflowAutomationVariant11(
                            id = "cal-rule",
                            ownerUserId = "user-1",
                            enabled = false,
                            chatThreadId = null,
                            nextRunAt = null,
                            lastRunAt = null,
                            official = null,
                            kind = WorkflowAutomationVariant11Kind.EVENT,
                            eventType =
                                WorkflowAutomationVariant11EventType.GOOGLE_CALENDAR_EVENT_CREATED,
                            eventConfig =
                                WorkflowAutomationVariant11EventConfig(
                                    provider =
                                        WorkflowAutomationVariant11EventConfigProvider
                                            .GOOGLE_CALENDAR,
                                    event =
                                        WorkflowAutomationVariant11EventConfigEvent.EVENT_CREATED,
                                    calendarId = calendarId,
                                ),
                            schedule = JsonNull,
                            scheduleSummary = JsonNull,
                        ),
                    ),
            )

        val initial = checkNotNull(detail("primary").automations.single().editableRule("UTC"))
        val session = WorkflowEditSession.Rule(initial)
        session.calendarId.edit { replace(0, length, "  primary  ") }
        assertFalse(session.draft.changed)
        assertFalse(session.draft.canSave)

        assertTrue(session.receiveConfirmed(detail("team@group.calendar.google.com")))
        assertEquals("  primary  ", session.calendarId.text.toString())
        assertEquals("team@group.calendar.google.com", session.draft.original.calendarId)
        assertTrue(session.draft.changed)
        assertTrue(session.draft.canSave)

        session.calendarId.edit { replace(0, length, "team@group.calendar.google.com") }

        assertTrue(session.receiveConfirmed(detail("ops@group.calendar.google.com")))
        assertEquals("ops@group.calendar.google.com", session.calendarId.text.toString())
        assertFalse(session.draft.canSave)
    }

    private fun storedSchedule(expression: String) =
        WorkflowAutomationVariant1ScheduleVariant1(
            WorkflowAutomationVariant1ScheduleVariant1Type.CRON,
            expression,
            "Asia/Kathmandu",
        )

    private fun withService(
        vararg responses: MockResponse,
        block: suspend (MockWebServer, WorkflowService) -> Unit,
    ) = runBlocking {
        withMockApiTransport(tokens = { "workspace-token" }, version = "1.0.0") { server, transport
            ->
            responses.forEach(server::enqueue)
            block(server, WorkflowService(transport))
        }
    }

    private fun MockWebServer.assertRequest(method: String, path: String) {
        val request = requireRequest()
        assertEquals(method, request.method)
        assertEquals(path, request.requestUrl?.encodedPath)
    }

    private fun summaryJson(
        id: String,
        name: String,
        displayName: String,
        official: String = "null",
    ) =
        """{"id":"$id","name":"$name","displayName":"$displayName","description":null,"visibility":"private","ownerUserId":"user-a","createdAt":"$date","canManage":true,"canPublish":true,"official":$official,"shadowedBy":null,"importSource":null}"""

    private fun detailJson(id: String, displayName: String) =
        summaryJson(id, "release-review", displayName).dropLast(1) +
            ""","createdByUserId":"user-a","updatedByUserId":"user-a","updatedAt":"$date","instruction":"Check notes.","files":null,"recap":null,"fileContents":null,"automations":[]}"""

    private fun scheduleJson(id: String, enabled: Boolean) =
        """{"id":"$id","ownerUserId":"user-a","enabled":$enabled,"chatThreadId":null,"nextRunAt":null,"lastRunAt":null,"official":null,"kind":"schedule","schedule":{"type":"cron","cronExpression":"0 9 * * 1-5","timezone":"UTC"},"scheduleSummary":"Weekdays at 09:00"}"""
}
