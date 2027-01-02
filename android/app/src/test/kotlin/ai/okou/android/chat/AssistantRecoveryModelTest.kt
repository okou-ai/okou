@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.RecoveryApiFixture as RecoveryApi
import ai.okou.android.RecoveryApiFixture.Companion.FAILURE
import ai.okou.android.RecoveryApiFixture.Companion.failure as recoveryFailure
import ai.okou.android.RecoveryApiFixture.Companion.input as recoveryInput
import ai.okou.android.chat.RecoveryResetOutcome as ResetOutcome
import ai.okou.android.errorResponse
import ai.okou.android.runChatApiTest
import androidx.lifecycle.*
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

internal class AssistantRecoveryModelTest : AssistantRecoveryTestFixture() {
    private val Fixture.recoveryData
        get() = checkNotNull(recovery.uiState.value.data)

    private val Fixture.entry
        get() = composer.uiState.value.entry(target)

    private val Fixture.singleInputId
        get() = remote.inputs.single().str("clientEventId")

    private suspend fun Fixture.recoverAndWait(reset: Boolean = false, failure: String = FAILURE) {
        composer.recover(target, failure, reset)
        idle()
    }

    private suspend fun Fixture.checkResetAndWait(key: String) {
        composer.checkRecoveryReset(target, FAILURE, key)
        idle()
    }

    private fun Fixture.assertCounts(resets: Int, inputs: Int, label: String = "") {
        assertEquals(label, resets, remote.resets.size)
        assertEquals(label, inputs, remote.inputs.size)
    }

    private fun Fixture.assertNoWrites(label: String = "") = assertCounts(0, 0, label)

    private suspend fun Fixture.awaitReadyFailure(failureId: String) =
        checkNotNull(
            recovery.uiState
                .first { it.phase == ChatReadPhase.Ready && it.selection?.failureId == failureId }
                .data,
        )

    private fun Fixture.failSendWithLatch(message: String = "Lost response") =
        CompletableDeferred<Unit>().also { posted ->
            remote.send = {
                posted.complete(Unit)
                errorResponse("UNKNOWN", message, 503)
            }
        }

    private suspend fun Fixture.refreshRecovery() =
        recovery.refresh().let { recovery.uiState.first { it.phase == ChatReadPhase.Ready }.data }

    private suspend fun Fixture.withHeldSubscriptions(
        block: suspend (CompletableDeferred<Unit>, CountDownLatch) -> Unit,
    ) {
        val previous = api.commandResponse
        val hold = AtomicBoolean(true)
        withGate(
            install = { entered, release ->
                api.commandResponse = { request ->
                    if (
                        request.requestUrl?.encodedPath == "/api/me/model-providers" &&
                            hold.getAndSet(false)
                    ) {
                        entered.signalAndAwait { release.await() }
                    }
                    previous(request)
                }
            },
            block = block,
        )
    }

    @Test
    fun grokLimitUsesTheActiveMonthlyObservationWithoutOfferingACodexReset() {
        val reset = "2030-02-01T00:00:00Z"
        recoveryTest({ _, remote, _ ->
            remote.provider = "grok"
            remote.subscriptions =
                subscriptionsBody(
                    subscriptionJson("codex", true, type = "codex-oauth-token"),
                    """{"id":"standby","type":"grok","framework":"grok","isActive":false,"createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","needsReconnect":false,"lastRefreshErrorCode":null}""",
                    """{"id":"active","type":"grok","framework":"grok","isActive":true,"accountLabel":"Grok member","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","needsReconnect":false,"lastRefreshErrorCode":null,"subscriptionUsage":{"fiveHour":null,"weekly":null,"monthly":{"usedPercent":100,"remainingPercent":0,"resetAt":"$reset","windowSeconds":null}}}""",
                )
        }) { f ->
            val data = f.recoveryData
            assertEquals(RecoveryFramework.Grok, data.classification.framework)
            assertTrue(data.classification.canChangeModel)
            assertEquals("Grok member", data.usage.account?.visibleName)
            assertEquals(listOf(reset), data.usage.resetTimes)
            assertFalse(data.usage.canResetAccount)
            assertNull(data.usage.resetAccount)
            f.assertNoWrites()
        }
    }

    @Test
    fun removedFailedModelDoesNotAttributeItsLimitToTheCurrentCodexAccount() =
        recoveryTest({ _, remote, _ ->
            remote.set(recoveryInput(selectedModel = "grok-4.7"), recoveryFailure())
        }) { f ->
            assertTrue(f.recoveryData.classification.canChangeModel)
            assertNull(f.recoveryData.usage.account)
            assertNull(f.recoveryData.usage.resetAccount)
            f.assertNoWrites()
        }

    @Test
    fun googleAiRecoveryMatchesActiveAndNullActiveAccountsAndOutputErrorsWithoutPilot() {
        val resetAt = "2026-11-18T00:00:00.000Z"
        recoveryTest({ _, remote, _ ->
            remote.provider = "antigravity"
            remote.subscriptions =
                subscriptionsBody(
                    subscriptionJson("chatgpt", true, type = "codex-oauth-token"),
                    subscriptionJson("google-old", false),
                    subscriptionJson("google-active", true, "google@example.test", resetAt),
                )
        }) { f ->
            val active = f.recoveryData
            assertEquals(FailureKind.Usage, active.classification.kind)
            assertEquals(RecoveryFramework.Antigravity, active.classification.framework)
            assertEquals("google@example.test", active.usage.account?.accountEmail)
            assertEquals(listOf(resetAt), active.usage.resetTimes)
            assertTrue(active.classification.canContinue)
            assertNull(active.usage.resetAccount)
            assertEquals(0, f.remote.featureSwitchReads.get())

            // Nullable isActive (omitted / null) matches like ChatGPT and Claude while false is
            // skipped.
            f.remote.subscriptions =
                subscriptionsBody(
                    subscriptionJson("google-old", false),
                    subscriptionJson(
                        "google-null-active",
                        null,
                        "google-null@example.test",
                        resetAt,
                    ),
                )
            val nullActive = checkNotNull(f.refreshRecovery())
            assertEquals("google-null@example.test", nullActive.usage.account?.accountEmail)
            assertEquals(listOf(resetAt), nullActive.usage.resetTimes)
            assertNull(nullActive.usage.resetAccount)

            // AssistantFailure.Output on an Antigravity route classifies as
            // FailureKind.Subscription.
            val outputFailureId = UUID.randomUUID().toString()
            val outputRunId = UUID.randomUUID().toString()
            f.remote.set(
                recoveryInput(3, run = outputRunId),
                historyEventWire(
                    outputFailureId,
                    4,
                    type = "output.error",
                    payload = """{"error":"Antigravity upstream failure"}""",
                    run = outputRunId,
                ),
            )
            f.refresh()
            val outputRecovery = f.awaitReadyFailure(outputFailureId)
            assertEquals(FailureKind.Subscription, outputRecovery.classification.kind)
            assertEquals(RecoveryFramework.Antigravity, outputRecovery.classification.framework)
            assertTrue(outputRecovery.classification.canContinue)
            assertNull(outputRecovery.usage.resetAccount)
            assertEquals(0, f.remote.featureSwitchReads.get())
        }
    }

    @Test
    fun continueIsANewFrozenInputPreservesDraftAndRejectsDuplicateTaps() = recoveryTest { f ->
        f.composer.edit(target, "Preserve 草稿\n🙂")
        f.composer.recover(target, FAILURE)
        f.recoverAndWait()
        val wire = f.remote.inputs.single()
        assertEquals("continue", wire.str("prompt"))
        assertEquals("Preserve 草稿\n🙂", f.entry.text)
        assertNotEquals(FAILURE, wire.str("clientEventId"))
        UUID.fromString(wire.str("clientEventId"))
        assertFalse("model" in wire)
        assertEquals("fast", wire.getValue("runOptions").jsonObject.str("codexServiceTier"))
        val model =
            wire.getValue("userMessage").jsonObject.getValue("parts").jsonArray.last().jsonObject
        assertEquals("gpt-recovery", model.str("selectedModel"))
        runStep { f.composer.recover(target, FAILURE) }
        assertEquals(1, f.remote.inputs.size)
    }

    @Test
    fun uncertainResetRequiresExplicitSameKeyRetryEvenWhenCreditsDisappear() = recoveryTest { f ->
        val displayed = f.recoveryData.usage
        val reviewed = checkNotNull(displayed.resetAccount).reviewedRecoveryAccount()
        f.remote.reset = { errorResponse("UNKNOWN", "Lost outcome", 503) }
        f.composer.confirmRecoveryReset(target, FAILURE, reviewed)
        f.idle()
        val frozen = f.entry.recovery!!
        val request = checkNotNull(frozen.reset)
        assertEquals(reviewed.accountId, f.remote.resets.single().first)
        assertEquals(request.idempotencyKey, f.remote.resets.single().second.str("idempotencyKey"))
        assertEquals(displayed.resetTimes, request.windows)
        assertNull(frozen.outcome)
        assertEquals(frozen.selection, f.composer.uiState.value.recoveryFailures[target.key])
        assertTrue(f.remote.inputs.isEmpty())
        assertEquals(
            frozen.copy(send = null),
            f.journal.load(f.api.identity).journal.entries[target.key]!!.recovery,
        )
        f.remote.credits = 0
        f.remote.subscriptions =
            subscriptionsBody(
                """{"id":"${f.remote.account}","type":"codex-oauth-token","framework":"codex","isActive":true,"createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","accountEmail":"renamed@example.test","subscriptionResetCredits":0,"subscriptionUsage":{"fiveHour":{"usedPercent":100,"remainingPercent":0,"resetAt":"2026-11-18T00:00:00.000Z","windowSeconds":18000},"weekly":null},"needsReconnect":false,"lastRefreshErrorCode":null}""",
            )
        runStep { f.refreshRecovery() }
        assertNull(f.recoveryData.usage.resetAccount)
        assertEquals(1, f.remote.resets.size)
        f.recoverAndWait()
        assertEquals(1, f.remote.resets.size)
        f.remote.reset = { outcomeResponse("alreadyRedeemed") }
        f.checkResetAndWait("stale-key")
        assertEquals(1, f.remote.resets.size)
        f.checkResetAndWait(request.idempotencyKey)
        assertEquals(2, f.remote.resets.size)
        assertEquals(f.remote.resets[0], f.remote.resets[1])
        assertEquals(checkNotNull(frozen.send).clientEventId, f.singleInputId)
        assertEquals(ResetOutcome.ALREADYREDEEMED, f.entry.recovery!!.outcome)
    }

    @Test
    fun accountReplacementBeforeOrDuringResetRequiresANewDisplayedChoice() = runTest {
        val replacementAccount = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
        withRecovery { f ->
            val displayedAccount =
                checkNotNull(f.recoveryData.usage.resetAccount).reviewedRecoveryAccount()
            f.remote.account = replacementAccount
            f.refreshRecovery()
            f.composer.confirmRecoveryReset(target, FAILURE, displayedAccount)
            f.idle()
            f.assertNoWrites()
            val refreshedAccount =
                checkNotNull(f.recoveryData.usage.resetAccount).reviewedRecoveryAccount()
            f.composer.confirmRecoveryReset(
                target,
                FAILURE,
                refreshedAccount.copy(visibleName = "stale@example.test"),
            )
            f.idle()
            f.assertNoWrites()
            f.composer.confirmRecoveryReset(target, FAILURE, refreshedAccount)
            f.idle()
            assertEquals(f.remote.account, f.remote.resets.single().first)
            assertEquals(1, f.remote.inputs.size)
        }
        for (resetAgain in listOf(false, true)) withRecovery { f ->
            val label = "resetAgain=$resetAgain"
            f.withHeldReset { entered, release ->
                f.composer.recover(target, FAILURE, true)
                entered.await()
                f.remote.account = replacementAccount
                release.countDown()
                f.idle()
                assertTrue(label, f.remote.inputs.isEmpty())
                assertNull(label, f.entry.pending)
                val first = f.entry.recovery!!
                assertEquals(label, ResetOutcome.RESET, first.outcome)
                assertEquals(label, 1, f.remote.resets.size)
                f.refreshRecovery()
                assertEquals(label, f.remote.account, f.recoveryData.usage.account!!.id)
                f.recoverAndWait(reset = resetAgain)
                assertEquals(label, 1, f.remote.inputs.size)
                assertNotEquals(label, checkNotNull(first.send).clientEventId, f.singleInputId)
                if (resetAgain) {
                    assertEquals(label, 2, f.remote.resets.size)
                    assertEquals(label, f.remote.account, f.remote.resets.last().first)
                    assertNotEquals(
                        label,
                        f.remote.resets.first().second.getValue("idempotencyKey"),
                        f.remote.resets.last().second.getValue("idempotencyKey"),
                    )
                } else {
                    assertEquals(label, 1, f.remote.resets.size)
                    assertNull(label, f.entry.recovery!!.reset)
                }
            }
        }
    }

    @Test
    fun readFailuresLeaveHistoryAndDraftEditingUsableAndAuthFailureRetires() = recoveryTest { f ->
        f.remote.readStatus = 503
        f.recovery.refresh()
        f.recovery.uiState.first { it.phase == ChatReadPhase.Failed }
        f.composer.edit(target, "Editable during read failure")
        assertEquals(HistoryPhase.Ready, f.history.uiState.value.phase)
        assertEquals("Editable during read failure", f.entry.text)
        f.recoverAndWait(reset = true)
        assertTrue(f.remote.resets.isEmpty())
        f.remote.readStatus = 401
        f.recovery.refresh()
        f.retired.await()
        assertFalse(f.auth.get())
        assertTrue(f.remote.inputs.isEmpty())
    }

    @Test
    fun modelReplacementDuringHeldAccountReadKeepsHistoryAndDraftUsable() = recoveryTest { f ->
        f.withHeldSubscriptions { entered, release ->
            f.composer.recover(target, FAILURE, true)
            entered.await()
            f.composer.edit(target, "Edited while recovery waits")
            assertEquals(HistoryPhase.Ready, f.history.uiState.value.phase)
            val original = f.history.uiState.value.thread!!
            f.history.open(original.copy(selectedModel = "another-model"))
            f.recovery.uiState.first { it.selection?.model == "another-model" }
            f.history.open(original)
            f.recovery.uiState.first { it.selection?.model == original.selectedModel }
            release.countDown()
            f.idle()
            f.assertNoWrites()
            assertEquals("Edited while recovery waits", f.entry.text)
        }
    }

    @Test
    fun checkingAnUnknownResetAfterRestartKeepsItsKeyAndDropsTheUnconfirmedSend() =
        runChatApiTest { api ->
            val directory = temporary.newFolder()
            val restart = temporary.newFolder()
            lateinit var originalKey: String
            lateinit var abandonedEvent: String
            withRecovery(directory = directory, sharedApi = api) { f ->
                f.remote.reset = {
                    // The process can lose its next journal write after the provider spends the
                    // credit.
                    val saved =
                        checkNotNull(directory.listFiles()).single { it.extension == "json" }
                    saved.copyTo(restart.resolve(saved.name))
                    outcomeResponse("reset")
                }
                val posted = f.failSendWithLatch("Lost send response")
                f.composer.edit(target, "Restore this draft")
                f.composer.recover(target, FAILURE, true)
                posted.await()
                originalKey = checkNotNull(f.entry.recovery?.reset).idempotencyKey
                abandonedEvent = f.singleInputId
                f.owners.clear()
            }
            withRecovery(directory = restart, sharedApi = api) { f ->
                val entry = f.entry
                val attempt = checkNotNull(entry.recovery)
                assertNull(attempt.outcome)
                val reset = checkNotNull(attempt.reset)
                assertEquals(originalKey, reset.idempotencyKey)
                assertEquals("Restore this draft", entry.text)
                f.assertNoWrites()
                f.remote.reset = { outcomeResponse("alreadyRedeemed") }
                f.checkResetAndWait(originalKey)
                val (account, request) = f.remote.resets.single()
                assertEquals(reset.accountId, account)
                assertEquals(originalKey, request.str("idempotencyKey"))
                assertNotEquals(abandonedEvent, f.singleInputId)
            }
        }

    private fun claudeUsageWindowJson(
        remainingPercent: Int?,
        resetAt: String?,
        windowSeconds: Int,
    ): String {
        val used = remainingPercent?.let { 100 - it }?.toString() ?: "null"
        val remaining = remainingPercent?.toString() ?: "null"
        val reset = resetAt?.let { "\"$it\"" } ?: "null"
        return """{"usedPercent":$used,"remainingPercent":$remaining,"resetAt":$reset,"windowSeconds":$windowSeconds}"""
    }

    private fun claudeModelWindowJson(
        key: String,
        label: String,
        remainingPercent: Int? = 0,
        resetAt: String?,
    ): String {
        val used = remainingPercent?.let { 100 - it }?.toString() ?: "null"
        val remaining = remainingPercent?.toString() ?: "null"
        val reset = resetAt?.let { "\"$it\"" } ?: "null"
        return """{"key":"$key","label":"$label","usedPercent":$used,"remainingPercent":$remaining,"resetAt":$reset,"windowSeconds":604800}"""
    }

    private fun claudeSubscriptionJson(
        fiveHour: String? = null,
        weekly: String? = null,
        modelWindows: List<String> = emptyList(),
    ): String {
        val five = fiveHour ?: "null"
        val week = weekly ?: "null"
        val models = modelWindows.joinToString(",", "[", "]")
        return """{"id":"claude-active","type":"claude-code-oauth-token","framework":"claude-code","isActive":true,"createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","accountEmail":"claude@example.test","needsReconnect":false,"lastRefreshErrorCode":null,"subscriptionUsage":{"fiveHour":$five,"weekly":$week,"modelWindows":$models}}"""
    }

    private suspend fun Fixture.appendOutputError(
        seqStart: Long,
        error: String,
    ): FailureRecoveryData {
        val runId = UUID.randomUUID().toString()
        val failureId = UUID.randomUUID().toString()
        remote.set(
            recoveryInput(seqStart, run = runId),
            historyEventWire(
                failureId,
                seqStart + 1,
                type = "output.error",
                payload = """{"error":"$error"}""",
                run = runId,
            ),
        )
        refresh()
        return awaitReadyFailure(failureId)
    }

    @Test
    fun claudeModelLimitMatchesOpusAndSonnetIndependentlyOfWindowOrderAndNeverSubstitutes() {
        val opusReset = "2026-12-28T10:00:00.000Z"
        val sonnetReset = "2026-12-29T18:30:00.000Z"
        val fiveHourReset = "2026-12-26T15:00:00.000Z"
        val weeklyReset = "2026-12-30T00:00:00.000Z"
        val initialFailureId = UUID.randomUUID().toString()
        val initialRunId = UUID.randomUUID().toString()
        recoveryTest({ _, remote, _ ->
            remote.provider = "claude-code-oauth-token"
            remote.subscriptions =
                subscriptionsBody(
                    claudeSubscriptionJson(
                        modelWindows = listOf(claudeModelWindowJson("opus", "Opus", 0, opusReset)),
                    ),
                )
            remote.set(
                recoveryInput(1, run = initialRunId),
                historyEventWire(
                    initialFailureId,
                    2,
                    type = "output.error",
                    payload = """{"error":"You’ve hit your Opus limit"}""",
                    run = initialRunId,
                ),
            )
        }) { f ->
            // Reproduction case: single exhausted Opus window without general windows.
            val opusOnly = f.recoveryData
            assertEquals(FailureKind.Usage, opusOnly.classification.kind)
            assertEquals(RecoveryFramework.Claude, opusOnly.classification.framework)
            assertEquals(RecoveryLimit.Model, opusOnly.classification.limit)
            assertEquals("opus", opusOnly.classification.limitModel)
            assertEquals(listOf(opusReset), opusOnly.usage.resetTimes)
            assertTrue(opusOnly.canSend)
            assertNull(opusOnly.usage.resetAccount)

            // Opus and Sonnet together with distinct times.
            f.remote.subscriptions =
                subscriptionsBody(
                    claudeSubscriptionJson(
                        modelWindows =
                            listOf(
                                claudeModelWindowJson("opus", "Opus", 0, opusReset),
                                claudeModelWindowJson("sonnet", "Sonnet", 0, sonnetReset),
                            ),
                    ),
                )
            val opusMatched = checkNotNull(f.refreshRecovery())
            assertEquals(listOf(opusReset), opusMatched.usage.resetTimes)

            val sonnetMatched = f.appendOutputError(3, "You've hit your Sonnet 4 limit")
            assertEquals(RecoveryLimit.Model, sonnetMatched.classification.limit)
            assertEquals("sonnet", sonnetMatched.classification.limitModel)
            assertEquals(listOf(sonnetReset), sonnetMatched.usage.resetTimes)

            // Reversed window order still resolves Opus to its own reset time.
            f.remote.subscriptions =
                subscriptionsBody(
                    claudeSubscriptionJson(
                        modelWindows =
                            listOf(
                                claudeModelWindowJson("sonnet", "Sonnet", 0, sonnetReset),
                                claudeModelWindowJson("opus", "Opus", 0, opusReset),
                            ),
                    ),
                )
            val reversedOpus = f.appendOutputError(5, "You’ve hit your Opus limit")
            assertEquals(listOf(opusReset), reversedOpus.usage.resetTimes)

            // Missing match never substitutes another model or general window.
            f.remote.subscriptions =
                subscriptionsBody(
                    claudeSubscriptionJson(
                        fiveHour = claudeUsageWindowJson(0, fiveHourReset, 18_000),
                        weekly = claudeUsageWindowJson(0, weeklyReset, 604_800),
                        modelWindows =
                            listOf(claudeModelWindowJson("sonnet", "Sonnet", 0, sonnetReset)),
                    ),
                )
            assertEquals(emptyList<String>(), checkNotNull(f.refreshRecovery()).usage.resetTimes)

            // Missing or invalid time on the matching family yields no renewal time.
            f.remote.subscriptions =
                subscriptionsBody(
                    claudeSubscriptionJson(
                        weekly = claudeUsageWindowJson(0, weeklyReset, 604_800),
                        modelWindows =
                            listOf(
                                claudeModelWindowJson("opus", "Opus", 0, null),
                                claudeModelWindowJson("sonnet", "Sonnet", 0, sonnetReset),
                            ),
                    ),
                )
            assertEquals(emptyList<String>(), checkNotNull(f.refreshRecovery()).usage.resetTimes)

            f.remote.subscriptions =
                subscriptionsBody(
                    claudeSubscriptionJson(
                        modelWindows =
                            listOf(
                                claudeModelWindowJson("opus", "Opus", 0, "unavailable"),
                                claudeModelWindowJson("sonnet", "Sonnet", 0, sonnetReset),
                            ),
                    ),
                )
            assertEquals(emptyList<String>(), checkNotNull(f.refreshRecovery()).usage.resetTimes)

            // Ambiguous multi-family message omits renewal times even when all windows are timed.
            f.remote.subscriptions =
                subscriptionsBody(
                    claudeSubscriptionJson(
                        weekly = claudeUsageWindowJson(0, weeklyReset, 604_800),
                        modelWindows =
                            listOf(
                                claudeModelWindowJson("opus", "Opus", 0, opusReset),
                                claudeModelWindowJson("sonnet", "Sonnet", 0, sonnetReset),
                            ),
                    ),
                )
            val ambiguous = f.appendOutputError(7, "Claude usage limit reached for Opus and Sonnet")
            assertEquals(RecoveryLimit.Model, ambiguous.classification.limit)
            assertNull(ambiguous.classification.limitModel)
            assertEquals(emptyList<String>(), ambiguous.usage.resetTimes)
            assertNull(ambiguous.usage.resetAccount)

            // Continuation stays available and never invokes a subscription reset.
            f.recoverAndWait(failure = ambiguous.failure.id)
            f.assertCounts(resets = 0, inputs = 1)
            assertEquals("continue", f.remote.inputs.single().str("prompt"))
        }
    }

    @Test
    fun claudeExhaustedWeeklyWindowNeverSubstitutesForModelLimitsAndPreservesGeneralLimits() {
        val fiveHourReset = "2026-12-26T15:00:00.000Z"
        val weeklyReset = "2026-12-30T00:00:00.000Z"
        val opusReset = "2026-12-28T10:00:00.000Z"
        val sonnetReset = "2026-12-29T18:30:00.000Z"
        val initialFailureId = UUID.randomUUID().toString()
        val initialRunId = UUID.randomUUID().toString()
        recoveryTest({ _, remote, _ ->
            remote.provider = "claude-code-oauth-token"
            remote.subscriptions =
                subscriptionsBody(
                    claudeSubscriptionJson(
                        fiveHour = claudeUsageWindowJson(80, fiveHourReset, 18_000),
                        weekly = claudeUsageWindowJson(0, weeklyReset, 604_800),
                        modelWindows =
                            listOf(
                                claudeModelWindowJson("opus", "Opus", 60, opusReset),
                                claudeModelWindowJson("sonnet", "Sonnet", 40, sonnetReset),
                            ),
                    ),
                )
            remote.set(
                recoveryInput(1, run = initialRunId),
                historyEventWire(
                    initialFailureId,
                    2,
                    type = "output.error",
                    payload = """{"error":"You’ve hit your Opus limit"}""",
                    run = initialRunId,
                ),
            )
        }) { f ->
            // Explicit Opus limit keeps Opus's own time even when overall weekly is exhausted.
            assertEquals(listOf(opusReset), f.recoveryData.usage.resetTimes)

            // When Opus lacks a reset time, exhausted overall weekly is never substituted.
            f.remote.subscriptions =
                subscriptionsBody(
                    claudeSubscriptionJson(
                        fiveHour = claudeUsageWindowJson(80, fiveHourReset, 18_000),
                        weekly = claudeUsageWindowJson(0, weeklyReset, 604_800),
                        modelWindows =
                            listOf(
                                claudeModelWindowJson("opus", "Opus", 60, null),
                                claudeModelWindowJson("sonnet", "Sonnet", 40, sonnetReset),
                            ),
                    ),
                )
            assertEquals(emptyList<String>(), checkNotNull(f.refreshRecovery()).usage.resetTimes)

            // Explicit general limits and unknown limits keep their existing behavior.
            val weekly = f.appendOutputError(3, "You’ve hit your weekly limit")
            assertEquals(RecoveryLimit.Weekly, weekly.classification.limit)
            assertNull(weekly.classification.limitModel)
            assertEquals(listOf(weeklyReset), weekly.usage.resetTimes)

            val fiveHour = f.appendOutputError(5, "You’ve hit your 5-hour limit")
            assertEquals(RecoveryLimit.FiveHour, fiveHour.classification.limit)
            assertNull(fiveHour.classification.limitModel)
            assertEquals(listOf(fiveHourReset), fiveHour.usage.resetTimes)

            // Exhausted weekly must not clamp unexhausted 5-hour or leak model windows on Unknown.
            val unknownOutput = f.appendOutputError(7, "Claude Code rate limit reached")
            assertEquals(RecoveryLimit.Unknown, unknownOutput.classification.limit)
            assertNull(unknownOutput.classification.limitModel)
            assertEquals(listOf(weeklyReset), unknownOutput.usage.resetTimes)

            val runFailureId = UUID.randomUUID().toString()
            val runFailureRunId = UUID.randomUUID().toString()
            f.remote.set(
                recoveryInput(9, run = runFailureRunId),
                recoveryFailure("usage_limit", seq = 10, id = runFailureId, run = runFailureRunId),
            )
            f.refresh()
            val unknownRun = f.awaitReadyFailure(runFailureId)
            assertEquals(RecoveryLimit.Unknown, unknownRun.classification.limit)
            assertNull(unknownRun.classification.limitModel)
            assertEquals(listOf(weeklyReset), unknownRun.usage.resetTimes)
        }
    }
}

class AssistantFailureTest {
    private fun checkpoint(vararg wire: String): HistoryCheckpoint {
        val rows = wire.map(HistoryEvent::decode)
        val cursor = HistoryCursor(rows.last().id, rows.last().seqId)
        return HistoryCheckpoint(CHAT_PERSONAL, rows, cursor)
    }

    @Test
    fun hasNewerMessageAfterFailureDetectsQueuedAndDeliveredMessagesOnly() {
        val input = recoveryInput()
        val failure = recoveryFailure()
        val queuedPrompt =
            promptPayloadWire("queued-prompt", 3, """{"prompt":"Follow-up"}""", run = null)
        val cancelled = historyEventWire("cancelled", 3, type = "run.cancelled", payload = "{}")
        val payload = """{"error":"Rejected"}"""
        val rejected = historyEventWire("rejected", 4, type = "input.rejected", payload = payload)

        fun hasNewer(vararg wire: String) =
            hasNewerMessageAfterFailure(checkpoint(*wire), failureId = FAILURE)

        assertFalse(hasNewer(input, failure))
        assertFalse(hasNewer(input, failure, cancelled, rejected))
        assertTrue(hasNewer(input, failure, RecoveryApi.queuedAutomation("queued-automation")))
        assertTrue(hasNewer(input, failure, queuedPrompt))
        assertTrue(hasNewer(input, failure, recoveryInput(3)))
    }
}
