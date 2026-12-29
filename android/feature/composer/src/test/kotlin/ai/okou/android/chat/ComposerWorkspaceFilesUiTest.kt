package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.chat.ComposerMentionTarget as MentionTarget
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.*
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-rUS-w400dp-h800dp")
internal class ComposerWorkspaceFilesUiTest : ActivityFileFixture() {
    private val target = ComposerTarget(projectId = CHAT_PROJECT)
    private val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
    private var host: String? = CHAT_IN_PROJECT
    private val folder = ComposerWorkspaceFile("docs/设计 notes", "directory")
    private val file = ComposerWorkspaceFile("src/设计 notes", "file")
    private val input
        get() = tag("message_input")

    private fun render(
        draft: EditableComposerDraft = EditableComposerDraft(),
        projectReady: CompletableDeferred<Unit>? = null,
        ime: TestImeController? = null,
        search: suspend (String, String) -> List<ComposerWorkspaceFile>,
        test: (ChatComposerModel) -> Unit,
    ) {
        val files =
            ComposerWorkspaceFiles(
                resolveFolder = { id ->
                    assertEquals(CHAT_PROJECT, id)
                    projectReady?.await()
                    host?.let { ComposerWorkspaceFolder(it, "/My Project") }
                },
                search =
                    WorkspaceFileSearch { connection, root, query, checkOwner ->
                        checkOwner()
                        assertEquals("/My Project", root)
                        search(connection, query)
                    },
                invalidations = changes.filter { it.remoteDevices || it.resync }.map {},
                authorized = { true },
                onFailure = { throw it },
            )
        withDraftComposer(draft, workspaceFiles = files) { model ->
            compose.runOnUiThread { model.open(target) }
            compose.setOkouContent {
                val content: @Composable () -> Unit = {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                        ChatComposerField(model, target)
                    }
                }
                if (ime != null) InterceptPlatformTextInput(ime.interceptor, content) else content()
            }
            waitMainIdle { model.uiState.value.journal != null }
            compose.waitForIdle()
            test(model)
        }
    }

    @Test
    fun pendingProjectLookupKeepsTheLatestQueryWithoutAnnouncingAnEmptyList() {
        val ready = CompletableDeferred<Unit>()
        render(
            projectReady = ready,
            search = { _, query -> if (query == "docs") listOf(folder) else listOf(file) },
        ) {
            try {
                input.performClick().performTextInput("Read @src")
                waitExists(hasText("Searching…"))
                input.performTextReplacement("Read @docs")
                assertDisplayed("Searching…")
                assertMissing("No references available", "No matching files or folders")
                ready.signalAndAwait { waitDesc("Folder, ${folder.path}") }
                desc("File, ${file.path}").assertDoesNotExist()
                assertMissing("Searching…")
                input.assertIsFocused().assertTextContains("Read @docs")
            } finally {
                ready.complete(Unit)
            }
        }
    }

    @Test
    fun reconnectDoesNotCarryKeyboardSelectionToAnIdenticalPath() =
        compose.withKeyboardInput(recreate = false) {
            val reconnected = CompletableDeferred<Unit>()
            render(
                search = { connection, _ ->
                    if (connection == CHAT_PROJECT) reconnected.complete(Unit)
                    listOf(folder)
                },
            ) {
                input.performClick().performTextInput("@notes")
                advance(300)
                waitDesc("Folder, ${folder.path}")
                input.press(Key.DirectionDown)
                desc("Folder, ${folder.path}").assertIsSelected()
                onIdle {
                    host = CHAT_PROJECT
                    assertTrue(changes.tryEmit(ChatChanges(remoteDevices = true)))
                }
                advance(300)
                waitMainIdle { reconnected.isCompleted }
                waitDesc("Folder, ${folder.path}")
                desc("Folder, ${folder.path}").assertIsNotSelected()
                input.assertIsFocused().assertTextContains("@notes")
            }
        }

    @Test
    fun keyboardSelectsADirectoryAloneWithoutSubmitting() =
        compose.withKeyboardInput(recreate = false) {
            render(
                search = { host, _ ->
                    assertEquals(CHAT_IN_PROJECT, host)
                    listOf(folder, file)
                },
            ) { model ->
                input.performClick().performTextInput("@notes")
                advance(300)
                waitDesc("File, ${file.path}")
                waitExists(hasText("Mention an item"))
                desc("Folder, ${folder.path}").assertIsDisplayed()
                input.selectNextSuggestion()
                input.assertIsFocused()
                // Remove the normal @ completion space to leave exactly one part.
                input.press(Key.Backspace)
                val state = model.uiState.value
                assertTrue(state.canSend(target))
                assertTrue(state.attachments(target).isEmpty())
                val expected = MentionTarget.WorkspaceFile(CHAT_PROJECT, folder.path, "directory")
                assertEquals(expected, state.mentions(target).single().target)
                assertEquals(1, checkNotNull(state.draft(target)).sendMessageParts().size)
            }
        }
}
