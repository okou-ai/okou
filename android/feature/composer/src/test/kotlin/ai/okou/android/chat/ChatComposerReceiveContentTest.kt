package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.ComposerInlineMention as Mention
import ai.okou.android.chat.ComposerMentionTarget as MentionTarget
import ai.okou.android.state.JournalEditor
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldBuffer
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.TextRange
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "en-rUS-w400dp-h800dp")
internal class ChatComposerReceiveContentLockTest : ActivityFileFixture() {
    private val target = ComposerTarget()

    @Test
    fun switchingTargetsInsideSharedEditorKeyAdoptsNewDraftCleanly() {
        val firstTarget = ComposerTarget()
        val secondTarget = ComposerTarget(threadId = "thread-2")
        var activeTarget by mutableStateOf(firstTarget)
        var mounted by mutableStateOf(true)
        withComposer { model, _ ->
            compose.setOkouContent {
                if (mounted) {
                    ChatComposerField(model = model, target = activeTarget, editorKey = Unit)
                }
            }
            compose.waitUntil(5_000) { model.uiState.value.journal != null }
            val input = tag("message_input").assertIsDisplayed()
            input.performClick()
            val firstConnection = onIdle { focusedInputConnection(compose.activity) }
            onIdle {
                assertTrue(firstConnection.commitText("Draft A", 1))
                activeTarget = secondTarget
            }
            compose.waitUntil(5_000) {
                input.fetchSemanticsNode().config[SemanticsProperties.EditableText].text.isEmpty()
            }
            onIdle {
                assertEquals("Draft A", model.uiState.value.entry(firstTarget).text)
                assertEquals("", model.uiState.value.entry(secondTarget).text)
            }
            input.performClick()
            val secondConnection = onIdle { focusedInputConnection(compose.activity) }
            onIdle {
                assertTrue(secondConnection.commitText("Draft B", 1))
                mounted = false
            }
            onIdle { assertEquals("Draft B", model.uiState.value.entry(secondTarget).text) }
        }
    }

    @Test
    fun clearingAttachmentsDoesNotStartAQueuedUploadWhenTheActiveUploadsAreCancelled() {
        var started = 0
        var cancelled = 0
        val uploads =
            stubAttachmentService(
                upload = { _, _ ->
                    started++
                    try {
                        awaitCancellation()
                    } finally {
                        cancelled++
                    }
                },
                save = { _, _, _ -> },
            )
        withComposer(FakeDraftComposerService(attachmentService = uploads)) { model, store ->
            fun add(vararg names: String) = compose.runOnUiThread {
                model.addAttachments(
                    model.draftInput(target.key, target.key),
                    names.map { store.registerAttachment(it) },
                )
            }

            compose.runOnUiThread { model.open(target) }
            waitMainIdle { model.uiState.value.journal != null }
            add("first.txt", "second.txt")
            waitMainIdle { started == 2 }
            add("queued.txt")
            waitMainIdle {
                val rows = model.uiState.value.attachments(target)
                rows.size == 3 && rows.last().staged
            }
            // Main.immediate can resume the waiter inside the first cancel() call.
            compose.runOnUiThread { model.clearAttachments(target) }
            waitMainIdle { cancelled >= 2 }
            assertEquals(2, started)
            assertTrue(model.uiState.value.attachments(target).isEmpty())
        }
    }

    private fun withComposer(
        service: ChatComposerService = FakeDraftComposerService(),
        test: (ChatComposerModel, ComposerJournalStore) -> Unit,
    ) {
        val store = ComposerJournalStore(compose.activity, temporary.newFolder())
        try {
            compose.withViewModelStore { owners ->
                val model = compose.runOnUiThread {
                    createComposerModel(owners, store, service)
                }
                test(model, store)
            }
        } finally {
            runBlocking { store.close() }
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class ComposerTextControllerTest : AppFilesFixture() {
    private val target = ComposerTarget()

    private fun JournalEditor.applyInput(
        transform: InputTransformation,
        change: TextFieldBuffer.() -> Unit,
    ): Unit = state.edit {
        change()
        with(transform) { transformInput() }
    }

    @Test
    fun editsToTheOldTextCannotOverwriteARefreshBeforeTheEditorAdoptsIt() {
        val report = MentionTarget.Artifact(CHAT_EVENT, "Report")
        val remote = ComposerInlineContent("Report", listOf(Mention(0, 6, report)))
        withOpenedComposer(target) { model ->
            model.edit(target, "@re")
            val editor = JournalEditor(TextFieldState())
            editor.hydrate("@re", null, TextRange(3))
            val controller = ComposerTextController(editor, model, target)
            val transform = controller.inputTransformationFor(false)

            editor.applyInput(transform) { append("s") }
            model.edit(target, remote)
            controller.synchronize()
            assertEquals(remote, model.uiState.value.inlineContent(target))

            editor.applyInput(transform) { append("!") }
            controller.synchronize()
            assertEquals(remote, model.uiState.value.inlineContent(target))
            editor.adoptExternal(remote.text, TextRange(6))
            assertEquals(remote.text, editor.text)
        }
    }

    private fun withOpenedComposer(target: ComposerTarget, test: (ChatComposerModel) -> Unit) =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val store =
                ComposerJournalStore(
                    ApplicationProvider.getApplicationContext(),
                    temporary.newFolder(),
                    dispatcher,
                )
            val owners = ViewModelStore()
            withTestMain(dispatcher) {
                try {
                    val model = createComposerModel(owners, store, FakeDraftComposerService())
                    settleAfter { model.open(target) }
                    assertNotNull(model.uiState.value.journal)
                    test(model)
                } finally {
                    try {
                        runStep { owners.clear() }
                    } finally {
                        withContext(NonCancellable) { store.close() }
                    }
                }
            }
        }
}

private fun createComposerModel(
    owners: ViewModelStore,
    store: ComposerJournalStore,
    service: ChatComposerService,
): ChatComposerModel = owners.testModel {
    ChatComposerModel(
        service,
        store,
        WorkspaceIdentity("https://api.example/", "u", "s", "o"),
        { true },
        {},
        {},
    )
}
