@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.RecoveryApiFixture as RecoveryApi
import ai.okou.android.RecoveryApiFixture.Companion.failure as recoveryFailure
import ai.okou.android.RecoveryApiFixture.Companion.input as recoveryInput
import ai.okou.android.api.generated.ChatArchive
import ai.okou.android.auth.workspaceChats
import androidx.lifecycle.*
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*

internal abstract class AssistantRecoveryTestFixture : AppFilesFixture() {
    protected val target = ComposerTarget(threadId = CHAT_PERSONAL)

    protected class Fixture(
        val api: ChatListApiFixture,
        val remote: RecoveryApi,
        val history: ConversationHistoryModel,
        val recovery: AssistantRecoveryModel,
        val composer: ChatComposerModel,
        val journal: ComposerJournalStore,
        val owners: ViewModelStore,
        val auth: AtomicBoolean,
        val retired: CompletableDeferred<Unit>,
        val controls: RunControlsModel,
        val list: ChatListModel?,
    )

    protected fun recoveryTest(
        before: suspend (ChatListApiFixture, RecoveryApi, ComposerJournalStore) -> Unit =
            { _, _, _ ->
            },
        withList: Boolean = false,
        modelSaving: (String) -> Boolean = { false },
        retryWhenActive: Flow<Boolean> = flowOf(true),
        waitForRecovery: Boolean = true,
        block: suspend TestScope.(Fixture) -> Unit,
    ) = runTest {
        withRecovery(
            withList = withList,
            modelSaving = modelSaving,
            retryWhenActive = retryWhenActive,
            waitForRecovery = waitForRecovery,
            before = before,
            block = block,
        )
    }

    protected suspend fun TestScope.withRecovery(
        directory: File = temporary.newFolder(),
        withList: Boolean = false,
        sharedApi: ChatListApiFixture? = null,
        modelSaving: (String) -> Boolean = { false },
        retryWhenActive: Flow<Boolean> = flowOf(true),
        waitForRecovery: Boolean = true,
        before: suspend (ChatListApiFixture, RecoveryApi, ComposerJournalStore) -> Unit =
            { _, _, _ ->
            },
        block: suspend TestScope.(Fixture) -> Unit,
    ) {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val controlOwners = RunControlOwners()
        val owners = ViewModelStore()
        val scopeJobs = mutableListOf<Job>()
        val auth = AtomicBoolean(true)
        val retired = CompletableDeferred<Unit>()
        var cacheRef: ChatCacheStore? = null
        var journalRef: ComposerJournalStore? = null
        var ownedApi: ChatListApiFixture? = null
        var history: ConversationHistoryModel? = null
        Dispatchers.setMain(dispatcher)
        withCleanups(
            {
                scopeJobs += owners.viewModelScopeJobs()
                owners.clear()
            },
            { if (!withList) history?.close() },
            { ownedApi?.close() },
            { drainScopeJobs(scopeJobs) },
            { journalRef?.close() },
            { cacheRef?.close() },
            { Dispatchers.resetMain() },
        ) {
            val context = ApplicationProvider.getApplicationContext<TestOkouApplication>()
            val cache =
                ChatCacheStore(context, temporary.newFolder(), dispatcher).also { cacheRef = it }
            val journal =
                ComposerJournalStore(context, directory, dispatcher).also { journalRef = it }
            val api = sharedApi ?: ChatListApiFixture().also { ownedApi = it }
            val remote = RecoveryApi(api)
            remote.set(recoveryInput(), recoveryFailure())
            before(api, remote, journal)
            val failure: (Exception) -> Unit = {
                auth.set(false)
                owners.clear()
                retired.complete(Unit)
            }
            val lease = owners.openChatCache(cache, api.identity, auth::get)
            val models =
                if (withList)
                    owners
                        .workspaceChats(
                            api.service.chatList,
                            api.service.conversation,
                            lease,
                            api.identity,
                            auth::get,
                            failure,
                            dispatcher,
                        )
                        .also {
                            it.list.viewModelScope.coroutineContext[Job]?.let(scopeJobs::add)
                            it.history.viewModelScope.coroutineContext[Job]?.let(scopeJobs::add)
                        }
                else null
            val list = models?.list
            val activeHistory =
                models?.history
                    ?: ConversationHistoryModel(
                        api.service.conversation,
                        lease,
                        backgroundScope,
                        auth::get,
                        failure,
                        {},
                        dispatcher,
                    )
            history = activeHistory
            val controls =
                RunControlsModel(
                        api.service.conversation,
                        controlOwners,
                        api.identity,
                        activeHistory,
                        auth::get,
                        failure,
                        dispatcher,
                    )
                    .also {
                        owners.put("controls", it)
                        it.viewModelScope.coroutineContext[Job]?.let(scopeJobs::add)
                    }
            val recovery =
                AssistantRecoveryModel(
                        api.service.settings,
                        activeHistory,
                        controls,
                        auth::get,
                        failure,
                        dispatcher,
                        modelSaving = modelSaving,
                        retryWhenActive = retryWhenActive,
                    )
                    .also {
                        owners.put("recovery", it)
                        it.viewModelScope.coroutineContext[Job]?.let(scopeJobs::add)
                    }
            val composer =
                ChatComposerModel(
                        api.service.composer,
                        journal,
                        api.identity,
                        auth::get,
                        failure,
                        {},
                        recovery.composerRecovery(),
                        activeHistory.composerHistory(),
                        sendActions = list?.composerSendActions(),
                    )
                    .also {
                        owners.put("composer", it)
                        it.viewModelScope.coroutineContext[Job]?.let(scopeJobs::add)
                    }
            val jsonText =
                """{"chatThreads":[{"id":"$CHAT_PERSONAL","projectId":null,"title":"Thread","sortAt":"$CHAT_DATE","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","pinnedAt":null,"archived":false,"renamedAt":null,"selectedModel":"gpt-recovery","serviceTier":"priority"}]}"""
            activeHistory.open(Json.decodeFromString<ChatArchive>(jsonText).chatThreads.single())
            activeHistory.uiState.first {
                it.phase == HistoryPhase.Ready && it.detailPhase == ChatReadPhase.Ready
            }
            if (waitForRecovery)
                recovery.uiState.first {
                    it.phase in setOf(ChatReadPhase.Ready, ChatReadPhase.Failed)
                }
            composer.open(target)
            composer.uiState.first { it.persistence != ComposerPersistence.Loading }
            val fixture =
                Fixture(
                    api,
                    remote,
                    activeHistory,
                    recovery,
                    composer,
                    journal,
                    owners,
                    auth,
                    retired,
                    controls,
                    list,
                )
            block(fixture)
        }
    }

    protected fun outcomeResponse(outcome: String) = """{"outcome":"$outcome"}""".toJsonResponse()

    protected fun subscriptionJson(
        id: String,
        isActive: Boolean? = null,
        email: String? = null,
        resetAt: String? = null,
        type: String = "antigravity",
        needsReconnect: Boolean = false,
        refreshError: String? = null,
    ): String {
        val activeField = isActive?.let { ""","isActive":$it""" }.orEmpty()
        val emailField = email?.let { ""","accountEmail":"$it"""" }.orEmpty()
        val errorJson = refreshError?.let { "\"$it\"" } ?: "null"
        val usageField =
            resetAt
                ?.let {
                    ""","subscriptionUsage":{"fiveHour":null,"weekly":{"usedPercent":100,"remainingPercent":0,"resetAt":"$it","windowSeconds":604800}}"""
                }
                .orEmpty()
        return """{"id":"$id","type":"$type","framework":"codex"$activeField,"createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","needsReconnect":$needsReconnect,"lastRefreshErrorCode":$errorJson$emailField$usageField}"""
    }

    protected fun subscriptionsBody(vararg entries: String) =
        """{"subscriptions":[${entries.joinToString(",")}]}"""

    protected suspend fun Fixture.idle() {
        composer.uiState.first {
            target.key !in it.busy && it.persistence != ComposerPersistence.Pending
        }
    }

    protected suspend fun Fixture.refresh() {
        val revision = history.uiState.value.confirmation!!.revision
        history.invalidate(CHAT_PERSONAL)
        history.uiState.first {
            it.phase == HistoryPhase.Ready && (it.confirmation?.revision ?: 0) > revision
        }
    }

    protected suspend fun withGate(
        install: (CompletableDeferred<Unit>, CountDownLatch) -> Unit,
        block: suspend (CompletableDeferred<Unit>, CountDownLatch) -> Unit,
    ) {
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        install(entered, release)
        releaseLatches(release) { block(entered, release) }
    }

    protected suspend fun Fixture.withHeldReset(
        block: suspend (CompletableDeferred<Unit>, CountDownLatch) -> Unit,
    ) =
        withGate(
            install = { entered, release ->
                remote.reset = {
                    entered.signalAndAwait { release.await() }
                    outcomeResponse("reset")
                }
            },
            block = block,
        )
}

private suspend fun withCleanups(vararg cleanups: suspend () -> Unit, block: suspend () -> Unit) {
    var primary: Throwable? = null
    try {
        block()
    } catch (error: Throwable) {
        primary = error
        throw error
    } finally {
        withContext(NonCancellable) {
            var secondary: Throwable? = null
            for (cleanup in cleanups) {
                try {
                    cleanup()
                } catch (error: Throwable) {
                    if (primary != null) primary.addSuppressed(error)
                    else if (secondary == null) secondary = error
                    else secondary.addSuppressed(error)
                }
            }
            if (primary == null && secondary != null) throw secondary
        }
    }
}
