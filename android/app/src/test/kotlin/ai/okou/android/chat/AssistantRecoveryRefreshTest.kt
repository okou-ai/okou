package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.RecoveryApiFixture as RecoveryApi
import ai.okou.android.api.generated.ChatArchiveChatThreadsItemServiceTier
import ai.okou.android.api.httpError
import ai.okou.android.settings.AssistantRecoveryService
import ai.okou.android.settings.UserModelCatalog
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import com.sun.management.ThreadMXBean
import java.lang.management.ManagementFactory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class AssistantRecoveryRefreshTest : AssistantRecoveryTestFixture() {
    private fun antigravitySubscription(
        id: String,
        email: String = "$id@example.test",
        resetAt: String,
        isActive: Boolean = true,
        needsReconnect: Boolean = false,
        refreshError: String? = null,
    ): String =
        subscriptionJson(
            id,
            isActive,
            email,
            resetAt,
            needsReconnect = needsReconnect,
            refreshError = refreshError,
        )

    private fun countRecoveryReads(api: ChatListApiFixture, counter: AtomicInteger) =
        api.interceptCommand { request ->
            val path = request.requestUrl?.encodedPath.orEmpty()
            if (path == "/api/v2/models" || path == "/api/me/3rd-party-subscriptions")
                counter.incrementAndGet()
            null
        }

    private fun TestScope.revisitConversation(recovery: AssistantRecoveryModel) {
        runStep { recovery.showConversation(false) }
        recovery.showConversation(true)
    }

    private fun TestScope.cycleForeground(foreground: MutableStateFlow<Boolean>) {
        runStep { foreground.value = false }
        foreground.value = true
    }

    private fun AssistantRecoveryModel.scopeJob(): Job =
        checkNotNull(viewModelScope.coroutineContext[Job])

    @Test
    fun returningToConversationRefreshesUsageLimitAccountInPlaceWithoutClearingDisplayedData() {
        val resetA = "2026-11-18T00:00:00.000Z"
        val resetB = "2026-11-19T12:00:00.000Z"
        recoveryTest({ _, remote, _ ->
            remote.provider = "antigravity"
            remote.subscriptions =
                subscriptionsBody(
                    antigravitySubscription("google-a", resetAt = resetA),
                    antigravitySubscription("google-b", resetAt = resetB, isActive = false),
                )
        }) { f ->
            val actualAccountEmail = f.recovery.uiState.value.data?.usage?.account?.accountEmail
            assertEquals("google-a@example.test", actualAccountEmail)
            assertEquals(listOf(resetA), f.recovery.uiState.value.data?.usage?.resetTimes)

            val observed = mutableListOf<FailureRecoveryState>()
            val collector = backgroundScope.launch { f.recovery.uiState.collect { observed += it } }
            runCurrent()
            runStep { f.recovery.showConversation(false) }

            f.remote.subscriptions =
                subscriptionsBody(
                    antigravitySubscription("google-a", resetAt = resetA, isActive = false),
                    antigravitySubscription("google-b", resetAt = resetB),
                )
            f.recovery.showConversation(true)
            val updated =
                f.recovery.uiState.first {
                    it.data?.usage?.account?.accountEmail == "google-b@example.test"
                }
            collector.cancel()

            assertEquals(ChatReadPhase.Ready, updated.phase)
            assertEquals(listOf(resetB), updated.data?.usage?.resetTimes)
            assertTrue(observed.all { it.phase == ChatReadPhase.Ready && it.data != null })
        }
    }

    @Test
    fun foregroundReturnRefreshesAfterExternalReconnectAndTransientFailureRetainsDisplayedData() {
        val foreground = MutableStateFlow(true)
        val resetAt = "2026-11-20T06:00:00.000Z"
        val email = "google-reconnected@example.test"
        recoveryTest(
            retryWhenActive = foreground,
            before = { _, remote, _ ->
                remote.provider = "antigravity"
                remote.subscriptions =
                    subscriptionsBody(
                        antigravitySubscription(
                            "google-a",
                            email,
                            resetAt,
                            needsReconnect = true,
                            refreshError = "TOKEN_REFRESH_FAILED",
                        ),
                    )
            },
        ) { f ->
            assertNull(f.recovery.uiState.value.data?.usage?.account)

            runStep { foreground.value = false }
            f.remote.subscriptions =
                subscriptionsBody(antigravitySubscription("google-a", email, resetAt))
            foreground.value = true
            val reconnected =
                f.recovery.uiState.first { it.data?.usage?.account?.accountEmail == email }
            assertEquals(listOf(resetAt), reconnected.data?.usage?.resetTimes)

            // A transient 503 during in-place refresh exhausts three reads and preserves the
            // previously displayed data.
            val transientReads = AtomicInteger()
            val deniedReads = AtomicInteger()
            f.api.interceptCommand { request ->
                val path = request.requestUrl?.encodedPath.orEmpty()
                if (path == "/api/v2/models" || path == "/api/me/3rd-party-subscriptions") {
                    when (f.remote.readStatus) {
                        503 -> transientReads.incrementAndGet()
                        403 -> deniedReads.incrementAndGet()
                    }
                }
                null
            }
            runStep { foreground.value = false }
            val scopeJob = f.recovery.scopeJob()
            val baselineJobs = scopeJob.children.toSet()
            f.remote.readStatus = 503
            runStep { foreground.value = true }
            val transientJob = (scopeJob.children.toSet() - baselineJobs).single()
            transientJob.join()
            assertEquals(3, transientReads.get())
            assertEquals(ChatReadPhase.Ready, f.recovery.uiState.value.phase)
            assertEquals(email, f.recovery.uiState.value.data?.usage?.account?.accountEmail)

            // A 403 during in-place refresh clears stale details without retrying or retiring the
            // session, and a later 200 restores them.
            runStep { foreground.value = false }
            f.composer.edit(target, "Keep foreground draft")
            f.remote.readStatus = 403
            foreground.value = true
            val denied = f.recovery.uiState.first { it.phase == ChatReadPhase.Failed }
            advanceUntilIdle()
            assertNull(denied.data)
            assertEquals(1, deniedReads.get())
            assertEquals(HistoryPhase.Ready, f.history.uiState.value.phase)
            assertNotNull(f.history.uiState.value.transcript)
            assertEquals("Keep foreground draft", f.composer.uiState.value.entry(target).text)
            assertTrue(f.auth.get())
            assertTrue(f.remote.inputs.isEmpty())
            assertTrue(f.remote.resets.isEmpty())

            runStep { foreground.value = false }
            f.remote.readStatus = 200
            foreground.value = true
            val restored = f.recovery.uiState.first { it.phase == ChatReadPhase.Ready }
            assertEquals(email, restored.data?.usage?.account?.accountEmail)
            assertEquals(listOf(resetAt), restored.data?.usage?.resetTimes)

            // A 401 during in-place refresh still retires the workspace session.
            f.remote.readStatus = 401
            cycleForeground(foreground)
            f.retired.await()
            assertFalse(f.auth.get())
        }
    }

    @Test
    fun returningToConversationRechecksReplacementModelEligibilityInPlace() =
        recoveryTest({ _, remote, _ ->
            remote.set(
                RecoveryApi.input(selectedModel = "previous-model"),
                RecoveryApi.failure("provider_model_restricted"),
            )
        }) { f ->
            val displayed = f.recovery.uiState.value
            assertTrue(checkNotNull(displayed.data).canSend)
            runStep { f.recovery.showConversation(false) }

            withGate(
                install = { entered, release ->
                    f.api.interceptCommandPath("/api/v2/models") {
                        entered.complete(Unit)
                        check(release.await(10, TimeUnit.SECONDS))
                        """{"preference":{"selectedModel":null,"serviceTier":null,"modelSettings":{}},"models":[{"id":"gpt-recovery","name":"Recovery model","shortName":"Recovery model","provider":"codex","availability":"reconnect_required"}]}"""
                            .toJsonResponse()
                    }
                },
            ) { entered, release ->
                f.recovery.showConversation(true)
                entered.await()
                assertEquals(displayed, f.recovery.uiState.value)

                release.countDown()
                val refreshed = f.recovery.uiState.first { it.data?.canSend == false }
                assertEquals(ChatReadPhase.Ready, refreshed.phase)
                assertEquals(displayed.selection, refreshed.selection)
                assertTrue(checkNotNull(refreshed.data).classification.canChangeModel)
            }
        }

    @Test
    fun continueClearsHistoryOnlyWhenTheChatReadIsDenied() = runTest {
        for (denyChat in listOf(false, true)) withRecovery { f ->
            val rejected = AtomicBoolean()
            fun deny() =
                errorResponse("FORBIDDEN", "Access denied", 403).also { rejected.set(true) }
            if (denyChat) f.api.historyRows = { deny() }
            else f.api.interceptCommandPath("/api/me/3rd-party-subscriptions") { deny() }
            f.composer.edit(target, "Keep draft on denial")
            f.composer.recover(target, RecoveryApi.FAILURE)
            f.idle()
            assertAllTrue(rejected.get(), f.remote.inputs.isEmpty(), f.remote.resets.isEmpty())
            assertTrue(f.auth.get())
            val expected = if (denyChat) HistoryPhase.Missing else HistoryPhase.Ready
            assertEquals(expected, f.history.uiState.value.phase)
            assertEquals(denyChat, f.history.uiState.value.transcript == null)
            assertEquals("Keep draft on denial", f.composer.uiState.value.entry(target).text)
        }
    }

    @Test
    fun inPlaceRefreshDoesNotAbortInFlightRecoverOperation() = recoveryTest { f ->
        withGate(
            install = { entered, release ->
                f.api.interceptCommandPath("/api/chat/events", method = "POST") {
                    if (entered.complete(Unit)) release.await()
                    null
                }
            },
        ) { entered, release ->
            assertEquals(
                2L,
                f.recovery.uiState.value.data?.usage?.account?.subscriptionResetCredits,
            )
            val initialGeneration = f.recovery.generation
            f.composer.recover(target, RecoveryApi.FAILURE)
            entered.await()

            f.remote.credits = 1
            revisitConversation(f.recovery)
            val refreshedMidRecover =
                f.recovery.uiState.first { it.data?.usage?.account?.subscriptionResetCredits == 1L }
            assertEquals(ChatReadPhase.Ready, refreshedMidRecover.phase)
            assertEquals(initialGeneration, f.recovery.generation)

            release.countDown()
            f.idle()
            assertEquals(1, f.remote.inputs.size)
            assertEquals(
                1L,
                f.recovery.uiState.value.data?.usage?.account?.subscriptionResetCredits,
            )
        }
    }

    @Test
    fun staticFailureCardsSkipNetworkReadsWhenConversationBecomesActiveAgain() {
        val foreground = MutableStateFlow(true)
        val recoveryReads = AtomicInteger()
        recoveryTest(
            retryWhenActive = foreground,
            before = { api, remote, _ ->
                remote.set(RecoveryApi.input(), RecoveryApi.failure("reconnect_required"))
                countRecoveryReads(api, recoveryReads)
            },
        ) { f ->
            assertEquals(FailureKind.Settings, f.recovery.uiState.value.data?.classification?.kind)
            assertEquals(0, recoveryReads.get())

            settleAfter { revisitConversation(f.recovery) }
            settleAfter { cycleForeground(foreground) }
            assertEquals(0, recoveryReads.get())

            // Static Retryable failure cards also avoid redundant reads on revisit.
            val retryableRun = "dddddddd-dddd-4ddd-8ddd-dddddddddddd"
            f.remote.set(
                RecoveryApi.input(1),
                RecoveryApi.failure("reconnect_required"),
                RecoveryApi.input(3, run = retryableRun),
                RecoveryApi.failure(
                    "provider_server_error",
                    seq = 4,
                    id = "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee",
                    run = retryableRun,
                ),
            )
            f.refresh()
            f.recovery.uiState.first {
                it.phase == ChatReadPhase.Ready &&
                    it.data?.classification?.kind == FailureKind.Retryable
            }
            val readsAfterInitial = recoveryReads.get()
            assertTrue(readsAfterInitial > 0)

            settleAfter { revisitConversation(f.recovery) }
            assertEquals(readsAfterInitial, recoveryReads.get())
        }
    }

    @Test
    fun hidingOrBackgroundingCancelsInFlightReadAndSkipsReadsUntilActiveAgain() {
        val foreground = MutableStateFlow(true)
        val recoveryReads = AtomicInteger()
        recoveryTest(
            retryWhenActive = foreground,
            before = { api, remote, _ ->
                remote.provider = "antigravity"
                remote.subscriptions =
                    subscriptionsBody(
                        antigravitySubscription("google-a", resetAt = "2026-11-18T00:00:00.000Z"),
                    )
                countRecoveryReads(api, recoveryReads)
            },
        ) { f ->
            val actualAccountEmail = f.recovery.uiState.value.data?.usage?.account?.accountEmail
            assertEquals("google-a@example.test", actualAccountEmail)
            val initialReads = recoveryReads.get()

            // Hide conversation, then swap the failure while hidden: zero recovery reads while
            // hidden.
            runStep { f.recovery.showConversation(false) }
            val secondRun = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
            f.remote.set(
                RecoveryApi.input(1),
                RecoveryApi.failure("usage_limit"),
                RecoveryApi.input(3, run = secondRun),
                RecoveryApi.failure(
                    "usage_limit",
                    seq = 4,
                    id = "cccccccc-cccc-4ccc-8ccc-cccccccccccc",
                    run = secondRun,
                ),
            )
            settleAfter { f.refresh() }
            assertEquals(initialReads, recoveryReads.get())
            assertEquals(ChatReadPhase.Loading, f.recovery.uiState.value.phase)
            assertNull(f.recovery.uiState.value.data)

            // Showing the conversation again resumes loading the deferred selection.
            f.recovery.showConversation(true)
            f.recovery.uiState.first {
                it.phase == ChatReadPhase.Ready &&
                    it.selection?.failureId == "cccccccc-cccc-4ccc-8ccc-cccccccccccc"
            }
            assertTrue(recoveryReads.get() > initialReads)

            // Backgrounding cancels an in-flight refresh read and skips updates until foreground.
            val previous = f.api.commandResponse
            withGate(
                install = { entered, release ->
                    f.api.interceptCommandPath("/api/me/3rd-party-subscriptions") {
                        entered.complete(Unit)
                        release.await(5, TimeUnit.SECONDS)
                        null
                    }
                },
            ) { entered, release ->
                f.remote.subscriptions =
                    subscriptionsBody(
                        antigravitySubscription("google-b", resetAt = "2026-11-19T00:00:00.000Z"),
                    )
                revisitConversation(f.recovery)
                entered.await()

                runStep { foreground.value = false }
                settleAfter { release.countDown() }
                // Cancelled refresh must not publish google-b while backgrounded.
                val actual = f.recovery.uiState.value.data?.usage?.account?.accountEmail
                assertEquals("google-a@example.test", actual)

                // Returning to foreground refreshes cleanly.
                f.api.commandResponse = previous
                foreground.value = true
                val updated =
                    f.recovery.uiState.first {
                        it.data?.usage?.account?.accountEmail == "google-b@example.test"
                    }
                assertEquals(ChatReadPhase.Ready, updated.phase)
            }
        }
    }

    @Test
    fun startingBackgroundedDefersRecoveryReadsUntilForegroundAndAllowsValidation() {
        val foreground = MutableStateFlow(false)
        val recoveryReads = AtomicInteger()
        recoveryTest(
            retryWhenActive = foreground,
            waitForRecovery = false,
            before = { api, _, _ -> countRecoveryReads(api, recoveryReads) },
        ) { f ->
            advanceUntilIdle()
            assertEquals(0, recoveryReads.get())
            assertEquals(ChatReadPhase.Loading, f.recovery.uiState.value.phase)
            assertNull(f.recovery.uiState.value.data)

            // Write-time validation remains unaffected by background gating.
            val validated = f.recovery.validate(checkNotNull(f.recovery.selection()))
            assertEquals(RecoveryApi.FAILURE, validated.failure.id)
            assertTrue(recoveryReads.get() > 0)

            // Foregrounding completes the deferred read cleanly.
            foreground.value = true
            val ready = f.recovery.uiState.first { it.phase == ChatReadPhase.Ready }
            assertEquals(RecoveryApi.FAILURE, ready.selection?.failureId)
        }
    }

    @Test
    fun confirmedResetSkipsContinuationWhenAQueuedAutomationExists() =
        recoveryTest({ _, remote, _ ->
            remote.set(
                RecoveryApi.input(),
                RecoveryApi.failure(),
                RecoveryApi.queuedAutomation(),
            )
        }) { f ->
            val selection = checkNotNull(f.recovery.selection())
            assertTrue(checkNotNull(f.recovery.uiState.value.data).hasQueuedMessage)
            f.composer.recover(target, RecoveryApi.FAILURE, true)
            f.idle()
            assertEquals(1, f.remote.resets.size)
            assertTrue(f.remote.inputs.isEmpty())
            val actualOutcome = f.composer.uiState.value.entry(target).recovery!!.outcome
            assertEquals(RecoveryResetOutcome.RESET, actualOutcome)
            assertEquals(selection, f.composer.uiState.value.recoveryResetNewerMessage[target.key])
            assertFalse(target.key in f.composer.uiState.value.recoveryFailures)
        }

    @Test
    fun confirmedResetDetectsNewerServerPromptBeforeForegroundHistoryRefresh() = recoveryTest { f ->
        val selection = checkNotNull(f.recovery.selection())
        f.withHeldReset { entered, release ->
            f.composer.recover(target, RecoveryApi.FAILURE, true)
            entered.await()
            f.remote.set(RecoveryApi.input(), RecoveryApi.failure(), RecoveryApi.input(3))
            release.countDown()
            f.idle()
            assertEquals(1, f.remote.resets.size)
            assertTrue(f.remote.inputs.isEmpty())
            assertEquals(selection, f.composer.uiState.value.recoveryResetNewerMessage[target.key])
            assertFalse(target.key in f.composer.uiState.value.recoveryFailures)
        }
    }

    private suspend fun TestScope.controlledRecovery(
        f: Fixture,
        beforeRead: suspend (Long) -> Unit,
    ): AssistantRecoveryModel {
        val models = f.recovery.service.userModels()
        val subscriptions = f.recovery.service.recoverySubscriptions()
        val start = testScheduler.currentTime
        val service =
            object : AssistantRecoveryService by f.recovery.service {
                override suspend fun userModels(): UserModelCatalog {
                    beforeRead(testScheduler.currentTime - start)
                    return models
                }

                override suspend fun recoverySubscriptions() = subscriptions
            }
        return f.owners.own(
            "controlledRecovery",
            AssistantRecoveryModel(
                service,
                f.history,
                f.controls,
                f.auth::get,
                { throw it },
                StandardTestDispatcher(testScheduler),
            ),
        )
    }

    @Test
    fun loadingResyncUsesTheScheduledRetryAndOnlyLaterSignalsNeedAnotherRead() = recoveryTest { f ->
        val attempts = mutableListOf<Long>()
        val retry = CompletableDeferred<Unit>()
        val recovery =
            controlledRecovery(f) { time ->
                attempts += time
                if (attempts.size == 1) throw httpError(503)
                if (attempts.size == 2) retry.await()
            }
        runCurrent()
        val generation = recovery.generation
        advanceAndRun(1_000)
        recovery.onChatChanges(ChatChanges(resync = true))
        advanceAndRun(2_500)
        assertEquals(listOf(0L, 3_000L), attempts)
        assertEquals(ChatReadPhase.Loading, recovery.uiState.value.phase)
        repeat(2) { recovery.onChatChanges(ChatChanges(runModels = true)) }
        runStep { retry.complete(Unit) }
        assertEquals(listOf(0L, 3_000L, 3_500L), attempts)
        assertEquals(generation, recovery.generation)
        assertEquals(ChatReadPhase.Ready, recovery.uiState.value.phase)
    }

    @Test
    fun inPlaceEventsKeepRetryAfterAndOneBudgetWithoutClearingThePanel() = recoveryTest { f ->
        val attempts = mutableListOf<Long>()
        var limited = false
        val recovery =
            controlledRecovery(f) { time ->
                if (limited) {
                    attempts += time
                    throw httpError(429, retryAfter = 9)
                }
            }
        runCurrent()
        val initial = recovery.uiState.value
        assertNotNull(initial.data?.usage?.resetAccount)
        limited = true
        runStep { recovery.onChatChanges(ChatChanges(billing = true)) }
        advanceAndRun(1_000)
        recovery.onChatChanges(ChatChanges(runModels = true))
        // SessionModel refreshes recovery again when the plan card confirms a new tier.
        val generation = recovery.generation
        runStep { recovery.refresh() }
        assertTrue(recovery.generation > generation)
        assertEquals(initial, recovery.uiState.value)
        advanceAndRun(9_000)
        assertEquals(initial, recovery.uiState.value)
        recovery.onChatChanges(ChatChanges(resync = true))
        advanceAndRun(30_000)
        assertEquals(listOf(0L, 9_000L, 18_000L), attempts)
        assertEquals(initial, recovery.uiState.value)
    }

    @Test
    fun selectionReplacementAndHideCancelRecoveryBackoffImmediately() = recoveryTest { f ->
        val attempts = mutableListOf<Long>()
        val recovery =
            controlledRecovery(f) { time ->
                attempts += time
                if (attempts.size != 2) throw httpError(429, retryAfter = 9)
            }
        runCurrent()
        advanceAndRun(1_000)
        val thread = checkNotNull(f.history.uiState.value.thread)
        runStep { f.history.open(thread.copy(serviceTier = null)) }
        assertEquals(false, recovery.uiState.value.selection?.priority)
        assertEquals(ChatReadPhase.Ready, recovery.uiState.value.phase)
        assertEquals(listOf(0L, 1_000L), attempts)
        runStep { recovery.onChatChanges(ChatChanges(resync = true)) }
        recovery.showConversation(false)
        advanceAndRun(20_000)
        assertEquals(listOf(0L, 1_000L, 1_000L), attempts)
    }

    @Test
    fun queuedRecoverySignalCannotReopenDeniedDetails() = recoveryTest { f ->
        val held = CompletableDeferred<Unit>()
        var attempts = 0
        val recovery =
            controlledRecovery(f) {
                if (++attempts > 1) {
                    held.await()
                    throw httpError(403)
                }
            }
        runCurrent()
        assertNotNull(recovery.uiState.value.data?.usage?.resetAccount)
        runStep { recovery.onChatChanges(ChatChanges(resync = true)) }
        recovery.onChatChanges(ChatChanges(runModels = true))
        runStep { held.complete(Unit) }
        assertEquals(2, attempts)
        assertEquals(ChatReadPhase.Failed, recovery.uiState.value.phase)
        assertNull(recovery.uiState.value.data)
    }

    @Test
    fun assistantRecoveryValidateRetriesTransientFailure() {
        val failBillingOnce = AtomicBoolean(false)
        val billingAttempts = AtomicInteger()
        recoveryTest({ api, remote, _ ->
            remote.set(
                RecoveryApi.input(),
                RecoveryApi.failure(reason = "insufficient_credits"),
            )
            api.interceptCommandPath("/api/billing/status") {
                billingAttempts.incrementAndGet()
                if (failBillingOnce.compareAndSet(true, false)) {
                    errorResponse("UNAVAILABLE", "Unavailable", 503)
                } else null
            }
        }) { f ->
            val selection = checkNotNull(f.recovery.selection())
            assertEquals(ChatReadPhase.Ready, f.recovery.uiState.value.phase)

            // A transient 503 during validate() retries within the shared bounded budget.
            billingAttempts.set(0)
            failBillingOnce.set(true)
            val before = testScheduler.currentTime
            val result = f.recovery.validate(selection)
            assertEquals(2, billingAttempts.get())
            assertTrue(testScheduler.currentTime - before >= 3_000L)
            assertNotNull(result.billing)
        }
    }

    private suspend fun withRecoveryCards(
        recovery: AssistantRecoveryModel,
        block: suspend (ConversationActionCards) -> Unit,
    ) {
        val cardStore = ViewModelStore()
        val cards =
            cardStore.own(
                "cards",
                ConversationActionCards.forTesting(
                    ConversationActionCardStores(recovery = recovery),
                ),
            )
        try {
            block(cards)
        } finally {
            cardStore.clear()
        }
    }

    @Test
    fun realtimeBillingAndRunModelsRefreshActiveRecoveryThroughActionCards() {
        val billingReads = AtomicInteger()
        recoveryTest({ api, remote, _ ->
            remote.set(
                RecoveryApi.input(),
                RecoveryApi.failure(reason = "insufficient_credits"),
            )
            api.interceptCommandPath("/api/billing/status") {
                if (billingReads.incrementAndGet() >= 2) {
                    RecoveryApi.billing.replace("\"credits\":0", "\"credits\":42").toJsonResponse()
                } else null
            }
        }) { f ->
            assertEquals(ChatReadPhase.Ready, f.recovery.uiState.value.phase)
            assertEquals(1, billingReads.get())

            withRecoveryCards(f.recovery) { cards ->
                // Unrelated runModels event does not re-read billing status for a billing failure.
                runStep { cards.onChatChanges(ChatChanges(runModels = true)) }
                assertEquals(1, billingReads.get())

                // Billing realtime event refreshes billing recovery in place.
                cards.onChatChanges(ChatChanges(billing = true))
                val refreshed = f.recovery.uiState.first { it.data?.billing?.credits == 42.0 }
                assertEquals(2, billingReads.get())
                assertEquals(ChatReadPhase.Ready, refreshed.phase)
            }
        }

        recoveryTest { f ->
            assertEquals(
                2L,
                f.recovery.uiState.value.data?.usage?.account?.subscriptionResetCredits,
            )
            withRecoveryCards(f.recovery) { cards ->
                f.remote.credits = 1
                cards.onChatChanges(ChatChanges(runModels = true))
                val refreshed =
                    f.recovery.uiState.first {
                        it.data?.usage?.account?.subscriptionResetCredits == 1L
                    }
                assertEquals(ChatReadPhase.Ready, refreshed.phase)
            }
        }
    }

    @Test
    fun realtimeAndReturnToPanelDenialsClearStaleBillingAndUsageDetailsAndRecoverOnSuccess() {
        val denyBilling = AtomicBoolean(false)
        val deniedBillingReads = AtomicInteger()
        val billingCredits = AtomicInteger(42)
        recoveryTest({ api, remote, _ ->
            remote.set(
                RecoveryApi.input(),
                RecoveryApi.failure(reason = "insufficient_credits"),
            )
            api.interceptCommandPath("/api/billing/status") {
                if (denyBilling.get()) {
                    deniedBillingReads.incrementAndGet()
                    errorResponse("FORBIDDEN", "Access denied", 403)
                } else {
                    val value = billingCredits.get()
                    RecoveryApi.billing
                        .replace("\"credits\":0", "\"credits\":$value")
                        .toJsonResponse()
                }
            }
        }) { f ->
            assertEquals(ChatReadPhase.Ready, f.recovery.uiState.value.phase)
            assertEquals(42.0, checkNotNull(f.recovery.uiState.value.data?.billing).credits, 0.0)
            f.composer.edit(target, "Keep billing draft")

            withRecoveryCards(f.recovery) { cards ->
                denyBilling.set(true)
                cards.onChatChanges(ChatChanges(billing = true))
                val denied = f.recovery.uiState.first { it.phase == ChatReadPhase.Failed }
                advanceUntilIdle()
                assertNull(denied.data)
                assertEquals(1, deniedBillingReads.get())
                assertEquals(HistoryPhase.Ready, f.history.uiState.value.phase)
                assertNotNull(f.history.uiState.value.transcript)
                assertEquals("Keep billing draft", f.composer.uiState.value.entry(target).text)
                assertTrue(f.auth.get())
                assertTrue(f.remote.inputs.isEmpty())
                assertTrue(f.remote.resets.isEmpty())

                denyBilling.set(false)
                billingCredits.set(99)
                cards.onChatChanges(ChatChanges(billing = true))
                val restored = f.recovery.uiState.first { it.phase == ChatReadPhase.Ready }
                assertEquals(99.0, checkNotNull(restored.data?.billing).credits, 0.0)
            }
        }

        val denyModels = AtomicBoolean(false)
        val denySubscriptions = AtomicBoolean(false)
        val deniedModelReads = AtomicInteger()
        val deniedSubscriptionReads = AtomicInteger()
        recoveryTest({ api, _, _ ->
            api.interceptCommandPath("/api/v2/models") {
                if (denyModels.get()) {
                    deniedModelReads.incrementAndGet()
                    errorResponse("FORBIDDEN", "Access denied", 403)
                } else null
            }
            api.interceptCommandPath("/api/me/3rd-party-subscriptions") {
                if (denySubscriptions.get()) {
                    deniedSubscriptionReads.incrementAndGet()
                    errorResponse("FORBIDDEN", "Access denied", 403)
                } else null
            }
        }) { f ->
            val initialEmail = f.recovery.uiState.value.data?.usage?.account?.accountEmail
            assertEquals("fixture@example.test", initialEmail)
            assertNotNull(f.recovery.uiState.value.data?.usage?.resetAccount)
            f.composer.edit(target, "Keep usage draft")

            withRecoveryCards(f.recovery) { cards ->
                denyModels.set(true)
                cards.onChatChanges(ChatChanges(runModels = true))
                val deniedModels = f.recovery.uiState.first { it.phase == ChatReadPhase.Failed }
                advanceUntilIdle()
                assertNull(deniedModels.data)
                assertEquals(1, deniedModelReads.get())
                assertEquals(HistoryPhase.Ready, f.history.uiState.value.phase)
                assertNotNull(f.history.uiState.value.transcript)
                assertEquals("Keep usage draft", f.composer.uiState.value.entry(target).text)
                assertTrue(f.auth.get())
                assertTrue(f.remote.inputs.isEmpty())
                assertTrue(f.remote.resets.isEmpty())

                denyModels.set(false)
                cards.onChatChanges(ChatChanges(runModels = true))
                val restoredModels = f.recovery.uiState.first { it.phase == ChatReadPhase.Ready }
                assertEquals(
                    "fixture@example.test",
                    restoredModels.data?.usage?.account?.accountEmail,
                )
                assertNotNull(restoredModels.data?.usage?.resetAccount)
            }

            denySubscriptions.set(true)
            revisitConversation(f.recovery)
            val deniedSubscriptions = f.recovery.uiState.first { it.phase == ChatReadPhase.Failed }
            advanceUntilIdle()
            assertNull(deniedSubscriptions.data)
            assertEquals(1, deniedSubscriptionReads.get())
            assertEquals(HistoryPhase.Ready, f.history.uiState.value.phase)
            assertNotNull(f.history.uiState.value.transcript)
            assertEquals("Keep usage draft", f.composer.uiState.value.entry(target).text)
            assertTrue(f.auth.get())
            assertTrue(f.remote.inputs.isEmpty())
            assertTrue(f.remote.resets.isEmpty())

            denySubscriptions.set(false)
            revisitConversation(f.recovery)
            val restoredSubscriptions = f.recovery.uiState.first { it.phase == ChatReadPhase.Ready }
            assertEquals(
                "fixture@example.test",
                restoredSubscriptions.data?.usage?.account?.accountEmail,
            )
            assertNotNull(restoredSubscriptions.data?.usage?.resetAccount)
        }
    }

    @Test
    fun initialDenialProducesNoDetailsAndLateDenialAfterSelectionChangeIsIgnored() = runTest {
        for (reason in listOf("insufficient_credits", "usage_limit")) {
            withRecovery(
                before = { _, remote, _ ->
                    remote.set(RecoveryApi.input(), RecoveryApi.failure(reason = reason))
                    remote.readStatus = 403
                },
            ) { f ->
                val state = f.recovery.uiState.value
                assertEquals(reason, ChatReadPhase.Failed, state.phase)
                assertNull(reason, state.data)
                assertEquals(reason, HistoryPhase.Ready, f.history.uiState.value.phase)
                assertNotNull(reason, f.history.uiState.value.transcript)
                assertTrue(reason, f.auth.get())
                assertTrue(reason, f.remote.inputs.isEmpty())
                assertTrue(reason, f.remote.resets.isEmpty())
            }
        }

        withRecovery { f ->
            val holdFirst = AtomicBoolean(true)
            val delivered = CompletableDeferred<Unit>()
            withGate(
                install = { entered, release ->
                    f.api.interceptCommandPath("/api/me/3rd-party-subscriptions") {
                        if (holdFirst.compareAndSet(true, false)) {
                            entered.complete(Unit)
                            check(release.await(10, TimeUnit.SECONDS))
                            delivered.complete(Unit)
                            errorResponse("FORBIDDEN", "Access denied", 403)
                        } else null
                    }
                },
            ) { entered, release ->
                val observed = mutableListOf<FailureRecoveryState>()
                val collector = backgroundScope.launch {
                    f.recovery.uiState.collect { observed += it }
                }
                val scopeJob = f.recovery.scopeJob()
                runCurrent()
                val baselineJobs = scopeJob.children.toSet()

                revisitConversation(f.recovery)
                entered.await()
                val staleReadJob = (scopeJob.children.toSet() - baselineJobs).single()

                f.remote.model = "replacement"
                val thread = checkNotNull(f.history.uiState.value.thread)
                f.history.open(thread.copy(selectedModel = "replacement"))
                release.signalAndAwait { delivered.await() }
                staleReadJob.join()
                val replaced =
                    f.recovery.uiState.first {
                        it.phase == ChatReadPhase.Ready && it.selection?.model == "replacement"
                    }
                advanceUntilIdle()
                collector.cancel()

                assertEquals("fixture@example.test", replaced.data?.usage?.account?.accountEmail)
                assertNotNull(replaced.data?.usage?.resetAccount)
                assertEquals(replaced, f.recovery.uiState.value)
                assertTrue(observed.none { it.phase == ChatReadPhase.Failed })
                assertEquals(HistoryPhase.Ready, f.history.uiState.value.phase)
                assertNotNull(f.history.uiState.value.transcript)
                assertTrue(f.auth.get())
                assertTrue(f.remote.inputs.isEmpty())
                assertTrue(f.remote.resets.isEmpty())
            }
        }
    }

    @Test
    fun repeatedDetailUpdatesReuseUnchangedSuccessTranscriptWithoutCheckpointIndexing() {
        val turns = 1_000
        val events =
            Array(turns * 3) { index ->
                val turn = index / 3
                val seq = index + 1L
                val runId = "00000000-0000-4000-8000-${(turn + 1).toString().padStart(12, '0')}"
                val eventId = "10000000-0000-4000-8000-${seq.toString().padStart(12, '0')}"
                when (index % 3) {
                    0 -> promptEventWire(eventId, seq, "Turn $turn", run = runId)
                    1 -> replyEventWire(eventId, seq, "Reply $turn", run = runId)
                    else -> completedEventWire(eventId, seq, run = runId)
                }
            }
        val detailReads = AtomicInteger()
        recoveryTest(
            waitForRecovery = false,
            before = { api, remote, _ ->
                remote.set(*events)
                api.historyDetail = {
                    val second = detailReads.incrementAndGet().toString().padStart(2, '0')
                    """{"lastReadAt":"2026-11-18T00:00:$second.000Z"}""".toJsonResponse()
                }
            },
        ) { f ->
            advanceUntilIdle()
            val initialTranscript = checkNotNull(f.history.uiState.value.transcript)
            assertEquals(turns * 3, initialTranscript.messages.size)
            assertNull(f.recovery.selection())
            assertNull(f.recovery.uiState.value.selection)
            assertEquals(ChatReadPhase.Idle, f.recovery.uiState.value.phase)
            val initialGeneration = f.recovery.generation
            val baselineDetails = detailReads.get()

            repeat(10) { step ->
                val second = (baselineDetails + step + 1).toString().padStart(2, '0')
                val expectedReadAt = "2026-11-18T00:00:$second.000Z"
                f.history.invalidateDetail(CHAT_PERSONAL)
                val updated =
                    f.history.uiState.first {
                        it.detailPhase == ChatReadPhase.Ready &&
                            it.detail?.lastReadAt == expectedReadAt
                    }
                assertSame(initialTranscript, updated.transcript)
            }
            advanceUntilIdle()
            assertNull(f.recovery.selection())
            assertNull(f.recovery.uiState.value.selection)
            assertEquals(initialGeneration, f.recovery.generation)

            val threadBean = ManagementFactory.getThreadMXBean() as? ThreadMXBean
            if (
                threadBean != null &&
                    threadBean.isThreadAllocatedMemorySupported &&
                    threadBean.isThreadAllocatedMemoryEnabled
            ) {
                repeat(35) { assertNull(f.recovery.selection()) }
                val beforeBytes = threadBean.currentThreadAllocatedBytes
                repeat(10) { assertNull(f.recovery.selection()) }
                val allocatedBytes = threadBean.currentThreadAllocatedBytes - beforeBytes
                assertTrue(
                    "Expected bounded allocations for 10 unchanged recovery checks, got $allocatedBytes bytes",
                    allocatedBytes < 16 * 1024L,
                )
            }
        }
    }

    @Test
    fun sameCursorHistoryReplacementModelPriorityAuthAndFreshValidationHonorCurrentState() {
        val tailId = "44444444-4444-4444-8444-444444444444"
        val answerId = "22222222-2222-4222-8222-222222222222"
        val prompt = RecoveryApi.input(1)
        val tail = completedEventWire(tailId, 3)
        val successRows = arrayOf(prompt, replyEventWire(answerId, 2, "Initial answer"), tail)
        val failureRows = arrayOf(prompt, RecoveryApi.failure(seq = 2), tail)
        val replacedSuccessRows =
            arrayOf(prompt, replyEventWire(answerId, 2, "Recovered answer"), tail)
        val forceRebuild = AtomicBoolean(false)
        val snapshotBody = AtomicReference("")
        recoveryTest(
            waitForRecovery = false,
            before = { _, remote, _ -> remote.set(*successRows) },
        ) { f ->
            advanceUntilIdle()
            assertNull(f.recovery.selection())
            assertEquals(ChatReadPhase.Idle, f.recovery.uiState.value.phase)
            val initialGeneration = f.recovery.generation

            val baseHistoryRows = f.api.historyRows
            f.api.historyRows = { request ->
                val since = request.requestUrl?.queryParameter("sinceSeqId")?.toLong() ?: 0L
                if (since > 0L && forceRebuild.compareAndSet(true, false)) {
                    errorResponse("CURSOR_EXPIRED", "History replaced", 410)
                } else {
                    baseHistoryRows(request)
                }
            }
            f.api.historySnapshot = {
                """{"url":"${f.api.server.url("/history-archive")}","expiresInSeconds":60,"lastEventId":"$tailId","lastSeqId":3}"""
                    .toJsonResponse()
            }
            f.api.historyArchive = { MockResponse().setBody(snapshotBody.get()) }

            // Replace history with a different prefix at the exact same cursor to reveal a failure.
            f.remote.set(*failureRows)
            snapshotBody.set(failureRows.joinToString("\n", postfix = "\n"))
            forceRebuild.set(true)
            f.refresh()
            val revealed =
                f.recovery.uiState.first {
                    it.phase == ChatReadPhase.Ready &&
                        it.selection?.failureId == RecoveryApi.FAILURE
                }
            assertEquals("gpt-recovery", revealed.selection?.model)
            assertEquals(true, revealed.selection?.priority)
            val failureGeneration = f.recovery.generation
            assertTrue(failureGeneration > initialGeneration)

            // Updating priority and model on the unchanged transcript still updates selection and
            // bumps generation.
            val thread = checkNotNull(f.history.uiState.value.thread)
            f.history.open(thread.copy(serviceTier = null))
            val standard =
                f.recovery.uiState.first {
                    it.phase == ChatReadPhase.Ready && it.selection?.priority == false
                }
            assertEquals(RecoveryApi.FAILURE, standard.selection?.failureId)
            val standardGeneration = f.recovery.generation
            assertTrue(standardGeneration > failureGeneration)

            f.history.open(
                thread.copy(
                    selectedModel = "replacement",
                    serviceTier = ChatArchiveChatThreadsItemServiceTier.PRIORITY,
                ),
            )
            val replacedModel =
                f.recovery.uiState.first {
                    it.phase == ChatReadPhase.Ready &&
                        it.selection?.model == "replacement" &&
                        it.selection.priority
                }
            val modelGeneration = f.recovery.generation
            assertTrue(modelGeneration > standardGeneration)

            // Revoking authorization clears selection immediately and restoring it recovers it.
            val activeSelection = checkNotNull(replacedModel.selection)
            f.auth.set(false)
            assertNull(f.recovery.selection())
            f.auth.set(true)
            assertEquals(activeSelection, f.recovery.selection())

            // Fresh validate() reads its own background history and rejects a failure cleared at
            // the same cursor before foreground history refreshes.
            f.remote.set(*replacedSuccessRows)
            snapshotBody.set(replacedSuccessRows.joinToString("\n", postfix = "\n"))
            forceRebuild.set(true)
            val validationError =
                try {
                    f.recovery.validate(activeSelection)
                    null
                } catch (error: RecoveryUnavailable) {
                    error
                }
            assertNotNull(validationError)
            assertEquals(activeSelection, f.recovery.selection())

            // Foreground refresh at the same cursor invalidates the cached failure back to null.
            forceRebuild.set(true)
            f.refresh()
            val cleared =
                f.recovery.uiState.first { it.selection == null && it.phase == ChatReadPhase.Idle }
            assertNull(cleared.selection)
            assertNull(f.recovery.selection())
            assertTrue(f.recovery.generation > modelGeneration)
        }
    }
}

internal class AssistantRecoveryPlanRefreshTest : AssistantRecoveryTestFixture() {
    @Test
    fun planChangeDiscardsOlderBillingResponseAndSharesOneTrailingRead() =
        recoveryTest({ _, remote, _ ->
            remote.set(RecoveryApi.input(), RecoveryApi.failure(reason = "insufficient_credits"))
        }) { f ->
            val recovery = f.recovery
            val initial = recovery.uiState.value
            assertEquals(0.0, initial.data?.billing?.credits)
            val old = CompletableDeferred<Unit>()
            val fresh = CompletableDeferred<Unit>()
            val releaseOld = CountDownLatch(1)
            val releaseFresh = CountDownLatch(1)
            val requests = AtomicInteger()
            f.api.interceptCommandPath("/api/billing/status") {
                val first = requests.incrementAndGet() == 1
                val credits = if (first) 11 else 42
                if (first) old.signalAndAwait { releaseOld.await() }
                else fresh.signalAndAwait { releaseFresh.await() }
                RecoveryApi.billing
                    .replace("\"credits\":0", "\"credits\":$credits")
                    .toJsonResponse()
            }
            releaseLatches(releaseOld, releaseFresh) {
                recovery.onChatChanges(ChatChanges(billing = true))
                old.await()
                repeat(2) { recovery.refresh() }
                releaseOld.signalAndAwait { fresh.await() }
                assertEquals(initial, recovery.uiState.value)
            }
            val updated = recovery.uiState.first { it.data?.billing?.credits == 42.0 }
            assertEquals(ChatReadPhase.Ready, updated.phase)
            assertEquals(2, requests.get())
        }
}
