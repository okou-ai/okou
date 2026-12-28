package ai.okou.android.remotedevices

import ai.okou.android.api.httpError
import ai.okou.android.remotedevices.RemoteDeviceFeedbackKind.SharingSaveFailed
import ai.okou.android.remotedevices.RemoteDeviceMutationResult.Cancelled
import ai.okou.android.remotedevices.RemoteDeviceMutationResult.Failed
import ai.okou.android.remotedevices.RemoteDeviceMutationResult.Succeeded
import ai.okou.android.remotedevices.RemoteDeviceSharingAudience.Members
import ai.okou.android.remotedevices.RemoteDeviceSharingAudience.Organization
import ai.okou.android.remotedevices.RemoteDeviceSharingAudience.Private
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal abstract class ComputerSharingFixture : RemoteDeviceDirectoryFixture() {
    protected val me = member("u-me", "You")
    protected val alice = member("u-2", "Alice")
    protected val bob = member("u-3", "Bob")
    protected val carol = member("u-4", "Carol")

    protected fun member(id: String, name: String) =
        WorkspaceMemberSummary(
            userId = id,
            email = "$id@okou.ai",
            firstName = name,
            lastName = null,
            imageUrl = "",
            isAdmin = false,
        )

    protected inner class SharingSession(val h: Harness, val device: RemoteDeviceItem) {
        val editor = ComputerEditor.Sharing(device.id, currentUserId = me.userId)
        private val confirmed
            get() = checkNotNull(h.ui.deviceById(device.id)?.sharing)

        val visible
            get() = visibleSharingMemberIds(h.ui.orgMembers, editor.currentUserId)

        val form
            get() =
                editor.form(
                    confirmed,
                    visible,
                    enabled = device.id !in h.ui.pendingSharingDeviceIds,
                )

        fun select(mode: SharingAudienceMode) = editor.selectMode(mode, confirmed, visible)

        fun toggle(userId: String, checked: Boolean) =
            editor.toggleMember(userId, checked, confirmed, visible)

        fun save(rendered: SharingForm = form) = h.model.saveSharing(editor, rendered)

        fun assertMode(mode: SharingAudienceMode, canSave: Boolean) {
            val current = form
            assertEquals(mode, current.mode)
            assertEquals(canSave, current.canSave)
        }
    }

    protected fun TestScope.openSharing(
        h: Harness,
        device: RemoteDeviceItem,
        members: suspend () -> List<WorkspaceMemberSummary> = { listOf(me, alice, bob) },
    ): SharingSession {
        h.service.orgMembersHandler = members
        openWith(h, device)
        h.model.select(device.id)
        val session = SharingSession(h, device)
        runStep { h.model.openEditor(session.editor) }
        return session
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class ComputerSharingMemberReadTest : ComputerSharingFixture() {
    @Test
    fun exhaustedMemberReadRecoversInPlaceOnResyncOrForegroundReturn() = runHarness { h ->
        val session = openSharing(h, ownedDevice()) { throw httpError(500) }
        session.select(SharingAudienceMode.Members)
        advanceTimeBy(6_000)
        runCurrent()
        assertEquals(3, h.service.orgMemberCalls)
        assertTrue(h.ui.orgMembersFailed)
        assertNull(h.ui.orgMembers)

        h.service.orgMembersHandler = { listOf(me, alice, bob) }
        resync(h)
        assertEquals(4, h.service.orgMemberCalls)
        assertEquals(setOf(alice.userId, bob.userId), session.visible)
        assertFalse(h.ui.orgMembersFailed)
        session.toggle(alice.userId, true)

        h.service.orgMembersHandler = { throw httpError(500) }
        resync(h)
        advanceTimeBy(6_000)
        runCurrent()
        assertTrue(h.ui.orgMembersFailed)
        assertEquals(setOf(alice.userId, bob.userId), session.visible)
        assertEquals(setOf(alice.userId), session.form.selectedIds)
        session.assertMode(SharingAudienceMode.Members, canSave = true)

        h.service.orgMembersHandler = { listOf(me, alice, carol) }
        h.model.foregroundChanged(false)
        runStep { h.model.foregroundChanged(true) }
        assertEquals(8, h.service.orgMemberCalls)
        assertEquals(setOf(alice.userId, carol.userId), session.visible)
        assertEquals(setOf(alice.userId), session.form.selectedIds)
        assertFalse(h.ui.orgMembersFailed)
        assertEquals(session.editor, h.model.editor)
    }

    @Test
    fun resyncDuringRefreshKeepsSelectionUntilTheNewMemberListArrives() = runHarness { h ->
        val device = ownedDevice(sharing = Members(listOf(alice.userId)))
        val session = openSharing(h, device)
        session.toggle(bob.userId, true)

        val older = CompletableDeferred<List<WorkspaceMemberSummary>>()
        h.service.orgMembersHandler = { older.await() }
        resync(h)
        val latest = CompletableDeferred<List<WorkspaceMemberSummary>>()
        h.service.orgMembersHandler = { latest.await() }
        repeat(2) { resync(h) }
        assertEquals(2, h.service.orgMemberCalls)

        // Reconciling this superseded list would discard Bob from the draft.
        runStep { older.complete(listOf(me, alice)) }
        assertEquals(setOf(alice.userId, bob.userId), session.form.selectedIds)
        assertTrue(h.ui.orgMembersLoading)

        runStep { latest.complete(listOf(me, alice, bob, carol)) }
        assertEquals(setOf(alice.userId, bob.userId, carol.userId), session.visible)
        assertEquals(setOf(alice.userId, bob.userId), session.form.selectedIds)
        assertTrue(session.form.canSave)
        assertFalse(h.ui.orgMembersLoading)
        assertEquals(3, h.service.orgMemberCalls)
    }

    @Test
    fun resyncAndQuickResumeShareTheMemberRetryDeadlineAndBudget() = runHarness { h ->
        openSharing(h, ownedDevice()) { throw httpError(429, retryAfter = 9) }
        advanceTimeBy(1_000)
        h.model.foregroundChanged(false)
        resync(h)
        runStep { h.model.foregroundChanged(true) }
        resync(h)
        advanceTimeBy(8_000)
        assertEquals(1, h.service.orgMemberCalls)
        runCurrent()
        assertEquals(2, h.service.orgMemberCalls)
        resync(h)
        val lastAttempt = CompletableDeferred<List<WorkspaceMemberSummary>>()
        h.service.orgMembersHandler = { lastAttempt.await() }
        advanceTimeBy(9_000)
        assertEquals(2, h.service.orgMemberCalls)
        runCurrent()
        h.service.orgMembersHandler = { listOf(alice) }
        resync(h)
        runStep { lastAttempt.completeExceptionally(httpError(429, retryAfter = 9)) }
        assertEquals(3, h.service.orgMemberCalls)
        assertTrue(h.ui.orgMembersFailed)
        assertFalse(h.ui.orgMembersLoading)
        resync(h)
        assertEquals(listOf(alice), h.ui.orgMembers)
    }

    @Test
    fun leavingWorkspaceRetiresCachedMembersAndPendingRefresh() = runHarness { h ->
        val store = ViewModelStore()
        val factory = viewModelFactory { initializer { h.model } }
        val model = ViewModelProvider.create(store, factory)[RemoteDeviceDirectoryModel::class]
        openSharing(h, ownedDevice())
        h.service.orgMembersHandler = { throw httpError(429, retryAfter = 9) }
        resync(h)
        assertTrue(h.ui.orgMembersLoading)
        assertEquals(listOf(me, alice, bob), h.ui.orgMembers)

        runStep { store.clear() }
        advanceTimeBy(18_000)
        assertNull(model.editor)
        assertNull(h.ui.orgMembers)
        assertFalse(h.ui.orgMembersLoading)
        assertEquals(2, h.service.orgMemberCalls)
    }

    @Test
    fun dismissalStopsMemberRetriesEvenAfterResyncAndResume() = runHarness { h ->
        val session = openSharing(h, ownedDevice()) { throw httpError(429, retryAfter = 9) }
        advanceTimeBy(1_000)
        h.model.closeEditor(session.editor)
        h.model.foregroundChanged(false)
        advanceTimeBy(18_000)
        runStep { h.model.foregroundChanged(true) }
        resync(h)
        assertEquals(1, h.service.orgMemberCalls)
        assertFalse(h.ui.orgMembersLoading)
        assertFalse(h.ui.orgMembersFailed)
    }

    @Test
    fun pausedSharingWaitsForForegroundAndLosingTheDeviceStopsFurtherAttempts() = runHarness { h ->
        val device = ownedDevice()
        val session = openSharing(h, device) { throw httpError(429, retryAfter = 9) }
        h.model.foregroundChanged(false)
        advanceTimeBy(18_000)
        resync(h)
        assertEquals(1, h.service.orgMemberCalls)
        h.service.orgMembersHandler = { listOf(alice) }
        runStep { h.model.foregroundChanged(true) }
        assertEquals(setOf(alice.userId), session.visible)

        h.service.orgMembersHandler = { throw httpError(429, retryAfter = 9) }
        resync(h)
        h.service.listDevicesHandler = { listOf(sharedDevice(id = device.id)) }
        invalidateDevices(h)
        assertNull(h.model.editor)
        assertNull(h.ui.orgMembers)
        assertFalse(h.ui.orgMembersLoading)
        advanceTimeBy(18_000)
        resync(h)
        assertEquals(3, h.service.orgMemberCalls)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class ComputerSharingEditorTest : ComputerSharingFixture() {
    private suspend fun TestScope.remoteUpdate(
        h: Harness,
        device: RemoteDeviceItem,
        audience: RemoteDeviceSharingAudience,
    ) {
        h.service.listDevicesHandler = { listOf(device.copy(sharing = audience)) }
        invalidateDevices(h)
    }

    @Test
    fun previousSaveCannotSubmitAfterRevertingOrChoosingAnotherValidAudience() = runHarness { h ->
        val session = openSharing(h, ownedDevice())
        session.select(SharingAudienceMode.Organization)
        val workspace = session.form
        assertTrue(workspace.canSave)

        session.select(SharingAudienceMode.Private)
        assertFalse(session.form.canSave)
        runStep { session.save(workspace) }

        session.toggle(alice.userId, true)
        assertTrue(session.form.canSave)
        runStep { session.save(workspace) }
        assertEquals(0, h.service.reverifyCalls)
        assertTrue(h.service.sharingCalls.isEmpty())
        assertEquals(Members(listOf(alice.userId)), session.form.audience)
        assertNull(session.editor.result)
    }

    @Test
    fun closingTheEditorBeforeTheSaveCoroutineStartsSkipsThePrompt() = runHarness { h ->
        val session = openSharing(h, ownedDevice())
        session.select(SharingAudienceMode.Organization)
        runStep {
            session.save()
            h.model.closeEditor(session.editor)
        }
        assertEquals(0, h.service.reverifyCalls)
        assertTrue(h.service.sharingCalls.isEmpty())
        assertTrue(h.ui.pendingSharingDeviceIds.isEmpty())
    }

    @Test
    fun reopeningTheSameComputerWithTheSameChoiceRetiresTheOldSave() = runHarness { h ->
        val device = ownedDevice()
        val first = openSharing(h, device)
        first.select(SharingAudienceMode.Organization)
        val rendered = first.form
        val second = SharingSession(h, device)
        runStep { h.model.openEditor(second.editor) }
        second.select(SharingAudienceMode.Organization)
        assertEquals(rendered, second.form)

        runStep { first.save(rendered) }
        assertEquals(0, h.service.reverifyCalls)
        assertTrue(h.service.sharingCalls.isEmpty())
        assertTrue(second.form.canSave)
    }

    @Test
    fun confirmedAudienceChangingDuringReverificationRequiresAnotherSave() = runHarness { h ->
        val device = ownedDevice()
        val session = openSharing(h, device)
        session.select(SharingAudienceMode.Organization)
        val prompt = CompletableDeferred<Unit>()
        h.service.reverifyHandler = { prompt.await() }
        runStep { session.save() }
        assertEquals(1, h.service.reverifyCalls)

        remoteUpdate(h, device, Members(listOf(alice.userId)))
        runStep { prompt.complete(Unit) }
        assertTrue(h.service.sharingCalls.isEmpty())
        assertEquals(Cancelled, session.editor.result)
        session.assertMode(SharingAudienceMode.Organization, canSave = true)

        h.service.listDevicesHandler = { listOf(device.copy(sharing = Organization)) }
        runStep { session.save() }
        assertEquals(listOf(device.id to Organization), h.service.sharingCalls)
        assertEquals(Succeeded, session.editor.result)
    }

    @Test
    fun matchingAudienceDuringReverificationRetiresTheEditBeforeItCanReopenSharing() =
        runHarness { h ->
            val device = ownedDevice()
            val session = openSharing(h, device)
            session.select(SharingAudienceMode.Organization)
            val prompt = CompletableDeferred<Unit>()
            h.service.reverifyHandler = { prompt.await() }
            runStep { session.save() }
            assertEquals(1, h.service.reverifyCalls)

            remoteUpdate(h, device, Organization)
            remoteUpdate(h, device, Private)
            runStep { prompt.complete(Unit) }

            assertTrue(h.service.sharingCalls.isEmpty())
            assertEquals(Cancelled, session.editor.result)
            session.assertMode(SharingAudienceMode.Private, canSave = false)
            assertTrue(h.ui.pendingSharingDeviceIds.isEmpty())
        }

    @Test
    fun matchingAudienceDuringBackoffStopsTheRetryEvenIfTheOriginalAudienceReturns() =
        runHarness { h ->
            val device = ownedDevice()
            val session = openSharing(h, device)
            session.select(SharingAudienceMode.Organization)
            h.service.setSharingHandler = { _, _ -> throw httpError(429, retryAfter = 9) }
            runStep { session.save() }
            assertEquals(listOf(device.id to Organization), h.service.sharingCalls)

            remoteUpdate(h, device, Organization)
            remoteUpdate(h, device, Private)
            h.service.setSharingHandler = { _, _ -> }
            advanceTimeBy(9_000)
            runCurrent()

            assertEquals(listOf(device.id to Organization), h.service.sharingCalls)
            assertEquals(Cancelled, session.editor.result)
            session.assertMode(SharingAudienceMode.Private, canSave = false)
            assertTrue(h.ui.pendingSharingDeviceIds.isEmpty())
        }

    @Test
    fun losingSharingAccessDuringReverificationCancelsTheWrite() = runHarness { h ->
        val device = ownedDevice()
        val session = openSharing(h, device)
        session.select(SharingAudienceMode.Organization)
        val prompt = CompletableDeferred<Unit>()
        h.service.reverifyHandler = { prompt.await() }
        runStep { session.save() }
        assertEquals(1, h.service.reverifyCalls)

        h.service.listDevicesHandler = { listOf(device.copy(sharedWithMe = true)) }
        invalidateDevices(h)
        runStep { prompt.complete(Unit) }
        assertNull(h.model.editor)
        assertTrue(h.service.sharingCalls.isEmpty())
        assertTrue(h.ui.pendingSharingDeviceIds.isEmpty())
    }

    @Test
    fun losingOneSelectedMemberDuringReverificationDoesNotSubmitEitherSet() = runHarness { h ->
        val session = openSharing(h, ownedDevice())
        session.toggle(alice.userId, true)
        session.toggle(bob.userId, true)
        val prompt = CompletableDeferred<Unit>()
        h.service.reverifyHandler = { prompt.await() }
        runStep { session.save() }
        assertEquals(1, h.service.reverifyCalls)

        h.service.orgMembersHandler = { listOf(me, bob) }
        resync(h)
        runStep { prompt.complete(Unit) }
        assertTrue(h.service.sharingCalls.isEmpty())
        assertEquals(setOf(bob.userId), session.form.selectedIds)
        assertTrue(session.form.canSave)
    }

    @Test
    fun unrelatedChangesAndReorderingDuringReverificationKeepTheSameSave() = runHarness { h ->
        val device = ownedDevice(sharing = Members(listOf(bob.userId, alice.userId)))
        val session = openSharing(h, device) { listOf(me, alice, bob, carol) }
        session.toggle(carol.userId, true)
        val prompt = CompletableDeferred<Unit>()
        h.service.reverifyHandler = { prompt.await() }
        runStep { session.save() }

        remoteUpdate(
            h,
            device.copy(displayName = "New name"),
            Members(listOf(alice.userId, bob.userId)),
        )
        val expected = Members(listOf(alice.userId, bob.userId, carol.userId))
        h.service.listDevicesHandler = { listOf(device.copy(sharing = expected)) }
        runStep { prompt.complete(Unit) }
        assertEquals(1, h.service.reverifyCalls)
        assertEquals(listOf(device.id to expected), h.service.sharingCalls)
        assertEquals(Succeeded, session.editor.result)
    }

    @Test
    fun leavingTheComputerDuringRetryDelayStopsTheUnexecutedWrite() = runHarness { h ->
        val session = openSharing(h, ownedDevice())
        session.select(SharingAudienceMode.Organization)
        h.service.setSharingHandler = { _, _ ->
            throw httpError(429, message = "Rate limited", retryAfter = 1L)
        }
        runStep { session.save() }
        assertEquals(1, h.service.sharingCalls.size)
        h.model.select(null)
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(1, h.service.sharingCalls.size)
        assertEquals(Cancelled, session.editor.result)
        assertTrue(h.ui.pendingSharingDeviceIds.isEmpty())
    }

    @Test
    fun dispatchedFailureBelongsToTheOriginalEditorAfterReplacement() = runHarness { h ->
        val device = ownedDevice()
        val session = openSharing(h, device)
        session.select(SharingAudienceMode.Organization)
        val write = CompletableDeferred<Unit>()
        h.service.setSharingHandler = { _, _ -> write.await() }
        runStep { session.save() }
        assertEquals(1, h.service.sharingCalls.size)
        val replacement = SharingSession(h, device)
        runStep { h.model.openEditor(replacement.editor) }
        runStep { write.completeExceptionally(httpError(500, message = "Failed")) }
        assertEquals(Failed(SharingSaveFailed), session.editor.result)
        assertNull(replacement.editor.result)
    }

    @Test
    fun returningToSavedAudienceFollowsSubsequentRemoteDirectoryUpdate() = runHarness { h ->
        val device = ownedDevice(sharing = Private)
        val session = openSharing(h, device)

        session.select(SharingAudienceMode.Organization)
        session.assertMode(SharingAudienceMode.Organization, canSave = true)

        session.select(SharingAudienceMode.Private)
        assertNull(session.editor.draft)
        assertEquals(SharingAudienceMode.Private, session.form.mode)
        assertFalse(session.form.changed)
        assertFalse(session.form.canSave)

        remoteUpdate(h, device, Organization)

        val afterUpdate = session.form
        val fresh =
            ComputerEditor.Sharing(device.id, currentUserId = me.userId)
                .form(Organization, session.visible, enabled = true)
        assertEquals(fresh, afterUpdate)
        assertEquals(SharingAudienceMode.Organization, afterUpdate.mode)
        assertEquals(Organization, afterUpdate.audience)
        assertFalse(afterUpdate.changed)
        assertFalse(afterUpdate.canSave)
    }

    @Test
    fun remoteUpdateMatchingLocalEditBecomesCleanAndFollowsSubsequentChange() = runHarness { h ->
        val device = ownedDevice(sharing = Private)
        val session = openSharing(h, device)

        session.select(SharingAudienceMode.Organization)
        assertTrue(session.form.canSave)

        // First remote update matches the local edit, then a second update moves away.
        remoteUpdate(h, device, Organization)
        assertNull(session.editor.draft)
        session.assertMode(SharingAudienceMode.Organization, canSave = false)

        remoteUpdate(h, device, Members(listOf(alice.userId)))

        val form = session.form
        assertEquals(SharingAudienceMode.Members, form.mode)
        assertEquals(setOf(alice.userId), form.selectedIds)
        assertEquals(Members(listOf(alice.userId)), form.audience)
        assertFalse(form.changed)
        assertFalse(form.canSave)
    }

    @Test
    fun differentDraftSurvivesReadbackInFlightUpdatesSaveFailureAndDuplicateSaveGuard() =
        runHarness { h ->
            val device = ownedDevice(sharing = Private)
            val session = openSharing(h, device)

            session.select(SharingAudienceMode.Organization)
            // Unrelated remote update preserves the draft.
            remoteUpdate(h, device, Members(listOf(alice.userId)))
            session.assertMode(SharingAudienceMode.Organization, canSave = true)

            // Hold save in flight; intermediate matching update followed by divergence must not
            // discard the user's draft before the failure settles.
            val saveGate = CompletableDeferred<Unit>()
            h.service.setSharingHandler = { _, _ -> saveGate.await() }
            val rendered = session.form
            runStep { session.save(rendered) }
            assertFalse(session.form.canSave)

            // A second tap can use the same enabled callback before the next render.
            runStep { session.save(rendered) }
            assertNull(session.editor.result)
            assertEquals(1, h.service.reverifyCalls)
            assertEquals(1, h.service.sharingCalls.size)

            remoteUpdate(h, device, Organization)
            remoteUpdate(h, device, Private)

            runStep { saveGate.completeExceptionally(httpError(500, message = "Failed")) }
            assertEquals(Failed(SharingSaveFailed), session.editor.result)
            assertEquals(SharingSaveFailed, session.editor.saveError)
            val afterFailure = session.form
            assertEquals(SharingAudienceMode.Organization, afterFailure.mode)
            assertEquals(Organization, afterFailure.audience)
            assertTrue(afterFailure.changed)
            assertTrue(afterFailure.valid)
            assertTrue(afterFailure.canSave)
        }

    @Test
    fun failedSaveReconcilesWhenConfirmedAlreadyMatchesDraftOnSettlement() = runHarness { h ->
        val device = ownedDevice(sharing = Private)
        val session = openSharing(h, device) { listOf(me, alice) }

        session.select(SharingAudienceMode.Organization)
        val saveGate = CompletableDeferred<Unit>()
        h.service.setSharingHandler = { _, _ -> saveGate.await() }
        runStep { session.save() }

        remoteUpdate(h, device, Organization)
        runStep { saveGate.completeExceptionally(httpError(500, message = "Failed")) }

        assertNull(session.editor.draft)
        assertEquals(SharingSaveFailed, session.editor.saveError)
        session.assertMode(SharingAudienceMode.Organization, canSave = false)

        remoteUpdate(h, device, Private)
        session.assertMode(SharingAudienceMode.Private, canSave = false)
    }

    @Test
    fun memberSetComparisonIgnoresOrderingAndInactiveSelectionsForOtherModes() = runHarness { h ->
        val device = ownedDevice(sharing = Members(listOf(bob.userId, alice.userId)))
        val session = openSharing(h, device) { listOf(me, alice, bob, carol) }

        val initial = session.form
        assertEquals(setOf(alice.userId, bob.userId), initial.selectedIds)
        assertEquals(Members(listOf(alice.userId, bob.userId)), initial.audience)
        assertFalse(initial.changed)
        assertFalse(initial.canSave)

        // Check Carol then uncheck Carol -> returns clean and follows remote update.
        session.toggle(carol.userId, true)
        assertTrue(session.form.canSave)
        session.toggle(carol.userId, false)
        assertNull(session.editor.draft)
        remoteUpdate(h, device, Private)
        session.assertMode(SharingAudienceMode.Private, canSave = false)

        // From Private, select Members + Alice, then switch to Organization (inactive selection).
        session.select(SharingAudienceMode.Members)
        session.toggle(alice.userId, true)
        session.select(SharingAudienceMode.Organization)
        assertEquals(emptySet<String>(), session.form.selectedIds)
        assertEquals(Organization, session.form.audience)

        // Remote Organization ignores inactive Alice selection, becomes clean, then follows Bob.
        remoteUpdate(h, device, Organization)
        assertNull(session.editor.draft)
        remoteUpdate(h, device, Members(listOf(bob.userId)))
        assertEquals(setOf(bob.userId), session.form.selectedIds)
        assertFalse(session.form.canSave)

        // Reverse-ordered remote Members update reconciles a multi-member local draft to clean.
        session.toggle(alice.userId, true)
        assertTrue(session.form.canSave)
        remoteUpdate(h, device, Members(listOf(bob.userId, alice.userId)))
        assertNull(session.editor.draft)
        remoteUpdate(h, device, Private)
        session.assertMode(SharingAudienceMode.Private, canSave = false)
    }

    @Test
    fun unknownMembersPreserveSelectionAndLoadedListAccountsForRemovedMembers() = runHarness { h ->
        val device = ownedDevice(sharing = Members(listOf(alice.userId, "u-removed", me.userId)))
        val membersGate = CompletableDeferred<List<WorkspaceMemberSummary>>()
        val session = openSharing(h, device) { membersGate.await() }

        // While orgMembers is unknown (null), all member IDs are preserved across mode toggles.
        assertNull(h.ui.orgMembers)
        val unknownForm = session.form
        val allConfirmedIds = setOf(alice.userId, "u-removed", me.userId)
        assertEquals(allConfirmedIds, unknownForm.selectedIds)
        assertFalse(unknownForm.changed)
        assertTrue(unknownForm.valid)

        session.select(SharingAudienceMode.Organization)
        assertTrue(session.form.canSave)
        session.select(SharingAudienceMode.Members)
        assertNull(session.editor.draft)
        assertEquals(allConfirmedIds, session.form.selectedIds)

        // Load members without u-removed and excluding currentUserId: effective set is {alice}.
        runStep { membersGate.complete(listOf(me, alice, bob)) }
        val loadedForm = session.form
        assertEquals(setOf(alice.userId), loadedForm.selectedIds)
        assertEquals(Members(listOf(alice.userId)), loadedForm.audience)
        assertFalse(loadedForm.changed)
        assertFalse(loadedForm.canSave)

        // Unchecking Alice leaves 0 visible members (dirty, invalid) without resurrecting u-removed
        // even if orgMembers is later cleared by an access failure.
        session.toggle(alice.userId, false)
        val emptyDraft = session.form
        assertEquals(emptySet<String>(), emptyDraft.selectedIds)
        assertEquals(Members(emptyList()), emptyDraft.audience)
        assertTrue(emptyDraft.changed)
        assertFalse(emptyDraft.valid)
        assertFalse(emptyDraft.canSave)

        h.service.orgMembersHandler = { throw httpError(403, message = "Forbidden") }
        resync(h)
        assertNull(h.ui.orgMembers)
        val afterDenied = session.form
        assertEquals(emptySet<String>(), afterDenied.selectedIds)
        assertFalse(afterDenied.valid)
        assertFalse(afterDenied.canSave)

        // Restoring members and selecting Alice returns to clean; then reloading members without
        // Bob reconciles a draft that had unchecked Bob.
        h.service.orgMembersHandler = { listOf(me, alice, bob) }
        resync(h)
        session.toggle(alice.userId, true)
        assertNull(session.editor.draft)

        remoteUpdate(h, device, Members(listOf(alice.userId, bob.userId)))
        session.toggle(bob.userId, false)
        assertTrue(session.form.canSave)

        h.service.orgMembersHandler = { listOf(me, alice) }
        resync(h)
        assertNull(session.editor.draft)
        remoteUpdate(h, device, Organization)
        session.assertMode(SharingAudienceMode.Organization, canSave = false)

        // Switching modes when only a removed member was confirmed does not keep that removed ID
        // in the draft if orgMembers later clears on access denial.
        remoteUpdate(h, device, Members(listOf("u-removed")))
        session.select(SharingAudienceMode.Organization)
        remoteUpdate(h, device, Private)
        session.select(SharingAudienceMode.Members)
        h.service.orgMembersHandler = { throw httpError(403, message = "Forbidden") }
        resync(h)
        assertNull(h.ui.orgMembers)
        val afterModeSwitchAndDenied = session.form
        assertEquals(emptySet<String>(), afterModeSwitchAndDenied.selectedIds)
        assertFalse(afterModeSwitchAndDenied.valid)
        assertFalse(afterModeSwitchAndDenied.canSave)
    }

    @Test
    fun cleanEmptyAndOverLimitFormsCannotStartSaving() = runHarness { h ->
        val members = (1..(RemoteDeviceSharingMaxMembers + 1)).map { member("u-$it", "User $it") }
        val session = openSharing(h, ownedDevice()) { members }
        runStep { session.save() }
        session.select(SharingAudienceMode.Members)
        assertFalse(session.form.valid)
        assertFalse(session.form.canSave)
        runStep { session.save() }
        members.forEach { session.toggle(it.userId, true) }
        assertTrue(session.form.changed)
        assertFalse(session.form.valid)
        assertFalse(session.form.canSave)
        runStep { session.save() }
        assertEquals(0, h.service.reverifyCalls)
        assertTrue(h.service.sharingCalls.isEmpty())
    }

    @Test
    fun sharingExpansionRequiresReverificationWhileNarrowingDoesNot() = runHarness { h ->
        val device = ownedDevice()
        val session = openSharing(h, device)
        fun save(expected: RemoteDeviceSharingAudience, reverifications: Int) {
            val next = session.form
            assertEquals(expected, next.audience)
            assertTrue(next.canSave)
            h.service.listDevicesHandler = { listOf(device.copy(sharing = expected)) }
            runStep { session.save(next) }
            assertEquals(Succeeded, session.editor.result)
            assertEquals(device.id to expected, h.service.sharingCalls.last())
            assertEquals(reverifications, h.service.reverifyCalls)
        }

        session.toggle(bob.userId, true)
        save(Members(listOf(bob.userId)), 1)
        session.toggle(alice.userId, true)
        save(Members(listOf(alice.userId, bob.userId)), 2)
        session.toggle(bob.userId, false)
        save(Members(listOf(alice.userId)), 2)
        session.select(SharingAudienceMode.Organization)
        save(Organization, 3)
        session.select(SharingAudienceMode.Private)
        save(Private, 3)
        assertEquals(5, h.service.sharingCalls.size)
    }
}
