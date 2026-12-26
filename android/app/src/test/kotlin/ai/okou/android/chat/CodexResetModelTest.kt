package ai.okou.android.chat

import ai.okou.android.SuspendGate
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.RequiredUpdate
import ai.okou.android.api.httpError
import ai.okou.android.chat.CodexResetModel.Phase
import ai.okou.android.completeOnExit
import ai.okou.android.runStep
import ai.okou.android.settings.ModelAccountSubscription
import ai.okou.android.settings.SubscriptionResetOutcome
import ai.okou.android.settings.SubscriptionResetResult
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CodexResetModelTest {
    @Test
    fun ordinaryDeniedReadClearsAccountCancelsQueuedReadAndRecoversOnExplicitTriggers() = runTest {
        val request = ConversationWorkspaceRequest.Reset("denied-account", "denied-op")
        var reads = 0
        var mode = "initial"
        val denyGate = SuspendGate()
        val service =
            fakeService(
                onSubscription = { accountId ->
                    reads++
                    when (mode) {
                        "initial" -> resettableCodexSubscription(accountId, "initial@example.test")
                        "deny-gated" -> {
                            denyGate.hold()
                            throw httpError(403)
                        }
                        "deny" -> throw httpError(403)
                        "transient" -> throw httpError(503)
                        "restored-resync" ->
                            resettableCodexSubscription(accountId, "restored-resync@example.test")
                        "restored-lifecycle" ->
                            resettableCodexSubscription(
                                accountId,
                                "restored-lifecycle@example.test",
                            )
                        else -> error("Unexpected mode: $mode")
                    }
                },
            )
        withModel(service) { model ->
            completeOnExit(denyGate.release) {
                runStep { model.activate(request) }
                assertEquals(Phase.Ready, model.state.value[request]?.phase)
                assertEquals(
                    "initial@example.test",
                    model.state.value[request]?.account?.accountEmail,
                )
                assertEquals(1, reads)

                mode = "deny-gated"
                runStep { model.onChatChanges(ChatChanges(resync = true)) }
                denyGate.started.await()
                runStep { model.onChatChanges(ChatChanges(resync = true)) }
                runStep { model.onChatChanges(ChatChanges(runModels = true)) }
                runStep { denyGate.release.complete(Unit) }
                advanceUntilIdle()

                val denied = requireNotNull(model.state.value[request])
                assertEquals(Phase.Unavailable, denied.phase)
                assertNull(denied.account)
                assertFalse(denied.removed)
                assertEquals(2, reads)

                mode = "transient"
                runStep { model.onChatChanges(ChatChanges(resync = true)) }
                advanceUntilIdle()
                val stillDenied = requireNotNull(model.state.value[request])
                assertEquals(Phase.Unavailable, stillDenied.phase)
                assertNull(stillDenied.account)
                assertFalse(stillDenied.removed)
                assertEquals(5, reads)

                mode = "restored-resync"
                runStep { model.onChatChanges(ChatChanges(resync = true)) }
                val recoveredByResync = requireNotNull(model.state.value[request])
                assertEquals(Phase.Ready, recoveredByResync.phase)
                assertEquals(
                    "restored-resync@example.test",
                    recoveredByResync.account?.accountEmail,
                )
                assertFalse(recoveredByResync.removed)
                assertEquals(6, reads)

                mode = "deny"
                runStep { model.onChatChanges(ChatChanges(runModels = true)) }
                val deniedAgain = requireNotNull(model.state.value[request])
                assertEquals(Phase.Unavailable, deniedAgain.phase)
                assertNull(deniedAgain.account)
                assertFalse(deniedAgain.removed)
                assertEquals(7, reads)

                mode = "restored-lifecycle"
                runStep { model.deactivate(request) }
                assertEquals(Phase.Unavailable, model.state.value[request]?.phase)
                assertNull(model.state.value[request]?.account)
                runStep { model.activate(request) }
                val recoveredByLifecycle = requireNotNull(model.state.value[request])
                assertEquals(Phase.Ready, recoveredByLifecycle.phase)
                assertEquals(
                    "restored-lifecycle@example.test",
                    recoveredByLifecycle.account?.accountEmail,
                )
                assertEquals(8, reads)
            }
        }
    }

    @Test
    fun ordinaryConfirmedRemovalClearsAccountCancelsQueuedReadAndStaysTerminal() = runTest {
        val mismatch = resettableCodexSubscription("other-account", "other@example.test")
        val scenarios =
            listOf<Pair<String, () -> ModelAccountSubscription>>(
                "404" to { throw httpError(404) },
                "410" to { throw httpError(410) },
                "mismatch" to { mismatch },
            )
        for ((name, failWith) in scenarios) {
            val request = ConversationWorkspaceRequest.Reset("removed-$name", "op-$name")
            var reads = 0
            var restored = false
            val gate = SuspendGate()
            val service =
                fakeService(
                    onSubscription = { accountId ->
                        when (++reads) {
                            1 -> resettableCodexSubscription(accountId, "loaded-$name@example.test")
                            2 -> {
                                gate.hold()
                                failWith()
                            }
                            else ->
                                if (restored) {
                                    resettableCodexSubscription(accountId, "back@example.test")
                                } else {
                                    error("Unexpected read $reads for $name")
                                }
                        }
                    },
                )
            withModel(service) { model ->
                completeOnExit(gate.release) {
                    runStep { model.activate(request) }
                    assertEquals(Phase.Ready, model.state.value[request]?.phase)

                    runStep { model.onChatChanges(ChatChanges(resync = true)) }
                    gate.started.await()
                    runStep { model.onChatChanges(ChatChanges(resync = true)) }
                    runStep { gate.release.complete(Unit) }
                    advanceUntilIdle()

                    val removed = requireNotNull(model.state.value[request])
                    assertEquals(Phase.Unavailable, removed.phase)
                    assertNull(removed.account)
                    assertTrue(removed.removed)
                    assertEquals(2, reads)

                    restored = true
                    runStep { model.onChatChanges(ChatChanges(resync = true)) }
                    runStep { model.onChatChanges(ChatChanges(runModels = true)) }
                    runStep { model.deactivate(request) }
                    runStep { model.activate(request) }
                    advanceUntilIdle()

                    val afterTriggers = requireNotNull(model.state.value[request])
                    assertEquals(Phase.Unavailable, afterTriggers.phase)
                    assertNull(afterTriggers.account)
                    assertTrue(afterTriggers.removed)
                    assertEquals(2, reads)
                }
            }
        }
    }

    @Test
    fun ordinarySessionFailureClearsAccountCancelsQueuedReadAndReportsFailure() = runTest {
        val failures =
            listOf(
                httpError(401),
                ApiFailure.Unauthenticated(),
                ApiFailure.UpdateRequired(RequiredUpdate("0.4.0")),
            )
        for ((index, failure) in failures.withIndex()) {
            val request = ConversationWorkspaceRequest.Reset("session-$index", "op-$index")
            var reads = 0
            val gate = SuspendGate()
            val reported = mutableListOf<ApiFailure>()
            val service =
                fakeService(
                    onSubscription = { accountId ->
                        when (++reads) {
                            1 -> resettableCodexSubscription(accountId, "active@example.test")
                            2 -> {
                                gate.hold()
                                throw failure
                            }
                            else -> error("Unexpected read $reads")
                        }
                    },
                )
            withModel(service, onFailure = { reported += it }) { model ->
                completeOnExit(gate.release) {
                    runStep { model.activate(request) }
                    assertEquals(Phase.Ready, model.state.value[request]?.phase)

                    runStep { model.onChatChanges(ChatChanges(resync = true)) }
                    gate.started.await()
                    runStep { model.onChatChanges(ChatChanges(resync = true)) }
                    runStep { gate.release.complete(Unit) }
                    advanceUntilIdle()

                    val entry = requireNotNull(model.state.value[request])
                    assertEquals(Phase.Unavailable, entry.phase)
                    assertNull(entry.account)
                    assertFalse(entry.removed)
                    assertEquals(2, reads)
                    assertEquals(listOf(failure), reported)
                }
            }
        }
    }

    @Test
    fun ordinaryTransientReadFailurePreservesAuthorizedAccount() = runTest {
        val request = ConversationWorkspaceRequest.Reset("transient-account", "transient-op")
        var mode = "initial"
        val service =
            fakeService(
                onSubscription = { accountId ->
                    when (mode) {
                        "initial" -> resettableCodexSubscription(accountId, "keep@example.test")
                        "503" -> throw httpError(503)
                        "network" -> throw ApiFailure.Network(IOException("offline"))
                        "fresh" -> resettableCodexSubscription(accountId, "fresh@example.test")
                        else -> error("Unexpected mode: $mode")
                    }
                },
            )
        withModel(service) { model ->
            runStep { model.activate(request) }
            assertEquals("keep@example.test", model.state.value[request]?.account?.accountEmail)

            mode = "503"
            runStep { model.onChatChanges(ChatChanges(resync = true)) }
            advanceUntilIdle()
            assertEquals(Phase.ReadFailed, model.state.value[request]?.phase)
            assertEquals("keep@example.test", model.state.value[request]?.account?.accountEmail)

            mode = "network"
            runStep { model.onChatChanges(ChatChanges(resync = true)) }
            advanceUntilIdle()
            assertEquals(Phase.ReadFailed, model.state.value[request]?.phase)
            assertEquals("keep@example.test", model.state.value[request]?.account?.accountEmail)

            mode = "fresh"
            runStep { model.onChatChanges(ChatChanges(resync = true)) }
            assertEquals(Phase.Ready, model.state.value[request]?.phase)
            assertEquals("fresh@example.test", model.state.value[request]?.account?.accountEmail)
        }
    }

    @Test
    fun lateCancelledReadResultDoesNotRestoreClearedAccountOnOrdinaryOrCompletedPaths() = runTest {
        val ordinary = ConversationWorkspaceRequest.Reset("late-ordinary", "late-ordinary-op")
        var ordinaryCalls = 0
        val ordinaryStaleStarted = CompletableDeferred<Unit>()
        val releaseOrdinaryStale = CompletableDeferred<Unit>()
        val ordinaryService =
            fakeService(
                onSubscription = { accountId ->
                    when (++ordinaryCalls) {
                        1 -> resettableCodexSubscription(accountId, "initial@example.test")
                        2 -> {
                            ordinaryStaleStarted.complete(Unit)
                            withContext(NonCancellable) {
                                releaseOrdinaryStale.await()
                                resettableCodexSubscription(accountId, "stale@example.test")
                            }
                        }
                        else -> throw httpError(403)
                    }
                },
            )
        withModel(ordinaryService) { model ->
            completeOnExit(releaseOrdinaryStale) {
                runStep { model.activate(ordinary) }
                assertEquals(Phase.Ready, model.state.value[ordinary]?.phase)

                runStep { model.onChatChanges(ChatChanges(resync = true)) }
                ordinaryStaleStarted.await()
                runStep { model.deactivate(ordinary) }
                runStep { model.activate(ordinary) }
                assertEquals(Phase.Unavailable, model.state.value[ordinary]?.phase)
                assertNull(model.state.value[ordinary]?.account)

                releaseOrdinaryStale.complete(Unit)
                runCurrent()
                assertEquals(Phase.Unavailable, model.state.value[ordinary]?.phase)
                assertNull(model.state.value[ordinary]?.account)
            }
        }

        val completed = ConversationWorkspaceRequest.Reset("late-completed", "late-completed-op")
        var completedCalls = 0
        val completedStaleStarted = CompletableDeferred<Unit>()
        val releaseCompletedStale = CompletableDeferred<Unit>()
        val completedService =
            fakeService(
                onSubscription = { accountId ->
                    when (++completedCalls) {
                        1,
                        2 -> resettableCodexSubscription(accountId, "done@example.test")
                        3 -> {
                            completedStaleStarted.complete(Unit)
                            withContext(NonCancellable) {
                                releaseCompletedStale.await()
                                resettableCodexSubscription(accountId, "stale-done@example.test")
                            }
                        }
                        else -> throw httpError(404)
                    }
                },
                onReset = { _, _ -> SubscriptionResetResult(SubscriptionResetOutcome.RESET) },
            )
        withModel(completedService) { model ->
            completeOnExit(releaseCompletedStale) {
                runStep { model.activate(completed) }
                val account = requireNotNull(model.state.value[completed]?.account)
                runStep { model.reset(completed, account) }
                assertEquals(Phase.ResetDone, model.state.value[completed]?.phase)

                runStep { model.onChatChanges(ChatChanges(resync = true)) }
                completedStaleStarted.await()
                runStep { model.deactivate(completed) }
                runStep { model.activate(completed) }
                val removed = requireNotNull(model.state.value[completed])
                assertEquals(Phase.ResetDone, removed.phase)
                assertEquals(SubscriptionResetOutcome.RESET, removed.outcome)
                assertNull(removed.account)
                assertTrue(removed.removed)

                releaseCompletedStale.complete(Unit)
                runCurrent()
                val settled = requireNotNull(model.state.value[completed])
                assertEquals(Phase.ResetDone, settled.phase)
                assertEquals(SubscriptionResetOutcome.RESET, settled.outcome)
                assertNull(settled.account)
                assertTrue(settled.removed)
            }
        }
    }

    @Test
    fun completedResetClearsAccountOnDenialAndRemovalWhilePreservingOutcome() = runTest {
        val request = ConversationWorkspaceRequest.Reset("done-account", "done-op")
        var reads = 0
        var mode = "ready"
        val denyGate = SuspendGate()
        val removeGate = SuspendGate()
        val service =
            fakeService(
                onSubscription = { accountId ->
                    reads++
                    when (mode) {
                        "ready" ->
                            resettableCodexSubscription(accountId, "after-reset@example.test")
                        "deny-gated" -> {
                            denyGate.hold()
                            throw httpError(403)
                        }
                        "transient" -> throw httpError(503)
                        "restored" ->
                            resettableCodexSubscription(accountId, "restored@example.test")
                        "remove-gated" -> {
                            removeGate.hold()
                            throw httpError(404)
                        }
                        else -> error("Unexpected mode: $mode")
                    }
                },
                onReset = { _, _ -> SubscriptionResetResult(SubscriptionResetOutcome.RESET) },
            )
        withModel(service) { model ->
            completeOnExit(denyGate.release, removeGate.release) {
                runStep { model.activate(request) }
                val initial = requireNotNull(model.state.value[request]?.account)
                runStep { model.reset(request, initial) }
                assertEquals(Phase.ResetDone, model.state.value[request]?.phase)
                assertEquals(SubscriptionResetOutcome.RESET, model.state.value[request]?.outcome)
                assertEquals(2, reads)

                mode = "deny-gated"
                runStep { model.onChatChanges(ChatChanges(resync = true)) }
                denyGate.started.await()
                runStep { model.onChatChanges(ChatChanges(resync = true)) }
                runStep { denyGate.release.complete(Unit) }
                advanceUntilIdle()

                val denied = requireNotNull(model.state.value[request])
                assertEquals(Phase.ResetDone, denied.phase)
                assertEquals(SubscriptionResetOutcome.RESET, denied.outcome)
                assertNull(denied.account)
                assertFalse(denied.removed)
                assertEquals(3, reads)

                mode = "transient"
                runStep { model.onChatChanges(ChatChanges(resync = true)) }
                advanceUntilIdle()
                assertNull(model.state.value[request]?.account)
                assertEquals(SubscriptionResetOutcome.RESET, model.state.value[request]?.outcome)
                assertEquals(6, reads)

                mode = "restored"
                runStep { model.deactivate(request) }
                runStep { model.activate(request) }
                val restored = requireNotNull(model.state.value[request])
                assertEquals(Phase.ResetDone, restored.phase)
                assertEquals(SubscriptionResetOutcome.RESET, restored.outcome)
                assertEquals("restored@example.test", restored.account?.accountEmail)
                assertFalse(restored.removed)
                assertEquals(7, reads)

                mode = "transient"
                runStep { model.onChatChanges(ChatChanges(resync = true)) }
                advanceUntilIdle()
                assertEquals(
                    "restored@example.test",
                    model.state.value[request]?.account?.accountEmail,
                )
                assertEquals(SubscriptionResetOutcome.RESET, model.state.value[request]?.outcome)
                assertEquals(10, reads)

                mode = "remove-gated"
                runStep { model.onChatChanges(ChatChanges(resync = true)) }
                removeGate.started.await()
                runStep { model.onChatChanges(ChatChanges(resync = true)) }
                runStep { removeGate.release.complete(Unit) }
                advanceUntilIdle()

                val removed = requireNotNull(model.state.value[request])
                assertEquals(Phase.ResetDone, removed.phase)
                assertEquals(SubscriptionResetOutcome.RESET, removed.outcome)
                assertNull(removed.account)
                assertTrue(removed.removed)
                assertEquals(11, reads)

                mode = "restored"
                runStep { model.onChatChanges(ChatChanges(resync = true)) }
                runStep { model.deactivate(request) }
                runStep { model.activate(request) }
                advanceUntilIdle()
                assertNull(model.state.value[request]?.account)
                assertEquals(SubscriptionResetOutcome.RESET, model.state.value[request]?.outcome)
                assertTrue(model.state.value[request]?.removed == true)
                assertEquals(11, reads)
            }
        }
    }

    @Test
    fun completedResetSessionFailureClearsAccountCancelsQueuedReadAndPreservesOutcome() = runTest {
        val request = ConversationWorkspaceRequest.Reset("done-session", "done-session-op")
        var reads = 0
        val gate = SuspendGate()
        val reported = mutableListOf<ApiFailure>()
        val unauthorized = httpError(401)
        val service =
            fakeService(
                onSubscription = { accountId ->
                    when (++reads) {
                        1,
                        2 -> resettableCodexSubscription(accountId, "done@example.test")
                        3 -> {
                            gate.hold()
                            throw unauthorized
                        }
                        else -> error("Unexpected read $reads")
                    }
                },
                onReset = { _, _ -> SubscriptionResetResult(SubscriptionResetOutcome.RESET) },
            )
        withModel(service, onFailure = { reported += it }) { model ->
            completeOnExit(gate.release) {
                runStep { model.activate(request) }
                val account = requireNotNull(model.state.value[request]?.account)
                runStep { model.reset(request, account) }
                assertEquals(Phase.ResetDone, model.state.value[request]?.phase)

                runStep { model.onChatChanges(ChatChanges(resync = true)) }
                gate.started.await()
                runStep { model.onChatChanges(ChatChanges(resync = true)) }
                runStep { gate.release.complete(Unit) }
                advanceUntilIdle()

                val entry = requireNotNull(model.state.value[request])
                assertEquals(Phase.ResetDone, entry.phase)
                assertEquals(SubscriptionResetOutcome.RESET, entry.outcome)
                assertNull(entry.account)
                assertFalse(entry.removed)
                assertEquals(3, reads)
                assertEquals(listOf<ApiFailure>(unauthorized), reported)
            }
        }
    }

    @Test
    fun rejectedWritePreservesAuthorizedAccountAndUncertainWritePreservesOriginalIdentity() =
        runTest {
            val rejected = ConversationWorkspaceRequest.Reset("write-reject", "write-reject-op")
            var readCount = 0
            var readMode = "ok"
            var writeError: ApiFailure = httpError(403)
            val rejectedService =
                fakeService(
                    onSubscription = { accountId ->
                        readCount++
                        when (readMode) {
                            "ok" -> resettableCodexSubscription(accountId, "readable@example.test")
                            "404" -> throw httpError(404)
                            else -> error("Unexpected read mode: $readMode")
                        }
                    },
                    onReset = { _, _ -> throw writeError },
                )
            withModel(rejectedService) { model ->
                runStep { model.activate(rejected) }
                val account = requireNotNull(model.state.value[rejected]?.account)
                assertEquals(1, readCount)

                runStep { model.reset(rejected, account) }
                val after403Write = requireNotNull(model.state.value[rejected])
                assertEquals(Phase.ReadFailed, after403Write.phase)
                assertEquals("readable@example.test", after403Write.account?.accountEmail)
                assertEquals(1, readCount)

                runStep { model.onChatChanges(ChatChanges(resync = true)) }
                assertEquals(Phase.Ready, model.state.value[rejected]?.phase)
                assertEquals(2, readCount)

                writeError = httpError(404)
                runStep { model.reset(rejected, account) }
                val after404Write = requireNotNull(model.state.value[rejected])
                assertEquals(Phase.ReadFailed, after404Write.phase)
                assertEquals("readable@example.test", after404Write.account?.accountEmail)
                assertEquals(2, readCount)

                readMode = "404"
                runStep { model.onChatChanges(ChatChanges(resync = true)) }
                val afterAuthoritativeRead = requireNotNull(model.state.value[rejected])
                assertEquals(Phase.Unavailable, afterAuthoritativeRead.phase)
                assertNull(afterAuthoritativeRead.account)
                assertTrue(afterAuthoritativeRead.removed)
                assertEquals(3, readCount)
            }

            val uncertain =
                ConversationWorkspaceRequest.Reset("write-uncertain", "write-uncertain-op")
            var uncertainReads = 0
            var writeAttempts = 0
            val uncertainService =
                fakeService(
                    onSubscription = { accountId ->
                        uncertainReads++
                        resettableCodexSubscription(accountId, "original@example.test")
                    },
                    onReset = { _, _ ->
                        when (++writeAttempts) {
                            1 -> throw httpError(503)
                            2 -> throw httpError(403)
                            else ->
                                SubscriptionResetResult(SubscriptionResetOutcome.ALREADYREDEEMED)
                        }
                    },
                )
            withModel(uncertainService) { model ->
                runStep { model.activate(uncertain) }
                val account = requireNotNull(model.state.value[uncertain]?.account)
                runStep { model.reset(uncertain, account) }
                assertEquals(Phase.RetryApply, model.state.value[uncertain]?.phase)
                assertEquals(
                    "original@example.test",
                    model.state.value[uncertain]?.account?.accountEmail,
                )

                runStep { model.onChatChanges(ChatChanges(resync = true)) }
                assertEquals(Phase.RetryApply, model.state.value[uncertain]?.phase)
                assertEquals(1, uncertainReads)

                runStep { model.retryReset(uncertain) }
                assertEquals(Phase.RetryApply, model.state.value[uncertain]?.phase)
                assertEquals(
                    "original@example.test",
                    model.state.value[uncertain]?.account?.accountEmail,
                )

                runStep { model.retryReset(uncertain) }
                assertEquals(Phase.ResetDone, model.state.value[uncertain]?.phase)
                assertEquals(
                    SubscriptionResetOutcome.ALREADYREDEEMED,
                    model.state.value[uncertain]?.outcome,
                )
            }
        }

    private fun fakeService(
        onSubscription: suspend (String) -> ModelAccountSubscription,
        onReset: suspend (String, String) -> SubscriptionResetResult = { _, _ -> error("unused") },
    ): CodexResetService =
        object : CodexResetService {
            override suspend fun subscription(accountId: String) = onSubscription(accountId)

            override suspend fun resetSubscription(accountId: String, idempotencyKey: String) =
                onReset(accountId, idempotencyKey)
        }

    private suspend fun TestScope.withModel(
        service: CodexResetService,
        onFailure: (ApiFailure) -> Unit = { throw it },
        block: suspend (CodexResetModel) -> Unit,
    ) =
        withActionCardModels(
            build = { scope ->
                val codexResetModel =
                    CodexResetModel(service = service, onFailure = onFailure, scope = scope)
                ConversationActionCardStores(codexResets = codexResetModel)
            },
        ) {
            block(checkNotNull(it.codexResets))
        }
}
