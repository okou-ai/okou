package ai.okou.android.chat

import ai.okou.android.*
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class WorkspaceFileDeliveryTest : AppFilesFixture() {
    private val target = ComposerTarget(threadId = CHAT_PERSONAL)
    private val path = "/api/chat-threads/$CHAT_PERSONAL/draft"

    private fun check(action: suspend ComposerJournalSession.(ComposerApiFixture) -> Unit) =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            withTestMain(dispatcher) {
                ComposerApiFixture().use { api ->
                    val session =
                        ComposerJournalSession(
                            ApplicationProvider.getApplicationContext(),
                            temporary.newFolder(),
                            dispatcher,
                            api.identity,
                            api.service,
                        )
                    try {
                        session.action(api)
                    } finally {
                        session.close()
                    }
                }
            }
        }

    private suspend fun ChatComposerModel.awaitSync(durable: Boolean = false) = uiState.first {
        it.sync(target) == ComposerSync.Saved &&
            (!durable || it.persistence == ComposerPersistence.Durable)
    }

    @Test
    fun aDirectoryAloneSurvivesReopenAndARejectedSend() = check { api ->
        val folder = ComposerMentionTarget.WorkspaceFile(CHAT_PROJECT, "docs/设计 notes", "directory")
        val token = folder.displayToken()
        val content =
            ComposerInlineContent(token, listOf(ComposerInlineMention(0, token.length, folder)))
        val first = open()
        first.awaitSync()
        first.edit(target, content)
        first.awaitSync(durable = true)
        val jsonText =
            """{"version":1,"parts":[{"type":"workspace_file","workspaceId":"$CHAT_PROJECT","path":"docs/设计 notes","entryKind":"directory"}]}"""
        val expected = Json.parseToJsonElement(jsonText)
        assertEquals(0, api.requests.count { it.method == "POST" })
        reopen()
        assertEquals(folder, journal().drafts.getValue(target.key).mentions.single().target)
        val restored = open()
        assertEquals(folder, restored.awaitSync().mentions(target).single().target)
        api.rejectSend = true
        restored.send(target)
        val rejected =
            restored.uiState.first {
                it.entry(target).receipt?.disposition == TextDisposition.Rejected &&
                    target.key !in it.busy
            }
        val actual = api.requests.single { it.method == "POST" }.jsonBody()["userMessage"]
        assertEquals(expected, actual)
        api.rejectSend = false
        restored.retryRejectedSend(
            CHAT_PERSONAL,
            checkNotNull(rejected.entry(target).receipt).eventId,
        )
        restored.uiState.first { it.entry(target).receipt?.disposition == TextDisposition.Accepted }
        val sent = api.inputs.values.single().getValue("userMessage")
        assertEquals(expected, sent)
        val file = HistoryInlineReference.WorkspaceFile(CHAT_PROJECT, folder.path, true)
        assertEquals(file, projectUserMessageBlocks(sent).single().inlineReference)
    }

    @Test
    fun sameTextRemoteEditChangesTheBoundWorkspaceAndKindWithoutParsingTypedPaths() = check { api ->
        fun remote(id: String, kind: String) =
            parseJsonObject(
                """{"draftUserMessage":{"version":1,"parts":[
                {"type":"text","text":"Typed @src/Weekly "},
                {"type":"workspace_file","workspaceId":"$id","path":"src/Weekly","entryKind":"$kind"},
                {"type":"feedback","quote":"Review","note":[
                    {"type":"text","text":"See "},
                    {"type":"workspace_file","workspaceId":"$id","path":"docs/Weekly","entryKind":"directory"}
                ]}
            ]},"draftAttachments":null}""",
            )

        api.drafts[path] = remote(CHAT_EVENT, "directory")
        val model = open()
        val original = checkNotNull(model.awaitSync().draft(target))
        val changed = remote(CHAT_PROJECT, "file")
        api.drafts[path] = changed
        model.draftChanged(CHAT_PERSONAL)
        val updated =
            checkNotNull(
                model.uiState.first { it.draft(target)?.draftDocument() == changed }.draft(target),
            )
        assertEquals(original.textGaps.first().text, updated.textGaps.first().text)
        val expectedNoteText = original.feedbackBlocks.single().noteText
        assertEquals(expectedNoteText, updated.feedbackBlocks.single().noteText)
        assertEquals(1, updated.textGaps.first().mentions.size)
        assertTrue(api.requests.none { it.method == "PATCH" })
        model.send(target)
        model.uiState.first { it.entry(target).receipt?.disposition == TextDisposition.Accepted }
        val sent = api.inputs.values.single().getValue("userMessage")
        assertEquals(changed["draftUserMessage"], sent)
        val blocks = projectUserMessageBlocks(sent)
        val expected = HistoryInlineReference.WorkspaceFile(CHAT_PROJECT, "src/Weekly", false)
        assertEquals(expected, blocks[1].inlineReference)
        assertEquals(
            HistoryInlineReference.WorkspaceFile(CHAT_PROJECT, "docs/Weekly", true),
            checkNotNull(blocks.last().feedback).note.last().inlineReference,
        )
    }
}
