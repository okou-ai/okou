package ai.okou.android.auth

import ai.okou.android.CONNECTOR_CALENDAR
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.TestOkouApplication
import ai.okou.android.chat.ChatChanges
import ai.okou.android.chat.ConnectorCardPhase as Phase
import ai.okou.android.chat.ConnectorConversationAction
import ai.okou.android.chat.ConnectorConversationRequest
import ai.okou.android.chat.ConnectorPolicyApprovalStore
import ai.okou.android.chat.Permission
import ai.okou.android.chat.awaitConnectorEntry
import ai.okou.android.chat.awaitConnectorPhase
import ai.okou.android.connectors.ConnectorFirewallChoice
import ai.okou.android.connectors.ConnectorModel
import ai.okou.android.connectors.ConnectorTarget
import ai.okou.android.connectors.PermissionDuration
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class WorkspaceConnectorPermissionsTest : SessionModelTestFixture() {
    private val calendar = Permission(CONNECTOR_CALENDAR, "读取日历与日程")
    private val jobs = mutableListOf<Job>()

    @Test
    fun editorAndCardsRefreshEachOtherWithoutReadingBackTheirOwnWrites() =
        workspaceTest { session, _, api ->
            val (editor, cards) = session.readyWorkspace().openPermissions()
            val beforeSave = api.firewallReads.size
            editor.editPermissions(listOf(calendar.name), ConnectorFirewallChoice.Deny)
            editor.savePermissions()
            cards.awaitCalendar(false)
            assertEquals(beforeSave + 1, api.firewallReads.size)

            api.authorizeGmail()
            api.firewallWriteStatusForSlug = { if (it == "gmail") 503 else null }
            cards.activate("batch", request(calendar, Permission("gmail", "读取邮件")))
            val batch = cards.entries.awaitConnectorPhase("batch", Phase.Ready)
            val beforeApply = api.firewallReads.size
            cards.confirmPolicy("batch", batch)
            cards.entries.awaitConnectorPhase("batch", Phase.ApplyFailed)
            editor.awaitCalendar(true)
            cards.awaitCalendar(true)
            runCurrent()
            val failed = cards.entries.value.getValue("batch")
            assertEquals(Phase.ApplyFailed, failed.phase)
            assertEquals(PermissionDuration.Hour, failed.selectedDuration)
            assertEquals(beforeApply + 2, api.firewallReads.size)
        }

    @Test
    fun cachedStartupRefreshesOncePerRemoteChangeAndStopsOnWorkspaceSwitch() =
        workspaceTest { session, resources, api ->
            val first = session.readyWorkspace()
            val realtime = resources.single().realtime
            val (editor, cards) = first.openPermissions()
            val initial = api.firewallReads.size
            api.setFirewallGrant(calendar.slug, calendar.name, "deny")
            realtime.invalidate(ChatChanges(connectorPermissions = true))
            editor.awaitCalendar(false)
            cards.awaitCalendar(false)
            assertEquals(initial + 2, api.firewallReads.size)

            api.setFirewallGrant(calendar.slug, calendar.name, "allow")
            realtime.invalidate(ChatChanges(resync = true))
            editor.awaitCalendar(true)
            cards.awaitCalendar(true)
            assertEquals(initial + 4, api.firewallReads.size)

            session.chooseWorkspace("org-b", session.uiState.value.generation)
            runCurrent()
            val second = session.readyWorkspace()
            assertEquals("org-b", second.identity.workspaceId)
            val (nextEditor, nextCards) = second.openPermissions()
            val afterSwitch = api.firewallReads.size
            api.setFirewallGrant(calendar.slug, calendar.name, "deny")
            realtime.invalidate()
            first.entries.connectorPermissions.editorSaved()
            first.entries.connectorPermissions.cardApplied("batch")
            runCurrent()
            assertEquals(afterSwitch, api.firewallReads.size)
            assertFalse(nextCards.entries.value.getValue("calendar").needsPolicyChange)

            // Both notifications arrive before either listener runs. Each skips a different echo.
            second.entries.connectorPermissions.cardApplied("calendar")
            second.entries.connectorPermissions.editorSaved()
            nextEditor.awaitCalendar(false)
            nextCards.awaitCalendar(false)
            assertEquals(afterSwitch + 2, api.firewallReads.size)
        }

    private fun workspaceTest(
        exercise: suspend TestScope.(SessionModel, List<Resource>, ConnectorApiFixture) -> Unit,
    ) {
        val verification = CompletableDeferred<Unit>()
        val auth = memberAuth().apply { refreshAction = { verification.await() } }
        ConnectorApiFixture().use { api ->
            api.setFirewallGrant(calendar.slug, calendar.name, "allow")
            check(
                auth,
                configure = { it.connectors = api.service },
                extraScopes = { jobs },
            ) { session, resources ->
                runCurrent()
                val cached = session.uiState.value.opening as OpeningWorkspace.Cached
                verification.complete(Unit)
                runCurrent()
                val ready = session.readyWorkspace()
                assertSame(cached.entries.connectors, ready.connectors)
                ready.chats.updates.foreground(true)
                runCurrent()
                exercise(session, resources, api)
            }
        }
    }

    private suspend fun ReadyWorkspace.openPermissions():
        Pair<ConnectorModel, ConnectorPolicyApprovalStore> {
        val editor = checkNotNull(connectors)
        val registry = checkNotNull(actionCards)
        jobs += editor.viewModelScope.coroutineContext.job
        jobs += registry.viewModelScope.coroutineContext.job
        val cards = checkNotNull(registry.connectors).policy
        editor.setOpen(true, loadBrowse = false)
        editor.select(ConnectorTarget.Builtin(calendar.slug))
        editor.showPermissions()
        cards.activate("calendar", request(calendar))
        editor.awaitCalendar(true)
        cards.awaitCalendar(true)
        return editor to cards
    }

    private fun request(vararg items: Permission) =
        ConnectorConversationRequest(
            "01a24a49-3810-796a-a869-67ff8a19c3ee",
            null,
            ConnectorConversationAction.Permissions(
                items.toList(),
                allow = true,
                duration = PermissionDuration.Hour,
                batch = items.size > 1,
            ),
        )

    private suspend fun ConnectorModel.awaitCalendar(allowed: Boolean) {
        uiState.first {
            it.permissions.data != null &&
                it.confirmedPermissionGrants?.get(calendar.name)?.allowed == allowed
        }
    }

    private suspend fun ConnectorPolicyApprovalStore.awaitCalendar(allowed: Boolean) {
        entries.awaitConnectorEntry("calendar") {
            it.phase == Phase.Ready && it.permissions.single().allowed == allowed
        }
    }
}
