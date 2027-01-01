package ai.okou.android.auth

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceSelectionTest {
    private val session = NativeSession("user", "sign-in", null, active = true)
    private val first = WorkspaceMembership("a", "A", "org:admin")
    private val second = WorkspaceMembership("b", "B", "org:member")
    private val attempts = mutableListOf<Pair<String, Boolean>>()
    private val accepted = mutableListOf<String>()
    private var reads = 0
    private var reread: suspend () -> List<WorkspaceMembership> = { emptyList() }
    private var create: suspend (Boolean) -> WorkspaceMembership = { first }

    private val auth =
        object : Authentication {
            override val state =
                MutableStateFlow(
                    AuthenticationState(initialized = true, session = session, complete = true),
                )

            override fun canCreateWorkspace(expected: NativeSession) = true

            override suspend fun memberships(expected: NativeSession): List<WorkspaceMembership> {
                reads++
                return reread()
            }

            override suspend fun acceptInvitation(
                expected: NativeSession,
                invitationId: String,
            ): String {
                accepted += invitationId
                return second.id
            }

            override suspend fun createWorkspace(
                expected: NativeSession,
                name: String,
                deterministicSlug: Boolean,
            ): WorkspaceMembership {
                attempts += name to deterministicSlug
                return create(deterministicSlug)
            }

            override fun initialize() = error("Unexpected initialization")

            override suspend fun refresh(expected: NativeSession) = error("Unexpected refresh")

            override suspend fun selectWorkspace(expected: NativeSession, workspaceId: String) =
                error("Only the app activates a workspace")

            override suspend fun token(expected: NativeSession) = error("Unexpected token request")

            override suspend fun signOut(expected: NativeSession) = error("Unexpected sign-out")
        }

    private val selection = WorkspaceSelection(auth) { "Mon espace" }

    private suspend fun resolveEmpty(isCurrent: () -> Boolean = { true }): WorkspaceChoice {
        val live = checkNotNull(auth.state.value.session)
        return selection.resolve(
            live,
            EntryWorkspaces(emptyList(), emptyList(), selection.canCreateWorkspace(live)),
            automaticEntryAllowed = true,
            signingOut = false,
            signOutFailed = false,
            isCurrent = isCurrent,
        )
    }

    @Test
    fun conflictSelectsTheOtherDevicesWorkspaceFromOneRead() = runTest {
        create = { throw WorkspaceSlugConflictException() }
        reread = { listOf(second) }
        assertEquals(WorkspaceChoice.Activate(session, second, fromSetup = true), resolveEmpty())
        assertEquals(listOf("Mon espace" to true), attempts)
        assertEquals(1, reads)
    }

    @Test
    fun conflictReturnsAllNewChoicesWithoutAnotherWrite() = runTest {
        create = { throw WorkspaceSlugConflictException() }
        reread = { listOf(first, second) }
        val entry = EntryWorkspaces(listOf(first, second), emptyList(), canCreateWorkspace = true)
        assertEquals(WorkspaceChoice.Picker(entry, afterConflict = true), resolveEmpty())
        assertEquals(listOf("Mon espace" to true), attempts)
        assertEquals(1, reads)
    }

    @Test
    fun failedActivationReusesTheRandomSlugResultUntilReady() = runTest {
        create = { deterministic ->
            if (deterministic) throw WorkspaceSlugConflictException()
            first
        }
        val target = WorkspaceChoice.Activate(session, first, fromSetup = true)
        assertEquals(target, resolveEmpty())
        // The app could not activate the target and the next membership list is still empty.
        assertEquals(target, resolveEmpty())
        assertEquals(listOf("Mon espace" to true, "Mon espace" to false), attempts)
        assertEquals(1, reads)

        selection.workspaceReady()
        create = { second }
        assertEquals(WorkspaceChoice.Activate(session, second, fromSetup = true), resolveEmpty())
    }

    @Test
    fun accessRecheckPreservesPendingSetupForTheSameSignIn() = runTest {
        val target = WorkspaceChoice.Activate(session, first, fromSetup = true)
        assertEquals(target, resolveEmpty())
        selection.creationDenied(session)
        assertFalse(selection.canCreateWorkspace(session))
        selection.accessRechecked(session)
        assertEquals(target, resolveEmpty())

        val replacement = session.copy(sessionId = "new-sign-in")
        auth.state.value = auth.state.value.copy(session = replacement)
        create = { second }
        assertEquals(
            WorkspaceChoice.Activate(replacement, second, fromSetup = true),
            resolveEmpty(),
        )
    }

    @Test
    fun supersededOpeningCannotTryARandomSlugAfterTheReread() = runTest {
        val reading = CompletableDeferred<Unit>()
        val memberships = CompletableDeferred<List<WorkspaceMembership>>()
        create = { throw WorkspaceSlugConflictException() }
        reread = {
            reading.complete(Unit)
            memberships.await()
        }
        var current = true
        val opening = async { resolveEmpty { current } }
        reading.await()
        current = false
        memberships.complete(emptyList())
        opening.join()
        assertTrue(opening.isCancelled)
        assertEquals(listOf("Mon espace" to true), attempts)
    }

    @Test
    fun retiredCreationCannotSeedAReplacementOpeningForTheSameSignIn() = runTest {
        var current = true
        create = {
            current = false
            first
        }
        val opening = async { resolveEmpty { current } }
        opening.join()
        assertTrue(opening.isCancelled)

        create = { second }
        assertEquals(WorkspaceChoice.Activate(session, second, fromSetup = true), resolveEmpty())
    }

    @Test
    fun lateCreationCannotReplaceTheNewSignInsPendingWorkspace() = runTest {
        val creating = CompletableDeferred<Unit>()
        val late = CompletableDeferred<WorkspaceMembership>()
        create = {
            creating.complete(Unit)
            late.await()
        }
        val opening = async { resolveEmpty() }
        creating.await()
        val replacement = session.copy(sessionId = "new-sign-in")
        auth.state.value = auth.state.value.copy(session = replacement)
        selection.resetSignIn()
        create = { second }
        val target = WorkspaceChoice.Activate(replacement, second, fromSetup = true)
        assertEquals(target, resolveEmpty())
        late.complete(first)
        opening.join()
        assertTrue(opening.isCancelled)
        assertEquals(target, resolveEmpty())
        assertEquals(2, attempts.size)
    }

    @Test
    fun onlyAnEligibleSwitchCanStartAndOnlyFailureAllowsRetry() = runTest {
        val choices = EntryWorkspaces(listOf(first, second), emptyList(), canCreateWorkspace = true)
        assertNull(selection.chooseWorkspace(choices, "unknown", first.id))
        assertNull(selection.chooseWorkspace(choices, first.id, first.id))
        val action = requireNotNull(selection.chooseWorkspace(choices, second.id, first.id))
        val pending = requireNotNull(action.startSwitch(null))
        assertEquals(second.id, pending.selectingWorkspaceId)
        assertNull(action.startSwitch(pending))
        assertNull(requireNotNull(selection.manualCreation(choices)).startSwitch(pending))

        val result = selection.prepare(session, action)
        assertEquals(second.id, result.workspaceId)
        assertEquals(choices, result.applyTo(choices))
        val failed = action.failedSwitch(result)
        assertTrue(failed.failed)
        assertNull(failed.selectingWorkspaceId)
        assertEquals(pending, action.startSwitch(failed))
        assertTrue(attempts.isEmpty())
        assertTrue(accepted.isEmpty())
    }

    @Test
    fun confirmedJoinUsesReturnedIdAndKeepsNewerMembershipDetailsAfterActivationFailure() =
        runTest {
            val invite = WorkspaceInvitation("invite", "hint", "Team", "org:member", "image")
            val other = invite.copy(id = "other")
            val choices =
                EntryWorkspaces(listOf(first), listOf(invite, other), canCreateWorkspace = true)
            val join = requireNotNull(selection.join(choices, invite.id))
            val pending = requireNotNull(join.startSwitch(null))
            assertEquals(invitationTargetKey(invite.id), pending.target)
            assertEquals(invite.workspaceId, pending.selectingWorkspaceId)
            val failure = IllegalStateException("Activation failed")
            val result = selection.prepare(session, join)
            assertEquals(second.id, result.workspaceId)
            assertEquals(second.id, join.failedSwitch(result).workspaceId)
            val updated = selection.choicesAfterFailure(session, choices, result, failure)
            val joined = WorkspaceMembership(second.id, "Team", "org:member", "image")
            assertEquals(listOf(first, joined), updated.memberships)
            assertEquals(listOf(other), updated.invitations)
            assertNull(selection.join(updated, invite.id))

            val current = choices.copy(memberships = listOf(second, first))
            assertEquals(current.copy(invitations = listOf(other)), result.applyTo(current))
            val retry = requireNotNull(selection.chooseWorkspace(updated, second.id, first.id))
            assertEquals(second.id, selection.prepare(session, retry).workspaceId)
            assertEquals(listOf(invite.id), accepted)
        }

    @Test
    fun manualCreationSurvivesFailedActivationWithoutBecomingAutomaticSetup() = runTest {
        val choices = EntryWorkspaces(emptyList(), emptyList(), canCreateWorkspace = true)
        val action = requireNotNull(selection.manualCreation(choices))
        assertEquals(CREATE_WORKSPACE_TARGET, action.startSwitch(null)?.target)
        val result = selection.prepare(session, action)
        val updated =
            selection.choicesAfterFailure(session, choices, result, IllegalStateException())
        assertEquals(listOf(first), updated.memberships)
        assertEquals(updated, result.applyTo(updated))
        val retry =
            requireNotNull(selection.chooseWorkspace(updated, first.id, readyWorkspaceId = null))
        assertEquals(first.id, selection.prepare(session, retry).workspaceId)
        assertEquals(listOf("Mon espace" to false), attempts)

        create = { second }
        assertEquals(WorkspaceChoice.Activate(session, second, fromSetup = true), resolveEmpty())
        assertEquals(listOf("Mon espace" to false, "Mon espace" to true), attempts)
    }

    @Test
    fun creationDenialOnlyDisablesTheCurrentSignIn() {
        val choices = EntryWorkspaces(listOf(first), emptyList(), canCreateWorkspace = true)
        val updated =
            selection.choicesAfterFailure(
                session,
                choices,
                null,
                WorkspaceCreationForbiddenException(),
            )
        assertEquals(choices.copy(canCreateWorkspace = false), updated)
        assertNull(selection.manualCreation(updated))
        assertFalse(selection.canCreateWorkspace(session.copy(workspaceId = first.id)))
        assertTrue(selection.canCreateWorkspace(session.copy(sessionId = "new-sign-in")))
    }
}
