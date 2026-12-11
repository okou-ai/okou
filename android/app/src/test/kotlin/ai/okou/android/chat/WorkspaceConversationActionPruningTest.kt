package ai.okou.android.chat

import ai.okou.android.TestChatComposerService
import ai.okou.android.api.ApiClient
import ai.okou.android.chat.WorkspaceConversationActionModel.Entry
import ai.okou.android.chat.WorkspaceConversationActionModel.Phase
import ai.okou.android.chat.WorkspaceConversationActionModel.Recovery
import androidx.lifecycle.ViewModelStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class WorkspaceConversationActionPruningTest {
    @Test
    fun keepsUncertainWritesAndPrunesAnOffscreenReadWhenItSettles() = runTest {
        val thread = "01a24a49-3810-796a-a869-67ff8a19c3ee"
        val settled =
            (1..65).map { ConversationWorkspaceRequest.Browser("settled-$it", thread, null) }
        val uncertain = ConversationWorkspaceRequest.Reset("subscription", "operation")
        val loading = ConversationWorkspaceRequest.Browser("visible-request", thread, null)
        val recovered =
            settled.associateWith { Entry(Phase.Canceled) } + (uncertain to Entry(Phase.RetryApply))
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(400))
            ApiClient(server.url("/"), { "fixture-token" }).use { api ->
                Dispatchers.setMain(StandardTestDispatcher(testScheduler))
                val store = ViewModelStore()
                try {
                    val model =
                        WorkspaceConversationActionModel(
                            WorkspaceConversationActionService(api),
                            TestChatComposerService(),
                            {},
                            { throw it },
                            recovered = Recovery(cards = recovered),
                        )
                    store.put("workspace-actions", model)
                    assertNull(model.state.value[settled.first()])
                    assertEquals(64, model.state.value.values.count { it.phase == Phase.Canceled })
                    assertEquals(Phase.RetryApply, model.recover().cards[uncertain]?.phase)
                    model.activate(loading)
                    model.deactivate(loading)
                    assertEquals(Phase.Reading, model.state.value[loading]?.phase)
                    model.state.first { loading !in it }
                    assertEquals(1, server.requestCount)
                } finally {
                    store.clear()
                    runCurrent()
                    Dispatchers.resetMain()
                }
            }
        }
    }
}
