package ai.okou.android.remotedevices

import ai.okou.android.api.httpError
import ai.okou.android.remotedevices.RemoteDeviceFeedbackKind.SharingSaveFailed
import ai.okou.android.remotedevices.RemoteDeviceMutationResult.Cancelled
import ai.okou.android.remotedevices.RemoteDeviceMutationResult.Failed
import ai.okou.android.remotedevices.RemoteDeviceMutationResult.Succeeded
import ai.okou.android.remotedevices.RemoteDeviceSharingAudience.Members
import ai.okou.android.remotedevices.RemoteDeviceSharingAudience.Organization
import ai.okou.android.remotedevices.RemoteDeviceSharingAudience.Private
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class ComputerSharingEditorTest : RemoteDeviceDirectoryFixture() {
    private val me = member("u-me", "You")
    private val alice = member("u-2", "Alice")
    private val bob = member("u-3", "Bob")
    private val carol = member("u-4", "Carol")

    private fun member(id: String, name: String) =
        WorkspaceMemberSummary(
            userId = id,
            email = "$id@okou.ai",
            firstName = name,
            lastName = null,
            imageUrl = "",
            isAdmin = false,
        )

    private inner class SharingSession(val h: Harness, val device: RemoteDeviceItem) {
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

        fun assertMode(mode: SharingAudienceMode, canSave: Boolean) {
            val current = form
            assertEquals(mode, current.mode)
            assertEquals(canSave, current.canSave)
        }
    }

    private fun TestScope.openSharing(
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

    private suspend fun TestScope.remoteUpdate(
        h: Harness,
        device: RemoteDeviceItem,
        audience: RemoteDeviceSharingAudience,
    ) {
        h.service.listDevicesHandler = { listOf(device.copy(sharing = audience)) }
        invalidateDevices(h)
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
            runStep {
                h.model.saveSharing(device.id, session.form.audience) {
                    session.editor.result = it
                }
            }
            assertFalse(session.form.canSave)

            // Duplicate save while in flight is cancelled without a second request or reverify.
            assertEquals(Cancelled, saveSharingAndRun(h, device.id, Organization))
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
        runStep { h.model.saveSharing(device.id, Organization) { session.editor.result = it } }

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
        runStep { h.model.loadOrgMembers(force = true) }
        assertNull(h.ui.orgMembers)
        val afterDenied = session.form
        assertEquals(emptySet<String>(), afterDenied.selectedIds)
        assertFalse(afterDenied.valid)
        assertFalse(afterDenied.canSave)

        // Restoring members and selecting Alice returns to clean; then reloading members without
        // Bob reconciles a draft that had unchecked Bob.
        h.service.orgMembersHandler = { listOf(me, alice, bob) }
        runStep { h.model.loadOrgMembers(force = true) }
        session.toggle(alice.userId, true)
        assertNull(session.editor.draft)

        remoteUpdate(h, device, Members(listOf(alice.userId, bob.userId)))
        session.toggle(bob.userId, false)
        assertTrue(session.form.canSave)

        h.service.orgMembersHandler = { listOf(me, alice) }
        runStep { h.model.loadOrgMembers(force = true) }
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
        runStep { h.model.loadOrgMembers(force = true) }
        assertNull(h.ui.orgMembers)
        val afterModeSwitchAndDenied = session.form
        assertEquals(emptySet<String>(), afterModeSwitchAndDenied.selectedIds)
        assertFalse(afterModeSwitchAndDenied.valid)
        assertFalse(afterModeSwitchAndDenied.canSave)
    }

    @Test
    fun sharingFormBoundsAndSubmittedAudiencePreserveReverificationRules() = runHarness { h ->
        val device = ownedDevice(sharing = Private)
        val session = openSharing(h, device)

        val overLimit = (1..(RemoteDeviceSharingMaxMembers + 1)).map { "u-$it" }.toSet()
        val draft = SharingDraft(SharingAudienceMode.Members, overLimit)
        val invalidOverLimit =
            sharingForm(draft, confirmed = Private, visibleMemberIds = null, enabled = true)
        assertTrue(invalidOverLimit.changed)
        assertFalse(invalidOverLimit.valid)
        assertFalse(invalidOverLimit.canSave)

        // Private -> Members(Alice, Bob) expands audience (reverify = 1).
        session.select(SharingAudienceMode.Members)
        assertFalse(session.form.valid)
        assertFalse(session.form.canSave)
        session.toggle(bob.userId, true)
        session.toggle(alice.userId, true)
        fun saveMembers(vararg selected: String) {
            val next = session.form
            assertEquals(Members(selected.toList()), next.audience)
            assertTrue(next.canSave)
            h.service.listDevicesHandler = { listOf(device.copy(sharing = next.audience)) }
            assertEquals(Succeeded, saveSharingAndRun(h, device.id, next.audience))
            assertEquals(1, h.service.reverifyCalls)
        }
        saveMembers(alice.userId, bob.userId)
        // Narrowing the audience skips reverification.
        session.toggle(bob.userId, false)
        saveMembers(alice.userId)
    }
}
