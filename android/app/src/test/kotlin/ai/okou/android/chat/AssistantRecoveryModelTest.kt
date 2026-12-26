@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.RecoveryApiFixture as RecoveryApi
import ai.okou.android.RecoveryApiFixture.Companion.FAILURE
import ai.okou.android.RecoveryApiFixture.Companion.failure as recoveryFailure
import ai.okou.android.RecoveryApiFixture.Companion.input as recoveryInput
import ai.okou.android.api.generated.ChatArchive
import ai.okou.android.auth.workspaceChats
import ai.okou.android.chat.RecoveryResetOutcome as ResetOutcome
import ai.okou.android.errorResponse
import ai.okou.android.runChatApiTest
import androidx.lifecycle.*
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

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
                            api.service,
                            api.service,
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
                        api.service,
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
                        api.service,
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
                        api.service,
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
                        api.service,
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

internal class AssistantRecoveryModelTest : AssistantRecoveryTestFixture() {
    private val Fixture.recoveryData
        get() = checkNotNull(recovery.uiState.value.data)

    private val Fixture.entry
        get() = composer.uiState.value.entry(target)

    private val Fixture.singleInputId
        get() = remote.inputs.single().str("clientEventId")

    private suspend fun Fixture.recoverAndWait(reset: Boolean = false, failure: String = FAILURE) {
        composer.recover(target, failure, reset)
        idle()
    }

    private suspend fun Fixture.checkResetAndWait(key: String) {
        composer.checkRecoveryReset(target, FAILURE, key)
        idle()
    }

    private fun Fixture.assertCounts(resets: Int, inputs: Int, label: String = "") {
        assertEquals(label, resets, remote.resets.size)
        assertEquals(label, inputs, remote.inputs.size)
    }

    private fun Fixture.assertNoWrites(label: String = "") = assertCounts(0, 0, label)

    private suspend fun Fixture.awaitReadyFailure(failureId: String) =
        checkNotNull(
            recovery.uiState
                .first { it.phase == ChatReadPhase.Ready && it.selection?.failureId == failureId }
                .data,
        )

    private fun Fixture.failSendWithLatch(message: String = "Lost response") =
        CompletableDeferred<Unit>().also { posted ->
            remote.send = {
                posted.complete(Unit)
                errorResponse("UNKNOWN", message, 503)
            }
        }

    private suspend fun Fixture.refreshRecovery() =
        recovery.refresh().let { recovery.uiState.first { it.phase == ChatReadPhase.Ready }.data }

    private suspend fun Fixture.withHeldSubscriptions(
        block: suspend (CompletableDeferred<Unit>, CountDownLatch) -> Unit,
    ) {
        val previous = api.commandResponse
        val hold = AtomicBoolean(true)
        withGate(
            install = { entered, release ->
                api.commandResponse = { request ->
                    if (
                        request.requestUrl?.encodedPath == "/api/me/3rd-party-subscriptions" &&
                            hold.getAndSet(false)
                    ) {
                        entered.signalAndAwait { release.await() }
                    }
                    previous(request)
                }
            },
            block = block,
        )
    }

    @Test
    fun googleAiRecoveryMatchesActiveAndNullActiveAccountsAndOutputErrorsWithoutPilot() {
        val resetAt = "2026-11-18T00:00:00.000Z"
        recoveryTest({ _, remote, _ ->
            remote.provider = "antigravity"
            remote.subscriptions =
                subscriptionsBody(
                    subscriptionJson("chatgpt", true, type = "codex-oauth-token"),
                    subscriptionJson("google-old", false),
                    subscriptionJson("google-active", true, "google@example.test", resetAt),
                )
        }) { f ->
            val active = f.recoveryData
            assertEquals(FailureKind.Usage, active.classification.kind)
            assertEquals(RecoveryFramework.Antigravity, active.classification.framework)
            assertEquals("google@example.test", active.account?.accountEmail)
            assertEquals(listOf(resetAt), active.resetTimes)
            assertTrue(active.classification.canContinue)
            assertNull(active.resetAccount)
            assertEquals(0, f.remote.featureSwitchReads.get())

            // Nullable isActive (omitted / null) matches like ChatGPT and Claude while false is
            // skipped.
            f.remote.subscriptions =
                subscriptionsBody(
                    subscriptionJson("google-old", false),
                    subscriptionJson(
                        "google-null-active",
                        null,
                        "google-null@example.test",
                        resetAt,
                    ),
                )
            val nullActive = checkNotNull(f.refreshRecovery())
            assertEquals("google-null@example.test", nullActive.account?.accountEmail)
            assertEquals(listOf(resetAt), nullActive.resetTimes)
            assertNull(nullActive.resetAccount)

            // AssistantFailure.Output on an Antigravity route classifies as
            // FailureKind.Subscription.
            val outputFailureId = UUID.randomUUID().toString()
            val outputRunId = UUID.randomUUID().toString()
            f.remote.set(
                recoveryInput(3, run = outputRunId),
                historyEventWire(
                    outputFailureId,
                    4,
                    type = "output.error",
                    payload = """{"error":"Antigravity upstream failure"}""",
                    run = outputRunId,
                ),
            )
            f.refresh()
            val outputRecovery = f.awaitReadyFailure(outputFailureId)
            assertEquals(FailureKind.Subscription, outputRecovery.classification.kind)
            assertEquals(RecoveryFramework.Antigravity, outputRecovery.classification.framework)
            assertTrue(outputRecovery.classification.canContinue)
            assertNull(outputRecovery.resetAccount)
            assertEquals(0, f.remote.featureSwitchReads.get())
        }
    }

    @Test
    fun continueIsANewFrozenInputPreservesDraftAndRejectsDuplicateTaps() = recoveryTest { f ->
        f.composer.edit(target, "Preserve 草稿\n🙂")
        f.composer.recover(target, FAILURE)
        f.recoverAndWait()
        val wire = f.remote.inputs.single()
        assertEquals("continue", wire.str("prompt"))
        assertEquals("Preserve 草稿\n🙂", f.entry.text)
        assertNotEquals(FAILURE, wire.str("clientEventId"))
        UUID.fromString(wire.str("clientEventId"))
        assertFalse("model" in wire)
        assertEquals("fast", wire.getValue("runOptions").jsonObject.str("codexServiceTier"))
        val model =
            wire.getValue("userMessage").jsonObject.getValue("parts").jsonArray.last().jsonObject
        assertEquals("gpt-recovery", model.str("selectedModel"))
        runStep { f.composer.recover(target, FAILURE) }
        assertEquals(1, f.remote.inputs.size)
    }

    @Test
    fun undeliveredContinueCanExplicitlyAddResetWithoutChangingInputIdentity() = recoveryTest { f ->
        val previous = f.api.commandResponse
        val reads = AtomicInteger()
        f.api.commandResponse = { request ->
            if (
                request.requestUrl?.encodedPath == "/api/v2/models" && reads.incrementAndGet() >= 2
            ) {
                errorResponse("UNAVAILABLE", "Final preflight failed", 503)
            } else previous(request)
        }
        f.composer.edit(target, "Keep this draft")
        f.recoverAndWait()
        val original = f.entry.recovery!!
        assertAllNull(original.reset, f.entry.pending)
        assertTrue(f.remote.inputs.isEmpty())
        f.api.commandResponse = previous
        f.recoverAndWait(reset = true)
        assertEquals(1, f.remote.resets.size)
        assertEquals(checkNotNull(original.send).clientEventId, f.singleInputId)
        assertEquals("Keep this draft", f.entry.text)
    }

    @Test
    fun definitiveNoCreditRequiresFreshCreditsForNewResetAndAllowsSeparateContinue() = runTest {
        withRecovery { f ->
            f.remote.reset = {
                f.remote.credits = 0
                outcomeResponse("noCredit")
            }
            f.recoverAndWait(reset = true)
            val original = f.entry.recovery!!
            assertEquals(ResetOutcome.NOCREDIT, original.outcome)
            f.refreshRecovery()
            f.recoverAndWait(reset = true)
            f.assertCounts(resets = 1, inputs = 0)
            f.remote.credits = 1
            runStep { f.refreshRecovery() }
            assertEquals(1, f.remote.resets.size)
            f.remote.reset = { outcomeResponse("reset") }
            f.recoverAndWait(reset = true)
            assertEquals(2, f.remote.resets.size)
            val expected = f.remote.resets[0].second.getValue("idempotencyKey")
            assertNotEquals(expected, f.remote.resets[1].second.getValue("idempotencyKey"))
            assertEquals(checkNotNull(original.send).clientEventId, f.singleInputId)
        }
        withRecovery { f ->
            f.remote.reset = { outcomeResponse("noCredit") }
            f.recoverAndWait(reset = true)
            assertEquals(ResetOutcome.NOCREDIT, f.entry.recovery!!.outcome)
            assertNull(f.entry.pending)
            assertTrue(f.remote.inputs.isEmpty())
            f.recoverAndWait()
            f.assertCounts(resets = 1, inputs = 1)
        }
    }

    @Test
    fun uncertainResetRequiresExplicitSameKeyRetryEvenWhenCreditsDisappear() = recoveryTest { f ->
        f.remote.reset = { errorResponse("UNKNOWN", "Lost outcome", 503) }
        f.recoverAndWait(reset = true)
        val frozen = f.entry.recovery!!
        assertNull(frozen.outcome)
        assertEquals(frozen.selection, f.composer.uiState.value.recoveryFailures[target.key])
        assertTrue(f.remote.inputs.isEmpty())
        assertEquals(
            frozen.copy(send = null),
            f.journal.load(f.api.identity).journal.entries[target.key]!!.recovery,
        )
        f.remote.credits = 0
        f.remote.subscriptions =
            subscriptionsBody(
                """{"id":"${f.remote.account}","type":"codex-oauth-token","framework":"codex","isActive":true,"createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","accountEmail":"renamed@example.test","subscriptionResetCredits":0,"subscriptionUsage":{"fiveHour":{"usedPercent":100,"remainingPercent":0,"resetAt":"2026-11-18T00:00:00.000Z","windowSeconds":18000},"weekly":null},"needsReconnect":false,"lastRefreshErrorCode":null}""",
            )
        runStep { f.refreshRecovery() }
        assertEquals(1, f.remote.resets.size)
        f.recoverAndWait()
        assertEquals(1, f.remote.resets.size)
        f.remote.reset = { outcomeResponse("alreadyRedeemed") }
        f.checkResetAndWait("stale-key")
        assertEquals(1, f.remote.resets.size)
        f.checkResetAndWait(checkNotNull(frozen.reset).idempotencyKey)
        assertEquals(2, f.remote.resets.size)
        assertEquals(f.remote.resets[0], f.remote.resets[1])
        assertEquals(checkNotNull(frozen.send).clientEventId, f.singleInputId)
        assertEquals(ResetOutcome.ALREADYREDEEMED, f.entry.recovery!!.outcome)
    }

    @Test
    fun accountReplacementBeforeOrDuringResetRequiresANewDisplayedChoice() = runTest {
        val replacementAccount = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
        withRecovery { f ->
            val displayedAccount =
                checkNotNull(f.recoveryData.resetAccount).reviewedRecoveryAccount()
            f.remote.account = replacementAccount
            f.refreshRecovery()
            f.composer.confirmRecoveryReset(target, FAILURE, displayedAccount)
            f.idle()
            f.assertNoWrites()
            val refreshedAccount =
                checkNotNull(f.recoveryData.resetAccount).reviewedRecoveryAccount()
            f.composer.confirmRecoveryReset(
                target,
                FAILURE,
                refreshedAccount.copy(visibleName = "stale@example.test"),
            )
            f.idle()
            f.assertNoWrites()
            f.composer.confirmRecoveryReset(target, FAILURE, refreshedAccount)
            f.idle()
            assertEquals(f.remote.account, f.remote.resets.single().first)
            assertEquals(1, f.remote.inputs.size)
        }
        for (resetAgain in listOf(false, true)) withRecovery { f ->
            val label = "resetAgain=$resetAgain"
            f.withHeldReset { entered, release ->
                f.composer.recover(target, FAILURE, true)
                entered.await()
                f.remote.account = replacementAccount
                release.countDown()
                f.idle()
                assertTrue(label, f.remote.inputs.isEmpty())
                assertNull(label, f.entry.pending)
                val first = f.entry.recovery!!
                assertEquals(label, ResetOutcome.RESET, first.outcome)
                assertEquals(label, 1, f.remote.resets.size)
                f.refreshRecovery()
                assertEquals(label, f.remote.account, f.recoveryData.account!!.id)
                f.recoverAndWait(reset = resetAgain)
                assertEquals(label, 1, f.remote.inputs.size)
                assertNotEquals(label, checkNotNull(first.send).clientEventId, f.singleInputId)
                if (resetAgain) {
                    assertEquals(label, 2, f.remote.resets.size)
                    assertEquals(label, f.remote.account, f.remote.resets.last().first)
                    assertNotEquals(
                        label,
                        f.remote.resets.first().second.getValue("idempotencyKey"),
                        f.remote.resets.last().second.getValue("idempotencyKey"),
                    )
                } else {
                    assertEquals(label, 1, f.remote.resets.size)
                    assertNull(label, f.entry.recovery!!.reset)
                }
            }
        }
    }

    @Test
    fun cancelledOrRetiredPreDispatchResetPreservesDraftAndAllowsFreshRecovery() = runTest {
        withRecovery { f ->
            val original = f.history.uiState.value.thread!!
            f.composer.recover(target, FAILURE, true)
            f.composer.uiState.first { it.entry(target).recovery?.reset != null }
            f.history.open(original.copy(selectedModel = "another-model"))
            f.idle()
            f.assertNoWrites()

            f.history.open(original)
            f.history.uiState.first { it.phase == HistoryPhase.Ready }
            val nextFailure = UUID.randomUUID().toString()
            val nextRun = UUID.randomUUID().toString()
            val earlier = f.remote.rows.get().map(HistoryEvent::archiveJson).toTypedArray()
            f.remote.set(
                *earlier,
                recoveryInput(3, run = nextRun),
                recoveryFailure(seq = 4, id = nextFailure, run = nextRun),
            )
            f.refresh()
            f.awaitReadyFailure(nextFailure)
            f.recoverAndWait(reset = true, failure = nextFailure)
            f.assertCounts(resets = 1, inputs = 1)
        }
        withRecovery { f ->
            val original = f.history.uiState.value.thread!!
            f.composer.edit(target, "Keep the unsent draft")
            f.composer.recover(target, FAILURE)
            f.composer.uiState.first { it.entry(target).recovery != null }
            f.history.open(original.copy(selectedModel = "another-model"))
            f.idle()
            assertNull(f.entry.recovery!!.reset)
            assertTrue(f.remote.inputs.isEmpty())

            f.history.open(original)
            f.recovery.uiState.first {
                it.phase == ChatReadPhase.Ready && it.selection?.model == original.selectedModel
            }
            f.composer.recover(target, FAILURE, true)
            f.composer.uiState.first { it.entry(target).recovery?.reset != null }
            f.owners.clear()
            val saved = f.journal.load(f.api.identity).journal
            assertNull(saved.entries[target.key]?.recovery)
            assertEquals("Keep the unsent draft", saved.drafts.getValue(target.key).text)
            assertNull(saved.entries[target.key]?.pending)
            f.assertNoWrites()
        }
    }

    @Test
    fun recoveredInputStopsPromotingTheRowAfterCanonicalRefresh() =
        recoveryTest(withList = true) { f ->
            val list = checkNotNull(f.list)
            val other =
                chatEventWire("77777777-7777-4777-8777-777777777777", 18, CHAT_IN_PROJECT)
                    .replace(CHAT_DATE, "2026-11-14T00:00:00.000Z")
            f.api.events = { request ->
                val listJson =
                    if (request.requestUrl?.queryParameter("sinceSeqId") == null)
                        "${chatEventWire()},$other"
                    else ""
                """{"events":[$listJson],"hasMore":false}""".toJsonResponse()
            }
            list.refresh()
            list.uiState.first { it.listPhase == ChatReadPhase.Ready }
            val baseline = list.uiState.value.threads.map { it.id }
            assertEquals(listOf(CHAT_IN_PROJECT, CHAT_PERSONAL), baseline)

            val posted = f.failSendWithLatch()
            f.composer.recover(target, FAILURE)
            posted.await()
            assertNotNull(f.entry.pending)
            assertEquals(CHAT_PERSONAL, list.uiState.value.threads.first().id)
            val previous = f.api.commandResponse
            f.api.commandResponse = { request ->
                val path = request.requestUrl!!.pathSegments
                if (path.getOrNull(3) == "inputs") {
                    val id = path[4]
                    """{"threadId":"$CHAT_PERSONAL","eventId":"$id","input":{"eventId":"$id","seqId":3,"createdAt":"$CHAT_DATE"},"replacement":null,"status":"queued","runId":null,"terminal":null}"""
                        .toJsonResponse()
                } else previous(request)
            }
            advanceTimeBy(3_000)
            f.idle()
            assertEquals(TextDisposition.Queued, f.entry.receipt?.disposition)
            assertEquals(1, f.remote.inputs.size)
            assertEquals(CHAT_PERSONAL, list.uiState.value.threads.first().id)
            val refreshed = async {
                list.uiState.first { it.listPhase == ChatReadPhase.Loading }
                list.uiState.first { it.listPhase == ChatReadPhase.Ready }
            }
            runCurrent()
            list.refresh()
            assertEquals(baseline, refreshed.await().threads.map { it.id })
        }

    @Test
    fun recoveryContinuationUsesSharedLifecycleAcrossRejectionAndProcessRestart() = runTest {
        withRecovery { f ->
            val attempts = AtomicInteger()
            val posted = CompletableDeferred<Unit>()
            f.remote.send = {
                posted.complete(Unit)
                when (attempts.incrementAndGet()) {
                    1 -> errorResponse("UNKNOWN", "Lost response", 503)
                    2 -> errorResponse("UNPROCESSABLE", "Input rejected", 422)
                    else ->
                        """{"threadId":"$CHAT_PERSONAL","createdAt":"$CHAT_DATE"}"""
                            .toJsonResponse(201)
                }
            }
            f.composer.edit(target, "Keep my unsent draft")
            f.composer.recover(target, FAILURE, true)
            posted.await()
            assertTrue(f.composer.uiState.value.recovering.isEmpty())
            assertTrue(f.composer.uiState.value.messagesFor(CHAT_PERSONAL).single().sending)

            advanceTimeBy(3_000)
            f.idle()
            f.assertCounts(resets = 1, inputs = 2)
            assertEquals(f.remote.inputs[0], f.remote.inputs[1])
            assertEquals(TextDisposition.Rejected, f.entry.receipt?.disposition)
            assertFalse(f.entry.recovery!!.submitted)
            val rejected = f.composer.uiState.value.messagesFor(CHAT_PERSONAL).single()
            assertNotNull(rejected.rejectedSend)
            runStep { f.composer.recover(target, FAILURE) }
            assertEquals(2, f.remote.inputs.size)

            f.composer.retryRejectedSend(CHAT_PERSONAL, rejected.eventId)
            f.idle()
            f.assertCounts(resets = 1, inputs = 3)
            assertEquals(f.remote.inputs[0], f.remote.inputs[2])
            assertEquals(TextDisposition.Accepted, f.entry.receipt?.disposition)
            assertTrue(f.entry.recovery!!.submitted)
            assertEquals("Keep my unsent draft", f.entry.text)

            val acceptedWire = f.remote.inputs.last()
            f.remote.set(
                recoveryInput(),
                recoveryFailure(),
                promptPayloadWire(
                    rejected.eventId,
                    3,
                    """{"userMessage":${acceptedWire.getValue("userMessage")}}""",
                ),
            )
            runStep { f.refresh() }
            f.idle()
            assertNull(f.entry.recovery)
            assertTrue(f.composer.uiState.value.messagesFor(CHAT_PERSONAL).isEmpty())
        }

        ChatListApiFixture().use { api ->
            val restartDirectory = temporary.newFolder()
            lateinit var abandonedEventId: String
            withRecovery(directory = restartDirectory, sharedApi = api) { f ->
                val posted = f.failSendWithLatch()
                f.composer.edit(target, "Draft across restart")
                f.composer.recover(target, FAILURE, true)
                posted.await()
                abandonedEventId = f.singleInputId
                val onDisk = f.journal.load(f.api.identity).journal.entries.getValue(target.key)
                assertAllNull(onDisk.pending, onDisk.recovery?.send)
                assertEquals(ResetOutcome.RESET, onDisk.recovery?.outcome)
                f.owners.clear()
            }
            withRecovery(directory = restartDirectory, sharedApi = api) { f ->
                f.composer.uiState.first { it.sync(target) == ComposerSync.Saved }
                advanceTimeBy(60_000)
                expectCurrent { assertNull(f.entry.pending) }
                assertEquals(ResetOutcome.RESET, f.entry.recovery?.outcome)
                assertEquals("Draft across restart", f.entry.text)
                assertTrue(f.composer.uiState.value.messagesFor(CHAT_PERSONAL).isEmpty())
                f.assertNoWrites()
                f.recoverAndWait()
                assertTrue(f.remote.resets.isEmpty())
                assertNotEquals(abandonedEventId, f.singleInputId)
            }
        }
    }

    @Test
    fun readFailuresLeaveHistoryAndDraftEditingUsableAndAuthFailureRetires() = recoveryTest { f ->
        f.remote.readStatus = 503
        f.recovery.refresh()
        f.recovery.uiState.first { it.phase == ChatReadPhase.Failed }
        f.composer.edit(target, "Editable during read failure")
        assertEquals(HistoryPhase.Ready, f.history.uiState.value.phase)
        assertEquals("Editable during read failure", f.entry.text)
        f.recoverAndWait(reset = true)
        assertTrue(f.remote.resets.isEmpty())
        f.remote.readStatus = 401
        f.recovery.refresh()
        f.retired.await()
        assertFalse(f.auth.get())
        assertTrue(f.remote.inputs.isEmpty())
    }

    @Test
    fun formatOneDraftSurvivesUpgradeAndUndurableResetNeverSpendsWhileContinueWorksInMemory() =
        runTest {
            withRecovery(
                before = { api, _, journal ->
                    journal
                        .persist(
                            api.identity,
                            ComposerJournal(
                                entries = mapOf(target.key to ComposerEntry(text = "Old draft")),
                            ),
                        )
                        .await()
                },
            ) { f ->
                f.composer.uiState.first { it.entry(target).text == "Old draft" }
                assertEquals(3, f.journal.load(f.api.identity).journal.format)
                f.recoverAndWait()
                val saved = f.journal.load(f.api.identity).journal
                assertEquals(3, saved.format)
                assertEquals("Old draft", saved.drafts[target.key]!!.text)
            }
            withRecovery(directory = temporary.newFile()) { f ->
                f.composer.recover(target, FAILURE, true)
                f.composer.uiState.first { target.key !in it.busy }
                f.assertNoWrites()

                f.composer.recover(target, FAILURE)
                f.composer.uiState.first {
                    target.key !in it.busy && it.entry(target).receipt != null
                }
                f.assertCounts(resets = 0, inputs = 1)
            }
        }

    @Test
    fun unavailableModelRequiresAnEligibleSavedReplacementBeforeSending() {
        val saving = AtomicBoolean(false)
        recoveryTest(
            modelSaving = { saving.get() },
            before = { _, remote, _ ->
                remote.set(recoveryInput(), recoveryFailure("unsupported_model"))
            },
        ) { f ->
            val original = checkNotNull(f.history.uiState.value.thread)
            assertFalse(checkNotNull(f.recovery.uiState.value.data).canSend)
            f.recoverAndWait()
            assertTrue(f.remote.inputs.isEmpty())

            f.history.open(original.copy(selectedModel = "replacement"))
            val missing =
                f.recovery.uiState.first {
                    it.selection?.model == "replacement" && it.phase == ChatReadPhase.Ready
                }
            assertFalse(checkNotNull(missing.data).canSend)
            f.remote.model = "replacement"
            f.recovery.refresh()
            f.recovery.uiState.first { it.data?.canSend == true }

            saving.set(true)
            f.recoverAndWait()
            assertTrue(f.remote.inputs.isEmpty())

            saving.set(false)
            f.composer.recover(target, FAILURE)
            f.composer.uiState.first { it.entry(target).receipt != null }
            assertEquals(1, f.remote.inputs.size)
        }
    }

    @Test
    fun billingAndSettingsFailuresNeverBlindlyContinueOrReset() = runTest {
        for (reason in listOf("insufficient_credits", "invalid_credentials")) {
            val label = "reason=$reason"
            val billingAttempts = AtomicInteger()
            withRecovery(
                before = { api, remote, _ ->
                    remote.set(recoveryInput(), recoveryFailure(reason))
                    val canonical = api.commandResponse
                    api.commandResponse = { request ->
                        if (
                            request.requestUrl?.encodedPath == "/api/billing/status" &&
                                billingAttempts.incrementAndGet() <= 2
                        ) {
                            errorResponse("UNAVAILABLE", "Unavailable", 503)
                        } else canonical(request)
                    }
                },
            ) { f ->
                val data = f.recovery.uiState.value.data!!
                assertFalse(label, data.classification.canContinue)
                if (reason == "insufficient_credits") {
                    assertEquals(label, 3, billingAttempts.get())
                    assertEquals(label, 0.0, data.billing!!.credits, 0.0)
                } else assertEquals(label, 0, billingAttempts.get())
                f.recoverAndWait()
                f.recoverAndWait(reset = true)
                f.assertNoWrites(label)
            }
        }
    }

    @Test
    fun stopStartedDuringHeldRecoveryReadPreventsResetAndContinue() {
        val liveRun = "abababab-abab-4bab-8bab-abababababab"
        recoveryTest({ _, remote, _ ->
            remote.set(
                recoveryInput(1, run = liveRun),
                recoveryInput(2),
                recoveryFailure(seq = 3),
            )
        }) { f ->
            f.withHeldSubscriptions { entered, release ->
                f.composer.recover(target, FAILURE, true)
                entered.await()
                f.controls.stop(CHAT_PERSONAL, listOf(liveRun))
                f.controls.uiState.first {
                    it.phases.values.singleOrNull() == RunControlPhase.Accepted
                }
                release.countDown()
                f.idle()
                assertTrue(f.remote.resets.isEmpty())
                assertEquals(liveRun, f.remote.inputs.single().str("interruptsRunId"))
                assertNull(f.entry.pending)
            }
        }
    }

    @Test
    fun modelReplacementDuringHeldAccountReadKeepsHistoryAndDraftUsable() = recoveryTest { f ->
        f.withHeldSubscriptions { entered, release ->
            f.composer.recover(target, FAILURE, true)
            entered.await()
            f.composer.edit(target, "Edited while recovery waits")
            assertEquals(HistoryPhase.Ready, f.history.uiState.value.phase)
            val original = f.history.uiState.value.thread!!
            f.history.open(original.copy(selectedModel = "another-model"))
            f.recovery.uiState.first { it.selection?.model == "another-model" }
            f.history.open(original)
            f.recovery.uiState.first { it.selection?.model == original.selectedModel }
            release.countDown()
            f.idle()
            f.assertNoWrites()
            assertEquals("Edited while recovery waits", f.entry.text)
        }
    }

    @Test
    fun checkingAnUnknownResetAfterRestartKeepsItsKeyAndDropsTheUnconfirmedSend() =
        runChatApiTest { api ->
            val directory = temporary.newFolder()
            val restart = temporary.newFolder()
            lateinit var originalKey: String
            lateinit var abandonedEvent: String
            withRecovery(directory = directory, sharedApi = api) { f ->
                f.remote.reset = {
                    // The process can lose its next journal write after the provider spends the
                    // credit.
                    val saved =
                        checkNotNull(directory.listFiles()).single { it.extension == "json" }
                    saved.copyTo(restart.resolve(saved.name))
                    outcomeResponse("reset")
                }
                val posted = f.failSendWithLatch("Lost send response")
                f.composer.edit(target, "Restore this draft")
                f.composer.recover(target, FAILURE, true)
                posted.await()
                originalKey = checkNotNull(f.entry.recovery?.reset).idempotencyKey
                abandonedEvent = f.singleInputId
                f.owners.clear()
            }
            withRecovery(directory = restart, sharedApi = api) { f ->
                val entry = f.entry
                val attempt = checkNotNull(entry.recovery)
                assertNull(attempt.outcome)
                val reset = checkNotNull(attempt.reset)
                assertEquals(originalKey, reset.idempotencyKey)
                assertEquals("Restore this draft", entry.text)
                f.assertNoWrites()
                f.remote.reset = { outcomeResponse("alreadyRedeemed") }
                f.checkResetAndWait(originalKey)
                val (account, request) = f.remote.resets.single()
                assertEquals(reset.accountId, account)
                assertEquals(originalKey, request.str("idempotencyKey"))
                assertNotEquals(abandonedEvent, f.singleInputId)
            }
        }

    private fun claudeUsageWindowJson(
        remainingPercent: Int?,
        resetAt: String?,
        windowSeconds: Int,
    ): String {
        val used = remainingPercent?.let { 100 - it }?.toString() ?: "null"
        val remaining = remainingPercent?.toString() ?: "null"
        val reset = resetAt?.let { "\"$it\"" } ?: "null"
        return """{"usedPercent":$used,"remainingPercent":$remaining,"resetAt":$reset,"windowSeconds":$windowSeconds}"""
    }

    private fun claudeModelWindowJson(
        key: String,
        label: String,
        remainingPercent: Int? = 0,
        resetAt: String?,
    ): String {
        val used = remainingPercent?.let { 100 - it }?.toString() ?: "null"
        val remaining = remainingPercent?.toString() ?: "null"
        val reset = resetAt?.let { "\"$it\"" } ?: "null"
        return """{"key":"$key","label":"$label","usedPercent":$used,"remainingPercent":$remaining,"resetAt":$reset,"windowSeconds":604800}"""
    }

    private fun claudeSubscriptionJson(
        fiveHour: String? = null,
        weekly: String? = null,
        modelWindows: List<String> = emptyList(),
    ): String {
        val five = fiveHour ?: "null"
        val week = weekly ?: "null"
        val models = modelWindows.joinToString(",", "[", "]")
        return """{"id":"claude-active","type":"claude-code-oauth-token","framework":"claude-code","isActive":true,"createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","accountEmail":"claude@example.test","needsReconnect":false,"lastRefreshErrorCode":null,"subscriptionUsage":{"fiveHour":$five,"weekly":$week,"modelWindows":$models}}"""
    }

    private suspend fun Fixture.appendOutputError(
        seqStart: Long,
        error: String,
    ): FailureRecoveryData {
        val runId = UUID.randomUUID().toString()
        val failureId = UUID.randomUUID().toString()
        remote.set(
            recoveryInput(seqStart, run = runId),
            historyEventWire(
                failureId,
                seqStart + 1,
                type = "output.error",
                payload = """{"error":"$error"}""",
                run = runId,
            ),
        )
        refresh()
        return awaitReadyFailure(failureId)
    }

    @Test
    fun claudeModelLimitMatchesOpusAndSonnetIndependentlyOfWindowOrderAndNeverSubstitutes() {
        val opusReset = "2026-12-28T10:00:00.000Z"
        val sonnetReset = "2026-12-29T18:30:00.000Z"
        val fiveHourReset = "2026-12-26T15:00:00.000Z"
        val weeklyReset = "2026-12-30T00:00:00.000Z"
        val initialFailureId = UUID.randomUUID().toString()
        val initialRunId = UUID.randomUUID().toString()
        recoveryTest({ _, remote, _ ->
            remote.provider = "claude-code-oauth-token"
            remote.subscriptions =
                subscriptionsBody(
                    claudeSubscriptionJson(
                        modelWindows = listOf(claudeModelWindowJson("opus", "Opus", 0, opusReset)),
                    ),
                )
            remote.set(
                recoveryInput(1, run = initialRunId),
                historyEventWire(
                    initialFailureId,
                    2,
                    type = "output.error",
                    payload = """{"error":"You’ve hit your Opus limit"}""",
                    run = initialRunId,
                ),
            )
        }) { f ->
            // Reproduction case: single exhausted Opus window without general windows.
            val opusOnly = f.recoveryData
            assertEquals(FailureKind.Usage, opusOnly.classification.kind)
            assertEquals(RecoveryFramework.Claude, opusOnly.classification.framework)
            assertEquals(RecoveryLimit.Model, opusOnly.classification.limit)
            assertEquals("opus", opusOnly.classification.limitModel)
            assertEquals(listOf(opusReset), opusOnly.resetTimes)
            assertTrue(opusOnly.canSend)
            assertNull(opusOnly.resetAccount)

            // Opus and Sonnet together with distinct times.
            f.remote.subscriptions =
                subscriptionsBody(
                    claudeSubscriptionJson(
                        modelWindows =
                            listOf(
                                claudeModelWindowJson("opus", "Opus", 0, opusReset),
                                claudeModelWindowJson("sonnet", "Sonnet", 0, sonnetReset),
                            ),
                    ),
                )
            val opusMatched = checkNotNull(f.refreshRecovery())
            assertEquals(listOf(opusReset), opusMatched.resetTimes)

            val sonnetMatched = f.appendOutputError(3, "You've hit your Sonnet 4 limit")
            assertEquals(RecoveryLimit.Model, sonnetMatched.classification.limit)
            assertEquals("sonnet", sonnetMatched.classification.limitModel)
            assertEquals(listOf(sonnetReset), sonnetMatched.resetTimes)

            // Reversed window order still resolves Opus to its own reset time.
            f.remote.subscriptions =
                subscriptionsBody(
                    claudeSubscriptionJson(
                        modelWindows =
                            listOf(
                                claudeModelWindowJson("sonnet", "Sonnet", 0, sonnetReset),
                                claudeModelWindowJson("opus", "Opus", 0, opusReset),
                            ),
                    ),
                )
            val reversedOpus = f.appendOutputError(5, "You’ve hit your Opus limit")
            assertEquals(listOf(opusReset), reversedOpus.resetTimes)

            // Missing match never substitutes another model or general window.
            f.remote.subscriptions =
                subscriptionsBody(
                    claudeSubscriptionJson(
                        fiveHour = claudeUsageWindowJson(0, fiveHourReset, 18_000),
                        weekly = claudeUsageWindowJson(0, weeklyReset, 604_800),
                        modelWindows =
                            listOf(claudeModelWindowJson("sonnet", "Sonnet", 0, sonnetReset)),
                    ),
                )
            assertEquals(emptyList<String>(), checkNotNull(f.refreshRecovery()).resetTimes)

            // Missing or invalid time on the matching family yields no renewal time.
            f.remote.subscriptions =
                subscriptionsBody(
                    claudeSubscriptionJson(
                        weekly = claudeUsageWindowJson(0, weeklyReset, 604_800),
                        modelWindows =
                            listOf(
                                claudeModelWindowJson("opus", "Opus", 0, null),
                                claudeModelWindowJson("sonnet", "Sonnet", 0, sonnetReset),
                            ),
                    ),
                )
            assertEquals(emptyList<String>(), checkNotNull(f.refreshRecovery()).resetTimes)

            f.remote.subscriptions =
                subscriptionsBody(
                    claudeSubscriptionJson(
                        modelWindows =
                            listOf(
                                claudeModelWindowJson("opus", "Opus", 0, "unavailable"),
                                claudeModelWindowJson("sonnet", "Sonnet", 0, sonnetReset),
                            ),
                    ),
                )
            assertEquals(emptyList<String>(), checkNotNull(f.refreshRecovery()).resetTimes)

            // Ambiguous multi-family message omits renewal times even when all windows are timed.
            f.remote.subscriptions =
                subscriptionsBody(
                    claudeSubscriptionJson(
                        weekly = claudeUsageWindowJson(0, weeklyReset, 604_800),
                        modelWindows =
                            listOf(
                                claudeModelWindowJson("opus", "Opus", 0, opusReset),
                                claudeModelWindowJson("sonnet", "Sonnet", 0, sonnetReset),
                            ),
                    ),
                )
            val ambiguous = f.appendOutputError(7, "Claude usage limit reached for Opus and Sonnet")
            assertEquals(RecoveryLimit.Model, ambiguous.classification.limit)
            assertNull(ambiguous.classification.limitModel)
            assertEquals(emptyList<String>(), ambiguous.resetTimes)
            assertNull(ambiguous.resetAccount)

            // Continuation stays available and never invokes a subscription reset.
            f.recoverAndWait(failure = ambiguous.failure.id)
            f.assertCounts(resets = 0, inputs = 1)
            assertEquals("continue", f.remote.inputs.single().str("prompt"))
        }
    }

    @Test
    fun claudeExhaustedWeeklyWindowNeverSubstitutesForModelLimitsAndPreservesGeneralLimits() {
        val fiveHourReset = "2026-12-26T15:00:00.000Z"
        val weeklyReset = "2026-12-30T00:00:00.000Z"
        val opusReset = "2026-12-28T10:00:00.000Z"
        val sonnetReset = "2026-12-29T18:30:00.000Z"
        val initialFailureId = UUID.randomUUID().toString()
        val initialRunId = UUID.randomUUID().toString()
        recoveryTest({ _, remote, _ ->
            remote.provider = "claude-code-oauth-token"
            remote.subscriptions =
                subscriptionsBody(
                    claudeSubscriptionJson(
                        fiveHour = claudeUsageWindowJson(80, fiveHourReset, 18_000),
                        weekly = claudeUsageWindowJson(0, weeklyReset, 604_800),
                        modelWindows =
                            listOf(
                                claudeModelWindowJson("opus", "Opus", 60, opusReset),
                                claudeModelWindowJson("sonnet", "Sonnet", 40, sonnetReset),
                            ),
                    ),
                )
            remote.set(
                recoveryInput(1, run = initialRunId),
                historyEventWire(
                    initialFailureId,
                    2,
                    type = "output.error",
                    payload = """{"error":"You’ve hit your Opus limit"}""",
                    run = initialRunId,
                ),
            )
        }) { f ->
            // Explicit Opus limit keeps Opus's own time even when overall weekly is exhausted.
            assertEquals(listOf(opusReset), f.recoveryData.resetTimes)

            // When Opus lacks a reset time, exhausted overall weekly is never substituted.
            f.remote.subscriptions =
                subscriptionsBody(
                    claudeSubscriptionJson(
                        fiveHour = claudeUsageWindowJson(80, fiveHourReset, 18_000),
                        weekly = claudeUsageWindowJson(0, weeklyReset, 604_800),
                        modelWindows =
                            listOf(
                                claudeModelWindowJson("opus", "Opus", 60, null),
                                claudeModelWindowJson("sonnet", "Sonnet", 40, sonnetReset),
                            ),
                    ),
                )
            assertEquals(emptyList<String>(), checkNotNull(f.refreshRecovery()).resetTimes)

            // Explicit general limits and unknown limits keep their existing behavior.
            val weekly = f.appendOutputError(3, "You’ve hit your weekly limit")
            assertEquals(RecoveryLimit.Weekly, weekly.classification.limit)
            assertNull(weekly.classification.limitModel)
            assertEquals(listOf(weeklyReset), weekly.resetTimes)

            val fiveHour = f.appendOutputError(5, "You’ve hit your 5-hour limit")
            assertEquals(RecoveryLimit.FiveHour, fiveHour.classification.limit)
            assertNull(fiveHour.classification.limitModel)
            assertEquals(listOf(fiveHourReset), fiveHour.resetTimes)

            // Exhausted weekly must not clamp unexhausted 5-hour or leak model windows on Unknown.
            val unknownOutput = f.appendOutputError(7, "Claude Code rate limit reached")
            assertEquals(RecoveryLimit.Unknown, unknownOutput.classification.limit)
            assertNull(unknownOutput.classification.limitModel)
            assertEquals(listOf(weeklyReset), unknownOutput.resetTimes)

            val runFailureId = UUID.randomUUID().toString()
            val runFailureRunId = UUID.randomUUID().toString()
            f.remote.set(
                recoveryInput(9, run = runFailureRunId),
                recoveryFailure("usage_limit", seq = 10, id = runFailureId, run = runFailureRunId),
            )
            f.refresh()
            val unknownRun = f.awaitReadyFailure(runFailureId)
            assertEquals(RecoveryLimit.Unknown, unknownRun.classification.limit)
            assertNull(unknownRun.classification.limitModel)
            assertEquals(listOf(weeklyReset), unknownRun.resetTimes)
        }
    }

    @Test
    fun sharedControllersAndStaleFailureCannotDispatchASecondReset() = recoveryTest { f ->
        val peer =
            ChatComposerModel(
                    f.api.service,
                    f.journal,
                    f.api.identity,
                    f.auth::get,
                    { throw it },
                    {},
                    f.recovery.composerRecovery(),
                    f.history.composerHistory(),
                )
                .also { f.owners.put("peer", it) }
        peer.open(target)
        f.withHeldReset { entered, release ->
            f.composer.recover(target, FAILURE, true)
            entered.await()
            peer.recover(target, FAILURE, true)
            f.remote.set(recoveryInput(), recoveryFailure(), recoveryInput(3))
            f.refresh()
            release.countDown()
            f.idle()
            f.assertCounts(resets = 1, inputs = 0)
            val peerRecovery = peer.uiState.value.entry(target).recovery!!
            assertEquals(ResetOutcome.RESET, peerRecovery.outcome)
            val expected = peerRecovery.selection
            assertEquals(expected, f.composer.uiState.value.recoveryResetNewerMessage[target.key])
            assertFalse(target.key in f.composer.uiState.value.recoveryFailures)
        }
    }
}

class AssistantFailureTest {
    private fun checkpoint(vararg wire: String): HistoryCheckpoint {
        val rows = wire.map(HistoryEvent::decode)
        val cursor = HistoryCursor(rows.last().id, rows.last().seqId)
        return HistoryCheckpoint(CHAT_PERSONAL, rows, cursor)
    }

    private fun latest(vararg wire: String) = latestAssistantFailure(checkpoint(*wire))

    private fun outputError(id: String, seq: Long) =
        historyEventWire(
            id,
            seq,
            type = "output.error",
            payload = """{"error":"Ordinary output error"}""",
        )

    @Test
    fun latestRenderableFailureRespectsCanonicalTurnsAndQueuedAutomation() {
        val input = recoveryInput()
        val failure = recoveryFailure()
        val lateLegacy = outputError("late-legacy", 3)
        assertEquals(AssistantFailure.Run(FAILURE, "usage_limit"), latest(input, failure))
        assertEquals(latest(input, failure), latest(input, failure, lateLegacy))
        val expectedValue = latest(input, failure)
        assertEquals(expectedValue, latest(input, failure, replyEventWire("blank", 3, " \n")))
        assertEquals(
            AssistantFailure.Output("late-legacy", "Ordinary output error"),
            latest(input, failure, recoveryInput(3), outputError("late-legacy", 4)),
        )
        val expected = AssistantFailure.Output("output", "Ordinary output error")
        assertEquals(expected, latest(input, outputError("output", 3)))
        assertNull(latest(input, failure, recoveryInput(3)))
        assertEquals(FAILURE, latest(input, failure, RecoveryApi.queuedAutomation("queued"))?.id)
        assertNull(latest(input, failure, replyEventWire("answer", 3, "Later answer")))
    }

    @Test
    fun hasNewerMessageAfterFailureDetectsQueuedAndDeliveredMessagesOnly() {
        val input = recoveryInput()
        val failure = recoveryFailure()
        val queuedPrompt =
            promptPayloadWire("queued-prompt", 3, """{"prompt":"Follow-up"}""", run = null)
        val cancelled = historyEventWire("cancelled", 3, type = "run.cancelled", payload = "{}")
        val payload = """{"error":"Rejected"}"""
        val rejected = historyEventWire("rejected", 4, type = "input.rejected", payload = payload)

        fun hasNewer(vararg wire: String) =
            hasNewerMessageAfterFailure(checkpoint(*wire), failureId = FAILURE)

        assertFalse(hasNewer(input, failure))
        assertFalse(hasNewer(input, failure, cancelled, rejected))
        assertTrue(hasNewer(input, failure, RecoveryApi.queuedAutomation("queued-automation")))
        assertTrue(hasNewer(input, failure, queuedPrompt))
        assertTrue(hasNewer(input, failure, recoveryInput(3)))
    }

    @Test
    fun structuredReasonsWithoutContinueStayIneligibleOnPersonalRoutes() {
        fun classify(
            failure: AssistantFailure,
            framework: RecoveryFramework? = RecoveryFramework.Codex,
        ) = classifyFailure(failure, framework)
        val ineligible =
            listOf(
                "invalid_credentials",
                "insufficient_credits",
                "context_window_exceeded",
                "terms_acceptance_required",
                "input_too_large",
                "provider_image_too_large",
                "safety_policy_refusal",
                "future_reason",
            )
        for (reason in ineligible) {
            val result = classify(AssistantFailure.Run("id", reason))
            assertFalse("reason=$reason", result.canContinue)
        }
        assertTrue(classify(AssistantFailure.Run("id", "provider_server_error"), null).canContinue)
        val legacySafety =
            classify(
                AssistantFailure.Output(
                    "id",
                    """Bad request: {"error":{"code":"content_policy_violation"}}""",
                ),
            )
        assertEquals(FailureKind.Safety, legacySafety.kind)
        assertFalse(legacySafety.canContinue)
        val actual =
            classify(AssistantFailure.Output("id", "You've hit your usage limit for gpt-5")).limit
        assertEquals(RecoveryLimit.Model, actual)
        for (space in listOf('\u00a0', '\u2009', '\ufeff')) {
            val diagnostic = "You've${space}hit your usage limit"
            val failure = AssistantFailure.Output("id", diagnostic)
            assertEquals("space=${space.code}", FailureKind.Usage, classify(failure).kind)
            assertEquals("space=${space.code}", diagnostic, failure.error)
        }
    }

    @Test
    fun claudeUsageLimitRetainsUnambiguousModelFamilyAndHandlesAmbiguousAndGeneralErrors() {
        fun classify(error: String) =
            classifyFailure(AssistantFailure.Output("id", error), RecoveryFramework.Claude)

        val unambiguous =
            listOf(
                "You’ve hit your Opus limit" to "opus",
                "You've hit your Opus 4.5 limit · resets 10am" to "opus",
                "You've hit your Opus weekly limit" to "opus",
                "You've hit your Opus 4.5 weekly limit" to "opus",
                "You've hit your Opus limit. Your weekly limit is still available." to "opus",
                "You've hit your Sonnet 4 limit" to "sonnet",
                "You've hit your Haiku limit" to "haiku",
                "You've hit your Opus limit. Opus resets later." to "opus",
                "Claude Code rate limit reached for Sonnet" to "sonnet",
                "Claude Code rate limit reached: Opus weekly limit" to "opus",
            )
        for ((error, expectedFamily) in unambiguous) {
            val result = classify(error)
            assertEquals(error, FailureKind.Usage, result.kind)
            assertEquals(error, RecoveryFramework.Claude, result.framework)
            assertEquals(error, RecoveryLimit.Model, result.limit)
            assertEquals(error, expectedFamily, result.limitModel)
        }

        val ambiguous =
            listOf(
                "Claude usage limit reached for Opus and Sonnet",
                "You've hit your Opus limit. Try Sonnet instead.",
                "You've hit your Opus limit and you've hit your weekly limit",
                "Claude Code rate limit reached: weekly limit and Opus",
                "Claude Code rate limit reached: Opus weekly limit and 5-hour limit",
                "Claude Code rate limit reached: Opus weekly limit and weekly limit",
            )
        for (error in ambiguous) {
            val result = classify(error)
            assertEquals(error, FailureKind.Usage, result.kind)
            assertEquals(error, RecoveryFramework.Claude, result.framework)
            assertEquals(error, RecoveryLimit.Model, result.limit)
            assertNull(error, result.limitModel)
        }

        val general =
            listOf(
                "You've hit your 5-hour limit" to RecoveryLimit.FiveHour,
                "You've hit your session limit" to RecoveryLimit.FiveHour,
                "You've hit your 5-hour limit. Your weekly limit is still available." to
                    RecoveryLimit.FiveHour,
                "You've hit your 5-hour limit. Your Opus weekly limit is still available." to
                    RecoveryLimit.FiveHour,
                "You've hit your weekly limit" to RecoveryLimit.Weekly,
                "You've hit your weekly limit while using Opus" to RecoveryLimit.Weekly,
                "You've hit your weekly limit. Your Opus weekly limit is still available." to
                    RecoveryLimit.Weekly,
                "Claude Code rate limit reached" to RecoveryLimit.Unknown,
            )
        for ((error, expectedLimit) in general) {
            val result = classify(error)
            assertEquals(error, FailureKind.Usage, result.kind)
            assertEquals(error, RecoveryFramework.Claude, result.framework)
            assertEquals(error, expectedLimit, result.limit)
            assertNull(error, result.limitModel)
        }

        val structured =
            classifyFailure(AssistantFailure.Run("id", "usage_limit"), RecoveryFramework.Claude)
        assertEquals(RecoveryLimit.Unknown, structured.limit)
        assertNull(structured.limitModel)

        val codexModel =
            classifyFailure(
                AssistantFailure.Output("id", "You've hit your usage limit for gpt-5"),
                RecoveryFramework.Codex,
            )
        assertEquals(RecoveryLimit.Model, codexModel.limit)
        assertNull(codexModel.limitModel)
    }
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
