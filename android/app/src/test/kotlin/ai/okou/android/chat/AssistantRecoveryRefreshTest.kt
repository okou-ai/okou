package ai.okou.android.chat

import ai.okou.android.ChatListApiFixture
import ai.okou.android.RecoveryApiFixture
import ai.okou.android.TestOkouApplication
import ai.okou.android.historyEventWire
import ai.okou.android.jsonResponse
import ai.okou.android.settings.SubscriptionResetOutcome
import androidx.lifecycle.ViewModelStore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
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
            id = id,
            isActive = isActive,
            email = email,
            resetAt = resetAt,
            needsReconnect = needsReconnect,
            refreshError = refreshError,
        )

    private fun countRecoveryReads(api: ChatListApiFixture, counter: AtomicInteger) {
        val previous = api.commandResponse
        api.commandResponse = { request ->
            val path = request.requestUrl?.encodedPath.orEmpty()
            if (path == "/api/v2/models" || path == "/api/me/3rd-party-subscriptions") {
                counter.incrementAndGet()
            }
            previous(request)
        }
    }

    private fun TestScope.revisitConversation(recovery: AssistantRecoveryModel) {
        recovery.showConversation(false)
        runCurrent()
        recovery.showConversation(true)
    }

    private fun TestScope.cycleForeground(foreground: MutableStateFlow<Boolean>) {
        foreground.value = false
        runCurrent()
        foreground.value = true
    }

    @Test
    fun returningToConversationRefreshesUsageLimitAccountInPlaceWithoutClearingDisplayedData() {
        val resetA = "2026-11-18T00:00:00.000Z"
        val resetB = "2026-11-19T12:00:00.000Z"
        recoveryTest(
            before = { _, remote, _ ->
                remote.provider = "antigravity"
                remote.subscriptions =
                    subscriptionsBody(
                        antigravitySubscription("google-a", resetAt = resetA, isActive = true),
                        antigravitySubscription("google-b", resetAt = resetB, isActive = false),
                    )
            },
        ) { f ->
            assertEquals(
                "google-a@example.test",
                f.recovery.uiState.value.data?.account?.accountEmail,
            )
            assertEquals(listOf(resetA), f.recovery.uiState.value.data?.resetTimes)

            val observed = mutableListOf<FailureRecoveryState>()
            val collector = backgroundScope.launch { f.recovery.uiState.collect { observed += it } }
            runCurrent()
            f.recovery.showConversation(false)
            runCurrent()

            f.remote.subscriptions =
                subscriptionsBody(
                    antigravitySubscription("google-a", resetAt = resetA, isActive = false),
                    antigravitySubscription("google-b", resetAt = resetB, isActive = true),
                )
            f.recovery.showConversation(true)
            val updated =
                f.recovery.uiState.first {
                    it.data?.account?.accountEmail == "google-b@example.test"
                }
            collector.cancel()

            assertEquals(ChatReadPhase.Ready, updated.phase)
            assertEquals(listOf(resetB), updated.data?.resetTimes)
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
                            email = email,
                            resetAt = resetAt,
                            needsReconnect = true,
                            refreshError = "TOKEN_REFRESH_FAILED",
                        ),
                    )
            },
        ) { f ->
            assertNull(f.recovery.uiState.value.data?.account)

            foreground.value = false
            runCurrent()
            f.remote.subscriptions =
                subscriptionsBody(
                    antigravitySubscription("google-a", email = email, resetAt = resetAt),
                )
            foreground.value = true
            val reconnected = f.recovery.uiState.first { it.data?.account?.accountEmail == email }
            assertEquals(listOf(resetAt), reconnected.data?.resetTimes)

            // A transient 503 during in-place refresh preserves the previously displayed data.
            f.remote.readStatus = 503
            cycleForeground(foreground)
            advanceUntilIdle()
            assertEquals(ChatReadPhase.Ready, f.recovery.uiState.value.phase)
            assertEquals(email, f.recovery.uiState.value.data?.account?.accountEmail)

            // A 401 during in-place refresh still retires the workspace session.
            f.remote.readStatus = 401
            cycleForeground(foreground)
            f.retired.await()
            assertFalse(f.auth.get())
        }
    }

    @Test
    fun returningToConversationRechecksReplacementModelEligibilityInPlace() =
        recoveryTest(
            before = { _, remote, _ ->
                remote.set(
                    RecoveryApiFixture.input(selectedModel = "previous-model"),
                    RecoveryApiFixture.failure("provider_model_restricted"),
                )
            },
        ) { f ->
            val displayed = f.recovery.uiState.value
            assertTrue(checkNotNull(displayed.data).canSend)
            f.recovery.showConversation(false)
            runCurrent()

            val previous = f.api.commandResponse
            withGate(
                install = { entered, release ->
                    f.api.commandResponse = { request ->
                        if (request.requestUrl?.encodedPath == "/api/v2/models") {
                            entered.complete(Unit)
                            check(release.await(10, TimeUnit.SECONDS))
                            jsonResponse(
                                """{"preference":{"selectedModel":null,"serviceTier":null,"modelSettings":{}},"models":[{"id":"gpt-recovery","name":"Recovery model","shortName":"Recovery model","provider":"codex","availability":"reconnect_required"}]}""",
                            )
                        } else previous(request)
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
            else {
                val original = f.api.commandResponse
                f.api.commandResponse = { request ->
                    if (request.requestUrl?.encodedPath == "/api/me/3rd-party-subscriptions") deny()
                    else original(request)
                }
            }
            f.composer.recover(target, RecoveryApiFixture.FAILURE)
            f.idle()
            assertTrue(rejected.get())
            assertTrue(f.remote.inputs.isEmpty())
            assertTrue(f.remote.resets.isEmpty())
            assertTrue(f.auth.get())
            val expected = if (denyChat) HistoryPhase.Missing else HistoryPhase.Ready
            assertEquals(expected, f.history.uiState.value.phase)
            assertEquals(denyChat, f.history.uiState.value.transcript == null)
        }
    }

    @Test
    fun inPlaceRefreshDoesNotAbortInFlightRecoverOperation() = recoveryTest { f ->
        val originalCommand = f.api.commandResponse
        withGate(
            install = { entered, release ->
                f.api.commandResponse = { request ->
                    if (
                        request.method == "POST" &&
                            request.requestUrl?.encodedPath == "/api/chat/events" &&
                            entered.complete(Unit)
                    ) {
                        release.await()
                    }
                    originalCommand(request)
                }
            },
        ) { entered, release ->
            assertEquals(2L, f.recovery.uiState.value.data?.account?.subscriptionResetCredits)
            val initialGeneration = f.recovery.generation
            f.composer.recover(target, RecoveryApiFixture.FAILURE)
            entered.await()

            f.remote.credits = 1
            revisitConversation(f.recovery)
            val refreshedMidRecover =
                f.recovery.uiState.first {
                    it.data?.account?.subscriptionResetCredits == 1L
                }
            assertEquals(ChatReadPhase.Ready, refreshedMidRecover.phase)
            assertEquals(initialGeneration, f.recovery.generation)

            release.countDown()
            f.idle()
            assertEquals(1, f.remote.inputs.size)
            assertEquals(1L, f.recovery.uiState.value.data?.account?.subscriptionResetCredits)
        }
    }

    @Test
    fun staticFailureCardsSkipNetworkReadsWhenConversationBecomesActiveAgain() {
        val foreground = MutableStateFlow(true)
        val recoveryReads = AtomicInteger()
        recoveryTest(
            retryWhenActive = foreground,
            before = { api, remote, _ ->
                remote.set(
                    RecoveryApiFixture.input(),
                    RecoveryApiFixture.failure("reconnect_required"),
                )
                countRecoveryReads(api, recoveryReads)
            },
        ) { f ->
            assertEquals(FailureKind.Settings, f.recovery.uiState.value.data?.classification?.kind)
            assertEquals(0, recoveryReads.get())

            revisitConversation(f.recovery)
            advanceUntilIdle()
            cycleForeground(foreground)
            advanceUntilIdle()
            assertEquals(0, recoveryReads.get())

            // Static Retryable failure cards also avoid redundant reads on revisit.
            val retryableRun = "dddddddd-dddd-4ddd-8ddd-dddddddddddd"
            f.remote.set(
                RecoveryApiFixture.input(1),
                RecoveryApiFixture.failure("reconnect_required", seq = 2),
                RecoveryApiFixture.input(3, run = retryableRun),
                RecoveryApiFixture.failure(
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

            revisitConversation(f.recovery)
            advanceUntilIdle()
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
            assertEquals(
                "google-a@example.test",
                f.recovery.uiState.value.data?.account?.accountEmail,
            )
            val initialReads = recoveryReads.get()

            // Hide conversation, then swap the failure while hidden: zero recovery reads while
            // hidden.
            f.recovery.showConversation(false)
            runCurrent()
            val secondRun = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
            f.remote.set(
                RecoveryApiFixture.input(1),
                RecoveryApiFixture.failure("usage_limit", seq = 2),
                RecoveryApiFixture.input(3, run = secondRun),
                RecoveryApiFixture.failure(
                    "usage_limit",
                    seq = 4,
                    id = "cccccccc-cccc-4ccc-8ccc-cccccccccccc",
                    run = secondRun,
                ),
            )
            f.refresh()
            advanceUntilIdle()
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
                    f.api.commandResponse = { request ->
                        if (request.requestUrl?.encodedPath == "/api/me/3rd-party-subscriptions") {
                            entered.complete(Unit)
                            release.await(5, TimeUnit.SECONDS)
                        }
                        previous(request)
                    }
                },
            ) { entered, release ->
                f.remote.subscriptions =
                    subscriptionsBody(
                        antigravitySubscription("google-b", resetAt = "2026-11-19T00:00:00.000Z"),
                    )
                revisitConversation(f.recovery)
                entered.await()

                foreground.value = false
                runCurrent()
                release.countDown()
                advanceUntilIdle()
                // Cancelled refresh must not publish google-b while backgrounded.
                assertEquals(
                    "google-a@example.test",
                    f.recovery.uiState.value.data?.account?.accountEmail,
                )

                // Returning to foreground refreshes cleanly.
                f.api.commandResponse = previous
                foreground.value = true
                val updated =
                    f.recovery.uiState.first {
                        it.data?.account?.accountEmail == "google-b@example.test"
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
            assertEquals(RecoveryApiFixture.FAILURE, validated.failure.id)
            assertTrue(recoveryReads.get() > 0)

            // Foregrounding completes the deferred read cleanly.
            foreground.value = true
            val ready = f.recovery.uiState.first { it.phase == ChatReadPhase.Ready }
            assertEquals(RecoveryApiFixture.FAILURE, ready.selection?.failureId)
        }
    }

    @Test
    fun confirmedResetSkipsContinuationWhenAQueuedAutomationExists() =
        recoveryTest(
            before = { _, remote, _ ->
                remote.set(
                    RecoveryApiFixture.input(),
                    RecoveryApiFixture.failure(),
                    historyEventWire(
                        "33333333-3333-4333-8333-333333333333",
                        3,
                        type = "input.automation",
                        payload =
                            """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Queued work"}]}}""",
                        run = null,
                    ),
                )
            },
        ) { f ->
            val selection = checkNotNull(f.recovery.selection())
            assertTrue(checkNotNull(f.recovery.uiState.value.data).hasQueuedMessage)
            f.composer.recover(target, RecoveryApiFixture.FAILURE, true)
            f.idle()
            assertEquals(1, f.remote.resets.size)
            assertTrue(f.remote.inputs.isEmpty())
            assertEquals(
                SubscriptionResetOutcome.RESET,
                f.composer.uiState.value.entry(target).recovery!!.outcome,
            )
            assertEquals(selection, f.composer.uiState.value.recoveryResetNewerMessage[target.key])
            assertFalse(target.key in f.composer.uiState.value.recoveryFailures)
        }

    @Test
    fun confirmedResetDetectsNewerServerPromptBeforeForegroundHistoryRefresh() = recoveryTest { f ->
        val selection = checkNotNull(f.recovery.selection())
        f.withHeldReset { entered, release ->
            f.composer.recover(target, RecoveryApiFixture.FAILURE, true)
            entered.await()
            f.remote.set(
                RecoveryApiFixture.input(),
                RecoveryApiFixture.failure(),
                RecoveryApiFixture.input(3),
            )
            release.countDown()
            f.idle()
            assertEquals(1, f.remote.resets.size)
            assertTrue(f.remote.inputs.isEmpty())
            assertEquals(
                selection,
                f.composer.uiState.value.recoveryResetNewerMessage[target.key],
            )
            assertFalse(target.key in f.composer.uiState.value.recoveryFailures)
        }
    }

    @Test
    fun assistantRecoveryValidateRetriesTransientFailure() {
        val failBillingOnce = AtomicBoolean(false)
        val billingAttempts = AtomicInteger()
        recoveryTest(
            before = { api, remote, _ ->
                remote.set(
                    RecoveryApiFixture.input(),
                    RecoveryApiFixture.failure(reason = "insufficient_credits"),
                )
                val previous = api.commandResponse
                api.commandResponse = { request ->
                    if (request.requestUrl?.encodedPath == "/api/billing/status") {
                        billingAttempts.incrementAndGet()
                        if (failBillingOnce.compareAndSet(true, false)) {
                            errorResponse("UNAVAILABLE", "Unavailable", 503)
                        } else previous(request)
                    } else previous(request)
                }
            },
        ) { f ->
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

    @Test
    fun realtimeBillingAndRunModelsRefreshActiveRecoveryThroughActionCards() {
        val billingReads = AtomicInteger()
        recoveryTest(
            before = { api, remote, _ ->
                remote.set(
                    RecoveryApiFixture.input(),
                    RecoveryApiFixture.failure(reason = "insufficient_credits"),
                )
                val previous = api.commandResponse
                api.commandResponse = { request ->
                    if (request.requestUrl?.encodedPath == "/api/billing/status") {
                        if (billingReads.incrementAndGet() >= 2) {
                            jsonResponse(
                                RecoveryApiFixture.billing.replace(
                                    "\"credits\":0",
                                    "\"credits\":42",
                                ),
                            )
                        } else previous(request)
                    } else previous(request)
                }
            },
        ) { f ->
            assertEquals(ChatReadPhase.Ready, f.recovery.uiState.value.phase)
            assertEquals(1, billingReads.get())

            val cardStore = ViewModelStore()
            val cards =
                ConversationActionCards.forTesting(
                        ConversationActionCardStores(recovery = f.recovery),
                    )
                    .also { cardStore.put("cards", it) }
            try {
                // Unrelated runModels event does not re-read billing status for a billing failure.
                cards.onChatChanges(ChatChanges(runModels = true))
                runCurrent()
                assertEquals(1, billingReads.get())

                // Billing realtime event refreshes billing recovery in place.
                cards.onChatChanges(ChatChanges(billing = true))
                val refreshed = f.recovery.uiState.first { it.data?.billing?.credits == 42.0 }
                assertEquals(2, billingReads.get())
                assertEquals(ChatReadPhase.Ready, refreshed.phase)
            } finally {
                cardStore.clear()
            }
        }

        recoveryTest { f ->
            assertEquals(2L, f.recovery.uiState.value.data?.account?.subscriptionResetCredits)
            val cardStore = ViewModelStore()
            val cards =
                ConversationActionCards.forTesting(
                        ConversationActionCardStores(recovery = f.recovery),
                    )
                    .also { cardStore.put("cards", it) }
            try {
                f.remote.credits = 1
                cards.onChatChanges(ChatChanges(runModels = true))
                val refreshed =
                    f.recovery.uiState.first {
                        it.data?.account?.subscriptionResetCredits == 1L
                    }
                assertEquals(ChatReadPhase.Ready, refreshed.phase)
            } finally {
                cardStore.clear()
            }
        }
    }
}
