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
import ai.okou.android.api.generated.workflows.WorkflowDetail
import ai.okou.android.api.generated.workflows.WorkflowDetailVisibility
import ai.okou.android.jsonResponse
import ai.okou.android.requireRequest
import kotlin.time.TimeSource
import kotlinx.coroutines.runBlocking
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
    fun enableAutomationIfDisabledEnablesPausedRuleAndSkipsAlreadyEnabledRule() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(jsonResponse(scheduleJson(ruleId, enabled = false)))
            server.enqueue(jsonResponse(scheduleJson(ruleId, enabled = true)))
            server.enqueue(jsonResponse(scheduleJson(ruleId, enabled = true)))
            withService(server) { service ->
                service.enableAutomationIfDisabled(ruleId)
                service.enableAutomationIfDisabled(ruleId)
            }
            val firstRead = server.requireRequest()
            assertEquals("GET", firstRead.method)
            assertEquals("/api/workflow-automations/$ruleId", firstRead.requestUrl?.encodedPath)
            val enableWrite = server.requireRequest()
            assertEquals("POST", enableWrite.method)
            assertEquals(
                "/api/workflow-automations/$ruleId/enable",
                enableWrite.requestUrl?.encodedPath,
            )
            val secondRead = server.requireRequest()
            assertEquals("GET", secondRead.method)
            assertEquals("/api/workflow-automations/$ruleId", secondRead.requestUrl?.encodedPath)
            assertEquals(3, server.requestCount)
        }
    }

    @Test
    fun relatedWorkflowsFiltersRequestedIdsAndExcludesOfficialWorkflows() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(
                jsonResponse(
                    "[${summaryJson(workflowId, "release-review", "Release checklist")}," +
                        "${summaryJson(officialId, "official-flow", "Official", official = """{"definitionName":"official-flow","installationState":"installed","definitionLifecycle":"active","readOnly":true}""")}]",
                ),
            )
            val related =
                withService(server) { service ->
                    service.relatedWorkflows(setOf(workflowId, officialId))
                }
            val request = server.requireRequest()
            assertEquals("GET", request.method)
            assertEquals("/api/workflows", request.requestUrl?.encodedPath)
            assertEquals(1, related.size)
            assertEquals(workflowId, related.single().id)
            assertEquals("Release checklist", related.single().displayName)
            assertEquals(WorkflowVisibility.Private, related.single().visibility)
            assertTrue(related.single().canUse)
        }
    }

    @Test
    fun operationsMapConnectionsUpdatesAndCreate201Responses() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(
                jsonResponse(
                    """{"builtinConnectors":[{"slug":"gmail","label":"Gmail","icon":{"url":"/gmail.svg","invertInDarkMode":false},"hasPermissions":true}],"customConnectors":[]}""",
                ),
            )
            server.enqueue(jsonResponse(detailJson(workflowId, "Updated title")))
            server.enqueue(jsonResponse(scheduleJson(ruleId, enabled = false)).setResponseCode(201))
            withService(server) { service ->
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
            }
            assertEquals(
                "/api/connectors/connected",
                server.requireRequest().requestUrl?.encodedPath,
            )
            val patch = server.requireRequest()
            assertEquals("PATCH", patch.method)
            assertEquals("/api/workflows/$workflowId", patch.requestUrl?.encodedPath)
            val create = server.requireRequest()
            assertEquals("POST", create.method)
            assertEquals("/api/workflows/$workflowId/automations", create.requestUrl?.encodedPath)
        }
    }

    @Test
    fun operationsReadDetailAutomationsUpdateAndDisableRules() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(jsonResponse(detailJson(workflowId, "Release checklist")))
            server.enqueue(
                jsonResponse(
                    """[{"workflow":${summaryJson(workflowId, "release-review", "Release checklist")},"automation":${scheduleJson(ruleId, enabled = true)}}]""",
                ),
            )
            server.enqueue(jsonResponse(scheduleJson(ruleId, enabled = true)))
            server.enqueue(jsonResponse(scheduleJson(ruleId, enabled = false)))
            withService(server) { service ->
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
            }
            val detailRead = server.requireRequest()
            assertEquals("GET", detailRead.method)
            assertEquals("/api/workflows/$workflowId", detailRead.requestUrl?.encodedPath)
            val rulesRead = server.requireRequest()
            assertEquals("GET", rulesRead.method)
            assertEquals("/api/workflow-automations", rulesRead.requestUrl?.encodedPath)
            val rulePatch = server.requireRequest()
            assertEquals("PATCH", rulePatch.method)
            assertEquals("/api/workflow-automations/$ruleId", rulePatch.requestUrl?.encodedPath)
            val disablePost = server.requireRequest()
            assertEquals("POST", disablePost.method)
            assertEquals(
                "/api/workflow-automations/$ruleId/disable",
                disablePost.requestUrl?.encodedPath,
            )
        }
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
            WorkflowDetail(
                id = workflowId,
                name = "release-review",
                displayName = "Release checklist",
                description = "Check launch",
                visibility = WorkflowDetailVisibility.PRIVATE,
                ownerUserId = "user-a",
                createdAt = date,
                canManage = true,
                canPublish = true,
                official = null,
                importSource = null,
                createdByUserId = "user-a",
                updatedByUserId = "user-a",
                updatedAt = date,
                instruction = "Check notes.",
                files = null,
                recap = null,
                fileContents = null,
                automations = emptyList(),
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

    private suspend fun <T> withService(
        server: MockWebServer,
        block: suspend (WorkflowService) -> T,
    ): T {
        val transport =
            ApiTransport(
                server.url("/"),
                { "workspace-token" },
                version = "1.0.0",
                allowLoopbackCleartext = true,
            )
        return transport.use { block(WorkflowService(it)) }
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
