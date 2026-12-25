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
import kotlinx.coroutines.test.runCurrent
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

    private fun currentSharing(h: Harness, deviceId: String): RemoteDeviceSharingAudience =
        checkNotNull(h.ui.deviceById(deviceId)?.sharing)

    private fun currentVisibleIds(h: Harness, editor: ComputerEditor.Sharing): Set<String>? =
        visibleSharingMemberIds(h.ui.orgMembers, editor.currentUserId)

    private fun currentForm(
        h: Harness,
        editor: ComputerEditor.Sharing,
        enabled: Boolean = true,
    ): SharingForm =
        editor.form(
            confirmed = currentSharing(h, editor.deviceId),
            visibleMemberIds = currentVisibleIds(h, editor),
            enabled = enabled && editor.deviceId !in h.ui.pendingSharingDeviceIds,
        )

    private fun selectMode(
        h: Harness,
        editor: ComputerEditor.Sharing,
        mode: SharingAudienceMode,
    ) {
        editor.selectMode(mode, currentSharing(h, editor.deviceId), currentVisibleIds(h, editor))
    }

    private fun toggleMember(
        h: Harness,
        editor: ComputerEditor.Sharing,
        userId: String,
        checked: Boolean,
    ) {
        editor.toggleMember(
            userId,
            checked,
            currentSharing(h, editor.deviceId),
            currentVisibleIds(h, editor),
        )
    }

    @Test
    fun returningToSavedAudienceFollowsSubsequentRemoteDirectoryUpdate() = runHarness { h ->
        val device = ownedDevice(sharing = Private)
        h.service.orgMembersHandler = { listOf(me, alice, bob) }
        openWith(h, device)
        h.model.select(device.id)
        val editor = ComputerEditor.Sharing(device.id, currentUserId = me.userId)
        runStep { h.model.openEditor(editor) }

        selectMode(h, editor, SharingAudienceMode.Organization)
        assertEquals(SharingAudienceMode.Organization, currentForm(h, editor).mode)
        assertTrue(currentForm(h, editor).canSave)

        selectMode(h, editor, SharingAudienceMode.Private)
        assertNull(editor.draft)
        assertEquals(SharingAudienceMode.Private, currentForm(h, editor).mode)
        assertFalse(currentForm(h, editor).changed)
        assertFalse(currentForm(h, editor).canSave)

        h.service.listDevicesHandler = { listOf(device.copy(sharing = Organization)) }
        invalidateDevices(h)

        val afterUpdate = currentForm(h, editor)
        val fresh =
            ComputerEditor.Sharing(device.id, currentUserId = me.userId)
                .form(Organization, currentVisibleIds(h, editor), enabled = true)
        assertEquals(fresh, afterUpdate)
        assertEquals(SharingAudienceMode.Organization, afterUpdate.mode)
        assertEquals(Organization, afterUpdate.audience)
        assertFalse(afterUpdate.changed)
        assertFalse(afterUpdate.canSave)
    }

    @Test
    fun remoteUpdateMatchingLocalEditBecomesCleanAndFollowsSubsequentChange() = runHarness { h ->
        val device = ownedDevice(sharing = Private)
        h.service.orgMembersHandler = { listOf(me, alice, bob) }
        openWith(h, device)
        h.model.select(device.id)
        val editor = ComputerEditor.Sharing(device.id, currentUserId = me.userId)
        runStep { h.model.openEditor(editor) }

        selectMode(h, editor, SharingAudienceMode.Organization)
        assertTrue(currentForm(h, editor).canSave)

        // First remote update matches the local edit, then a second update moves away.
        h.service.listDevicesHandler = { listOf(device.copy(sharing = Organization)) }
        invalidateDevices(h)
        assertNull(editor.draft)
        assertEquals(SharingAudienceMode.Organization, currentForm(h, editor).mode)
        assertFalse(currentForm(h, editor).canSave)

        h.service.listDevicesHandler = {
            listOf(device.copy(sharing = Members(listOf(alice.userId))))
        }
        invalidateDevices(h)

        val form = currentForm(h, editor)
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
            h.service.orgMembersHandler = { listOf(me, alice, bob) }
            openWith(h, device)
            h.model.select(device.id)
            val editor = ComputerEditor.Sharing(device.id, currentUserId = me.userId)
            runStep { h.model.openEditor(editor) }

            selectMode(h, editor, SharingAudienceMode.Organization)
            // Unrelated remote update preserves the draft.
            h.service.listDevicesHandler = {
                listOf(device.copy(sharing = Members(listOf(alice.userId))))
            }
            invalidateDevices(h)
            assertEquals(SharingAudienceMode.Organization, currentForm(h, editor).mode)
            assertTrue(currentForm(h, editor).canSave)

            // Hold save in flight; intermediate matching update followed by divergence must not
            // discard the user's draft before the failure settles.
            val saveGate = CompletableDeferred<Unit>()
            h.service.setSharingHandler = { _, _ -> saveGate.await() }
            runStep {
                h.model.saveSharing(device.id, currentForm(h, editor).audience) {
                    editor.result = it
                }
            }
            assertFalse(currentForm(h, editor).canSave)

            // Duplicate save while in flight is cancelled without a second request or reverify.
            assertEquals(Cancelled, saveSharingAndRun(h, device.id, Organization))
            assertEquals(1, h.service.reverifyCalls)
            assertEquals(1, h.service.sharingCalls.size)

            h.service.listDevicesHandler = { listOf(device.copy(sharing = Organization)) }
            invalidateDevices(h)
            h.service.listDevicesHandler = { listOf(device.copy(sharing = Private)) }
            invalidateDevices(h)

            runStep { saveGate.completeExceptionally(httpError(500, message = "Failed")) }
            assertEquals(Failed(SharingSaveFailed), editor.result)
            assertEquals(SharingSaveFailed, editor.saveError)
            val afterFailure = currentForm(h, editor)
            assertEquals(SharingAudienceMode.Organization, afterFailure.mode)
            assertEquals(Organization, afterFailure.audience)
            assertTrue(afterFailure.changed)
            assertTrue(afterFailure.valid)
            assertTrue(afterFailure.canSave)
        }

    @Test
    fun failedSaveReconcilesWhenConfirmedAlreadyMatchesDraftOnSettlement() = runHarness { h ->
        val device = ownedDevice(sharing = Private)
        h.service.orgMembersHandler = { listOf(me, alice) }
        openWith(h, device)
        h.model.select(device.id)
        val editor = ComputerEditor.Sharing(device.id, currentUserId = me.userId)
        runStep { h.model.openEditor(editor) }

        selectMode(h, editor, SharingAudienceMode.Organization)
        val saveGate = CompletableDeferred<Unit>()
        h.service.setSharingHandler = { _, _ -> saveGate.await() }
        runStep { h.model.saveSharing(device.id, Organization) { editor.result = it } }

        h.service.listDevicesHandler = { listOf(device.copy(sharing = Organization)) }
        invalidateDevices(h)
        runStep { saveGate.completeExceptionally(httpError(500, message = "Failed")) }

        assertNull(editor.draft)
        assertEquals(SharingSaveFailed, editor.saveError)
        assertEquals(SharingAudienceMode.Organization, currentForm(h, editor).mode)
        assertFalse(currentForm(h, editor).canSave)

        h.service.listDevicesHandler = { listOf(device.copy(sharing = Private)) }
        invalidateDevices(h)
        assertEquals(SharingAudienceMode.Private, currentForm(h, editor).mode)
        assertFalse(currentForm(h, editor).canSave)
    }

    @Test
    fun memberSetComparisonIgnoresOrderingAndInactiveSelectionsForOtherModes() = runHarness { h ->
        val device = ownedDevice(sharing = Members(listOf(bob.userId, alice.userId)))
        h.service.orgMembersHandler = { listOf(me, alice, bob, carol) }
        openWith(h, device)
        h.model.select(device.id)
        val editor = ComputerEditor.Sharing(device.id, currentUserId = me.userId)
        runStep { h.model.openEditor(editor) }

        val initial = currentForm(h, editor)
        assertEquals(setOf(alice.userId, bob.userId), initial.selectedIds)
        assertEquals(Members(listOf(alice.userId, bob.userId)), initial.audience)
        assertFalse(initial.changed)
        assertFalse(initial.canSave)

        // Check Carol then uncheck Carol -> returns clean and follows remote update.
        toggleMember(h, editor, carol.userId, true)
        assertTrue(currentForm(h, editor).canSave)
        toggleMember(h, editor, carol.userId, false)
        assertNull(editor.draft)
        h.service.listDevicesHandler = { listOf(device.copy(sharing = Private)) }
        invalidateDevices(h)
        assertEquals(SharingAudienceMode.Private, currentForm(h, editor).mode)
        assertFalse(currentForm(h, editor).canSave)

        // From Private, select Members + Alice, then switch to Organization (inactive selection).
        selectMode(h, editor, SharingAudienceMode.Members)
        toggleMember(h, editor, alice.userId, true)
        selectMode(h, editor, SharingAudienceMode.Organization)
        assertEquals(emptySet<String>(), currentForm(h, editor).selectedIds)
        assertEquals(Organization, currentForm(h, editor).audience)

        // Remote Organization ignores inactive Alice selection, becomes clean, then follows Bob.
        h.service.listDevicesHandler = { listOf(device.copy(sharing = Organization)) }
        invalidateDevices(h)
        assertNull(editor.draft)
        h.service.listDevicesHandler = {
            listOf(device.copy(sharing = Members(listOf(bob.userId))))
        }
        invalidateDevices(h)
        assertEquals(setOf(bob.userId), currentForm(h, editor).selectedIds)
        assertFalse(currentForm(h, editor).canSave)

        // Reverse-ordered remote Members update reconciles a multi-member local draft to clean.
        toggleMember(h, editor, alice.userId, true)
        assertTrue(currentForm(h, editor).canSave)
        h.service.listDevicesHandler = {
            listOf(device.copy(sharing = Members(listOf(bob.userId, alice.userId))))
        }
        invalidateDevices(h)
        assertNull(editor.draft)
        h.service.listDevicesHandler = { listOf(device.copy(sharing = Private)) }
        invalidateDevices(h)
        assertEquals(SharingAudienceMode.Private, currentForm(h, editor).mode)
        assertFalse(currentForm(h, editor).canSave)
    }

    @Test
    fun unknownMembersPreserveSelectionAndLoadedListAccountsForRemovedMembers() = runHarness { h ->
        val device = ownedDevice(sharing = Members(listOf(alice.userId, "u-removed", me.userId)))
        val membersGate = CompletableDeferred<List<WorkspaceMemberSummary>>()
        h.service.orgMembersHandler = { membersGate.await() }
        openWith(h, device)
        h.model.select(device.id)
        val editor = ComputerEditor.Sharing(device.id, currentUserId = me.userId)
        h.model.openEditor(editor)
        runCurrent()

        // While orgMembers is unknown (null), all member IDs are preserved across mode toggles.
        assertNull(h.ui.orgMembers)
        val unknownForm = currentForm(h, editor)
        val allConfirmedIds = setOf(alice.userId, "u-removed", me.userId)
        assertEquals(allConfirmedIds, unknownForm.selectedIds)
        assertFalse(unknownForm.changed)
        assertTrue(unknownForm.valid)

        selectMode(h, editor, SharingAudienceMode.Organization)
        assertTrue(currentForm(h, editor).canSave)
        selectMode(h, editor, SharingAudienceMode.Members)
        assertNull(editor.draft)
        assertEquals(allConfirmedIds, currentForm(h, editor).selectedIds)

        // Load members without u-removed and excluding currentUserId: effective set is {alice}.
        runStep { membersGate.complete(listOf(me, alice, bob)) }
        val loadedForm = currentForm(h, editor)
        assertEquals(setOf(alice.userId), loadedForm.selectedIds)
        assertEquals(Members(listOf(alice.userId)), loadedForm.audience)
        assertFalse(loadedForm.changed)
        assertFalse(loadedForm.canSave)

        // Unchecking Alice leaves 0 visible members (dirty, invalid) without resurrecting u-removed
        // even if orgMembers is later cleared by an access failure.
        toggleMember(h, editor, alice.userId, false)
        val emptyDraft = currentForm(h, editor)
        assertEquals(emptySet<String>(), emptyDraft.selectedIds)
        assertEquals(Members(emptyList()), emptyDraft.audience)
        assertTrue(emptyDraft.changed)
        assertFalse(emptyDraft.valid)
        assertFalse(emptyDraft.canSave)

        h.service.orgMembersHandler = { throw httpError(403, message = "Forbidden") }
        runStep { h.model.loadOrgMembers(force = true) }
        assertNull(h.ui.orgMembers)
        val afterDenied = currentForm(h, editor)
        assertEquals(emptySet<String>(), afterDenied.selectedIds)
        assertFalse(afterDenied.valid)
        assertFalse(afterDenied.canSave)

        // Restoring members and selecting Alice returns to clean; then reloading members without
        // Bob reconciles a draft that had unchecked Bob.
        h.service.orgMembersHandler = { listOf(me, alice, bob) }
        runStep { h.model.loadOrgMembers(force = true) }
        toggleMember(h, editor, alice.userId, true)
        assertNull(editor.draft)

        h.service.listDevicesHandler = {
            listOf(device.copy(sharing = Members(listOf(alice.userId, bob.userId))))
        }
        invalidateDevices(h)
        toggleMember(h, editor, bob.userId, false)
        assertTrue(currentForm(h, editor).canSave)

        h.service.orgMembersHandler = { listOf(me, alice) }
        runStep { h.model.loadOrgMembers(force = true) }
        assertNull(editor.draft)
        h.service.listDevicesHandler = { listOf(device.copy(sharing = Organization)) }
        invalidateDevices(h)
        assertEquals(SharingAudienceMode.Organization, currentForm(h, editor).mode)
        assertFalse(currentForm(h, editor).canSave)

        // Switching modes when only a removed member was confirmed does not keep that removed ID
        // in the draft if orgMembers later clears on access denial.
        h.service.listDevicesHandler = {
            listOf(device.copy(sharing = Members(listOf("u-removed"))))
        }
        invalidateDevices(h)
        selectMode(h, editor, SharingAudienceMode.Organization)
        h.service.listDevicesHandler = { listOf(device.copy(sharing = Private)) }
        invalidateDevices(h)
        selectMode(h, editor, SharingAudienceMode.Members)
        h.service.orgMembersHandler = { throw httpError(403, message = "Forbidden") }
        runStep { h.model.loadOrgMembers(force = true) }
        assertNull(h.ui.orgMembers)
        val afterModeSwitchAndDenied = currentForm(h, editor)
        assertEquals(emptySet<String>(), afterModeSwitchAndDenied.selectedIds)
        assertFalse(afterModeSwitchAndDenied.valid)
        assertFalse(afterModeSwitchAndDenied.canSave)
    }

    @Test
    fun sharingFormBoundsAndSubmittedAudiencePreserveReverificationRules() = runHarness { h ->
        val device = ownedDevice(sharing = Private)
        h.service.orgMembersHandler = { listOf(me, alice, bob) }
        openWith(h, device)
        h.model.select(device.id)
        val editor = ComputerEditor.Sharing(device.id, currentUserId = me.userId)
        runStep { h.model.openEditor(editor) }

        val overLimit = (1..(RemoteDeviceSharingMaxMembers + 1)).map { "u-$it" }.toSet()
        val invalidOverLimit =
            sharingForm(
                draft = SharingDraft(SharingAudienceMode.Members, overLimit),
                confirmed = Private,
                visibleMemberIds = null,
                enabled = true,
            )
        assertTrue(invalidOverLimit.changed)
        assertFalse(invalidOverLimit.valid)
        assertFalse(invalidOverLimit.canSave)

        // Private -> Members(Alice, Bob) expands audience (reverify = 1).
        selectMode(h, editor, SharingAudienceMode.Members)
        assertFalse(currentForm(h, editor).valid)
        assertFalse(currentForm(h, editor).canSave)
        toggleMember(h, editor, bob.userId, true)
        toggleMember(h, editor, alice.userId, true)
        val expanded = currentForm(h, editor)
        assertEquals(Members(listOf(alice.userId, bob.userId)), expanded.audience)
        assertTrue(expanded.canSave)

        h.service.listDevicesHandler = { listOf(device.copy(sharing = expanded.audience)) }
        assertEquals(Succeeded, saveSharingAndRun(h, device.id, expanded.audience))
        assertEquals(1, h.service.reverifyCalls)

        // Narrowing Members(Alice, Bob) -> Members(Alice) skips reverification (reverify stays 1).
        toggleMember(h, editor, bob.userId, false)
        val narrowed = currentForm(h, editor)
        assertEquals(Members(listOf(alice.userId)), narrowed.audience)
        assertTrue(narrowed.canSave)
        h.service.listDevicesHandler = { listOf(device.copy(sharing = narrowed.audience)) }
        assertEquals(Succeeded, saveSharingAndRun(h, device.id, narrowed.audience))
        assertEquals(1, h.service.reverifyCalls)
    }
}
