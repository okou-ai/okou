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

internal inline fun withGate(block: (LatchGate) -> Unit) =
    LatchGate().run { releaseLatches(release) { block(this) } }

internal inline fun withGates(block: (LatchGate, LatchGate) -> Unit) {
    val first = LatchGate()
    val second = LatchGate()
    releaseLatches(first.release, second.release) { block(first, second) }
}

internal inline fun withGates(block: (LatchGate, LatchGate, LatchGate) -> Unit) {
    val first = LatchGate()
    val second = LatchGate()
    val third = LatchGate()
    releaseLatches(first.release, second.release, third.release) { block(first, second, third) }
}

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

internal fun inDialog() = hasAnyAncestor(isDialog())

internal fun awaitLatch(latch: CountDownLatch) = check(latch.await(10, TimeUnit.SECONDS))

internal fun assertMinTouchTarget(bounds: DpRect) =
    assertTrue(bounds.right - bounds.left >= 48.dp && bounds.bottom - bounds.top >= 48.dp)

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

// A full swipe, as on iOS: from beside the end edge past half the row.
internal fun SemanticsNodeInteraction.swipeArchive(): SemanticsNodeInteraction = performTouchInput {
    swipe(center.copy(x = width - 8.dp.toPx()), center.copy(x = width * 0.2f))
}

internal fun SemanticsNodeInteraction.focusAndPress(key: Key): SemanticsNodeInteraction {
    performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
    return press(key)
}

internal fun SemanticsNodeInteraction.topPx() = fetchSemanticsNode().boundsInRoot.top

internal fun RecordedRequest.commandEventId() = jsonBody().str("eventId")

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

internal fun ChatApi.gateHistoryReads(
    gate: LatchGate,
    includeCatchUp: Boolean = false,
): () -> Unit {
    val snapshotResponse = historySnapshot
    val rowsResponse = historyRows
    val catchUpResponse = historyCatchUp
    historySnapshot = {
        gate.hold()
        snapshotResponse()
    }
    historyRows = { request ->
        gate.hold()
        rowsResponse(request)
    }
    if (includeCatchUp)
        historyCatchUp = { request ->
            gate.hold()
            catchUpResponse(request)
        }
    return {
        historyRows = rowsResponse
        historySnapshot = snapshotResponse
        if (includeCatchUp) historyCatchUp = catchUpResponse
    }
}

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

internal fun pinnedChatEvent(
    seq: Long,
    pinOrder: String,
    thread: String = CHAT_PERSONAL,
    id: String = "00000000-0000-4000-8000-${seq.toString().padStart(12, '0')}",
) = chatEventWire(id, seq, thread, kind = "pinned", extra = ",\"pinOrder\":\"$pinOrder\"")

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
