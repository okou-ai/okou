package ai.okou.android.auth

import ai.okou.android.TestChatComposerService
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.EnabledFeatureSwitches
import ai.okou.android.api.generated.FeatureSwitches
import ai.okou.android.api.generated.LabFeatureSwitches
import ai.okou.android.api.generated.LabFeatureSwitchesItemsItem
import ai.okou.android.api.generated.LabFeatureSwitchesItemsItemRolloutStage
import ai.okou.android.chat.ChatComposerService
import ai.okou.android.chat.InputObservation
import ai.okou.android.chat.elicitationFixtureRequest
import ai.okou.android.state.SettingsDestination
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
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
            val owner = store.viewModelJob()
            store.clear()
            runCurrent()
            owner?.join()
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
            val owner = store.viewModelJob()
            store.clear()
            runCurrent()
            owner?.join()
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
            val owner = store.viewModelJob()
            store.clear()
            runCurrent()
            owner?.join()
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
            val mail = checkNotNull(ready.mailDrafts)
            val elicitation = checkNotNull(ready.elicitationActions)
            assertEquals(0, reads.get())

            val request = elicitationFixtureRequest()
            settings.showConversation(true)
            mail.mountSwitches()
            mail.observeSwitches()
            elicitation.mount(request)
            elicitation.resume(request)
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

    private fun ViewModelStore.viewModelJob(): Job? =
        keys().firstOrNull()?.let { key ->
            get(key)?.viewModelScope?.coroutineContext?.get(Job)
        }
}
