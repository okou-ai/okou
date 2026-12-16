package ai.okou.android.chat

import ai.okou.android.TestChatComposerService
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.SendRequestVariant1
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
        withModel(read = { billing }, onPlanChanged = { invalidations++ }) { model, _ ->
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
    }

    @Test
    fun planSnapshotsAreBoundedAndARecentlyRevisitedPlanStillDetectsBillingChanges() = runTest {
        var result = HandoffResult(HandoffStatus.Open, tier = "free")
        var invalidations = 0
        withModel(read = { result }, onPlanChanged = { invalidations++ }) { model, _ ->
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
    }

    @Test
    fun walletStatusReadUsesRetryAfterAndStopsAtTheSharedRetryLimit() = runTest {
        val request = ConversationHandoff.Spend(spend, thread)
        val attempts = mutableListOf<Long>()
        withModel(
            read = {
                attempts += testScheduler.currentTime
                when (attempts.size) {
                    1 -> throw ApiFailure.Http(503, null, null, retryAfterSeconds = 1)
                    2,
                    3 -> throw ApiFailure.Http(503, null, null, null)
                    else -> HandoffResult(HandoffStatus.Pending)
                }
            },
        ) { model, _ ->
            model.activate(request)
            advanceUntilIdle()
            assertEquals(listOf(0L, 1_000L, 4_000L), attempts)
            assertEquals(true, model.state.value[request]?.failed)

            model.refreshWallet()
            runCurrent()
            assertEquals(HandoffStatus.Pending, model.state.value[request]?.result?.status)
            assertEquals(4, attempts.size)
        }
    }

    @Test
    fun leavingTheCardStopsStatusRetriesUntilItIsActiveAgain() = runTest {
        val request = ConversationHandoff.Spend(spend, thread)
        var reads = 0
        withModel(
            read = {
                if (++reads == 1) throw ApiFailure.Http(503, null, null, retryAfterSeconds = 5)
                HandoffResult(HandoffStatus.Pending)
            },
        ) { model, _ ->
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
    }

    @Test
    fun consentRetriesWithSameAuthorizationIdAfterFailure() = runTest {
        val request = ConversationHandoff.Consent(consent, thread, state)
        val sent = mutableListOf<SendRequestVariant1>()
        var failSend = true
        val composer =
            object : ChatComposerService by TestChatComposerService() {
                override suspend fun sendInput(request: SendRequestVariant1): AcceptedInput {
                    sent += request
                    if (failSend) throw ApiFailure.Http(503, null, null, null)
                    return AcceptedInput(threadId = thread)
                }
            }
        withModel(
            read = { HandoffResult(HandoffStatus.Authorized, authorizationId = authorization) },
            composer = composer,
        ) { model, _ ->
            model.activate(request)
            runCurrent()
            model.continueConsent(request, "Please continue")
            advanceUntilIdle()

            assertEquals(listOf(authorization), sent.map { it.clientEventId })
            assertEquals(FollowupState.Failed, model.state.value[request]?.followup)

            failSend = false
            model.continueConsent(request, "Please continue")
            runCurrent()
            assertEquals(listOf(authorization, authorization), sent.map { it.clientEventId })
            assertEquals(FollowupState.Sent, model.state.value[request]?.followup)
        }
    }

    @Test
    fun consentWaitsForVerifiedStatusAndUsesTheSameInputIdentity() = runTest {
        val request = ConversationHandoff.Consent(consent, thread, state)
        val sent = mutableListOf<SendRequestVariant1>()
        val history = MutableStateFlow(ConversationUiState())
        val composer =
            object : ChatComposerService by TestChatComposerService() {
                override suspend fun sendInput(request: SendRequestVariant1): AcceptedInput {
                    sent += request
                    return AcceptedInput(threadId = thread)
                }
            }
        var current = HandoffResult(HandoffStatus.Pending)
        withModel(read = { current }, composer = composer, history = history) { model, _ ->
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
            assertEquals(FollowupState.Sent, model.state.value[request]?.followup)
            assertEquals(HandoffStatus.Authorized, model.state.value[request]?.result?.status)
        }
        history.value = historyWithInput(thread, authorization, FollowupDelivery.Sent)
        withModel(read = { current }, composer = composer, history = history) { restored, _ ->
            restored.activate(request)
            runCurrent()
            assertEquals(FollowupState.Sent, restored.observe(request).first().followup)
            assertEquals(1, sent.size)
        }
    }

    @Test
    fun recordedConsentSettlesContinueBeforeTheProviderIsCheckedAgain() = runTest {
        val request = ConversationHandoff.Consent(consent, thread, state)
        val history = MutableStateFlow(ConversationUiState())
        var providerReads = 0
        val accepted = mutableListOf<String>()
        val composer =
            object : ChatComposerService by TestChatComposerService() {
                override suspend fun sendInput(request: SendRequestVariant1): Nothing =
                    error("The original follow-up was already recorded")
            }
        withModel(
            read = {
                providerReads++
                HandoffResult(HandoffStatus.Authorized, authorizationId = authorization)
            },
            composer = composer,
            onAccepted = { accepted += it },
            history = history,
        ) { model, _ ->
            model.activate(request)
            runCurrent()

            history.value = historyWithInput(thread, authorization, FollowupDelivery.Sent)
            model.continueConsent(request, "Please continue")
            runCurrent()

            assertEquals(FollowupState.Sent, model.observe(request).first().followup)
            assertEquals(1, providerReads)
            assertEquals(emptyList<String>(), accepted)
            assertEquals(false, model.state.value[request]?.busy)
        }
    }

    @Test
    fun passivelyRecordedConsentSkipsWalletRefreshesAndSurvivesForbiddenInFlightRead() = runTest {
        val request = ConversationHandoff.Consent(consent, thread, state)
        val history = MutableStateFlow(ConversationUiState())
        var reads = 0
        var failReads = false
        withModel(
            read = {
                reads++
                if (failReads) throw ApiFailure.Http(403, null, null, null)
                HandoffResult(HandoffStatus.Authorized, authorizationId = authorization)
            },
            history = history,
        ) { model, _ ->
            model.activate(request)
            runCurrent()
            assertEquals(1, reads)

            history.value = historyWithInput(thread, authorization, FollowupDelivery.Sent)
            failReads = true
            model.refreshWallet()
            advanceUntilIdle()
            model.deactivate(request)
            model.activate(request)
            advanceUntilIdle()

            val settled = model.observe(request).first()
            assertEquals(1, reads)
            assertEquals(false, settled.busy)
            assertEquals(HandoffStatus.Authorized, settled.result?.status)
            assertEquals(FollowupState.Sent, settled.followup)
        }

        val inFlightHistory = MutableStateFlow(ConversationUiState())
        val holdSecondRead = CompletableDeferred<Unit>()
        var inFlightReads = 0
        withModel(
            read = {
                if (++inFlightReads == 1) {
                    HandoffResult(HandoffStatus.Authorized, authorizationId = authorization)
                } else {
                    holdSecondRead.await()
                    throw ApiFailure.Http(403, null, null, null)
                }
            },
            history = inFlightHistory,
        ) { model, _ ->
            model.activate(request)
            runCurrent()
            model.refreshWallet()
            runCurrent()
            assertEquals(2, inFlightReads)

            inFlightHistory.value = historyWithInput(thread, authorization, FollowupDelivery.Sent)
            holdSecondRead.complete(Unit)
            advanceUntilIdle()

            val settled = model.observe(request).first()
            assertEquals(false, settled.busy)
            assertEquals(false, settled.failed)
            assertEquals(HandoffStatus.Authorized, settled.result?.status)
            assertEquals(FollowupState.Sent, settled.followup)
        }
    }

    @Test
    fun refreshedAuthorizationUsesUpdatedIdOnContinue() = runTest {
        val request = ConversationHandoff.Consent(consent, thread, state)
        val replacement = "10000000-0000-7000-8000-000000000003"
        var currentId = authorization
        val sent = mutableListOf<String?>()
        val composer =
            object : ChatComposerService by TestChatComposerService() {
                override suspend fun sendInput(request: SendRequestVariant1): AcceptedInput {
                    sent += request.clientEventId
                    return AcceptedInput(threadId = thread)
                }
            }
        withModel(
            read = { HandoffResult(HandoffStatus.Authorized, authorizationId = currentId) },
            composer = composer,
        ) { model, _ ->
            model.activate(request)
            runCurrent()

            currentId = replacement
            model.refreshWallet()
            runCurrent()
            assertEquals(replacement, model.state.value[request]?.result?.authorizationId)

            model.continueConsent(request, "Please continue")
            runCurrent()
            assertEquals(listOf(replacement), sent)
            assertEquals(FollowupState.Sent, model.state.value[request]?.followup)
        }
    }

    @Test
    fun spendWaitsForServerAndStopsAfterCancellation() = runTest {
        val request = ConversationHandoff.Spend(spend, thread)
        var result = HandoffResult(HandoffStatus.Pending)
        var reads = 0
        withModel(
            read = {
                reads++
                result
            },
        ) { model, _ ->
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

    @Test
    fun observeReconcilesConsentHistoryReceiptsIncludingFinalDisposition() = runTest {
        val request = ConversationHandoff.Consent(consent, thread, state)
        val history = MutableStateFlow(ConversationUiState())
        val failingComposer =
            object : ChatComposerService by TestChatComposerService() {
                override suspend fun sendInput(request: SendRequestVariant1): Nothing =
                    throw ApiFailure.Http(503, null, null, null)
            }
        withModel(
            read = { HandoffResult(HandoffStatus.Authorized, authorizationId = authorization) },
            composer = failingComposer,
            history = history,
        ) { model, _ ->
            model.activate(request)
            runCurrent()
            model.continueConsent(request, "Please continue")
            runCurrent()
            assertEquals(FollowupState.Failed, model.observe(request).first().followup)

            history.value = historyWithInput(thread, authorization, FollowupDelivery.Sent)
            assertEquals(FollowupState.Sent, model.observe(request).first().followup)

            history.value = historyWithInput(thread, authorization, FollowupDelivery.Revoked)
            assertEquals(FollowupState.Revoked, model.observe(request).first().followup)
        }

        history.value = historyWithInput(thread, authorization, FollowupDelivery.Rejected)
        withModel(
            read = { HandoffResult(HandoffStatus.Authorized, authorizationId = authorization) },
            history = history,
        ) { model, _ ->
            model.activate(request)
            runCurrent()
            assertEquals(FollowupState.Rejected, model.observe(request).first().followup)
            // Final rejected disposition survives older Sent history evidence.
            history.value = historyWithInput(thread, authorization, FollowupDelivery.Sent)
            assertEquals(FollowupState.Rejected, model.observe(request).first().followup)
        }
    }

    @Test
    fun observeIsolatesSiblingHandoffUpdates() = runTest {
        val spendRequest = ConversationHandoff.Spend(spend, thread)
        val planRequest =
            ConversationHandoff.Plan("https://app.okou.ai/?settings=billing&billingView=plans")
        var planTier = "free"
        withModel(
            read = { request ->
                when (request) {
                    is ConversationHandoff.Spend -> HandoffResult(HandoffStatus.Pending)
                    is ConversationHandoff.Plan ->
                        HandoffResult(HandoffStatus.Open, tier = planTier)
                    else -> HandoffResult(HandoffStatus.Open)
                }
            },
        ) { model, _ ->
            model.activate(spendRequest)
            runCurrent()
            val emissions = mutableListOf<ConversationHandoffModel.Entry>()
            val job = launch { model.observe(spendRequest).collect { emissions += it } }
            runCurrent()
            assertEquals(1, emissions.size)

            model.activate(planRequest)
            runCurrent()
            planTier = "pro"
            model.refreshPlans()
            runCurrent()

            assertEquals(1, emissions.size)
            job.cancel()
        }
    }

    @Test
    fun failedConsentFollowupWithRecordedReceiptPersistsRevocationAcrossHistorySwitch() = runTest {
        val request = ConversationHandoff.Consent(consent, thread, state)
        val history = MutableStateFlow(ConversationUiState())
        val sendGate = CompletableDeferred<Unit>()
        val composer =
            object : ChatComposerService by TestChatComposerService() {
                override suspend fun sendInput(request: SendRequestVariant1): AcceptedInput {
                    sendGate.await()
                    throw ApiFailure.Http(503, null, null, null)
                }
            }
        withModel(
            read = { HandoffResult(HandoffStatus.Authorized, authorizationId = authorization) },
            composer = composer,
            history = history,
        ) { model, _ ->
            model.activate(request)
            runCurrent()
            model.continueConsent(request, "Continue")
            runCurrent()
            history.value = historyWithInput(thread, authorization, FollowupDelivery.Revoked)
            sendGate.complete(Unit)
            advanceUntilIdle()

            history.value = ConversationUiState()
            assertEquals(FollowupState.Revoked, model.state.value[request]?.followup)
            assertEquals(FollowupState.Revoked, model.observe(request).first().followup)
        }
    }

    @Test
    fun deactivateCancelsInFlightReadWithoutLeakingOrClobberingImmediateReactivation() = runTest {
        val spendRequest = ConversationHandoff.Spend(spend, thread)
        val planRequest =
            ConversationHandoff.Plan("https://app.okou.ai/?settings=billing&billingView=plans")
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val secondStarted = CompletableDeferred<Unit>()
        val releaseSecond = CompletableDeferred<Unit>()
        val planRefreshStarted = CompletableDeferred<Unit>()
        val releasePlanRefresh = CompletableDeferred<Unit>()
        var spendReads = 0
        var planReads = 0
        withModel(
            read = { request ->
                when (request) {
                    is ConversationHandoff.Spend ->
                        when (++spendReads) {
                            1 -> {
                                firstStarted.complete(Unit)
                                withContext(NonCancellable) {
                                    releaseFirst.await()
                                    throw ApiFailure.Http(503, null, null, null)
                                }
                            }
                            else -> {
                                secondStarted.complete(Unit)
                                releaseSecond.await()
                                HandoffResult(HandoffStatus.Pending)
                            }
                        }
                    is ConversationHandoff.Plan ->
                        when (++planReads) {
                            1 -> HandoffResult(HandoffStatus.Open, tier = "free")
                            else -> {
                                planRefreshStarted.complete(Unit)
                                releasePlanRefresh.await()
                                HandoffResult(HandoffStatus.Open, tier = "pro")
                            }
                        }
                    else -> HandoffResult(HandoffStatus.Open)
                }
            },
        ) { model, _ ->
            // Initial read cancels and prunes cleanly; immediate reactivation is not clobbered.
            model.activate(spendRequest)
            runCurrent()
            firstStarted.await()
            assertTrue(model.state.value[spendRequest]?.busy == true)

            model.deactivate(spendRequest)
            runCurrent()
            assertNull(model.state.value[spendRequest])

            model.activate(spendRequest)
            runCurrent()
            secondStarted.await()
            assertTrue(model.state.value[spendRequest]?.busy == true)

            releaseFirst.complete(Unit)
            runCurrent()
            assertTrue(model.state.value[spendRequest]?.busy == true)
            assertFalse(model.state.value[spendRequest]?.failed == true)

            releaseSecond.complete(Unit)
            runCurrent()
            assertEquals(
                HandoffResult(HandoffStatus.Pending),
                model.state.value[spendRequest]?.result,
            )
            assertFalse(model.state.value[spendRequest]?.busy == true)

            // Refresh read on a retained Plan entry cancels and restores its prior snapshot.
            model.activate(planRequest)
            runCurrent()
            assertEquals("free", model.state.value[planRequest]?.result?.tier)

            model.refreshPlans()
            runCurrent()
            planRefreshStarted.await()
            assertTrue(model.state.value[planRequest]?.busy == true)

            model.deactivate(planRequest)
            runCurrent()
            val restored = checkNotNull(model.state.value[planRequest])
            assertFalse(restored.busy)
            assertEquals("free", restored.result?.tier)
            releasePlanRefresh.complete(Unit)
            runCurrent()
            assertEquals("free", model.state.value[planRequest]?.result?.tier)
        }
    }

    @Test
    fun deactivateDoesNotCancelInFlightConsentFollowupWrite() = runTest {
        val request = ConversationHandoff.Consent(consent, thread, state)
        val sendStarted = CompletableDeferred<Unit>()
        val releaseSend = CompletableDeferred<Unit>()
        val composer =
            object : ChatComposerService by TestChatComposerService() {
                override suspend fun sendInput(request: SendRequestVariant1): AcceptedInput {
                    sendStarted.complete(Unit)
                    releaseSend.await()
                    return AcceptedInput(thread)
                }
            }
        withModel(
            read = { HandoffResult(HandoffStatus.Authorized, authorizationId = authorization) },
            composer = composer,
        ) { model, _ ->
            model.activate(request)
            runCurrent()
            model.continueConsent(request, "Continue")
            runCurrent()
            sendStarted.await()
            assertEquals(FollowupState.Sending, model.state.value[request]?.followup)

            model.deactivate(request)
            runCurrent()
            assertEquals(FollowupState.Sending, model.state.value[request]?.followup)
            assertTrue(model.state.value[request]?.busy == true)

            releaseSend.complete(Unit)
            advanceUntilIdle()
            assertEquals(FollowupState.Sent, model.state.value[request]?.followup)
            assertFalse(model.state.value[request]?.busy == true)
        }
    }

    private suspend fun TestScope.withModel(
        read: suspend (ConversationHandoff) -> HandoffResult,
        composer: ChatComposerService = TestChatComposerService(),
        onAccepted: (String) -> Unit = {},
        onFailure: (ApiFailure) -> Unit = { throw it },
        onPlanChanged: () -> Unit = {},
        invalidations: Flow<ChatChanges> = emptyFlow(),
        history: StateFlow<ConversationUiState>? = null,
        block: suspend (ConversationHandoffModel, ViewModelStore) -> Unit,
    ) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        val cards =
            ConversationActionCards.forTesting(invalidations) { scope ->
                ConversationActionCardStores(
                    conversationHandoffs =
                        ConversationHandoffModel(
                            read = read,
                            composer = composer,
                            onAccepted = onAccepted,
                            onFailure = onFailure,
                            onPlanChanged = onPlanChanged,
                            scope = scope,
                            history = history,
                        ),
                )
            }
        store.put("handoffs", cards)
        val model = checkNotNull(cards.conversationHandoffs)
        try {
            block(model, store)
        } finally {
            val owner = cards.viewModelScope.coroutineContext[Job]
            store.clear()
            runCurrent()
            owner?.join()
            Dispatchers.resetMain()
        }
    }
}
