package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.connectors.*
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

internal class ConversationGmailAuthorizationTest : ConnectorModelTestFixture() {
    @Test
    fun onlyTheSingleGmailOAuthMethodWithoutAFormIsEligible() {
        val oauth =
            ConnectorAuthMethod("oauth", "OAuth", grantKind = ConnectorAuthGrantKind.AuthCode)
        val entry = ConnectorEntry("gmail", "Gmail", "", null, null, null)
        val detail = ConnectorServiceDetail(entry, listOf(oauth), hasPermissions = true)
        val field = ConnectorManualField("token", "Token", required = true)
        val option =
            ConnectorStartOption("region", "Region", required = false, options = emptyList())
        val other = oauth.copy(id = "other")

        assertEquals(oauth, detail.gmailOAuthMethod())
        assertNull(detail.copy(entry = entry.copy(target = calendarTarget)).gmailOAuthMethod())
        assertNull(detail.copy(methods = listOf(oauth, other)).gmailOAuthMethod())
        for (method in
            listOf(
                other,
                oauth.copy(grantKind = ConnectorAuthGrantKind.OpenIdAuth),
                oauth.copy(manualFields = listOf(field)),
                oauth.copy(startOptions = listOf(option)),
            )) {
            assertNull(detail.copy(methods = listOf(method)).gmailOAuthMethod())
        }
    }

    @Test
    fun anUnavailableReconnectAccountCannotFallBackToTheDefault() =
        withSingleThreadMainModel { api, model ->
            api.authorizeGmail()
            api.selectDefaultAccount(CONNECTOR_GMAIL_ACCOUNT)
            val overlay = ConversationConnectorAuthorization(model, ConnectorTestOverlays)
            val result =
                withTimeout(10.seconds) { overlay.authorizeGmail(CONNECTOR_CALENDAR_PRIMARY) }
            assertEquals(GmailSignIn.Failed, result)
            assertNull(overlay.owner.value)
            assertEquals(0, api.oauthStartRequests.get())
        }

    @Test
    fun deniedAccountAccessReleasesTheSlotWithoutStartingAGrant() =
        withSingleThreadMainModel { api, model ->
            api.denyAccountReads = true
            val overlay = ConversationConnectorAuthorization(model, ConnectorTestOverlays)
            assertEquals(
                GmailSignIn.Failed,
                withTimeout(10.seconds) { overlay.authorizeGmail(null) },
            )
            assertNull(overlay.owner.value)
            assertEquals(0, api.oauthStartRequests.get())
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun cancellationAndTimeoutReleaseOnlyTheGmailSlot() = runTest {
        val main = StandardTestDispatcher(testScheduler)
        withMainModel(main, transportDispatcher = main) { api, model ->
            api.onToken = { awaitCancellation() }
            val overlay = ConversationConnectorAuthorization(model, ConnectorTestOverlays)
            val cancelled = async { overlay.authorizeGmail(null) }
            runCurrent()
            assertEquals(ConversationAuthorizationOwner.Gmail, overlay.owner.value)
            cancelled.cancelAndJoin()
            assertNull(overlay.owner.value)

            val timed = async { overlay.authorizeGmail(null) }
            advanceTimeBy(15.minutes)
            assertFalse(timed.isCompleted)
            runCurrent()
            assertTrue(timed.isCompleted)
            assertEquals(GmailSignIn.Failed, timed.await())
            assertNull(overlay.owner.value)

            val mail = ConversationAuthorizationOwner.MailDraft
            assertTrue(overlay.tryAcquire(mail, "gmail"))
            assertEquals(GmailSignIn.Failed, overlay.authorizeGmail(null))
            assertTrue(overlay.isOwnedBy(mail))
            overlay.release(mail)
            assertEquals(0, api.oauthStartRequests.get())
        }
    }

    @Test
    fun cancellingDuringStartCannotLaunchTheRetiredGrantForTheNextCard() =
        withSingleThreadMainModel { api, model ->
            val overlay = ConversationConnectorAuthorization(model, ConnectorTestOverlays)
            val start = SuspendGate()
            api.onReverify = start::hold
            withTimeout(10.seconds) {
                completeOnExit(start.release) {
                    val first = async { overlay.authorizeGmail(null) }
                    start.started.await()
                    first.cancelAndJoin()
                    assertNull(overlay.owner.value)
                    assertNull(model.uiState.value.action)
                    api.onReverify = null
                }

                val next = async { overlay.authorizeGmail(null) }
                model.await {
                    it.action?.busy == false &&
                        it.action.authorization is ConnectorAuthorization.Browser
                }
                model.dismissAction()
                assertEquals(GmailSignIn.Cancelled, next.await())
                assertEquals(1, api.oauthStartRequests.get())
            }
        }

    @Test
    fun cancellingDuringReceiptVerificationCannotAuthorizeTheNextOwner() =
        withNativeAttempt { api, id, result ->
            val receipt = SuspendGate()
            // Keep the receipt's account list read in flight while the next owner loads.
            val policyRead = "/api/connector-account-access/policies" to "gmail"
            api.chatConnectorReads.clear()
            api.onToken = {
                if (policyRead in api.chatConnectorReads)
                    withContext(NonCancellable) { receipt.hold() }
            }
            val mail = ConversationAuthorizationOwner.MailDraft
            completeOnExit(receipt.release) {
                connector.completeGoogleNativeAuthorization(id, CONNECTOR_GOOGLE_NATIVE_CODE)
                receipt.started.await()
                api.onToken = null
                result.cancelAndJoin()
                assertTrue(tryAcquire(mail, "gmail"))
                assertTrue(canDismiss)
                connector.await { it.accounts.data != null }
            }
            assertNull(connector.uiState.value.action)
            assertTrue(isOwnedBy(mail))
            release(mail)
            assertEquals(1, api.googleNativeCallbackRequests.size)
        }

    @Test
    fun providerCancellationDoesNotSubmitACode() = withNativeAttempt { api, id, result ->
        connector.cancelGoogleNativeAuthorization(id)
        assertEquals(GmailSignIn.Cancelled, result.await())
        assertTrue(api.googleNativeCallbackRequests.isEmpty())
    }

    @Test
    fun providerRefusalCannotSupplyAConnection() = withNativeAttempt { api, id, result ->
        api.googleNativeCallbackErrorMessage = "Access denied"
        connector.completeGoogleNativeAuthorization(id, CONNECTOR_GOOGLE_NATIVE_CODE)
        assertEquals(GmailSignIn.Failed, result.await())
        assertEquals(1, api.googleNativeCallbackRequests.size)
        assertEquals(0, api.oauthCompletionRequests.get())
    }

    @Test
    fun verifiedNativeReturnProvidesTheRequestedAccount() =
        withNativeAttempt(CONNECTOR_GMAIL_ACCOUNT) { api, id, result ->
            connector.completeGoogleNativeAuthorization(id, CONNECTOR_GOOGLE_NATIVE_CODE)
            assertEquals(GmailSignIn.Connected(CONNECTOR_GMAIL_ACCOUNT), result.await())
            assertEquals(1, api.googleNativeCallbackRequests.size)
        }

    @Test
    fun aReceiptForADifferentGmailAccountCannotCompleteReconnect() =
        withNativeAttempt(CONNECTOR_EXTRA_GOOGLE_ACCOUNT) { api, id, result ->
            connector.completeGoogleNativeAuthorization(id, CONNECTOR_GOOGLE_NATIVE_CODE)
            assertEquals(GmailSignIn.Failed, result.await())
            assertEquals(1, api.googleNativeCallbackRequests.size)
            assertTrue(api.oauthCompletionRequests.get() > 0)
        }

    @Test
    fun lostCallbackResponseWaitsForTheReceiptAcrossPauseAndResume() =
        withNativeAttempt { api, id, result ->
            api.loseFirstGoogleNativeCallbackReply = true
            connector.pause()
            connector.completeGoogleNativeAuthorization(id, CONNECTOR_GOOGLE_NATIVE_CODE)
            connector.awaitProblem(ConnectorProblem.VerificationPending)
            assertFalse(result.isCompleted)
            assertEquals(0, api.oauthCompletionRequests.get())
            connector.resume()
            assertEquals(GmailSignIn.Connected(CONNECTOR_GMAIL_ACCOUNT), result.await())
            assertEquals(1, api.googleNativeCallbackRequests.size)
            assertTrue(api.oauthCompletionRequests.get() > 0)
        }

    private fun withNativeAttempt(
        reconnectId: String? = null,
        verify:
            suspend ConversationConnectorAuthorization.(
                ConnectorApiFixture,
                String,
                Deferred<GmailSignIn>,
            ) -> Unit,
    ) = withSingleThreadMainModel { api, model ->
        api.enableAndroidGoogleNative = true
        if (reconnectId != null) {
            api.addAccount("gmail", reconnectId)
            api.expectedGmailReconnectId = reconnectId
        }
        val overlay = ConversationConnectorAuthorization(model, ConnectorTestOverlays)
        withTimeout(10.seconds) {
            val result = async { overlay.authorizeGmail(reconnectId) }
            val pending = model.await {
                it.action?.busy == false &&
                    it.action.authorization is ConnectorAuthorization.GoogleNative
            }
            val step = pending.action?.authorization as ConnectorAuthorization.GoogleNative
            assertTrue(model.beginGoogleNativeAuthorization(step.attemptId))
            assertFalse(model.beginGoogleNativeAuthorization(step.attemptId))
            assertEquals(GmailSignIn.Failed, overlay.authorizeGmail(null))
            assertTrue(overlay.isOwnedBy(ConversationAuthorizationOwner.Gmail))
            overlay.verify(api, step.attemptId, result)
            assertNull(overlay.owner.value)
            assertEquals(1, api.oauthStartRequests.get())
        }
    }
}
