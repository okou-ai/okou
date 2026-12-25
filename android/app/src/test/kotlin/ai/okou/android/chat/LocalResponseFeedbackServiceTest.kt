package ai.okou.android.chat

import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.jsonBody
import ai.okou.android.str
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

internal class LocalResponseFeedbackServiceTest {
    @get:Rule val folder = TemporaryFolder()
    private val owner = WorkspaceIdentity("https://api.okou.ai", "user", "session", "org")
    private val up = ResponseFeedback(ResponseRating.UP)
    private val down =
        ResponseFeedback(
            ResponseRating.DOWN,
            listOf(ResponseReason.SLOW, ResponseReason.OTHER),
            "Please shorten this",
        )

    @Test
    fun onlyRatingsSurviveReopeningAndOnlyForTheSameAccountWorkspaceAndConversation() = runTest {
        val file = folder.root.resolve("ratings.preferences_pb")
        suspend fun reopen(
            identity: WorkspaceIdentity,
            test: suspend (ResponseFeedbackService) -> Unit,
        ) {
            val job = Job(coroutineContext.job)
            val storage =
                PreferenceDataStoreFactory.create(scope = CoroutineScope(coroutineContext + job)) {
                    file
                }
            try {
                test(LocalResponseFeedbackService(identity, { storage }) { _, _, _ -> })
            } finally {
                job.cancelAndJoin()
            }
        }
        reopen(owner) {
            it.update("thread", "first", up)
            it.update("thread", "second", down)
        }
        val stored = file.readBytes().decodeToString()
        assertFalse(stored.contains(down.comment))
        assertFalse(stored.contains("slow", ignoreCase = true))
        for (identity in
            listOf(
                owner.copy(apiOrigin = "https://api.example.com"),
                owner.copy(userId = "other"),
                owner.copy(workspaceId = "other"),
            )) {
            reopen(identity) { assertTrue(it.ratings("thread").isEmpty()) }
        }
        reopen(owner.copy(sessionId = "refreshed")) {
            assertEquals(
                mapOf("first" to ResponseRating.UP, "second" to ResponseRating.DOWN),
                it.ratings("thread"),
            )
            assertTrue(it.ratings("another").isEmpty())
            it.update("thread", "first", down)
            it.update("thread", "second", null)
        }
        reopen(owner) { assertEquals(mapOf("first" to ResponseRating.DOWN), it.ratings("thread")) }
    }

    @Test
    fun disabledAndNonProductionClientsDoNotReportFeedback() = runTest {
        MockWebServer().use { server ->
            val url = server.url("/capture/")
            repeat(2) { server.enqueue(MockResponse()) }
            PostHogResponseFeedback(this, "", url).capture(owner, "thread", "run", down)
            PostHogResponseFeedback(this, "phc_test", url)
                .capture(
                    owner.copy(apiOrigin = "https://staging.example.com"),
                    "thread",
                    "run",
                    down,
                )
            yield()
            assertEquals(0, server.requestCount)
        }
    }

    @Test
    fun committedActionsSendOnlyTheirOwnDetailsAndAnAnalyticsFailureDoesNotUndoTheRating() =
        runTest {
            val storage =
                PreferenceDataStoreFactory.create(scope = backgroundScope) {
                    folder.root.resolve("feedback.preferences_pb")
                }
            MockWebServer().use { server ->
                val reporter = PostHogResponseFeedback(this, "phc_test", server.url("/capture/"))
                val service =
                    LocalResponseFeedbackService(owner, { storage }) { thread, run, feedback ->
                        reporter.capture(owner, thread, run, feedback)
                    }
                suspend fun change(feedback: ResponseFeedback?, status: Int = 200): JsonObject {
                    server.enqueue(MockResponse().setResponseCode(status))
                    service.update("thread", "run", feedback)
                    val request =
                        withContext(Dispatchers.IO) {
                            checkNotNull(server.takeRequest(5, TimeUnit.SECONDS))
                        }
                    assertEquals("POST", request.method)
                    assertEquals("/capture/", request.path)
                    assertNull(request.getHeader("Authorization"))
                    assertNull(request.getHeader("Cookie"))
                    val body = request.jsonBody()
                    assertEquals("chat_response_feedback_changed", body.str("event"))
                    assertEquals("user", body.str("distinct_id"))
                    assertEquals("phc_test", body.str("api_key"))
                    val props = body.getValue("properties").jsonObject
                    assertEquals("android", props.str("source"))
                    assertEquals("org", props.str("org_id"))
                    assertEquals("thread", props.str("thread_id"))
                    assertEquals("run", props.str("run_id"))
                    return props
                }
                val dislike = change(down, 503)
                assertEquals(ResponseRating.DOWN, service.ratings("thread")["run"])
                assertEquals("set", dislike.str("operation"))
                assertEquals("down", dislike.str("rating"))
                assertEquals(Json.parseToJsonElement("""["slow","other"]"""), dislike["reasons"])
                assertEquals(down.comment, dislike.str("comment"))
                val like = change(up)
                assertEquals("up", like.str("rating"))
                val removal = change(null)
                assertEquals("remove", removal.str("operation"))
                assertEquals(JsonNull, removal["rating"])
                for (props in listOf(like, removal)) {
                    assertTrue(props.getValue("reasons").jsonArray.isEmpty())
                    assertEquals("", props.str("comment"))
                }
                assertTrue(service.ratings("thread").isEmpty())
                assertEquals(3, server.requestCount)
            }
        }
}
