package ai.okou.android.auth

import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.PersonalInstructions
import ai.okou.android.api.generated.UserPreferencesColorTheme
import ai.okou.android.instructions.InstructionsPhase
import ai.okou.android.testAuthenticationState
import ai.okou.android.testOrganization
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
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
    fun workspacePreparationHonorsRetryAfterWithoutAdvancingExponentialBackoff() {
        val auth =
            TestAuthentication(
                testAuthenticationState()
                    .copy(
                        membershipAccess =
                            listOf(MembershipAccess("org-a", "org:member", emptyList())),
                    ),
            )
        var attempts = 0
        check(
            auth,
            configure = { resource ->
                resource.verifyOrganization = {
                    when (++attempts) {
                        1 -> throw ApiFailure.Http(429, null, null, 7)
                        in 2..7 -> throw ApiFailure.Http(503, null, null, null)
                        else -> testOrganization(resource.identity.workspaceId)
                    }
                }
            },
        ) { model, _ ->
            model.foregroundChanged(true)
            runCurrent()
            assertEquals(1, attempts)

            // Retry-After (7s) runs without consuming the first 3s exponential backoff slot.
            val expectedWaits = listOf(7_000L, 3_000L, 3_000L, 6_000L, 12_000L, 24_000L, 48_000L)
            expectedWaits.forEachIndexed { index, wait ->
                advanceTimeBy(wait - 1)
                runCurrent()
                assertEquals(index + 1, attempts)
                advanceTimeBy(1)
                runCurrent()
                assertEquals(index + 2, attempts)
            }
            assertEquals(SessionStage.Ready, model.uiState.value.stage)
            assertNotNull(model.uiState.value.ready)
        }
    }

    @Test
    fun workspacePreparationBackgroundDuringRetryAfterWaitsForBothAndResetsBackoff() {
        val auth =
            TestAuthentication(
                testAuthenticationState()
                    .copy(
                        membershipAccess =
                            listOf(MembershipAccess("org-a", "org:member", emptyList())),
                    ),
            )
        var attempts = 0
        check(
            auth,
            configure = { resource ->
                resource.verifyOrganization = {
                    when (++attempts) {
                        1,
                        2 -> throw ApiFailure.Http(503, null, null, null)
                        3 -> throw ApiFailure.Http(429, null, null, 5)
                        4 -> throw ApiFailure.Http(503, null, null, null)
                        else -> testOrganization(resource.identity.workspaceId)
                    }
                }
            },
        ) { model, _ ->
            model.foregroundChanged(true)
            runCurrent()
            assertEquals(1, attempts)

            // Advance through two exponential failures (3s, 3s) so the next would normally be 6s.
            advanceTimeBy(3_000)
            runCurrent()
            assertEquals(2, attempts)
            advanceTimeBy(3_000)
            runCurrent()
            assertEquals(3, attempts)

            // Go background 1s into the 5s Retry-After, then return before it elapses.
            advanceTimeBy(1_000)
            runCurrent()
            model.foregroundChanged(false)
            runCurrent()
            advanceTimeBy(2_000)
            runCurrent()
            model.foregroundChanged(true)
            runCurrent()
            assertEquals(3, attempts)

            // Still honors the remaining 2s of Retry-After before attempt 4.
            advanceTimeBy(1_999)
            runCurrent()
            assertEquals(3, attempts)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(4, attempts)

            // Background transition reset exponential backoff to 3s rather than advancing to 6s.
            advanceTimeBy(2_999)
            runCurrent()
            assertEquals(4, attempts)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(5, attempts)
            assertEquals(SessionStage.Ready, model.uiState.value.stage)
        }
    }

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
}
