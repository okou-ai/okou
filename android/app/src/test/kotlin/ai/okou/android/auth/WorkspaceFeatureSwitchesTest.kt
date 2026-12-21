package ai.okou.android.auth

import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.chat.ConversationActionCardStores
import ai.okou.android.chat.ConversationActionCards
import ai.okou.android.chat.GmailAnswer
import ai.okou.android.chat.MailDraftModel
import ai.okou.android.chat.MailDraftService
import ai.okou.android.settings.ConversationSwitches
import ai.okou.android.settings.DefaultModelStore
import ai.okou.android.settings.EffectiveFeatureSwitches
import ai.okou.android.settings.EnabledFeatureSwitches
import ai.okou.android.settings.FeatureSwitchRolloutStage
import ai.okou.android.settings.LabFeatureSwitch
import ai.okou.android.settings.LabFeatureSwitchCatalog
import ai.okou.android.settings.WorkspaceSettingsModel
import ai.okou.android.state.SettingsDestination
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.ViewModelStore
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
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
    private fun unusedMailDraftService(): MailDraftService =
        object : MailDraftService {
            override suspend fun get(id: String) = error("unused")

            override suspend fun getBatch(id: String) = error("unused")

            override fun reviewBatch(id: String) = error("unused")

            override suspend fun part(id: String, partId: String, maxBytes: Long) = error("unused")

            override suspend fun downloadPart(
                id: String,
                partId: String,
                file: File,
                maxBytes: Long,
            ) = error("unused")

            override suspend fun sendReviewed(
                id: String,
                messageId: String,
                answer: GmailAnswer?,
            ): Nothing = error("Unexpected Gmail review")

            override suspend fun send(id: String) = error("unused")

            override suspend fun sendBatch(ids: List<String>) = error("unused")

            override suspend fun delete(id: String) = error("unused")
        }

    private fun ViewModelStore.createMailDrafts(
        switches: WorkspaceFeatureSwitches,
    ): MailDraftModel {
        val mailService = unusedMailDraftService()
        val cards = ConversationActionCards.forTesting { scope ->
            ConversationActionCardStores(
                mailDrafts = MailDraftModel(mailService, switches, { throw it }, scope),
            )
        }
        put("cards", cards)
        return checkNotNull(cards.mailDrafts)
    }

    private fun withSettingsSwitchTest(
        tempPrefix: String,
        configure: (Resource) -> Unit = {},
        readEnabled: suspend () -> Set<String>,
        block:
            suspend TestScope.(
                ViewModelStore,
                WorkspaceFeatureSwitches,
                WorkspaceSettingsModel,
            ) -> Unit,
    ) {
        check(configure = configure) { model, resources ->
            runCurrent()
            val store = ViewModelStore()
            val dir = createTempDirectory(tempPrefix).toFile()
            try {
                val switches = WorkspaceFeatureSwitches(readEnabled = readEnabled)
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
                block(store, switches, settings)
            } finally {
                try {
                    withContext(NonCancellable) { store.clearAndJoin() }
                } finally {
                    dir.deleteRecursively()
                }
            }
        }
    }

    @Test
    fun sessionModelSharesFeatureSwitchesAcrossSettingsAndMail() {
        val reads = AtomicInteger()
        val firstReadEntered = CompletableDeferred<Unit>()
        val releaseFirstRead = CompletableDeferred<Unit>()
        var serverEnabled = setOf("_debug", "mailBatchSend", "mailBounceStatus")
        check(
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
                    LabFeatureSwitchCatalog(
                        items =
                            listOf(
                                LabFeatureSwitch(
                                    key = "_debug",
                                    enabled = "_debug" in serverEnabled,
                                    maintainer = "okou",
                                    description = "Debug",
                                    rolloutStage = FeatureSwitchRolloutStage.INTERNAL,
                                ),
                                LabFeatureSwitch(
                                    key = "mailBatchSend",
                                    enabled = "mailBatchSend" in serverEnabled,
                                    maintainer = "okou",
                                    description = "Mail batch",
                                    rolloutStage = FeatureSwitchRolloutStage.BETA,
                                ),
                            ),
                    )
                }
                resource.writeFeatureSwitches = { patch ->
                    serverEnabled =
                        serverEnabled + patch.filterValues { it }.keys -
                            patch.filterValues { !it }.keys
                    EffectiveFeatureSwitches(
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
            assertEquals(0, reads.get())

            settings.showConversation(true)
            mail.mountSwitches()
            mail.observeSwitches()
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
    fun partialSwitchUpdatesKeepFailedStateAndDisableBounceWhilePaused() {
        var failRead = true
        withSwitchStore(
            readEnabled = {
                if (failRead) throw ApiFailure.Network(IOException("offline"))
                setOf("mailBatchSend", "mailBounceStatus")
            },
        ) { store, switches ->
            val mail = store.createMailDrafts(switches)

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
        }
    }

    @Test
    fun unrelatedSwitchChangeDoesNotClearMailFailureOrSettingsUnavailable() {
        var failRead = false
        withSettingsSwitchTest(
            tempPrefix = "switches-unrelated",
            readEnabled = {
                if (failRead) throw ApiFailure.Network(IOException("offline"))
                setOf(
                    "mailBatchSend",
                    "mailBounceStatus",
                    "usageSubscriptionTokens",
                    "futureFeature",
                )
            },
        ) { store, switches, settings ->
            val mail = store.createMailDrafts(switches)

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
            switches.markDisabled("futureFeature")
            runCurrent()
            assertTrue(mail.switches.value.failed)
            assertFalse(mail.switches.value.bounceEnabled)
            assertTrue(settings.uiState.value.conversationOptions.unavailable)
            assertNull(settings.uiState.value.conversationOptions.value)

            switches.markDisabled("usageSubscriptionTokens")
            runCurrent()
            assertTrue(mail.switches.value.failed)
            assertFalse(mail.switches.value.bounceEnabled)
        }
    }

    @Test
    fun partialSwitchUpdateDoesNotFabricateUnconfirmedSettingsSwitches() {
        var failRead = true
        withSettingsSwitchTest(
            tempPrefix = "switches-settings",
            configure = { resource ->
                resource.readFeatureSwitches = { throw ApiFailure.Network(IOException("offline")) }
            },
            readEnabled = {
                if (failRead) throw ApiFailure.Network(IOException("offline"))
                setOf("_debug", "markdownHtmlPreview")
            },
        ) { _, switches, settings ->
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
            switches.applyEffective(mapOf("_geminiAntigravity" to true))
            runCurrent()
            assertEquals(
                checkNotNull(populated.conversationOptions.value).copy(googleAi = true),
                settings.uiState.value.conversationOptions.value,
            )
        }
    }
}
