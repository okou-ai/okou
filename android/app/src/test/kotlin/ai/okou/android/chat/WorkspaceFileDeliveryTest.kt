package ai.okou.android.chat

import ai.okou.android.CHAT_EVENT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CHAT_PROJECT
import ai.okou.android.TestOkouApplication
import ai.okou.android.jsonBody
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class WorkspaceFileDeliveryTest : ComposerJournalTestFixture() {
    private val path = "/api/chat-threads/$CHAT_PERSONAL/draft"

    @Test
    fun aDirectoryAloneSurvivesReopenAndARejectedSend() = check { f ->
        val folder = ComposerMentionTarget.WorkspaceFile(CHAT_PROJECT, "docs/设计 notes", "directory")
        val token = folder.displayToken()
        val content =
            ComposerInlineContent(token, listOf(ComposerInlineMention(0, token.length, folder)))
        val first = f.open()
        first.awaitSync()
        first.edit(target, content)
        first.awaitSync(durable = true)
        val expected =
            Json.parseToJsonElement(
                """{"version":1,"parts":[{"type":"workspace_file","workspaceId":"$CHAT_PROJECT","path":"docs/设计 notes","entryKind":"directory"}]}""",
            )
        assertEquals(0, f.posts())
        f.reopen()
        assertEquals(folder, f.journal().drafts.getValue(target.key).mentions.single().target)
        val restored = f.open()
        assertEquals(folder, restored.awaitSync().mentions(target).single().target)
        f.api.rejectSend = true
        restored.send(target)
        val rejected =
            restored.uiState.first {
                it.entry(target).receipt?.disposition == TextDisposition.Rejected &&
                    target.key !in it.busy
            }
        assertEquals(
            expected,
            f.api.requests.single { it.method == "POST" }.jsonBody()["userMessage"],
        )
        f.api.rejectSend = false
        restored.retryRejectedSend(
            CHAT_PERSONAL,
            checkNotNull(rejected.entry(target).receipt).eventId,
        )
        restored.uiState.first { it.entry(target).receipt?.disposition == TextDisposition.Accepted }
        val sent = f.api.inputs.values.single().getValue("userMessage")
        assertEquals(expected, sent)
        assertEquals(
            HistoryInlineReference.WorkspaceFile(CHAT_PROJECT, folder.path, true),
            projectUserMessageBlocks(sent).single().inlineReference,
        )
    }

    @Test
    fun sameTextRemoteEditChangesTheBoundWorkspaceAndKindWithoutParsingTypedPaths() = check { f ->
        fun remote(id: String, kind: String) =
            Json.parseToJsonElement(
                    """{"draftUserMessage":{"version":1,"parts":[
                {"type":"text","text":"Typed @src/Weekly "},
                {"type":"workspace_file","workspaceId":"$id","path":"src/Weekly","entryKind":"$kind"},
                {"type":"feedback","quote":"Review","note":[
                    {"type":"text","text":"See "},
                    {"type":"workspace_file","workspaceId":"$id","path":"docs/Weekly","entryKind":"directory"}
                ]}
            ]},"draftAttachments":null}""",
                )
                .jsonObject
        f.api.drafts[path] = remote(CHAT_EVENT, "directory")
        val model = f.open()
        val original = checkNotNull(model.awaitSync().draft(target))
        val changed = remote(CHAT_PROJECT, "file")
        f.api.drafts[path] = changed
        model.draftChanged(CHAT_PERSONAL)
        val updated =
            checkNotNull(
                model.uiState.first { it.draft(target)?.draftDocument() == changed }.draft(target),
            )
        assertEquals(original.textGaps.first().text, updated.textGaps.first().text)
        assertEquals(
            original.feedbackBlocks.single().noteText,
            updated.feedbackBlocks.single().noteText,
        )
        assertEquals(1, updated.textGaps.first().mentions.size)
        assertTrue(f.api.requests.none { it.method == "PATCH" })
        model.send(target)
        model.uiState.first { it.entry(target).receipt?.disposition == TextDisposition.Accepted }
        val sent = f.api.inputs.values.single().getValue("userMessage")
        assertEquals(changed["draftUserMessage"], sent)
        val blocks = projectUserMessageBlocks(sent)
        assertEquals(
            HistoryInlineReference.WorkspaceFile(CHAT_PROJECT, "src/Weekly", false),
            blocks[1].inlineReference,
        )
        assertEquals(
            HistoryInlineReference.WorkspaceFile(CHAT_PROJECT, "docs/Weekly", true),
            checkNotNull(blocks.last().feedback).note.last().inlineReference,
        )
    }
}
