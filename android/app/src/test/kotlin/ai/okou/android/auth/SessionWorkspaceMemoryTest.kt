package ai.okou.android.auth

import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.chat.ChatListFilter
import ai.okou.android.testAuthenticationState
import ai.okou.android.testOrganization
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class SessionWorkspaceMemoryTest : SessionModelTestFixture() {
    @Test
    fun signOutIncompleteSignInAndReplacementDiscardWorkspaceMemory() {
        val signedIn = testAuthenticationState()
        val intervening =
            listOf(
                AuthenticationState(initialized = true),
                signedIn.copy(complete = false),
                testAuthenticationState(session = "replacement-session"),
                testAuthenticationState(user = "replacement-user"),
            )
        for (snapshot in intervening) {
            val auth = TestAuthentication(signedIn)
            check(auth, configure = { it.update = { awaitCancellation() } }) { model, _ ->
                runCurrent()
                rememberWorkspace(model)
                auth.state.value = snapshot
                runCurrent()
                auth.state.value = signedIn
                runCurrent()
                assertWorkspaceMemory(model, retained = false)
            }
        }
    }

    @Test
    fun sameSignInRetainsWorkspaceMemoryAcrossSwitchAndTransientFailure() {
        val auth = TestAuthentication()
        check(auth, configure = { it.update = { awaitCancellation() } }) { model, _ ->
            runCurrent()
            rememberWorkspace(model)
            val signedIn = auth.state.value
            auth.state.value = signedIn.copy(failed = true)
            runCurrent()
            assertEquals(SessionStage.Unavailable, model.uiState.value.stage)
            auth.state.value = testAuthenticationState(workspace = "org-b")
            runCurrent()
            assertWorkspaceMemory(model, retained = false)
            auth.state.value = signedIn
            runCurrent()
            assertWorkspaceMemory(model, retained = true)
        }
    }

    @Test
    fun workspaceDenialEvictsOnlyThatWorkspaceAndUnauthenticatedEvictsTheWholeSignIn() {
        for (failure in
            listOf(
                ApiFailure.Http(401, null, null, null),
                ApiFailure.Http(403, null, null, null),
                ApiFailure.Http(404, null, null, null),
                ApiFailure.Unauthenticated(),
            )) {
            val auth = TestAuthentication()
            var deny = false
            check(
                auth,
                configure = { resource ->
                    resource.update = { awaitCancellation() }
                    resource.verifyOrganization = {
                        if (deny && resource.identity.workspaceId == "org-a") throw failure
                        testOrganization(resource.identity.workspaceId)
                    }
                },
            ) { model, _ ->
                runCurrent()
                val other = testAuthenticationState(workspace = "org-b")
                auth.state.value = other
                runCurrent()
                rememberWorkspace(model)
                val original = testAuthenticationState()
                auth.state.value = original
                runCurrent()
                rememberWorkspace(model)

                deny = true
                auth.state.value = original.copy(membershipAccess = emptyList())
                runCurrent()
                val temporary = failure is ApiFailure.Http && failure.status == 401
                assertEquals(
                    if (temporary) SessionStage.Unavailable else SessionStage.AccessRemoved,
                    model.uiState.value.stage,
                )
                deny = false
                auth.state.value = original
                runCurrent()
                assertWorkspaceMemory(model, retained = temporary)
                auth.state.value = other
                runCurrent()
                assertWorkspaceMemory(model, retained = failure !is ApiFailure.Unauthenticated)
            }
        }
    }

    @Test
    fun authoritativeMembershipsPruneRevokedWorkspaceMemoryOnBothPreparationPaths() {
        for (useFastAccess in listOf(false, true)) {
            val auth = TestAuthentication()
            val initial = auth.state.value
            val memberships = auth.available
            check(auth, configure = { it.update = { awaitCancellation() } }) { model, _ ->
                runCurrent()
                rememberWorkspace(model)
                auth.available = memberships.filterNot { it.id == "org-a" }
                auth.state.value =
                    if (useFastAccess)
                        initial.copy(
                            membershipAccess =
                                listOf(MembershipAccess("org-a", "org:member", emptyList())),
                        )
                    else testAuthenticationState(workspace = "org-b")
                runCurrent()
                assertEquals(
                    if (useFastAccess) SessionStage.ChooseWorkspace else SessionStage.Ready,
                    model.uiState.value.stage,
                )
                auth.available = memberships
                auth.state.value = initial
                runCurrent()
                assertWorkspaceMemory(model, retained = false)
            }
        }
    }

    private fun TestScope.rememberWorkspace(model: SessionModel) {
        val ready = checkNotNull(model.uiState.value.ready)
        ready.chats.selectFilter(ChatListFilter.Muted)
        ready.preferences.selectTimezone("Asia/Tokyo")
        runCurrent()
        ready.preferences.selectTimezone("Asia/Shanghai")
        assertWorkspaceMemory(model, retained = true)
    }

    private fun assertWorkspaceMemory(model: SessionModel, retained: Boolean) {
        val ready = checkNotNull(model.uiState.value.ready)
        assertEquals(
            if (retained) ChatListFilter.Muted else ChatListFilter.Inbox,
            ready.chats.uiState.value.filter,
        )
        assertEquals(
            if (retained) "Asia/Shanghai" else "UTC",
            ready.preferences.uiState.value.timezone,
        )
    }
}
