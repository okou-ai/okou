package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItem
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItemFramework
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItemType
import ai.okou.android.api.generated.ResetSubscriptionResult
import ai.okou.android.api.generated.ResetSubscriptionResultOutcome
import ai.okou.android.chat.CodexResetModel.Entry
import ai.okou.android.chat.CodexResetModel.Phase
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class CodexResetModelTest {
    @Test
    fun keepsUncertainResetAndCancelsOffscreenReadImmediately() = runTest {
        val loading = ConversationWorkspaceRequest.Reset("visible-account", "visible-op")
        val readStarted = CompletableDeferred<Unit>()
        val holdRead = CompletableDeferred<RecoverySubscriptionsSubscriptionsItem>()
        var cancelled = false
        val blockingService =
            object : CodexResetService {
                override suspend fun subscription(
                    accountId: String,
                ): RecoverySubscriptionsSubscriptionsItem {
                    readStarted.complete(Unit)
                    return try {
                        holdRead.await()
                    } finally {
                        cancelled = true
                    }
                }

                override suspend fun resetSubscription(
                    accountId: String,
                    idempotencyKey: String,
                ): ResetSubscriptionResult = error("unused")
            }
        withModel(service = blockingService) { model ->
            model.activate(loading)
            runCurrent()
            readStarted.await()
            assertEquals(Phase.Reading, model.state.value[loading]?.phase)
            model.deactivate(loading)
            runCurrent()
            assertEquals(true, cancelled)
            assertEquals(null, model.state.value[loading])
        }

        val uncertain = ConversationWorkspaceRequest.Reset("subscription", "operation")
        val service =
            object : CodexResetService {
                override suspend fun subscription(accountId: String) =
                    RecoverySubscriptionsSubscriptionsItem(
                        id = accountId,
                        type = RecoverySubscriptionsSubscriptionsItemType.CODEX_OAUTH_TOKEN,
                        framework = RecoverySubscriptionsSubscriptionsItemFramework.CODEX,
                        accountEmail = "$accountId@example.test",
                        createdAt = "2026-12-07T00:00:00Z",
                        updatedAt = "2026-12-07T00:00:00Z",
                        needsReconnect = false,
                        lastRefreshErrorCode = null,
                        subscriptionResetSupported = true,
                        subscriptionResetCredits = 1,
                    )

                override suspend fun resetSubscription(
                    accountId: String,
                    idempotencyKey: String,
                ): Nothing = throw ApiFailure.Http(503, null, null, null)
            }
        withModel(service = service) { model ->
            model.activate(uncertain)
            runCurrent()
            val account = requireNotNull(model.state.value[uncertain]?.account)
            model.reset(uncertain, account)
            runCurrent()
            assertEquals(Phase.RetryApply, model.state.value[uncertain]?.phase)
            model.deactivate(uncertain)
            assertEquals(Phase.RetryApply, model.state.value[uncertain]?.phase)
        }
    }

    @Test
    fun observeIsolatesSiblingResetUpdates() = runTest {
        val first = ConversationWorkspaceRequest.Reset("account-1", "op-1")
        val second = ConversationWorkspaceRequest.Reset("account-2", "op-2")
        val service =
            object : CodexResetService {
                override suspend fun subscription(accountId: String) =
                    RecoverySubscriptionsSubscriptionsItem(
                        id = accountId,
                        type = RecoverySubscriptionsSubscriptionsItemType.CODEX_OAUTH_TOKEN,
                        framework = RecoverySubscriptionsSubscriptionsItemFramework.CODEX,
                        accountEmail = "$accountId@example.test",
                        createdAt = "2026-12-07T00:00:00Z",
                        updatedAt = "2026-12-07T00:00:00Z",
                        needsReconnect = false,
                        lastRefreshErrorCode = null,
                        subscriptionResetSupported = true,
                        subscriptionResetCredits = 1,
                    )

                override suspend fun resetSubscription(accountId: String, idempotencyKey: String) =
                    ResetSubscriptionResult(ResetSubscriptionResultOutcome.RESET)
            }
        withModel(service = service) { model ->
            model.activate(first)
            runCurrent()
            val emissions = mutableListOf<Entry>()
            val job = launch { model.observe(first).collect { emissions += it } }
            runCurrent()
            assertEquals(1, emissions.size)

            model.activate(second)
            runCurrent()
            val secondAccount = requireNotNull(model.state.value[second]?.account)
            model.reset(second, secondAccount)
            runCurrent()

            assertEquals(1, emissions.size)
            job.cancel()
        }
    }

    @Test
    fun cancelledReadFailureDoesNotClobberReactivatedRead() = runTest {
        val request = ConversationWorkspaceRequest.Reset("cancel-account", "cancel-op")
        var calls = 0
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val secondStarted = CompletableDeferred<Unit>()
        val releaseSecond = CompletableDeferred<Unit>()
        val service =
            object : CodexResetService {
                override suspend fun subscription(
                    accountId: String,
                ): RecoverySubscriptionsSubscriptionsItem {
                    if (++calls == 1) {
                        firstStarted.complete(Unit)
                        withContext(NonCancellable) {
                            releaseFirst.await()
                            throw ApiFailure.Http(400, null, null, null)
                        }
                    } else {
                        secondStarted.complete(Unit)
                        releaseSecond.await()
                        return RecoverySubscriptionsSubscriptionsItem(
                            id = accountId,
                            type = RecoverySubscriptionsSubscriptionsItemType.CODEX_OAUTH_TOKEN,
                            framework = RecoverySubscriptionsSubscriptionsItemFramework.CODEX,
                            accountEmail = "fresh@example.com",
                            createdAt = "2026-12-07T00:00:00Z",
                            updatedAt = "2026-12-07T00:00:00Z",
                            needsReconnect = false,
                            lastRefreshErrorCode = null,
                            subscriptionResetSupported = true,
                            subscriptionResetCredits = 1,
                        )
                    }
                }

                override suspend fun resetSubscription(
                    accountId: String,
                    idempotencyKey: String,
                ): ResetSubscriptionResult = error("unused")
            }
        withModel(service = service) { model ->
            model.activate(request)
            runCurrent()
            firstStarted.await()

            model.deactivate(request)
            runCurrent()
            assertEquals(null, model.state.value[request])

            model.activate(request)
            runCurrent()
            secondStarted.await()
            assertEquals(Phase.Reading, model.state.value[request]?.phase)

            releaseFirst.complete(Unit)
            runCurrent()
            assertEquals(Phase.Reading, model.state.value[request]?.phase)

            releaseSecond.complete(Unit)
            runCurrent()
            assertEquals(Phase.Ready, model.state.value[request]?.phase)
            assertEquals("fresh@example.com", model.state.value[request]?.account?.accountEmail)
        }
    }

    private suspend fun TestScope.withModel(
        service: CodexResetService,
        onFailure: (ApiFailure) -> Unit = { throw it },
        block: suspend (CodexResetModel) -> Unit,
    ) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        val cards = ConversationActionCards.forTesting { scope ->
            ConversationActionCardStores(
                codexResets =
                    CodexResetModel(service = service, onFailure = onFailure, scope = scope),
            )
        }
        store.put("cards", cards)
        val model = checkNotNull(cards.codexResets)
        try {
            block(model)
        } finally {
            val owner = cards.viewModelScope.coroutineContext[Job]
            store.clear()
            runCurrent()
            owner?.join()
            Dispatchers.resetMain()
        }
    }
}
