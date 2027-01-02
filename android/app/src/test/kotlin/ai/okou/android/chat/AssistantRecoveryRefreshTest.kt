package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.RecoveryApiFixture as RecoveryApi
import ai.okou.android.api.ReadRetryPause
import ai.okou.android.api.httpError
import ai.okou.android.settings.AssistantRecoveryService
import ai.okou.android.settings.UserModelCatalog
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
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
            if (path == "/api/v2/models" || path == "/api/me/model-providers")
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
                if (path == "/api/v2/models" || path == "/api/me/model-providers") {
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
    fun continueClearsHistoryOnlyWhenTheChatReadIsDenied() = runTest {
        for (denyChat in listOf(false, true)) withRecovery { f ->
            val rejected = AtomicBoolean()
            fun deny() =
                errorResponse("FORBIDDEN", "Access denied", 403).also { rejected.set(true) }
            if (denyChat) f.api.historyRows = { deny() }
            else f.api.interceptCommandPath("/api/me/model-providers") { deny() }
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
                    f.api.interceptCommandPath("/api/me/model-providers") {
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
        retryWhenActive: Flow<Boolean> = flowOf(true),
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
                retryWhenActive = retryWhenActive,
            ),
        )
    }

    @Test
    fun firstLoadKeepsTheDeadlineAndBudgetAcrossForegroundPauses() = recoveryTest { f ->
        for (case in ReadRetryPause.cases) {
            val foreground = MutableStateFlow(true)
            val attempts = mutableListOf<Long>()
            val recovery =
                controlledRecovery(f, foreground) { time ->
                    attempts += time
                    throw httpError(429, retryAfter = ReadRetryPause.retryAfterSeconds)
                }
            runCurrent()
            advanceAndRun(case.pauseAtMillis)
            runStep { foreground.value = false }
            val beforePause = attempts.toList()
            advanceAndRun(case.resumeAtMillis - case.pauseAtMillis)
            assertEquals(beforePause, attempts)
            assertEquals(ChatReadPhase.Loading, recovery.uiState.value.phase)

            runStep { foreground.value = true }
            advanceAndRun(case.expectedAttemptsMillis.last() - case.resumeAtMillis)
            assertEquals(ChatReadPhase.Failed, recovery.uiState.value.phase)
            advanceAndRun(20_000)
            assertEquals(case.expectedAttemptsMillis, attempts)
        }
    }

    @Test
    fun eventsAndResumeShareOneRefreshBudgetWithoutClearingDetails() = recoveryTest { f ->
        val foreground = MutableStateFlow(true)
        val attempts = mutableListOf<Long>()
        var limited = false
        val recovery =
            controlledRecovery(f, foreground) { time ->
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
        recovery.onChatChanges(ChatChanges(resync = true))
        assertEquals(initial, recovery.uiState.value)
        advanceAndRun(9_000)
        runStep { foreground.value = false }
        advanceAndRun(10_000)
        // A confirmed plan change invalidates old validations while the last retry is overdue.
        val generation = recovery.generation
        runStep { recovery.refresh() }
        assertTrue(recovery.generation > generation)
        assertEquals(listOf(0L, 9_000L), attempts)
        assertEquals(initial, recovery.uiState.value)
        runStep { foreground.value = true }
        advanceAndRun(30_000)
        assertEquals(listOf(0L, 9_000L, 20_000L), attempts)
        assertEquals(initial, recovery.uiState.value)
    }

    @Test
    fun returningResumesAQueuedRetryWithoutRefreshingSettledTimeoutDetails() =
        recoveryTest({ _, remote, _ ->
            remote.set(RecoveryApi.input(), RecoveryApi.failure(reason = "execution_timeout"))
        }) { f ->
            val first = CompletableDeferred<Unit>()
            val attempts = mutableListOf<Long>()
            val recovery =
                controlledRecovery(f) { time ->
                    attempts += time
                    if (attempts.size == 1) first.await() else throw httpError(429, retryAfter = 9)
                }
            runCurrent()
            recovery.onChatChanges(ChatChanges(resync = true))
            runStep { first.complete(Unit) }
            val initial = recovery.uiState.value
            assertEquals(FailureKind.Timeout, initial.data?.classification?.kind)
            recovery.showConversation(false)
            advanceAndRun(10_000)
            assertEquals(listOf(0L, 0L), attempts)

            runStep { recovery.showConversation(true) }
            advanceAndRun(9_000)
            assertEquals(listOf(0L, 0L, 10_000L, 19_000L), attempts)
            assertEquals(initial, recovery.uiState.value)
            revisitConversation(recovery)
            advanceAndRun(20_000)
            assertEquals(4, attempts.size)
        }

    @Test
    fun retryExpiringInBackgroundReadsOnlyOnReturn() = recoveryTest { f ->
        val foreground = MutableStateFlow(true)
        val attempts = mutableListOf<Long>()
        val recovery =
            controlledRecovery(f, foreground) { time ->
                attempts += time
                if (attempts.size == 1) throw httpError(429, retryAfter = 9)
            }
        runCurrent()
        runStep { recovery.onChatChanges(ChatChanges(resync = true)) }
        runStep { foreground.value = false }
        advanceAndRun(10_000)
        assertEquals(listOf(0L), attempts)
        runStep { foreground.value = true }
        assertEquals(listOf(0L, 10_000L), attempts)
        assertEquals(ChatReadPhase.Ready, recovery.uiState.value.phase)
    }

    @Test
    fun tierChangedWhilePausedStartsAFreshBudgetOnReturn() = recoveryTest { f ->
        val foreground = MutableStateFlow(true)
        val attempts = mutableListOf<Long>()
        val recovery =
            controlledRecovery(f, foreground) { time ->
                attempts += time
                if (attempts.size < 4) throw httpError(429, retryAfter = 9)
            }
        runCurrent()
        advanceAndRun(1_000)
        runStep { foreground.value = false }
        val thread = checkNotNull(f.history.uiState.value.thread)
        runStep { f.history.open(thread.copy(serviceTier = null)) }
        advanceAndRun(1_000)
        assertEquals(listOf(0L), attempts)
        runStep { foreground.value = true }
        assertEquals(listOf(0L, 2_000L), attempts)
        advanceAndRun(30_000)
        assertEquals(false, recovery.uiState.value.data?.selection?.priority)
        assertEquals(listOf(0L, 2_000L, 11_000L, 20_000L), attempts)
    }

    @Test
    fun replacementReadsImmediatelyAndHiddenConversationSkipsRetry() = recoveryTest { f ->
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
        f.history.forgetDeletedHistory(thread.id)
        recovery.uiState.first { it.phase == ChatReadPhase.Idle }
        runStep { recovery.showConversation(true) }
        advanceAndRun(20_000)
        assertEquals(listOf(0L, 1_000L, 1_000L), attempts)
        assertNull(recovery.uiState.value.selection)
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
            api.interceptCommandPath("/api/me/model-providers") {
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
                    f.api.interceptCommandPath("/api/me/model-providers") {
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
}

internal class AssistantRecoveryPlanRefreshTest : AssistantRecoveryTestFixture() {
    @Test
    fun planChangeDiscardsOlderBillingResponseAndSharesOneTrailingRead() =
        checkPlanChange(heldAttempt = 1)

    @Test
    fun planChangeDuringTheLastBillingAttemptStillLoadsTheNewBalance() {
        checkPlanChange(heldAttempt = 3)
        checkPlanChange(heldAttempt = 3, failHeldRead = true)
    }

    private fun checkPlanChange(heldAttempt: Int, failHeldRead: Boolean = false) =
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
                val attempt = requests.incrementAndGet()
                if (attempt < heldAttempt) return@interceptCommandPath httpStatusResponse(503)
                val credits =
                    if (attempt == heldAttempt) {
                        old.signalAndAwait { releaseOld.await() }
                        if (failHeldRead) return@interceptCommandPath httpStatusResponse(503)
                        11
                    } else {
                        fresh.signalAndAwait { releaseFresh.await() }
                        42
                    }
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
            assertEquals(heldAttempt + 1, requests.get())
        }
}
