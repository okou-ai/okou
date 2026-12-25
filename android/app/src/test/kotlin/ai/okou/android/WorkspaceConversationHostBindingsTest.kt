package ai.okou.android

import ai.okou.android.api.generated.Indicators
import ai.okou.android.api.generated.IndicatorsThreadsValue as IndicatorValue
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.ChatComposerField
import ai.okou.android.chat.ChatComposerModel
import ai.okou.android.chat.ChatListSource
import ai.okou.android.chat.ChatListUiState
import ai.okou.android.chat.ComposerFeedbackRange
import ai.okou.android.chat.ComposerFeedbackSelection
import ai.okou.android.chat.ComposerJournalStore
import ai.okou.android.chat.ComposerMessagePreview
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.ConversationLocalMessageDisposition
import ai.okou.android.chat.ConversationSelectionQuote
import ai.okou.android.chat.ConversationSelectionRange
import ai.okou.android.chat.ConversationThreadState
import ai.okou.android.chat.ConversationToolbarActionState
import ai.okou.android.chat.TextDisposition
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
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

    @Test
    fun toolbarAndThreadAdaptersIsolateUnrelatedListChanges() {
        val personal = testConfirmedChat(CHAT_PERSONAL, "Personal")
        val other = testConfirmedChat(CHAT_IN_PROJECT, "Other")
        val list =
            mutableStateOf(
                ChatListUiState(
                    threads = listOf(personal, other),
                    confirmedThreads = listOf(personal, other),
                    source = ChatListSource.Network,
                    indicators = Indicators(emptyMap(), emptyMap()),
                ),
            )
        var toolbarCompositions = 0
        var threadCompositions = 0
        compose.setContent {
            val toolbar = rememberWorkspaceConversationToolbarActions(list, personal)
            val threadState = rememberWorkspaceConversationThreadState(list, CHAT_PERSONAL)
            Column {
                ToolbarStateReader(toolbar) { toolbarCompositions++ }
                ThreadStateReader(threadState) { threadCompositions++ }
            }
        }
        val initialToolbar = compose.runOnIdle { toolbarCompositions }
        val initialThread = compose.runOnIdle { threadCompositions }

        compose.runOnIdle {
            list.value =
                ChatListUiState(
                    threads = listOf(personal, other),
                    confirmedThreads = listOf(personal, other),
                    source = ChatListSource.Network,
                    indicators =
                        Indicators(
                            mapOf(CHAT_IN_PROJECT to IndicatorValue.UNREAD),
                            mapOf(CHAT_IN_PROJECT to CHAT_DATE),
                        ),
                )
        }
        compose.runOnIdle {
            assertEquals(initialToolbar, toolbarCompositions)
            assertEquals(initialThread, threadCompositions)
        }
    }

    @Composable
    private fun ToolbarStateReader(
        state: State<ConversationToolbarActionState>,
        onCompose: () -> Unit,
    ) {
        Text("${state.value.canManage}:${state.value.busy}")
        SideEffect { onCompose() }
    }

    @Composable
    private fun ThreadStateReader(state: ConversationThreadState, onCompose: () -> Unit) {
        Text("${state.unread}")
        SideEffect { onCompose() }
    }

    @Test
    fun previewAndSelectionAdaptersPreserveIdentityDispositionRetryAndRange() {
        val preview =
            ComposerMessagePreview(
                eventId = CHAT_EVENT,
                threadId = CHAT_PERSONAL,
                text = "Draft",
                disposition = TextDisposition.Queued,
                sending = true,
            )
        val local = preview.toConversationLocalMessage()
        assertEquals(CHAT_EVENT, local.eventId)
        assertEquals("Draft", local.text)
        assertEquals(ConversationLocalMessageDisposition.Pending, local.disposition)
        assertTrue(local.sending)
        assertFalse(local.canRetry)

        assertEquals(
            ConversationLocalMessageDisposition.Rejected,
            TextDisposition.Rejected.toConversationLocalMessageDisposition(),
        )
        assertEquals(
            ConversationLocalMessageDisposition.Revoked,
            TextDisposition.Revoked.toConversationLocalMessageDisposition(),
        )
        assertEquals(
            ConversationLocalMessageDisposition.Settled,
            TextDisposition.Completed.toConversationLocalMessageDisposition(),
        )

        val quote =
            ConversationSelectionQuote("excerpt", CHAT_EVENT, ConversationSelectionRange(3, 10))
        assertEquals(
            ComposerFeedbackSelection("excerpt", CHAT_EVENT, ComposerFeedbackRange(3, 10)),
            quote.toComposerFeedbackSelection(),
        )
    }
}
