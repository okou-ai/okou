package ai.okou.android.chat

import ai.okou.android.auth.WorkspaceIdentity
import java.io.IOException
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** Best-effort analytics on the application IO scope. Never attach workspace credentials. */
class PostHogResponseFeedback(
    private val scope: CoroutineScope,
    private val projectKey: String,
    private val endpoint: HttpUrl = "https://j.okou.io/capture/".toHttpUrl(),
    private val isTestLab: () -> Boolean = { false },
) {
    private val client by lazy {
        OkHttpClient.Builder()
            .followRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(5, TimeUnit.SECONDS)
            .build()
    }

    fun capture(
        identity: WorkspaceIdentity,
        threadId: String,
        runId: String,
        feedback: ResponseFeedback?,
    ) {
        if (projectKey.isEmpty() || identity.apiOrigin.trimEnd('/') != "https://api.okou.ai") return
        val timestamp = Instant.now().toString()
        scope.launch {
            if (isTestLab()) return@launch
            val event = buildJsonObject {
                put("api_key", projectKey)
                put("event", "chat_response_feedback_changed")
                put("distinct_id", identity.userId)
                put("timestamp", timestamp)
                putJsonObject("properties") {
                    put("org_id", identity.workspaceId)
                    put("thread_id", threadId)
                    put("run_id", runId)
                    put("operation", if (feedback == null) "remove" else "set")
                    put(
                        "rating",
                        feedback?.rating?.let { JsonPrimitive(it.name.lowercase()) } ?: JsonNull,
                    )
                    putJsonArray("reasons") {
                        feedback?.reasons?.forEach { add(JsonPrimitive(it.name.lowercase())) }
                    }
                    put("comment", feedback?.comment.orEmpty())
                    put("source", "android")
                    put("surface", "chat_thread")
                    put("environment", "production")
                    put("\$geoip_disable", true)
                }
            }
            val request =
                Request.Builder()
                    .url(endpoint)
                    .post(event.toString().toRequestBody("application/json".toMediaType()))
                    .build()
            try {
                client.newCall(request).execute().close()
            } catch (_: IOException) {
                // The local write already committed. Do not retry or log private feedback.
            }
        }
    }
}
