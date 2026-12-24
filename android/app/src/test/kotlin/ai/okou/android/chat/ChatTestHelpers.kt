package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.HISTORY_RUN
import ai.okou.android.MemorySnapshotClock
import ai.okou.android.RecoveryApiFixture
import ai.okou.android.api.generated.ChatArchiveChatThreadsItemServiceTier
import ai.okou.android.api.generated.ThreadDetail
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.promptEventWire
import ai.okou.android.runWithCleanups
import ai.okou.android.testConfirmedChat
import ai.okou.android.testHistoryEvent
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.lifecycle.ViewModel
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

/** Notify a suspending test when a blocking callback arrives, then wait for its release. */
internal class RequestBarrier(private val timeoutSeconds: Long = 5) {
    private val entered = CompletableDeferred<Unit>()
    val latch = CountDownLatch(1)

    fun hold() {
        entered.complete(Unit)
        check(latch.await(timeoutSeconds, TimeUnit.SECONDS))
    }

    suspend fun await() = entered.await()

    fun release() = latch.countDown()

    suspend fun <T> run(block: suspend () -> T): T =
        try {
            block()
        } finally {
            release()
        }
}

internal fun ViewModelStore.openChatCache(
    store: ChatCacheStore,
    identity: WorkspaceIdentity,
    authorized: () -> Boolean = { true },
): ChatCacheStore.Lease =
    store.open(identity, authorized).also { lease ->
        put("chat-cache", object : ViewModel(lease) {})
    }

internal fun <C> listOnlyModel(
    service: ChatListService,
    cache: C,
    identity: WorkspaceIdentity,
    dispatcher: CoroutineDispatcher,
    readDetail: suspend (String) -> ThreadDetail?,
    authorized: () -> Boolean = { true },
    wallMillis: () -> Long = System::currentTimeMillis,
): ChatListModel where C : ChatListCache, C : ProjectListCache =
    listOnlyModel(
        service = service,
        cache = cache,
        projectCache = cache,
        identity = identity,
        dispatcher = dispatcher,
        readDetail = readDetail,
        authorized = authorized,
        wallMillis = wallMillis,
    )

internal fun listOnlyModel(
    service: ChatListService,
    cache: ChatListCache,
    projectCache: ProjectListCache,
    identity: WorkspaceIdentity,
    dispatcher: CoroutineDispatcher,
    readDetail: suspend (String) -> ThreadDetail?,
    authorized: () -> Boolean = { true },
    monotonicMillis: () -> Long = MemorySnapshotClock::nowMillis,
    wallMillis: () -> Long = System::currentTimeMillis,
    onFailure: (Exception) -> Unit = {},
    onNotificationsMayBeRead: ((Long) -> Unit)? = null,
    automaticReadSubmission: (String) -> Job? = { null },
    stopAutomaticRead: (String) -> Unit = {},
    onDeleted: (String) -> Unit = {},
    draftReadOrder: () -> Long = ChatDraftOrder::current,
): ChatListModel =
    ChatListModel(
        service = service,
        cache = cache,
        projectCache = projectCache,
        identity = identity,
        authorized = authorized,
        onFailure = onFailure,
        dispatcher = dispatcher,
        monotonicMillis = monotonicMillis,
        wallMillis = wallMillis,
        onNotificationsMayBeRead = onNotificationsMayBeRead,
        automaticReadSubmission = automaticReadSubmission,
        stopAutomaticRead = stopAutomaticRead,
        readDetail = readDetail,
        onDeleted = onDeleted,
        draftReadOrder = draftReadOrder,
    )

internal fun ViewModelStore.openHistoryWarming(
    service: ChatHistoryWarmingService,
    cache: ChatHistoryWarmingCache,
    chats: ChatListModel,
    history: ConversationHistoryModel,
    authorized: () -> Boolean,
    onFailure: (Exception) -> Unit,
    dispatcher: CoroutineDispatcher,
    wallMillis: () -> Long = System::currentTimeMillis,
): ChatHistoryWarming =
    ChatHistoryWarming(
            service,
            cache,
            authorized,
            candidates = chats::historyWarmingCandidates,
            selected = { history.uiState.value.thread?.id },
            onFailure,
            dispatcher,
            wallMillis,
            onUnavailable = history::forgetWarmedHistory,
        )
        .also { put("warming", it) }

internal class RecoveryUiHarness(
    val remote: RecoveryApiFixture,
    val history: ConversationHistoryModel,
    val recovery: AssistantRecoveryModel,
    val composer: ChatComposerModel,
    val cards: ConversationActionCards,
    val target: ComposerTarget,
    val failure: HistoryMessage,
    val open: () -> Unit,
) {
    val composerLink =
        ConversationComposerLink().apply {
            bindEditor({ composer.takeUnless { cards.hasOpenPanel } }, null)
        }
}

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
    runWithCleanups(
        { runBlocking { journalStore.close() } },
        { runBlocking { cacheStore.close() } },
        { cacheDir.deleteRecursively() },
        { journalDir.deleteRecursively() },
    ) {
        ChatListApiFixture().use { api ->
            runWithCleanups(
                beforeCleanup,
                {
                    runOnUiThread {
                        runWithCleanups(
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
                            recovery.composerRecovery(),
                            activeHistory.composerHistory(),
                        )
                        .also { owners.put("composer", it) }
                val cards =
                    ConversationActionCards.forTesting {
                            ConversationActionCardStores(recovery = recovery, composer = composer)
                        }
                        .also { owners.put("cards", it) }
                val thread =
                    testConfirmedChat(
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

internal fun testReply(
    text: String,
    id: String = "reply",
    runId: String? = null,
    streaming: Boolean = false,
    sourceSeqId: Long? = null,
) =
    HistoryMessage(
        id,
        runId,
        HistoryRole.Assistant,
        listOf(HistoryBlock(HistoryBlockKind.Text, text)),
        streaming = streaming,
        sourceSeqId = sourceSeqId,
    )

internal fun promptInputHistoryEvent(id: String, threadId: String, text: String): HistoryEvent =
    HistoryEvent.decode(promptEventWire(id, 1, text, thread = threadId, run = null))

internal fun revokedInputHistoryEvent(requestId: String, threadId: String): HistoryEvent =
    testHistoryEvent(
        seq = 2,
        thread = threadId,
        type = "control.revoke",
        run = null,
        payload = "null",
        revoke = requestId,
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

internal suspend inline fun ChatCacheStore.useCache(block: (ChatCacheStore) -> Unit) {
    try {
        block(this)
    } finally {
        withContext(NonCancellable) { close() }
    }
}
