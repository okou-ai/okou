package ai.okou.android.auth

import ai.okou.android.*
import ai.okou.android.chat.*
import ai.okou.android.connectors.*
import ai.okou.android.settings.EnabledFeatureSwitches
import ai.okou.android.settings.WorkspaceSettingsService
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
    fun cachedStartupRefreshesOncePerRemoteChangeAndStopsOnWorkspaceSwitch() =
        workspaceTest { session, resources, api ->
            val first = session.readyWorkspace()
            val realtime = resources.single().realtime
            val editor = first.openPermissions()
            val initial = api.firewallReads.size
            api.setFirewallGrant(CONNECTOR_CALENDAR, calendar, "deny")
            realtime.invalidate(ChatChanges(connectorPermissions = true))
            editor.awaitCalendar(false)
            assertEquals(initial + 1, api.firewallReads.size)

            api.setFirewallGrant(CONNECTOR_CALENDAR, calendar, "allow")
            realtime.invalidate(ChatChanges(resync = true))
            editor.awaitCalendar(true)
            assertEquals(initial + 2, api.firewallReads.size)

            runStep { session.chooseWorkspace("org-b", session.uiState.value.generation) }
            val second = session.readyWorkspace()
            assertEquals("org-b", second.identity.workspaceId)
            runStep { second.updates.foreground(true) }
            val nextEditor = second.openPermissions()
            val afterSwitch = api.firewallReads.size
            api.setFirewallGrant(CONNECTOR_CALENDAR, calendar, "deny")
            realtime.invalidate()
            runStep {}
            assertEquals(afterSwitch, api.firewallReads.size)
            resources.last().realtime.invalidate(ChatChanges(connectorPermissions = true))
            nextEditor.awaitCalendar(false)
            assertEquals(afterSwitch + 1, api.firewallReads.size)
        }

    private fun workspaceTest(
        exercise: suspend TestScope.(SessionModel, List<Resource>, ConnectorApiFixture) -> Unit,
    ) {
        val verification = CompletableDeferred<Unit>()
        val auth = memberAuth().apply { refreshAction = { verification.await() } }
        ConnectorApiFixture().use { api ->
            api.setFirewallGrant(CONNECTOR_CALENDAR, calendar, "allow")
            check(
                auth,
                configure = { resource ->
                    resource.connectors = api.service
                    // These tests count legacy grant reads with local sync disabled.
                    resource.settings =
                        object : WorkspaceSettingsService by resource.settings {
                            override suspend fun featureSwitches() =
                                EnabledFeatureSwitches(emptyList())
                        }
                },
                extraScopes = { jobs },
            ) { session, resources ->
                runCurrent()
                val cached = session.uiState.value.opening as OpeningWorkspace.Cached
                runStep { verification.complete(Unit) }
                val ready = session.readyWorkspace()
                assertSame(cached.entries.connectors, ready.connectors)
                runStep { ready.updates.foreground(true) }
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
