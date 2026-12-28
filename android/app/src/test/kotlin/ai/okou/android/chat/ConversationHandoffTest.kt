package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.BuildConfig
import ai.okou.android.api.*
import ai.okou.android.api.generated.*
import ai.okou.android.chat.FollowupDelivery as Delivery
import ai.okou.android.chat.FollowupState.*
import ai.okou.android.settings.WorkspaceBillingSummary
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test

private val thread = "10000000-0000-7000-8000-000000000001"
private val spend = "https://app.link.com/activity/approve/example?signature=a%2Bb_"
private val state = "a".repeat(43)
private val consent = "https://login.link.com/auth?scope=userinfo%3Aread&state=$state"
private val planUrl = "https://app.okou.ai/?settings=billing&billingView=plans"
private val spendReq = ConversationHandoff.Spend(spend, thread)
private val consentReq = ConversationHandoff.Consent(consent, thread, state)
private val planReq = ConversationHandoff.Plan(planUrl)

class ConversationHandoffRequestTest {
    @Test
    fun classifiesOnlyTheTrustedFamiliesAndPreservesSignedLinks() {
        val context = ConversationActionContext(thread)
        fun request(url: String) =
            (classifyConversationActionUrl(url, context) as? HandoffAction)?.request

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
            )) assertNull(invalid, request(invalid))
        assertEquals(ConversationHandoff.Plan(planUrl), request(planUrl))
        val relativePaywall = "/?settings=billing&billingView=plans&presentationPaywallRun=$thread"
        val expectedValue =
            ConversationHandoff.Plan(
                "${BuildConfig.WEB_ORIGIN}$relativePaywall",
                presentationPaywall = true,
            )
        assertEquals(expectedValue, request(relativePaywall))
        val malformedPaywall = "/?settings=billing&billingView=plans&presentationPaywallRun=invalid"
        val expected = ConversationHandoff.Plan("${BuildConfig.WEB_ORIGIN}$malformedPaywall")
        assertEquals(expected, request(malformedPaywall))
    }

    @Test
    fun readHandoffAllowsLimitedFreeUpgradesOnlyForPresentationPaywalls() = runTest {
        val paywallReq =
            ConversationHandoff.Plan(
                "$planUrl&presentationPaywallRun=$thread",
                presentationPaywall = true,
            )
        val url = "https://api.okou.ai/".toHttpUrl()
        ApiClient(url, WorkspaceTokenProvider { "test-session" }, version = "0.1.0").use { api ->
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
}

@OptIn(ExperimentalCoroutinesApi::class)
class ConversationHandoffTest {
    private val authorization = "10000000-0000-7000-8000-000000000002"

    private fun gate() = CompletableDeferred<Unit>()

    private fun authorized(id: String = authorization) =
        HandoffResult(HandoffStatus.Authorized, authorizationId = id)

    private fun receipt(delivery: Delivery = Delivery.Sent) =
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

        fun activate(r: ConversationHandoff) = scope.runStep { model.activate(r) }

        fun deactivate(r: ConversationHandoff) = scope.runStep { model.deactivate(r) }

        fun refreshWallet() = scope.runStep { model.refreshWallet() }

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
        onSessionFailure: (ApiFailure) -> Unit = { throw it },
        history: MutableStateFlow<ConversationUiState> = MutableStateFlow(ConversationUiState()),
        block: suspend Env.() -> Unit,
    ) {
        val sent = mutableListOf<SendRequestVariant1>()
        val composer = TestChatComposerService { request ->
            sent += request
            if (onSend == null) error("No command backend in this fixture")
            onSend(request)
            AcceptedInput(thread)
        }
        runActionCardModelTest(
            key = "handoffs",
            build = { scope ->
                ConversationActionCardStores(
                    financialCards =
                        ApkFinancialCards(
                            conversationHandoffs =
                                ConversationHandoffModel(
                                    { read(it) },
                                    composer,
                                    onAccepted,
                                    onSessionFailure,
                                    onPlanChanged,
                                    scope,
                                    history,
                                ),
                        ),
                )
            },
        ) { cards ->
            Env(this, checkNotNull(cards.apkFinancialCards?.conversationHandoffs), history, sent)
                .block()
            if (onSend == null) assertTrue("Unexpected sendInput: $sent", sent.isEmpty())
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
                1 -> throw httpError(503, retryAfter = 1)
                2,
                3 -> throw httpError(503)
                else -> HandoffResult(HandoffStatus.Pending)
            }
        }) {
            scope.settleAfter { model.activate(spendReq) }
            assertEquals(listOf(0L, 1_000L, 4_000L), attempts)
            assertEquals(true, entry(spendReq)?.failed)
            refreshWallet()
            assertEquals(HandoffStatus.Pending, status(spendReq))
            assertEquals(4, attempts.size)
        }
    }

    @Test
    fun retryAbsorbsEarlierResyncButRunsOnceMoreForLaterSignals() {
        for (request in listOf(planReq, consentReq, spendReq)) {
            for (late in listOf(false, true)) {
                val retry = gate()
                val attempts = mutableListOf<Long>()
                handoffTest({
                    attempts += testScheduler.currentTime
                    if (attempts.size == 1) throw httpError(503)
                    if (attempts.size == 2) retry.await()
                    HandoffResult(HandoffStatus.Pending)
                }) {
                    activate(request)
                    scope.advanceAndRun(1_000)
                    model.onChatChanges(ChatChanges(resync = true))
                    scope.advanceAndRun(2_500)
                    if (late) repeat(2) { model.onChatChanges(ChatChanges(resync = true)) }
                    release(retry, settle = true)
                    val expected = if (late) listOf(0L, 3_000L, 3_500L) else listOf(0L, 3_000L)
                    assertEquals(expected, attempts)
                    assertEquals(false, entry(request)?.busy)
                }
            }
        }
    }

    @Test
    fun trailingReadAfterExhaustionSettlesOrRestoresTheCachedConsent() {
        for (leave in listOf(false, true)) {
            val cached = authorized()
            val lastRetry = gate()
            var reads = 0
            handoffTest({
                when (++reads) {
                    1 -> return@handoffTest cached
                    4 -> lastRetry.await()
                    5 -> if (leave) awaitCancellation()
                }
                throw httpError(503)
            }) {
                activate(consentReq)
                refreshWallet()
                // Queue a refresh while the last attempt of the first refresh is in flight.
                scope.advanceAndRun(6_000)
                assertEquals(4, reads)
                refreshWallet()
                release(lastRetry)
                assertEquals(5, reads)
                if (leave) deactivate(consentReq) else scope.advanceUntilIdle()
                assertEquals(
                    ConversationHandoffModel.Entry(result = cached, failed = !leave),
                    entry(consentReq),
                )
            }
        }
    }

    @Test
    fun resyncDuringRetryAfterDoesNotGrantAnotherBudget() {
        for (request in listOf(planReq, consentReq, spendReq)) {
            val attempts = mutableListOf<Long>()
            handoffTest({
                attempts += testScheduler.currentTime
                throw httpError(429, retryAfter = 9)
            }) {
                activate(request)
                scope.advanceAndRun(1_000)
                scope.settleAfter { model.onChatChanges(ChatChanges(resync = true)) }
                assertEquals(listOf(0L, 9_000L, 18_000L), attempts)
                assertEquals(true, entry(request)?.failed)
            }
        }
    }

    @Test
    fun lostAccessDropsPendingRefreshAndCachedPlanOrWalletDetails() {
        val update = ApiFailure.UpdateRequired(RequiredUpdate("1.0.0"))
        for (failure in listOf(httpError(401), httpError(403), httpError(404), update)) {
            for (request in listOf(planReq, consentReq, spendReq)) {
                val cached =
                    when (request) {
                        is ConversationHandoff.Plan ->
                            HandoffResult(HandoffStatus.Open, tier = "pro", planKey = "pro-monthly")
                        is ConversationHandoff.Consent -> authorized()
                        else -> HandoffResult(HandoffStatus.Approved)
                    }
                val held = gate()
                var reads = 0
                val reported = mutableListOf<ApiFailure>()
                handoffTest(
                    {
                        if (++reads == 1) cached
                        else {
                            held.await()
                            throw failure
                        }
                    },
                    onSessionFailure = { reported += it },
                ) {
                    activate(request)
                    assertEquals(cached, entry(request)?.result)
                    scope.runStep { model.onChatChanges(ChatChanges(resync = true)) }
                    scope.advanceAndRun(1_000)
                    model.onChatChanges(ChatChanges(resync = true))
                    release(held, settle = true)
                    assertEquals(2, reads)
                    val cleared = checkNotNull(entry(request))
                    assertFalse(cleared.busy)
                    if (failure.isWorkspaceSessionFailure()) {
                        assertNull(cleared.result)
                        assertEquals(listOf(failure), reported)
                    } else {
                        assertEquals(HandoffResult(HandoffStatus.Unavailable), cleared.result)
                        assertTrue(reported.isEmpty())
                    }
                    if (request == consentReq) cont()
                }
            }
        }
    }

    @Test
    fun leavingTheCardStopsStatusRetriesUntilItIsActiveAgain() {
        var reads = 0
        handoffTest({
            if (++reads == 1) throw httpError(503, retryAfter = 5)
            HandoffResult(HandoffStatus.Pending)
        }) {
            activate(spendReq)
            assertEquals(true, entry(spendReq)?.busy)
            scope.settleAfter { model.deactivate(spendReq) }
            assertEquals(1, reads)
            activate(spendReq)
            assertEquals(2, reads)
            assertEquals(HandoffStatus.Pending, status(spendReq))
        }
    }

    @Test
    fun consentRetriesWithSameAuthorizationIdAfterFailure() {
        var failSend = true
        handoffTest({ authorized() }, onSend = { if (failSend) throw httpError(503) }) {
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
            if (failReads) throw httpError(403)
            authorized()
        }) {
            activate(consentReq)
            assertEquals(1, reads)
            history.value = receipt()
            failReads = true
            scope.settleAfter { model.refreshWallet() }
            model.deactivate(consentReq)
            scope.settleAfter { model.activate(consentReq) }
            assertEquals(1, reads)
            assertAuthorizedSent(observed())
        }

        val holdSecondRead = gate()
        var inFlightReads = 0
        handoffTest({
            if (++inFlightReads == 1) authorized()
            else {
                holdSecondRead.await()
                throw httpError(403)
            }
        }) {
            activate(consentReq)
            refreshWallet()
            assertEquals(2, inFlightReads)
            history.value = receipt()
            release(holdSecondRead, settle = true)
            val settled = observed()
            assertFalse(settled.failed)
            assertFalse(settled.busy)
            assertEquals(Sent, settled.followup)
            assertEquals(HandoffResult(HandoffStatus.Unavailable), settled.result)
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
        handoffTest({ authorized() }, onSend = { throw httpError(503) }) {
            activate(consentReq)
            cont()
            assertEquals(Failed, observed().followup)
            history.value = receipt(Delivery.Sent)
            assertEquals(Sent, observed().followup)
            history.value = receipt(Delivery.Revoked)
            assertEquals(Revoked, observed().followup)
        }
        handoffTest({ authorized() }, history = MutableStateFlow(receipt(Delivery.Rejected))) {
            activate(consentReq)
            assertEquals(Rejected, observed().followup)
            // Final rejected disposition survives older Sent history evidence.
            history.value = receipt(Delivery.Sent)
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
                throw httpError(503)
            },
        ) {
            activate(consentReq)
            cont("Continue")
            history.value = receipt(Delivery.Revoked)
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
        val secondGate = SuspendGate()
        val planGate = SuspendGate()
        var spendReads = 0
        var planReads = 0
        handoffTest({ req ->
            when (req) {
                is ConversationHandoff.Spend ->
                    if (++spendReads == 1) {
                        firstStarted.complete(Unit)
                        withContext(NonCancellable) {
                            releaseFirst.await()
                            throw httpError(503)
                        }
                    } else {
                        secondGate.hold()
                        HandoffResult(HandoffStatus.Pending)
                    }
                is ConversationHandoff.Plan ->
                    if (++planReads == 1) HandoffResult(HandoffStatus.Open, tier = "free")
                    else {
                        planGate.hold()
                        HandoffResult(HandoffStatus.Open, tier = "pro")
                    }
                else -> HandoffResult(HandoffStatus.Open)
            }
        }) {
            completeOnExit(releaseFirst, secondGate.release, planGate.release) {
                // Initial read cancels and prunes cleanly; immediate reactivation is not clobbered.
                activate(spendReq)
                firstStarted.await()
                assertTrue(entry(spendReq)?.busy == true)
                deactivate(spendReq)
                assertNull(entry(spendReq))

                activate(spendReq)
                secondGate.started.await()
                assertTrue(entry(spendReq)?.busy == true)
                release(releaseFirst)
                assertTrue(entry(spendReq)?.busy == true)
                assertFalse(entry(spendReq)?.failed == true)
                release(secondGate.release)
                assertEquals(HandoffResult(HandoffStatus.Pending), entry(spendReq)?.result)
                assertFalse(entry(spendReq)?.busy == true)

                // Refresh read on a retained Plan entry cancels and restores its prior snapshot.
                activate(planReq)
                assertEquals("free", entry(planReq)?.result?.tier)
                scope.runStep { model.refreshPlans() }
                planGate.started.await()
                assertTrue(entry(planReq)?.busy == true)
                deactivate(planReq)
                val restored = checkNotNull(entry(planReq))
                assertFalse(restored.busy)
                assertEquals("free", restored.result?.tier)
                release(planGate.release)
                assertEquals("free", entry(planReq)?.result?.tier)
            }
        }
    }

    @Test
    fun sessionLossDuringConsentSendAlsoDropsTheQueuedStatusCheck() {
        var reads = 0
        val send = gate()
        val failure = httpError(401)
        val reported = mutableListOf<ApiFailure>()
        handoffTest(
            {
                reads++
                authorized()
            },
            onSend = {
                send.await()
                throw failure
            },
            onSessionFailure = { reported += it },
        ) {
            activate(consentReq)
            cont()
            refreshWallet()
            release(send, settle = true)
            assertEquals(1, reads)
            assertNull(entry(consentReq)?.result)
            assertEquals(listOf(failure), reported)
        }
    }

    @Test
    fun deactivateDoesNotCancelInFlightConsentFollowupWrite() {
        val sendGate = SuspendGate()
        handoffTest(
            { authorized() },
            onSend = { sendGate.hold() },
        ) {
            activate(consentReq)
            cont("Continue")
            sendGate.started.await()
            assertEquals(Sending, followup())
            deactivate(consentReq)
            assertEquals(Sending, followup())
            assertTrue(entry(consentReq)?.busy == true)
            release(sendGate.release, settle = true)
            assertEquals(Sent, followup())
            assertFalse(entry(consentReq)?.busy == true)
        }
    }
}
