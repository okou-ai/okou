package ai.okou.android.chat

import ai.okou.android.TestChatComposerService
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.SendRequestVariant1
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConversationHandoffTest {
    private val thread = "10000000-0000-7000-8000-000000000001"
    private val authorization = "10000000-0000-7000-8000-000000000002"
    private val spend = "https://app.link.com/activity/approve/example?signature=a%2Bb_"
    private val state = "a".repeat(43)
    private val consent = "https://login.link.com/auth?scope=userinfo%3Aread&state=$state"

    @Test
    fun classifiesOnlyTheTrustedFamiliesAndPreservesSignedLinks() {
        val context = ConversationActionContext(thread)
        fun request(url: String) =
            (classifyConversationActionUrl(url, context) as? ConversationActionBlock.Handoff)
                ?.request

        assertEquals(ConversationHandoff.Spend(spend, thread), request(spend))
        assertEquals(ConversationHandoff.Consent(consent, thread, state), request(consent))
        val stripe = "https://hooks.stripe.com/3d_secure_2/hosted/example"
        assertEquals(ConversationHandoff.Hosted(stripe), request(stripe))
        assertNull(request("https://hooks.stripe.com/3d_secure_2/hosted-elsewhere"))
        assertNull(request("https://app.link.com:443/approve/example"))
        assertNull(request("https://app.link.com.example/approve/example"))
        assertNull(request("https://someone@app.link.com/approve/example"))
        assertNull(request(consent.replace("userinfo%3Aread", "profile")))
        assertNull(request(consent.replace("&state=$state", "&signature=auth_")))
        val plan = "/?settings=billing&billingView=plans"
        assertEquals("https://app.okou.ai$plan", request("https://app.okou.ai$plan")?.url)
        assertNull(request("$plan&presentationPaywallRun=$thread"))
    }

    @Test
    fun walletInvalidationRequiresTheActiveWorkspace() {
        assertEquals(
            ChatChanges(wallet = true),
            walletChange("""{"orgId":"workspace"}""", "workspace"),
        )
        assertNull(walletChange("""{"orgId":"other"}""", "workspace"))
        assertNull(walletChange("""{"orgId":1}""", "1"))
    }

    @Test
    fun planReturnRefreshesModelEligibilityOnlyWhenBillingChanges() = runTest {
        val request =
            ConversationHandoff.Plan("https://app.okou.ai/?settings=billing&billingView=plans")
        var billing = HandoffResult(HandoffStatus.Open, tier = "free", restrictedModels = true)
        var invalidations = 0
        val model =
            ConversationHandoffModel(
                this,
                { billing },
                ChatActionContinuation(TestChatComposerService()),
                {},
                { throw it },
                { invalidations++ },
            )
        model.activate(request)
        runCurrent()
        assertEquals(0, invalidations)
        model.deactivate(request)
        model.activate(request)
        runCurrent()
        assertEquals(0, invalidations)

        model.deactivate(request)
        billing = HandoffResult(HandoffStatus.Open, tier = "pro", restrictedModels = false)
        model.activate(request)
        runCurrent()
        assertEquals(billing, model.state.value[request]?.result)
        assertEquals(1, invalidations)
    }

    @Test
    fun consentWaitsForVerifiedStatusAndUsesTheSameInputIdentity() = runTest {
        val request = ConversationHandoff.Consent(consent, thread, state)
        val sent = mutableListOf<SendRequestVariant1>()
        val composer =
            object : ChatComposerService by TestChatComposerService() {
                override suspend fun observeInput(
                    threadId: String,
                    eventId: String,
                ): InputObservation =
                    InputObservation(
                        threadId,
                        eventId,
                        if (sent.isEmpty()) null else TextDisposition.Queued,
                    )

                override suspend fun sendInput(request: SendRequestVariant1): AcceptedInput {
                    sent += request
                    return AcceptedInput(threadId = thread)
                }
            }
        var current = HandoffResult(HandoffStatus.Pending)
        val model =
            ConversationHandoffModel(
                this,
                { current },
                ChatActionContinuation(composer),
                {},
                { throw it },
                {},
            )
        model.activate(request)
        runCurrent()
        model.continueConsent(request, "Please continue")
        assertEquals(emptyList<SendRequestVariant1>(), sent)
        assertEquals(HandoffStatus.Pending, model.state.value[request]?.result?.status)

        current = HandoffResult(HandoffStatus.Authorized, authorizationId = authorization)
        model.refreshWallet()
        runCurrent()
        assertEquals(HandoffStatus.Authorized, model.state.value[request]?.result?.status)
        assertEquals(emptyList<SendRequestVariant1>(), sent)
        model.continueConsent(request, "Please continue")
        model.continueConsent(request, "Please continue")
        runCurrent()
        assertEquals(listOf(authorization), sent.map { it.clientEventId })
        assertEquals(listOf(authorization), sent.map { it.chatThreadSortEventId })
        assertEquals(HandoffStatus.Continued, model.state.value[request]?.result?.status)

        val restored =
            ConversationHandoffModel(
                this,
                { current },
                ChatActionContinuation(composer),
                {},
                { throw it },
                {},
            )
        restored.refresh(request)
        runCurrent()
        assertEquals(HandoffStatus.Continued, restored.state.value[request]?.result?.status)
        assertEquals(1, sent.size)
    }

    @Test
    fun spendWaitsForServerAndStopsAfterCancellation() = runTest {
        val request = ConversationHandoff.Spend(spend, thread)
        var result = HandoffResult(HandoffStatus.Pending)
        var reads = 0
        val model =
            ConversationHandoffModel(
                this,
                {
                    reads++
                    result
                },
                ChatActionContinuation(TestChatComposerService()),
                {},
                { throw it },
                {},
            )
        model.activate(request)
        runCurrent()
        assertEquals(HandoffStatus.Pending, model.state.value[request]?.result?.status)
        result = HandoffResult(HandoffStatus.Approved)
        model.refreshWallet()
        runCurrent()
        assertEquals(HandoffStatus.Approved, model.state.value[request]?.result?.status)
        result = HandoffResult(HandoffStatus.Stopped)
        model.refreshWallet()
        runCurrent()
        model.refreshWallet()
        runCurrent()
        assertEquals(3, reads)
        assertEquals(HandoffStatus.Stopped, model.state.value[request]?.result?.status)
    }
}
