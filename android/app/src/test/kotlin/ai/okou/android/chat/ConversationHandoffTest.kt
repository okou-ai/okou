package ai.okou.android.chat

import ai.okou.android.TestChatComposerService
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.SendRequestVariant1
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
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
    fun planSnapshotsAreBoundedAndARecentlyRevisitedPlanStillDetectsBillingChanges() = runTest {
        var result = HandoffResult(HandoffStatus.Open, tier = "free")
        var invalidations = 0
        val model =
            ConversationHandoffModel(
                this,
                { result },
                ChatActionContinuation(TestChatComposerService()),
                {},
                { throw it },
                { invalidations++ },
            )
        val plans = (1..65).map { ConversationHandoff.Plan("https://app.okou.ai/?plan=$it") }
        fun visit(plan: ConversationHandoff.Plan) {
            model.activate(plan)
            runCurrent()
            model.deactivate(plan)
        }
        plans.take(64).forEach(::visit)
        visit(plans.first())
        visit(plans.last())
        assertEquals(64, model.state.value.size)
        assertNull(model.state.value[plans[1]])
        result = result.copy(tier = "pro")
        visit(plans.first())
        assertEquals(1, invalidations)
    }

    @Test
    fun walletStatusReadUsesRetryAfterAndStopsAtTheSharedRetryLimit() = runTest {
        val request = ConversationHandoff.Spend(spend, thread)
        val attempts = mutableListOf<Long>()
        val model =
            ConversationHandoffModel(
                this,
                {
                    attempts += testScheduler.currentTime
                    when (attempts.size) {
                        1 -> throw ApiFailure.Http(503, null, null, retryAfterSeconds = 1)
                        2,
                        3 -> throw ApiFailure.Http(503, null, null, null)
                        else -> HandoffResult(HandoffStatus.Pending)
                    }
                },
                ChatActionContinuation(TestChatComposerService()),
                {},
                { throw it },
                {},
            )
        model.activate(request)
        advanceUntilIdle()
        assertEquals(listOf(0L, 1_000L, 4_000L), attempts)
        assertEquals(true, model.state.value[request]?.failed)

        model.refreshWallet()
        runCurrent()
        assertEquals(HandoffStatus.Pending, model.state.value[request]?.result?.status)
        assertEquals(4, attempts.size)
    }

    @Test
    fun leavingTheCardStopsStatusRetriesUntilItIsActiveAgain() = runTest {
        val request = ConversationHandoff.Spend(spend, thread)
        var reads = 0
        val model =
            ConversationHandoffModel(
                this,
                {
                    if (++reads == 1) throw ApiFailure.Http(503, null, null, retryAfterSeconds = 5)
                    HandoffResult(HandoffStatus.Pending)
                },
                ChatActionContinuation(TestChatComposerService()),
                {},
                { throw it },
                {},
            )
        model.activate(request)
        runCurrent()
        assertEquals(true, model.state.value[request]?.busy)
        model.deactivate(request)
        advanceUntilIdle()
        assertEquals(1, reads)

        model.activate(request)
        runCurrent()
        assertEquals(2, reads)
        assertEquals(HandoffStatus.Pending, model.state.value[request]?.result?.status)
    }

    @Test
    fun consentRechecksTransientStatusAndOnlyResendsTheOriginalInputOnContinue() = runTest {
        val request = ConversationHandoff.Consent(consent, thread, state)
        val sent = mutableListOf<SendRequestVariant1>()
        val composer =
            object : ChatComposerService by TestChatComposerService() {
                override suspend fun observeInput(threadId: String, eventId: String) =
                    InputObservation(threadId, eventId, null)

                override suspend fun sendInput(request: SendRequestVariant1): AcceptedInput {
                    sent += request
                    throw ApiFailure.Http(503, null, null, null)
                }
            }
        var reads = 0
        val model =
            ConversationHandoffModel(
                this,
                {
                    if (++reads == 2) throw ApiFailure.Http(503, null, null, retryAfterSeconds = 1)
                    HandoffResult(HandoffStatus.Authorized, authorizationId = authorization)
                },
                ChatActionContinuation(composer),
                {},
                { throw it },
                {},
            )
        model.activate(request)
        runCurrent()
        model.continueConsent(request, "Please continue")
        runCurrent()
        assertEquals(0, sent.size)
        advanceTimeBy(1_000)
        runCurrent()
        advanceUntilIdle()

        assertEquals(3, reads)
        assertEquals(listOf(authorization), sent.map { it.clientEventId })
        assertEquals(true, model.state.value[request]?.followupUnconfirmed)

        model.continueConsent(request, "Veuillez continuer")
        runCurrent()
        assertEquals(listOf(authorization, authorization), sent.map { it.clientEventId })
        assertEquals(listOf("Please continue", "Please continue"), sent.map { it.prompt })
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
        restored.activate(request)
        runCurrent()
        assertEquals(HandoffStatus.Continued, restored.state.value[request]?.result?.status)
        assertEquals(1, sent.size)
    }

    @Test
    fun recordedConsentSettlesContinueBeforeTheProviderIsCheckedAgain() = runTest {
        val request = ConversationHandoff.Consent(consent, thread, state)
        var recorded = false
        var providerReads = 0
        val accepted = mutableListOf<String>()
        val composer =
            object : ChatComposerService by TestChatComposerService() {
                override suspend fun observeInput(threadId: String, eventId: String) =
                    InputObservation(
                        threadId,
                        eventId,
                        if (recorded && eventId == authorization) TextDisposition.Consumed
                        else null,
                    )

                override suspend fun sendInput(request: SendRequestVariant1): Nothing =
                    error("The original follow-up was already recorded")
            }
        val model =
            ConversationHandoffModel(
                this,
                {
                    providerReads++
                    if (recorded) HandoffResult(HandoffStatus.Expired)
                    else HandoffResult(HandoffStatus.Authorized, authorizationId = authorization)
                },
                ChatActionContinuation(composer),
                { accepted += it },
                { throw it },
                {},
            )
        model.activate(request)
        runCurrent()

        recorded = true
        model.continueConsent(request, "Please continue")
        runCurrent()

        assertEquals(HandoffStatus.Continued, model.state.value[request]?.result?.status)
        assertEquals(listOf(thread), accepted)
        assertEquals(1, providerReads)
    }

    @Test
    fun changedAuthorizationRequiresAnotherExplicitContinue() = runTest {
        val request = ConversationHandoff.Consent(consent, thread, state)
        val replacement = "10000000-0000-7000-8000-000000000003"
        var currentId = authorization
        val sent = mutableListOf<String?>()
        val composer =
            object : ChatComposerService by TestChatComposerService() {
                override suspend fun observeInput(threadId: String, eventId: String) =
                    InputObservation(threadId, eventId, null)

                override suspend fun sendInput(request: SendRequestVariant1): AcceptedInput {
                    sent += request.clientEventId
                    return AcceptedInput(threadId = thread)
                }
            }
        val model =
            ConversationHandoffModel(
                this,
                { HandoffResult(HandoffStatus.Authorized, authorizationId = currentId) },
                ChatActionContinuation(composer),
                {},
                { throw it },
                {},
            )
        model.activate(request)
        runCurrent()

        currentId = replacement
        model.continueConsent(request, "Please continue")
        runCurrent()
        assertEquals(emptyList<String>(), sent)
        assertEquals(replacement, model.state.value[request]?.result?.authorizationId)

        model.continueConsent(request, "Please continue")
        runCurrent()
        assertEquals(listOf(replacement), sent)
        assertEquals(HandoffStatus.Continued, model.state.value[request]?.result?.status)
    }

    @Test
    fun failedReceiptReadKeepsTheSubmissionThroughReauthorizationAndExpiry() = runTest {
        val request = ConversationHandoff.Consent(consent, thread, state)
        val sent = mutableListOf<String?>()
        val accepted = mutableListOf<String>()
        var failReceipt = false
        var recorded = false
        val sessionFailure = ApiFailure.Http(401, null, null, null)
        val failures = mutableListOf<ApiFailure>()
        val composer =
            object : ChatComposerService by TestChatComposerService() {
                override suspend fun observeInput(
                    threadId: String,
                    eventId: String,
                ): InputObservation {
                    if (failReceipt) throw sessionFailure
                    return InputObservation(
                        threadId,
                        eventId,
                        if (recorded && eventId == authorization) TextDisposition.Queued else null,
                    )
                }

                override suspend fun sendInput(request: SendRequestVariant1): Nothing {
                    sent += request.clientEventId
                    failReceipt = true
                    throw ApiFailure.Http(503, null, null, null)
                }
            }
        val continuation = ChatActionContinuation(composer)
        val model =
            ConversationHandoffModel(
                this,
                { HandoffResult(HandoffStatus.Authorized, authorizationId = authorization) },
                continuation,
                { accepted += it },
                { failures += it },
                {},
            )
        model.activate(request)
        runCurrent()
        model.continueConsent(request, "Please continue")
        runCurrent()

        assertEquals(listOf(sessionFailure), failures)
        assertEquals(true, model.state.value[request]?.followupUnconfirmed)
        assertEquals(false, model.state.value[request]?.busy)
        failReceipt = false
        var restoredReads = 0
        val restored =
            ConversationHandoffModel(
                this,
                {
                    restoredReads++
                    HandoffResult(HandoffStatus.Expired)
                },
                continuation,
                { accepted += it },
                { throw it },
                {},
                recovered = model.recoveryEntries(),
            )
        restored.activate(request)
        runCurrent()
        assertEquals(HandoffStatus.Expired, restored.state.value[request]?.result?.status)
        assertEquals(listOf(authorization), sent)

        recorded = true
        restored.refreshWallet()
        runCurrent()
        assertEquals(HandoffStatus.Continued, restored.state.value[request]?.result?.status)
        assertEquals(listOf(thread), accepted)
        assertEquals(listOf(authorization), sent)
        assertEquals(1, restoredReads)
    }

    @Test
    fun retirementDuringSendKeepsItsReceiptWithoutRestartingQueuedRefreshes() = runTest {
        val request = ConversationHandoff.Consent(consent, thread, state)
        val sent = mutableListOf<String?>()
        var reads = 0
        val composer =
            object : ChatComposerService by TestChatComposerService() {
                override suspend fun observeInput(threadId: String, eventId: String) =
                    InputObservation(threadId, eventId, null)

                override suspend fun sendInput(request: SendRequestVariant1): Nothing {
                    sent += request.clientEventId
                    awaitCancellation()
                }
            }
        val model =
            ConversationHandoffModel(
                backgroundScope,
                {
                    reads++
                    HandoffResult(HandoffStatus.Authorized, authorizationId = authorization)
                },
                ChatActionContinuation(composer),
                {},
                { throw it },
                {},
            )
        model.activate(request)
        runCurrent()
        model.continueConsent(request, "Please continue")
        runCurrent()
        assertEquals(listOf(authorization), sent)

        model.refreshWallet()
        val recovered = model.recoveryEntries().getValue(request)
        backgroundScope.cancel()
        runCurrent()

        assertEquals(false, recovered.busy)
        assertEquals(true, recovered.followupUnconfirmed)
        assertEquals(authorization, recovered.result?.authorizationId)
        assertEquals(false, model.state.value[request]?.busy)
        assertEquals(2, reads)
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
