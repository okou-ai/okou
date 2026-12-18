package ai.okou.android.connectors

import ai.okou.android.CONNECTOR_CALENDAR
import ai.okou.android.CONNECTOR_CALENDAR_SECONDARY
import androidx.lifecycle.viewModelScope
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.TimeSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class ConnectorExternalInvalidationTest : ConnectorModelTestFixture() {
    @Test
    fun receiptInvalidatesClosedDirectoryWhenAccountsArriveFirst() =
        verifyReceiptAfterAuthorizationHostDisposes(accountsFirst = true)

    @Test
    fun receiptInvalidatesClosedDirectoryWhenDetailArrivesFirst() =
        verifyReceiptAfterAuthorizationHostDisposes(accountsFirst = false)

    private fun verifyReceiptAfterAuthorizationHostDisposes(accountsFirst: Boolean) =
        withModel(CONNECTOR_CALENDAR) { fixture, directory ->
            val calendarTarget = ConnectorTarget.Builtin(CONNECTOR_CALENDAR)
            val slackTarget = ConnectorTarget.Builtin("slack")
            directory.await { it.connected.data?.get(slackTarget) != null }
            val changes = mutableListOf<Pair<ConnectorTarget, String?>>()
            val authorization =
                ConnectorModel(
                    fixture.service,
                    authorized = { true },
                    snapshotClock = TimeSource.Monotonic,
                    onAccountChanged = { target, id ->
                        changes += target to id
                        directory.invalidateExternalChange(target, id)
                    },
                    sessionFailure = { throw it },
                )
            val authJob = authorization.viewModelScope.coroutineContext.job
            val releaseSecondReply = CountDownLatch(1)
            val releaseReceipt = CountDownLatch(1)
            try {
                if (accountsFirst) fixture.detailReplyGate = releaseSecondReply
                else fixture.accountsReplyGate = releaseSecondReply
                authorization.setOpen(true, loadBrowse = false)
                authorization.select(calendarTarget)
                if (accountsFirst) {
                    assertNull(authorization.await { it.accounts.data != null }.detail.data)
                } else {
                    assertNull(authorization.await { it.detail.data != null }.accounts.data)
                }
                releaseSecondReply.countDown()
                authorization.await { it.detail.data != null && it.accounts.data != null }
                authorization.startAuthorization(CONNECTOR_CALENDAR_SECONDARY, "oauth", emptyMap())
                authorization.await {
                    it.action?.busy == false &&
                        it.action.authorization is ConnectorAuthorization.Browser
                }
                authorization.openBrowser { true }
                fixture.reauthorizeCalendar()
                fixture.calendarReadbackReplyGate = releaseReceipt
                authorization.checkAuthorization()
                withContext(Dispatchers.IO) {
                    assertTrue(fixture.calendarReadbackStarted.await(10, TimeUnit.SECONDS))
                }
                authorization.dismissAction()
                authorization.setOpen(false)
                directory.setOpen(false)
                releaseReceipt.countDown()
                authorization.await { it.action?.result == ConnectorResult.Authorized }

                assertEquals(1, fixture.oauthStartRequests.get())
                assertEquals(listOf(calendarTarget to CONNECTOR_CALENDAR_SECONDARY), changes)
                assertNull(directory.uiState.value.selectedAccountContent)
                assertNull(directory.uiState.value.connected.data?.get(calendarTarget))
                assertNotNull(directory.uiState.value.connected.data?.get(slackTarget))

                directory.setOpen(true)
                val refreshed = directory.await {
                    it.selectedAccountContent?.any { account ->
                        account.id == CONNECTOR_CALENDAR_SECONDARY &&
                            account.status == ConnectorAccountStatus.Connected
                    } == true
                }
                assertNotNull(refreshed.selectedAccountContent)
            } finally {
                releaseSecondReply.countDown()
                releaseReceipt.countDown()
                authorization.viewModelScope.cancel()
                withContext(NonCancellable) { authJob.join() }
            }
        }

    @Test
    fun visibleExternalChangeSupersedesAnInFlightOverview() =
        withModel(CONNECTOR_CALENDAR) { fixture, directory ->
            val calendarTarget = ConnectorTarget.Builtin(CONNECTOR_CALENDAR)
            val slackTarget = ConnectorTarget.Builtin("slack")
            directory.await { it.connected.data?.get(calendarTarget) != null }
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            fixture.overviewReplyStarted = started
            fixture.overviewReplyGate = release
            try {
                directory.resume()
                withContext(Dispatchers.IO) { assertTrue(started.await(10, TimeUnit.SECONDS)) }
                fixture.reauthorizeCalendar()
                directory.invalidateExternalChange(calendarTarget, CONNECTOR_CALENDAR_SECONDARY)
            } finally {
                release.countDown()
            }
            directory.await {
                it.connected.data?.get(calendarTarget)?.accounts?.any { account ->
                    account.id == CONNECTOR_CALENDAR_SECONDARY &&
                        account.status == ConnectorAccountStatus.Connected
                } == true
            }
            assertNotNull(directory.uiState.value.connected.data?.get(slackTarget))
        }
}
