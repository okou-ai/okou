package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.HISTORY_RUN
import ai.okou.android.RecoveryApiFixture
import ai.okou.android.api.generated.ChatArchiveChatThreadsItemServiceTier
import ai.okou.android.historyEventWire
import androidx.activity.ComponentActivity
import androidx.compose.runtime.FloatState
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.rules.ActivityScenarioRule
import java.io.File
import java.nio.file.Files
import kotlin.math.abs
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking

internal fun chatRunCleanups(vararg cleanups: () -> Unit, block: () -> Unit) {
    var testError: Throwable? = null
    try {
        block()
    } catch (error: Throwable) {
        testError = error
        throw error
    } finally {
        var cleanupError: Throwable? = null
        for (step in cleanups) {
            try {
                step()
            } catch (error: Throwable) {
                if (cleanupError == null) cleanupError = error
                else cleanupError.addSuppressed(error)
            }
        }
        val primary = testError
        if (primary != null) {
            cleanupError?.let(primary::addSuppressed)
        } else {
            cleanupError?.let { throw it }
        }
    }
}

internal class RecoveryUiHarness(
    val remote: RecoveryApiFixture,
    val history: ConversationHistoryModel,
    val recovery: AssistantRecoveryModel,
    val composer: ChatComposerModel,
    val cards: ConversationActionCards,
    val target: ComposerTarget,
    val failure: HistoryMessage,
    val open: () -> Unit,
)

internal fun AndroidComposeTestRule<ActivityScenarioRule<ComponentActivity>, ComponentActivity>
    .withRecoveryUiHarness(
    prefix: String = "recovery-ui",
    selectedModel: String = "gpt-recovery",
    serviceTier: ChatArchiveChatThreadsItemServiceTier? = null,
    failureReason: String = "usage_limit",
    defaultEvents: Boolean = false,
    autoOpen: Boolean = false,
    beforeCleanup: () -> Unit = {},
    setup: (RecoveryApiFixture) -> Unit = {},
    wrapApi: (ChatListApiFixture) -> Unit = {},
    block: (RecoveryUiHarness) -> Unit,
) {
    val cacheDir = Files.createTempDirectory("$prefix-cache").toFile()
    val journalDir = Files.createTempDirectory("$prefix-journal").toFile()
    val cacheStore = ChatCacheStore(activity, cacheDir)
    val journalStore = ComposerJournalStore(activity, journalDir)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val owners = ViewModelStore()
    var lease: ChatCacheStore.Lease? = null
    var history: ConversationHistoryModel? = null
    chatRunCleanups(
        { runBlocking { journalStore.close() } },
        { runBlocking { cacheStore.close() } },
        { cacheDir.deleteRecursively() },
        { journalDir.deleteRecursively() },
    ) {
        ChatListApiFixture().use { api ->
            chatRunCleanups(
                beforeCleanup,
                {
                    runOnUiThread {
                        chatRunCleanups(
                            { history?.close() },
                            { lease?.close() },
                            { scope.cancel() },
                        ) {
                            owners.clear()
                        }
                    }
                },
            ) {
                val remote = RecoveryApiFixture(api)
                if (defaultEvents) {
                    remote.set(
                        RecoveryApiFixture.input(),
                        RecoveryApiFixture.failure(reason = failureReason),
                    )
                }
                setup(remote)
                wrapApi(api)
                val activeLease = cacheStore.open(api.identity) { true }.also { lease = it }
                val activeHistory =
                    ConversationHistoryModel(api.service, activeLease, scope, { true }, {}, {})
                        .also { history = it }
                val controls =
                    RunControlsModel(
                            api.service,
                            RunControlOwners(),
                            api.identity,
                            activeHistory,
                            { true },
                            {},
                        )
                        .also { owners.put("controls", it) }
                val recovery =
                    AssistantRecoveryModel(api.service, activeHistory, controls, { true }, {})
                        .also { owners.put("recovery", it) }
                val composer =
                    ChatComposerModel(
                            api.service,
                            journalStore,
                            api.identity,
                            { true },
                            {},
                            {},
                            recovery,
                        )
                        .also { owners.put("composer", it) }
                val cards =
                    ConversationActionCards.forTesting {
                            ConversationActionCardStores(recovery = recovery, composer = composer)
                        }
                        .also { owners.put("cards", it) }
                val thread =
                    chatConfirmedChat(
                        id = CHAT_PERSONAL,
                        title = "Thread",
                        selectedModel = selectedModel,
                        serviceTier = serviceTier,
                    )
                val target = ComposerTarget(threadId = CHAT_PERSONAL)
                val open = {
                    activeHistory.open(thread)
                    composer.open(target)
                }
                if (autoOpen) runOnUiThread(open)
                val failure =
                    HistoryMessage(
                        id = RecoveryApiFixture.FAILURE,
                        runId = HISTORY_RUN,
                        role = HistoryRole.System,
                        blocks = emptyList(),
                        status = "run.failed",
                        failureReason = failureReason,
                    )
                block(
                    RecoveryUiHarness(
                        remote,
                        activeHistory,
                        recovery,
                        composer,
                        cards,
                        target,
                        failure,
                        open,
                    ),
                )
            }
        }
    }
}

internal fun chatMotionScale(scale: FloatState): MotionDurationScale =
    object : MotionDurationScale {
        override val scaleFactor: Float
            get() = scale.floatValue
    }

internal fun chatConfirmedChat(
    id: String = CHAT_PERSONAL,
    title: String? = "Chat",
    projectId: String? = null,
    date: String = CHAT_DATE,
    pinnedAt: String? = null,
    archived: Boolean = false,
    muted: Boolean = false,
    renamedAt: String? = null,
    pinOrder: String? = null,
    selectedModel: String? = null,
    serviceTier: ChatArchiveChatThreadsItemServiceTier? = null,
) =
    ConfirmedChat(
        id = id,
        projectId = projectId,
        title = title,
        createdAt = date,
        updatedAt = date,
        sortAt = date,
        pinnedAt = pinnedAt,
        archived = archived,
        muted = muted,
        renamedAt = renamedAt,
        pinOrder = pinOrder,
        selectedModel = selectedModel,
        serviceTier = serviceTier,
    )

internal fun projectEvents(
    events: List<HistoryEvent>,
    threadId: String = CHAT_PERSONAL,
    cursor: HistoryCursor =
        events.lastOrNull()?.let { HistoryCursor(it.id, it.seqId) } ?: HistoryCursor(),
): HistoryTranscript = projectHistory(HistoryCheckpoint(threadId, events, cursor))

internal fun projectEvents(
    vararg events: HistoryEvent,
    threadId: String = CHAT_PERSONAL,
): HistoryTranscript = projectEvents(events.toList(), threadId = threadId)

internal fun promptInputHistoryEvent(id: String, threadId: String, text: String): HistoryEvent =
    HistoryEvent.decode(
        historyEventWire(
            id = id,
            seq = 1,
            thread = threadId,
            type = "input.prompt",
            run = null,
            payload = """{"userMessage":{"version":1,"parts":[{"type":"text","text":"$text"}]}}""",
        ),
    )

internal fun revokedInputHistoryEvent(requestId: String, threadId: String): HistoryEvent =
    HistoryEvent.decode(
        historyEventWire(
            seq = 2,
            thread = threadId,
            type = "control.revoke",
            run = null,
            payload = "null",
            revoke = requestId,
        ),
    )

internal fun interceptingSqliteDriver(
    onPrepare: (SQLiteConnection, String) -> SQLiteStatement,
): SQLiteDriver {
    val native = BundledSQLiteDriver()
    return object : SQLiteDriver by native {
        override fun open(fileName: String): SQLiteConnection {
            val connection = native.open(fileName)
            return object : SQLiteConnection by connection {
                override fun prepare(sql: String): SQLiteStatement = onPrepare(connection, sql)
            }
        }
    }
}

internal fun chatCacheStoreWithDriver(
    root: File,
    driver: SQLiteDriver,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
): ChatCacheStore =
    ChatCacheStore(root, dispatcher) { file ->
        Room.databaseBuilder(
                ApplicationProvider.getApplicationContext(),
                ChatCacheDatabase::class.java,
                file.path,
            )
            .setDriver(driver)
            .setQueryCoroutineContext(dispatcher)
            .build()
    }

internal fun Color.chatColorCloseTo(other: Color, tolerance: Float = 2f / 255f): Boolean =
    abs(red - other.red) <= tolerance &&
        abs(green - other.green) <= tolerance &&
        abs(blue - other.blue) <= tolerance
