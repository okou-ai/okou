package ai.okou.android

import ai.okou.android.api.*
import ai.okou.android.api.generated.*
import ai.okou.android.auth.*
import ai.okou.android.chat.*
import ai.okou.android.entry.AppEntryActivity
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.Bundle
import androidx.test.core.app.*
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.Json
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowMediaMetadataRetriever

internal data class WorkspaceThreadSpec(
    val threadId: String,
    val title: String,
    val runId: String,
    val replyText: String,
)

internal fun MainActivity.readyWorkspaceId(): String? =
    sessionModel().uiState.value.ready?.identity?.workspaceId

internal fun launchAppEntry(intent: Intent, savedState: Bundle? = null): Intent? {
    val controller = Robolectric.buildActivity(AppEntryActivity::class.java, intent)
    try {
        controller.create(savedState)
        val activity = controller.get()
        check(activity.isFinishing)
        return shadowOf(activity).nextStartedActivity
    } finally {
        controller.destroy()
    }
}

internal fun withMainController(
    intent: Intent = Intent(ApplicationProvider.getApplicationContext(), MainActivity::class.java),
    onBeforeDestroy: () -> Unit = {},
    block: (MainActivity, (Intent) -> Unit) -> Unit,
) {
    val controller = Robolectric.buildActivity(MainActivity::class.java, intent)
    try {
        controller.setup()
        block(controller.get()) { controller.newIntent(it) }
    } finally {
        try {
            onBeforeDestroy()
        } finally {
            controller.pause().stop().destroy()
        }
    }
}

internal fun replyEvent(id: String, seq: Long, thread: String, run: String, replyText: String) =
    testHistoryEvent(id, seq, thread = thread, run = run, payload = """{"content":"$replyText"}""")

internal fun replyPage(id: String, seq: Long, thread: String, run: String, replyText: String) =
    HistoryPage(listOf(replyEvent(id, seq, thread, run, replyText)), HistoryCursor(id, seq), false)

internal fun createdChatEvent(
    seq: Long,
    thread: String,
    title: String,
    id: String = "10000000-0000-4000-8000-00000000000$seq",
) = chatEventWire(id, seq, thread, title = title)

internal fun decodeChatEvents(rawEvents: List<String>): ChatEvents =
    Json.decodeFromString("""{"events":[${rawEvents.joinToString(",")}],"hasMore":false}""")

internal fun workspaceChatService(
    threads: List<WorkspaceThreadSpec>,
    delayedThread: WorkspaceThreadSpec? = null,
    indicatorsResponse: Indicators = Indicators(emptyMap(), emptyMap()),
    beforeHistory: suspend () -> Unit = {},
    beforeEvents: suspend (Int) -> Unit = {},
    onChatEvents: (suspend (Long?) -> ChatEvents)? = null,
    onHistoryRows: (suspend (String, HistoryCursor) -> HistoryPage)? = null,
    includeDelayedThread: (Int) -> Boolean = { it >= 2 },
): TestChatBackend {
    val eventReadCount = AtomicInteger(0)
    val replies =
        (threads + listOfNotNull(delayedThread)).associate {
            it.threadId to (it.runId to it.replyText)
        }
    return object : TestChatService() {
        override suspend fun threadDetail(threadId: String) = ThreadDetail(null)

        override suspend fun markRead(threadId: String, throughEventId: String?) =
            ReadState("2026-12-17T01:00:00Z")

        override suspend fun historySnapshot(threadId: String): HistorySnapshot =
            throw ApiFailure.Http(404, "CHAT_EVENT_SNAPSHOT_NOT_FOUND", null, null)

        override suspend fun indicators() = indicatorsResponse

        override suspend fun chatEvents(since: Long?): ChatEvents {
            if (onChatEvents != null) return onChatEvents(since)
            val readCount = eventReadCount.incrementAndGet()
            beforeEvents(readCount)
            val floor = since ?: 0L
            val rawEvents = buildList {
                threads.forEachIndexed { index, spec ->
                    val seq = (index + 1).toLong()
                    if (seq > floor) add(createdChatEvent(seq, spec.threadId, spec.title))
                }
                val added = delayedThread?.takeIf { includeDelayedThread(readCount) }
                val delayedSeq = (threads.size + 1).toLong()
                if (added != null && delayedSeq > floor)
                    add(
                        createdChatEvent(
                            delayedSeq,
                            added.threadId,
                            added.title,
                            "77777777-7777-4777-8777-777777777777",
                        ),
                    )
            }
            return decodeChatEvents(rawEvents)
        }

        override suspend fun historyRows(threadId: String, cursor: HistoryCursor): HistoryPage {
            if (onHistoryRows != null) return onHistoryRows(threadId, cursor)
            beforeHistory()
            val (runId, replyText) =
                replies[threadId] ?: return HistoryPage(emptyList(), cursor, false)
            if (cursor.seqId >= 10L) return HistoryPage(emptyList(), cursor, false)
            return replyPage(
                "88888888-8888-4888-8888-888888888888",
                10L,
                threadId,
                runId,
                replyText,
            )
        }
    }
}

class AppEntryTestApplication : TestOkouApplication() {
    var chatServicesByWorkspace: Map<String, TestChatBackend> = emptyMap()

    override fun createWorkspaceSession(
        identity: WorkspaceIdentity,
        tokens: WorkspaceTokenProvider,
    ): WorkspaceSession {
        val scoped = chatServicesByWorkspace[identity.workspaceId]
        if (scoped != null) testChats = scoped
        return super.createWorkspaceSession(identity, tokens)
    }
}

internal const val EXPECTED_RUNTIME_CONFIG_CHANGES: Int =
    ActivityInfo.CONFIG_ORIENTATION or
        ActivityInfo.CONFIG_SCREEN_SIZE or
        ActivityInfo.CONFIG_SMALLEST_SCREEN_SIZE or
        ActivityInfo.CONFIG_SCREEN_LAYOUT or
        ActivityInfo.CONFIG_KEYBOARD or
        ActivityInfo.CONFIG_KEYBOARD_HIDDEN or
        ActivityInfo.CONFIG_NAVIGATION or
        ActivityInfo.CONFIG_TOUCHSCREEN or
        ActivityInfo.CONFIG_COLOR_MODE or
        ActivityInfo.CONFIG_UI_MODE or
        ActivityInfo.CONFIG_FONT_SCALE or
        ActivityInfo.CONFIG_MCC or
        ActivityInfo.CONFIG_MNC

internal const val EXCLUDED_RUNTIME_CONFIG_CHANGES: Int =
    ActivityInfo.CONFIG_LOCALE or
        ActivityInfo.CONFIG_LAYOUT_DIRECTION or
        ActivityInfo.CONFIG_DENSITY or
        ActivityInfo.CONFIG_FONT_WEIGHT_ADJUSTMENT

/** Host-side platform codec fixture; the real Coil request/decoder consumes this frame. */
@Implements(MediaMetadataRetriever::class)
class DraftVideoMetadataRetriever : ShadowMediaMetadataRetriever() {
    @Implementation
    public override fun getFrameAtTime(timeUs: Long, option: Int): Bitmap =
        Bitmap.createBitmap(40, 40, Bitmap.Config.ARGB_8888)
}
