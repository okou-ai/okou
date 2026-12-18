package ai.okou.android.api.generated.workflows

import ai.okou.android.api.generated.CanonicalOptional
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkflowsApiModelsTest {
    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = true
        encodeDefaults = false
    }

    @Test
    fun workflowAutomationDecodesScheduleAndGmailEventVariants() {
        val schedulePayload =
            """
            {
              "id": "rule-schedule",
              "ownerUserId": "user-1",
              "enabled": true,
              "chatThreadId": "10000000-0000-4000-8000-000000000001",
              "nextRunAt": "2026-12-19T01:00:00.000Z",
              "lastRunAt": null,
              "official": null,
              "kind": "schedule",
              "schedule": {
                "type": "cron",
                "cronExpression": "0 9 * * 1-5",
                "timezone": "Asia/Shanghai"
              },
              "scheduleSummary": "Weekdays at 09:00"
            }
            """
                .trimIndent()
        val schedule = json.decodeFromString<WorkflowAutomation>(schedulePayload)
        assertTrue(schedule is WorkflowAutomationVariant1)
        val scheduleVariant = schedule as WorkflowAutomationVariant1
        assertEquals("rule-schedule", scheduleVariant.id)
        assertTrue(scheduleVariant.enabled)
        assertTrue(scheduleVariant.schedule is WorkflowAutomationVariant1ScheduleVariant1)
        assertEquals(
            "0 9 * * 1-5",
            (scheduleVariant.schedule as WorkflowAutomationVariant1ScheduleVariant1).cronExpression,
        )

        val gmailPayload =
            """
            {
              "id": "rule-gmail",
              "ownerUserId": "user-1",
              "enabled": false,
              "chatThreadId": null,
              "nextRunAt": null,
              "lastRunAt": null,
              "official": null,
              "kind": "event",
              "eventType": "gmail-new-message",
              "eventConfig": {
                "provider": "gmail",
                "event": "new_message",
                "match": {
                  "subject": {
                    "contains": "Release"
                  }
                }
              },
              "schedule": null,
              "scheduleSummary": null
            }
            """
                .trimIndent()
        val gmail = json.decodeFromString<WorkflowAutomation>(gmailPayload)
        assertTrue(gmail is WorkflowAutomationVariant3)
        val gmailVariant = gmail as WorkflowAutomationVariant3
        assertEquals(WorkflowAutomationVariant3EventType.GMAIL_NEW_MESSAGE, gmailVariant.eventType)
        assertEquals("Release", gmailVariant.eventConfig.match?.subject?.contains)
    }

    @Test
    fun workflowDetailAndConnectedConnectorsDecodeTypedFields() {
        val detailPayload =
            """
            {
              "id": "a1111111-1111-4111-8111-111111111111",
              "name": "release-review",
              "displayName": "Release checklist",
              "description": "Review launch assets",
              "visibility": "private",
              "ownerUserId": "user-a",
              "createdAt": "2026-12-18T00:00:00.000Z",
              "canManage": true,
              "canPublish": true,
              "official": null,
              "shadowedBy": null,
              "importSource": null,
              "createdByUserId": "user-a",
              "updatedByUserId": "user-a",
              "updatedAt": "2026-12-18T00:00:00.000Z",
              "instruction": "Check release notes.",
              "files": null,
              "recap": null,
              "fileContents": null,
              "automations": []
            }
            """
                .trimIndent()
        val detail = json.decodeFromString<WorkflowDetail>(detailPayload)
        assertEquals(WorkflowDetailVisibility.PRIVATE, detail.visibility)
        assertEquals("Release checklist", detail.displayName)
        assertEquals("Check release notes.", detail.instruction)
        assertNull(detail.shadowedBy)

        val connectedPayload =
            """
            {
              "builtinConnectors": [
                {
                  "slug": "gmail",
                  "label": "Gmail",
                  "icon": {
                    "url": "/gmail.svg",
                    "invertInDarkMode": false
                  },
                  "hasPermissions": true
                }
              ],
              "customConnectors": []
            }
            """
                .trimIndent()
        val connected = json.decodeFromString<ConnectedConnectors>(connectedPayload)
        assertEquals(listOf("gmail"), connected.builtinConnectors.map { it.slug })
        assertTrue(connected.customConnectors.isEmpty())
    }

    @Test
    fun updateWorkflowRequestEncodesCanonicalOptionalPatchFields() {
        val request =
            UpdateWorkflowRequest(
                displayName = CanonicalOptional.Present("Updated checklist"),
                description = CanonicalOptional.Present(null),
            )
        val encoded = json.encodeToString(UpdateWorkflowRequest.serializer(), request)
        assertEquals(
            """{"displayName":"Updated checklist","description":null}""",
            encoded,
        )
    }

    @Test
    fun workflowsQueryEncodesOptionalScopeParameter() {
        assertEquals(emptyMap<String, String>(), WorkflowsQuery().toQueryParameters())
        assertEquals(
            mapOf("scope" to "workspace"),
            WorkflowsQuery(scope = WorkflowsQueryScope.WORKSPACE).toQueryParameters(),
        )
    }
}
