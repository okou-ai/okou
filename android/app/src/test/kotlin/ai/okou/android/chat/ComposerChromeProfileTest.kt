package ai.okou.android.chat

import ai.okou.android.CHAT_EVENT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.MentionDeviceId
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.ComposerDraft
import ai.okou.android.api.httpError
import androidx.compose.ui.text.TextRange
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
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
        Json.parseToJsonElement(
                """{"draftUserMessage":{"version":1,"parts":[$parts]},"draftAttachments":null}""",
            )
            .jsonObject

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
            reopened.send(existing)
            runCurrent()
            val rejected = reopened.messages().single()
            assertEquals(TextDisposition.Rejected, rejected.disposition)
            service.write = { AcceptedInput(CHAT_PERSONAL) }
            reopened.retryRejectedSend(CHAT_PERSONAL, rejected.eventId)
            advanceUntilIdle()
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

    @Test
    fun malformedSelectionsPreventPartialBodyAndQuoteWrites() {
        val bad =
            listOf(
                "[]",
                "null",
                """[{"profileId":"alias","name":"Work"}]""",
                """[{"profileId":"$CHAT_EVENT","name":""}]""",
                """[{"profileId":"$CHAT_EVENT","name":"long","unknown":true}]""",
                """[{"profileId":"$CHAT_EVENT","name":"${"x".repeat(81)}"}]""",
                """[{"profileId":"$CHAT_EVENT","name":"a\u0000b"}]""",
                Json.encodeToJsonElement(List(33) { profiles.first() }).toString(),
            )
        for (invalid in bad) {
            val part = span.replace(selection.toString(), invalid)
            assertNull(document("""{"type":"text","text":"Before"},$part""").editableContent())
            assertNull(
                document("""{"type":"feedback","quote":"Try","note":[$part]}""").editableContent(),
            )
        }
    }

    @Test
    fun persistedJournalFormatForProfiledAndPlainComputerMentionsStaysCompatible() {
        val persisted =
            """{"format":5,"drafts":{"thread:$CHAT_PERSONAL":{"text":"@Mac @Mac","mentions":[""" +
                """{"start":0,"end":4,"target":{"type":"remote_device","deviceId":"$MentionDeviceId","nameSnapshot":"Mac","chromeProfiles":$selection}},""" +
                """{"start":5,"end":9,"target":{"type":"remote_device","deviceId":"$MentionDeviceId","nameSnapshot":"Mac"}}""" +
                """]}}}"""
        val decoded = Json.decodeFromString<ComposerJournal>(persisted)
        val draft = decoded.drafts.getValue("thread:$CHAT_PERSONAL")
        assertEquals(
            listOf(computer, computer.copy(chromeProfiles = emptyList())),
            draft.mentions.map { it.target },
        )
        assertEquals(
            Json.parseToJsonElement(persisted),
            Json.encodeToJsonElement(decoded),
        )
    }
}
