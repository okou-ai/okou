package ai.okou.android.chat

import ai.okou.android.OkouTheme
import ai.okou.android.TestChatComposerService
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiClient
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.SendRequestVariant1
import ai.okou.android.connectors.ConnectorModel
import ai.okou.android.connectors.ConnectorService
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.viewmodel.compose.viewModel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class ConnectorConversationCardTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val threadId = "01a24a49-3810-796a-a869-67ff8a19c3ee"

    @Test
    fun batchRetryKeepsPriorGrantsAndFollowupRetryOnlySendsTheMessage() {
        val apiFixture = PermissionApi()
        val sent = CopyOnWriteArrayList<String>()
        val composer =
            object : ChatComposerService by TestChatComposerService() {
                override suspend fun observeInput(threadId: String, eventId: String) =
                    InputObservation(threadId, eventId, null)

                override suspend fun sendInput(request: SendRequestVariant1): AcceptedInput {
                    sent += checkNotNull(request.clientEventId)
                    if (sent.size == 1) throw ApiFailure.Http(503, null, null, null)
                    return AcceptedInput(checkNotNull(request.threadId))
                }
            }
        MockWebServer().use { server ->
            server.dispatcher = apiFixture
            server.start()
            ApiClient(server.url("/"), { "workspace-token" }, version = "1.0.0").use { api ->
                val service = ConnectorService(api)
                val block =
                    ConversationActionBlock.Connector(
                        "/connectors/permissions/batch",
                        ConnectorConversationRequest(
                            threadId,
                            "Continue after the review",
                            ConnectorConversationAction.Permissions(
                                listOf(
                                    Permission("github", "repo:read"),
                                    Permission("slack", "messages:read"),
                                ),
                                allow = true,
                                duration = PermissionDuration.Day,
                                batch = true,
                            ),
                        ),
                    )
                compose.setContent {
                    val auth = viewModel {
                        ConnectorModel(
                            service,
                            authorized = { true },
                            sessionFailure = { throw it },
                        )
                    }
                    val model = viewModel {
                        ConnectorConversationModel(service, composer, auth, {}, { throw it })
                    }
                    CompositionLocalProvider(LocalConnectorConversation provides model) {
                        OkouTheme(dark = false) {
                            ConnectorConversationCard(
                                block,
                                "assistant-message",
                                "focus",
                                null,
                                Modifier,
                            )
                        }
                    }
                }
                compose.waitUntilAtLeastOneExists(hasText("Review"), 10_000)
                compose.onNodeWithText("Review").performClick()
                compose.onNodeWithText("GitHub").assertIsDisplayed()
                compose.onNodeWithText("Slack").assertIsDisplayed()
                compose.onNodeWithText("24 hours").assertIsDisplayed()
                assertEquals(emptyList<String>(), apiFixture.writes.toList())

                compose.onNodeWithText("Allow").performClick()
                compose.waitUntilAtLeastOneExists(hasText("Couldn’t save the request."), 10_000)
                assertEquals(listOf("github:24h", "slack:24h"), apiFixture.writes.toList())
                compose.onNodeWithText("Allow").performClick()
                compose.waitUntilAtLeastOneExists(hasText("Retry follow-up"), 10_000)
                assertEquals(
                    listOf("github:24h", "slack:24h", "slack:24h"),
                    apiFixture.writes.toList(),
                )

                compose.onNodeWithText("Retry follow-up").performClick()
                compose.waitUntilAtLeastOneExists(hasText("Follow-up sent"), 10_000)
                assertEquals(3, apiFixture.writes.size)
                val eventId = connectorConversationId(block, "assistant-message")
                assertEquals(listOf(eventId, eventId), sent.toList())
            }
        }
    }

    private class PermissionApi : Dispatcher() {
        val writes = CopyOnWriteArrayList<String>()
        private val grants = ConcurrentHashMap<String, String>()
        private val slackWrites = AtomicInteger()

        override fun dispatch(request: RecordedRequest): MockResponse {
            val url = checkNotNull(request.requestUrl)
            return when {
                url.encodedPath.startsWith("/api/connector-catalog/") &&
                    url.encodedPath.endsWith("/permissions") -> {
                    val slug = url.pathSegments[2]
                    val label = if (slug == "github") "GitHub" else "Slack"
                    val permission = if (slug == "github") "repo:read" else "messages:read"
                    json(
                        """{"permissions":{"connectorSlug":"$slug","label":"$label","icon":{"url":"https://example.test/icon.png","invertInDarkMode":false},"permissionCount":1,"permissions":[{"name":"$permission"}],"categories":null,"defaultPolicy":{"permissionDefault":"ask","unknownPolicy":"ask"}}}""",
                    )
                }
                url.encodedPath == "/api/connector-permissions" && request.method == "GET" ->
                    rules(checkNotNull(url.queryParameter("connectorSlug")))
                url.encodedPath == "/api/connector-permissions" && request.method == "PUT" -> {
                    val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
                    assertEquals("patch", body.getValue("mode").jsonPrimitive.content)
                    val slug =
                        body
                            .getValue("target")
                            .jsonObject
                            .getValue("connectorSlug")
                            .jsonPrimitive
                            .content
                    val grant = body.getValue("grants").jsonArray.single().jsonObject
                    val duration = grant.getValue("expiresIn").jsonPrimitive.content
                    writes += "$slug:$duration"
                    if (slug == "slack" && slackWrites.getAndIncrement() == 0)
                        return MockResponse().setResponseCode(503)
                    grants[slug] = grant.getValue("permission").jsonPrimitive.content
                    rules(slug)
                }
                else -> MockResponse().setResponseCode(404)
            }
        }

        private fun rules(slug: String): MockResponse {
            val permission = grants[slug]
            val values =
                if (permission == null) "[]"
                else
                    """[{"permission":"$permission","action":"allow","expiresAt":"2099-01-01T00:00:00Z"}]"""
            return json(
                """{"target":{"kind":"builtin","connectorSlug":"$slug"},"grants":$values}""",
            )
        }

        private fun json(body: String) =
            MockResponse().setHeader("Content-Type", "application/json").setBody(body)
    }
}
