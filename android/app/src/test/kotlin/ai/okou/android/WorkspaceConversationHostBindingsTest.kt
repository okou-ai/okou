package ai.okou.android

import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.ChatComposerField
import ai.okou.android.chat.ChatComposerModel
import ai.okou.android.chat.ComposerJournalStore
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.ConversationSelectionQuote
import ai.okou.android.chat.ConversationSelectionRange
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.ViewModelStore
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Unit and Compose tests for `:app` workspace host bindings connecting `:feature:chat-list` and
 * `:feature:composer` to conversation boundaries.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h892dp")
internal class WorkspaceConversationHostBindingsTest : ComposeRuleFixture {
    @get:Rule override val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun editorReplacementAndWorkspaceMismatchRejectStaleHostActions() {
        val dirA = File(compose.activity.noBackupFilesDir, "host-a-${UUID.randomUUID()}")
        val dirB = File(compose.activity.noBackupFilesDir, "host-b-${UUID.randomUUID()}")
        val storeA = ComposerJournalStore(compose.activity, dirA)
        val storeB = ComposerJournalStore(compose.activity, dirB)
        val serviceA = RecordingChatComposerService()
        val serviceB = RecordingChatComposerService()
        val ownersA = ViewModelStore()
        val ownersB = ViewModelStore()
        val target = ComposerTarget(CHAT_PERSONAL)
        try {
            val modelA = compose.runOnUiThread {
                ownersA.testModel {
                    ChatComposerModel(
                        service = serviceA,
                        store = storeA,
                        identity = WorkspaceIdentity("https://a.example", "u", "s", "org-a"),
                        authorized = { true },
                        onFailure = { throw AssertionError(it) },
                        accepted = {},
                    )
                }
            }
            val modelB = compose.runOnUiThread {
                ownersB.testModel {
                    ChatComposerModel(
                        service = serviceB,
                        store = storeB,
                        identity = WorkspaceIdentity("https://b.example", "u", "s", "org-b"),
                        authorized = { true },
                        onFailure = { throw AssertionError(it) },
                        accepted = {},
                    )
                }
            }
            compose.runOnUiThread {
                modelA.open(target)
                modelB.open(target)
            }
            val hostA = WorkspaceConversationComposerHost(expectedComposer = modelA)
            val hostB = WorkspaceConversationComposerHost(expectedComposer = modelB)
            var activeSlot by mutableStateOf("a")
            var misboundSlot by mutableStateOf(false)
            compose.setOkouContent {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                    if (misboundSlot) {
                        key("misbound") {
                            ChatComposerField(modelB, target, conversationHost = hostA)
                        }
                    } else if (activeSlot == "a") {
                        key("a") { ChatComposerField(modelA, target, conversationHost = hostA) }
                    } else {
                        key("b") { ChatComposerField(modelB, target, conversationHost = hostB) }
                    }
                }
            }
            waitIdle("editor A mounted and journals loaded", 5_000) {
                hostA.canActOnEditor() &&
                    modelA.uiState.value.journal != null &&
                    modelB.uiState.value.journal != null
            }

            val quoteA =
                ConversationSelectionQuote(
                    "Quote for A",
                    CHAT_EVENT,
                    ConversationSelectionRange(0, 11),
                )
            compose.runOnIdle { assertTrue(hostA.quoteSelection(target, quoteA)) }
            waitIdle("feedback added to model A", 5_000) {
                modelA.uiState.value.draft(target)?.feedbackBlocks?.size == 1
            }

            // Replacing editor A with editor B unbinds hostA and binds hostB exclusively to modelB.
            compose.runOnIdle { activeSlot = "b" }
            waitIdle("editor B mounted and host A unbound", 5_000) {
                !hostA.canActOnEditor() && hostB.canActOnEditor()
            }
            val staleQuote = ConversationSelectionQuote("Stale quote")
            compose.runOnIdle {
                assertFalse(hostA.quoteSelection(target, staleQuote))
                hostA.retryRejectedSend(CHAT_PERSONAL, CHAT_EVENT)
                hostA.recover(target, CHAT_EVENT)
                hostA.openModel()
                assertTrue(hostB.quoteSelection(target, ConversationSelectionQuote("Quote for B")))
            }
            waitIdle("only model B receives the new quote", 5_000) {
                modelB.uiState.value.draft(target)?.feedbackBlocks?.size == 1
            }
            assertEquals(1, modelA.uiState.value.draft(target)?.feedbackBlocks?.size)

            // Even if a different workspace composer binds to hostA, expectedComposer blocks it.
            compose.runOnIdle { misboundSlot = true }
            compose.runOnIdle {
                assertFalse(hostA.canActOnEditor())
                assertFalse(hostA.quoteSelection(target, staleQuote))
            }
            assertEquals(1, modelB.uiState.value.draft(target)?.feedbackBlocks?.size)
        } finally {
            val jobs = ownersA.viewModelScopeJobs() + ownersB.viewModelScopeJobs()
            runAllCleanups(
                { compose.runOnUiThread { ownersA.clear() } },
                { compose.runOnUiThread { ownersB.clear() } },
                {
                    compose.waitUntil("composer test view models to finish", 5_000) {
                        shadowOf(Looper.getMainLooper()).idle()
                        jobs.all(Job::isCompleted)
                    }
                },
                { runBlocking { storeA.close() } },
                { runBlocking { storeB.close() } },
                { dirA.deleteRecursively() },
                { dirB.deleteRecursively() },
            )
        }
    }
}
