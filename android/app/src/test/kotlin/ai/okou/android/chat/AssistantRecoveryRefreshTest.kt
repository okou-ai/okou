package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.RecoveryApiFixture
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.ChatArchive
import ai.okou.android.api.generated.ResetSubscriptionResultOutcome
import ai.okou.android.historyEventWire
import ai.okou.android.jsonResponse
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class AssistantRecoveryRefreshTest {
    @get:Rule val temporary = TemporaryFolder()
    private val target = ComposerTarget(threadId = CHAT_PERSONAL)

    private class Fixture(
        val api: ChatListApiFixture,
        val remote: RecoveryApiFixture,
        val history: ConversationHistoryModel,
        val recovery: AssistantRecoveryModel,
        val composer: ChatComposerModel,
        val auth: AtomicBoolean,
        val retired: CompletableDeferred<Unit>,
    )

    private suspend fun TestScope.withRecovery(
        directory: File = temporary.newFolder(),
        retryWhenActive: Flow<Boolean> = flowOf(true),
        waitForRecovery: Boolean = true,
        before: suspend (ChatListApiFixture, RecoveryApiFixture) -> Unit = { _, _ -> },
        block: suspend TestScope.(Fixture) -> Unit,
    ) {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val context = ApplicationProvider.getApplicationContext<TestOkouApplication>()
        val cache = ChatCacheStore(context, temporary.newFolder(), dispatcher)
        val journal = ComposerJournalStore(context, directory, dispatcher)
        val owners = ViewModelStore()
        val auth = AtomicBoolean(true)
        val retired = CompletableDeferred<Unit>()
        try {
            ChatListApiFixture().use { api ->
                val remote = RecoveryApiFixture(api)
                remote.set(RecoveryApiFixture.input(), RecoveryApiFixture.failure())
                before(api, remote)
                val failure: (Exception) -> Unit = {
                    auth.set(false)
                    owners.clear()
                    retired.complete(Unit)
                }
                val lease = cache.open(api.identity, auth::get)
                val history =
                    ConversationHistoryModel(
                        api.service,
                        lease,
                        backgroundScope,
                        { auth.get() },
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
                                        RunControlOwners(),
                                        api.identity,
                                        history,
                                        { auth.get() },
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
                            { auth.get() },
                            failure,
                            dispatcher,
                            retryWhenActive = retryWhenActive,
                        )
                    owners.put("recovery", recovery)
                    val composer =
                        ChatComposerModel(
                            api.service,
                            journal,
                            api.identity,
                            { auth.get() },
                            failure,
                            {},
                            recovery,
                        )
                    owners.put("composer", composer)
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
                    if (waitForRecovery) {
                        recovery.uiState.first {
                            it.phase in setOf(ChatReadPhase.Ready, ChatReadPhase.Failed)
                        }
                    }
                    composer.open(target)
                    composer.uiState.first { it.persistence != ComposerPersistence.Loading }
                    block(Fixture(api, remote, history, recovery, composer, auth, retired))
                } finally {
                    owners.clear()
                    history.close()
                    lease.close()
                }
            }
        } finally {
            journal.close()
            cache.close()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun returningToConversationRefreshesUsageLimitAccountInPlaceWithoutClearingDisplayedData() =
        runTest {
            val resetA = "2026-11-18T00:00:00.000Z"
            val resetB = "2026-11-19T12:00:00.000Z"
            withRecovery(
                before = { _, remote ->
                    remote.provider = "antigravity"
                    remote.subscriptions =
                        """
                        {"subscriptions":[
                            {"id":"google-a","type":"antigravity","framework":"codex","isActive":true,
                             "createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","needsReconnect":false,"lastRefreshErrorCode":null,
                             "accountEmail":"google-a@example.test","subscriptionUsage":{"fiveHour":null,
                             "weekly":{"usedPercent":100,"remainingPercent":0,"resetAt":"$resetA","windowSeconds":604800}}},
                            {"id":"google-b","type":"antigravity","framework":"codex","isActive":false,
                             "createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","needsReconnect":false,"lastRefreshErrorCode":null,
                             "accountEmail":"google-b@example.test","subscriptionUsage":{"fiveHour":null,
                             "weekly":{"usedPercent":100,"remainingPercent":0,"resetAt":"$resetB","windowSeconds":604800}}}
                        ]}
                        """
                            .trimIndent()
                },
            ) { f ->
                assertEquals(
                    "google-a@example.test",
                    f.recovery.uiState.value.data?.account?.accountEmail,
                )
                assertEquals(listOf(resetA), f.recovery.uiState.value.data?.resetTimes)

                val observed = mutableListOf<FailureRecoveryState>()
                val collector = backgroundScope.launch {
                    f.recovery.uiState.collect { observed += it }
                }
                runCurrent()
                f.recovery.showConversation(false)
                runCurrent()

                f.remote.subscriptions =
                    """
                    {"subscriptions":[
                        {"id":"google-a","type":"antigravity","framework":"codex","isActive":false,
                         "createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","needsReconnect":false,"lastRefreshErrorCode":null,
                         "accountEmail":"google-a@example.test","subscriptionUsage":{"fiveHour":null,
                         "weekly":{"usedPercent":100,"remainingPercent":0,"resetAt":"$resetA","windowSeconds":604800}}},
                        {"id":"google-b","type":"antigravity","framework":"codex","isActive":true,
                         "createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","needsReconnect":false,"lastRefreshErrorCode":null,
                         "accountEmail":"google-b@example.test","subscriptionUsage":{"fiveHour":null,
                         "weekly":{"usedPercent":100,"remainingPercent":0,"resetAt":"$resetB","windowSeconds":604800}}}
                    ]}
                    """
                        .trimIndent()
                f.recovery.showConversation(true)
                val updated =
                    f.recovery.uiState.first {
                        it.data?.account?.accountEmail == "google-b@example.test"
                    }
                collector.cancel()

                assertEquals(ChatReadPhase.Ready, updated.phase)
                assertEquals(listOf(resetB), updated.data?.resetTimes)
                assertTrue(observed.all { it.phase == ChatReadPhase.Ready && it.data != null })
            }
        }

    @Test
    fun foregroundReturnRefreshesAfterExternalReconnectAndTransientFailureRetainsDisplayedData() =
        runTest {
            val foreground = MutableStateFlow(true)
            val resetAt = "2026-11-20T06:00:00.000Z"
            withRecovery(
                retryWhenActive = foreground,
                before = { _, remote ->
                    remote.provider = "antigravity"
                    remote.subscriptions =
                        """
                        {"subscriptions":[
                            {"id":"google-a","type":"antigravity","framework":"codex","isActive":true,
                             "createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","needsReconnect":true,"lastRefreshErrorCode":"TOKEN_REFRESH_FAILED",
                             "accountEmail":"google-reconnected@example.test","subscriptionUsage":{"fiveHour":null,
                             "weekly":{"usedPercent":100,"remainingPercent":0,"resetAt":"$resetAt","windowSeconds":604800}}}
                        ]}
                        """
                            .trimIndent()
                },
            ) { f ->
                assertNull(f.recovery.uiState.value.data?.account)

                foreground.value = false
                runCurrent()
                f.remote.subscriptions =
                    """
                    {"subscriptions":[
                        {"id":"google-a","type":"antigravity","framework":"codex","isActive":true,
                         "createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","needsReconnect":false,"lastRefreshErrorCode":null,
                         "accountEmail":"google-reconnected@example.test","subscriptionUsage":{"fiveHour":null,
                         "weekly":{"usedPercent":100,"remainingPercent":0,"resetAt":"$resetAt","windowSeconds":604800}}}
                    ]}
                    """
                        .trimIndent()
                foreground.value = true
                val reconnected =
                    f.recovery.uiState.first {
                        it.data?.account?.accountEmail == "google-reconnected@example.test"
                    }
                assertEquals(listOf(resetAt), reconnected.data?.resetTimes)

                // A transient 503 during in-place refresh preserves the previously displayed data.
                f.remote.readStatus = 503
                foreground.value = false
                runCurrent()
                foreground.value = true
                advanceUntilIdle()
                assertEquals(ChatReadPhase.Ready, f.recovery.uiState.value.phase)
                assertEquals(
                    "google-reconnected@example.test",
                    f.recovery.uiState.value.data?.account?.accountEmail,
                )

                // A 401 during in-place refresh still retires the workspace session.
                f.remote.readStatus = 401
                foreground.value = false
                runCurrent()
                foreground.value = true
                f.retired.await()
                assertFalse(f.auth.get())
            }
        }

    @Test
    fun returningToConversationRechecksReplacementModelEligibilityInPlace() = runTest {
        withRecovery(
            before = { _, remote ->
                remote.set(
                    RecoveryApiFixture.input(selectedModel = "previous-model"),
                    RecoveryApiFixture.failure("provider_model_restricted"),
                )
            },
        ) { f ->
            val displayed = f.recovery.uiState.value
            assertTrue(checkNotNull(displayed.data).canSend)
            f.recovery.showConversation(false)
            runCurrent()

            val catalogRequested = CountDownLatch(1)
            val releaseCatalog = CountDownLatch(1)
            val previous = f.api.commandResponse
            f.api.commandResponse = { request ->
                if (request.requestUrl?.encodedPath == "/api/v2/models") {
                    catalogRequested.countDown()
                    check(releaseCatalog.await(10, TimeUnit.SECONDS))
                    jsonResponse(
                        """{"preference":{"selectedModel":null,"serviceTier":null,"modelSettings":{}},"models":[{"id":"gpt-recovery","name":"Recovery model","shortName":"Recovery model","provider":"codex","availability":"reconnect_required"}]}""",
                    )
                } else previous(request)
            }
            try {
                f.recovery.showConversation(true)
                runCurrent()
                assertTrue(
                    "Returning to the card refreshes its catalog",
                    catalogRequested.await(5, TimeUnit.SECONDS),
                )
                assertEquals(displayed, f.recovery.uiState.value)

                releaseCatalog.countDown()
                val refreshed = f.recovery.uiState.first { it.data?.canSend == false }
                assertEquals(ChatReadPhase.Ready, refreshed.phase)
                assertEquals(displayed.selection, refreshed.selection)
                assertTrue(checkNotNull(refreshed.data).classification.canChangeModel)
            } finally {
                releaseCatalog.countDown()
            }
        }
    }

    @Test
    fun continueClearsHistoryOnlyWhenTheChatReadIsDenied() = runTest {
        for (denyChat in listOf(false, true)) withRecovery { f ->
            val rejected = AtomicBoolean()
            fun deny() =
                jsonResponse("""{"error":{"code":"FORBIDDEN","message":"Access denied"}}""")
                    .setResponseCode(403)
                    .also { rejected.set(true) }
            if (denyChat) f.api.historyRows = { deny() }
            else {
                val original = f.api.commandResponse
                f.api.commandResponse = { request ->
                    if (request.requestUrl?.encodedPath == "/api/me/3rd-party-subscriptions") deny()
                    else original(request)
                }
            }
            f.composer.recover(target, RecoveryApiFixture.FAILURE)
            f.composer.uiState.first {
                target.key !in it.busy && it.persistence != ComposerPersistence.Pending
            }
            assertTrue(rejected.get())
            assertTrue(f.remote.inputs.isEmpty())
            assertTrue(f.remote.resets.isEmpty())
            assertTrue(f.auth.get())
            val expected = if (denyChat) HistoryPhase.Missing else HistoryPhase.Ready
            assertEquals(expected, f.history.uiState.value.phase)
            assertEquals(denyChat, f.history.uiState.value.transcript == null)
        }
    }

    @Test
    fun inPlaceRefreshDoesNotAbortInFlightRecoverOperation() = runTest {
        withRecovery { f ->
            val entered = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val originalCommand = f.api.commandResponse
            f.api.commandResponse = { request ->
                if (
                    request.method == "POST" &&
                        request.requestUrl?.encodedPath == "/api/chat/events" &&
                        entered.complete(Unit)
                )
                    release.await()
                originalCommand(request)
            }
            try {
                assertEquals(2L, f.recovery.uiState.value.data?.account?.subscriptionResetCredits)
                val initialGeneration = f.recovery.generation
                f.composer.recover(target, RecoveryApiFixture.FAILURE)
                entered.await()

                f.remote.credits = 1
                f.recovery.showConversation(false)
                runCurrent()
                f.recovery.showConversation(true)
                val refreshedMidRecover =
                    f.recovery.uiState.first {
                        it.data?.account?.subscriptionResetCredits == 1L
                    }
                assertEquals(ChatReadPhase.Ready, refreshedMidRecover.phase)
                assertEquals(initialGeneration, f.recovery.generation)

                release.countDown()
                f.composer.uiState.first {
                    target.key !in it.busy && it.persistence != ComposerPersistence.Pending
                }
                assertEquals(1, f.remote.inputs.size)
                assertEquals(1L, f.recovery.uiState.value.data?.account?.subscriptionResetCredits)
            } finally {
                release.countDown()
            }
        }
    }

    @Test
    fun staticFailureCardsSkipNetworkReadsWhenConversationBecomesActiveAgain() = runTest {
        val foreground = MutableStateFlow(true)
        val recoveryReads = AtomicInteger()
        withRecovery(
            retryWhenActive = foreground,
            before = { api, remote ->
                remote.set(
                    RecoveryApiFixture.input(),
                    RecoveryApiFixture.failure("reconnect_required"),
                )
                val previous = api.commandResponse
                api.commandResponse = { request ->
                    val path = request.requestUrl?.encodedPath.orEmpty()
                    if (path == "/api/v2/models" || path == "/api/me/3rd-party-subscriptions") {
                        recoveryReads.incrementAndGet()
                    }
                    previous(request)
                }
            },
        ) { f ->
            assertEquals(FailureKind.Settings, f.recovery.uiState.value.data?.classification?.kind)
            assertEquals(0, recoveryReads.get())

            f.recovery.showConversation(false)
            runCurrent()
            f.recovery.showConversation(true)
            advanceUntilIdle()
            foreground.value = false
            runCurrent()
            foreground.value = true
            advanceUntilIdle()
            assertEquals(0, recoveryReads.get())

            // Static Retryable failure cards also avoid redundant reads on revisit.
            val retryableRun = "dddddddd-dddd-4ddd-8ddd-dddddddddddd"
            f.remote.set(
                RecoveryApiFixture.input(1),
                RecoveryApiFixture.failure("reconnect_required", seq = 2),
                RecoveryApiFixture.input(3, run = retryableRun),
                RecoveryApiFixture.failure(
                    "provider_server_error",
                    seq = 4,
                    id = "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee",
                    run = retryableRun,
                ),
            )
            val revision = f.history.uiState.value.confirmation!!.revision
            f.history.invalidate(CHAT_PERSONAL)
            f.history.uiState.first {
                it.phase == HistoryPhase.Ready && (it.confirmation?.revision ?: 0) > revision
            }
            f.recovery.uiState.first {
                it.phase == ChatReadPhase.Ready &&
                    it.data?.classification?.kind == FailureKind.Retryable
            }
            val readsAfterInitial = recoveryReads.get()
            assertTrue(readsAfterInitial > 0)

            f.recovery.showConversation(false)
            runCurrent()
            f.recovery.showConversation(true)
            advanceUntilIdle()
            assertEquals(readsAfterInitial, recoveryReads.get())
        }
    }

    @Test
    fun hidingOrBackgroundingCancelsInFlightReadAndSkipsReadsUntilActiveAgain() = runTest {
        val foreground = MutableStateFlow(true)
        val recoveryReads = AtomicInteger()
        withRecovery(
            retryWhenActive = foreground,
            before = { api, remote ->
                remote.provider = "antigravity"
                remote.subscriptions =
                    """
                    {"subscriptions":[
                        {"id":"google-a","type":"antigravity","framework":"codex","isActive":true,
                         "createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","needsReconnect":false,"lastRefreshErrorCode":null,
                         "accountEmail":"google-a@example.test","subscriptionUsage":{"fiveHour":null,
                         "weekly":{"usedPercent":100,"remainingPercent":0,"resetAt":"2026-11-18T00:00:00.000Z","windowSeconds":604800}}}
                    ]}
                    """
                        .trimIndent()
                val previous = api.commandResponse
                api.commandResponse = { request ->
                    val path = request.requestUrl?.encodedPath.orEmpty()
                    if (path == "/api/v2/models" || path == "/api/me/3rd-party-subscriptions") {
                        recoveryReads.incrementAndGet()
                    }
                    previous(request)
                }
            },
        ) { f ->
            assertEquals(
                "google-a@example.test",
                f.recovery.uiState.value.data?.account?.accountEmail,
            )
            val initialReads = recoveryReads.get()

            // Hide conversation, then swap the failure while hidden: zero recovery reads while
            // hidden.
            f.recovery.showConversation(false)
            runCurrent()
            val secondRun = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
            f.remote.set(
                RecoveryApiFixture.input(1),
                RecoveryApiFixture.failure("usage_limit", seq = 2),
                RecoveryApiFixture.input(3, run = secondRun),
                RecoveryApiFixture.failure(
                    "usage_limit",
                    seq = 4,
                    id = "cccccccc-cccc-4ccc-8ccc-cccccccccccc",
                    run = secondRun,
                ),
            )
            val revision = f.history.uiState.value.confirmation!!.revision
            f.history.invalidate(CHAT_PERSONAL)
            f.history.uiState.first {
                it.phase == HistoryPhase.Ready && (it.confirmation?.revision ?: 0) > revision
            }
            advanceUntilIdle()
            assertEquals(initialReads, recoveryReads.get())
            assertEquals(ChatReadPhase.Loading, f.recovery.uiState.value.phase)
            assertNull(f.recovery.uiState.value.data)

            // Showing the conversation again resumes loading the deferred selection.
            f.recovery.showConversation(true)
            f.recovery.uiState.first {
                it.phase == ChatReadPhase.Ready &&
                    it.selection?.failureId == "cccccccc-cccc-4ccc-8ccc-cccccccccccc"
            }
            assertTrue(recoveryReads.get() > initialReads)

            // Backgrounding cancels an in-flight refresh read and skips updates until foreground.
            val refreshEntered = CompletableDeferred<Unit>()
            val releaseRefresh = CountDownLatch(1)
            val previous = f.api.commandResponse
            f.api.commandResponse = { request ->
                if (request.requestUrl?.encodedPath == "/api/me/3rd-party-subscriptions") {
                    refreshEntered.complete(Unit)
                    releaseRefresh.await(5, TimeUnit.SECONDS)
                }
                previous(request)
            }
            try {
                f.remote.subscriptions =
                    """
                    {"subscriptions":[
                        {"id":"google-b","type":"antigravity","framework":"codex","isActive":true,
                         "createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","needsReconnect":false,"lastRefreshErrorCode":null,
                         "accountEmail":"google-b@example.test","subscriptionUsage":{"fiveHour":null,
                         "weekly":{"usedPercent":100,"remainingPercent":0,"resetAt":"2026-11-19T00:00:00.000Z","windowSeconds":604800}}}
                    ]}
                    """
                        .trimIndent()
                f.recovery.showConversation(false)
                runCurrent()
                f.recovery.showConversation(true)
                refreshEntered.await()

                foreground.value = false
                runCurrent()
                releaseRefresh.countDown()
                advanceUntilIdle()
                // Cancelled refresh must not publish google-b while backgrounded.
                assertEquals(
                    "google-a@example.test",
                    f.recovery.uiState.value.data?.account?.accountEmail,
                )

                // Returning to foreground refreshes cleanly.
                f.api.commandResponse = previous
                foreground.value = true
                val updated =
                    f.recovery.uiState.first {
                        it.data?.account?.accountEmail == "google-b@example.test"
                    }
                assertEquals(ChatReadPhase.Ready, updated.phase)
            } finally {
                releaseRefresh.countDown()
            }
        }
    }

    @Test
    fun startingBackgroundedDefersRecoveryReadsUntilForegroundAndAllowsValidation() = runTest {
        val foreground = MutableStateFlow(false)
        val recoveryReads = AtomicInteger()
        withRecovery(
            retryWhenActive = foreground,
            waitForRecovery = false,
            before = { api, _ ->
                val previous = api.commandResponse
                api.commandResponse = { request ->
                    val path = request.requestUrl?.encodedPath.orEmpty()
                    if (path == "/api/v2/models" || path == "/api/me/3rd-party-subscriptions") {
                        recoveryReads.incrementAndGet()
                    }
                    previous(request)
                }
            },
        ) { f ->
            advanceUntilIdle()
            assertEquals(0, recoveryReads.get())
            assertEquals(ChatReadPhase.Loading, f.recovery.uiState.value.phase)
            assertNull(f.recovery.uiState.value.data)

            // Write-time validation remains unaffected by background gating.
            val validated = f.recovery.validate(checkNotNull(f.recovery.selection()))
            assertEquals(RecoveryApiFixture.FAILURE, validated.failure.id)
            assertTrue(recoveryReads.get() > 0)

            // Foregrounding completes the deferred read cleanly.
            foreground.value = true
            val ready = f.recovery.uiState.first { it.phase == ChatReadPhase.Ready }
            assertEquals(RecoveryApiFixture.FAILURE, ready.selection?.failureId)
        }
    }

    private suspend fun Fixture.idle() {
        composer.uiState.first {
            target.key !in it.busy && it.persistence != ComposerPersistence.Pending
        }
    }

    @Test
    fun confirmedResetSkipsContinuationWhenAQueuedAutomationExists() = runTest {
        withRecovery(
            before = { _, remote ->
                remote.set(
                    RecoveryApiFixture.input(),
                    RecoveryApiFixture.failure(),
                    historyEventWire(
                        "33333333-3333-4333-8333-333333333333",
                        3,
                        type = "input.automation",
                        payload =
                            """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Queued work"}]}}""",
                        run = null,
                    ),
                )
            },
        ) { f ->
            val selection = checkNotNull(f.recovery.selection())
            assertTrue(checkNotNull(f.recovery.uiState.value.data).hasQueuedMessage)
            f.composer.recover(target, RecoveryApiFixture.FAILURE, true)
            f.idle()
            assertEquals(1, f.remote.resets.size)
            assertTrue(f.remote.inputs.isEmpty())
            assertEquals(
                ResetSubscriptionResultOutcome.RESET,
                f.composer.uiState.value.entry(target).recovery!!.outcome,
            )
            assertEquals(selection, f.composer.uiState.value.recoveryResetNewerMessage[target.key])
            assertFalse(target.key in f.composer.uiState.value.recoveryFailures)
        }
    }

    @Test
    fun confirmedResetDetectsNewerServerPromptBeforeForegroundHistoryRefresh() = runTest {
        withRecovery { f ->
            val selection = checkNotNull(f.recovery.selection())
            val entered = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            f.remote.reset = {
                entered.complete(Unit)
                release.await()
                jsonResponse("""{"outcome":"reset"}""")
            }
            try {
                f.composer.recover(target, RecoveryApiFixture.FAILURE, true)
                entered.await()
                f.remote.set(
                    RecoveryApiFixture.input(),
                    RecoveryApiFixture.failure(),
                    RecoveryApiFixture.input(3),
                )
                release.countDown()
                f.idle()
                assertEquals(1, f.remote.resets.size)
                assertTrue(f.remote.inputs.isEmpty())
                assertEquals(
                    selection,
                    f.composer.uiState.value.recoveryResetNewerMessage[target.key],
                )
                assertFalse(target.key in f.composer.uiState.value.recoveryFailures)
            } finally {
                release.countDown()
            }
        }
    }
}
