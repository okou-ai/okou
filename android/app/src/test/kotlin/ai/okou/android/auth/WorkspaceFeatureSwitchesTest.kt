package ai.okou.android.auth

import ai.okou.android.TestChatComposerService
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.EnabledFeatureSwitches
import ai.okou.android.api.generated.FeatureSwitches
import ai.okou.android.api.generated.LabFeatureSwitches
import ai.okou.android.api.generated.LabFeatureSwitchesItemsItem
import ai.okou.android.api.generated.LabFeatureSwitchesItemsItemRolloutStage
import ai.okou.android.chat.ChatComposerService
import ai.okou.android.chat.ConversationActionCardStores
import ai.okou.android.chat.ConversationActionCards
import ai.okou.android.chat.InputObservation
import ai.okou.android.chat.MailDraftModel
import ai.okou.android.chat.MailDraftService
import ai.okou.android.chat.elicitationFixtureRequest
import ai.okou.android.settings.ConversationSwitches
import ai.okou.android.settings.DefaultModelStore
import ai.okou.android.settings.WorkspaceSettingsModel
import ai.okou.android.state.SettingsDestination
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class WorkspaceFeatureSwitchesTest : SessionModelTestFixture() {
    @Test
    fun concurrentReadsCoalesceIntoOneRequestAndNextReadRefreshesLive() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val reads = AtomicInteger()
            val gate = CompletableDeferred<Unit>()
            val switches =
                WorkspaceFeatureSwitches(
                    readEnabled = {
                        when (reads.incrementAndGet()) {
                            1 -> {
                                gate.await()
                                setOf("_debug", "mailBatchSend")
                            }
                            else -> setOf("mcpFormElicitation")
                        }
                    },
                )
            store.put("switches", switches)

            val first = async { switches.read() }
            val second = async { switches.read() }
            runCurrent()
            assertEquals(1, reads.get())
            gate.complete(Unit)

            assertEquals(setOf("_debug", "mailBatchSend"), first.await())
            assertEquals(setOf("_debug", "mailBatchSend"), second.await())
            assertEquals(setOf("_debug", "mailBatchSend"), switches.snapshot.value.full)

            assertEquals(setOf("mcpFormElicitation"), switches.read())
            assertEquals(2, reads.get())
            assertEquals(setOf("mcpFormElicitation"), switches.snapshot.value.full)
        } finally {
            store.clearAndJoin()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun cancellingOneWaiterKeepsReadAliveAndCancellingLastWaiterCancelsRead() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val firstStarted = CompletableDeferred<Unit>()
            val firstGate = CompletableDeferred<Unit>()
            val secondStarted = CompletableDeferred<Unit>()
            val secondCancelled = CompletableDeferred<Unit>()
            val calls = AtomicInteger()
            val switches =
                WorkspaceFeatureSwitches(
                    readEnabled = {
                        when (calls.incrementAndGet()) {
                            1 -> {
                                firstStarted.complete(Unit)
                                firstGate.await()
                                setOf("_debug")
                            }
                            else -> {
                                secondStarted.complete(Unit)
                                try {
                                    CompletableDeferred<Unit>().await()
                                } catch (cancelled: CancellationException) {
                                    secondCancelled.complete(Unit)
                                    throw cancelled
                                }
                                emptySet()
                            }
                        }
                    },
                )
            store.put("switches", switches)

            val first = async { switches.read() }
            val second = async { switches.read() }
            firstStarted.await()
            first.cancel()
            runCurrent()
            assertFalse(firstGate.isCompleted)
            firstGate.complete(Unit)
            assertEquals(setOf("_debug"), second.await())

            val sole = launch { switches.read() }
            secondStarted.await()
            sole.cancel()
            secondCancelled.await()
        } finally {
            store.clearAndJoin()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun applyEffectiveAndMarkDisabledBeatOlderInFlightReadAndPreserveUnmentionedKeys() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val thirdEntered = CompletableDeferred<Unit>()
            val thirdRelease = CompletableDeferred<Unit>()
            val calls = AtomicInteger()
            val switches =
                WorkspaceFeatureSwitches(
                    readEnabled = {
                        when (calls.incrementAndGet()) {
                            1 -> {
                                entered.complete(Unit)
                                release.await()
                                setOf(
                                    "mailBatchSend",
                                    "usageSubscriptionTokens",
                                    "mcpFormElicitation",
                                )
                            }
                            2 -> setOf("mailBatchSend")
                            else -> {
                                thirdEntered.complete(Unit)
                                thirdRelease.await()
                                setOf("mailBatchSend")
                            }
                        }
                    },
                )
            store.put("switches", switches)

            switches.applyEffective(mapOf("_debug" to true))
            assertEquals(true, switches.snapshot.value["_debug"])
            assertNull(switches.snapshot.value["mailBatchSend"])

            val stale = async { switches.read() }
            entered.await()
            switches.applyEffective(mapOf("mailBatchSend" to false))
            switches.markDisabled("usageSubscriptionTokens")
            release.complete(Unit)

            val resolved = stale.await()
            assertFalse("mailBatchSend" in resolved)
            assertFalse("usageSubscriptionTokens" in resolved)
            assertTrue("mcpFormElicitation" in resolved)
            assertEquals(false, switches.snapshot.value["mailBatchSend"])
            assertEquals(false, switches.snapshot.value["usageSubscriptionTokens"])
            assertEquals(true, switches.snapshot.value["mcpFormElicitation"])

            assertEquals(setOf("mailBatchSend"), switches.read())
            assertEquals(true, switches.snapshot.value["mailBatchSend"])
            assertEquals(false, switches.snapshot.value["mcpFormElicitation"])
            assertEquals(false, switches.snapshot.value["_debug"])

            // Prior local mutations before a later read must not resurrect stale values when
            // another
            // switch changes while that later read is in flight.
            switches.applyEffective(mapOf("_debug" to true))
            assertEquals(true, switches.snapshot.value["_debug"])
            val later = async { switches.read() }
            thirdEntered.await()
            switches.markDisabled("mailBatchSend")
            thirdRelease.complete(Unit)
            assertEquals(emptySet<String>(), later.await())
            assertEquals(false, switches.snapshot.value["_debug"])
            assertEquals(false, switches.snapshot.value["mailBatchSend"])
        } finally {
            store.clearAndJoin()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun supersededCancelledReadCannotOverwriteSnapshotOrStealNewerPendingMutations() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val firstEntered = CompletableDeferred<Unit>()
            val firstRelease = CompletableDeferred<Unit>()
            val secondEntered = CompletableDeferred<Unit>()
            val secondRelease = CompletableDeferred<Unit>()
            val calls = AtomicInteger()
            val switches =
                WorkspaceFeatureSwitches(
                    readEnabled = {
                        when (calls.incrementAndGet()) {
                            1 ->
                                withContext(NonCancellable) {
                                    firstEntered.complete(Unit)
                                    firstRelease.await()
                                    setOf("_debug", "mailBatchSend")
                                }
                            else -> {
                                secondEntered.complete(Unit)
                                secondRelease.await()
                                setOf("mailBatchSend", "mcpFormElicitation")
                            }
                        }
                    },
                )
            store.put("switches", switches)

            val cancelledCaller = launch { switches.read() }
            firstEntered.await()
            cancelledCaller.cancel()
            runCurrent()

            val replacement = async { switches.read() }
            secondEntered.await()
            switches.markDisabled("mailBatchSend")
            firstRelease.complete(Unit)
            runCurrent()

            assertNull(switches.snapshot.value.full)
            assertEquals(false, switches.snapshot.value["mailBatchSend"])

            secondRelease.complete(Unit)
            assertEquals(setOf("mcpFormElicitation"), replacement.await())
            assertEquals(setOf("mcpFormElicitation"), switches.snapshot.value.full)
        } finally {
            store.clearAndJoin()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun sessionModelSharesFeatureSwitchesAcrossSettingsMailAndElicitation() {
        val reads = AtomicInteger()
        val firstReadEntered = CompletableDeferred<Unit>()
        val releaseFirstRead = CompletableDeferred<Unit>()
        var serverEnabled =
            setOf("_debug", "mailBatchSend", "mailBounceStatus", "mcpFormElicitation")
        check(
            composerService =
                object : ChatComposerService by TestChatComposerService() {
                    override suspend fun observeInput(threadId: String, eventId: String) =
                        InputObservation(threadId, eventId, null)
                },
            configure = { resource ->
                resource.enableMailDrafts()
                resource.readFeatureSwitches = {
                    if (reads.incrementAndGet() == 1) {
                        firstReadEntered.complete(Unit)
                        releaseFirstRead.await()
                    }
                    EnabledFeatureSwitches(serverEnabled.toList())
                }
                resource.readLabFeatureSwitches = {
                    LabFeatureSwitches(
                        items =
                            listOf(
                                LabFeatureSwitchesItemsItem(
                                    key = "_debug",
                                    enabled = "_debug" in serverEnabled,
                                    maintainer = "okou",
                                    description = "Debug",
                                    rolloutStage = LabFeatureSwitchesItemsItemRolloutStage.INTERNAL,
                                ),
                                LabFeatureSwitchesItemsItem(
                                    key = "mailBatchSend",
                                    enabled = "mailBatchSend" in serverEnabled,
                                    maintainer = "okou",
                                    description = "Mail batch",
                                    rolloutStage = LabFeatureSwitchesItemsItemRolloutStage.BETA,
                                ),
                            ),
                    )
                }
                resource.writeFeatureSwitches = { patch ->
                    serverEnabled =
                        serverEnabled + patch.filterValues { it }.keys -
                            patch.filterValues { !it }.keys
                    FeatureSwitches(
                        effectiveSwitches =
                            mapOf(
                                "_debug" to ("_debug" in serverEnabled),
                                "mailBatchSend" to ("mailBatchSend" in serverEnabled),
                            ),
                    )
                }
            },
        ) { model, _ ->
            runCurrent()
            val ready = checkNotNull(model.uiState.value.ready)
            val settings = ready.settings
            val mail = checkNotNull(ready.actionCards?.mailDrafts)
            val elicitation = checkNotNull(ready.actionCards?.elicitationActions)
            assertEquals(0, reads.get())

            val request = elicitationFixtureRequest()
            settings.showConversation(true)
            mail.mountSwitches()
            mail.observeSwitches()
            elicitation.mount(request)
            elicitation.activate(request)
            firstReadEntered.await()
            runCurrent()
            assertEquals(1, reads.get())

            releaseFirstRead.complete(Unit)
            assertEquals(true, settings.conversationSwitches.first { it.debug }.debug)
            assertEquals(true, mail.switches.first { it.batchEnabled == true }.batchEnabled)
            assertTrue(mail.switches.value.bounceEnabled)
            assertEquals(1, reads.get())

            settings.showConversation(false)
            settings.visible(SettingsDestination.FeatureSwitches)
            settings.featureSwitches.show()
            settings.featureSwitches.state.first { it.catalog.value != null }
            settings.featureSwitches.toggle("mailBatchSend", false)
            settings.featureSwitches.state.first {
                it.pending == null &&
                    it.catalog.value
                        ?.items
                        ?.firstOrNull { item -> item.key == "mailBatchSend" }
                        ?.enabled == false
            }
            runCurrent()
            assertEquals(false, mail.switches.value.batchEnabled)
            assertEquals(1, reads.get())
        }
    }

    @Test
    fun partialSwitchUpdatesKeepFailedStateAndDisableBounceWhilePaused() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            var failRead = true
            val switches =
                WorkspaceFeatureSwitches(
                    readEnabled = {
                        if (failRead) throw ApiFailure.Network(IOException("offline"))
                        setOf("mailBatchSend", "mailBounceStatus")
                    },
                )
            store.put("switches", switches)
            val mailService =
                object : MailDraftService {
                    override suspend fun get(id: String) = error("unused")

                    override suspend fun getBatch(id: String) = error("unused")

                    override suspend fun part(id: String, partId: String, maxBytes: Long) =
                        error("unused")

                    override suspend fun downloadPart(
                        id: String,
                        partId: String,
                        file: File,
                        maxBytes: Long,
                    ) = error("unused")

                    override suspend fun send(id: String) = error("unused")

                    override suspend fun sendBatch(ids: List<String>) = error("unused")

                    override suspend fun delete(id: String) = error("unused")
                }
            val cards = ConversationActionCards.forTesting { scope ->
                ConversationActionCardStores(
                    mailDrafts = MailDraftModel(mailService, switches, { throw it }, scope),
                )
            }
            store.put("cards", cards)
            val mail = checkNotNull(cards.mailDrafts)

            mail.mountSwitches()
            mail.observeSwitches()
            mail.switches.first { it.failed }

            // Updating only one switch must not clear failure while the other switch is
            // unconfirmed.
            switches.applyEffective(mapOf("mailBatchSend" to true))
            runCurrent()
            assertEquals(true, mail.switches.value.batchEnabled)
            assertTrue(mail.switches.value.failed)

            failRead = false
            mail.retrySwitches()
            mail.switches.first { !it.failed && it.bounceEnabled }

            // Disabling bounce while paused must take effect immediately without waiting for
            // resume.
            mail.stopObservingSwitches()
            switches.applyEffective(mapOf("mailBounceStatus" to false))
            runCurrent()
            assertFalse(mail.switches.value.bounceEnabled)
        } finally {
            store.clearAndJoin()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun unrelatedSwitchChangeDoesNotClearMailFailureOrSettingsUnavailable() {
        check { model, resources ->
            runCurrent()
            val store = ViewModelStore()
            val dir = createTempDirectory("switches-unrelated").toFile()
            try {
                var failRead = false
                val switches =
                    WorkspaceFeatureSwitches(
                        readEnabled = {
                            if (failRead) throw ApiFailure.Network(IOException("offline"))
                            setOf(
                                "mailBatchSend",
                                "mailBounceStatus",
                                "usageSubscriptionTokens",
                                "mcpFormElicitation",
                            )
                        },
                    )
                store.put("switches", switches)
                val mailService =
                    object : MailDraftService {
                        override suspend fun get(id: String) = error("unused")

                        override suspend fun getBatch(id: String) = error("unused")

                        override suspend fun part(id: String, partId: String, maxBytes: Long) =
                            error("unused")

                        override suspend fun downloadPart(
                            id: String,
                            partId: String,
                            file: File,
                            maxBytes: Long,
                        ) = error("unused")

                        override suspend fun send(id: String) = error("unused")

                        override suspend fun sendBatch(ids: List<String>) = error("unused")

                        override suspend fun delete(id: String) = error("unused")
                    }
                val cards = ConversationActionCards.forTesting { scope ->
                    ConversationActionCardStores(
                        mailDrafts = MailDraftModel(mailService, switches, { throw it }, scope),
                    )
                }
                store.put("cards", cards)
                val mail = checkNotNull(cards.mailDrafts)
                val defaultModelStore =
                    DefaultModelStore(
                        PreferenceDataStoreFactory.create(scope = backgroundScope) {
                            File(dir, "default-model.preferences_pb")
                        },
                        backgroundScope,
                    )
                val settings =
                    WorkspaceSettingsModel(
                        resources.last(),
                        checkNotNull(model.uiState.value.ready).identity,
                        defaultModelStore,
                        initialWorkspaceAdmin = false,
                        readWorkspaceAdmin = { false },
                        authorized = { true },
                        onSessionFailure = { throw it },
                        workspaceFeatureSwitches = switches,
                    )
                store.put("settings", settings)

                // Seed a confirmed full snapshot, then force subsequent visits to fail.
                switches.read()
                runCurrent()
                failRead = true

                mail.mountSwitches()
                mail.observeSwitches()
                mail.switches.first { it.failed }
                assertFalse(mail.switches.value.bounceEnabled)

                settings.showConversation(true)
                settings.uiState.first { it.conversationOptions.unavailable }

                // Changing unrelated switches must not clear mail failure, flip bounce on,
                // or clear settings unavailable from the earlier full snapshot.
                switches.markDisabled("mcpFormElicitation")
                runCurrent()
                assertTrue(mail.switches.value.failed)
                assertFalse(mail.switches.value.bounceEnabled)
                assertTrue(settings.uiState.value.conversationOptions.unavailable)
                assertNull(settings.uiState.value.conversationOptions.value)

                switches.markDisabled("usageSubscriptionTokens")
                runCurrent()
                assertTrue(mail.switches.value.failed)
                assertFalse(mail.switches.value.bounceEnabled)
            } finally {
                store.clearAndJoin()
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun partialSwitchUpdateDoesNotFabricateUnconfirmedSettingsSwitches() {
        check(
            configure = { resource ->
                resource.readFeatureSwitches = { throw ApiFailure.Network(IOException("offline")) }
            },
        ) { model, resources ->
            runCurrent()
            val store = ViewModelStore()
            val dir = createTempDirectory("switches-settings").toFile()
            try {
                var failRead = true
                val switches =
                    WorkspaceFeatureSwitches(
                        readEnabled = {
                            if (failRead) throw ApiFailure.Network(IOException("offline"))
                            setOf("_debug", "markdownHtmlPreview")
                        },
                    )
                store.put("switches", switches)
                val defaultModelStore =
                    DefaultModelStore(
                        PreferenceDataStoreFactory.create(scope = backgroundScope) {
                            File(dir, "default-model.preferences_pb")
                        },
                        backgroundScope,
                    )
                val settings =
                    WorkspaceSettingsModel(
                        resources.last(),
                        checkNotNull(model.uiState.value.ready).identity,
                        defaultModelStore,
                        initialWorkspaceAdmin = false,
                        readWorkspaceAdmin = { false },
                        authorized = { true },
                        onSessionFailure = { throw it },
                        workspaceFeatureSwitches = switches,
                    )
                store.put("settings", settings)

                settings.showConversation(true)
                settings.uiState.first { it.conversationOptions.unavailable }
                assertNull(settings.uiState.value.conversationOptions.value)

                switches.applyEffective(mapOf("_debug" to true))
                runCurrent()
                assertNull(settings.uiState.value.conversationOptions.value)

                failRead = false
                switches.read()
                val populated = settings.uiState.first { it.conversationOptions.value != null }
                assertEquals(
                    ConversationSwitches(
                        debug = true,
                        usageSubscriptionTokens = false,
                        markdownHtmlPreview = true,
                    ),
                    populated.conversationOptions.value,
                )
            } finally {
                store.clearAndJoin()
                dir.deleteRecursively()
            }
        }
    }

    private suspend fun ViewModelStore.clearAndJoin() {
        val jobs = keys().mapNotNull { key -> get(key)?.viewModelScope?.coroutineContext?.get(Job) }
        clear()
        jobs.forEach { it.join() }
    }
}
