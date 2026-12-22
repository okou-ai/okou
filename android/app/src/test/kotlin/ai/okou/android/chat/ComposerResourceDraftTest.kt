package ai.okou.android.chat

import ai.okou.android.api.generated.SaveThreadDraft
import ai.okou.android.api.generated.SaveWorkspaceDraft
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class ComposerResourceDraftTest {
    private val workspace = "44444444-4444-4444-8444-444444444444"
    private val id = "11111111-1111-4111-8111-111111111111"
    private val artifact = """{"type":"artifact","artifactId":"$id","titleSnapshot":"Report🚀"}"""
    private val file =
        """{"type":"workspace_file","workspaceId":"$workspace","path":"src/main.kt","entryKind":"file"}"""
    private val directory =
        """{"type":"workspace_file","workspaceId":"$workspace","path":"docs/设计 notes","entryKind":"directory"}"""
    private val skill =
        """{"type":"workspace_skill","workspaceId":"$workspace","path":"skills/review/SKILL.md","name":"review","scope":"personal"}"""
    private val deck =
        template(
            "presentation",
            """{"templateId":"deck","outputFormat":"pptx","colorSystemId":"ink","previewUrl":"https://example.org/cover"}""",
        )

    private fun template(kind: String, selection: String) =
        """{"type":"template","titleSnapshot":"Style","template":{"type":"$kind","selection":$selection}}"""

    private fun document(parts: String) =
        Json.parseToJsonElement(
                """{"draftUserMessage":{"version":1,"parts":[$parts]},"draftAttachments":null}""",
            )
            .jsonObject

    private fun JsonObject.restore(): EditableComposerDraft {
        val content = checkNotNull(editableContent())
        return EditableComposerDraft(
            text = content.text,
            mentions = content.mentions,
            feedbackBlocks = content.feedbackBlocks,
            textGaps = content.textGaps,
            attachments = content.restoreAttachments(emptyList()),
            leadingFileIds = content.leadingFileIds,
        )
    }

    @Test
    fun mixedReferencesStayBoundThroughEditsAndBothSaveAndSendContracts() {
        val refs =
            listOf(artifact, file, directory, skill, deck)
                .joinToString(""",{"type":"text","text":" "},""")
        val original = document(refs).restore()
        assertEquals("Report🚀 @src/main.kt @docs/设计 notes /review Style", original.text)
        val prefix = "看看 "
        val draft =
            original.editedText(
                prefix + original.text,
                original.mentions.afterTextEdit(0, 0, prefix.length),
            )
        val expected = document("""{"type":"text","text":"$prefix"},$refs""")
        val saved = draft.draftDocument()
        assertEquals(expected, saved)
        assertEquals(
            expected,
            Json.encodeToJsonElement(Json.decodeFromJsonElement<SaveWorkspaceDraft>(saved)),
        )
        assertEquals(
            expected,
            Json.encodeToJsonElement(Json.decodeFromJsonElement<SaveThreadDraft>(saved)),
        )
        assertEquals(
            expected["draftUserMessage"],
            Json.encodeToJsonElement(wireMessage(draft.sendMessageParts())),
        )
        assertEquals(
            "看看 Report🚀 @src/main.kt @docs/设计 notes /review Select Style presentation template",
            composerPromptText(draft.text, draft.mentions),
        )
    }

    @Test
    fun realtimeEditsLeaveFilesOnTheSameSideOfTheReferences() {
        val upload =
            """{"type":"file","fileId":"file-1","filenameSnapshot":"note","contentType":"text/plain"}"""
        val voice = """{"type":"voice","clips":[{"fileId":"$id"}]}"""
        val quote = """{"type":"feedback","quote":"Review","note":[$skill]}"""
        val edit = """{"type":"text","text":"!"}"""
        for (leading in listOf(true, false)) {
            fun snapshot(body: String): JsonObject {
                val parts = if (leading) "$upload,$body" else "$body,$upload"
                return Json.parseToJsonElement(
                        """{"draftUserMessage":{"version":1,"parts":[$voice,$parts]},
                        "draftAttachments":[{"id":"file-1","filename":"note","contentType":"text/plain","size":8,"url":"/artifacts/note"}]}""",
                    )
                    .jsonObject
            }
            val draft = snapshot(artifact).restore().copy(sync = JsonObject(emptyMap()))
            val edited = draft.editedText(draft.text + "!", draft.mentions)
            assertEquals(snapshot("$artifact,$edit"), edited.draftDocument())
            val quoted = snapshot("$artifact,$quote").restore().copy(sync = draft.sync)
            val note = quoted.feedbackBlocks.single()
            val updated =
                checkNotNull(
                    quoted.withEditedBlock(note.id, note.noteText + "!", note.noteMentions),
                )
            assertEquals(
                snapshot("$artifact," + quote.replace(skill, "$skill,$edit")),
                updated.draftDocument(),
            )
        }
    }

    @Test
    fun quoteNotesKeepScopedSkillAndTemplateAlongsideVoiceAndAnUploadedFile() {
        fun withNote(refs: String) =
            Json.parseToJsonElement(
                    """{
              "draftUserMessage":{"version":1,"parts":[
                {"type":"voice","clips":[{"fileId":"$id"}]},
                $file,
                {"type":"feedback","quote":"Review","note":[$refs]},
                ${skill.replace("personal", "workspace")},
                {"type":"file","fileId":"file-1","filenameSnapshot":"note","contentType":"text/plain"}
              ]},
              "draftAttachments":[{"id":"file-1","filename":"note","contentType":"text/plain","size":8,"url":"/artifacts/note"}]
            }""",
                )
                .jsonObject
        val original = withNote("$artifact,$directory,$skill,$deck")
        val draft = original.restore()
        assertEquals(listOf("@src/main.kt", "/review"), draft.textGaps.map { it.text })
        val block = draft.feedbackBlocks.single()
        assertEquals("Report🚀@docs/设计 notes/reviewStyle", block.noteText)
        assertEquals(4, block.noteMentions.size)
        assertEquals(original, draft.draftDocument())
        assertEquals(
            original["draftUserMessage"],
            Json.encodeToJsonElement(wireMessage(draft.sendMessageParts())),
        )
        val removed = block.noteMentions[2]
        val edited =
            checkNotNull(
                draft.withEditedBlock(
                    block.id,
                    block.noteText.removeRange(removed.start, removed.end),
                    block.noteMentions.afterTextEdit(removed.start, removed.end, 0),
                ),
            )
        assertEquals(
            withNote("$artifact,$directory,$deck"),
            edited.draftDocument(),
        )
    }

    @Test
    fun existingMentionTypesAndWhitespaceOnlyTitlesKeepTheirBindings() {
        val chat = """{"type":"chat_thread","threadId":"$id","titleSnapshot":"Planning"}"""
        val project = """{"type":"project","projectId":"$workspace","nameSnapshot":"Work"}"""
        val computer = """{"type":"remote_device","deviceId":"$id","nameSnapshot":"Mac"}"""
        val blankTitle = artifact.replace("Report🚀", " ")
        val mixed = document("$chat,$project,$computer,$blankTitle")
        assertEquals("@Planning@Work@Mac ", mixed.restore().text)
        assertEquals(mixed, mixed.restore().draftDocument())
        assertEquals(document(blankTitle), document(blankTitle).restore().draftDocument())
    }

    @Test
    fun deletingHandoffTextKeepsBoundWhitespaceTitlesAndHiddenContext() {
        val context = """{"type":"additional_info","text":"Suggestion context"}"""
        for (ref in listOf(artifact.replace("Report🚀", " "), deck.replace("Style", " "))) {
            val content =
                checkNotNull(
                    document("""$context,{"type":"text","text":"Try"},$ref""").structuredContent(),
                )
            val draft =
                EditableComposerDraft(
                    text = content.text,
                    mentions = content.mentions,
                    structuredParts = content.structuredParts,
                )
            val edited = draft.editedText(draft.text.drop(3), draft.mentions.afterTextEdit(0, 3, 0))
            val expected = document("$context,$ref")
            assertEquals(expected, edited.draftDocument())
            assertEquals(
                expected["draftUserMessage"],
                Json.encodeToJsonElement(wireMessage(edited.sendMessageParts())),
            )
            assertEquals(document(context), edited.editedText(" ").draftDocument())
        }
    }

    @Test
    fun deletingOneOfTwoIdenticalTitlesKeepsOnlyTheOtherCatalogId() {
        val other = artifact.replace(id, workspace)
        val draft = document("$artifact,$other").restore()
        val first = draft.mentions.first()
        val edited =
            draft.editedText(
                draft.text.drop(first.end),
                draft.mentions.afterTextEdit(0, first.end, 0),
            )
        assertEquals(document(other), edited.draftDocument())
        assertEquals(
            document("""{"type":"text","text":"Report🚀"}"""),
            edited.editedText(edited.text).draftDocument(),
        )
    }

    @Test
    fun templateOnlyDraftsKeepTheSelectionForEachActiveKind() {
        for (part in
            listOf(
                deck,
                template("custom", """{"userTemplateId":"$id"}"""),
                template("document", """{"documentTemplateId":"brief"}"""),
                template("website", """{"websiteTemplateId":"portfolio"}"""),
                template("workflow", """{"workflowTemplateId":"review"}"""),
                template("illustration", """{"illustrationStyleId":"ink"}"""),
            )) {
            val snapshot = document(part)
            val draft = snapshot.restore()
            assertTrue(draft.hasContent)
            assertEquals("Style", draft.text)
            assertEquals(snapshot, draft.draftDocument())
            assertEquals(
                snapshot["draftUserMessage"],
                Json.encodeToJsonElement(wireMessage(draft.sendMessageParts())),
            )
        }
    }

    @Test
    fun retiredSelectionsDisappearFromTheBodyAndNotesWithoutDroppingNeighbors() {
        val video = template("video", """{"stylePresetId":"avatar"}""")
        val intro = template("intro-video", "{}")
        val original =
            document("""$video,$artifact,{"type":"feedback","quote":"Q","note":[$intro,$deck]}""")
        assertEquals(
            document("""$artifact,{"type":"feedback","quote":"Q","note":[$deck]}"""),
            original.restore().draftDocument(),
        )
    }

    @Test
    fun invalidOrUnrecognizedPartsKeepTheEntireRemoteDraftProtected() {
        for (part in
            listOf(
                artifact.replace(id, "invalid"),
                artifact.replace("\"Report🚀\"", "1"),
                directory.replace("directory", "link"),
                skill.replace("personal", "unknown"),
                skill.replace("review", " "),
                template("document", """{"documentTemplateId":""}"""),
                template("custom", """{"userTemplateId":"wrong"}"""),
                template("future", "{}"),
                deck.replace("pptx", "pdf"),
                deck.replace("previewUrl", "future"),
                """{"type":"future"}""",
            )) {
            assertNull(part, document("$artifact,$part").editableContent())
            assertNull(
                part,
                document("""$file,{"type":"feedback","quote":"Q","note":[$deck,$part]}""")
                    .editableContent(),
            )
        }
    }
}
