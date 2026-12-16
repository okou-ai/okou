package ai.okou.android.connectors

import ai.okou.android.CONNECTOR_CALENDAR
import ai.okou.android.CONNECTOR_CALENDAR_PRIMARY
import ai.okou.android.CONNECTOR_CALENDAR_SECONDARY
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val CALENDAR_READ = "读取日历与日程"
private const val CALENDAR_WRITE = "创建和更新日程"

internal class ConnectorFirewallPermissionsModelTest : ConnectorModelTestFixture() {
    @Test
    fun unconnectedServiceUsesOnlyTheCatalog() =
        withModel("gmail") { fixture, model ->
            model.showPermissions()
            val preview = model.await { it.permissions.data != null }
            assertFalse(preview.canEditPermissions)
            assertEquals(
                ConnectorFirewallPolicy.Ask,
                preview.permissions.data?.defaultPolicy("读取邮件"),
            )
            assertTrue(fixture.firewallReads.isEmpty())
        }

    @Test
    fun rejectedHttpDraftCannotBecomeAToolGrantAfterCatalogRefresh() {
        val permission = "read_events"
        withModel(
            CONNECTOR_CALENDAR,
            configure = { fixture ->
                fixture.firewallCatalogNamesForSlug = { listOf(permission) }
                fixture.setFirewallGrant(CONNECTOR_CALENDAR, permission, "allow")
            },
        ) { fixture, model ->
            model.showPermissions()
            model.await { it.permissions.data != null && it.permissionGrants.data != null }
            model.resetPermissions()
            model.editPermissions(listOf(permission), ConnectorFirewallChoice.AllowHour)
            assertTrue(model.uiState.value.permissionDraft.resetPending)

            fixture.firewallUsesTools = true
            fixture.setFirewallGrant(CONNECTOR_CALENDAR, permission, "deny")
            fixture.firewallWriteStatus = 400
            model.savePermissions()
            val refreshed = model.await {
                it.permissions.data?.target?.scope == ConnectorPermissionScope.Tool &&
                    it.permissionGrants.data != null
            }
            assertEquals(ConnectorFirewallDraft(), refreshed.permissionDraft)
            assertEquals(
                ConnectorFirewallPolicy.Deny,
                refreshed.permissionGrants.data?.get(permission)?.policy,
            )
            assertNull(refreshed.permissionSavePlan(Clock.System.now()))
            assertNull(fixture.firewallWrites.single()["permissionType"])
        }
    }

    @Test
    fun consecutiveToolChangesUseTheToolPermissionType() =
        withModel(CONNECTOR_CALENDAR, configure = { it.firewallUsesTools = true }) { fixture, model
            ->
            model.showPermissions()
            model.await {
                it.permissions.data?.target?.scope == ConnectorPermissionScope.Tool &&
                    it.permissionGrants.data != null
            }
            model.editPermissions(listOf(CALENDAR_READ), ConnectorFirewallChoice.AllowHour)
            model.savePermissions()
            model.await {
                it.permissionSave == ConnectorPermissionSave.Idle &&
                    it.permissionGrants.data?.get(CALENDAR_READ)?.policy ==
                        ConnectorFirewallPolicy.Allow
            }
            model.editPermissions(listOf(CALENDAR_READ), ConnectorFirewallChoice.Deny)
            model.savePermissions()
            model.await {
                it.permissionSave == ConnectorPermissionSave.Idle &&
                    it.permissionGrants.data?.get(CALENDAR_READ)?.policy ==
                        ConnectorFirewallPolicy.Deny
            }
            assertEquals(
                listOf(JsonPrimitive("tool"), JsonPrimitive("tool")),
                fixture.firewallWrites.map { it["permissionType"] },
            )
        }

    @Test
    fun editorUsesOnePatchAndKeepsAnUnchangedTimer() {
        val expiry = Clock.System.now() + 1.hours
        withModel(
            CONNECTOR_CALENDAR,
            configure = {
                it.setFirewallGrant(CONNECTOR_CALENDAR, CALENDAR_READ, "allow", expiry)
                it.setFirewallGrant(CONNECTOR_CALENDAR, CALENDAR_WRITE, "allow", expiry)
            },
        ) { fixture, model ->
            model.showPermissions()
            model.await { it.permissions.data != null && it.permissionGrants.data != null }
            val gate = CountDownLatch(1)
            fixture.firewallWriteGate = gate
            model.editPermissions(listOf(CALENDAR_READ), ConnectorFirewallChoice.AllowAlways)
            model.savePermissions()
            try {
                assertEquals(ConnectorPermissionSave.Saving, model.uiState.value.permissionSave)
                model.savePermissions()
                model.editPermissions(listOf(CALENDAR_WRITE), ConnectorFirewallChoice.Deny)
            } finally {
                gate.countDown()
            }
            val receipt = model.await { it.permissionSave == ConnectorPermissionSave.Idle }
            val write = fixture.firewallWrites.single()
            assertEquals(JsonPrimitive("patch"), write["mode"])
            assertEquals(
                Json.parseToJsonElement(
                    """[{"permission":"$CALENDAR_READ","action":"allow","expiresIn":"always"}]""",
                ),
                write["grants"],
            )
            assertEquals(
                expiry,
                receipt.permissionGrants.data?.get(CALENDAR_WRITE)?.expiresAt,
            )
            assertNull(receipt.permissionGrants.data?.get(CALENDAR_READ)?.expiresAt)
            assertNull(receipt.permissionSavePlan(Clock.System.now()))
        }
    }

    @Test
    fun realtimeReadbackPreservesTheDraftAndLossOfTheLastAccountDiscardsGrants() {
        val changes = MutableSharedFlow<ConnectorPermissionInvalidation>()
        withModel(CONNECTOR_CALENDAR, permissionInvalidations = changes) { fixture, model ->
            model.showPermissions()
            model.await { it.permissions.data != null && it.permissionGrants.data != null }
            model.editPermissions(listOf(CALENDAR_WRITE), ConnectorFirewallChoice.Deny)
            fixture.setFirewallGrant(CONNECTOR_CALENDAR, CALENDAR_READ, "allow")
            changes.emit(ConnectorPermissionInvalidation.Refresh)
            val refreshed = model.await {
                it.permissionGrants.data?.containsKey(CALENDAR_READ) == true
            }
            assertEquals(
                mapOf(CALENDAR_WRITE to ConnectorFirewallChoice.Deny),
                refreshed.permissionSavePlan(Clock.System.now())?.grants,
            )

            model.chatOptions.openOverview()
            fixture.removeAccount(CONNECTOR_CALENDAR_PRIMARY)
            fixture.removeAccount(CONNECTOR_CALENDAR_SECONDARY)
            changes.emit(ConnectorPermissionInvalidation.Refresh)
            val preview = model.await { !it.canEditPermissions }
            assertNotNull(preview.permissions.data)
            assertEquals(emptyList<ConnectorSavedAccount>(), preview.accounts.data)
            assertNull(preview.accounts.failure)
            assertNull(preview.permissionGrants.data)
            assertNull(preview.permissionGrants.failure)
            assertTrue(preview.permissionDraft.edits.isEmpty())
            assertNull(model.chatOptions.state.value.overview.confirmedAt)
        }
    }

    @Test
    fun rejectedResetKeepsTheDraftAndSuccessReplacesAllGrants() =
        withModel(
            CONNECTOR_CALENDAR,
            configure = {
                it.setFirewallGrant(CONNECTOR_CALENDAR, OTHER_CONNECTOR_ENDPOINTS, "deny")
            },
        ) { fixture, model ->
            model.showPermissions()
            model.await { it.permissions.data != null && it.permissionGrants.data != null }
            fixture.firewallWriteStatus = 400
            model.resetPermissions()
            model.savePermissions()
            val failed = model.await { it.permissionSave == ConnectorPermissionSave.CatalogChanged }
            assertTrue(failed.permissionDraft.resetPending)
            assertNotNull(failed.permissionSavePlan(Clock.System.now()))

            fixture.firewallWriteStatus = null
            model.savePermissions()
            val receipt = model.await {
                it.permissionSave == ConnectorPermissionSave.Idle &&
                    it.permissionGrants.data?.isEmpty() == true
            }
            assertFalse(receipt.permissionDraft.resetPending)
            assertEquals(2, fixture.firewallWrites.size)
            assertEquals(JsonPrimitive("replace"), fixture.firewallWrites.last()["mode"])
            assertEquals(0, fixture.firewallWrites.last().getValue("grants").jsonArray.size)
        }

    @Test
    fun uncertainSaveFailureRetainsDraftWithoutUnsolicitedReadback() =
        withModel(CONNECTOR_CALENDAR) { fixture, model ->
            model.showPermissions()
            model.await { it.permissions.data != null && it.permissionGrants.data != null }
            val readsBefore = fixture.firewallReads.size
            fixture.firewallWriteStatus = 500
            model.editPermissions(listOf(CALENDAR_WRITE), ConnectorFirewallChoice.Deny)
            model.savePermissions()
            val failed = model.await { it.permissionSave == ConnectorPermissionSave.Failed }
            assertEquals(
                mapOf(CALENDAR_WRITE to ConnectorFirewallChoice.Deny),
                failed.permissionDraft.edits,
            )
            assertNull(failed.permissionGrants.confirmedAt)
            assertEquals(readsBefore, fixture.firewallReads.size)
        }

    @Test
    fun lostAllowReplyDoesNotDiscardAnExplicitDenyMatchingTheOldGrant() =
        withModel(
            CONNECTOR_CALENDAR,
            configure = { it.setFirewallGrant(CONNECTOR_CALENDAR, CALENDAR_WRITE, "deny") },
        ) { fixture, model ->
            model.showPermissions()
            model.await { it.permissions.data != null && it.permissionGrants.data != null }
            fixture.loseFirewallReply = true
            model.editPermissions(listOf(CALENDAR_WRITE), ConnectorFirewallChoice.AllowAlways)
            model.savePermissions()
            model.await { it.permissionSave == ConnectorPermissionSave.Failed }

            fixture.loseFirewallReply = false
            model.editPermissions(listOf(CALENDAR_WRITE), ConnectorFirewallChoice.Deny)
            assertNotNull(model.uiState.value.permissionSavePlan(Clock.System.now()))
            model.savePermissions()
            val saved = model.await { it.permissionSave == ConnectorPermissionSave.Idle }
            assertEquals(2, fixture.firewallWrites.size)
            assertEquals(JsonPrimitive("patch"), fixture.firewallWrites.last()["mode"])
            assertEquals(
                ConnectorFirewallPolicy.Deny,
                saved.permissionGrants.data?.get(CALENDAR_WRITE)?.policy,
            )
            assertNull(saved.permissionSavePlan(Clock.System.now()))
        }

    @Test
    fun resetAfterLostReplyCanRemoveAnOverrideMissingFromTheOldGrants() =
        withModel(CONNECTOR_CALENDAR) { fixture, model ->
            model.showPermissions()
            model.await {
                it.permissions.data != null && it.permissionGrants.data?.isEmpty() == true
            }
            fixture.loseFirewallReply = true
            model.editPermissions(listOf(CALENDAR_WRITE), ConnectorFirewallChoice.AllowAlways)
            model.savePermissions()
            model.await { it.permissionSave == ConnectorPermissionSave.Failed }

            fixture.loseFirewallReply = false
            model.resetPermissions()
            assertTrue(model.uiState.value.permissionSavePlan(Clock.System.now())?.replace == true)
            model.savePermissions()
            val saved = model.await { it.permissionSave == ConnectorPermissionSave.Idle }
            assertEquals(2, fixture.firewallWrites.size)
            assertEquals(JsonPrimitive("replace"), fixture.firewallWrites.last()["mode"])
            assertTrue(saved.permissionGrants.data?.isEmpty() == true)
            assertNull(saved.permissionSavePlan(Clock.System.now()))
        }

    @Test
    fun deniedSaveClearsGrantsAndLeavesSaveIdle() =
        withModel(CONNECTOR_CALENDAR) { fixture, model ->
            model.showPermissions()
            model.await { it.permissions.data != null && it.permissionGrants.data != null }
            fixture.firewallWriteStatus = 403
            model.editPermissions(listOf(CALENDAR_WRITE), ConnectorFirewallChoice.Deny)
            model.savePermissions()
            val denied = model.await {
                it.permissionSave == ConnectorPermissionSave.Idle && !it.canEditPermissions
            }
            assertEquals(ConnectorReadFailure.Unavailable, denied.permissionGrants.failure)
            assertTrue(denied.permissionDraft.edits.isEmpty())
        }

    @Test
    fun reopeningFreshPermissionsSilentlyRefreshesGrants() =
        withModel(CONNECTOR_CALENDAR) { fixture, model ->
            model.showPermissions()
            model.await { it.permissions.data != null && it.permissionGrants.data != null }
            model.hidePermissions()
            fixture.setFirewallGrant(CONNECTOR_CALENDAR, CALENDAR_READ, "allow")
            model.showPermissions()
            assertNotNull(model.uiState.value.permissionGrants.data)
            val refreshed = model.await {
                it.permissionGrants.data?.get(CALENDAR_READ)?.policy ==
                    ConnectorFirewallPolicy.Allow
            }
            assertEquals(
                ConnectorFirewallPolicy.Allow,
                refreshed.permissionGrants.data?.get(CALENDAR_READ)?.policy,
            )
        }

    @Test
    fun switchingServicesDuringSaveLoadsOtherGrantsAndDoesNotCachePreSaveGrants() =
        withModel(CONNECTOR_CALENDAR) { fixture, model ->
            fixture.setFirewallGrant("slack", CALENDAR_READ, "allow")
            model.showPermissions()
            model.await { it.permissions.data != null && it.permissionGrants.data != null }
            val gate = CountDownLatch(1)
            fixture.firewallWriteGate = gate
            model.editPermissions(listOf(CALENDAR_WRITE), ConnectorFirewallChoice.Deny)
            model.savePermissions()
            try {
                withContext(Dispatchers.IO) {
                    assertTrue(fixture.firewallWriteStarted.await(10, TimeUnit.SECONDS))
                }
                model.select("slack")
                model.showPermissions()
                val slack = model.await {
                    it.slug == "slack" &&
                        it.permissions.data != null &&
                        it.permissionGrants.data != null
                }
                assertEquals(
                    ConnectorFirewallPolicy.Allow,
                    slack.permissionGrants.data?.get(CALENDAR_READ)?.policy,
                )
            } finally {
                gate.countDown()
            }
            model.select(CONNECTOR_CALENDAR)
            model.showPermissions()
            val calendar = model.await {
                it.slug == CONNECTOR_CALENDAR &&
                    it.permissionGrants.data?.get(CALENDAR_WRITE)?.policy ==
                        ConnectorFirewallPolicy.Deny
            }
            assertEquals(
                ConnectorFirewallPolicy.Deny,
                calendar.permissionGrants.data?.get(CALENDAR_WRITE)?.policy,
            )
        }

    @Test
    fun realtimeRefreshPrunesConvergedEditsWhileKeepingRemainingChanges() {
        val changes = MutableSharedFlow<ConnectorPermissionInvalidation>()
        withModel(CONNECTOR_CALENDAR, permissionInvalidations = changes) { fixture, model ->
            model.showPermissions()
            model.await { it.permissions.data != null && it.permissionGrants.data != null }
            model.editPermissions(listOf(CALENDAR_READ), ConnectorFirewallChoice.AllowAlways)
            model.editPermissions(listOf(CALENDAR_WRITE), ConnectorFirewallChoice.Deny)
            fixture.setFirewallGrant(CONNECTOR_CALENDAR, CALENDAR_READ, "allow")
            changes.emit(ConnectorPermissionInvalidation.Refresh)
            val refreshed = model.await {
                it.permissionGrants.data?.get(CALENDAR_READ)?.policy ==
                    ConnectorFirewallPolicy.Allow
            }
            assertEquals(
                mapOf(CALENDAR_WRITE to ConnectorFirewallChoice.Deny),
                refreshed.permissionDraft.edits,
            )
        }
    }

    @Test
    fun overviewDenialDoesNotResolvePermissionsWhileAccountReadIsPending() {
        val gate = CountDownLatch(1)
        withModel("gmail") { fixture, model ->
            fixture.rejectOverviewStatus = 403
            model.pause()
            model.resume()
            model.await { it.connected.failure == ConnectorReadFailure.Unavailable }
            fixture.accountsReplyGate = gate
            model.select(CONNECTOR_CALENDAR)
            model.showPermissions()
            try {
                val pending = model.await {
                    it.slug == CONNECTOR_CALENDAR &&
                        it.connected.failure == ConnectorReadFailure.Unavailable &&
                        it.permissions.data != null
                }
                assertEquals(ConnectorPermissionAccess.Pending, pending.permissionAccess)
                assertTrue(fixture.firewallReads.isEmpty())
            } finally {
                gate.countDown()
            }
            val editable = model.await {
                it.slug == CONNECTOR_CALENDAR &&
                    it.permissionAccess == ConnectorPermissionAccess.Editable &&
                    it.permissionGrants.data != null
            }
            assertTrue(editable.canEditPermissions)
            assertNull(editable.permissionGrants.failure)
        }
    }

    @Test
    fun staleCatalogRefreshIsReplacedAfter400Rejection() {
        val gate = CountDownLatch(1)
        val started = CountDownLatch(1)
        withModel(CONNECTOR_CALENDAR) { fixture, model ->
            model.showPermissions()
            model.await { it.permissions.data != null && it.permissionGrants.data != null }
            fixture.firewallCatalogStarted = started
            fixture.firewallCatalogGate = gate
            model.pause()
            model.resume()
            try {
                withContext(Dispatchers.IO) { assertTrue(started.await(10, TimeUnit.SECONDS)) }
                fixture.firewallCatalogGate = null
                fixture.firewallCatalogStarted = null
                fixture.firewallCatalogNamesForSlug = { listOf(CALENDAR_READ) }
                fixture.firewallWriteStatus = 400
                model.editPermissions(listOf(CALENDAR_WRITE), ConnectorFirewallChoice.Deny)
                model.savePermissions()
                val updated = model.await {
                    it.permissionSave == ConnectorPermissionSave.CatalogChanged &&
                        it.permissions.data?.supports(CALENDAR_WRITE) == false
                }
                assertTrue(updated.permissionDraft.edits.isEmpty())
            } finally {
                gate.countDown()
            }
        }
    }

    @Test
    fun overviewDenialClearsUnverifiedGrantsWhileAccountReadIsPending() {
        val gate = CountDownLatch(1)
        withModel("gmail") { fixture, model ->
            model.await { it.connected.data != null }
            fixture.accountsReplyGate = gate
            model.select(CONNECTOR_CALENDAR)
            model.showPermissions()
            try {
                model.await {
                    it.slug == CONNECTOR_CALENDAR &&
                        it.permissions.data != null &&
                        it.permissionGrants.data != null
                }
                model.editPermissions(listOf(CALENDAR_WRITE), ConnectorFirewallChoice.Deny)
                fixture.rejectOverviewStatus = 403
                model.chatOptions.showOverview(opening = true)
                val pending = model.await {
                    it.connected.failure == ConnectorReadFailure.Unavailable &&
                        it.permissionGrants.data == null
                }
                assertEquals(ConnectorPermissionAccess.Pending, pending.permissionAccess)
                assertTrue(pending.permissionDraft.edits.isEmpty())
            } finally {
                gate.countDown()
            }
            val editable = model.await {
                it.slug == CONNECTOR_CALENDAR &&
                    it.permissionAccess == ConnectorPermissionAccess.Editable &&
                    it.permissionGrants.data != null
            }
            assertTrue(editable.canEditPermissions)
            assertNull(editable.permissionGrants.failure)
        }
    }

    @Test
    fun switchingServicesCancelsPendingRetryWaitImmediately() {
        val rejected = CountDownLatch(1)
        withModel(CONNECTOR_CALENDAR) { fixture, model ->
            model.showPermissions()
            model.await { it.permissions.data != null && it.permissionGrants.data != null }
            fixture.firewallWriteRetryAfterSeconds = 60
            fixture.firewallWriteStatusForSlug = { slug ->
                if (slug == CONNECTOR_CALENDAR) {
                    rejected.countDown()
                    429
                } else null
            }
            model.editPermissions(listOf(CALENDAR_WRITE), ConnectorFirewallChoice.Deny)
            model.savePermissions()
            withContext(Dispatchers.IO) { assertTrue(rejected.await(10, TimeUnit.SECONDS)) }
            model.select("slack")
            fixture.firewallWriteRetryAfterSeconds = null
            fixture.firewallWriteStatusForSlug = null
            model.select(CONNECTOR_CALENDAR)
            model.showPermissions()
            model.await {
                it.slug == CONNECTOR_CALENDAR &&
                    it.permissions.data != null &&
                    it.permissionGrants.data != null
            }
            model.editPermissions(listOf(CALENDAR_WRITE), ConnectorFirewallChoice.Deny)
            model.savePermissions()
            val saved = model.await {
                it.slug == CONNECTOR_CALENDAR &&
                    it.permissionSave == ConnectorPermissionSave.Idle &&
                    it.permissionGrants.data?.get(CALENDAR_WRITE)?.policy ==
                        ConnectorFirewallPolicy.Deny
            }
            assertEquals(
                ConnectorFirewallPolicy.Deny,
                saved.permissionGrants.data?.get(CALENDAR_WRITE)?.policy,
            )
            assertEquals(2, fixture.firewallWrites.size)
        }
    }
}
