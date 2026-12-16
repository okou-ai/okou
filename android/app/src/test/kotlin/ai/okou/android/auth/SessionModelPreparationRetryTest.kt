package ai.okou.android.auth

import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.PersonalInstructions
import ai.okou.android.api.generated.UserPreferencesColorTheme
import ai.okou.android.instructions.InstructionsPhase
import ai.okou.android.testAuthenticationState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class SessionModelPreparationRetryTest : SessionModelTestFixture() {
    @Test
    fun workspaceSessionFailureEvictsApplicationScopedInstructionsMemorySnapshot() {
        val auth =
            TestAuthentication(
                testAuthenticationState()
                    .copy(
                        membershipAccess =
                            listOf(MembershipAccess("org-a", "org:member", emptyList())),
                    ),
            )
        val savedInstructions =
            PersonalInstructions(
                "org-a",
                "user-a",
                "Cached instructions",
                "2026-12-07T00:00:00Z",
                "v1",
            )
        var heldInstructions: CompletableDeferred<PersonalInstructions>? = null
        var rejectPreferenceWrite = false
        check(
            auth,
            configure = { resource ->
                resource.readInstructions = { heldInstructions?.await() ?: savedInstructions }
                resource.update = {
                    if (rejectPreferenceWrite) throw ApiFailure.Http(401, null, null, null)
                }
            },
        ) { model, _ ->
            model.foregroundChanged(true)
            runCurrent()
            val ready = checkNotNull(model.uiState.value.ready)
            ready.instructions.open()
            runCurrent()
            assertEquals("Cached instructions", ready.instructions.uiState.value.saved?.content)
            ready.instructions.closePanel()

            // A 401 on an unrelated workspace surface retires the session and evicts the
            // application-scoped PersonalInstructionsDraftStore 10-minute snapshot.
            rejectPreferenceWrite = true
            ready.preferences.selectColorTheme(UserPreferencesColorTheme.BLUE_HORIZON)
            runCurrent()
            assertEquals(SessionStage.Unavailable, model.uiState.value.stage)

            rejectPreferenceWrite = false
            val reload = CompletableDeferred<PersonalInstructions>()
            heldInstructions = reload
            model.retry(model.uiState.value.generation)
            runCurrent()
            val recovered = checkNotNull(model.uiState.value.ready)
            recovered.instructions.open()
            runCurrent()
            assertNull(recovered.instructions.uiState.value.saved)
            assertEquals(InstructionsPhase.Loading, recovered.instructions.uiState.value.phase)
            assertNotNull(recovered.instructions.uiState.value.initialReadStartedAt)

            reload.complete(
                savedInstructions.copy(content = "Reloaded instructions", version = "v2"),
            )
            runCurrent()
            assertEquals(
                "Reloaded instructions",
                recovered.instructions.uiState.value.saved?.content,
            )
        }
    }

    @Test
    fun membershipPermissionChangeAndWorkspaceLossInSameSignInEvictInstructionsSnapshot() {
        val initialAccess = MembershipAccess("org-a", "org:admin", listOf("org:instructions:read"))
        val updatedAccess = MembershipAccess("org-a", "org:member", emptyList())
        val baseState = testAuthenticationState().copy(membershipAccess = listOf(initialAccess))
        val auth = TestAuthentication(baseState)
        val savedInstructions =
            PersonalInstructions(
                "org-a",
                "user-a",
                "Admin instructions",
                "2026-12-07T00:00:00Z",
                "v1",
            )
        var heldInstructions: CompletableDeferred<PersonalInstructions>? = null
        check(
            auth,
            configure = { resource ->
                resource.readInstructions = { heldInstructions?.await() ?: savedInstructions }
            },
        ) { model, _ ->
            model.foregroundChanged(true)
            runCurrent()
            val ready = checkNotNull(model.uiState.value.ready)
            ready.instructions.open()
            runCurrent()
            assertEquals("Admin instructions", ready.instructions.uiState.value.saved?.content)
            ready.instructions.closePanel()

            // Changing membershipAccess and back within the same sign-in must not restore the
            // pre-revocation confirmed snapshot from before the intermediate permission change.
            auth.state.value = baseState.copy(membershipAccess = listOf(updatedAccess))
            runCurrent()

            val reloadAfterPermissionChange = CompletableDeferred<PersonalInstructions>()
            heldInstructions = reloadAfterPermissionChange
            auth.state.value = baseState.copy(membershipAccess = listOf(initialAccess))
            runCurrent()
            val regranted = checkNotNull(model.uiState.value.ready)
            regranted.instructions.open()
            runCurrent()
            assertNull(regranted.instructions.uiState.value.saved)
            assertEquals(InstructionsPhase.Loading, regranted.instructions.uiState.value.phase)
            reloadAfterPermissionChange.complete(
                savedInstructions.copy(content = "Refreshed after re-grant", version = "v2"),
            )
            runCurrent()
            assertEquals(
                "Refreshed after re-grant",
                regranted.instructions.uiState.value.saved?.content,
            )
            regranted.instructions.closePanel()

            // Losing active workspaceId (choosingWorkspace) in the same sign-in also evicts the
            // workspace's confirmed memory snapshot.
            val choosingSession =
                checkNotNull(baseState.session).copy(workspaceId = null, choosingWorkspace = true)
            auth.state.value = baseState.copy(complete = false, session = choosingSession)
            runCurrent()
            assertEquals(SessionStage.ChooseWorkspace, model.uiState.value.stage)

            val reloadAfterWorkspaceReturn = CompletableDeferred<PersonalInstructions>()
            heldInstructions = reloadAfterWorkspaceReturn
            auth.state.value = baseState
            runCurrent()
            val returned = checkNotNull(model.uiState.value.ready)
            returned.instructions.open()
            runCurrent()
            assertNull(returned.instructions.uiState.value.saved)
            assertEquals(InstructionsPhase.Loading, returned.instructions.uiState.value.phase)
            reloadAfterWorkspaceReturn.complete(
                savedInstructions.copy(content = "Reloaded after workspace return", version = "v3"),
            )
            runCurrent()
        }
    }
}
