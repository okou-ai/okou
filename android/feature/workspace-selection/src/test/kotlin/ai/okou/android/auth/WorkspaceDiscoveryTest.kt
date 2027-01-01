package ai.okou.android.auth

import ai.okou.android.api.ApiFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WorkspaceDiscoveryTest {
    private val session = NativeSession("user", "sign-in", null, active = true)
    private val member = WorkspaceMembership("a", "A", "org:admin")
    private val active = session.copy(workspaceId = member.id)
    private val invite = WorkspaceInvitation("invite", "b", "B", "org:member")
    private val transient = ApiFailure.Http(503, null, null, null)
    private var refreshes = 0
    private var membershipReads = 0
    private var invitationReads = 0
    private var refresh: suspend () -> Unit = {}
    private var memberships: suspend () -> List<WorkspaceMembership> = { listOf(member) }
    private var invitations: suspend () -> List<WorkspaceInvitation> = { listOf(invite) }

    private val auth =
        object : Authentication {
            override val state = MutableStateFlow(AuthenticationState(session = session))

            override suspend fun refresh(expected: NativeSession): MembershipAccess? {
                refreshes++
                refresh()
                return null
            }

            override suspend fun memberships(expected: NativeSession): List<WorkspaceMembership> {
                membershipReads++
                return memberships()
            }

            override suspend fun pendingInvitations(
                expected: NativeSession,
            ): List<WorkspaceInvitation> {
                invitationReads++
                return invitations()
            }

            override fun canCreateWorkspace(expected: NativeSession) = true

            override fun initialize() = error("Unexpected initialization")

            override suspend fun selectWorkspace(expected: NativeSession, workspaceId: String) =
                error("Unexpected activation")

            override suspend fun token(expected: NativeSession) = error("Unexpected token request")

            override suspend fun signOut(expected: NativeSession) = error("Unexpected sign-out")
        }

    private val initial = InitialWorkspaceRead(auth, WorkspaceSelection(auth) { "A" })
    private val foreground = MutableStateFlow(true)
    private var unavailable = false
    private var confirmed: List<WorkspaceMembership>? = null
    private var pending: List<WorkspaceInvitation>? = null
    private var failure: Exception? = null

    private suspend fun TestScope.discover() =
        initial.read(
            session,
            isCurrent = { auth.state.value.session == session },
            foreground = foreground,
            clock = testScheduler.timeSource,
            onUnavailable = { unavailable = true },
            onMemberships = { confirmed = it },
        )

    private fun WorkspaceChooserReads.openChooser(
        session: NativeSession = active,
        includeInvitations: Boolean = true,
    ) {
        refresh(
            session,
            includeInvitations,
            isCurrent = { auth.state.value.session == session },
            onMemberships = { choices, _ -> confirmed = choices },
            onInvitations = { pending = it },
            onFailure = { failure = it },
        )
    }

    private fun checkOrder(membershipsFirst: Boolean) = runTest {
        val refreshed = CompletableDeferred<Unit>()
        val members = CompletableDeferred<List<WorkspaceMembership>>()
        val invites = CompletableDeferred<List<WorkspaceInvitation>>()
        refresh = { refreshed.await() }
        memberships = { members.await() }
        invitations = { invites.await() }
        val result = async { discover() }
        runCurrent()
        assertEquals(1, refreshes)
        assertEquals(0, membershipReads)
        assertEquals(0, invitationReads)

        refreshed.complete(Unit)
        runCurrent()
        assertEquals(1, membershipReads)
        assertEquals(1, invitationReads)
        if (membershipsFirst) members.complete(listOf(member)) else invites.complete(listOf(invite))
        runCurrent()
        assertEquals(if (membershipsFirst) listOf(member) else null, confirmed)
        assertFalse(result.isCompleted)
        if (membershipsFirst) invites.complete(listOf(invite)) else members.complete(listOf(member))
        assertEquals(EntryWorkspaces(listOf(member), listOf(invite), true), result.await())
        assertEquals(listOf(member), confirmed)
    }

    @Test fun membershipsCanServeALaunchWhileInvitationsStillBlockSelection() = checkOrder(true)

    @Test fun earlyInvitationsStillWaitForMemberships() = checkOrder(false)

    @Test
    fun invitationFailureCancelsMembershipsAndManualRetryAdvancesTheThirdBackoff() = runTest {
        var cancelled = false
        memberships = {
            if (membershipReads == 1) {
                try {
                    awaitCancellation()
                } finally {
                    cancelled = true
                }
            }
            listOf(member)
        }
        invitations = {
            if (invitationReads <= 3) throw transient
            listOf(invite)
        }
        val result = async { discover() }
        advanceTimeBy(6_000)
        assertTrue(cancelled)
        assertEquals(2, refreshes)
        assertFalse(unavailable)
        runCurrent()
        assertTrue(unavailable)
        assertFalse(result.isCompleted)

        initial.retry()
        runCurrent()
        assertEquals(4, refreshes)
        assertEquals(4, membershipReads)
        assertEquals(4, invitationReads)
        assertEquals(listOf(invite), result.await().invitations)
    }

    @Test
    fun terminalMembershipFailureCancelsInvitationsAndReachesTheSession() = runTest {
        val members = CompletableDeferred<List<WorkspaceMembership>>()
        memberships = { members.await() }
        var cancelled = false
        invitations = {
            try {
                awaitCancellation()
            } catch (error: CancellationException) {
                cancelled = true
                throw error
            }
        }
        val denied = ApiFailure.Unauthenticated()
        val result = async {
            try {
                discover()
                error("Unexpected entry")
            } catch (error: ApiFailure.Unauthenticated) {
                error
            }
        }
        runCurrent()
        members.completeExceptionally(denied)
        assertSame(denied, result.await())
        assertTrue(cancelled)
        assertNull(confirmed)
        assertEquals(1, refreshes)
    }

    @Test
    fun aNewSignInCannotCompleteThePreviousEntry() = runTest {
        val invites = CompletableDeferred<List<WorkspaceInvitation>>()
        invitations = { invites.await() }
        val result = async { discover() }
        runCurrent()
        assertEquals(listOf(member), confirmed)
        auth.state.value = AuthenticationState(session = session.copy(sessionId = "replacement"))
        invites.complete(emptyList())
        result.join()
        assertTrue(result.isCancelled)
    }

    @Test
    fun chooserSupersedesBackgroundWorkAndSharesBothStagesUntilItFinishes() = runTest {
        auth.state.value = AuthenticationState(session = active)
        val reads = WorkspaceChooserReads(auth, this)
        val members = CompletableDeferred<List<WorkspaceMembership>>()
        val invites = CompletableDeferred<List<WorkspaceInvitation>>()
        var cancelled = false
        memberships = {
            if (membershipReads == 1) {
                try {
                    awaitCancellation()
                } finally {
                    cancelled = true
                }
            }
            members.await()
        }
        invitations = { invites.await() }
        reads.openChooser(includeInvitations = false)
        runCurrent()
        reads.openChooser()
        reads.openChooser()
        runCurrent()
        assertTrue(cancelled)
        assertEquals(2, membershipReads)
        assertEquals(0, invitationReads)

        members.complete(listOf(member))
        runCurrent()
        assertEquals(listOf(member), confirmed)
        reads.openChooser()
        reads.openChooser(includeInvitations = false)
        runCurrent()
        assertEquals(2, membershipReads)
        assertEquals(1, invitationReads)
        invites.complete(listOf(invite))
        runCurrent()
        assertEquals(listOf(invite), pending)

        reads.openChooser()
        runCurrent()
        assertEquals(3, membershipReads)
        assertEquals(2, invitationReads)
    }

    @Test
    fun confirmedMembershipsSkipBackgroundReadsUntilTheNextSession() = runTest {
        auth.state.value = AuthenticationState(session = active)
        val reads = WorkspaceChooserReads(auth, this)
        reads.workspaceOpened(hasCompleteList = true)
        reads.openChooser(includeInvitations = false)
        runCurrent()
        assertEquals(0, membershipReads)

        reads.retire()
        val replacement = active.copy(sessionId = "replacement")
        auth.state.value = AuthenticationState(session = replacement)
        reads.openChooser(replacement, includeInvitations = false)
        runCurrent()
        reads.openChooser(replacement, includeInvitations = false)
        runCurrent()
        assertEquals(1, membershipReads)
        assertEquals(listOf(member), confirmed)
        assertEquals(0, invitationReads)
    }

    @Test
    fun theOldWorkspaceCannotReadInvitationsAfterRemoval() = runTest {
        auth.state.value = AuthenticationState(session = active)
        memberships = { emptyList() }
        WorkspaceChooserReads(auth, this).openChooser()
        runCurrent()
        assertEquals(emptyList<WorkspaceMembership>(), confirmed)
        assertEquals(0, invitationReads)
    }

    @Test
    fun aFailedInvitationReadKeepsChoicesUntilAnEmptyResponseArrives() = runTest {
        auth.state.value = AuthenticationState(session = active)
        val reads = WorkspaceChooserReads(auth, this)
        reads.openChooser()
        runCurrent()
        val updated = member.copy(role = "org:member")
        memberships = { listOf(updated) }
        invitations = { throw transient }
        reads.openChooser()
        runCurrent()
        assertEquals(listOf(updated), confirmed)
        assertSame(transient, failure)
        assertEquals(listOf(invite), pending)

        invitations = { emptyList() }
        reads.openChooser()
        runCurrent()
        assertEquals(emptyList<WorkspaceInvitation>(), pending)
    }

    @Test
    fun switchingCancelsTheChooserEvenAfterMembershipsWerePublished() = runTest {
        auth.state.value = AuthenticationState(session = active)
        val reads = WorkspaceChooserReads(auth, this)
        var cancelled = false
        invitations = {
            try {
                awaitCancellation()
            } finally {
                cancelled = true
            }
        }
        reads.openChooser()
        runCurrent()
        assertEquals(listOf(member), confirmed)
        reads.cancel()
        runCurrent()
        assertTrue(cancelled)
        assertNull(failure)
        assertNull(pending)
    }

    @Test
    fun replacedOwnerCannotPublishALateChooserResponse() = runTest {
        auth.state.value = AuthenticationState(session = active)
        val invites = CompletableDeferred<List<WorkspaceInvitation>>()
        invitations = { invites.await() }
        WorkspaceChooserReads(auth, this).openChooser()
        runCurrent()
        assertEquals(1, invitationReads)
        auth.state.value = AuthenticationState(session = active.copy(sessionId = "new"))
        invites.complete(listOf(invite))
        runCurrent()
        assertNull(pending)
        assertNull(failure)
    }
}
