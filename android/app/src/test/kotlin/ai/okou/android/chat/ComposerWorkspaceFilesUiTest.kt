package ai.okou.android.chat

import ai.okou.android.ActivityFileFixture
import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PROJECT
import ai.okou.android.TestImeController
import ai.okou.android.remotedevices.WorkspaceFileMatch
import ai.okou.android.selectionRange
import ai.okou.android.setOkouContent
import ai.okou.android.waitMainIdle
import ai.okou.android.withKeyboardInput
import androidx.activity.ComponentDialog
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.text.TextRange
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@Config(qualifiers = "en-rUS-w400dp-h800dp")
internal class ComposerWorkspaceFilesUiTest : ActivityFileFixture() {
    private val target = ComposerTarget(projectId = CHAT_PROJECT)
    private val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
    private var host: String? = CHAT_IN_PROJECT
    private val folder = WorkspaceFileMatch("docs/设计 notes", "directory")
    private val file = WorkspaceFileMatch("src/设计 notes", "file")
    private val input
        get() = tag("message_input")

    private fun render(
        draft: EditableComposerDraft = EditableComposerDraft(),
        projectReady: CompletableDeferred<Unit>? = null,
        ime: TestImeController? = null,
        search: suspend (String, String) -> List<WorkspaceFileMatch>,
        test: (ChatComposerModel) -> Unit,
    ) {
        val files =
            ComposerWorkspaceFiles(
                projectDetail = { id ->
                    projectReady?.await()
                    ConfirmedProject(
                        id,
                        "Research",
                        CHAT_DATE,
                        CHAT_DATE,
                        connectionId = host,
                        path = "/My Project",
                    )
                },
                search =
                    WorkspaceFileSearch { connection, root, query, checkOwner ->
                        checkOwner()
                        assertEquals("/My Project", root)
                        search(connection, query)
                    },
                changes = changes,
                authorized = { true },
                onFailure = { throw it },
            )
        withDraftComposer(compose.activity, temporary.root, draft, workspaceFiles = files) { model
            ->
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
                assertMissing("No chats or Projects available", "No matching files or folders")
                ready.complete(Unit)
                waitDesc("Folder, ${folder.path}")
                desc("File, ${file.path}").assertDoesNotExist()
                assertMissing("Searching…")
                input.assertIsFocused().assertTextContains("Read @docs")
            } finally {
                ready.complete(Unit)
            }
        }
    }

    @Test
    fun imeMarkingACommittedWordKeepsPathsButNewTextWaitsForCommit() {
        val ime = TestImeController()
        val queries = mutableListOf<String>()
        render(
            ime = ime,
            search = { _, query ->
                queries += query
                if (query == "docs") listOf(folder) else listOf(file)
            },
        ) {
            input.performClick().assertIsFocused()
            compose.waitUntil(5_000) { ime.connection != null }
            compose.runOnIdle { assertTrue(checkNotNull(ime.connection).commitText("@docs", 1)) }
            waitDesc("Folder, ${folder.path}")

            compose.runOnIdle { assertTrue(checkNotNull(ime.connection).setComposingRegion(1, 5)) }
            desc("Folder, ${folder.path}").assertIsDisplayed()
            assertMissing("Searching…", "No chats or Projects available")

            compose.runOnIdle {
                assertTrue(checkNotNull(ime.connection).setComposingText("src", 1))
            }
            advance(300)
            input.assertIsFocused().assertTextContains("@src")
            desc("Folder, ${folder.path}").assertDoesNotExist()
            assertDisplayed("Searching…")
            assertEquals(listOf("docs"), queries)

            compose.runOnIdle { assertTrue(checkNotNull(ime.connection).finishComposingText()) }
            waitDesc("File, ${file.path}")
            assertEquals(listOf("docs", "src"), queries)
            input.assertIsFocused().assertTextContains("@src")
        }
    }

    @Test
    fun lateResultsCannotReplaceANewerQueryOrAChangedProject() {
        val pending = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val next = CompletableDeferred<Unit>()
        val switched = CompletableDeferred<Unit>()
        render(
            search = { _, query ->
                when (query) {
                    "s" -> {
                        started.complete(Unit)
                        withContext(NonCancellable) { pending.await() }
                        listOf(file)
                    }
                    "second" -> {
                        switched.complete(Unit)
                        withContext(NonCancellable) { next.await() }
                        listOf(file)
                    }
                    else -> listOf(folder)
                }
            },
        ) { model ->
            try {
                input.performClick().performTextInput("@s")
                advance(300)
                waitMainIdle { started.isCompleted }
                input.performTextReplacement("@design")
                advance(300)
                waitDesc("Folder, ${folder.path}")
                pending.complete(Unit)
                compose.waitForIdle()
                desc("File, ${file.path}").assertDoesNotExist()
                desc("Folder, ${folder.path}").assertIsDisplayed()
                input.performTextReplacement("@second")
                advance(300)
                waitMainIdle { switched.isCompleted }
                compose.runOnIdle { model.selectDestination(target, DraftSendDestination()) }
                next.complete(Unit)
                compose.waitForIdle()
                desc("File, ${file.path}").assertDoesNotExist()
                input.assertIsFocused().assertTextContains("@second")
            } finally {
                pending.complete(Unit)
                next.complete(Unit)
            }
        }
    }

    @Test
    fun disconnectAndNewHostReplaceOnlyTheSearchResults() {
        render(
            search = { connection, query ->
                when {
                    query == "none" -> emptyList()
                    connection == CHAT_IN_PROJECT -> listOf(folder)
                    else -> throw IOException()
                }
            },
        ) { model ->
            input.performClick().performTextInput("@none")
            advance(300)
            waitExists(hasText("No matching files or folders"))
            input.performTextReplacement("Keep @docs")
            advance(300)
            waitDesc("Folder, ${folder.path}")
            compose.runOnIdle {
                host = CHAT_PROJECT
                assertTrue(changes.tryEmit(ChatChanges(remoteDevices = true)))
            }
            advance(300)
            waitExists(hasText("Couldn’t search files and folders"))
            desc("Folder, ${folder.path}").assertDoesNotExist()
            input.assertIsFocused().assertTextContains("Keep @docs")
            assertTrue(model.uiState.value.mentions(target).isEmpty())
            compose.runOnIdle {
                host = null
                assertTrue(changes.tryEmit(ChatChanges(resync = true)))
            }
            waitExists(hasText("No chats or Projects available"))
            input.assertIsFocused().assertTextContains("Keep @docs")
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
                input.performKeyInput { pressKey(Key.DirectionDown) }
                desc("Folder, ${folder.path}").assertIsSelected()
                compose.runOnIdle {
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
                input.performKeyInput {
                    pressKey(Key.DirectionDown)
                    pressKey(Key.Enter)
                }
                input.assertIsFocused()
                // Remove the normal @ completion space to leave exactly one part.
                input.performKeyInput { pressKey(Key.Backspace) }
                val state = model.uiState.value
                assertTrue(state.canSend(target))
                assertTrue(state.attachments(target).isEmpty())
                assertEquals(
                    ComposerMentionTarget.WorkspaceFile(CHAT_PROJECT, folder.path, "directory"),
                    state.mentions(target).single().target,
                )
                assertEquals(1, checkNotNull(state.draft(target)).sendMessageParts().size)
            }
        }

    @Test
    @Config(qualifiers = "en-rUS-w600dp-h160dp")
    fun compactSearchUsesItsOwnQueryAndBackKeepsTheOriginalRange() {
        render(search = { _, query -> if (query == "src") listOf(file) else listOf(folder) }) {
            model ->
            val draft = "Read @docs later"
            val caret = TextRange(10)
            input.performClick().performTextInput(draft)
            input.performTextInputSelection(caret)
            waitTag("composer-mention-search")
            val search = tag("composer-mention-search")
            search.assertTextContains("docs")
            waitDesc("Folder, ${folder.path}")
            search.performClick().performTextReplacement("src")
            waitDesc("File, ${file.path}")
            desc("Folder, ${folder.path}").assertDoesNotExist()
            compose.runOnIdle {
                (ShadowDialog.getLatestDialog() as ComponentDialog)
                    .onBackPressedDispatcher
                    .onBackPressed()
            }
            search.assertDoesNotExist()
            input.assertIsFocused().assertTextContains(draft)
            assertEquals(caret, input.selectionRange())
            assertTrue(model.uiState.value.mentions(target).isEmpty())
        }
    }

    @Test
    fun movingFromAGapToANoteRetiresTheSameQueryInFlight() {
        val gapRead = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val draft =
            EditableComposerDraft(
                dirty = true,
                feedbackBlocks = listOf(ComposerFeedbackBlock("q", "Excerpt")),
                textGaps = listOf(ComposerTextGap("a", "@notes"), ComposerTextGap("b")),
            )
        render(
            draft,
            search = { _, query ->
                if (query == "notes" && gapRead.complete(Unit)) {
                    withContext(NonCancellable) { release.await() }
                    listOf(file)
                } else listOf(folder)
            },
        ) { model ->
            try {
                tag("composer_gap_a").performClick().performTextInputSelection(TextRange(6))
                waitMainIdle { gapRead.isCompleted }
                val note = tag("composer_quote_note_q")
                note.performClick().performTextInput("@notes")
                waitDesc("Folder, ${folder.path}")
                release.complete(Unit)
                compose.waitForIdle()
                desc("File, ${file.path}").assertDoesNotExist()
                desc("Folder, ${folder.path}").performClick()
                note.assertIsFocused()
                val updated = checkNotNull(model.uiState.value.draft(target))
                assertEquals(draft.textGaps.first(), updated.textGaps.first())
                assertEquals("@${folder.path} ", updated.feedbackBlocks.single().noteText)
            } finally {
                release.complete(Unit)
            }
        }
    }

    @Test
    fun insertsAtTheActiveQuoteOrGapAndPreservesSurroundingText() {
        val initial =
            EditableComposerDraft(
                dirty = true,
                feedbackBlocks = listOf(ComposerFeedbackBlock("q", "Excerpt")),
                textGaps = listOf(ComposerTextGap("a", "Read @src later"), ComposerTextGap("b")),
            )
        render(initial, search = { _, _ -> listOf(file, folder) }) { model ->
            val gap = tag("composer_gap_a")
            gap.performClick().performTextInputSelection(TextRange(9))
            advance(300)
            waitDesc("File, ${file.path}")
            desc("File, ${file.path}").performClick()
            val note = tag("composer_quote_note_q")
            note.performClick().performTextInput("See @docs")
            advance(300)
            waitDesc("Folder, ${folder.path}")
            desc("Folder, ${folder.path}").performClick()
            note.assertIsFocused()
            val draft = checkNotNull(model.uiState.value.draft(target))
            assertEquals("Read @${file.path} later", draft.textGaps.first().text)
            assertEquals("See @${folder.path} ", draft.feedbackBlocks.single().noteText)
            assertEquals(
                ComposerMentionTarget.WorkspaceFile(CHAT_PROJECT, file.path, "file"),
                draft.textGaps.first().mentions.single().target,
            )
            assertEquals(
                ComposerMentionTarget.WorkspaceFile(CHAT_PROJECT, folder.path, "directory"),
                draft.feedbackBlocks.single().noteMentions.single().target,
            )
        }
    }
}
