package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.generated.ChatArchive
import ai.okou.android.api.generated.ResetSubscriptionResultOutcome
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class AssistantRecoveryModelTest {
    @get:Rule val temporary = TemporaryFolder()
    private val target = ComposerTarget(threadId = CHAT_PERSONAL)

    private class Fixture(
        val api: ChatListApiFixture,
        val remote: RecoveryApiFixture,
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

    private fun recoveryTest(
        directory: File? = null,
        withList: Boolean = false,
        sharedApi: ChatListApiFixture? = null,
        modelSaving: (String) -> Boolean = { false },
        before: suspend (ChatListApiFixture, RecoveryApiFixture, ComposerJournalStore) -> Unit =
            { _, _, _ ->
            },
        block: suspend TestScope.(Fixture) -> Unit,
    ) = runTest {
        withRecovery(
            directory = directory ?: temporary.newFolder(),
            withList = withList,
            sharedApi = sharedApi,
            modelSaving = modelSaving,
            before = before,
            block = block,
        )
    }

    private suspend fun TestScope.withRecovery(
        directory: File = temporary.newFolder(),
        withList: Boolean = false,
        sharedApi: ChatListApiFixture? = null,
        modelSaving: (String) -> Boolean = { false },
        before: suspend (ChatListApiFixture, RecoveryApiFixture, ComposerJournalStore) -> Unit =
            { _, _, _ ->
            },
        block: suspend TestScope.(Fixture) -> Unit,
    ) {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val context = ApplicationProvider.getApplicationContext<TestOkouApplication>()
        val cache = ChatCacheStore(context, temporary.newFolder(), dispatcher)
        val journal = ComposerJournalStore(context, directory, dispatcher)
        val controlOwners = RunControlOwners()
        val owners = ViewModelStore()
        val auth = AtomicBoolean(true)
        val retired = CompletableDeferred<Unit>()
        try {
            val api = sharedApi ?: ChatListApiFixture()
            try {
                val remote = RecoveryApiFixture(api)
                remote.set(RecoveryApiFixture.input(), RecoveryApiFixture.failure())
                before(api, remote, journal)
                val failure: (Exception) -> Unit = {
                    auth.set(false)
                    owners.clear()
                    retired.complete(Unit)
                }
                val list =
                    if (withList)
                        ChatListModel(
                                api.service,
                                cache,
                                api.identity,
                                auth::get,
                                failure,
                                dispatcher,
                            )
                            .also { owners.put("list", it) }
                    else null
                val lease = if (list == null) cache.open(api.identity, auth::get) else null
                val history =
                    list?.history
                        ?: ConversationHistoryModel(
                            api.service,
                            checkNotNull(lease),
                            backgroundScope,
                            auth::get,
                            failure,
                            {},
                            dispatcher,
                        )
                try {
                    val controls =
                        ViewModelProvider(
                            owners,
                            viewModelFactory {
                                initializer {
                                    RunControlsModel(
                                        api.service,
                                        controlOwners,
                                        api.identity,
                                        history,
                                        auth::get,
                                        failure,
                                        dispatcher,
                                    )
                                }
                            },
                        )[RunControlsModel::class.java]
                    val recovery =
                        AssistantRecoveryModel(
                                api.service,
                                history,
                                controls,
                                auth::get,
                                failure,
                                dispatcher,
                                modelSaving = modelSaving,
                            )
                            .also { owners.put("recovery", it) }
                    val composer =
                        ChatComposerModel(
                                api.service,
                                journal,
                                api.identity,
                                auth::get,
                                failure,
                                {},
                                recovery,
                                chatList = list,
                            )
                            .also { owners.put("composer", it) }
                    val thread =
                        Json.decodeFromString<ChatArchive>(
                                """{"chatThreads":[{"id":"$CHAT_PERSONAL","projectId":null,"title":"Thread","sortAt":"$CHAT_DATE","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","pinnedAt":null,"archived":false,"renamedAt":null,"selectedModel":"gpt-recovery","serviceTier":"priority"}]}""",
                            )
                            .chatThreads
                            .single()
                    history.open(thread)
                    history.uiState.first {
                        it.phase == HistoryPhase.Ready && it.detailPhase == ChatReadPhase.Ready
                    }
                    recovery.uiState.first {
                        it.phase in setOf(ChatReadPhase.Ready, ChatReadPhase.Failed)
                    }
                    composer.open(target)
                    composer.uiState.first { it.persistence != ComposerPersistence.Loading }
                    block(
                        Fixture(
                            api,
                            remote,
                            history,
                            recovery,
                            composer,
                            journal,
                            owners,
                            auth,
                            retired,
                            controls,
                            list,
                        ),
                    )
                } finally {
                    owners.clear()
                    if (lease != null) {
                        history.close()
                        lease.close()
                    }
                }
            } finally {
                if (sharedApi == null) api.close()
            }
        } finally {
            journal.close()
            cache.close()
            Dispatchers.resetMain()
        }
    }

    private val Fixture.entry
        get() = composer.uiState.value.entry(target)

    private val Fixture.singleInputId
        get() = remote.inputs.single().str("clientEventId")

    private fun JsonObject.str(key: String) = getValue(key).jsonPrimitive.content

    private fun outcomeResponse(outcome: String) = jsonResponse("""{"outcome":"$outcome"}""")

    private fun errorResponse(code: String, message: String, status: Int) =
        jsonResponse("""{"error":{"code":"$code","message":"$message"}}""").setResponseCode(status)

    private fun subscriptionJson(
        id: String,
        type: String,
        isActive: Boolean? = null,
        email: String? = null,
        resetAt: String? = null,
    ): String {
        val activeField = if (isActive != null) ""","isActive":$isActive""" else ""
        val emailField = if (email != null) ""","accountEmail":"$email"""" else ""
        val usageField =
            if (resetAt != null) {
                ""","subscriptionUsage":{"fiveHour":null,"weekly":{"usedPercent":100,"remainingPercent":0,"resetAt":"$resetAt","windowSeconds":604800}}"""
            } else ""
        return """{"id":"$id","type":"$type","framework":"codex"$activeField,"createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","needsReconnect":false,"lastRefreshErrorCode":null$emailField$usageField}"""
    }

    private fun subscriptionsBody(vararg entries: String) =
        """{"subscriptions":[${entries.joinToString(",")}]}"""

    private suspend fun Fixture.idle() {
        composer.uiState.first {
            target.key !in it.busy && it.persistence != ComposerPersistence.Pending
        }
    }

    private suspend fun Fixture.recoverAndWait(
        reset: Boolean = false,
        failure: String = RecoveryApiFixture.FAILURE,
    ) {
        composer.recover(target, failure, reset)
        idle()
    }

    private suspend fun Fixture.refreshRecovery() =
        recovery.refresh().let { recovery.uiState.first { it.phase == ChatReadPhase.Ready }.data }

    private suspend fun Fixture.refresh() {
        val revision = history.uiState.value.confirmation!!.revision
        history.invalidate(CHAT_PERSONAL)
        history.uiState.first {
            it.phase == HistoryPhase.Ready && (it.confirmation?.revision ?: 0) > revision
        }
    }

    private suspend fun withGate(
        install: (CompletableDeferred<Unit>, CountDownLatch) -> Unit,
        block: suspend (CompletableDeferred<Unit>, CountDownLatch) -> Unit,
    ) {
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        install(entered, release)
        try {
            block(entered, release)
        } finally {
            release.countDown()
        }
    }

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
                        entered.complete(Unit)
                        release.await()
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
        recoveryTest(
            before = { _, remote, _ ->
                remote.provider = "antigravity"
                remote.subscriptions =
                    subscriptionsBody(
                        subscriptionJson("chatgpt", "codex-oauth-token", isActive = true),
                        subscriptionJson("google-old", "antigravity", isActive = false),
                        subscriptionJson(
                            "google-active",
                            "antigravity",
                            isActive = true,
                            email = "google@example.test",
                            resetAt = resetAt,
                        ),
                    )
            },
        ) { f ->
            val active = checkNotNull(f.recovery.uiState.value.data)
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
                    subscriptionJson("google-old", "antigravity", isActive = false),
                    subscriptionJson(
                        "google-null-active",
                        "antigravity",
                        email = "google-null@example.test",
                        resetAt = resetAt,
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
                RecoveryApiFixture.input(3, run = outputRunId),
                historyEventWire(
                    outputFailureId,
                    4,
                    type = "output.error",
                    payload = """{"error":"Antigravity upstream failure"}""",
                    run = outputRunId,
                ),
            )
            f.refresh()
            val outputRecovery =
                checkNotNull(
                    f.recovery.uiState
                        .first {
                            it.phase == ChatReadPhase.Ready &&
                                it.selection?.failureId == outputFailureId
                        }
                        .data,
                )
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
        f.composer.recover(target, RecoveryApiFixture.FAILURE)
        f.recoverAndWait()
        val wire = f.remote.inputs.single()
        assertEquals("continue", wire.str("prompt"))
        assertEquals("Preserve 草稿\n🙂", f.entry.text)
        assertNotEquals(RecoveryApiFixture.FAILURE, wire.str("clientEventId"))
        UUID.fromString(wire.str("clientEventId"))
        assertFalse("model" in wire)
        assertEquals("fast", wire.getValue("runOptions").jsonObject.str("codexServiceTier"))
        val model =
            wire.getValue("userMessage").jsonObject.getValue("parts").jsonArray.last().jsonObject
        assertEquals("gpt-recovery", model.str("selectedModel"))
        f.composer.recover(target, RecoveryApiFixture.FAILURE)
        runCurrent()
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
        assertNull(original.reset)
        assertNull(f.entry.pending)
        assertTrue(f.remote.inputs.isEmpty())
        f.api.commandResponse = previous
        f.recoverAndWait(reset = true)
        assertEquals(1, f.remote.resets.size)
        assertEquals(checkNotNull(original.send).clientEventId, f.singleInputId)
        assertEquals("Keep this draft", f.entry.text)
    }

    @Test
    fun definitiveNoCreditCanStartNewResetOnlyAfterExplicitChoiceWithFreshCredits() =
        recoveryTest { f ->
            f.remote.reset = {
                f.remote.credits = 0
                outcomeResponse("noCredit")
            }
            f.recoverAndWait(reset = true)
            val original = f.entry.recovery!!
            assertEquals(ResetSubscriptionResultOutcome.NOCREDIT, original.outcome)
            f.refreshRecovery()
            f.recoverAndWait(reset = true)
            assertEquals(1, f.remote.resets.size)
            assertTrue(f.remote.inputs.isEmpty())
            f.remote.credits = 1
            f.refreshRecovery()
            runCurrent()
            assertEquals(1, f.remote.resets.size)
            f.remote.reset = { outcomeResponse("reset") }
            f.recoverAndWait(reset = true)
            assertEquals(2, f.remote.resets.size)
            assertNotEquals(
                f.remote.resets[0].second.getValue("idempotencyKey"),
                f.remote.resets[1].second.getValue("idempotencyKey"),
            )
            assertEquals(checkNotNull(original.send).clientEventId, f.singleInputId)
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
        f.refreshRecovery()
        runCurrent()
        assertEquals(1, f.remote.resets.size)
        f.recoverAndWait()
        assertEquals(1, f.remote.resets.size)
        f.remote.reset = { outcomeResponse("alreadyRedeemed") }
        f.composer.checkRecoveryReset(target, RecoveryApiFixture.FAILURE, "stale-key")
        f.idle()
        assertEquals(1, f.remote.resets.size)
        f.composer.checkRecoveryReset(
            target,
            RecoveryApiFixture.FAILURE,
            checkNotNull(frozen.reset).idempotencyKey,
        )
        f.idle()
        assertEquals(2, f.remote.resets.size)
        assertEquals(f.remote.resets[0], f.remote.resets[1])
        assertEquals(checkNotNull(frozen.send).clientEventId, f.singleInputId)
        assertEquals(ResetSubscriptionResultOutcome.ALREADYREDEEMED, f.entry.recovery!!.outcome)
    }

    @Test
    fun resetConfirmationCannotSpendFromAnAccountThatReplacedTheDisplayedOne() = recoveryTest { f ->
        val displayedAccount = checkNotNull(f.recovery.uiState.value.data?.resetAccount).id
        f.remote.account = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
        f.refreshRecovery()

        f.composer.confirmRecoveryReset(target, RecoveryApiFixture.FAILURE, displayedAccount)
        f.idle()
        assertTrue(f.remote.resets.isEmpty())
        assertTrue(f.remote.inputs.isEmpty())
        f.composer.confirmRecoveryReset(target, RecoveryApiFixture.FAILURE, f.remote.account)
        f.idle()
        assertEquals(f.remote.account, f.remote.resets.single().first)
        assertEquals(1, f.remote.inputs.size)
    }

    @Test
    fun accountChangedDuringResetRequiresANewDisplayedChoice() = runTest {
        for (resetAgain in listOf(false, true)) withRecovery { f ->
            withGate(
                install = { entered, release ->
                    f.remote.reset = {
                        entered.complete(Unit)
                        release.await()
                        outcomeResponse("reset")
                    }
                },
            ) { entered, release ->
                f.composer.recover(target, RecoveryApiFixture.FAILURE, true)
                entered.await()
                f.remote.account = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
                release.countDown()
                f.idle()
                assertTrue(f.remote.inputs.isEmpty())
                assertNull(f.entry.pending)
                val first = f.entry.recovery!!
                assertEquals(ResetSubscriptionResultOutcome.RESET, first.outcome)
                assertEquals(1, f.remote.resets.size)
                f.refreshRecovery()
                assertEquals(f.remote.account, f.recovery.uiState.value.data!!.account!!.id)
                f.recoverAndWait(reset = resetAgain)
                assertEquals(1, f.remote.inputs.size)
                assertNotEquals(checkNotNull(first.send).clientEventId, f.singleInputId)
                if (resetAgain) {
                    assertEquals(2, f.remote.resets.size)
                    assertEquals(f.remote.account, f.remote.resets.last().first)
                    assertNotEquals(
                        f.remote.resets.first().second.getValue("idempotencyKey"),
                        f.remote.resets.last().second.getValue("idempotencyKey"),
                    )
                } else {
                    assertEquals(1, f.remote.resets.size)
                    assertNull(f.entry.recovery!!.reset)
                }
            }
        }
    }

    @Test
    fun resetCancelledBeforeDispatchDoesNotBlockFreshFailureRecovery() = recoveryTest { f ->
        val original = f.history.uiState.value.thread!!
        f.composer.recover(target, RecoveryApiFixture.FAILURE, true)
        f.composer.uiState.first { it.entry(target).recovery?.reset != null }
        f.history.open(original.copy(selectedModel = "another-model"))
        f.idle()
        assertTrue(f.remote.resets.isEmpty())
        assertTrue(f.remote.inputs.isEmpty())

        f.history.open(original)
        f.history.uiState.first { it.phase == HistoryPhase.Ready }
        val nextFailure = UUID.randomUUID().toString()
        val nextRun = UUID.randomUUID().toString()
        val earlier = f.remote.rows.get().map(HistoryEvent::archiveJson).toTypedArray()
        f.remote.set(
            *earlier,
            RecoveryApiFixture.input(3, run = nextRun),
            RecoveryApiFixture.failure(seq = 4, id = nextFailure, run = nextRun),
        )
        f.refresh()
        f.recovery.uiState.first {
            it.phase == ChatReadPhase.Ready && it.selection?.failureId == nextFailure
        }
        f.recoverAndWait(reset = true, failure = nextFailure)
        assertEquals(1, f.remote.resets.size)
        assertEquals(1, f.remote.inputs.size)
    }

    @Test
    fun retiringBeforeResetDispatchRestoresUnsentContinueAndDraft() = recoveryTest { f ->
        val original = f.history.uiState.value.thread!!
        f.composer.edit(target, "Keep the unsent draft")
        f.composer.recover(target, RecoveryApiFixture.FAILURE)
        f.composer.uiState.first { it.entry(target).recovery != null }
        f.history.open(original.copy(selectedModel = "another-model"))
        f.idle()
        assertNull(f.entry.recovery!!.reset)
        assertTrue(f.remote.inputs.isEmpty())

        f.history.open(original)
        f.recovery.uiState.first {
            it.phase == ChatReadPhase.Ready && it.selection?.model == original.selectedModel
        }
        f.composer.recover(target, RecoveryApiFixture.FAILURE, true)
        f.composer.uiState.first { it.entry(target).recovery?.reset != null }
        f.owners.clear()
        val saved = f.journal.load(f.api.identity).journal
        assertNull(saved.entries[target.key]?.recovery)
        assertEquals("Keep the unsent draft", saved.drafts.getValue(target.key).text)
        assertNull(saved.entries[target.key]?.pending)
        assertTrue(f.remote.resets.isEmpty())
        assertTrue(f.remote.inputs.isEmpty())
    }

    @Test
    fun recoveredInputStopsPromotingTheRowAfterCanonicalRefresh() =
        recoveryTest(withList = true) { f ->
            val list = checkNotNull(f.list)
            val other =
                chatEventWire(
                        id = "77777777-7777-4777-8777-777777777777",
                        seq = 18,
                        thread = CHAT_IN_PROJECT,
                    )
                    .replace(CHAT_DATE, "2026-11-14T00:00:00.000Z")
            f.api.events = { request ->
                val listJson =
                    if (request.requestUrl?.queryParameter("sinceSeqId") == null)
                        "${chatEventWire()},$other"
                    else ""
                jsonResponse("""{"events":[$listJson],"hasMore":false}""")
            }
            list.refresh()
            list.uiState.first { it.listPhase == ChatReadPhase.Ready }
            val baseline = list.uiState.value.threads.map { it.id }
            assertEquals(listOf(CHAT_IN_PROJECT, CHAT_PERSONAL), baseline)

            val posted = CompletableDeferred<Unit>()
            f.remote.send = {
                posted.complete(Unit)
                errorResponse("UNKNOWN", "Lost response", 503)
            }
            f.composer.recover(target, RecoveryApiFixture.FAILURE)
            posted.await()
            assertNotNull(f.entry.pending)
            assertEquals(CHAT_PERSONAL, list.uiState.value.threads.first().id)
            val previous = f.api.commandResponse
            f.api.commandResponse = { request ->
                val path = request.requestUrl!!.pathSegments
                if (path.getOrNull(3) == "inputs") {
                    val id = path[4]
                    jsonResponse(
                        """{"threadId":"$CHAT_PERSONAL","eventId":"$id","input":{"eventId":"$id","seqId":3,"createdAt":"$CHAT_DATE"},"replacement":null,"status":"queued","runId":null,"terminal":null}""",
                    )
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
                        jsonResponse("""{"threadId":"$CHAT_PERSONAL","createdAt":"$CHAT_DATE"}""")
                            .setResponseCode(201)
                }
            }
            f.composer.edit(target, "Keep my unsent draft")
            f.composer.recover(target, RecoveryApiFixture.FAILURE, true)
            posted.await()
            assertTrue(f.composer.uiState.value.recovering.isEmpty())
            assertTrue(f.composer.uiState.value.messagesFor(CHAT_PERSONAL).single().sending)

            advanceTimeBy(3_000)
            f.idle()
            assertEquals(1, f.remote.resets.size)
            assertEquals(2, f.remote.inputs.size)
            assertEquals(f.remote.inputs[0], f.remote.inputs[1])
            assertEquals(TextDisposition.Rejected, f.entry.receipt?.disposition)
            assertFalse(f.entry.recovery!!.submitted)
            val rejected = f.composer.uiState.value.messagesFor(CHAT_PERSONAL).single()
            assertNotNull(rejected.rejectedSend)
            f.composer.recover(target, RecoveryApiFixture.FAILURE)
            runCurrent()
            assertEquals(2, f.remote.inputs.size)

            f.composer.retryRejectedSend(CHAT_PERSONAL, rejected.eventId)
            f.idle()
            assertEquals(1, f.remote.resets.size)
            assertEquals(3, f.remote.inputs.size)
            assertEquals(f.remote.inputs[0], f.remote.inputs[2])
            assertEquals(TextDisposition.Accepted, f.entry.receipt?.disposition)
            assertTrue(f.entry.recovery!!.submitted)
            assertEquals("Keep my unsent draft", f.entry.text)

            val acceptedWire = f.remote.inputs.last()
            f.remote.set(
                RecoveryApiFixture.input(),
                RecoveryApiFixture.failure(),
                historyEventWire(
                    rejected.eventId,
                    3,
                    type = "input.prompt",
                    payload = """{"userMessage":${acceptedWire.getValue("userMessage")}}""",
                ),
            )
            f.refresh()
            runCurrent()
            f.idle()
            assertNull(f.entry.recovery)
            assertTrue(f.composer.uiState.value.messagesFor(CHAT_PERSONAL).isEmpty())
        }

        ChatListApiFixture().use { api ->
            val restartDirectory = temporary.newFolder()
            lateinit var abandonedEventId: String
            withRecovery(directory = restartDirectory, sharedApi = api) { f ->
                val posted = CompletableDeferred<Unit>()
                f.remote.send = {
                    posted.complete(Unit)
                    errorResponse("UNKNOWN", "Lost response", 503)
                }
                f.composer.edit(target, "Draft across restart")
                f.composer.recover(target, RecoveryApiFixture.FAILURE, true)
                posted.await()
                abandonedEventId = f.singleInputId
                val onDisk = f.journal.load(f.api.identity).journal.entries.getValue(target.key)
                assertNull(onDisk.pending)
                assertNull(onDisk.recovery?.send)
                assertEquals(ResetSubscriptionResultOutcome.RESET, onDisk.recovery?.outcome)
                f.owners.clear()
            }
            withRecovery(directory = restartDirectory, sharedApi = api) { f ->
                f.composer.uiState.first { it.sync(target) == ComposerSync.Saved }
                advanceTimeBy(60_000)
                runCurrent()
                assertNull(f.entry.pending)
                assertEquals(ResetSubscriptionResultOutcome.RESET, f.entry.recovery?.outcome)
                assertEquals("Draft across restart", f.entry.text)
                assertTrue(f.composer.uiState.value.messagesFor(CHAT_PERSONAL).isEmpty())
                assertTrue(f.remote.inputs.isEmpty())
                assertTrue(f.remote.resets.isEmpty())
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
                f.composer.recover(target, RecoveryApiFixture.FAILURE, true)
                f.composer.uiState.first { target.key !in it.busy }
                assertTrue(f.remote.resets.isEmpty())
                assertTrue(f.remote.inputs.isEmpty())

                f.composer.recover(target, RecoveryApiFixture.FAILURE)
                f.composer.uiState.first {
                    target.key !in it.busy && it.entry(target).receipt != null
                }
                assertTrue(f.remote.resets.isEmpty())
                assertEquals(1, f.remote.inputs.size)
            }
        }

    @Test
    fun unavailableModelRequiresAnEligibleSavedReplacementBeforeSending() {
        val saving = AtomicBoolean(false)
        recoveryTest(
            modelSaving = { saving.get() },
            before = { _, remote, _ ->
                remote.set(
                    RecoveryApiFixture.input(),
                    RecoveryApiFixture.failure("unsupported_model"),
                )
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
            f.composer.recover(target, RecoveryApiFixture.FAILURE)
            f.composer.uiState.first { it.entry(target).receipt != null }
            assertEquals(1, f.remote.inputs.size)
        }
    }

    @Test
    fun billingAndSettingsFailuresNeverBlindlyContinueOrReset() = runTest {
        for (reason in listOf("insufficient_credits", "invalid_credentials")) {
            val billingAttempts = AtomicInteger()
            withRecovery(
                before = { api, remote, _ ->
                    remote.set(RecoveryApiFixture.input(), RecoveryApiFixture.failure(reason))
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
                assertFalse(data.classification.canContinue)
                if (reason == "insufficient_credits") {
                    assertEquals(3, billingAttempts.get())
                    assertEquals(0.0, data.billing!!.credits, 0.0)
                } else assertEquals(0, billingAttempts.get())
                f.recoverAndWait()
                f.recoverAndWait(reset = true)
                assertTrue(f.remote.resets.isEmpty())
                assertTrue(f.remote.inputs.isEmpty())
            }
        }
    }

    @Test
    fun stopStartedDuringHeldRecoveryReadPreventsResetAndContinue() {
        val liveRun = "abababab-abab-4bab-8bab-abababababab"
        recoveryTest(
            before = { _, remote, _ ->
                remote.set(
                    RecoveryApiFixture.input(1, run = liveRun),
                    RecoveryApiFixture.input(2),
                    RecoveryApiFixture.failure(seq = 3),
                )
            },
        ) { f ->
            f.withHeldSubscriptions { entered, release ->
                f.composer.recover(target, RecoveryApiFixture.FAILURE, true)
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
            f.composer.recover(target, RecoveryApiFixture.FAILURE, true)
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
            assertTrue(f.remote.resets.isEmpty())
            assertTrue(f.remote.inputs.isEmpty())
            assertEquals("Edited while recovery waits", f.entry.text)
        }
    }

    @Test
    fun noCreditStopsResetFlowButSeparateContinueDoesNotSpendAgain() = recoveryTest { f ->
        f.remote.reset = { outcomeResponse("noCredit") }
        f.recoverAndWait(reset = true)
        assertEquals(ResetSubscriptionResultOutcome.NOCREDIT, f.entry.recovery!!.outcome)
        assertNull(f.entry.pending)
        assertTrue(f.remote.inputs.isEmpty())
        f.recoverAndWait()
        assertEquals(1, f.remote.resets.size)
        assertEquals(1, f.remote.inputs.size)
    }

    @Test
    fun checkingAnUnknownResetAfterRestartKeepsItsKeyAndDropsTheUnconfirmedSend() = runTest {
        ChatListApiFixture().use { api ->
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
                val posted = CompletableDeferred<Unit>()
                f.remote.send = {
                    posted.complete(Unit)
                    errorResponse("UNKNOWN", "Lost send response", 503)
                }
                f.composer.edit(target, "Restore this draft")
                f.composer.recover(target, RecoveryApiFixture.FAILURE, true)
                posted.await()
                originalKey = checkNotNull(f.entry.recovery?.reset).idempotencyKey
                abandonedEvent = f.singleInputId
                f.owners.clear()
            }
            withRecovery(directory = restart, sharedApi = api) { f ->
                val entry = f.entry
                val attempt = checkNotNull(entry.recovery)
                assertNull(attempt.outcome)
                assertEquals(originalKey, checkNotNull(attempt.reset).idempotencyKey)
                assertEquals("Restore this draft", entry.text)
                assertTrue(f.remote.resets.isEmpty())
                assertTrue(f.remote.inputs.isEmpty())
                f.remote.reset = { outcomeResponse("alreadyRedeemed") }
                f.composer.checkRecoveryReset(target, RecoveryApiFixture.FAILURE, originalKey)
                f.idle()
                val (account, request) = f.remote.resets.single()
                assertEquals(attempt.reset.accountId, account)
                assertEquals(originalKey, request.str("idempotencyKey"))
                assertNotEquals(abandonedEvent, f.singleInputId)
            }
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
                    f.recovery,
                )
                .also { f.owners.put("peer", it) }
        peer.open(target)
        withGate(
            install = { entered, release ->
                f.remote.reset = {
                    entered.complete(Unit)
                    release.await()
                    outcomeResponse("reset")
                }
            },
        ) { entered, release ->
            f.composer.recover(target, RecoveryApiFixture.FAILURE, true)
            entered.await()
            peer.recover(target, RecoveryApiFixture.FAILURE, true)
            f.remote.set(
                RecoveryApiFixture.input(),
                RecoveryApiFixture.failure(),
                RecoveryApiFixture.input(3),
            )
            f.refresh()
            release.countDown()
            f.idle()
            assertEquals(1, f.remote.resets.size)
            assertTrue(f.remote.inputs.isEmpty())
            val peerRecovery = peer.uiState.value.entry(target).recovery!!
            assertEquals(ResetSubscriptionResultOutcome.RESET, peerRecovery.outcome)
            assertEquals(
                peerRecovery.selection,
                f.composer.uiState.value.recoveryResetNewerMessage[target.key],
            )
            assertFalse(target.key in f.composer.uiState.value.recoveryFailures)
        }
    }
}

class AssistantFailureTest {
    private fun checkpoint(vararg wire: String): HistoryCheckpoint {
        val rows = wire.map(HistoryEvent::decode)
        return HistoryCheckpoint(
            CHAT_PERSONAL,
            rows,
            HistoryCursor(rows.last().id, rows.last().seqId),
        )
    }

    private fun latest(vararg wire: String) = latestAssistantFailure(checkpoint(*wire))

    private fun outputError(id: String, seq: Long) =
        historyEventWire(
            id,
            seq,
            type = "output.error",
            payload = """{"error":"Ordinary output error"}""",
        )

    private fun queuedAutomation(id: String) =
        historyEventWire(
            id,
            3,
            type = "input.automation",
            payload =
                """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Queued work"}]}}""",
            run = null,
        )

    @Test
    fun latestRenderableFailureRespectsCanonicalTurnsAndQueuedAutomation() {
        val input = RecoveryApiFixture.input()
        val failure = RecoveryApiFixture.failure()
        val lateLegacy = outputError("late-legacy", 3)
        assertEquals(
            AssistantFailure.Run(RecoveryApiFixture.FAILURE, "usage_limit"),
            latest(input, failure),
        )
        assertEquals(latest(input, failure), latest(input, failure, lateLegacy))
        assertEquals(
            latest(input, failure),
            latest(input, failure, historyEventWire("blank", 3, payload = """{"content":" \n"}""")),
        )
        assertEquals(
            AssistantFailure.Output("late-legacy", "Ordinary output error"),
            latest(input, failure, RecoveryApiFixture.input(3), outputError("late-legacy", 4)),
        )
        assertEquals(
            AssistantFailure.Output("output", "Ordinary output error"),
            latest(input, outputError("output", 3)),
        )
        assertNull(latest(input, failure, RecoveryApiFixture.input(3)))
        assertEquals(
            RecoveryApiFixture.FAILURE,
            latest(input, failure, queuedAutomation("queued"))?.id,
        )
        assertNull(
            latest(
                input,
                failure,
                historyEventWire("answer", 3, payload = """{"content":"Later answer"}"""),
            ),
        )
    }

    @Test
    fun hasNewerMessageAfterFailureDetectsQueuedAndDeliveredMessagesOnly() {
        val input = RecoveryApiFixture.input()
        val failure = RecoveryApiFixture.failure()
        val queuedPrompt =
            historyEventWire(
                "queued-prompt",
                3,
                type = "input.prompt",
                payload = """{"prompt":"Follow-up"}""",
                run = null,
            )
        val cancelled = historyEventWire("cancelled", 3, type = "run.cancelled", payload = "{}")
        val rejected =
            historyEventWire(
                "rejected",
                4,
                type = "input.rejected",
                payload = """{"error":"Rejected"}""",
            )

        fun hasNewer(vararg wire: String) =
            hasNewerMessageAfterFailure(checkpoint(*wire), failureId = RecoveryApiFixture.FAILURE)

        assertFalse(hasNewer(input, failure))
        assertFalse(hasNewer(input, failure, cancelled, rejected))
        assertTrue(hasNewer(input, failure, queuedAutomation("queued-automation")))
        assertTrue(hasNewer(input, failure, queuedPrompt))
        assertTrue(hasNewer(input, failure, RecoveryApiFixture.input(3)))
    }

    @Test
    fun structuredReasonsWithoutContinueStayIneligibleOnPersonalRoutes() {
        for (reason in
            listOf(
                "invalid_credentials",
                "insufficient_credits",
                "context_window_exceeded",
                "terms_acceptance_required",
                "input_too_large",
                "provider_image_too_large",
                "safety_policy_refusal",
                "future_reason",
            )) {
            assertFalse(
                classifyFailure(AssistantFailure.Run("id", reason), RecoveryFramework.Codex)
                    .canContinue,
            )
        }
        assertTrue(
            classifyFailure(AssistantFailure.Run("id", "provider_server_error"), null).canContinue,
        )
        val legacySafety =
            classifyFailure(
                AssistantFailure.Output(
                    "id",
                    """Bad request: {"error":{"code":"content_policy_violation"}}""",
                ),
                RecoveryFramework.Codex,
            )
        assertEquals(FailureKind.Safety, legacySafety.kind)
        assertFalse(legacySafety.canContinue)
        val model =
            classifyFailure(
                AssistantFailure.Output("id", "You've hit your usage limit for gpt-5"),
                RecoveryFramework.Codex,
            )
        assertEquals(RecoveryLimit.Model, model.limit)
        for (space in listOf('\u00a0', '\u2009', '\ufeff')) {
            val diagnostic = "You've${space}hit your usage limit"
            val failure = AssistantFailure.Output("id", diagnostic)
            assertEquals(FailureKind.Usage, classifyFailure(failure, RecoveryFramework.Codex).kind)
            assertEquals(diagnostic, failure.error)
        }
    }
}
