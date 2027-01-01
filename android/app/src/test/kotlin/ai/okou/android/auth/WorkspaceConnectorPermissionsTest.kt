package ai.okou.android.auth

import ai.okou.android.*
import ai.okou.android.chat.*
import ai.okou.android.connectors.*
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WorkspaceConnectorPermissionsTest : SessionModelTestFixture() {
    private val calendar = "读取日历与日程"
    private val jobs = mutableListOf<Job>()

    @Test
    fun revocationAdvancesOnlyPermissionsWithoutReadingOnlineGrants() =
        workspaceTest(
            syncPage =
                """
                    {"userId":"user-a","orgId":"org-a",
                     "accounts":{"throughSeq":2,"reset":true,"deletes":[],"upserts":[{
                       "id":"$CONNECTOR_CALENDAR_PRIMARY","connectorSlug":"$CONNECTOR_CALENDAR",
                       "displayName":"Work","externalEmail":null,"externalUsername":null,"externalId":null,
                       "authMethod":"oauth2","isDefault":true,"chatAccessAllowed":true,
                       "chatAccessExpiresAt":null,"needsReconnect":false,"reconnectReason":null,
                       "createdAt":"2026-01-01T00:00:00Z","updatedAt":"2026-01-01T00:00:00Z"}]},
                     "permissions":{"throughSeq":7,"reset":true,"deletes":[],"upserts":[
                       {"id":"grant","connectorSlug":"$CONNECTOR_CALENDAR","permission":"$calendar",
                        "action":"allow","expiresAt":null}]}}
                """,
        ) { session, resources, api ->
            val editor = session.readyWorkspace().openPermissions()
            assertEquals(null to null, api.syncReads.first())
            val initial = api.syncReads.size
            api.syncPage =
                """
                    {"userId":"user-a","orgId":"org-a",
                     "accounts":{"throughSeq":2,"reset":false,"deletes":[],"upserts":[]},
                     "permissions":{"throughSeq":8,"reset":false,"deletes":[],"upserts":[
                       {"id":"grant","connectorSlug":"$CONNECTOR_CALENDAR","permission":"$calendar",
                        "action":"deny","expiresAt":null}]}}
                """
            resources.single().realtime.invalidate(ChatChanges(connectorPermissions = true))
            editor.awaitCalendar(false)
            assertEquals(listOf("2" to "7"), api.syncReads.drop(initial))
            assertTrue(api.firewallReads.isEmpty())
        }

    @Test
    fun cachedStartupRefreshesOncePerRemoteChangeAndStopsOnWorkspaceSwitch() =
        workspaceTest { session, resources, api ->
            val first = session.readyWorkspace()
            val realtime = resources.single().realtime
            val editor = first.openPermissions()
            assertEquals(null to null, api.syncReads.first())
            val initial = api.syncReads.size
            api.setFirewallGrant(CONNECTOR_CALENDAR, calendar, "deny")
            realtime.invalidate(ChatChanges(connectorPermissions = true))
            editor.awaitCalendar(false)
            assertEquals(initial + 1, api.syncReads.size)
            assertTrue(api.firewallReads.isEmpty())

            api.setFirewallGrant(CONNECTOR_CALENDAR, calendar, "allow")
            realtime.invalidate(ChatChanges(resync = true))
            editor.awaitCalendar(true)
            assertEquals(initial + 2, api.syncReads.size)
            assertTrue(api.firewallReads.isEmpty())

            api.syncOrgId = "org-b"
            runStep { session.chooseWorkspace("org-b", session.uiState.value.generation) }
            val second = session.readyWorkspace()
            assertEquals("org-b", second.identity.workspaceId)
            runStep { second.updates.foreground(true) }
            val nextEditor = second.openPermissions()
            val syncAfterSwitch = api.syncReads.size
            api.setFirewallGrant(CONNECTOR_CALENDAR, calendar, "deny")
            realtime.invalidate()
            runStep {}
            assertEquals(syncAfterSwitch, api.syncReads.size)
            assertTrue(api.firewallReads.isEmpty())
            resources.last().realtime.invalidate(ChatChanges(connectorPermissions = true))
            nextEditor.awaitCalendar(false)
            assertEquals(syncAfterSwitch + 1, api.syncReads.size)
            assertTrue(api.firewallReads.isEmpty())
        }

    private fun workspaceTest(
        syncPage: String? = null,
        exercise: suspend TestScope.(SessionModel, List<Resource>, ConnectorApiFixture) -> Unit,
    ) {
        val verification = CompletableDeferred<Unit>()
        val auth = memberAuth().apply { refreshAction = { verification.await() } }
        ConnectorApiFixture().use { api ->
            api.syncPage = syncPage
            api.setFirewallGrant(CONNECTOR_CALENDAR, calendar, "allow")
            check(
                auth,
                configure = { resource -> resource.connectors = api.service },
                extraScopes = { jobs },
            ) { session, resources ->
                runCurrent()
                val cached = session.uiState.value.opening as OpeningWorkspace.Cached
                runStep { verification.complete(Unit) }
                val ready = session.readyWorkspace()
                assertSame(cached.entries.connectors, ready.connectors)
                runStep { ready.updates.foreground(true) }
                runStep { session.foregroundChanged(true) }
                exercise(session, resources, api)
            }
        }
    }

    private suspend fun ReadyWorkspace.openPermissions(): ConnectorModel {
        val editor = checkNotNull(connectors)
        jobs += editor.viewModelScope.coroutineContext.job
        editor.setOpen(true, loadBrowse = false)
        editor.select(ConnectorTarget.Builtin(CONNECTOR_CALENDAR))
        editor.showPermissions()
        editor.awaitCalendar(true)
        return editor
    }

    private suspend fun ConnectorModel.awaitCalendar(allowed: Boolean) {
        uiState.first {
            it.permissions.data != null &&
                it.confirmedPermissionGrants?.get(calendar)?.allowed == allowed
        }
    }
}
