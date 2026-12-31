package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.generated.*
import ai.okou.android.api.httpError
import androidx.compose.ui.text.TextRange
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class ComposerChromeProfileTest : ChatComposerModelTestFixture() {
    private val remote = ServerDraftTarget(CHAT_PERSONAL)
    private val profiles =
        listOf(
            ComputerChromeProfile(CHAT_EVENT, "Work"),
            ComputerChromeProfile(CHAT_PERSONAL, "Work"),
        )
    private val selection = Json.encodeToJsonElement(profiles)
    private val span =
        """{"type":"text","text":"@Mac","remoteDeviceId":"$MentionDeviceId","chromeProfiles":$selection}"""
    private val computer = ComposerMentionTarget.Computer(MentionDeviceId, "Mac", profiles)

    private fun document(parts: String): ComposerDraft =
        parseJsonObject(
            """{"draftUserMessage":{"version":1,"parts":[$parts]},"draftAttachments":null}""",
        )

    @Test
    fun bodyAndNoteKeepIdsAcrossEditAutosaveReopenAndRejectedDelivery() =
        check { service, store, create ->
            val note = """{"type":"feedback","quote":"Try","note":[$span]}"""
            service.drafts[remote] = document("$span,$note")
            val model = openIdle(create)
            val draft = checkNotNull(model.uiState.value.draft(existing))
            val gap = draft.textGaps.first()
            val quote = draft.feedbackBlocks.single()
            assertEquals(computer, gap.mentions.single().target)
            assertEquals(computer, quote.noteMentions.single().target)
            val edited =
                quote.note
                    .atSelection(TextRange(4))
                    .selectProfiles(quote.noteMentions.single(), profiles.drop(1))
            model.edit(existing, edited.content, quote.id)
            model.edit(existing, gap.inlineContent.replaceRange(0, 0, "Use "), gap.id)
            advanceUntilIdle()
            val expected =
                document(
                        """{"type":"text","text":"Use "},
                  {"type":"remote_device","deviceId":"$MentionDeviceId","nameSnapshot":"Mac","chromeProfiles":$selection},
                  {"type":"feedback","quote":"Try","note":[
                     {"type":"remote_device","deviceId":"$MentionDeviceId","nameSnapshot":"Mac",
                      "chromeProfiles":[{"profileId":"$CHAT_PERSONAL","name":"Work"}]}]}""",
                    )
                    .messageParts()
            assertEquals(expected, service.drafts.getValue(remote).messageParts())
            assertEquals(expected, store.journal().drafts.getValue(remote.key).messageParts())
            val reopened = openIdle(create, replace = true)
            assertEquals(expected, reopened.uiState.value.draft(existing)?.messageParts())
            service.write = { throw httpError(422) }
            runStep { reopened.send(existing) }
            val rejected = reopened.messages().single()
            assertEquals(TextDisposition.Rejected, rejected.disposition)
            service.write = { AcceptedInput(CHAT_PERSONAL) }
            settleAfter { reopened.retryRejectedSend(CHAT_PERSONAL, rejected.eventId) }
            val original = service.requests.first()
            assertEquals(listOf(original, original), service.requests)
            assertEquals(
                JsonArray(checkNotNull(expected)),
                Json.encodeToJsonElement(original.userMessage).jsonObject["parts"],
            )
        }

    @Test
    fun clearingOnlyTheSelectedOccurrencePreservesTheCursorAndOrdinaryWireShape() {
        val draft = checkNotNull(document("$span,$span").editableContent())
        val edit =
            draft.inlineContent
                .atSelection(TextRange(4))
                .selectProfiles(draft.mentions.last(), emptyList())
        assertEquals(TextRange(4), edit.selection)
        assertEquals("@Mac@Mac", edit.content.text)
        val parts = edit.content.parts()
        assertEquals(computer, parts.first().mentionTarget())
        assertTrue("chromeProfiles" !in parts.last())
        assertEquals(computer.copy(chromeProfiles = emptyList()), parts.last().mentionTarget())
    }
}
