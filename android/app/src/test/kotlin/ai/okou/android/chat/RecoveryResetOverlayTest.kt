package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.HISTORY_RUN
import ai.okou.android.OkouTheme
import ai.okou.android.RecoveryApiFixture
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.ChatArchive
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class, qualifiers = "en-rUS-w412dp-h892dp")
class RecoveryResetOverlayTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()

    private class Harness(
        val remote: RecoveryApiFixture,
        val recovery: AssistantRecoveryModel,
        val composer: ChatComposerModel,
        val cards: ConversationActionCards,
        val target: ComposerTarget,
        val failure: HistoryMessage,
    )

    private fun withHarness(block: (Harness) -> Unit) {
        val cacheStore = ChatCacheStore(compose.activity, temporary.newFolder())
        val journalStore = ComposerJournalStore(compose.activity, temporary.newFolder())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val owners = ViewModelStore()
        var lease: ChatCacheStore.Lease? = null
        var history: ConversationHistoryModel? = null
        try {
            ChatListApiFixture().use { api ->
                val remote = RecoveryApiFixture(api)
                remote.set(RecoveryApiFixture.input(), RecoveryApiFixture.failure())
                val activeLease = cacheStore.open(api.identity) { true }.also { lease = it }
                val activeHistory =
                    ConversationHistoryModel(api.service, activeLease, scope, { true }, {}, {})
                        .also { history = it }
                var controlsRef: RunControlsModel? = null
                var recoveryRef: AssistantRecoveryModel? = null
                var composerRef: ChatComposerModel? = null
                val provider =
                    ViewModelProvider(
                        owners,
                        viewModelFactory {
                            initializer {
                                RunControlsModel(
                                    api.service,
                                    RunControlOwners(),
                                    api.identity,
                                    activeHistory,
                                    { true },
                                    {},
                                )
                            }
                            initializer {
                                AssistantRecoveryModel(
                                    api.service,
                                    activeHistory,
                                    checkNotNull(controlsRef),
                                    { true },
                                    {},
                                )
                            }
                            initializer {
                                ChatComposerModel(
                                    api.service,
                                    journalStore,
                                    api.identity,
                                    { true },
                                    {},
                                    {},
                                    checkNotNull(recoveryRef),
                                )
                            }
                            initializer {
                                ConversationActionCards.forTesting {
                                    ConversationActionCardStores(
                                        recovery = checkNotNull(recoveryRef),
                                        composer = checkNotNull(composerRef),
                                    )
                                }
                            }
                        },
                    )
                controlsRef = provider[RunControlsModel::class.java]
                val recovery =
                    provider[AssistantRecoveryModel::class.java].also { recoveryRef = it }
                val composer = provider[ChatComposerModel::class.java].also { composerRef = it }
                val cards = provider[ConversationActionCards::class.java]
                val thread =
                    Json.decodeFromString<ChatArchive>(
                            """{"chatThreads":[{"id":"$CHAT_PERSONAL","projectId":null,"title":"Thread","sortAt":"$CHAT_DATE","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","pinnedAt":null,"archived":false,"renamedAt":null,"selectedModel":"gpt-recovery","serviceTier":"priority"}]}""",
                        )
                        .chatThreads
                        .single()
                val target = ComposerTarget(threadId = CHAT_PERSONAL)
                compose.runOnUiThread {
                    activeHistory.open(thread)
                    composer.open(target)
                }
                val failure =
                    HistoryMessage(
                        id = RecoveryApiFixture.FAILURE,
                        runId = HISTORY_RUN,
                        role = HistoryRole.System,
                        blocks = emptyList(),
                        status = "run.failed",
                        failureReason = "usage_limit",
                    )
                block(Harness(remote, recovery, composer, cards, target, failure))
            }
        } finally {
            compose.runOnUiThread {
                owners.clear()
                history?.close()
                lease?.close()
                scope.cancel()
            }
            runBlocking {
                journalStore.close()
                cacheStore.close()
            }
        }
    }

    @Test
    fun recoveryResetDialogSurvivesPanelUnmountAndConfirmsThroughComposer() {
        withHarness { harness ->
            val showPanel = mutableStateOf(true)
            compose.setContent {
                OkouTheme(dark = false) {
                    CompositionLocalProvider(LocalConversationActionCards provides harness.cards) {
                        ConversationCardOverlayHost(harness.cards)
                        if (showPanel.value) {
                            AssistantRecoveryPanel(
                                harness.recovery,
                                harness.composer,
                                harness.target,
                                harness.failure,
                            )
                        }
                    }
                }
            }
            val panelResetButton =
                hasText("Reset usage and continue") and
                    hasClickAction() and
                    !hasAnyAncestor(isDialog())
            compose.waitUntilAtLeastOneExists(panelResetButton, 10_000)
            compose.onNode(panelResetButton).performClick()

            val confirmationCopy = "This uses one reset credit for fixture@example.test."
            compose.waitUntilAtLeastOneExists(hasText(confirmationCopy), 10_000)

            compose.runOnIdle { showPanel.value = false }
            compose.onNode(panelResetButton).assertDoesNotExist()
            compose.onNodeWithText(confirmationCopy).assertIsDisplayed()

            val dialogConfirmButton =
                hasText("Reset usage and continue") and
                    hasClickAction() and
                    hasAnyAncestor(isDialog())
            compose.onNode(dialogConfirmButton).performClick()

            compose.waitUntil("Recovery reset and continuation submitted", 10_000) {
                compose.runOnIdle {
                    harness.remote.resets.size == 1 &&
                        harness.remote.inputs.size == 1 &&
                        harness.cards.activeOverlay == null
                }
            }
            compose.onNodeWithText(confirmationCopy).assertDoesNotExist()
            assertEquals(1, harness.remote.resets.size)
            assertEquals(1, harness.remote.inputs.size)
            assertNull(harness.cards.activeOverlay)
        }
    }

    @Test
    fun recoveryResetDialogAutoClosesWhenRecoveryBecomesIneligible() {
        withHarness { harness ->
            compose.setContent {
                OkouTheme(dark = false) {
                    CompositionLocalProvider(LocalConversationActionCards provides harness.cards) {
                        ConversationCardOverlayHost(harness.cards)
                        AssistantRecoveryPanel(
                            harness.recovery,
                            harness.composer,
                            harness.target,
                            harness.failure,
                        )
                    }
                }
            }
            val panelResetButton =
                hasText("Reset usage and continue") and
                    hasClickAction() and
                    !hasAnyAncestor(isDialog())
            compose.waitUntilAtLeastOneExists(panelResetButton, 10_000)
            compose.onNode(panelResetButton).performClick()

            val confirmationCopy = "This uses one reset credit for fixture@example.test."
            compose.waitUntilAtLeastOneExists(hasText(confirmationCopy), 10_000)

            harness.remote.credits = 0
            compose.runOnUiThread { harness.recovery.refresh() }

            compose.waitUntil("Recovery reset overlay auto-closed", 10_000) {
                compose.runOnIdle { harness.cards.activeOverlay == null }
            }
            compose.onNodeWithText(confirmationCopy).assertDoesNotExist()
            assertNull(harness.cards.activeOverlay)
        }
    }
}
