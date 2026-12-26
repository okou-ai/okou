package ai.okou.android

import ai.okou.android.chat.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.text.*
import androidx.compose.ui.unit.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.*
import org.junit.*
import org.junit.Assert.*
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.*

internal fun WorkflowRootTestFixture.openSearch(query: String) {
    tag("workspace_search_entry").performClick()
    tag("chat_search_query").performTextInput(query)
}

internal fun WorkflowRootTestFixture.useInChat(expectedDraft: String? = null) {
    tag("workflow_use").performClick()
    val input = awaitTag("message_input")
    if (expectedDraft != null) input.assertTextContains(expectedDraft)
}

internal fun WorkflowRootTestFixture.awaitTag(name: String) = awaitAnyMatch(hasTestTag(name))

internal fun WorkflowRootTestFixture.awaitText(label: String) = awaitAnyMatch(hasText(label))

internal inline fun withGate(install: (() -> Unit) -> Unit, block: (CountDownLatch) -> Unit): Unit =
    withGateResult(install, block)

internal inline fun <T> withGateResult(
    install: (() -> Unit) -> Unit,
    block: (CountDownLatch) -> T,
): T {
    val requestGate = LatchGate()
    install { requestGate.hold() }
    return releaseLatchesResult(requestGate.release) { block(requestGate.started) }
}

internal fun WorkflowRootTestFixture.withWindowEnvironment(block: () -> Unit) {
    val originalQualifiers = RuntimeEnvironment.getQualifiers()
    val originalScale = RuntimeEnvironment.getFontScale()
    try {
        block()
    } finally {
        RuntimeEnvironment.setQualifiers(originalQualifiers)
        RuntimeEnvironment.setFontScale(originalScale)
    }
}

internal fun WorkflowRootTestFixture.resizeWindow(qualifiers: String, fontScale: Float? = null) {
    RuntimeEnvironment.setQualifiers(qualifiers)
    if (fontScale != null) RuntimeEnvironment.setFontScale(fontScale)
    compose.activityRule.scenario.recreate()
}

internal fun WorkflowRootTestFixture.interceptPath(
    path: String,
    handler: (RecordedRequest, (RecordedRequest) -> MockResponse?) -> MockResponse?,
) {
    val chats = app.fixture.chats
    val original = chats.commandResponse
    chats.commandResponse = { req ->
        if (req.requestUrl?.encodedPath == path) handler(req, original) else original(req)
    }
}

internal fun WorkflowRootTestFixture.mapCatalog(transform: (List<JsonObject>) -> List<JsonObject>) =
    interceptPath("/api/workflows") { request, respond ->
        val response = checkNotNull(respond(request))
        val catalog =
            Json.parseToJsonElement(checkNotNull(response.getBody()).readUtf8()).jsonArray.map {
                it.jsonObject
            }
        response.setBody(JsonArray(transform(catalog)).toString())
    }

internal fun WorkflowRootTestFixture.requestCount(path: String, method: String? = null) =
    app.fixture.requests.count {
        (method == null || it.method == method) && it.requestUrl?.encodedPath == path
    }

internal fun WorkflowRootTestFixture.requestJson(
    method: String,
    pathMatches: (String) -> Boolean,
): JsonObject {
    val req =
        app.fixture.requests.single {
            it.method == method && it.requestUrl?.encodedPath?.let(pathMatches) == true
        }
    return parseJsonObject(req.body.clone().readUtf8())
}

internal fun WorkflowRootTestFixture.inMenu(label: String, useUnmergedTree: Boolean = false) =
    node(hasText(label) and inTag("workspace_popup"), useUnmergedTree)

internal fun WorkflowRootTestFixture.ruleNode(id: String, label: String) =
    node(hasText(label) and ruleAncestor(id))

internal fun ruleAncestor(id: String) = inTag("workflow_rule_$id")

internal fun discardMessage(title: String = "Release checklist") =
    "Unsaved changes to “$title” on this device will be discarded."
