@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.auth

import ai.okou.android.TestAuthentication
import ai.okou.android.advanceAndRun
import ai.okou.android.api.*
import ai.okou.android.runStep
import ai.okou.android.testAuthenticationState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.*
import org.junit.Test

class SessionInitialEntryReadTest : SessionModelTestFixture() {
    private val sampleInvitation =
        WorkspaceInvitation("inv-1", "org-invited", "Invited Team", "org:member")

    private class EntryRead<T> {
        private val reply = CompletableDeferred<T>()
        var attempts = 0
            private set

        var cancelled = false
            private set

        var onRetry: ((Int) -> T)? = null

        fun succeed(value: T) = assertTrue(reply.complete(value))

        fun fail(error: Throwable) = assertTrue(reply.completeExceptionally(error))

        suspend fun read(): T {
            attempts++
            val retry = onRetry
            if (attempts > 1 && retry != null) return retry(attempts)
            return try {
                reply.await()
            } catch (failure: CancellationException) {
                cancelled = true
                throw failure
            }
        }
    }

    private class EntryReads(auth: TestAuthentication) {
        val memberships = EntryRead<List<WorkspaceMembership>>()
        val invitations = EntryRead<List<WorkspaceInvitation>>()

        init {
            auth.membershipsAction = { memberships.read() }
            auth.pendingInvitationsAction = { invitations.read() }
        }

        fun assertAttempts(expected: Int) {
            assertEquals(expected, memberships.attempts)
            assertEquals(expected, invitations.attempts)
        }
    }

    @Test
    fun initialEntryOverlapsMembershipsAndInvitationsAfterRefreshInBothCompletionOrders() {
        fun verifyOrder(membershipsFirst: Boolean) {
            val auth = noWorkspaceAuth()
            val refreshGate = CompletableDeferred<Unit>()
            val reads = EntryReads(auth)
            auth.refreshAction = { refreshGate.await() }
            check(auth) { model, _ ->
                runCurrent()
                assertEquals(SessionStage.LoadingWorkspace, model.uiState.value.stage)
                reads.assertAttempts(0)

                runStep { assertTrue(refreshGate.complete(Unit)) }
                assertTrue(reads.memberships.attempts > 0)
                assertTrue(reads.invitations.attempts > 0)
                assertEquals(SessionStage.LoadingWorkspace, model.uiState.value.stage)

                if (membershipsFirst) {
                    runStep { reads.memberships.succeed(auth.available) }
                    assertEquals(SessionStage.LoadingWorkspace, model.uiState.value.stage)
                    runStep { reads.invitations.succeed(listOf(sampleInvitation)) }
                } else {
                    runStep { reads.invitations.succeed(listOf(sampleInvitation)) }
                    assertEquals(SessionStage.LoadingWorkspace, model.uiState.value.stage)
                    runStep { reads.memberships.succeed(auth.available) }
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
            val reads = EntryReads(auth)
            val originalSelect = auth.selectAction
            var selectCalls = 0
            auth.selectAction = { session, workspaceId ->
                selectCalls++
                originalSelect(session, workspaceId)
            }
            check(auth) { model, _ ->
                runCurrent()
                assertTrue(reads.invitations.attempts > 0)
                runStep { reads.memberships.succeed(listOf(single)) }
                assertEquals(SessionStage.LoadingWorkspace, model.uiState.value.stage)
                assertEquals(0, selectCalls)

                runStep { reads.invitations.succeed(invitations) }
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
        val reads = EntryReads(auth)
        var createCalls = 0
        auth.createWorkspaceAction = { _, _, _ ->
            createCalls++
            error("Should not auto-create while a pending invitation is present")
        }
        check(auth) { model, _ ->
            runCurrent()
            assertTrue(reads.invitations.attempts > 0)
            runStep { reads.memberships.succeed(emptyList()) }
            assertEquals(SessionStage.LoadingWorkspace, model.uiState.value.stage)
            assertEquals(0, createCalls)

            runStep { reads.invitations.succeed(listOf(sampleInvitation)) }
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
        val reads = EntryReads(auth)
        reads.memberships.onRetry = { auth.available }
        reads.invitations.onRetry = { listOf(sampleInvitation) }
        check(auth) { model, _ ->
            runStep { model.foregroundChanged(true) }
            reads.assertAttempts(1)
            assertFalse(reads.invitations.cancelled)

            runStep { reads.memberships.fail(httpError(429, retryAfter = 1L)) }
            assertTrue(reads.invitations.cancelled)
            assertEquals(SessionStage.LoadingWorkspace, model.uiState.value.stage)

            advanceAndRun(999L)
            reads.assertAttempts(1)

            advanceAndRun(1L)
            val settled = model.uiState.value
            reads.assertAttempts(2)
            assertEquals(SessionStage.ChooseWorkspace, settled.stage)
            assertEquals(auth.available, settled.memberships)
            assertEquals(listOf(sampleInvitation), settled.invitations)
        }
    }

    @Test
    fun initialEntryCancelsMembershipsAndRetriesThroughBackoffWhenInvitationsFail() {
        val auth = noWorkspaceAuth()
        val reads = EntryReads(auth)
        reads.memberships.onRetry = { auth.available }
        reads.invitations.onRetry = { attempt ->
            if (attempt == 2 || attempt == 3) throw httpError(503)
            listOf(sampleInvitation)
        }
        check(auth) { model, _ ->
            runStep { model.foregroundChanged(true) }
            reads.assertAttempts(1)
            assertFalse(reads.memberships.cancelled)

            runStep { reads.invitations.fail(httpError(503)) }
            assertTrue(reads.memberships.cancelled)
            assertEquals(SessionStage.LoadingWorkspace, model.uiState.value.stage)

            advanceAndRun(2_999L)
            assertEquals(1, reads.invitations.attempts)
            advanceAndRun(1L)
            assertEquals(2, reads.invitations.attempts)
            assertEquals(SessionStage.LoadingWorkspace, model.uiState.value.stage)

            advanceAndRun(2_999L)
            assertEquals(2, reads.invitations.attempts)
            advanceAndRun(1L)
            assertEquals(3, reads.invitations.attempts)
            val unavailable = model.uiState.value
            assertEquals(SessionStage.Unavailable, unavailable.stage)
            assertTrue(unavailable.entryReadFailed)
            assertTrue(unavailable.retrying)

            advanceAndRun(5_999L)
            assertEquals(3, reads.invitations.attempts)
            advanceAndRun(1L)
            val settled = model.uiState.value
            reads.assertAttempts(4)
            assertEquals(SessionStage.ChooseWorkspace, settled.stage)
            assertEquals(auth.available, settled.memberships)
            assertEquals(listOf(sampleInvitation), settled.invitations)
            assertFalse(settled.entryReadFailed)
        }
    }

    @Test
    fun initialEntryNonRetryableInvitationFailureCancelsMembershipsWithoutEmptyFallback() {
        val auth = noWorkspaceAuth()
        val reads = EntryReads(auth)
        check(auth) { model, _ ->
            runStep { model.foregroundChanged(true) }
            reads.assertAttempts(1)

            runStep { reads.invitations.fail(ApiFailure.Unauthenticated()) }
            assertTrue(reads.memberships.cancelled)
            assertEquals(SessionStage.AccessRemoved, model.uiState.value.stage)

            advanceAndRun(48_000L)
            reads.assertAttempts(1)
        }
    }

    @Test
    fun initialEntryRetirementCancelsBothInFlightReadsWithoutSchedulingRetries() {
        fun verifyRetirement(
            retireWith: (TestAuthentication, SessionModel) -> Unit,
            verifySettled: (SessionModel) -> Unit,
        ) {
            val auth = noWorkspaceAuth()
            val reads = EntryReads(auth)
            reads.memberships.onRetry = { auth.available }
            reads.invitations.onRetry = { emptyList() }
            check(auth) { model, _ ->
                runStep { model.foregroundChanged(true) }
                reads.assertAttempts(1)

                runStep { retireWith(auth, model) }
                assertTrue(reads.memberships.cancelled)
                assertTrue(reads.invitations.cancelled)
                verifySettled(model)

                advanceAndRun(48_000L)
                assertEquals(1, reads.invitations.attempts)
                verifySettled(model)
            }
        }

        verifyRetirement(
            retireWith = { _, model -> model.signOut(model.uiState.value.generation) },
            verifySettled = { assertEquals(SessionStage.SignIn, it.uiState.value.stage) },
        )
        verifyRetirement(
            retireWith = { auth, _ ->
                auth.state.value = testAuthenticationState("user-b", "session-b", "org-b")
            },
        ) { model ->
            assertEquals(SessionStage.Ready, model.uiState.value.stage)
            assertEquals("user-b", model.uiState.value.ready?.identity?.userId)
            assertEquals("org-b", model.uiState.value.ready?.identity?.workspaceId)
        }
    }
}
