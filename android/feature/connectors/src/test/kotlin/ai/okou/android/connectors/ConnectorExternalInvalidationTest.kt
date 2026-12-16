package ai.okou.android.connectors

import ai.okou.android.CONNECTOR_CALENDAR
import ai.okou.android.CONNECTOR_CALENDAR_SECONDARY
import androidx.lifecycle.viewModelScope
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class ConnectorExternalInvalidationTest : ConnectorModelTestFixture() {
    @Test
    fun receiptInvalidatesClosedDirectoryAndPickerWhenAccountsArriveFirst() =
        verifyReceiptAfterAuthorizationHostDisposes(accountsFirst = true)

    @Test
    fun receiptInvalidatesClosedDirectoryAndPickerWhenDetailArrivesFirst() =
        verifyReceiptAfterAuthorizationHostDisposes(accountsFirst = false)

    private fun verifyReceiptAfterAuthorizationHostDisposes(accountsFirst: Boolean) =
        withModel(CONNECTOR_CALENDAR) { fixture, directory ->
            directory.await { it.connected.data?.get("slack") != null }
            val picker = directory.chatOptions
            picker.openOverview()
            picker.showAccounts(CONNECTOR_CALENDAR, opening = true)
            withTimeout(10.seconds) {
                picker.state.first { it.details[CONNECTOR_CALENDAR]?.accounts?.data != null }
            }
            val changes = mutableListOf<Pair<String, String?>>()
            val authorization =
                ConnectorModel(
                    fixture.service,
                    authorized = { true },
                    snapshotClock = TimeSource.Monotonic,
                    onAccountChanged = { slug, id ->
                        changes += slug to id
                        directory.invalidateExternalChange(slug, id)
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
                authorization.select(CONNECTOR_CALENDAR)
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
                assertEquals(listOf(CONNECTOR_CALENDAR to CONNECTOR_CALENDAR_SECONDARY), changes)
                assertNull(directory.uiState.value.selectedAccountContent)
                assertNull(directory.uiState.value.connected.data?.get(CONNECTOR_CALENDAR))
                assertNotNull(directory.uiState.value.connected.data?.get("slack"))
                assertNull(picker.state.value.details[CONNECTOR_CALENDAR])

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
            directory.await { it.connected.data?.get(CONNECTOR_CALENDAR) != null }
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            fixture.overviewReplyStarted = started
            fixture.overviewReplyGate = release
            try {
                directory.resume()
                withContext(Dispatchers.IO) { assertTrue(started.await(10, TimeUnit.SECONDS)) }
                fixture.reauthorizeCalendar()
                directory.invalidateExternalChange(CONNECTOR_CALENDAR, CONNECTOR_CALENDAR_SECONDARY)
            } finally {
                release.countDown()
            }
            directory.await {
                it.connected.data?.get(CONNECTOR_CALENDAR)?.accounts?.any { account ->
                    account.id == CONNECTOR_CALENDAR_SECONDARY &&
                        account.status == ConnectorAccountStatus.Connected
                } == true
            }
            assertNotNull(directory.uiState.value.connected.data?.get("slack"))
        }
}
