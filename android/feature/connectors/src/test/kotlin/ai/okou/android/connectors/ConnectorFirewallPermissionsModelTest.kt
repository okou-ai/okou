package ai.okou.android.connectors

import ai.okou.android.*
import ai.okou.android.connectors.ConnectorFirewallChoice as Choice
import ai.okou.android.connectors.ConnectorFirewallPolicy as Policy
import ai.okou.android.connectors.ConnectorPermissionAccess as Access
import ai.okou.android.connectors.ConnectorPermissionInvalidation as Invalidation
import ai.okou.android.connectors.ConnectorPermissionSave as SaveState
import ai.okou.android.connectors.ConnectorReadFailure as ReadFailure
import ai.okou.android.state.ConnectorDirectoryScope
import java.util.concurrent.CountDownLatch
import kotlin.time.*
import kotlin.time.Duration.Companion.hours
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

private const val CAL_READ = "读取日历与日程"
private const val CAL_WRITE = "创建和更新日程"

internal class ConnectorFirewallPermissionsModelTest : ConnectorModelTestFixture() {
    private val ConnectorModel.ui
        get() = uiState.value

    private fun ConnectorApiFixture.grant(
        permission: String,
        action: String,
        expiresAt: Instant? = null,
    ) = setFirewallGrant(CONNECTOR_CALENDAR, permission, action, expiresAt)

    private fun withCalPerms(
        configure: (ConnectorApiFixture) -> Unit = {},
        invalidations: Flow<Invalidation> = emptyFlow(),
        exercise: suspend (ConnectorApiFixture, ConnectorModel) -> Unit,
    ) =
        withModel(CONNECTOR_CALENDAR, configure, permissionInvalidations = invalidations) { f, m ->
            m.openPermissions()
            exercise(f, m)
        }

    private suspend fun ConnectorModel.openPermissions(slug: String? = null) {
        if (slug != null) select(ConnectorTarget.Builtin(slug))
        showPermissions()
        val _ = await {
            (slug == null || it.slug == slug) &&
                it.permissions.data != null &&
                it.permissionGrants.data != null
        }
    }

    private fun ConnectorModel.edit(permission: String, choice: Choice) =
        editPermissions(listOf(permission), choice)

    private fun ConnectorModel.editAndSave(permission: String, choice: Choice) {
        edit(permission, choice)
        savePermissions()
    }

    private suspend fun ConnectorModel.awaitSave(state: SaveState) = await {
        it.permissionSave == state
    }

    private suspend fun ConnectorModel.assertCalendarEditable() {
        val editable = await {
            it.slug == CONNECTOR_CALENDAR &&
                it.permissionAccess == Access.Editable &&
                it.permissionGrants.data != null
        }
        assertTrue(editable.canEditPermissions)
        assertNull(editable.permissionGrants.failure)
    }

    private fun assertLastWrite(fixture: ConnectorApiFixture, count: Int, mode: String) {
        assertEquals(count, fixture.firewallWrites.size)
        assertEquals(JsonPrimitive(mode), fixture.firewallWrites.last()["mode"])
    }

    private fun ConnectorUiState.policy(permission: String) =
        permissionGrants.data?.get(permission)?.policy

    private fun ConnectorUiState.plan() = permissionSavePlan(Clock.System.now())

    @Test
    fun unconnectedServiceUsesOnlyTheCatalog() =
        withModel("gmail") { fixture, model ->
            model.showPermissions()
            val preview = model.await { it.permissions.data != null }
            assertFalse(preview.canEditPermissions)
            assertEquals(Policy.Ask, preview.permissions.data?.defaultPolicy("读取邮件"))
            assertTrue(fixture.firewallReads.isEmpty())
        }

    @Test
    fun editorUsesOnePatchAndKeepsAnUnchangedTimer() {
        val expiry = Clock.System.now() + 1.hours
        withCalPerms(
            configure = {
                it.grant(CAL_READ, "allow", expiry)
                it.grant(CAL_WRITE, "allow", expiry)
            },
        ) { fixture, model ->
            withLatch({ fixture.firewallWriteGate = it }) {
                model.editAndSave(CAL_READ, Choice.AllowAlways)
                assertEquals(SaveState.Saving, model.ui.permissionSave)
                model.savePermissions()
                model.edit(CAL_WRITE, Choice.Deny)
            }
            val receipt = model.awaitSave(SaveState.Idle)
            val write = fixture.firewallWrites.single()
            assertEquals(JsonPrimitive("patch"), write["mode"])
            assertEquals(
                Json.parseToJsonElement(
                    """[{"permission":"$CAL_READ","action":"allow","expiresIn":"always"}]""",
                ),
                write["grants"],
            )
            assertEquals(expiry, receipt.permissionGrants.data?.get(CAL_WRITE)?.expiresAt)
            assertNull(receipt.permissionGrants.data?.get(CAL_READ)?.expiresAt)
            assertNull(receipt.plan())
        }
    }

    @Test
    fun realtimeReadbackPreservesTheDraftAndLossOfTheLastAccountDiscardsGrants() {
        val changes = MutableSharedFlow<Invalidation>()
        withCalPerms(invalidations = changes) { fixture, model ->
            model.edit(CAL_WRITE, Choice.Deny)
            fixture.grant(CAL_READ, "allow")
            changes.emit(Invalidation.Refresh)
            val refreshed = model.await { it.permissionGrants.data?.containsKey(CAL_READ) == true }
            assertEquals(mapOf(CAL_WRITE to Choice.Deny), refreshed.plan()?.grants)
            fixture.removeAccount(CONNECTOR_CALENDAR_PRIMARY)
            fixture.removeAccount(CONNECTOR_CALENDAR_SECONDARY)
            changes.emit(Invalidation.Refresh)
            val preview = model.await { !it.canEditPermissions }
            assertNotNull(preview.permissions.data)
            assertEquals(emptyList<ConnectorSavedAccount>(), preview.accounts.data)
            assertAllNull(preview.accounts.failure, preview.permissionGrants.data)
            assertNull(preview.permissionGrants.failure)
            assertTrue(preview.permissionDraft.edits.isEmpty())
        }
    }

    private suspend fun ConnectorModel.withHeldPermissionReplies(
        fixture: ConnectorApiFixture,
        block: suspend () -> Unit,
    ) {
        val captured = CountDownLatch(2)
        withLatch({ release ->
            fixture.onPermissionReadReply = { captured.signalAndAwait { release.await() } }
        }) {
            showPermissions()
            captured.awaitReady()
            fixture.onPermissionReadReply = null
            block()
        }
    }

    @Test
    fun reauthorizationSupersedesBothPermissionReadsAndKeepsTheDraft() =
        withCalPerms { fixture, model ->
            model.edit(CAL_WRITE, Choice.Deny)
            fixture.denyPermissionReads = true
            model.withHeldPermissionReplies(fixture) {
                fixture.denyPermissionReads = false
                fixture.reauthorizeCalendar()
                fixture.grant(CAL_READ, "allow")
                model.invalidateExternalChange(calendarTarget, CONNECTOR_CALENDAR_SECONDARY)
                model.await { it.policy(CAL_READ) == Policy.Allow }
            }
            val updated = model.await { it.permissions.startedAt == null }
            assertNotNull(updated.permissions.data)
            assertEquals(Policy.Allow, updated.policy(CAL_READ))
            assertEquals(mapOf(CAL_WRITE to Choice.Deny), updated.plan()?.grants)
        }

    @Test
    fun cardReceiptReplacesBothPermissionReadsBeforeTheirOldRepliesArrive() {
        val changes = MutableSharedFlow<Invalidation>()
        withCalPerms(invalidations = changes) { fixture, model ->
            model.withHeldPermissionReplies(fixture) {
                val tool = "find_time"
                fixture.firewallCatalogNamesForSlug = { listOf(CAL_READ, tool) }
                fixture.grant(tool, "allow")
                changes.emit(Invalidation.CardApplied("calendar"))
                val updated = model.await {
                    it.permissions.data?.supports(tool) == true && it.policy(tool) == Policy.Allow
                }
                assertTrue(updated.canEditPermissions)
            }
        }
    }

    @Test
    fun localResetReplacesAnInFlightCatalogBeforeItsOldReplyArrives() =
        withCalPerms(configure = { it.grant(CAL_WRITE, "deny") }) { fixture, model ->
            model.withHeldPermissionReplies(fixture) {
                fixture.firewallCatalogNamesForSlug = { listOf(CAL_READ) }
                model.resetPermissions()
                model.savePermissions()
                val updated = model.await {
                    it.permissions.data?.supports(CAL_WRITE) == false &&
                        it.confirmedPermissionGrants?.isEmpty() == true
                }
                assertEquals(SaveState.Idle, updated.permissionSave)
            }
        }

    @Test
    fun remoteResetRemovesPersonalToolsAndKeepsEditsToOtherPermissions() {
        val changes = MutableSharedFlow<Invalidation>()
        val tool = "find_time"
        withModel(CONNECTOR_CALENDAR, permissionInvalidations = changes) { fixture, model ->
            fixture.firewallCatalogNamesForSlug = { listOf(CAL_READ, tool) }
            fixture.grant(tool, "allow")
            model.showPermissions()
            val _ = model.await {
                it.permissions.data?.supports(tool) == true &&
                    it.permissionGrants.data?.containsKey(tool) == true
            }
            model.editPermissions(listOf(CAL_READ, tool), Choice.Deny)
            assertEquals(setOf(CAL_READ, tool), model.ui.permissionDraft.edits.keys)
            val _ =
                fixture.service.firewall.save(
                    CONNECTOR_CALENDAR,
                    ConnectorFirewallSavePlan(replace = true, grants = emptyMap()),
                )
            fixture.firewallCatalogNamesForSlug = { listOf(CAL_READ) }
            changes.emit(Invalidation.Refresh)
            val refreshed = model.await {
                it.permissionGrants.data?.isEmpty() == true &&
                    it.permissions.data?.supports(tool) == false
            }
            assertEquals(mapOf(CAL_READ to Choice.Deny), refreshed.plan()?.grants)
        }
    }

    @Test
    fun rejectedResetKeepsTheDraftAndSuccessReplacesAllGrants() =
        withCalPerms(configure = { it.grant(OTHER_CONNECTOR_ENDPOINTS, "deny") }) { fixture, model
            ->
            fixture.firewallWriteStatus = 400
            model.resetPermissions()
            model.savePermissions()
            val failed = model.awaitSave(SaveState.CatalogChanged)
            assertTrue(failed.permissionDraft.resetPending)
            assertNotNull(failed.plan())
            fixture.firewallWriteStatus = null
            model.savePermissions()
            val receipt = model.await {
                it.permissionSave == SaveState.Idle && it.permissionGrants.data?.isEmpty() == true
            }
            assertFalse(receipt.permissionDraft.resetPending)
            assertLastWrite(fixture, 2, "replace")
            assertEquals(0, fixture.firewallWrites.last().getValue("grants").jsonArray.size)
        }

    @Test
    fun uncertainSaveFailureRetainsDraftWithoutUnsolicitedReadback() =
        withCalPerms { fixture, model ->
            val readsBefore = fixture.firewallReads.size
            fixture.firewallWriteStatus = 500
            model.editAndSave(CAL_WRITE, Choice.Deny)
            val failed = model.awaitSave(SaveState.Failed)
            assertEquals(mapOf(CAL_WRITE to Choice.Deny), failed.permissionDraft.edits)
            assertNull(failed.permissionGrants.confirmedAt)
            assertEquals(readsBefore, fixture.firewallReads.size)
        }

    @Test
    fun lostAllowReplyDoesNotDiscardAnExplicitDenyMatchingTheOldGrant() =
        withCalPerms(configure = { it.grant(CAL_WRITE, "deny") }) { fixture, model ->
            fixture.loseFirewallReply = true
            model.editAndSave(CAL_WRITE, Choice.AllowAlways)
            val _ = model.awaitSave(SaveState.Failed)
            fixture.loseFirewallReply = false
            model.edit(CAL_WRITE, Choice.Deny)
            assertNotNull(model.ui.plan())
            model.savePermissions()
            val saved = model.awaitSave(SaveState.Idle)
            assertLastWrite(fixture, 2, "patch")
            assertEquals(Policy.Deny, saved.policy(CAL_WRITE))
            assertNull(saved.plan())
        }

    @Test
    fun resetAfterLostReplyCanRemoveAnOverrideMissingFromTheOldGrants() =
        withModel(CONNECTOR_CALENDAR) { fixture, model ->
            model.showPermissions()
            val _ = model.await {
                it.permissions.data != null && it.permissionGrants.data?.isEmpty() == true
            }
            fixture.loseFirewallReply = true
            model.editAndSave(CAL_WRITE, Choice.AllowAlways)
            val _ = model.awaitSave(SaveState.Failed)
            fixture.loseFirewallReply = false
            model.resetPermissions()
            assertTrue(model.ui.plan()?.replace == true)
            model.savePermissions()
            val saved = model.awaitSave(SaveState.Idle)
            assertLastWrite(fixture, 2, "replace")
            assertTrue(saved.permissionGrants.data?.isEmpty() == true)
            assertNull(saved.plan())
        }

    @Test
    fun deniedSaveClearsGrantsAndLeavesSaveIdle() = withCalPerms { fixture, model ->
        fixture.firewallWriteStatus = 403
        model.editAndSave(CAL_WRITE, Choice.Deny)
        val denied = model.await { it.permissionSave == SaveState.Idle && !it.canEditPermissions }
        assertEquals(ReadFailure.Unavailable, denied.permissionGrants.failure)
        assertTrue(denied.permissionDraft.edits.isEmpty())
    }

    @Test
    fun reopeningFreshPermissionsSilentlyRefreshesGrants() = withCalPerms { fixture, model ->
        model.hidePermissions()
        fixture.grant(CAL_READ, "allow")
        model.showPermissions()
        assertNotNull(model.ui.permissionGrants.data)
        val actual = model.await { it.policy(CAL_READ) == Policy.Allow }.policy(CAL_READ)
        assertEquals(Policy.Allow, actual)
    }

    @Test
    fun switchingServicesDuringSaveLoadsOtherGrantsAndDoesNotCachePreSaveGrants() =
        withCalPerms { fixture, model ->
            fixture.setFirewallGrant("slack", CAL_READ, "allow")
            withLatch({ fixture.firewallWriteGate = it }) {
                model.editAndSave(CAL_WRITE, Choice.Deny)
                fixture.firewallWriteStarted.awaitReady()
                model.openPermissions("slack")
                assertEquals(Policy.Allow, model.ui.policy(CAL_READ))
            }
            model.select(ConnectorTarget.Builtin(CONNECTOR_CALENDAR))
            model.showPermissions()
            val cal = model.await {
                it.slug == CONNECTOR_CALENDAR && it.policy(CAL_WRITE) == Policy.Deny
            }
            assertEquals(Policy.Deny, cal.policy(CAL_WRITE))
        }

    @Test
    fun realtimeRefreshPrunesConvergedEditsWhileKeepingRemainingChanges() {
        val changes = MutableSharedFlow<Invalidation>()
        withCalPerms(invalidations = changes) { fixture, model ->
            model.edit(CAL_READ, Choice.AllowAlways)
            model.edit(CAL_WRITE, Choice.Deny)
            fixture.grant(CAL_READ, "allow")
            changes.emit(Invalidation.Refresh)
            val refreshed = model.await { it.policy(CAL_READ) == Policy.Allow }
            assertEquals(mapOf(CAL_WRITE to Choice.Deny), refreshed.permissionDraft.edits)
        }
    }

    @Test
    fun overviewDenialDoesNotResolvePermissionsWhileAccountReadIsPending() =
        withModel("gmail") { fixture, model ->
            fixture.rejectOverviewStatus = 403
            model.pauseAndResume()
            val _ = model.await { it.connected.failure == ReadFailure.Unavailable }
            withLatch({ fixture.accountsReplyGate = it }) {
                model.select(ConnectorTarget.Builtin(CONNECTOR_CALENDAR))
                model.showPermissions()
                val pending = model.await {
                    it.slug == CONNECTOR_CALENDAR &&
                        it.connected.failure == ReadFailure.Unavailable &&
                        it.permissions.data != null
                }
                assertEquals(Access.Pending, pending.permissionAccess)
                assertTrue(fixture.firewallReads.isEmpty())
            }
            model.assertCalendarEditable()
        }

    @Test
    fun staleCatalogRefreshIsReplacedAfter400Rejection() = withCalPerms { fixture, model ->
        val started = CountDownLatch(1)
        fixture.firewallCatalogStarted = started
        withLatch({ fixture.firewallCatalogGate = it }) {
            model.pauseAndResume()
            started.awaitReady()
            fixture.firewallCatalogGate = null
            fixture.firewallCatalogStarted = null
            fixture.firewallCatalogNamesForSlug = { listOf(CAL_READ) }
            fixture.firewallWriteStatus = 400
            model.editAndSave(CAL_WRITE, Choice.Deny)
            val updated = model.await {
                it.permissionSave == SaveState.CatalogChanged &&
                    it.permissions.data?.supports(CAL_WRITE) == false
            }
            assertTrue(updated.permissionDraft.edits.isEmpty())
        }
    }

    @Test
    fun overviewDenialClearsUnverifiedGrantsWhileAccountReadIsPending() =
        withModel("gmail") { fixture, model ->
            val _ = model.await { it.connected.data != null }
            withLatch({ fixture.accountsReplyGate = it }) {
                model.openPermissions(CONNECTOR_CALENDAR)
                model.edit(CAL_WRITE, Choice.Deny)
                fixture.rejectOverviewStatus = 403
                model.enterDirectoryTab(ConnectorDirectoryScope.Connected)
                val pending = model.await {
                    it.connected.failure == ReadFailure.Unavailable &&
                        it.permissionGrants.data == null
                }
                assertEquals(Access.Pending, pending.permissionAccess)
                assertTrue(pending.permissionDraft.edits.isEmpty())
            }
            model.assertCalendarEditable()
        }

    @Test
    fun switchingServicesCancelsPendingRetryWaitImmediately() {
        val rejected = CountDownLatch(1)
        withCalPerms { fixture, model ->
            fixture.firewallWriteRetryAfterSeconds = 60
            fixture.firewallWriteStatusForSlug = {
                if (it == CONNECTOR_CALENDAR) {
                    rejected.countDown()
                    429
                } else null
            }
            model.editAndSave(CAL_WRITE, Choice.Deny)
            rejected.awaitReady()
            model.select(ConnectorTarget.Builtin("slack"))
            fixture.firewallWriteRetryAfterSeconds = null
            fixture.firewallWriteStatusForSlug = null
            model.openPermissions(CONNECTOR_CALENDAR)
            model.editAndSave(CAL_WRITE, Choice.Deny)
            val saved = model.await {
                it.slug == CONNECTOR_CALENDAR &&
                    it.permissionSave == SaveState.Idle &&
                    it.policy(CAL_WRITE) == Policy.Deny
            }
            assertEquals(Policy.Deny, saved.policy(CAL_WRITE))
            assertEquals(2, fixture.firewallWrites.size)
        }
    }
}
