package ai.okou.android.workflows

import ai.okou.android.api.ApiTransport
import ai.okou.android.api.generated.CanonicalOptional
import ai.okou.android.api.generated.workflows.CreateWorkflowAutomationRequestVariant1
import ai.okou.android.api.generated.workflows.CreateWorkflowAutomationRequestVariant1ScheduleVariant1
import ai.okou.android.api.generated.workflows.CreateWorkflowAutomationRequestVariant1ScheduleVariant1Type
import ai.okou.android.api.generated.workflows.UpdateWorkflowAutomationRequestVariant1
import ai.okou.android.api.generated.workflows.UpdateWorkflowAutomationRequestVariant1ScheduleVariant1
import ai.okou.android.api.generated.workflows.UpdateWorkflowAutomationRequestVariant1ScheduleVariant1Type
import ai.okou.android.api.generated.workflows.UpdateWorkflowRequest
import ai.okou.android.jsonResponse
import ai.okou.android.requireRequest
import kotlin.time.TimeSource
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
    fun workflowStateEqualityHashCodeAndCopyCoverAllFields() {
        val mark = TimeSource.Monotonic.markNow()
        val item =
            WorkflowCatalogItem(
                id = workflowId,
                name = "release-review",
                displayName = "Release checklist",
                description = "Check launch",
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
                base.copy(catalog = emptyList()),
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
                            WorkflowEdit.Rule(id = null, original = RuleFields(timezone = "UTC")),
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

    private fun withService(
        vararg responses: MockResponse,
        block: suspend (MockWebServer, WorkflowService) -> Unit,
    ) = runBlocking {
        MockWebServer().use { server ->
            server.start()
            responses.forEach(server::enqueue)
            ApiTransport(
                    server.url("/"),
                    { "workspace-token" },
                    version = "1.0.0",
                    allowLoopbackCleartext = true,
                )
                .use { block(server, WorkflowService(it)) }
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
