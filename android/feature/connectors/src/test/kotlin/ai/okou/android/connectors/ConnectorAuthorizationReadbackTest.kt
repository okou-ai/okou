package ai.okou.android.connectors

import ai.okou.android.CONNECTOR_CALENDAR
import ai.okou.android.CONNECTOR_CALENDAR_PRIMARY
import ai.okou.android.CONNECTOR_CALENDAR_SECONDARY
import ai.okou.android.CONNECTOR_GMAIL_ACCOUNT
import ai.okou.android.CONNECTOR_SLACK_ACCOUNT
import ai.okou.android.ConnectorApiFixture
import java.util.concurrent.CountDownLatch
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class ConnectorAuthorizationReadbackTest : ConnectorModelTestFixture() {
    @Test
    fun automaticBrowserReceiptCheckHonorsThrottlingAcrossForegroundReturn() {
        val clock = TestTimeSource()
        withModel("gmail", clock = clock) { fixture, model ->
            model.startBrowserAuth(open = true)
            fixture.nextOauthCompletionRetryAfter.set(30)
            model.resume()
            model.awaitProblem(ConnectorProblem.VerificationPending)
            fixture.authorizeGmail()

            model.pause()
            clock += 20.seconds
            model.resume()
            assertFalse(checkNotNull(model.uiState.value.action).busy)
            model.pause()

            fixture.nextOauthCompletionRetryAfter.set(0)
            clock += 10.seconds
            model.resume()
            val confirmed = model.awaitAuthorized()
            assertEquals(CONNECTOR_GMAIL_ACCOUNT, confirmed.action?.target?.connectionId)
        }
    }

    @Test
    fun accountListDenialDuringVerificationClearsDirectoryAfterExit() =
        withModel(CONNECTOR_CALENDAR) { fixture, model ->
            model.prepareCalendarRepair(fixture)
            fixture.denyAccountReads = true
            model.checkAuthorization()
            model.setOpen(false)

            val settled = model.awaitProblem(ConnectorProblem.Failed)
            assertNull(settled.selectedAccountContent)
            assertNull(settled.connected.data?.get(ConnectorTarget.Builtin(CONNECTOR_CALENDAR)))
            assertNotNull(settled.connected.data?.get(ConnectorTarget.Builtin("slack")))
        }

    @Test
    fun olderReceiptKeepsThePolicyJustSaved() = withHeldAccountList { fixture, model, release ->
        val id = CONNECTOR_CALENDAR_PRIMARY
        model.memberPolicies.savePolicy(
            ConnectorTarget.Builtin(CONNECTOR_CALENDAR),
            id,
            ConnectorAccountPolicyChoice.Deny,
        )
        model.await { it.selectedPolicy(id)?.enabled == false }
        release()

        val settled = model.await { it.action?.busy == false }
        assertEquals(ConnectorResult.Authorized, settled.action?.result)
        assertEquals(false, settled.selectedPolicy(id)?.enabled)
        assertEquals(listOf(id to "deny"), fixture.policyWriteChoices)
    }

    @Test
    fun uncertainPolicyWriteDuringVerificationRechecksCommittedPolicyAgainstOriginalReceipt() =
        withHeldAccountList { fixture, model, release ->
            val id = CONNECTOR_CALENDAR_PRIMARY
            val calendarTarget = ConnectorTarget.Builtin(CONNECTOR_CALENDAR)
            val key = ConnectorAccountKey(calendarTarget, id)
            val releaseReplacement = CountDownLatch(1)
            fixture.accountsReplyGate = releaseReplacement
            try {
                fixture.losePolicyReply = true
                model.memberPolicies.savePolicy(
                    calendarTarget,
                    id,
                    ConnectorAccountPolicyChoice.Deny,
                )
                withTimeout(10.seconds) {
                    model.memberPolicies.state.first { key !in it.pendingPolicies }
                }
                assertNull(
                    model.uiState.value.connected.data
                        ?.get(calendarTarget)
                        ?.accounts
                        ?.single { it.id == id }
                        ?.policy,
                )
                fixture.losePolicyReply = false
                assertTrue(model.uiState.value.action?.busy == true)
            } finally {
                fixture.accountsReplyGate = null
                release()
                releaseReplacement.countDown()
            }

            val settled = model.await { it.action?.busy == false }
            assertEquals(ConnectorResult.Authorized, settled.action?.result)
            assertEquals(CONNECTOR_CALENDAR_SECONDARY, settled.action?.target?.connectionId)
            assertEquals(false, settled.selectedPolicy(id)?.enabled)
        }

    @Test
    fun policyWriteDenialClearsAccountPolicyTimestampWithoutAbortingInFlightDetailRead() =
        withModel(CONNECTOR_CALENDAR) { fixture, model ->
            val policies = model.memberPolicies
            assertNotNull(model.uiState.value.accounts.confirmedAt)

            fixture.rejectPolicyWrite = 403
            model.setMemberPolicy(CONNECTOR_CALENDAR_PRIMARY, ConnectorAccountPolicyChoice.Deny)
            policies.awaitPolicyFailure()
            assertNull(
                model.uiState.value.account(CONNECTOR_CALENDAR, CONNECTOR_CALENDAR_PRIMARY).policy,
            )
            assertNotNull(
                model.uiState.value
                    .account(CONNECTOR_CALENDAR, CONNECTOR_CALENDAR_SECONDARY)
                    .policy,
            )
            assertNull(model.uiState.value.accounts.confirmedAt)

            // Hold slack detail and account reads in flight while a policy write returns 403:
            // the detail read must complete uninterrupted and the account read must restart.
            val detailGate = CountDownLatch(1)
            val firstAccountsStarted = CompletableDeferred<Unit>()
            val firstAccountsGate = CountDownLatch(1)
            val restartedPolicyGate = CountDownLatch(1)
            fixture.detailReplyGate = detailGate
            fixture.onAccountListReply = {
                firstAccountsStarted.complete(Unit)
                firstAccountsGate.await()
            }
            try {
                model.select(ConnectorTarget.Builtin("slack"))
                withTimeout(10.seconds) { firstAccountsStarted.await() }
                model.await { it.detail.startedAt != null && it.accounts.startedAt != null }
                fixture.onAccountListReply = null
                fixture.denyPolicyReads = true
                fixture.policyReadReplyGate = restartedPolicyGate
                policies.savePolicy(
                    ConnectorTarget.Builtin("slack"),
                    CONNECTOR_SLACK_ACCOUNT,
                    ConnectorAccountPolicyChoice.AllowHour,
                )
                policies.awaitPolicyFailure()
            } finally {
                fixture.detailReplyGate = null
                fixture.onAccountListReply = null
                fixture.policyReadReplyGate = null
                restartedPolicyGate.countDown()
                detailGate.countDown()
                firstAccountsGate.countDown()
            }
            val loaded = model.await {
                it.detail.data?.entry?.slug == "slack" && it.accounts.data != null
            }
            assertNull(loaded.accounts.data?.single { it.id == CONNECTOR_SLACK_ACCOUNT }?.policy)
        }

    private fun ConnectorUiState.selectedPolicy(id: String) =
        selectedAccountContent?.single { it.id == id }?.policy

    private suspend fun ConnectorModel.prepareCalendarRepair(fixture: ConnectorApiFixture) {
        await { it.connected.data?.get(ConnectorTarget.Builtin("slack")) != null }
        startBrowserAuth(CONNECTOR_CALENDAR_SECONDARY, open = true)
        fixture.reauthorizeCalendar()
    }

    private fun withHeldAccountList(
        exercise: suspend (ConnectorApiFixture, ConnectorModel, release: () -> Unit) -> Unit,
    ) =
        withModel(CONNECTOR_CALENDAR) { fixture, model ->
            model.prepareCalendarRepair(fixture)
            val captured = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            fixture.onAccountListReply = {
                captured.complete(Unit)
                release.await()
            }
            try {
                model.checkAuthorization()
                withTimeout(10.seconds) { captured.await() }
                fixture.onAccountListReply = null
                model.setOpen(false)
                exercise(fixture, model, release::countDown)
            } finally {
                fixture.onAccountListReply = null
                release.countDown()
            }
        }
}
