package ai.okou.android.chat

import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.HISTORY_RUN
import ai.okou.android.api.generated.CanonicalInteger1
import ai.okou.android.api.generated.ComposerDraft
import ai.okou.android.api.generated.SendRequestVariant1
import ai.okou.android.api.generated.SendRequestVariant1UserMessage
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant1
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant1Type
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant7
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant7Type
import ai.okou.android.foryou.ForYouCard
import ai.okou.android.foryou.ForYouDirectionTarget
import ai.okou.android.foryou.SuggestionContent
import ai.okou.android.historyEventWire
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class StructuredUserMessageTest {
    private val suggestionId = "a1111111-1111-4111-8111-111111111111"
    private val artifactId = "12345678-1234-4234-8234-123456789abc"
    private val projectId = "22222222-2222-4222-8222-222222222222"
    private val originRunId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"

    @Test
    fun suggestionContextMatchesOptimisticPreviewAndConfirmedHistory() {
        val rawQuote =
            "Issue #54434 diagnostic dump: ArtifactCatalogModel.readPreview lines 1283-1309."
        val title = "Fix image save permission recovery"
        val rationale = "Denied save permissions should stay denied after a 404."
        val note = "Fix this with Option A"
        val customDraft: ComposerDraft =
            Json.decodeFromString(
                """{"draftUserMessage":{"version":1,"parts":[{"type":"feedback","quote":${JsonPrimitive(rawQuote)},"note":[]}]},"draftAttachments":null}""",
            )
        val card =
            ForYouCard.Suggestion(
                id = suggestionId,
                content =
                    SuggestionContent(
                        title = title,
                        rationale = rationale,
                        options = emptyList(),
                        customOption = ForYouDirectionTarget(CHAT_PERSONAL, customDraft),
                    ),
                snapshot = null,
                contextVersion = "v1-digest",
            )
        val parts = card.customMessage(listOf(textDraftPart(note)), emptyList())
        val send =
            SendRequestVariant1(
                prompt = title,
                threadId = CHAT_PERSONAL,
                clientEventId = "event-1",
                chatThreadSortEventId = "sort-1",
                hasTextContent = true,
                userMessage = wireMessage(parts),
            )
        val preview =
            PendingText("event-1", CHAT_PERSONAL, null, send, TextStage.Sending)
                .preview(sending = true)
        val optimistic =
            conversationContent(
                    transcript = null,
                    output = RunOutputState(),
                    threadId = CHAT_PERSONAL,
                    previews = listOf(preview),
                    hiddenQueueInputs = emptySet(),
                )
                .messages
                .single()
                .message

        val confirmedEvent =
            event(
                """{"version":1,"parts":${JsonArray(parts)}}""",
            )
        val confirmed = message(confirmedEvent)

        assertEquals(confirmed.blocks, optimistic.blocks)
        val pending = PendingText("event-1", CHAT_PERSONAL, null, send, TextStage.Sending)
        assertSame(pending.preview(sending = true).blocks, pending.preview(sending = false).blocks)
        val roundTripped =
            Json.decodeFromString(
                PendingText.serializer(),
                Json.encodeToString(PendingText.serializer(), pending),
            )
        assertEquals(confirmed.blocks, roundTripped.preview(sending = true).blocks)
        val block = confirmed.blocks.single()
        assertEquals(HistoryBlockKind.Feedback, block.kind)
        val feedback = checkNotNull(block.feedback)
        assertEquals(HistoryFeedbackSource.Suggestion(suggestionId), feedback.source)
        assertEquals(rawQuote, feedback.quote)
        assertEquals(title, feedback.suggestionTitle)
        assertEquals(rationale, feedback.suggestionRationale)
        assertEquals("$title\n$rationale", feedback.displayQuote)
        assertNull(feedback.forwardedChatTitle)
        assertEquals(listOf(HistoryBlock(HistoryBlockKind.Text, note)), feedback.note)
    }

    @Test
    fun plainTextPendingPreviewSkipsStructuredSerializationOverhead() {
        val send =
            SendRequestVariant1(
                prompt = "Plain hello",
                threadId = CHAT_PERSONAL,
                clientEventId = "plain-1",
                chatThreadSortEventId = "sort-plain",
                hasTextContent = true,
                userMessage =
                    SendRequestVariant1UserMessage(
                        CanonicalInteger1,
                        listOf(
                            SendRequestVariant1UserMessagePartsItemVariant1(
                                SendRequestVariant1UserMessagePartsItemVariant1Type.TEXT,
                                "Plain hello",
                            ),
                        ),
                    ),
            )
        val preview =
            PendingText("plain-1", CHAT_PERSONAL, null, send, TextStage.Sending)
                .preview(sending = true)
        assertNull(preview.blocks)
        assertEquals("Plain hello", preview.text)
    }

    @Test
    fun invalidOrNonAdjacentSuggestionContextFallsBackToRawQuote() {
        val validContext =
            suggestionContextPart(
                title = "Card title",
                rationale = "Card rationale",
            )
        val nonAdjacent =
            message(
                eventParts(
                    validContext,
                    """{"type":"text","text":"Intervening text"}""",
                    """{"type":"feedback","quote":"Raw background","note":[{"type":"text","text":"User note"}]}""",
                ),
            )
        val nonAdjacentFeedback = checkNotNull(nonAdjacent.blocks.last().feedback)
        assertEquals(HistoryFeedbackSource.Reply, nonAdjacentFeedback.source)
        assertEquals("Raw background", nonAdjacentFeedback.displayQuote)
        assertNull(nonAdjacentFeedback.suggestionTitle)

        val invalidContexts =
            listOf(
                suggestionContextPart(optionId = "preset"),
                suggestionContextPart(suggestionId = "not-a-uuid"),
                suggestionContextPart(title = ""),
                suggestionContextPart(title = "a".repeat(121)),
                suggestionContextPart(rationale = "b".repeat(201)),
                suggestionContextPart(extraField = true),
                suggestionContextPart(attachmentIds = """[""]"""),
                """{"type":"additional_info","text":"Okou suggestion context v1:\nnot-json"}""",
            )
        for (invalid in invalidContexts) {
            val projected =
                message(
                    eventParts(
                        invalid,
                        """{"type":"feedback","quote":"Verbatim fallback","note":[]}""",
                    ),
                )
            val feedback = checkNotNull(projected.blocks.single().feedback)
            assertEquals(HistoryFeedbackSource.Reply, feedback.source)
            assertEquals("Verbatim fallback", feedback.displayQuote)
        }

        val blankRationale =
            message(
                eventParts(
                    suggestionContextPart(title = "Title only", rationale = "   "),
                    """{"type":"feedback","quote":"Raw background","note":[]}""",
                ),
            )
        assertEquals(
            "Title only",
            checkNotNull(blankRationale.blocks.single().feedback).displayQuote,
        )
    }

    @Test
    fun workspaceLabelsMatchPublicTextForReferencesOnlyAndMixedFeedback() {
        val file =
            """{"type":"workspace_file","workspaceId":"$projectId","path":"Docs/计划 [v1].md","entryKind":"file"}"""
        val directory =
            """{"type":"workspace_file","workspaceId":"$projectId","path":"Docs/","entryKind":"directory"}"""
        val skill =
            """{"type":"workspace_skill","workspaceId":"$projectId","path":"private/SKILL.md","name":"\ufeff review ","scope":"personal"}"""
        for ((part, label) in
            listOf(file to "@Docs/计划 [v1].md", directory to "@Docs/", skill to "/review")) {
            val prompt = message(eventParts(part))
            assertEquals(label, prompt.blocks.userSummaryText())
            assertNull(prompt.blocks.single().attachment)
            assertTrue(prompt.visibleInConversation())
            assertTrue(
                prompt.eligibleForConversationShare(
                    HistoryTranscript(listOf(prompt), HistoryExecution.Completed, 0),
                ),
            )
        }
        val inline =
            """{"type":"text","text":"Read "},$file,{"type":"text","text":" in "},$directory,{"type":"text","text":" with "},$skill,{"type":"text","text":"."}"""
        val fork =
            """{"type":"chat_fork","threadId":"$CHAT_IN_PROJECT","runId":"$originRunId","titleSnapshot":"Private source","eventId":"$projectId"}"""
        val event =
            eventParts(
                fork,
                """{"type":"additional_info","text":"Hidden context"}""",
                """{"type":"model","selectedModel":"hidden"}""",
                inline,
                """{"type":"feedback","quote":"Quote","note":[$inline]}""",
                """{"type":"file","fileId":"f1","filenameSnapshot":"brief.pdf","contentType":"application/pdf"}""",
            )
        val mixed = message(event)
        val expected = "Read @Docs/计划 [v1].md in @Docs/ with /review."
        assertEquals(
            ConversationLink.Chat(CHAT_IN_PROJECT, MessageLinkAnchor(projectId, false)),
            mixed.trigger?.origin?.destination(),
        )
        assertEquals("$expected\nQuote\n$expected\nbrief.pdf", mixed.blocks.userSummaryText())
        assertFalse(mixed.hasIncompleteSharePreview())
        assertEquals(event.archiveJson(), HistoryEvent.decode(event.archiveJson()).archiveJson())

        val invalid = message(eventParts(fork.replace(projectId, "invalid"), inline))
        assertNull(invalid.trigger)
        assertEquals(expected, invalid.blocks.userSummaryText())
        assertTrue(invalid.hasIncompleteSharePreview())
    }

    @Test
    fun workspaceAndSuggestionLimitsCountSupplementaryCharactersOnce() {
        val path = "x".repeat(4095) + "🚀"
        val skillPath = "s".repeat(2047) + "🚀"
        val name = "a".repeat(119) + "🚀"
        val rationale = "b".repeat(199) + "🚀"
        val file =
            """{"type":"workspace_file","workspaceId":"$projectId","path":"$path","entryKind":"file"}"""
        val skill =
            """{"type":"workspace_skill","workspaceId":"$projectId","path":"$skillPath","name":" $name ","scope":"personal"}"""
        val feedback = """{"type":"feedback","quote":"Original","note":[$skill]}"""
        val context = suggestionContextPart(title = name, rationale = rationale)
        val valid = message(eventParts(file, context, feedback))
        assertEquals("@$path\n$name\n$rationale\n/$name", valid.blocks.userSummaryText())
        assertFalse(valid.hasIncompleteSharePreview())

        for (part in
            listOf(
                file.replace(path, "${path}x"),
                feedback.replace(skillPath, "${skillPath}x"),
                feedback.replace(name, "${name}x"),
            )) {
            assertTrue(message(eventParts(part)).hasIncompleteSharePreview())
        }
        for (invalid in
            listOf(
                suggestionContextPart(title = "${name}x"),
                suggestionContextPart(rationale = "${rationale}x"),
            )) {
            val quote = message(eventParts(invalid, feedback))
            assertEquals("Original\n/$name", quote.blocks.userSummaryText())
        }
    }

    @Test
    fun shareKeepsWorkspaceLabelsLiteralAcrossPartsAndInNotes() {
        val path = "Reports/artifacts/ab12cd34ef.pdf"
        val file =
            """{"type":"workspace_file","workspaceId":"$projectId","path":"$path","entryKind":"file"}"""
        val directory =
            """{"type":"workspace_file","workspaceId":"$projectId","path":"Reports/artifacts","entryKind":"directory"}"""
        val suffix = """{"type":"text","text":"/ab12cd34ef.pdf"}"""
        val skill =
            """{"type":"workspace_skill","workspaceId":"$projectId","path":"private/SKILL.md","name":"ab12cd34ef.pdf","scope":"workspace"}"""
        for (parts in
            listOf(
                file,
                "$directory,$suffix",
                """{"type":"text","text":"@Reports/artifacts"},$skill""",
            )) {
            val prompt = message(eventParts(parts))
            assertEquals("@$path", prompt.blocks.userSummaryText())
            assertFalse(parts, prompt.hasIncompleteSharePreview())
            val note =
                message(eventParts("""{"type":"feedback","quote":"Quote","note":[$parts]}"""))
            assertEquals("Quote\n@$path", note.blocks.userSummaryText())
            assertFalse(parts, note.hasIncompleteSharePreview())
        }

        val attachment =
            """{"type":"file","fileId":"f1","filenameSnapshot":"brief.pdf","contentType":"application/pdf"}"""
        val prompt = message(eventParts(directory, attachment, suffix))
        assertEquals("@$path\nbrief.pdf", prompt.blocks.userSummaryText())
        assertFalse(prompt.hasIncompleteSharePreview())
    }

    @Test
    fun shareKeepsSkillsNextToLinksVisibleInPromptsAndNotes() {
        val upload = "https://api.example.test/api/web/file-url?file_id=$artifactId"
        val skill =
            """{"type":"workspace_skill","workspaceId":"$projectId","path":"private/SKILL.md","name":"review","scope":"personal"}"""
        for (prefix in listOf("$upload#", "$upload&filename=", "/artifacts/ab12cd34ef.pdf ")) {
            val text = """{"type":"text","text":"$prefix"}"""
            val prompt = message(eventParts(text, skill))
            assertEquals("$prefix/review", prompt.blocks.userSummaryText())
            assertFalse(prefix, prompt.hasIncompleteSharePreview())
            val note =
                message(eventParts("""{"type":"feedback","quote":"Quote","note":[$text,$skill]}"""))
            assertEquals("Quote\n$prefix/review", note.blocks.userSummaryText())
            assertFalse(prefix, note.hasIncompleteSharePreview())
        }
    }

    @Test
    fun shareChecksManagedLinksInsideEachBracketedTitleIndependently() {
        val storage = "https://account.r2.cloudflarestorage.com"
        val path = "/bucket/private-artifacts/$artifactId/brief.pdf"
        val file =
            """{"type":"workspace_file","workspaceId":"$projectId","path":"Reports/artifacts/ab12cd34ef.pdf","entryKind":"file"}"""
        val skill =
            """{"type":"workspace_skill","workspaceId":"$projectId","path":"private/SKILL.md","name":"review","scope":"workspace"}"""
        for ((title, warning) in
            listOf(
                "Reports/artifacts/ab12cd34ef.pdf" to true,
                "https://api.example.test/api/web/./file-url?file_id=$artifactId" to true,
                "$storage$path" to true,
                "$storage:443$path" to true,
                "$storage:0$path" to true,
                "https:///account.R2.cloudflarestorage.com:000$path" to true,
                "$storage:65536$path" to false,
                "https://example.org:0/?next=$storage:0" to false,
                "https://example.org:0/api/web/file-url?file_id=$artifactId" to false,
                "https://example.org/docs" to false,
                "https://example.org/browse?next=/artifacts/info#" to false,
                "Reports/artifacts" to false,
            )) {
            val project = """{"type":"project","projectId":"$projectId","nameSnapshot":"$title"}"""
            val parts = "$file,$project,$skill"
            assertEquals(title, warning, message(eventParts(parts)).hasIncompleteSharePreview())
            val note = """{"type":"feedback","quote":"Quote","note":[$parts]}"""
            assertEquals(title, warning, message(eventParts(note)).hasIncompleteSharePreview())
        }
    }

    @Test
    fun shareChecksWholeUrlsAndAdjacentLinksInPublicTitles() {
        val uploadPath = "/api/web/file-url?file_id=$artifactId"
        val upload = "HTTPS://api.okou.ai$uploadPath"
        val path = "/artifacts/ab12cd34ef.pdf"
        val external = "https://example.org/docs(v2)$path"
        for ((title, warning) in
            listOf(
                upload to true,
                "HTTPS://example.org/browse?next=/artifacts/info#" to false,
                external to false,
                "hTtP://example.org$path" to false,
                "hTtPs://app.okou.ai$path" to true,
                "https://example.org/files[1](v2)-draft$path" to false,
                // Only the Markdown target check folds long s (U+017F) to s.
                "https://example.org/docs[report](http\u017F://example.org)v1$path" to true,
                "https://example.org/docs[report](v2)v1$path" to false,
                "http\u017F://example.org$path" to true,
                "https://example.org/O'Reilly$path" to false,
                "https://example.org/docs)二$path" to false,
                "https://example.org/docs)𠀀$path" to false,
                "https://example.org/docs]𠀀$path" to false,
                "https://example.org/docs)𝟚$path" to false,
                "https://example.org/docs]𝟚$path" to false,
                "https://api.okou.ai/docs)𠀀/..$uploadPath" to true,
                "https://api.okou.ai/docs]𠀀/..$uploadPath" to true,
                "https://api.okou.ai/docs)𝟚/..$uploadPath" to true,
                "https://api.okou.ai/docs]𝟚/..$uploadPath" to true,
                "https://example.org/docs)𠀀$path[report]($path)" to true,
                "https://example.org/docs]𠀀$path[report]($path)" to true,
                "https://example.org/docs)𝟚/info[report]($path)" to true,
                "https://example.org/docs]𝟚/info[report]($path)" to true,
                // Letters added in Unicode 15.1 and 16 can be unassigned on the device.
                "https://api.okou.ai/docs]\uD87A\uDFF0/..$uploadPath" to true,
                "https://api.okou.ai/docs)\u1C89/..$uploadPath" to true,
                "'https://api.okou.ai/docs'\u1C89/..$uploadPath" to true,
                "https://api.okou.ai/files[1](v2)\u1C89/..$uploadPath" to true,
                // The new symbol ends the first URL. The new letter continues the second.
                "https://example.org/)\u2427https://api.okou.ai/docs)\u1C89/..$uploadPath" to true,
                "https://example.org/)\u2427https://example.org/docs)\u1C89/info" to false,
                "https://example.org/docs)\u1C89/info" to false,
                "https://api.okou.ai/docs)😀/..$uploadPath" to false,
                "https://example.org/docs]𝟚/info" to false,
                "[docs](https://example.org/files(v2(draft))$path)" to false,
                "[docs](https://example.org/v2\\)$path)" to false,
                "$external[report]($path)" to true,
                "https://example.org[View file]($upload)" to true,
                "['https://example.org/?q=','$path']" to true,
            )) {
            val project =
                """{"type":"project","projectId":"$projectId","nameSnapshot":${JsonPrimitive(title)}}"""
            val prompt = message(eventParts(project))
            assertEquals(title, prompt.blocks.userSummaryText())
            assertEquals(title, warning, prompt.hasIncompleteSharePreview())
            val note =
                message(eventParts("""{"type":"feedback","quote":"Quote","note":[$project]}"""))
            assertEquals("Quote\n$title", note.blocks.userSummaryText())
            assertEquals(title, warning, note.hasIncompleteSharePreview())
        }
    }

    @Test
    fun shareFollowsLinksFromTitleIntoAdjacentTextOnly() {
        val path = "/artifacts/ab12cd34ef.pdf"
        val app = "https://app.okou.ai/docs"
        val label = "https://example.org/docs(v2)[$path"
        val file =
            """{"type":"file","fileId":"$artifactId","filenameSnapshot":"brief.pdf","contentType":"application/pdf"}"""
        for ((title, suffix, warning) in
            listOf(
                Triple(app, "/..$path", true),
                Triple(app, " /..$path", false),
                Triple(app, "($path)", false),
                Triple(label, "(notes)", true),
                Triple(label, " (notes)", false),
            )) {
            val project =
                """{"type":"project","projectId":"$projectId","nameSnapshot":${JsonPrimitive(title)}}"""
            val text = """{"type":"text","text":${JsonPrimitive(suffix)}}"""
            val note = """{"type":"feedback","quote":"Quote","note":[$project,$text]}"""
            assertEquals(
                suffix,
                warning,
                message(eventParts(project, text)).hasIncompleteSharePreview(),
            )
            assertEquals(
                suffix,
                warning,
                message(eventParts(project, file, text)).hasIncompleteSharePreview(),
            )
            assertEquals(suffix, warning, message(eventParts(note)).hasIncompleteSharePreview())
        }
    }

    @Test
    fun shareReusesTheFirstSelectedFilenameForEachPhysicalAttachment() {
        val original =
            """{"type":"file","fileId":"original","filenameSnapshot":".photo","contentType":"image/jpeg","annotatedFileId":"marked"}"""
        val later =
            """{"type":"file","fileId":"marked","filenameSnapshot":"updated.png","contentType":"image/png"}"""
        val first = message(eventParts(original, id = "first", seq = 1))
        val second = message(eventParts(later, id = "second", seq = 2))
        assertEquals(".photo", first.blocks.userSummaryText())
        val rows = listOf(ConversationMessage(second), ConversationMessage(first))
        val both = rows.sharedAttachmentNames()
        assertEquals(".photo.annotated.png", second.blocks.single().sharedFilename(both))
        val single = rows.take(1).sharedAttachmentNames()
        assertEquals("updated.png", second.blocks.single().sharedFilename(single))
        val malformed = message(eventParts(original.replace("\"marked\"", "123")))
        assertTrue(malformed.hasIncompleteSharePreview())
    }

    @Test
    fun partialPreviewsFlagUnsupportedBodyAndNotePartsWithoutExposingTheirFields() {
        val file =
            """{"type":"workspace_file","workspaceId":"$projectId","path":"hidden","entryKind":"file"}"""
        val skill =
            """{"type":"workspace_skill","workspaceId":"$projectId","path":"hidden","name":"review","scope":"workspace"}"""
        val text = """{"type":"text","text":"Visible"}"""
        for (part in
            listOf(
                file.replace(projectId, "bad-id"),
                file.replace(projectId, "FFFFFFFF-FFFF-FFFF-FFFF-FFFFFFFFFFFF"),
                file.replace("hidden", ""),
                file.replace("\"file\"", "\"link\""),
                skill.replace("\"review\"", "42"),
                skill.replace("review", "  "),
                skill.replace("review", "\uFEFF"),
                skill.replace("\"workspace\"", "\"unknown\""),
                """{"type":"future","secret":"hidden"}""",
            )) {
            val prompt = message(eventParts(text, part))
            assertTrue(part, prompt.hasIncompleteSharePreview())
            assertEquals("Visible", prompt.blocks.userSummaryText())
            val note =
                message(eventParts("""{"type":"feedback","quote":"Quote","note":[$part,$text]}"""))
            assertTrue(part, note.hasIncompleteSharePreview())
            assertEquals("Quote\nVisible", note.blocks.userSummaryText())
        }
        val automation = """{"type":"automation","workflowName":"Review"}"""
        assertTrue(
            message(
                    eventParts(
                        automation,
                        text,
                        """{"type":"future"}""",
                        type = "input.automation",
                    ),
                )
                .hasIncompleteSharePreview(),
        )
        val trigger =
            message(
                eventParts(
                    automation,
                    file,
                    """{"type":"text","text":" "}""",
                    skill,
                    type = "input.automation",
                ),
            )
        assertEquals("@hidden /review", trigger.blocks.userSummaryText())
        assertFalse(trigger.hasIncompleteSharePreview())
    }

    @Test
    fun feedbackNoteProjectsSupportedPartsAndFlagsUnknownContent() {
        val feedback =
            """
            {
              "type": "feedback",
              "quote": "Original line",
              "source": {"type": "artifact", "fileId": "file-1", "filenameSnapshot": "spec.md", "artifactId": "$artifactId"},
              "note": [
                {"type": "text", "text": "Update "},
                {"type": "artifact", "artifactId": "$artifactId", "titleSnapshot": "Report"},
                {"type": "text", "text": " for "},
                {"type": "project", "projectId": "$projectId", "nameSnapshot": "Launch"},
                {"type": "text", "text": " using "},
                {"type": "chat_thread", "threadId": "$CHAT_IN_PROJECT", "titleSnapshot": "Notes"},
                {"type": "text", "text": " and "},
                {"type": "template", "titleSnapshot": "Brief", "template": {"type": "document", "selection": {"slug": "brief"}}},
                {"type": "future_note", "payload": {"keep": true}}
              ]
            }
            """
                .trimIndent()
        val voice = """{"type":"voice","clips":[{"fileId":"$projectId"}]}"""
        val event = eventParts(feedback, voice)
        val projected = message(event)
        assertEquals(listOf(projectId), projected.blocks.last().voiceClipIds)
        assertEquals(
            listOf(HistoryBlockKind.Feedback, HistoryBlockKind.Voice),
            projected.blocks.map { it.kind },
        )
        val fb = checkNotNull(projected.blocks.first().feedback)
        assertEquals(
            HistoryFeedbackSource.Artifact("file-1", "spec.md", artifactId),
            fb.source,
        )
        assertEquals(
            listOf(
                HistoryBlockKind.Text,
                HistoryBlockKind.Reference,
                HistoryBlockKind.Text,
                HistoryBlockKind.Reference,
                HistoryBlockKind.Text,
                HistoryBlockKind.Reference,
                HistoryBlockKind.Text,
                HistoryBlockKind.Reference,
                HistoryBlockKind.Unsupported,
            ),
            fb.note.map { it.kind },
        )
        assertTrue(
            fb.note
                .filter { it.kind == HistoryBlockKind.Reference }
                .all {
                    it.inlineReference == HistoryInlineReference.Title
                },
        )
        assertEquals(
            "Original line\nUpdate Report for Launch using Notes and Brief",
            projected.blocks.userSummaryText(),
        )
        assertEquals(event.archiveJson(), HistoryEvent.decode(event.archiveJson()).archiveJson())
    }

    @Test
    fun forwardedChatTitleAppliesToNonArtifactFeedbackWithoutMergingDistinctSources() {
        val origin =
            """{"type":"chat_thread","threadId":"$CHAT_IN_PROJECT","runId":"$originRunId","titleSnapshot":"Release review"}"""
        val replyFeedback = """{"type":"feedback","quote":"From chat","note":[]}"""
        val mailFeedback =
            """{"type":"feedback","quote":"From mail","source":{"type":"mail","id":"m-1","status":"draft"},"note":[]}"""
        val artifactFeedback =
            """{"type":"feedback","quote":"From doc","source":{"type":"artifact","fileId":"f-1","filenameSnapshot":"plan.md"},"note":[]}"""
        val projected = message(eventParts(origin, replyFeedback, mailFeedback, artifactFeedback))
        val items = projected.blocks.map { checkNotNull(it.feedback) }
        assertEquals(3, items.size)
        assertEquals(HistoryFeedbackSource.Reply, items[0].source)
        assertEquals("Release review", items[0].forwardedChatTitle)
        assertEquals(
            HistoryFeedbackSource.Mail("m-1", HistoryFeedbackSource.Mail.MailStatus.Draft),
            items[1].source,
        )
        assertEquals("Release review", items[1].forwardedChatTitle)
        assertEquals(HistoryFeedbackSource.Artifact("f-1", "plan.md"), items[2].source)
        assertNull(items[2].forwardedChatTitle)
    }

    @Test
    fun automationWithFeedbackDoesNotSubstituteBriefOrForceSingleLine() {
        val automation =
            """{"type":"automation","workflowName":"Review","automationBrief":"Fallback brief"}"""
        val feedback =
            """{"type":"feedback","quote":"Quoted trigger","note":[{"type":"text","text":"Check this"}]}"""
        val event = eventParts(automation, feedback, type = "input.automation")
        val projected = message(event)
        assertEquals(listOf(HistoryBlockKind.Feedback), projected.blocks.map { it.kind })
        assertFalse(checkNotNull(projected.trigger).singleLine)
    }

    @Test
    fun findAndQueueCoverSuggestionSummariesFeedbackNotesAndInlineReferences() = runTest {
        val suggestionEvent =
            eventParts(
                suggestionContextPart(
                    title = "Fix save permission",
                    rationale = "Avoid restoring denied access.",
                ),
                """{"type":"feedback","quote":"Verbose internal stack trace","note":[{"type":"text","text":"Apply "},{"type":"artifact","artifactId":"$artifactId","titleSnapshot":"Design Spec"}]}""",
                seq = 1,
            )
        val inlineEvent =
            eventParts(
                """{"type":"text","text":"Compare "}""",
                """{"type":"project","projectId":"$projectId","nameSnapshot":"Android Core"}""",
                """{"type":"text","text":" rollout"}""",
                id = "77777777-7777-4777-8777-777777777777",
                seq = 2,
            )
        val legacyRefOnly =
            eventParts(
                """{"type":"annotation"}""",
                id = "88888888-8888-4888-8888-888888888888",
                seq = 3,
            )
        val rows = listOf(suggestionEvent, inlineEvent, legacyRefOnly)
        val transcript =
            projectHistory(
                HistoryCheckpoint(
                    CHAT_PERSONAL,
                    rows,
                    HistoryCursor(legacyRefOnly.id, legacyRefOnly.seqId),
                ),
            )

        assertEquals(
            "Fix save permission\nAvoid restoring denied access.\nApply Design Spec",
            transcript.messages[0].blocks.userSummaryText(),
        )
        assertEquals(
            "Compare Android Core rollout",
            transcript.messages[1].blocks.userSummaryText(),
        )

        val browse =
            conversationFindResults(
                transcript.messages,
                rows,
                false,
                emptyMap(),
                "",
            )
        assertEquals(
            listOf(legacyRefOnly.id, inlineEvent.id, suggestionEvent.id),
            browse.map { it.id },
        )
        assertEquals("", browse[0].text)
        assertFalse(browse[0].attachmentOnly)
        assertEquals("Compare Android Core rollout", browse[1].text)
        assertEquals(
            "Fix save permission Avoid restoring denied access. Apply Design Spec",
            browse[2].text,
        )

        val noteHit =
            conversationFindResults(
                    transcript.messages,
                    rows,
                    false,
                    emptyMap(),
                    "Design Spec",
                )
                .single()
        assertEquals(suggestionEvent.id, noteHit.id)
        assertEquals("Design Spec", noteHit.text.substring(noteHit.match, noteHit.matchEnd))

        val titleHit =
            conversationFindResults(
                    transcript.messages,
                    rows,
                    false,
                    emptyMap(),
                    "Fix save permission",
                )
                .single()
        assertEquals(suggestionEvent.id, titleHit.id)

        val rawQuoteMiss =
            conversationFindResults(
                transcript.messages,
                rows,
                false,
                emptyMap(),
                "Verbose internal stack trace",
            )
        assertTrue(rawQuoteMiss.isEmpty())

        val inlineHit =
            conversationFindResults(
                    transcript.messages,
                    rows,
                    false,
                    emptyMap(),
                    "Android Core",
                )
                .single()
        assertEquals(inlineEvent.id, inlineHit.id)
        assertEquals("Android Core", inlineHit.text.substring(inlineHit.match, inlineHit.matchEnd))
    }

    @Test
    fun interveningAttachmentsDoNotSplitInlineSummaryOrFindPassages() = runTest {
        val mixed =
            eventParts(
                """{"type":"text","text":"See "}""",
                """{"type":"file","fileId":"f-1","filenameSnapshot":"diagram.png","contentType":"image/png"}""",
                """{"type":"artifact","artifactId":"$artifactId","titleSnapshot":"Architecture"}""",
            )
        val projected = message(mixed)
        assertEquals("See Architecture\ndiagram.png", projected.blocks.userSummaryText())
        val hit =
            conversationFindResults(
                    listOf(projected),
                    listOf(mixed),
                    false,
                    emptyMap(),
                    "See Architecture",
                )
                .single()
        assertEquals(mixed.id, hit.id)
        assertEquals("See Architecture", hit.text)
    }

    @Test
    fun malformedFeedbackAndMalformedNoteItemsRemainUnsupported() {
        val malformedTopLevel =
            listOf(
                """{"type":"feedback","quote":"","note":[]}""",
                """{"type":"feedback","quote":42,"note":[]}""",
                """{"type":"feedback","quote":"Valid quote"}""",
                """{"type":"feedback","quote":"Valid quote","note":"not-an-array"}""",
                """{"type":"feedback","quote":"Valid quote","source":123,"note":[]}""",
                """{"type":"feedback","quote":"Valid quote","source":{"type":"future_source"},"note":[]}""",
                """{"type":"feedback","quote":"Valid quote","source":{"type":"mail","id":"m-1","status":"unknown"},"note":[]}""",
                """{"type":"feedback","quote":"Valid quote","source":{"type":"artifact","fileId":"f-1","filenameSnapshot":""},"note":[]}""",
            )
        for (raw in malformedTopLevel) {
            val rawEvent = eventParts(raw)
            val block = message(rawEvent).blocks.single()
            assertEquals(raw, HistoryBlockKind.Unsupported, block.kind)
            assertEquals(
                rawEvent.archiveJson(),
                HistoryEvent.decode(rawEvent.archiveJson()).archiveJson(),
            )
        }

        val malformedNotes =
            eventParts(
                """{"type":"feedback","quote":"Valid quote","note":[42,{},{"type":""},{"type":"text","text":99},{"type":"future_note","keep":true},{"type":"text","text":"Tail"}]}""",
            )
        val feedback = checkNotNull(message(malformedNotes).blocks.single().feedback)
        assertEquals(
            listOf(
                HistoryBlockKind.Unsupported,
                HistoryBlockKind.Unsupported,
                HistoryBlockKind.Unsupported,
                HistoryBlockKind.Unsupported,
                HistoryBlockKind.Unsupported,
                HistoryBlockKind.Text,
            ),
            feedback.note.map { it.kind },
        )
        assertEquals("Tail", feedback.note.last().text)
    }

    @Test
    fun metadataOnlyStructuredPendingPreviewFallsBackToPromptText() {
        val send =
            SendRequestVariant1(
                prompt = "Preset card title",
                threadId = CHAT_PERSONAL,
                clientEventId = "meta-1",
                chatThreadSortEventId = "sort-meta",
                hasTextContent = true,
                userMessage =
                    SendRequestVariant1UserMessage(
                        CanonicalInteger1,
                        listOf(
                            SendRequestVariant1UserMessagePartsItemVariant7(
                                SendRequestVariant1UserMessagePartsItemVariant7Type.ADDITIONAL_INFO,
                                "Suggested action context",
                            ),
                        ),
                    ),
            )
        val preview =
            PendingText("meta-1", CHAT_PERSONAL, null, send, TextStage.Sending)
                .preview(sending = true)
        assertNull(preview.blocks)
        val optimistic =
            conversationContent(
                    transcript = null,
                    output = RunOutputState(),
                    threadId = CHAT_PERSONAL,
                    previews = listOf(preview),
                    hiddenQueueInputs = emptySet(),
                )
                .messages
                .single()
                .message
        assertEquals(
            listOf(HistoryBlock(HistoryBlockKind.Text, "Preset card title")),
            optimistic.blocks,
        )
    }

    private fun suggestionContextPart(
        suggestionId: String = this.suggestionId,
        draftId: String = this.suggestionId,
        optionId: String = "custom",
        title: String = "Card title",
        rationale: String = "Card rationale",
        contextVersion: String = "digest-1",
        attachmentIds: String = "[]",
        extraField: Boolean = false,
    ): String {
        val extra = if (extraField) ""","extra":true""" else ""
        val payload =
            """{"suggestionId":"$suggestionId","draftId":"$draftId","optionId":"$optionId","titleSnapshot":${JsonPrimitive(title)},"rationaleSnapshot":${JsonPrimitive(rationale)},"contextVersion":"$contextVersion","attachmentIds":$attachmentIds$extra}"""
        val text = "Okou suggestion context v1:\n$payload"
        return """{"type":"additional_info","text":${JsonPrimitive(text)}}"""
    }

    private fun eventParts(
        vararg parts: String,
        id: String = HISTORY_RUN,
        seq: Long = 1,
        type: String = "input.prompt",
    ): HistoryEvent = event("""{"version":1,"parts":[${parts.joinToString(",")}]}""", id, seq, type)

    private fun event(
        userMessageJson: String,
        id: String = HISTORY_RUN,
        seq: Long = 1,
        type: String = "input.prompt",
    ): HistoryEvent =
        HistoryEvent.decode(
            historyEventWire(
                id,
                seq,
                type = type,
                payload = """{"userMessage":$userMessageJson}""",
            ),
        )

    private fun message(event: HistoryEvent): HistoryMessage =
        projectHistory(
                HistoryCheckpoint(
                    CHAT_PERSONAL,
                    listOf(event),
                    HistoryCursor(event.id, event.seqId),
                ),
            )
            .messages
            .single()
}
