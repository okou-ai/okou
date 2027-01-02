package ai.okou.android.auth

import ai.okou.android.*
import ai.okou.android.api.SyncFrontierCursors
import ai.okou.android.api.generated.SyncFrontierStream
import ai.okou.android.api.generated.SyncFrontierStreamAction
import ai.okou.android.cache.AuthorizedSnapshotFile
import ai.okou.android.cache.WorkspaceSnapshot
import ai.okou.android.chat.*
import ai.okou.android.connectors.*
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WorkspaceConnectorPermissionsTest : SessionModelTestFixture() {
    private val calendar = "读取日历与日程"
    private val jobs = mutableListOf<Job>()

    @Test
    fun workspaceConsumesOnlyTheConnectorPairAndRefreshesForAPermissionDelta() =
        runChatApiTest { api ->
            api.interceptCommandPath("/api/connector-sync") { request ->
                if (request.requestUrl?.queryParameter("accountsSince") != null)
                    return@interceptCommandPath httpStatusResponse(404)
                """
                    {"userId":"user-a","orgId":"org-a",
                     "accounts":{"throughSeq":2,"reset":true,"deletes":[],"upserts":[]},
                     "permissions":{"throughSeq":7,"reset":true,"deletes":[],"upserts":[]}}
                """
                    .toJsonResponse()
            }
            val dispatcher = StandardTestDispatcher(testScheduler)
            val cache =
                WorkspaceSnapshot(
                    AuthorizedSnapshotFile(
                        temporary.root,
                        "connectors.json",
                        "connectors",
                        "member",
                    ) {},
                    dispatcher,
                    Mutex(),
                )
            val changes = MutableSharedFlow<ChatChanges>()
            val session = api.service
            val frontier = session.syncFrontier
            val reconnect = MutableSharedFlow<ChatChanges>()
            fun respondWithPermissions(permissions: String) {
                val current = """{"action":"upToDate","headSeq":0}"""
                api.interceptCommandPath("/api/sync/frontier") {
                    """{
                        "userId":"user-a","orgId":"org-a",
                        "chatThreads":$current,"projects":$current,
                        "artifacts":$current,"artifactFavorites":$current,
                        "connectorAccounts":{"action":"upToDate","headSeq":2},
                        "connectorPermissions":$permissions,"devices":$current
                    }"""
                        .toJsonResponse()
                }
            }
            withTestMain(dispatcher) {
                val model =
                    workspaceConnectorModel(
                        session.connectors,
                        api.identity.userId,
                        api.identity.workspaceId,
                        cache,
                        changes,
                        MutableStateFlow(true),
                        authorized = { true },
                        onFailure = { throw it },
                    )
                try {
                    model.uiState.first { it.connected.data != null }
                    api.server.requireRequest("GET", "/api/connector-sync")
                    respondWithPermissions("""{"action":"upToDate","headSeq":7}""")
                    frontier.start(
                        backgroundScope,
                        reconnect,
                        MutableStateFlow(true),
                        authorized = { true },
                        onFailure = { throw it },
                    ) {
                        SyncFrontierCursors(connectorAccounts = 2, connectorPermissions = 7)
                    }
                    val path = "/api/sync/frontier?connectorAccounts=2&connectorPermissions=7"
                    runStep { changes.emit(ChatChanges(resync = true)) }
                    val current = SyncFrontierStream(SyncFrontierStreamAction.UPTODATE, 0)
                    assertEquals(current, session.chatList.takeProjectsFrontier())
                    api.server.requireRequest("GET", path)
                    runCurrent()
                    assertNull(frontier.takeConnectors())

                    respondWithPermissions("""{"action":"delta","headSeq":8}""")
                    runStep { reconnect.emit(ChatChanges(resync = true)) }
                    runStep { changes.emit(ChatChanges(resync = true)) }
                    model.uiState.first { it.connected.data == null }
                    api.server.requireRequest("GET", path)
                    assertNull(frontier.takeConnectors())
                    api.server.requireRequest(
                        "GET",
                        "/api/connector-sync?accountsSince=2&permissionsSince=7",
                    )
                    assertEquals(4, api.server.requestCount)
                } finally {
                    model.viewModelScope.cancel()
                }
            }
        }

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
        ConnectorApiFixture().use { nextApi ->
            nextApi.syncOrgId = "org-b"
            nextApi.setFirewallGrant(CONNECTOR_CALENDAR, calendar, "deny")
            workspaceTest(nextApi = nextApi) { session, resources, api ->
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

                val retiredReads = api.syncReads.size
                runStep { session.chooseWorkspace("org-b", session.uiState.value.generation) }
                val second = session.readyWorkspace()
                assertEquals("org-b", second.identity.workspaceId)
                val nextEditor = second.openPermissions(allowed = false)

                // The session is already foregrounded. Starting realtime requests another sync.
                nextApi.setFirewallGrant(CONNECTOR_CALENDAR, calendar, "allow")
                runStep { second.updates.foreground(true) }
                nextEditor.awaitCalendar(true)
                val syncAfterSwitch = nextApi.syncReads.size

                nextApi.setFirewallGrant(CONNECTOR_CALENDAR, calendar, "deny")
                runStep { realtime.invalidate() }
                assertEquals(retiredReads, api.syncReads.size)
                assertEquals(syncAfterSwitch, nextApi.syncReads.size)
                assertTrue(api.firewallReads.isEmpty())
                assertTrue(nextApi.firewallReads.isEmpty())

                resources.last().realtime.invalidate(ChatChanges(connectorPermissions = true))
                nextEditor.awaitCalendar(false)
                assertEquals(syncAfterSwitch + 1, nextApi.syncReads.size)
                assertEquals(retiredReads, api.syncReads.size)
                assertTrue(nextApi.firewallReads.isEmpty())
            }
        }

    private fun workspaceTest(
        syncPage: String? = null,
        nextApi: ConnectorApiFixture? = null,
        exercise: suspend TestScope.(SessionModel, List<Resource>, ConnectorApiFixture) -> Unit,
    ) {
        val verification = CompletableDeferred<Unit>()
        val auth = memberAuth().apply { refreshAction = { verification.await() } }
        ConnectorApiFixture().use { api ->
            api.syncPage = syncPage
            api.setFirewallGrant(CONNECTOR_CALENDAR, calendar, "allow")
            check(
                auth,
                configure = { resource ->
                    resource.connectors =
                        if (resource.identity.workspaceId == "org-b") {
                            requireNotNull(nextApi).service
                        } else api.service
                },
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

    private suspend fun ReadyWorkspace.openPermissions(allowed: Boolean = true): ConnectorModel {
        val editor = checkNotNull(connectors)
        jobs += editor.viewModelScope.coroutineContext.job
        editor.setOpen(true, loadBrowse = false)
        editor.select(ConnectorTarget.Builtin(CONNECTOR_CALENDAR))
        editor.showPermissions()
        editor.awaitCalendar(allowed)
        return editor
    }

    private suspend fun ConnectorModel.awaitCalendar(allowed: Boolean) {
        uiState.first {
            it.permissions.data != null &&
                it.confirmedPermissionGrants?.get(calendar)?.allowed == allowed
        }
    }
}
