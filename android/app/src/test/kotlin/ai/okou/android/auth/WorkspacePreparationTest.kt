package ai.okou.android.auth

import ai.okou.android.TestAuthentication
import ai.okou.android.api.httpError
import ai.okou.android.runStep
import ai.okou.android.testOrganization
import ai.okou.android.testPreferences
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WorkspacePreparationTest : SessionModelTestFixture() {
    @Test
    fun refreshedPermissionsAuthorizeChatsBeforeMembershipsAndOrganizationReturn() {
        val memberships = CompletableDeferred<List<WorkspaceMembership>>()
        val organization = CompletableDeferred<Unit>()
        val auth = TestAuthentication()
        auth.refreshedMembership = { MembershipAccess("org-a", "org:member", emptyList()) }
        auth.membershipsAction = { memberships.await() }
        check(
            auth,
            configure = { resource ->
                resource.verifyOrganization = {
                    organization.await()
                    testOrganization()
                }
            },
        ) { model, _ ->
            runCurrent()
            val opened = model.uiState.value.opening as OpeningWorkspace.Authorized
            assertNull(opened.organization)
            assertTrue(model.uiState.value.memberships.isEmpty())
            assertSame(opened.history, model.uiState.value.workspaceModels()?.authorizedHistory)

            runStep { organization.complete(Unit) }
            val ready = model.readyWorkspace()
            assertSame(opened.chats, ready.chats)
            assertEquals("org-a", model.uiState.value.memberships.single().id)
            runStep { memberships.complete(auth.available) }
            assertEquals(auth.available, model.uiState.value.memberships)
            assertSame(ready, model.uiState.value.ready)
        }
    }

    @Test
    fun missingPermissionsKeepChatsGatedUntilBothChecksSucceed() {
        val memberships = CompletableDeferred<List<WorkspaceMembership>>()
        val organization = CompletableDeferred<Unit>()
        val auth = TestAuthentication()
        auth.refreshedMembership = { MembershipAccess("org-a", "org:member", null) }
        auth.membershipsAction = { memberships.await() }
        check(
            auth,
            configure = { resource ->
                resource.verifyOrganization = {
                    organization.await()
                    testOrganization()
                }
            },
        ) { model, resources ->
            runCurrent()
            assertTrue(resources.isEmpty())
            runStep { memberships.complete(auth.available) }
            assertEquals("org-a", resources.single().identity.workspaceId)
            assertTrue(model.uiState.value.opening is OpeningWorkspace.CheckingAccess)
            assertNull(model.uiState.value.workspaceModels()?.authorizedHistory)
            runStep { organization.complete(Unit) }
            assertEquals("org-a", model.readyWorkspace().identity.workspaceId)
        }
    }

    @Test
    fun lateMetadataRetryCannotReplaceOrCloseTheNewPermissionScope() {
        val auth = memberAuth(listOf("old"))
        val delayed = CompletableDeferred<Unit>()
        var reads = 0
        check(
            auth,
            configure = { resource ->
                resource.loadPreferences = {
                    when (++reads) {
                        1 -> throw httpError(400)
                        2 -> withContext(NonCancellable) { delayed.await() }
                    }
                    testPreferences()
                }
            },
        ) { model, resources ->
            try {
                runCurrent()
                val failed = model.uiState.value
                assertEquals(SessionStage.Unavailable, failed.stage)
                val oldLease = checkNotNull(model.workspaceCache)
                runStep { model.retry(failed.generation) }
                assertEquals(2, reads)

                runStep {
                    auth.state.value =
                        auth.state.value.copy(
                            membershipAccess =
                                listOf(MembershipAccess("org-a", "org:member", emptyList())),
                        )
                }
                val replacement = model.readyWorkspace()
                val lease = checkNotNull(model.workspaceCache)
                assertTrue(resources.first().closed)
                assertTrue(oldLease.retired)
                assertNotEquals(failed.opening?.identity, replacement.identity)

                runStep { delayed.complete(Unit) }
                assertSame(replacement, model.uiState.value.ready)
                assertSame(lease, model.workspaceCache)
                assertFalse(lease.retired)
                assertFalse(resources.last().closed)
            } finally {
                delayed.complete(Unit)
            }
        }
    }
}
