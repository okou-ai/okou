@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.auth

import ai.okou.android.TestAuthentication
import ai.okou.android.advanceAndRun
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.httpError
import ai.okou.android.runStep
import ai.okou.android.testAuthenticationState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionInitialEntryReadTest : SessionModelTestFixture() {
    private val sampleInvitation =
        WorkspaceInvitation("inv-1", "org-invited", "Invited Team", "org:member")

    private suspend fun <T> CompletableDeferred<T>.awaitCancel(onCancel: () -> Unit): T =
        try {
            await()
        } catch (cancelled: CancellationException) {
            onCancel()
            throw cancelled
        }

    @Test
    fun initialEntryOverlapsMembershipsAndInvitationsAfterRefreshInBothCompletionOrders() {
        fun verifyOrder(membershipsFirst: Boolean) {
            val auth = noWorkspaceAuth()
            val refreshGate = CompletableDeferred<Unit>()
            val membershipsGate = CompletableDeferred<List<WorkspaceMembership>>()
            val invitationsGate = CompletableDeferred<List<WorkspaceInvitation>>()
            var membershipsStarted = false
            var invitationsStarted = false
            auth.refreshAction = { refreshGate.await() }
            auth.membershipsAction = {
                membershipsStarted = true
                membershipsGate.await()
            }
            auth.pendingInvitationsAction = {
                invitationsStarted = true
                invitationsGate.await()
            }
            check(auth) { model, _ ->
                runCurrent()
                assertEquals(SessionStage.LoadingWorkspace, model.uiState.value.stage)
                assertFalse(membershipsStarted)
                assertFalse(invitationsStarted)

                runStep { assertTrue(refreshGate.complete(Unit)) }
                assertTrue(membershipsStarted)
                assertTrue(invitationsStarted)
                assertEquals(SessionStage.LoadingWorkspace, model.uiState.value.stage)

                if (membershipsFirst) {
                    runStep { assertTrue(membershipsGate.complete(auth.available)) }
                    assertEquals(SessionStage.LoadingWorkspace, model.uiState.value.stage)
                    runStep { assertTrue(invitationsGate.complete(listOf(sampleInvitation))) }
                } else {
                    runStep { assertTrue(invitationsGate.complete(listOf(sampleInvitation))) }
                    assertEquals(SessionStage.LoadingWorkspace, model.uiState.value.stage)
                    runStep { assertTrue(membershipsGate.complete(auth.available)) }
                }

                val settled = model.uiState.value
                assertEquals(SessionStage.ChooseWorkspace, settled.stage)
                assertEquals(auth.available, settled.memberships)
                assertEquals(listOf(sampleInvitation), settled.invitations)
            }
        }

        verifyOrder(membershipsFirst = true)
        verifyOrder(membershipsFirst = false)
    }

    @Test
    fun initialEntryCriticalPathOverlapsMembershipsAndInvitationsInVirtualTime() {
        val auth = noWorkspaceAuth()
        var membershipsStartedAt = -1L
        var invitationsStartedAt = -1L
        check(auth) { model, _ ->
            auth.refreshAction = { delay(50L) }
            auth.membershipsAction = {
                membershipsStartedAt = testScheduler.currentTime
                delay(120L)
                auth.available
            }
            auth.pendingInvitationsAction = {
                invitationsStartedAt = testScheduler.currentTime
                delay(150L)
                listOf(sampleInvitation)
            }
            runCurrent()
            assertEquals(-1L, membershipsStartedAt)
            assertEquals(-1L, invitationsStartedAt)

            advanceAndRun(50L)
            assertEquals(50L, membershipsStartedAt)
            assertEquals(50L, invitationsStartedAt)
            assertEquals(SessionStage.LoadingWorkspace, model.uiState.value.stage)

            advanceAndRun(149L)
            assertEquals(SessionStage.LoadingWorkspace, model.uiState.value.stage)

            advanceAndRun(1L)
            val settled = model.uiState.value
            assertEquals(200L, testScheduler.currentTime)
            assertEquals(SessionStage.ChooseWorkspace, settled.stage)
            assertEquals(auth.available, settled.memberships)
            assertEquals(listOf(sampleInvitation), settled.invitations)
        }
    }

    @Test
    fun initialEntryWaitsForPendingInvitationBeforeAutoSelectingSingleMembership() {
        val single = WorkspaceMembership("org-only", "Only Workspace", "org:member")

        fun runCase(invitations: List<WorkspaceInvitation>) {
            val auth = noWorkspaceAuth().apply { available = listOf(single) }
            val membershipsGate = CompletableDeferred<List<WorkspaceMembership>>()
            val invitationsGate = CompletableDeferred<List<WorkspaceInvitation>>()
            val originalSelect = auth.selectAction
            var selectCalls = 0
            var invitationsStarted = false
            auth.membershipsAction = { membershipsGate.await() }
            auth.pendingInvitationsAction = {
                invitationsStarted = true
                invitationsGate.await()
            }
            auth.selectAction = { session, workspaceId ->
                selectCalls++
                originalSelect(session, workspaceId)
            }
            check(auth) { model, _ ->
                runCurrent()
                assertTrue(invitationsStarted)
                runStep { assertTrue(membershipsGate.complete(listOf(single))) }
                assertEquals(SessionStage.LoadingWorkspace, model.uiState.value.stage)
                assertEquals(0, selectCalls)

                runStep { assertTrue(invitationsGate.complete(invitations)) }
                if (invitations.isEmpty()) {
                    assertEquals(1, selectCalls)
                    assertEquals(SessionStage.Ready, model.uiState.value.stage)
                    assertEquals(single.id, model.uiState.value.ready?.identity?.workspaceId)
                } else {
                    val picker = model.uiState.value
                    assertEquals(0, selectCalls)
                    assertEquals(SessionStage.ChooseWorkspace, picker.stage)
                    assertEquals(listOf(single), picker.memberships)
                    assertEquals(invitations, picker.invitations)
                }
            }
        }

        runCase(listOf(sampleInvitation))
        runCase(emptyList())
    }

    @Test
    fun initialEntryWaitsForPendingInvitationBeforeAutoCreatingDefaultWorkspace() {
        val auth =
            noWorkspaceAuth().apply {
                available = emptyList()
                canCreateWorkspaceValue = true
            }
        val membershipsGate = CompletableDeferred<List<WorkspaceMembership>>()
        val invitationsGate = CompletableDeferred<List<WorkspaceInvitation>>()
        var invitationsStarted = false
        var createCalls = 0
        auth.membershipsAction = { membershipsGate.await() }
        auth.pendingInvitationsAction = {
            invitationsStarted = true
            invitationsGate.await()
        }
        auth.createWorkspaceAction = { _, _, _ ->
            createCalls++
            error("Should not auto-create while a pending invitation is present")
        }
        check(auth) { model, _ ->
            runCurrent()
            assertTrue(invitationsStarted)
            runStep { assertTrue(membershipsGate.complete(emptyList())) }
            assertEquals(SessionStage.LoadingWorkspace, model.uiState.value.stage)
            assertEquals(0, createCalls)

            runStep { assertTrue(invitationsGate.complete(listOf(sampleInvitation))) }
            val picker = model.uiState.value
            assertEquals(0, createCalls)
            assertEquals(SessionStage.ChooseWorkspace, picker.stage)
            assertTrue(picker.memberships.isEmpty())
            assertEquals(listOf(sampleInvitation), picker.invitations)
            assertTrue(picker.canCreateWorkspace)
        }
    }

    @Test
    fun initialEntryCancelsInvitationsAndRetriesOnceWhenMembershipsFail() {
        val auth = noWorkspaceAuth()
        val membershipsGate = CompletableDeferred<List<WorkspaceMembership>>()
        val invitationsGate = CompletableDeferred<List<WorkspaceInvitation>>()
        var membershipAttempts = 0
        var invitationAttempts = 0
        var invitationsCancelled = false
        auth.membershipsAction = {
            if (++membershipAttempts == 1) membershipsGate.await() else auth.available
        }
        auth.pendingInvitationsAction = {
            if (++invitationAttempts == 1) {
                invitationsGate.awaitCancel { invitationsCancelled = true }
            } else {
                listOf(sampleInvitation)
            }
        }
        check(auth) { model, _ ->
            runStep { model.foregroundChanged(true) }
            assertEquals(1, membershipAttempts)
            assertEquals(1, invitationAttempts)
            assertFalse(invitationsCancelled)

            runStep {
                assertTrue(membershipsGate.completeExceptionally(httpError(429, retryAfter = 1L)))
            }
            assertTrue(invitationsCancelled)
            assertEquals(SessionStage.LoadingWorkspace, model.uiState.value.stage)

            advanceAndRun(999L)
            assertEquals(1, membershipAttempts)
            assertEquals(1, invitationAttempts)

            advanceAndRun(1L)
            val settled = model.uiState.value
            assertEquals(2, membershipAttempts)
            assertEquals(2, invitationAttempts)
            assertEquals(SessionStage.ChooseWorkspace, settled.stage)
            assertEquals(auth.available, settled.memberships)
            assertEquals(listOf(sampleInvitation), settled.invitations)
        }
    }

    @Test
    fun initialEntryCancelsMembershipsAndRetriesThroughBackoffWhenInvitationsFail() {
        val auth = noWorkspaceAuth()
        val membershipsGate = CompletableDeferred<List<WorkspaceMembership>>()
        val invitationsGate = CompletableDeferred<List<WorkspaceInvitation>>()
        var membershipAttempts = 0
        var invitationAttempts = 0
        var membershipsCancelled = false
        auth.membershipsAction = {
            if (++membershipAttempts == 1) {
                membershipsGate.awaitCancel { membershipsCancelled = true }
            } else {
                auth.available
            }
        }
        auth.pendingInvitationsAction = {
            when (++invitationAttempts) {
                1 -> invitationsGate.await()
                2,
                3 -> throw httpError(503)
                else -> listOf(sampleInvitation)
            }
        }
        check(auth) { model, _ ->
            runStep { model.foregroundChanged(true) }
            assertEquals(1, membershipAttempts)
            assertEquals(1, invitationAttempts)
            assertFalse(membershipsCancelled)

            runStep { assertTrue(invitationsGate.completeExceptionally(httpError(503))) }
            assertTrue(membershipsCancelled)
            assertEquals(SessionStage.LoadingWorkspace, model.uiState.value.stage)

            advanceAndRun(2_999L)
            assertEquals(1, invitationAttempts)
            advanceAndRun(1L)
            assertEquals(2, invitationAttempts)
            assertEquals(SessionStage.LoadingWorkspace, model.uiState.value.stage)

            advanceAndRun(2_999L)
            assertEquals(2, invitationAttempts)
            advanceAndRun(1L)
            assertEquals(3, invitationAttempts)
            val unavailable = model.uiState.value
            assertEquals(SessionStage.Unavailable, unavailable.stage)
            assertTrue(unavailable.entryReadFailed)
            assertTrue(unavailable.retrying)

            advanceAndRun(5_999L)
            assertEquals(3, invitationAttempts)
            advanceAndRun(1L)
            val settled = model.uiState.value
            assertEquals(4, membershipAttempts)
            assertEquals(4, invitationAttempts)
            assertEquals(SessionStage.ChooseWorkspace, settled.stage)
            assertEquals(auth.available, settled.memberships)
            assertEquals(listOf(sampleInvitation), settled.invitations)
            assertFalse(settled.entryReadFailed)
        }
    }

    @Test
    fun initialEntryNonRetryableInvitationFailureCancelsMembershipsWithoutEmptyFallback() {
        val auth = noWorkspaceAuth()
        val membershipsGate = CompletableDeferred<List<WorkspaceMembership>>()
        val invitationsGate = CompletableDeferred<List<WorkspaceInvitation>>()
        var membershipAttempts = 0
        var invitationAttempts = 0
        var membershipsCancelled = false
        auth.membershipsAction = {
            membershipAttempts++
            membershipsGate.awaitCancel { membershipsCancelled = true }
        }
        auth.pendingInvitationsAction = {
            invitationAttempts++
            invitationsGate.await()
        }
        check(auth) { model, _ ->
            runStep { model.foregroundChanged(true) }
            assertEquals(1, membershipAttempts)
            assertEquals(1, invitationAttempts)

            runStep {
                assertTrue(invitationsGate.completeExceptionally(ApiFailure.Unauthenticated()))
            }
            assertTrue(membershipsCancelled)
            assertEquals(SessionStage.AccessRemoved, model.uiState.value.stage)

            advanceAndRun(48_000L)
            assertEquals(1, membershipAttempts)
            assertEquals(1, invitationAttempts)
        }
    }

    @Test
    fun initialEntryRetirementCancelsBothInFlightReadsWithoutSchedulingRetries() {
        fun verifyRetirement(
            retireWith: (TestAuthentication, SessionModel) -> Unit,
            verifySettled: (SessionModel) -> Unit,
        ) {
            val auth = noWorkspaceAuth()
            val membershipsGate = CompletableDeferred<List<WorkspaceMembership>>()
            val invitationsGate = CompletableDeferred<List<WorkspaceInvitation>>()
            var membershipAttempts = 0
            var invitationAttempts = 0
            var membershipsCancelled = false
            var invitationsCancelled = false
            auth.membershipsAction = {
                if (++membershipAttempts == 1) {
                    membershipsGate.awaitCancel { membershipsCancelled = true }
                } else {
                    auth.available
                }
            }
            auth.pendingInvitationsAction = {
                if (++invitationAttempts == 1) {
                    invitationsGate.awaitCancel { invitationsCancelled = true }
                } else {
                    emptyList()
                }
            }
            check(auth) { model, _ ->
                runStep { model.foregroundChanged(true) }
                assertEquals(1, membershipAttempts)
                assertEquals(1, invitationAttempts)

                runStep { retireWith(auth, model) }
                assertTrue(membershipsCancelled)
                assertTrue(invitationsCancelled)
                verifySettled(model)

                advanceAndRun(48_000L)
                assertEquals(1, invitationAttempts)
                verifySettled(model)
            }
        }

        verifyRetirement(
            retireWith = { _, model -> model.signOut(model.uiState.value.generation) },
            verifySettled = { model ->
                assertEquals(SessionStage.SignIn, model.uiState.value.stage)
            },
        )
        verifyRetirement(
            retireWith = { auth, _ ->
                auth.state.value = testAuthenticationState("user-b", "session-b", "org-b")
            },
            verifySettled = { model ->
                assertEquals(SessionStage.Ready, model.uiState.value.stage)
                assertEquals("user-b", model.uiState.value.ready?.identity?.userId)
                assertEquals("org-b", model.uiState.value.ready?.identity?.workspaceId)
            },
        )
    }
}
