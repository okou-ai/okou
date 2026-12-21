package ai.okou.android.chat

import ai.okou.android.BuildConfig
import ai.okou.android.TestChatComposerService
import ai.okou.android.api.ApiClient
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.SendRequestVariant1
import ai.okou.android.chat.FollowupState.*
import ai.okou.android.settings.WorkspaceBillingSummary
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConversationHandoffTest {
    private val thread = "10000000-0000-7000-8000-000000000001"
    private val authorization = "10000000-0000-7000-8000-000000000002"
    private val spend = "https://app.link.com/activity/approve/example?signature=a%2Bb_"
    private val state = "a".repeat(43)
    private val consent = "https://login.link.com/auth?scope=userinfo%3Aread&state=$state"
    private val planUrl = "https://app.okou.ai/?settings=billing&billingView=plans"
    private val spendReq = ConversationHandoff.Spend(spend, thread)
    private val consentReq = ConversationHandoff.Consent(consent, thread, state)
    private val planReq = ConversationHandoff.Plan(planUrl)

    private fun gate() = CompletableDeferred<Unit>()

    private fun http(code: Int, retryAfter: Long? = null) =
        ApiFailure.Http(code, null, null, retryAfter)

    private fun authorized(id: String = authorization) =
        HandoffResult(HandoffStatus.Authorized, authorizationId = id)

    private fun receipt(delivery: FollowupDelivery = FollowupDelivery.Sent) =
        historyWithInput(thread, authorization, delivery)

    private inner class Env(
        val scope: TestScope,
        val model: ConversationHandoffModel,
        val history: MutableStateFlow<ConversationUiState>,
        val sent: List<SendRequestVariant1>,
    ) {
        fun entry(r: ConversationHandoff) = model.state.value[r]

        fun status(r: ConversationHandoff) = entry(r)?.result?.status

        fun followup() = entry(consentReq)?.followup

        suspend fun observed() = model.observe(consentReq).first()

        fun activate(r: ConversationHandoff) {
            model.activate(r)
            scope.runCurrent()
        }

        fun deactivate(r: ConversationHandoff) {
            model.deactivate(r)
            scope.runCurrent()
        }

        fun refreshWallet() {
            model.refreshWallet()
            scope.runCurrent()
        }

        fun cont(text: String = "Please continue", settle: Boolean = false) {
            model.continueConsent(consentReq, text)
            if (settle) scope.advanceUntilIdle() else scope.runCurrent()
        }

        fun release(g: CompletableDeferred<Unit>, settle: Boolean = false) {
            g.complete(Unit)
            if (settle) scope.advanceUntilIdle() else scope.runCurrent()
        }
    }

    private fun handoffTest(
        read: suspend TestScope.(ConversationHandoff) -> HandoffResult,
        onSend: (suspend (SendRequestVariant1) -> Unit)? = null,
        onAccepted: (String) -> Unit = {},
        onPlanChanged: () -> Unit = {},
        history: MutableStateFlow<ConversationUiState> = MutableStateFlow(ConversationUiState()),
        block: suspend Env.() -> Unit,
    ) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val sent = mutableListOf<SendRequestVariant1>()
        val baseComposer = TestChatComposerService()
        val composer =
            object : ChatComposerService by baseComposer {
                override suspend fun sendInput(request: SendRequestVariant1): AcceptedInput {
                    sent += request
                    if (onSend == null) return baseComposer.sendInput(request)
                    onSend(request)
                    return AcceptedInput(thread)
                }
            }
        val store = ViewModelStore()
        val cards =
            ConversationActionCards.forTesting(emptyFlow()) {
                ConversationActionCardStores(
                    conversationHandoffs =
                        ConversationHandoffModel(
                            { read(it) },
                            composer,
                            onAccepted,
                            { throw it },
                            onPlanChanged,
                            it,
                            history,
                        ),
                )
            }
        store.put("handoffs", cards)
        val model = checkNotNull(cards.conversationHandoffs)
        try {
            Env(this, model, history, sent).block()
            if (onSend == null) assertTrue("Unexpected sendInput: $sent", sent.isEmpty())
        } finally {
            val owner = cards.viewModelScope.coroutineContext[Job]
            store.clear()
            runCurrent()
            if (owner != null) owner.join()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun classifiesOnlyTheTrustedFamiliesAndPreservesSignedLinks() {
        val context = ConversationActionContext(thread)
        fun request(url: String) =
            (classifyConversationActionUrl(url, context) as? ConversationActionBlock.Handoff)
                ?.request

        assertEquals(spendReq, request(spend))
        assertEquals(consentReq, request(consent))
        val stripe = "https://hooks.stripe.com/3d_secure_2/hosted/example"
        assertEquals(ConversationHandoff.Hosted(stripe), request(stripe))
        for (invalid in
            listOf(
                "https://hooks.stripe.com/3d_secure_2/hosted-elsewhere",
                "https://app.link.com:443/approve/example",
                "https://app.link.com.example/approve/example",
                "https://someone@app.link.com/approve/example",
                consent.replace("userinfo%3Aread", "profile"),
                consent.replace("&state=$state", "&signature=auth_"),
            )) {
            assertNull(invalid, request(invalid))
        }
        assertEquals(ConversationHandoff.Plan(planUrl), request(planUrl))
        val relativePaywall = "/?settings=billing&billingView=plans&presentationPaywallRun=$thread"
        assertEquals(
            ConversationHandoff.Plan(
                "${BuildConfig.WEB_ORIGIN}$relativePaywall",
                presentationPaywall = true,
            ),
            request(relativePaywall),
        )
        val malformedPaywall = "/?settings=billing&billingView=plans&presentationPaywallRun=invalid"
        assertEquals(
            ConversationHandoff.Plan(
                "${BuildConfig.WEB_ORIGIN}$malformedPaywall",
                presentationPaywall = false,
            ),
            request(malformedPaywall),
        )
    }

    @Test
    fun readHandoffAllowsLimitedFreeUpgradesOnlyForPresentationPaywalls() = runTest {
        val paywallReq =
            ConversationHandoff.Plan(
                "$planUrl&presentationPaywallRun=$thread",
                presentationPaywall = true,
            )
        ApiClient(
                "https://api.okou.ai/".toHttpUrl(),
                WorkspaceTokenProvider { "test-session" },
                version = "0.1.0",
            )
            .use { api ->
                for ((tier, expectedStandard, expectedPaywall) in
                    listOf(
                        Triple("limited-free-1", HandoffStatus.Unavailable, HandoffStatus.Open),
                        Triple("free", HandoffStatus.Open, HandoffStatus.Open),
                        Triple("pro", HandoffStatus.Open, HandoffStatus.Open),
                        Triple("team", HandoffStatus.Open, HandoffStatus.Open),
                    )) {
                    val summary =
                        WorkspaceBillingSummary(
                            credits = 500.0,
                            planKey = tier,
                            tier = tier,
                            restrictedBuiltInModels = tier == "limited-free-1",
                        )
                    assertEquals(
                        "standard:$tier",
                        HandoffResult(
                            expectedStandard,
                            tier = tier,
                            planKey = tier,
                            restrictedModels = summary.restrictedBuiltInModels,
                        ),
                        api.readHandoff(planReq) { summary },
                    )
                    assertEquals(
                        "paywall:$tier",
                        HandoffResult(
                            expectedPaywall,
                            tier = tier,
                            planKey = tier,
                            restrictedModels = summary.restrictedBuiltInModels,
                        ),
                        api.readHandoff(paywallReq) { summary },
                    )
                }
            }
    }

    @Test
    fun planReturnRefreshesModelEligibilityOnlyWhenBillingChanges() {
        var billing = HandoffResult(HandoffStatus.Open, tier = "free", restrictedModels = true)
        var invalidations = 0
        handoffTest({ billing }, onPlanChanged = { invalidations++ }) {
            activate(planReq)
            assertEquals(0, invalidations)
            model.deactivate(planReq)
            activate(planReq)
            assertEquals(0, invalidations)
            model.deactivate(planReq)
            billing = HandoffResult(HandoffStatus.Open, tier = "pro", restrictedModels = false)
            activate(planReq)
            assertEquals(billing, entry(planReq)?.result)
            assertEquals(1, invalidations)
        }
    }

    @Test
    fun planSnapshotsAreBoundedAndARecentlyRevisitedPlanStillDetectsBillingChanges() {
        var result = HandoffResult(HandoffStatus.Open, tier = "free")
        var invalidations = 0
        handoffTest({ result }, onPlanChanged = { invalidations++ }) {
            val plans = (1..65).map { ConversationHandoff.Plan("https://app.okou.ai/?plan=$it") }
            fun visit(plan: ConversationHandoff.Plan) {
                activate(plan)
                model.deactivate(plan)
            }
            plans.take(64).forEach(::visit)
            visit(plans.first())
            visit(plans.last())
            assertEquals(64, model.state.value.size)
            assertNull(entry(plans[1]))
            result = result.copy(tier = "pro")
            visit(plans.first())
            assertEquals(1, invalidations)
        }
    }

    @Test
    fun walletStatusReadUsesRetryAfterAndStopsAtTheSharedRetryLimit() {
        val attempts = mutableListOf<Long>()
        handoffTest({
            attempts += testScheduler.currentTime
            when (attempts.size) {
                1 -> throw http(503, 1)
                2,
                3 -> throw http(503)
                else -> HandoffResult(HandoffStatus.Pending)
            }
        }) {
            model.activate(spendReq)
            scope.advanceUntilIdle()
            assertEquals(listOf(0L, 1_000L, 4_000L), attempts)
            assertEquals(true, entry(spendReq)?.failed)
            refreshWallet()
            assertEquals(HandoffStatus.Pending, status(spendReq))
            assertEquals(4, attempts.size)
        }
    }

    @Test
    fun leavingTheCardStopsStatusRetriesUntilItIsActiveAgain() {
        var reads = 0
        handoffTest({
            if (++reads == 1) throw http(503, 5)
            HandoffResult(HandoffStatus.Pending)
        }) {
            activate(spendReq)
            assertEquals(true, entry(spendReq)?.busy)
            model.deactivate(spendReq)
            scope.advanceUntilIdle()
            assertEquals(1, reads)
            activate(spendReq)
            assertEquals(2, reads)
            assertEquals(HandoffStatus.Pending, status(spendReq))
        }
    }

    @Test
    fun consentRetriesWithSameAuthorizationIdAfterFailure() {
        var failSend = true
        handoffTest({ authorized() }, onSend = { if (failSend) throw http(503) }) {
            activate(consentReq)
            cont(settle = true)
            assertEquals(listOf(authorization), sent.map { it.clientEventId })
            assertEquals(Failed, followup())
            failSend = false
            cont()
            assertEquals(listOf(authorization, authorization), sent.map { it.clientEventId })
            assertEquals(Sent, followup())
        }
    }

    @Test
    fun consentWaitsForVerifiedStatusAndUsesTheSameInputIdentity() {
        val history = MutableStateFlow(ConversationUiState())
        var current = HandoffResult(HandoffStatus.Pending)
        handoffTest({ current }, onSend = {}, history = history) {
            activate(consentReq)
            model.continueConsent(consentReq, "Please continue")
            assertEquals(emptyList<SendRequestVariant1>(), sent)
            assertEquals(HandoffStatus.Pending, status(consentReq))

            current = authorized()
            refreshWallet()
            assertEquals(HandoffStatus.Authorized, status(consentReq))
            assertEquals(emptyList<SendRequestVariant1>(), sent)
            model.continueConsent(consentReq, "Please continue")
            cont()
            assertEquals(listOf(authorization), sent.map { it.clientEventId })
            assertEquals(listOf(authorization), sent.map { it.chatThreadSortEventId })
            assertEquals(Sent, followup())
            assertEquals(HandoffStatus.Authorized, status(consentReq))
        }
        history.value = receipt()
        handoffTest({ current }, onSend = {}, history = history) {
            activate(consentReq)
            assertEquals(Sent, observed().followup)
            assertTrue(sent.isEmpty())
        }
    }

    @Test
    fun recordedConsentSettlesContinueBeforeTheProviderIsCheckedAgain() {
        var providerReads = 0
        val accepted = mutableListOf<String>()
        handoffTest(
            {
                providerReads++
                authorized()
            },
            onSend = { error("The original follow-up was already recorded") },
            onAccepted = { accepted += it },
        ) {
            activate(consentReq)
            history.value = receipt()
            cont()
            assertEquals(Sent, observed().followup)
            assertEquals(1, providerReads)
            assertEquals(emptyList<String>(), accepted)
            assertEquals(false, entry(consentReq)?.busy)
        }
    }

    @Test
    fun passivelyRecordedConsentSkipsWalletRefreshesAndSurvivesForbiddenInFlightRead() {
        fun assertAuthorizedSent(settled: ConversationHandoffModel.Entry) {
            assertEquals(false, settled.busy)
            assertEquals(HandoffStatus.Authorized, settled.result?.status)
            assertEquals(Sent, settled.followup)
        }
        var reads = 0
        var failReads = false
        handoffTest({
            reads++
            if (failReads) throw http(403)
            authorized()
        }) {
            activate(consentReq)
            assertEquals(1, reads)
            history.value = receipt()
            failReads = true
            model.refreshWallet()
            scope.advanceUntilIdle()
            model.deactivate(consentReq)
            model.activate(consentReq)
            scope.advanceUntilIdle()
            assertEquals(1, reads)
            assertAuthorizedSent(observed())
        }

        val holdSecondRead = gate()
        var inFlightReads = 0
        handoffTest({
            if (++inFlightReads == 1) authorized()
            else {
                holdSecondRead.await()
                throw http(403)
            }
        }) {
            activate(consentReq)
            refreshWallet()
            assertEquals(2, inFlightReads)
            history.value = receipt()
            release(holdSecondRead, settle = true)
            val settled = observed()
            assertEquals(false, settled.failed)
            assertAuthorizedSent(settled)
        }
    }

    @Test
    fun refreshedAuthorizationUsesUpdatedIdOnContinue() {
        val replacement = "10000000-0000-7000-8000-000000000003"
        var currentId = authorization
        handoffTest({ authorized(currentId) }, onSend = {}) {
            activate(consentReq)
            currentId = replacement
            refreshWallet()
            assertEquals(replacement, entry(consentReq)?.result?.authorizationId)
            cont()
            assertEquals(listOf(replacement), sent.map { it.clientEventId })
            assertEquals(Sent, followup())
        }
    }

    @Test
    fun spendWaitsForServerAndStopsAfterCancellation() {
        var result = HandoffResult(HandoffStatus.Pending)
        var reads = 0
        handoffTest({
            reads++
            result
        }) {
            activate(spendReq)
            assertEquals(HandoffStatus.Pending, status(spendReq))
            result = HandoffResult(HandoffStatus.Approved)
            refreshWallet()
            assertEquals(HandoffStatus.Approved, status(spendReq))
            result = HandoffResult(HandoffStatus.Stopped)
            refreshWallet()
            refreshWallet()
            assertEquals(3, reads)
            assertEquals(HandoffStatus.Stopped, status(spendReq))
        }
    }

    @Test
    fun observeReconcilesConsentHistoryReceiptsIncludingFinalDisposition() {
        handoffTest({ authorized() }, onSend = { throw http(503) }) {
            activate(consentReq)
            cont()
            assertEquals(Failed, observed().followup)
            history.value = receipt(FollowupDelivery.Sent)
            assertEquals(Sent, observed().followup)
            history.value = receipt(FollowupDelivery.Revoked)
            assertEquals(Revoked, observed().followup)
        }
        handoffTest(
            { authorized() },
            history = MutableStateFlow(receipt(FollowupDelivery.Rejected)),
        ) {
            activate(consentReq)
            assertEquals(Rejected, observed().followup)
            // Final rejected disposition survives older Sent history evidence.
            history.value = receipt(FollowupDelivery.Sent)
            assertEquals(Rejected, observed().followup)
        }
    }

    @Test
    fun failedConsentFollowupWithRecordedReceiptPersistsRevocationAcrossHistorySwitch() {
        val sendGate = gate()
        handoffTest(
            { authorized() },
            onSend = {
                sendGate.await()
                throw http(503)
            },
        ) {
            activate(consentReq)
            cont("Continue")
            history.value = receipt(FollowupDelivery.Revoked)
            release(sendGate, settle = true)
            history.value = ConversationUiState()
            assertEquals(Revoked, followup())
            assertEquals(Revoked, observed().followup)
        }
    }

    @Test
    fun deactivateCancelsInFlightReadWithoutLeakingOrClobberingImmediateReactivation() {
        val firstStarted = gate()
        val releaseFirst = gate()
        val secondStarted = gate()
        val releaseSecond = gate()
        val planStarted = gate()
        val releasePlan = gate()
        var spendReads = 0
        var planReads = 0
        handoffTest({ req ->
            when (req) {
                is ConversationHandoff.Spend ->
                    if (++spendReads == 1) {
                        firstStarted.complete(Unit)
                        withContext(NonCancellable) {
                            releaseFirst.await()
                            throw http(503)
                        }
                    } else {
                        secondStarted.complete(Unit)
                        releaseSecond.await()
                        HandoffResult(HandoffStatus.Pending)
                    }
                is ConversationHandoff.Plan ->
                    if (++planReads == 1) HandoffResult(HandoffStatus.Open, tier = "free")
                    else {
                        planStarted.complete(Unit)
                        releasePlan.await()
                        HandoffResult(HandoffStatus.Open, tier = "pro")
                    }
                else -> HandoffResult(HandoffStatus.Open)
            }
        }) {
            // Initial read cancels and prunes cleanly; immediate reactivation is not clobbered.
            activate(spendReq)
            firstStarted.await()
            assertTrue(entry(spendReq)?.busy == true)
            deactivate(spendReq)
            assertNull(entry(spendReq))

            activate(spendReq)
            secondStarted.await()
            assertTrue(entry(spendReq)?.busy == true)
            release(releaseFirst)
            assertTrue(entry(spendReq)?.busy == true)
            assertFalse(entry(spendReq)?.failed == true)
            release(releaseSecond)
            assertEquals(HandoffResult(HandoffStatus.Pending), entry(spendReq)?.result)
            assertFalse(entry(spendReq)?.busy == true)

            // Refresh read on a retained Plan entry cancels and restores its prior snapshot.
            activate(planReq)
            assertEquals("free", entry(planReq)?.result?.tier)
            model.refreshPlans()
            scope.runCurrent()
            planStarted.await()
            assertTrue(entry(planReq)?.busy == true)
            deactivate(planReq)
            val restored = checkNotNull(entry(planReq))
            assertFalse(restored.busy)
            assertEquals("free", restored.result?.tier)
            release(releasePlan)
            assertEquals("free", entry(planReq)?.result?.tier)
        }
    }

    @Test
    fun deactivateDoesNotCancelInFlightConsentFollowupWrite() {
        val sendStarted = gate()
        val releaseSend = gate()
        handoffTest(
            { authorized() },
            onSend = {
                sendStarted.complete(Unit)
                releaseSend.await()
            },
        ) {
            activate(consentReq)
            cont("Continue")
            sendStarted.await()
            assertEquals(Sending, followup())
            deactivate(consentReq)
            assertEquals(Sending, followup())
            assertTrue(entry(consentReq)?.busy == true)
            release(releaseSend, settle = true)
            assertEquals(Sent, followup())
            assertFalse(entry(consentReq)?.busy == true)
        }
    }
}
