package ai.okou.android.chat

import ai.okou.android.api.generated.SaveThreadDraft
import ai.okou.android.api.generated.SaveWorkspaceDraft
import androidx.compose.ui.text.TextRange
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        val draft = original.editedText(original.inlineContent.replaceRange(0, 0, prefix))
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
                    block.note.replaceRange(removed.start, removed.end, ""),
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
            val edited = draft.editedText(draft.inlineContent.replaceRange(0, 3, ""))
            val expected = document("$context,$ref")
            assertEquals(expected, edited.draftDocument())
            assertEquals(
                expected["draftUserMessage"],
                Json.encodeToJsonElement(wireMessage(edited.sendMessageParts())),
            )
            assertEquals(
                document(context),
                edited.editedText(ComposerInlineContent(" ")).draftDocument(),
            )
        }
    }

    @Test
    fun editingMatchingLabelsInAHandoffKeepsTheOtherReferenceOnItsSideOfTheQuote() {
        val context = """{"type":"additional_info","text":"Suggestion context"}"""
        val quote = """{"type":"feedback","quote":"Review","note":[$skill]}"""
        val other = artifact.replace(id, workspace)
        val original = document("$context,$artifact,$quote,$other")
        val draft =
            EditableComposerDraft().refreshed(checkNotNull(original.structuredContent()), null)
        val expected = listOf("$context,$quote,$other", "$context,$artifact,$quote")
        for ((index, item) in draft.mentions.withIndex()) {
            val selection = TextRange(item.start, item.end)
            val edited =
                draft.editedText(
                    draft.inlineContent.atSelection(selection).replaceSelection("").content,
                )
            val saved = edited.draftDocument()
            assertEquals(document(expected[index]), saved)
            val reopened = edited.refreshed(checkNotNull(saved.structuredContent()), null)
            assertEquals(
                saved["draftUserMessage"],
                Json.encodeToJsonElement(wireMessage(reopened.sendMessageParts())),
            )
        }
    }

    @Test
    fun replacingHandoffTextPreservesUnchangedRunsOnBothSidesOfAQuote() {
        val context = """{"type":"additional_info","text":"Suggestion context"}"""
        val quote = """{"type":"feedback","quote":"Review","note":[$skill]}"""
        fun snapshot(before: String, after: String) =
            document(
                """$context,{"type":"text","text":"$before"},$quote,{"type":"text","text":"$after"}""",
            )

        val original = snapshot("Step", " next")
        val draft =
            EditableComposerDraft().refreshed(checkNotNull(original.structuredContent()), null)
        val revised = draft.inlineContent.replaceRange(0, draft.text.length, "New step next")
        assertEquals(snapshot("New step", " next"), draft.editedText(revised).draftDocument())
        val extended = draft.inlineContent.replaceRange(0, "Step".length, "Step two")
        assertEquals(snapshot("Step two", " next"), draft.editedText(extended).draftDocument())
    }

    @Test
    fun deletingOneOfTwoIdenticalTitlesKeepsOnlyTheOtherCatalogId() {
        val other = artifact.replace(id, workspace)
        val draft = document("$artifact,$other").restore()
        val first = draft.mentions.first()
        val edited = draft.editedText(draft.inlineContent.replaceRange(0, first.end, ""))
        assertEquals(document(other), edited.draftDocument())
        assertEquals(
            document("""{"type":"text","text":"Report🚀"}"""),
            edited.editedText(ComposerInlineContent(edited.text)).draftDocument(),
        )
    }

    @Test
    fun removingEitherCopyOfAReferenceKeepsTheOtherOnItsSideOfTheText() {
        val middle = """{"type":"text","text":"与"}"""
        for (ref in listOf(artifact, file, directory, skill, deck)) {
            val draft = document("$ref,$middle,$ref").restore()
            val expected = listOf("$middle,$ref", "$ref,$middle")
            for ((index, item) in draft.mentions.withIndex()) {
                val edited =
                    draft.editedText(draft.inlineContent.replaceRange(item.start, item.end, ""))
                val saved = edited.draftDocument()
                assertEquals(document(expected[index]), saved)
                assertEquals(
                    saved["draftUserMessage"],
                    Json.encodeToJsonElement(wireMessage(saved.restore().sendMessageParts())),
                )
            }
        }
    }

    @Test
    fun workflowPrefillAndSendRequirePlainWhitespaceAroundTheCommand() {
        val command = textDraftPart("/review")
        val title = artifact.replace("Report🚀", " Report")
        val blank = deck.replace("Style", " ")
        for (parts in listOf("$command,$title", "$blank,$command")) {
            val draft = document(parts).restore()
            assertFalse(draft.inlineContent.startsWithCommand("/review"))
            assertTrue(sentWorkflowNames(wireMessage(draft.sendMessageParts())).isEmpty())
        }

        val separated = document("${textDraftPart(" /review ")},$title").restore()
        assertTrue(separated.inlineContent.startsWithCommand("/review"))
        assertEquals(setOf("review"), sentWorkflowNames(wireMessage(separated.sendMessageParts())))
    }

    @Test
    fun insertingAWorkflowAndDictatingInANoteKeepTheMatchingSkillBound() {
        fun note(text: String) =
            document(
                """$file,{"type":"feedback","quote":"Review","note":[{"type":"text","text":"$text"},$skill]},$deck""",
            )
        val draft = note("/re ").restore()
        val block = draft.feedbackBlocks.single()
        val command =
            block.note
                .atSelection(TextRange(3))
                .insertWorkflow("review", WorkflowToken(TextRange(0, 3), "re"))
        assertEquals("/review /review", command.content.text)
        assertEquals(TextRange(8), command.selection)
        val dictated = command.replaceSelection("再看 ")
        val edited = checkNotNull(draft.withEditedBlock(block.id, dictated.content))
        val expected = note("/review 再看 ")
        assertEquals(expected, edited.draftDocument())
        assertEquals(
            expected["draftUserMessage"],
            Json.encodeToJsonElement(wireMessage(edited.sendMessageParts())),
        )
    }

    @Test
    fun deletingAQuoteAndRecoveringARejectedSendPreserveNeighboringBindings() {
        val quote = """{"type":"feedback","quote":"Review","note":[$skill]}"""
        val rejected = document("$artifact,$quote,$directory").restore()
        val block = rejected.feedbackBlocks.single()
        val (plain, _) = checkNotNull(rejected.withRemovedFeedback(block.id, block.id))
        val recovered = plain.mergeRejectedWith(document("$skill,$deck").restore())
        val expected =
            document(
                """$artifact,{"type":"text","text":"\n"},$directory,{"type":"text","text":"\n\n"},$skill,$deck""",
            )
        assertEquals(expected, recovered.draftDocument())
        assertEquals(
            expected["draftUserMessage"],
            Json.encodeToJsonElement(wireMessage(recovered.sendMessageParts())),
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
        val video =
            template(
                "video",
                """{"stylePresetId":"avatar","voiceId":"old:1","avatarOptions":{"voiceId":"new-2","previewUrl":"https://example.org/设计 1"}}""",
            )
        val intro = template("intro-video", "{}")
        val original =
            document("""$video,$artifact,{"type":"feedback","quote":"Q","note":[$intro,$deck]}""")
        assertEquals(
            document("""$artifact,{"type":"feedback","quote":"Q","note":[$deck]}"""),
            original.restore().draftDocument(),
        )
    }

    @Test
    fun attachmentMetadataMustRoundTripAlongsideReferences() {
        fun snapshot(
            id: String = "f",
            name: String = "Notes",
            type: String = "text/plain",
            size: String = "8",
        ) =
            Json.parseToJsonElement(
                    """{"draftUserMessage":{"version":1,"parts":[$skill,
                    {"type":"file","fileId":"$id","filenameSnapshot":"$name","contentType":"$type"}]},
                    "draftAttachments":[
                    {"id":"$id","url":"/notes","filename":"$name","contentType":"$type","size":$size}]}""",
                )
                .jsonObject
        val valid = snapshot()
        assertEquals(valid, valid.restore().draftDocument())
        for (draft in
            listOf(
                snapshot(size = "\"8\""),
                snapshot(id = ""),
                snapshot(name = ""),
                snapshot(type = ""),
            )) {
            assertNull(draft.editableContent())
            assertNull(draft.structuredContent())
        }
    }

    @Test
    fun onlyNullRepresentsAnEmptyMessage() {
        assertEquals(plainDraftDocument(""), plainDraftDocument("").restore().draftDocument())
        val malformed = document("")
        assertNull(malformed.editableContent())
        assertNull(malformed.structuredContent())
    }

    @Test
    fun suggestionContextCannotHideMissingOrMismatchedUploads() {
        val context =
            Json.parseToJsonElement("""{"type":"additional_info","text":"Try"}""").jsonObject
        val upload = ChatAttachmentReference("f", "Notes", "text/plain", 8, "/notes")
        val parts = listOf(context, Json.parseToJsonElement(skill).jsonObject, upload.draftPart())
        val files = listOf(upload)
        assertNull(handoffDraftContent(parts + upload.draftPart(), files))
        assertNull(handoffDraftContent(parts, files + upload))
        assertNull(handoffDraftContent(parts, listOf(upload.copy(filename = "Other"))))
        assertNull(handoffDraftContent(parts, listOf(upload.copy(contentType = "text/html"))))
    }

    @Test
    fun invalidOrUnrecognizedPartsKeepTheEntireRemoteDraftProtected() {
        val context = """{"type":"additional_info","text":"Suggestion"}"""
        val invalidId = "11111111-1111-1111-1111-111111111111"
        val longName = "a".repeat(120) + "🚀"
        for (part in
            listOf(
                """{"type":"text","text":""}""",
                """{"type":"chat_thread","threadId":"$invalidId","titleSnapshot":"Room"}""",
                """{"type":"project","projectId":"$workspace","nameSnapshot":""}""",
                """{"type":"project","projectId":"$workspace","nameSnapshot":"$longName"}""",
                """{"type":"remote_device","deviceId":"$id","nameSnapshot":"$longName"}""",
                """{"type":"project","projectId":"$invalidId","nameSnapshot":"Project"}""",
                """{"type":"remote_device","deviceId":"$invalidId","nameSnapshot":"Mac"}""",
                artifact.replace(id, "invalid"),
                artifact.replace("\"Report🚀\"", "1"),
                directory.replace("directory", "link"),
                file.replace("src/main.kt", "f".repeat(4096) + "🚀"),
                skill.replace("skills/review/SKILL.md", "s".repeat(2048) + "🚀"),
                skill.replace("\"review\"", "\"$longName\""),
                skill.replace("personal", "unknown"),
                skill.replace("review", " "),
                template("document", """{"documentTemplateId":""}"""),
                template("custom", """{"userTemplateId":"wrong"}"""),
                template("future", "{}"),
                deck.replace("pptx", "pdf"),
                deck.replace("previewUrl", "future"),
                deck.replace("https://example.org/cover", "not a URL"),
                template("video", """{"stylePresetId":"avatar","voiceId":"bad voice"}"""),
                template("video", """{"stylePresetId":"avatar","avatarOptions":{"voiceId":"!"}}"""),
                template(
                    "video",
                    """{"stylePresetId":"avatar","avatarOptions":{"previewUrl":"relative"}}""",
                ),
                template("video", """{"stylePresetId":"avatar","titleSnapshot":" "}"""),
                """{"type":"future"}""",
            )) {
            val note = """{"type":"feedback","quote":"Q","note":[$deck,$part]}"""
            for (parts in listOf("$artifact,$part", "$file,$note")) {
                assertNull(part, document(parts).editableContent())
                assertNull(part, document(parts).structuredContent())
                assertNull(part, document("$context,$parts").structuredContent())
            }
        }
    }

    @Test
    fun malformedContextCannotBeHiddenInASuggestion() {
        val chat =
            """{"type":"chat_thread","threadId":"$id","titleSnapshot":"Chat","runId":"$workspace"}"""
        for (invalid in
            listOf(
                chat.replace(id, "bad"),
                chat.replace(workspace, "bad"),
                """{"type":"chat_fork","threadId":"$id","titleSnapshot":"Chat","runId":"$workspace","eventId":"bad"}""",
                """{"type":"additional_info","text":""}""",
                """{"type":"automation","workflowName":""}""",
                """{"type":"automation","workflowName":"Run","workflowId":"bad"}""",
                """{"type":"automation","workflowName":"Run","automationBrief":null}""",
                """{"type":"source","kind":"slack","href":null}""",
                """{"type":"source","kind":"slack","href":"relative"}""",
                """{"type":"source","kind":"slack","href":"not a URL"}""",
                """{"type":"source","kind":"slack","href":"https://"}""",
                """{"type":"source","kind":"mcp","clientId":" "}""",
                """{"type":"source","kind":"mcp","clientId":"id","clientName":null}""",
                """{"type":"source","kind":"mcp","clientId":"${"x".repeat(2049)}"}""",
                """{"type":"source","kind":"mcp","clientId":"id","clientName":" "}""",
                """{"type":"source","kind":"mcp","clientId":"id","clientName":"${"x".repeat(121)}"}""",
                """$chat,{"type":"source","kind":"slack"}""",
            )) {
            assertNull(invalid, document("$invalid,$artifact").structuredContent())
        }
    }

    @Test
    fun validExternalSourcesSurviveSuggestionSaveAndSend() {
        for (source in
            listOf(
                """{"type":"source","kind":"slack","href":"https://example.org/item"}""",
                """{"type":"source","kind":"mcp","clientId":"${"x".repeat(2048)}","clientName":"${"n".repeat(120)}"}""",
            )) {
            val original = document("$source,$skill")
            val draft =
                checkNotNull(EditableComposerDraft().prependSuggestion(original, null, null))
            assertEquals(original, draft.draftDocument())
            assertEquals(
                original["draftUserMessage"],
                Json.encodeToJsonElement(wireMessage(draft.sendMessageParts())),
            )
        }
    }

    @Test
    fun suggestionKeepsTheDestinationForkAsTheOnlySourceThroughSaveAndSend() {
        val fork =
            """{"type":"chat_fork","threadId":"$id","titleSnapshot":"Chat","runId":"$workspace","eventId":"$id"}"""
        val source = """{"type":"source","kind":"slack"}"""
        val lead = textDraftPart("Review")
        val context = buildJsonObject {
            put("type", "additional_info")
            put("text", "Suggested action source context: $source")
        }
        val expected = document("$context,$lead,${textDraftPart("\n\n")},$artifact,$fork")
        val updated =
            checkNotNull(
                DraftSyncSession()
                    .read(
                        EditableComposerDraft(),
                        document("$artifact,$fork"),
                        pendingEventId = null,
                        suggestion = document("$source,$lead"),
                    ),
            )
        assertEquals(expected, updated.draftDocument())
        assertEquals(
            expected["draftUserMessage"],
            Json.encodeToJsonElement(wireMessage(updated.sendMessageParts())),
        )
    }
}
