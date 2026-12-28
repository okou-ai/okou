package ai.okou.android.chat

import ai.okou.android.api.generated.ComposerDraft
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class ComposerDraftWireTest {
    private val deviceId = "12345678-1234-4234-8234-123456789abc"
    private val firstProfileId = "22345678-1234-4234-8234-123456789abc"
    private val secondProfileId = "32345678-1234-4234-8234-123456789abc"
    private val clipId = "42345678-1234-4234-8234-123456789abc"

    private fun parseObject(raw: String): JsonObject = Json.parseToJsonElement(raw).jsonObject

    private fun draft(raw: String): ComposerDraft = parseObject(raw)

    private fun messageDraft(partsJson: String): ComposerDraft =
        draft("""{"draftUserMessage":{"version":1,"parts":[$partsJson]},"draftAttachments":null}""")

    @Test
    fun attachmentReferencesHandlesMissingNullEmptyAndOrderedValidRows() {
        assertNull(draft("""{"draftUserMessage":null}""").attachmentReferences())
        val empty = emptyList<ChatAttachmentReference>()
        assertEquals(empty, draft("""{"draftAttachments":null}""").attachmentReferences())
        assertEquals(empty, draft("""{"draftAttachments":[]}""").attachmentReferences())

        val valid =
            draft(
                """{
                    "draftAttachments":[
                        {"id":"f-2","url":"/files/second","filename":"second.pdf","contentType":"application/pdf","size":2048},
                        {"id":"f-1","url":"","filename":"empty.txt","contentType":"text/plain","size":0}
                    ]
                }""",
            )
        val expected =
            listOf(
                ChatAttachmentReference(
                    "f-2",
                    "second.pdf",
                    "application/pdf",
                    2048L,
                    "/files/second",
                ),
                ChatAttachmentReference("f-1", "empty.txt", "text/plain", 0L, ""),
            )
        assertEquals(expected, valid.attachmentReferences())
    }

    @Test
    fun attachmentReferencesRejectsMalformedContainersMissingExtraAndBadFieldTypes() {
        val validRow =
            """{"id":"f-1","url":"/files/a","filename":"a.txt","contentType":"text/plain","size":8}"""
        val malformed =
            listOf(
                """{"draftAttachments":{}}""",
                """{"draftAttachments":"files"}""",
                """{"draftAttachments":42}""",
                """{"draftAttachments":[null]}""",
                """{"draftAttachments":["not-an-object"]}""",
                """{"draftAttachments":[{"id":"f-1","url":"/a","filename":"a.txt","contentType":"text/plain"}]}""",
                """{"draftAttachments":[{"id":"f-1","url":"/a","filename":"a.txt","contentType":"text/plain","size":8,"extra":true}]}""",
                """{"draftAttachments":[{"id":"","url":"/a","filename":"a.txt","contentType":"text/plain","size":8}]}""",
                """{"draftAttachments":[{"id":null,"url":"/a","filename":"a.txt","contentType":"text/plain","size":8}]}""",
                """{"draftAttachments":[{"id":1,"url":"/a","filename":"a.txt","contentType":"text/plain","size":8}]}""",
                """{"draftAttachments":[{"id":"f-1","url":"/a","filename":"","contentType":"text/plain","size":8}]}""",
                """{"draftAttachments":[{"id":"f-1","url":"/a","filename":null,"contentType":"text/plain","size":8}]}""",
                """{"draftAttachments":[{"id":"f-1","url":"/a","filename":"a.txt","contentType":"","size":8}]}""",
                """{"draftAttachments":[{"id":"f-1","url":"/a","filename":"a.txt","contentType":1,"size":8}]}""",
                """{"draftAttachments":[{"id":"f-1","url":null,"filename":"a.txt","contentType":"text/plain","size":8}]}""",
                """{"draftAttachments":[{"id":"f-1","url":99,"filename":"a.txt","contentType":"text/plain","size":8}]}""",
                """{"draftAttachments":[{"id":"f-1","url":"/a","filename":"a.txt","contentType":"text/plain","size":"8"}]}""",
                """{"draftAttachments":[{"id":"f-1","url":"/a","filename":"a.txt","contentType":"text/plain","size":null}]}""",
                """{"draftAttachments":[{"id":"f-1","url":"/a","filename":"a.txt","contentType":"text/plain","size":8.5}]}""",
                """{"draftAttachments":[{"id":"f-1","url":"/a","filename":"a.txt","contentType":"text/plain","size":true}]}""",
                """{"draftAttachments":[$validRow,{"id":"f-2","url":"/b","filename":"b.txt","contentType":"text/plain","size":"bad"}]}""",
            )
        for (raw in malformed) {
            val diagnostic = "Expected malformed draftAttachments to be rejected: $raw"
            assertNull(diagnostic, draft(raw).attachmentReferences())
        }
    }

    @Test
    fun messagePartsHandlesMissingNullAndMalformedEnvelopes() {
        assertNull(draft("""{"draftAttachments":null}""").messageParts())
        assertEquals(emptyList<JsonObject>(), draft("""{"draftUserMessage":null}""").messageParts())

        val text = """{"type":"text","text":"Hello"}"""
        val malformed =
            listOf(
                """{"draftUserMessage":[]}""",
                """{"draftUserMessage":"Hello"}""",
                """{"draftUserMessage":1}""",
                """{"draftUserMessage":{"parts":[$text]}}""",
                """{"draftUserMessage":{"version":1}}""",
                """{"draftUserMessage":{"version":1,"parts":[$text],"extra":true}}""",
                """{"draftUserMessage":{"version":2,"parts":[$text]}}""",
                """{"draftUserMessage":{"version":"1","parts":[$text]}}""",
                """{"draftUserMessage":{"version":null,"parts":[$text]}}""",
                """{"draftUserMessage":{"version":1,"parts":null}}""",
                """{"draftUserMessage":{"version":1,"parts":{}}}""",
                """{"draftUserMessage":{"version":1,"parts":[]}}""",
                """{"draftUserMessage":{"version":1,"parts":[null]}}""",
                """{"draftUserMessage":{"version":1,"parts":["raw"]}}""",
                """{"draftUserMessage":{"version":1,"parts":[$text,42]}}""",
            )
        for (raw in malformed) {
            val diagnostic = "Expected malformed draftUserMessage to be rejected: $raw"
            assertNull(diagnostic, draft(raw).messageParts())
        }
    }

    @Test
    fun messagePartsRestoresTopLevelComputerMentionsAndPreservesProfileOrder() {
        val profiles =
            listOf(
                ComputerChromeProfile(secondProfileId, "Work"),
                ComputerChromeProfile(firstProfileId, "Work"),
            )
        val selection = Json.encodeToJsonElement(profiles)
        val plainSpan = """{"type":"text","text":"@Mac","remoteDeviceId":"$deviceId"}"""
        val profiledSpan =
            """{"type":"text","text":"@Studio","remoteDeviceId":"$deviceId","chromeProfiles":$selection}"""
        val plainText = """{"type":"text","text":"@NotAComputer"}"""
        val canonical = """{"type":"remote_device","deviceId":"$deviceId","nameSnapshot":"Mini"}"""

        val parts =
            checkNotNull(
                messageDraft("$plainSpan,$profiledSpan,$plainText,$canonical").messageParts(),
            )
        assertEquals(4, parts.size)

        val expectedPlain =
            parseObject("""{"type":"remote_device","deviceId":"$deviceId","nameSnapshot":"Mac"}""")
        assertEquals(expectedPlain, parts[0])
        assertFalse("chromeProfiles" in parts[0])
        assertEquals(ComputerReference(deviceId, "Mac"), parts[0].decodeComputerReference())

        val expectedProfiled =
            parseObject(
                """{"type":"remote_device","deviceId":"$deviceId","nameSnapshot":"Studio","chromeProfiles":$selection}""",
            )
        assertEquals(expectedProfiled, parts[1])
        assertEquals(
            ComputerReference(deviceId, "Studio", profiles),
            parts[1].decodeComputerReference(),
        )
        assertEquals(parseObject(plainText), parts[2])
        assertEquals(parseObject(canonical), parts[3])
    }

    @Test
    fun messagePartsRestoresComputerMentionsInsideQuotedNotesAndPreservesProfileOrder() {
        val profiles =
            listOf(
                ComputerChromeProfile(secondProfileId, "Personal"),
                ComputerChromeProfile(firstProfileId, "Work"),
            )
        val selection = Json.encodeToJsonElement(profiles)
        val plainSpan = """{"type":"text","text":"@Mac","remoteDeviceId":"$deviceId"}"""
        val profiledSpan =
            """{"type":"text","text":"@Studio","remoteDeviceId":"$deviceId","chromeProfiles":$selection}"""
        val feedback =
            """{"type":"feedback","quote":"Quoted line","source":{"type":"mail","id":"m-1","status":"draft"},"note":[{"type":"text","text":"Run on "},$plainSpan,{"type":"text","text":" then "},$profiledSpan]}"""
        val nonArrayNote = """{"type":"feedback","quote":"Keep","note":"not-an-array"}"""

        val parts = checkNotNull(messageDraft("$feedback,$nonArrayNote").messageParts())
        assertEquals(2, parts.size)

        val expectedFeedback =
            parseObject(
                """{"type":"feedback","quote":"Quoted line","source":{"type":"mail","id":"m-1","status":"draft"},"note":[{"type":"text","text":"Run on "},{"type":"remote_device","deviceId":"$deviceId","nameSnapshot":"Mac"},{"type":"text","text":" then "},{"type":"remote_device","deviceId":"$deviceId","nameSnapshot":"Studio","chromeProfiles":$selection}]}""",
            )
        assertEquals(expectedFeedback, parts[0])
        val note = parts[0]["note"] as JsonArray
        assertEquals(
            ComputerReference(deviceId, "Studio", profiles),
            (note[3] as JsonObject).decodeComputerReference(),
        )
        assertEquals(parseObject(nonArrayNote), parts[1])
    }

    @Test
    fun messagePartsRejectsMalformedComputerMentionsInBodyAndQuotedNotes() {
        val profiles = """[{"profileId":"$firstProfileId","name":"Work"}]"""
        val malformedSpans =
            listOf(
                """{"type":"text","text":"Mac","remoteDeviceId":"$deviceId"}""",
                """{"type":"text","text":"","remoteDeviceId":"$deviceId"}""",
                """{"type":"text","text":123,"remoteDeviceId":"$deviceId"}""",
                """{"type":"text","remoteDeviceId":"$deviceId"}""",
                """{"type":"text","text":"@Mac","remoteDeviceId":"$deviceId","extra":true}""",
                """{"type":"text","text":"@Mac","remoteDeviceId":"$deviceId","chromeProfiles":$profiles,"extra":true}""",
            )
        val prefix = """{"type":"text","text":"Before"}"""
        for (span in malformedSpans) {
            assertNull("body=$span", messageDraft("$prefix,$span").messageParts())
            val feedback = """{"type":"feedback","quote":"Q","note":[$prefix,$span]}"""
            assertNull("note=$span", messageDraft(feedback).messageParts())
        }
        assertNull(
            messageDraft("""{"type":"feedback","quote":"Q","note":[null]}""").messageParts(),
        )
        assertNull(
            messageDraft("""{"type":"feedback","quote":"Q","note":["raw"]}""").messageParts(),
        )
    }

    @Test
    fun draftPartAndWithDraftFilesPreserveAttachmentOrderAndExcludeVoice() {
        val fileA = ChatAttachmentReference("file-a", "a.txt", "text/plain", 10L, "/a")
        val fileB = ChatAttachmentReference("file-b", "b.pdf", "application/pdf", 20L, "/b")
        val fileC = ChatAttachmentReference("file-c", "c.png", "image/png", 30L, "/c")
        val clip = voiceReference(clipId)

        assertEquals(
            parseObject(
                """{"type":"file","fileId":"file-a","filenameSnapshot":"a.txt","contentType":"text/plain"}""",
            ),
            fileA.draftPart(),
        )

        val context = parseObject("""{"type":"additional_info","text":"Context"}""")
        val voice = voicePart(listOf(clip))
        val text = parseObject("""{"type":"text","text":"Hello"}""")
        val stale =
            parseObject(
                """{"type":"file","fileId":"stale","filenameSnapshot":"old.txt","contentType":"text/plain"}""",
            )
        val renamedB =
            parseObject(
                """{"type":"file","fileId":"file-b","filenameSnapshot":"other.pdf","contentType":"application/pdf"}""",
            )
        val extraFieldA =
            parseObject(
                """{"type":"file","fileId":"file-a","filenameSnapshot":"a.txt","contentType":"text/plain","extra":true}""",
            )

        val existing = listOf(context, voice, fileB.draftPart(), stale, text, fileA.draftPart())
        assertEquals(
            listOf(context, voice, fileB.draftPart(), text, fileA.draftPart(), fileC.draftPart()),
            existing.withDraftFiles(listOf(fileA, clip, fileB, fileC)),
        )

        val mismatched = listOf(voice, renamedB, extraFieldA, text)
        assertEquals(
            listOf(voice, text, fileA.draftPart(), fileB.draftPart()),
            mismatched.withDraftFiles(listOf(clip, fileA, fileB)),
        )

        assertEquals(listOf(context, voice, text), existing.withDraftFiles(listOf(clip)))
        assertEquals(listOf(context, voice, text), existing.withDraftFiles(emptyList()))
    }

    @Test
    fun withDraftFilesMatchesRepeatedFileOccurrencesIndependently() {
        val fileA = ChatAttachmentReference("file-a", "dup.txt", "text/plain", 10L, "/a")
        val fileB = ChatAttachmentReference("file-b", "other.txt", "text/plain", 12L, "/b")
        val clip = voiceReference(clipId)
        val firstText = parseObject("""{"type":"text","text":"First"}""")
        val secondText = parseObject("""{"type":"text","text":"Second"}""")
        val thirdText = parseObject("""{"type":"text","text":"Third"}""")

        val twoInline = listOf(firstText, fileA.draftPart(), secondText, fileA.draftPart())
        assertEquals(twoInline, twoInline.withDraftFiles(listOf(fileA, fileA)))

        val oneInline = listOf(firstText, fileA.draftPart(), secondText)
        assertEquals(
            listOf(firstText, fileA.draftPart(), secondText, fileB.draftPart(), fileA.draftPart()),
            oneInline.withDraftFiles(listOf(fileA, fileB, fileA)),
        )

        val extraInline =
            listOf(firstText, fileA.draftPart(), secondText, fileA.draftPart(), thirdText)
        assertEquals(
            listOf(firstText, fileA.draftPart(), secondText, thirdText),
            extraInline.withDraftFiles(listOf(fileA)),
        )

        val interleaved = listOf(fileB.draftPart(), secondText, fileA.draftPart())
        assertEquals(
            listOf(fileB.draftPart(), secondText, fileA.draftPart(), fileA.draftPart()),
            interleaved.withDraftFiles(listOf(fileA, clip, fileB, fileA)),
        )
    }
}
