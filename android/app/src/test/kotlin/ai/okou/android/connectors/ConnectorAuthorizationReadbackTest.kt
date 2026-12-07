package ai.okou.android.connectors

import ai.okou.android.CONNECTOR_CALENDAR
import ai.okou.android.CONNECTOR_CALENDAR_PRIMARY
import ai.okou.android.CONNECTOR_CALENDAR_SECONDARY
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.api.generated.ConnectorAccountPolicyRequestPolicy
import ai.okou.android.chat.ComposerTarget
import java.util.concurrent.CountDownLatch
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class ConnectorAuthorizationReadbackTest : ConnectorModelTestFixture() {
    @Test
    fun accountListDenialDuringVerificationClearsBothSurfacesAfterDirectoryExit() =
        withModel(CONNECTOR_CALENDAR) { fixture, model ->
            val picker = model.chatOptions
            picker.openOverview()
            picker.showAccounts(CONNECTOR_CALENDAR, opening = true)
            withTimeout(10.seconds) {
                picker.state.first { it.details[CONNECTOR_CALENDAR]?.policies?.data != null }
            }
            model.prepareCalendarRepair(fixture)
            fixture.denyAccountReads = true
            model.checkAuthorization()
            model.setOpen(false)

            val settled = model.await {
                it.action?.problem == ConnectorProblem.Failed && !it.action.busy
            }
            assertNull(settled.selectedAccountContent)
            assertNull(settled.connected.data?.get(CONNECTOR_CALENDAR))
            assertNotNull(settled.connected.data?.get("slack"))
            assertNull(picker.state.value.details[CONNECTOR_CALENDAR]?.accounts?.data)
            assertNull(picker.state.value.details[CONNECTOR_CALENDAR]?.policies?.data)
        }

    @Test
    fun olderReceiptCannotConfirmAccountsAfterPickerLosesAccess() =
        withHeldAccountList { fixture, model, release ->
            val picker = model.chatOptions
            fixture.denyAccountReads = true
            picker.showAccounts(CONNECTOR_CALENDAR, opening = true)
            withTimeout(10.seconds) {
                picker.state.first {
                    it.details[CONNECTOR_CALENDAR]?.accounts?.failure ==
                        ConnectorReadFailure.Unavailable
                }
            }
            release()

            val settled = model.await { it.action?.busy == false }
            assertNull(settled.action?.result)
            assertNull(settled.selectedAccountContent)
            assertNotNull(settled.connected.data?.get("slack"))
        }

    @Test
    fun olderReceiptCanConfirmTheAccountWithoutRestoringDeniedPolicies() =
        withHeldAccountList { fixture, model, release ->
            val picker = model.chatOptions
            fixture.denyPolicyReads = true
            picker.showAccounts(CONNECTOR_CALENDAR, opening = true)
            withTimeout(10.seconds) {
                picker.state.first {
                    it.details[CONNECTOR_CALENDAR]?.policies?.failure ==
                        ConnectorReadFailure.Unavailable
                }
            }
            release()

            val settled = model.await { it.action?.busy == false }
            assertEquals(ConnectorResult.Authorized, settled.action?.result)
            val accounts = checkNotNull(settled.selectedAccountContent)
            assertEquals(
                ConnectorAccountStatus.Connected,
                accounts.single { it.id == CONNECTOR_CALENDAR_SECONDARY }.status,
            )
            assertTrue(accounts.all { it.policy == null })
        }

    @Test
    fun olderReceiptKeepsThePolicyThePickerJustSaved() =
        withHeldAccountList { fixture, model, release ->
            val picker = model.chatOptions
            val id = CONNECTOR_CALENDAR_PRIMARY
            picker.showAccounts(CONNECTOR_CALENDAR, opening = true)
            withTimeout(10.seconds) {
                picker.state.first {
                    it.details[CONNECTOR_CALENDAR]?.policies?.data?.get(id)?.enabled == true
                }
            }
            picker.savePolicy(
                ComposerTarget(),
                CONNECTOR_CALENDAR,
                id,
                ConnectorAccountPolicyRequestPolicy.DENY,
            )
            model.await {
                it.selectedAccountContent
                    ?.single { account -> account.id == id }
                    ?.policy
                    ?.enabled == false
            }
            release()

            val settled = model.await { it.action?.busy == false }
            assertEquals(ConnectorResult.Authorized, settled.action?.result)
            assertEquals(
                false,
                settled.selectedAccountContent?.single { it.id == id }?.policy?.enabled,
            )
            assertEquals(listOf(id to "deny"), fixture.policyWriteChoices)
        }

    @Test
    fun anUnrelatedServiceDenialKeepsTheOriginalReceiptRead() =
        withHeldAccountList { fixture, model, release ->
            val picker = model.chatOptions
            fixture.denyAccountReads = true
            picker.showAccounts("slack", opening = true)
            withTimeout(10.seconds) {
                picker.state.first {
                    it.details["slack"]?.accounts?.failure == ConnectorReadFailure.Unavailable
                }
            }
            release()

            val settled = model.await { it.action?.busy == false }
            assertEquals(ConnectorResult.Authorized, settled.action?.result)
            assertNotNull(settled.selectedAccountContent)
            assertNull(settled.connected.data?.get("slack"))
        }

    @Test
    fun uncertainPolicyWriteDuringVerificationRechecksCommittedPolicyAgainstOriginalReceipt() =
        withHeldAccountList { fixture, model, release ->
            val picker = model.chatOptions
            val id = CONNECTOR_CALENDAR_PRIMARY
            picker.showAccounts(CONNECTOR_CALENDAR, opening = true)
            withTimeout(10.seconds) {
                picker.state.first {
                    it.details[CONNECTOR_CALENDAR]?.policies?.data?.get(id)?.enabled == true
                }
            }
            val key = ConnectorAccountKey(CONNECTOR_CALENDAR, id)
            fixture.losePolicyReply = true
            picker.savePolicy(
                ComposerTarget(),
                CONNECTOR_CALENDAR,
                id,
                ConnectorAccountPolicyRequestPolicy.DENY,
            )
            withTimeout(10.seconds) {
                picker.state.first { key !in it.pendingPolicies && it.policyFailures.isNotEmpty() }
            }
            // Picker rolls back locally on the active visit, while directory overview fallback
            // drops the unconfirmed account policy so reentry never exposes stale pre-write access.
            assertEquals(
                true,
                picker.state.value.details[CONNECTOR_CALENDAR]?.policies?.data?.get(id)?.enabled,
            )
            assertNull(
                model.uiState.value.connected.data
                    ?.get(CONNECTOR_CALENDAR)
                    ?.accounts
                    ?.single { it.id == id }
                    ?.policy,
            )
            fixture.losePolicyReply = false
            picker.showAccounts(CONNECTOR_CALENDAR, opening = true)
            withTimeout(10.seconds) {
                picker.state.first {
                    it.details[CONNECTOR_CALENDAR]?.policies?.data?.get(id)?.enabled == false
                }
            }
            release()

            val settled = model.await { it.action?.busy == false }
            assertEquals(ConnectorResult.Authorized, settled.action?.result)
            assertEquals(
                false,
                settled.selectedAccountContent?.single { it.id == id }?.policy?.enabled,
            )
        }

    private suspend fun ConnectorModel.prepareCalendarRepair(fixture: ConnectorApiFixture) {
        await { it.connected.data?.get("slack") != null }
        startAuthorization(CONNECTOR_CALENDAR_SECONDARY, "oauth", emptyMap())
        await {
            it.action?.busy == false && it.action.authorization is ConnectorAuthorization.Browser
        }
        openBrowser { true }
        fixture.reauthorizeCalendar()
    }

    private fun withHeldAccountList(
        exercise: suspend (ConnectorApiFixture, ConnectorModel, release: () -> Unit) -> Unit,
    ) =
        withModel(CONNECTOR_CALENDAR) { fixture, model ->
            model.chatOptions.openOverview()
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
