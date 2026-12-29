package ai.okou.android

import ai.okou.android.ChatListApiFixture as ChatApi
import ai.okou.android.chat.*
import ai.okou.android.settings.*
import androidx.annotation.StringRes
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.*
import java.util.concurrent.*
import java.util.concurrent.atomic.*
import kotlinx.coroutines.*
import okhttp3.mockwebserver.*
import org.junit.*
import org.junit.Assert.*
import org.robolectric.*
import org.robolectric.annotation.*

internal const val FEEDBACK_TIMEOUT_MILLIS = 5_000L

internal const val SAVE_FAILED = "Couldn’t save. Your changes are kept."

internal const val PROJECT_DELETE_FAILED = "Couldn’t delete the project."

class AssistantRecoveryFirstReadApplication : ChatListApplication() {
    val models = CompletableDeferred<UserModelCatalog>()

    override fun onCreate() {
        super.onCreate()
        recoveryService =
            object : AssistantRecoveryService by TestAssistantRecoveryService() {
                override suspend fun userModels() = models.await()
            }
        val inputEvent = RecoveryApiFixture.input()
        fixture.setChatHistory(inputEvent, RecoveryApiFixture.failure("execution_timeout"))
    }
}

internal val LatchGate.isStarted: Boolean
    get() = started.count == 0L

internal inline fun <T> LatchGate.holdWhile(block: () -> T): T =
    releaseLatchesResult(release) { block() }

internal fun ChatListRootTestFixture.waitStarted(
    gate: LatchGate,
    timeoutMillis: Long = 10_000,
) = waitIdle(timeoutMillis) { gate.isStarted }

internal fun errorState(message: String) =
    SemanticsMatcher.expectValue(SemanticsProperties.Error, message)

internal fun inListFeedback() = inTag("chat_list_feedback")

internal fun listFeedback(text: String) = hasText(text) and inListFeedback()

internal fun conversationFeedback(text: String) = hasText(text) and inTag("conversation_feedback")

internal fun searchResult(text: String, substring: Boolean = false) =
    hasText(text, substring = substring) and inTag("chat_search_results")

internal fun awaitLatch(latch: CountDownLatch) = check(latch.await(10, TimeUnit.SECONDS))

internal fun SemanticsNodeInteraction.requestFocusAndAssert(): SemanticsNodeInteraction =
    performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()

internal fun SemanticsNodeInteraction.replaceAndSelect(
    text: String,
    selection: TextRange,
): SemanticsNodeInteraction {
    performTextReplacement(text)
    performTextInputSelection(selection)
    return this
}

internal fun SemanticsNodeInteraction.longClickAction(): SemanticsNodeInteraction =
    performSemanticsAction(SemanticsActions.OnLongClick)

internal fun SemanticsNodeInteraction.focusAndPress(key: Key): SemanticsNodeInteraction {
    performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
    return press(key)
}

internal fun RecordedRequest.lastSegment() = requestUrl?.pathSegments?.lastOrNull()

internal fun ChatListRootTestFixture.text(@StringRes id: Int) = text(str(id))

internal fun ChatListRootTestFixture.desc(@StringRes id: Int) = desc(str(id))

internal fun ChatListRootTestFixture.invalidateRealtime(changes: ChatChanges) {
    (chatApp.realtimeService as TestRealtimeService).invalidate(changes)
}

internal fun ChatListRootTestFixture.waitText(
    text: String,
    substring: Boolean = false,
    timeoutMillis: Long = 10_000,
) = waitExists(hasText(text, substring = substring), timeoutMillis)

internal fun ChatListRootTestFixture.thread(id: String = CHAT_PERSONAL) =
    currentList()?.threads?.singleOrNull { it.id == id }

internal fun ChatApi.holdProjectDeleteGate(
    code: Int,
    retryAfter: String? = null,
    onHit: (RecordedRequest) -> Unit = {},
): LatchGate =
    LatchGate().also { gate ->
        interceptCommandPath("/api/projects/$CHAT_PROJECT", method = "DELETE") { request ->
            onHit(request)
            gate.hold()
            httpStatusResponse(code, retryAfter)
        }
    }

internal fun ChatApi.interceptThread(
    action: String? = null,
    threadId: String = CHAT_PERSONAL,
    method: String? = null,
    handler: (RecordedRequest) -> MockResponse?,
) =
    interceptCommandPath(
        if (action == null) "/api/chat-threads/$threadId"
        else "/api/chat-threads/$threadId/$action",
        method = method,
        handler = handler,
    )

internal fun renamedChatEvent(
    seq: Long,
    title: String,
    id: String = "000000${seq.toString().padStart(2, '0')}-0000-4000-8000-000000000000",
) = seq to renamedChatWire(id, seq, title)

internal fun projectChatEvent(
    seq: Long = 23,
    title: String = "Project chat",
    id: String = "77777777-7777-4777-8777-777777777777",
) =
    chatEventWire(
        id,
        seq,
        CHAT_IN_PROJECT,
        extra = ",\"projectId\":\"$CHAT_PROJECT\"",
        title = title,
    )

internal fun unreadIndicatorsResponse(
    thread: String? = CHAT_IN_PROJECT,
    at: String = CHAT_DATE,
): MockResponse =
    if (thread == null) emptyIndicatorsResponse()
    else """{"threads":{"$thread":"unread"},"unreadAt":{"$thread":"$at"}}""".toJsonResponse()
