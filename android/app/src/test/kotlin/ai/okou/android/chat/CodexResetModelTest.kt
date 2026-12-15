package ai.okou.android.chat

import ai.okou.android.api.ApiClient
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class CodexResetModelTest {
    @Test
    fun keepsUncertainResetAndPrunesOffscreenReadWhenItSettles() = runTest {
        val loading = ConversationWorkspaceRequest.Reset("visible-account", "visible-op")
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(400))
            val api =
                ApiClient(
                    server.url("/"),
                    { "fixture-token" },
                    version = "0.1.0",
                    allowLoopbackCleartext = true,
                )
            api.use {
                withModel(service = WorkspaceConversationActionService(api)) { model ->
                    model.activate(loading)
                    model.deactivate(loading)
                    assertEquals(Phase.Reading, model.state.value[loading]?.phase)
                    model.state.first { loading !in it }
                    assertEquals(1, server.requestCount)
                }
            }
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
