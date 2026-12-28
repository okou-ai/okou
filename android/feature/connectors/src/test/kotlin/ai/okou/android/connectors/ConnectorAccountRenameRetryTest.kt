package ai.okou.android.connectors

import ai.okou.android.*
import ai.okou.android.api.ApiFailure
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class ConnectorAccountRenameRetryTest : ConnectorModelTestFixture() {
    private val id = CONNECTOR_CALENDAR_PRIMARY

    private fun withCalendar(
        authorized: () -> Boolean = { true },
        exercise: suspend TestScope.(ConnectorApiFixture, ConnectorModel) -> Unit,
    ) =
        runTest(timeout = 15.seconds) {
            val dispatcher = StandardTestDispatcher(testScheduler)
            withMainModel(
                main = dispatcher,
                transportDispatcher = dispatcher,
                clock = testTimeSource,
                isAuthorized = authorized,
            ) { fixture, model ->
                model.setOpen(true, loadBrowse = false)
                model.select(calendarTarget)
                // Let the overview and its inspection request obtain their tokens first.
                model.uiState.first {
                    it.detail.data != null && it.accounts.data != null && it.connected.data != null
                }
                runCurrent()
                exercise(fixture, model)
            }
        }

    private fun ConnectorModel.submitDraft(editor: ConnectorRenameEditor) {
        val form =
            editor.draft.form(name = null, enabled = true, maxLength = CONNECTOR_ACCOUNT_NAME_LIMIT)
        assertTrue(form.canSave)
        submitRename(editor, form, "Account")
    }

    @Test
    fun rateLimitKeepsOnePendingSaveAndRetriesOnlyTheSubmittedName() =
        withCalendar { fixture, model ->
            val attempts = CopyOnWriteArrayList<Pair<Long, String?>>()
            fixture.renameHandler = { name ->
                attempts.add(currentTime to name)
                if (attempts.size == 1)
                    MockResponse().setResponseCode(429).setHeader("Retry-After", 9)
                else null
            }
            model.openRename(id, "Account")
            val editor = checkNotNull(model.renameEditor)
            editor.draft.input.setTextAndPlaceCursorAtEnd(" Work ")
            model.submitDraft(editor)
            runCurrent()
            assertTrue(model.uiState.value.action?.busy == true)
            editor.draft.input.setTextAndPlaceCursorAtEnd("Later")
            model.submitDraft(editor)

            val saved = model.uiState.first { it.action?.busy != true }
            assertEquals(listOf(0L to "Work", 9_000L to "Work"), attempts)
            assertEquals(ConnectorResult.Renamed, saved.action?.result)
            assertEquals("Work", saved.account(CONNECTOR_CALENDAR, id).displayName)
            assertEquals("Later", editor.draft.input.text.toString())
            assertFalse(editor.matchesSubmitted)
        }

    @Test
    fun exhaustedConnectionFailuresLeaveTheNameEditableUntilANewSave() =
        withCalendar { fixture, model ->
            val attempts = mutableListOf<Long>()
            fixture.onToken = { attempts.add(currentTime) }
            fixture.rejectConnection = true
            model.rename(id, "Work")
            val failed = model.uiState.first { it.action?.busy != true }
            assertEquals(listOf(0L, 3_000L, 6_000L), attempts)
            assertEquals(ConnectorProblem.Network, failed.action?.problem)
            assertTrue(failed.canChangeAccounts)
            assertEquals(0, fixture.renameRequests.get())

            fixture.onToken = null
            fixture.rejectConnection = false
            model.resume()
            model.uiState.first { it.accounts.startedAt == null }
            assertEquals(0, fixture.renameRequests.get())
            assertTrue(model.rename(id, "Work"))
            model.uiState.first { it.action?.result == ConnectorResult.Renamed }
            assertEquals(1, fixture.renameRequests.get())
        }

    @Test
    fun aTimeoutOrInterruptedResponseDoesNotReplayTheWrite() = withCalendar { fixture, model ->
        var attempts = 0
        fixture.onToken = {
            attempts++
            throw ApiFailure.Network(SocketTimeoutException())
        }
        assertTrue(model.rename(id, "Work"))
        val timeout = model.uiState.first { it.action?.busy != true }
        assertEquals(ConnectorProblem.Failed, timeout.action?.problem)
        assertEquals(1, attempts)

        fixture.onToken = null
        fixture.renameHandler = {
            MockResponse()
                .setBody("""{"displayName":"Work"}""")
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
        }
        assertTrue(model.rename(id, "Work"))
        val failed = model.uiState.first { it.action?.busy != true }
        assertEquals(ConnectorProblem.Failed, failed.action?.problem)
        assertEquals(1, fixture.renameRequests.get())
        assertEquals("工作日历", failed.account(CONNECTOR_CALENDAR, id).displayName)
    }

    private fun TestScope.startOfflineRename(
        fixture: ConnectorApiFixture,
        model: ConnectorModel,
    ): ConnectorRenameEditor {
        model.openRename(id, "Account")
        val editor = checkNotNull(model.renameEditor)
        editor.draft.input.setTextAndPlaceCursorAtEnd("Work")
        fixture.rejectConnection = true
        model.submitDraft(editor)
        runCurrent()
        assertTrue(model.uiState.value.action?.busy == true)
        fixture.rejectConnection = false
        return editor
    }

    private suspend fun TestScope.withRetryTokenHeld(
        fixture: ConnectorApiFixture,
        block: suspend () -> Unit,
    ) {
        val token = SuspendGate()
        fixture.onToken = token::hold
        completeOnExit(token.release) {
            advanceUntilIdle()
            assertTrue(token.started.isCompleted)
            fixture.onToken = null
            block()
        }
    }

    @Test
    fun connectionRecoveryCompletesThePendingSaveWithoutAdmittingADuplicate() =
        withCalendar { fixture, model ->
            startOfflineRename(fixture, model)
            advanceTimeBy(3_000)
            assertFalse(model.rename(id, "Later"))
            val saved = model.uiState.first { it.action?.busy != true }
            assertEquals(3_000L, currentTime)
            assertEquals(1, fixture.renameRequests.get())
            assertEquals("Work", saved.account(CONNECTOR_CALENDAR, id).displayName)
        }

    @Test
    fun reentryKeepsThePendingSaveWhenTheSameAccountIsConfirmedBeforeDispatch() =
        withCalendar { fixture, model ->
            startOfflineRename(fixture, model)
            model.pause()
            model.reopen()
            runCurrent()
            assertNull(model.uiState.value.accounts.data)
            assertTrue(model.uiState.value.action?.busy == true)

            withRetryTokenHeld(fixture) {
                model.resume()
                model.uiState.first { it.accounts.data != null }
            }
            val saved = model.uiState.first { it.action?.busy != true }
            assertEquals(ConnectorResult.Renamed, saved.action?.result)
            assertEquals("Work", saved.account(CONNECTOR_CALENDAR, id).displayName)
            assertEquals(1, fixture.renameRequests.get())
        }

    @Test
    fun cachedAccountsAloneCannotAuthorizeARetryAfterReentry() = withCalendar { fixture, model ->
        val editor = startOfflineRename(fixture, model)
        editor.draft.input.setTextAndPlaceCursorAtEnd("Later")
        model.pause()
        model.reopen()
        val failed = model.uiState.first { it.action?.busy != true }
        assertNull(failed.accounts.data)
        assertTrue(failed.selectedAccountContent.orEmpty().any { it.id == id })
        assertEquals(ConnectorProblem.Failed, failed.action?.problem)
        assertSame(editor, model.renameEditor)
        assertEquals("Later", editor.draft.input.text.toString())
        assertEquals(0, fixture.renameRequests.get())
    }

    @Test
    fun changingSelectionReleasesTheActionBeforeTheRetryDeadline() =
        withCalendar { fixture, model ->
            startOfflineRename(fixture, model)
            model.select(slackTarget)
            runCurrent()
            assertNull(model.uiState.value.action)
            assertEquals(0L, currentTime)
            model.select(calendarTarget)
            model.uiState.first { it.accounts.data != null }
            advanceUntilIdle()
            assertEquals(0, fixture.renameRequests.get())
        }

    @Test
    fun aRemovedAccountCannotBeRenamedEvenIfTheRetryIsAlreadyFetchingCredentials() =
        withCalendar { fixture, model ->
            startOfflineRename(fixture, model)
            withRetryTokenHeld(fixture) {
                fixture.removeAccount(id)
                model.invalidateTarget(calendarTarget)
                model.uiState.first {
                    it.accounts.data?.none { account -> account.id == id } == true
                }
            }
            val retired = model.uiState.first { it.action?.busy != true }
            assertNull(retired.action?.result)
            assertTrue(retired.canChangeAccounts)
            assertEquals(0, fixture.renameRequests.get())
        }

    @Test
    fun authorizationLossDuringBackoffStopsTheWrite() {
        var authorized = true
        withCalendar(authorized = { authorized }) { fixture, model ->
            startOfflineRename(fixture, model)
            authorized = false
            advanceUntilIdle()
            assertNull(model.uiState.value.action)
            assertEquals(0, fixture.renameRequests.get())
        }
    }
}
