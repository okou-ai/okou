package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.OkouTheme
import ai.okou.android.R
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.HistorySnapshot
import ai.okou.android.api.generated.ReadState
import ai.okou.android.api.generated.ThreadDetail
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.historyEventWire
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToIndex
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = TestOkouApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ConversationMotionRouteTest {
    private val scale = mutableFloatStateOf(1f)
    private val motion =
        object : MotionDurationScale {
            override val scaleFactor
                get() = scale.floatValue
        }

    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>(ComposeUiTestConfig(motion))
    @get:Rule val temporary = TemporaryFolder()

    private val service = HistoryService()
    private val ownerJob = SupervisorJob()
    private val scope = CoroutineScope(ownerJob + Dispatchers.Main.immediate)
    private lateinit var model: ConversationHistoryModel
    private lateinit var cache: ChatCacheStore
    private lateinit var lease: ChatCacheStore.Lease

    @Test
    fun shortTranscriptLiftsOnlyLiveRowsAndUpdatesDirectlyAtZeroScale() {
        open(initialRows = 1)
        val first = row(1).getUnclippedBoundsInRoot()
        compose.mainClock.autoAdvance = false
        try {
            publish(2)
            val entering = appear(2)
            val before = entering.getUnclippedBoundsInRoot().top
            compose.mainClock.advanceTimeBy(224)
            val after = entering.getUnclippedBoundsInRoot().top
            assertTrue("Expected the live reply to lift from $before to $after", before > after)
            assertEquals(first, row(1).getUnclippedBoundsInRoot())

            publish(3, realtime = false)
            val catchup = appear(3)
            val caughtUp = catchup.getUnclippedBoundsInRoot()
            compose.mainClock.advanceTimeBy(224)
            assertEquals(caughtUp, catchup.getUnclippedBoundsInRoot())

            compose.runOnIdle { scale.floatValue = 0f }
            compose.mainClock.advanceTimeByFrame()
            publish(4)
            val reduced = appear(4)
            val immediate = reduced.getUnclippedBoundsInRoot()
            compose.mainClock.advanceTimeBy(224)
            assertEquals(immediate, reduced.getUnclippedBoundsInRoot())
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun followingRowsGlideButAnOlderReadingPositionKeepsItsOffset() {
        open(initialRows = 10)
        val newest = row(10)
        val previousTop = newest.getUnclippedBoundsInRoot().top
        compose.mainClock.autoAdvance = false
        try {
            publish(11)
            appear(11)
            val enteringTop = newest.getUnclippedBoundsInRoot().top
            compose.mainClock.advanceTimeBy(224)
            val settledTop = newest.getUnclippedBoundsInRoot().top
            assertTrue(
                "Expected $enteringTop to glide from $previousTop toward $settledTop",
                enteringTop > settledTop,
            )
        } finally {
            compose.mainClock.autoAdvance = true
        }

        compose.onNodeWithTag("conversation").performScrollToIndex(4)
        val anchor = row(8).assertIsDisplayed()
        val oldPosition = anchor.getUnclippedBoundsInRoot()
        compose.mainClock.autoAdvance = false
        try {
            publish(12)
            val jump =
                hasTestTag("conversation_jump") and
                    hasContentDescription(
                        compose.activity.getString(R.string.conversation_new_reply),
                    )
            compose.mainClock.advanceTimeUntil(500) {
                compose.onAllNodes(jump).fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals(oldPosition, anchor.getUnclippedBoundsInRoot())
            compose.mainClock.advanceTimeBy(224)
            assertEquals(oldPosition, anchor.getUnclippedBoundsInRoot())
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    private fun open(initialRows: Int) {
        service.count = initialRows
        cache = ChatCacheStore(compose.activity.application, temporary.newFolder())
        lease =
            cache.open(
                WorkspaceIdentity("https://fixture.example", "user", "session", "workspace"),
            ) {
                true
            }
        model = compose.runOnIdle {
            ConversationHistoryModel(service, lease, scope, { true }, {}, {}).also {
                it.open(
                    ConfirmedChat(
                        id = CHAT_PERSONAL,
                        title = "Conversation",
                        sortAt = CHAT_DATE,
                        createdAt = CHAT_DATE,
                        updatedAt = CHAT_DATE,
                        pinnedAt = null,
                        archived = false,
                        renamedAt = null,
                    ),
                )
            }
        }
        compose.setContent {
            OkouTheme { ConversationRoute(model, CHAT_PERSONAL, ChatListUiState()) }
        }
        compose.waitUntilExactlyOneExists(hasTestTag("message_${eventId(initialRows)}"), 5_000)
        row(initialRows).assertIsDisplayed()
        compose.waitUntil(5_000) {
            compose.runOnIdle {
                model.uiState.value.phase == HistoryPhase.Ready &&
                    model.readSessionFor(CHAT_PERSONAL) != null
            }
        }
    }

    private fun publish(count: Int, realtime: Boolean = true) {
        compose.runOnIdle {
            service.count = count
            if (realtime) model.invalidateLive(CHAT_PERSONAL) else model.invalidate()
        }
        compose.waitUntil(5_000) {
            compose.runOnIdle { model.uiState.value.confirmation?.cursor?.seqId == count.toLong() }
        }
    }

    private fun appear(sequence: Int) =
        row(sequence).also {
            compose.mainClock.advanceTimeUntil(500) {
                compose
                    .onAllNodes(hasTestTag("message_${eventId(sequence)}"))
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
        }

    private fun row(sequence: Int) = compose.onNodeWithTag("message_${eventId(sequence)}")

    @After
    fun close() {
        try {
            compose.runOnIdle {
                if (::model.isInitialized) model.close()
                ownerJob.cancel()
                if (::lease.isInitialized) lease.close()
            }
            compose.waitUntil(5_000) { ownerJob.isCompleted }
        } finally {
            if (::cache.isInitialized) runBlocking { cache.close() }
        }
    }

    private class HistoryService : ConversationHistoryService {
        @Volatile var count = 0

        override suspend fun historySnapshot(threadId: String): HistorySnapshot =
            throw ApiFailure.Http(404, "CHAT_EVENT_SNAPSHOT_NOT_FOUND", null, null)

        override suspend fun historyArchive(url: String): List<HistoryEvent> = error("No archive")

        override suspend fun historyRows(threadId: String, cursor: HistoryCursor): HistoryPage {
            val rows =
                ((cursor.seqId.toInt() + 1)..count).map { sequence ->
                    HistoryEvent.decode(
                        historyEventWire(
                            id = eventId(sequence),
                            seq = sequence.toLong(),
                            thread = threadId,
                            payload = """{"content":"Reply number $sequence"}""",
                            run = null,
                        ),
                    )
                }
            val last = rows.lastOrNull()
            return HistoryPage(rows, last?.let { HistoryCursor(it.id, it.seqId) } ?: cursor, false)
        }

        override suspend fun threadDetail(threadId: String) = ThreadDetail(null)

        override suspend fun markRead(threadId: String, throughEventId: String?) =
            ReadState(CHAT_DATE)
    }

    companion object {
        private fun eventId(sequence: Int) =
            "aaaaaaaa-aaaa-4aaa-8aaa-${sequence.toString().padStart(12, '0')}"
    }
}
