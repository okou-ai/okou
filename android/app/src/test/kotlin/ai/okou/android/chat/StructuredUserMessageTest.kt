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
import ai.okou.android.testHistoryEvent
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

    private fun txt(t: String) = """{"type":"text","text":${JsonPrimitive(t)}}"""

    private fun wsFile(path: String, kind: String = "file") =
        """{"type":"workspace_file","workspaceId":"$projectId","path":${JsonPrimitive(path)},"entryKind":"$kind"}"""

    private fun wsSkill(
        name: String,
        scope: String = "personal",
        path: String = "private/SKILL.md",
    ) =
        """{"type":"workspace_skill","workspaceId":"$projectId","path":${JsonPrimitive(path)},"name":${JsonPrimitive(name)},"scope":"$scope"}"""

    private fun proj(title: String) =
        """{"type":"project","projectId":"$projectId","nameSnapshot":${JsonPrimitive(title)}}"""

    private fun filePart(
        id: String = "f1",
        name: String = "brief.pdf",
        mime: String = "application/pdf",
    ) =
        """{"type":"file","fileId":"$id","filenameSnapshot":${JsonPrimitive(name)},"contentType":"$mime"}"""

    private fun fb(quote: String = "Quote", note: String = "", src: String? = null) =
        """{"type":"feedback","quote":${JsonPrimitive(quote)}${if (src != null) ""","source":$src""" else ""},"note":[$note]}"""

    private fun pendingText(
        prompt: String,
        id: String,
        sortId: String,
        userMessage: SendRequestVariant1UserMessage,
    ) =
        PendingText(
            id,
            CHAT_PERSONAL,
            null,
            SendRequestVariant1(
                prompt = prompt,
                threadId = CHAT_PERSONAL,
                clientEventId = id,
                chatThreadSortEventId = sortId,
                hasTextContent = true,
                userMessage = userMessage,
            ),
            TextStage.Sending,
        )

    private fun optimisticMessage(preview: ComposerMessagePreview) =
        conversationContent(null, RunOutputState(), CHAT_PERSONAL, listOf(preview), emptySet())
            .messages
            .single()
            .message

    private fun partsMsg(vararg parts: String, type: String = "input.prompt") =
        message(eventParts(*parts, type = type))

    @Test
    fun reloadExposesOnlyRecognizedVisualizationChoicesAndNeverTheDefaultReport() {
        fun context(value: String) = """{"type":"additional_info","text":${JsonPrimitive(value)}}"""
        val legacy = "# Visualization\n- Preferred output format: report"
        val charts = "$legacy\n- Preferred chart types: line, future, bar, line"
        val explicit =
            "# Visualization Selection\n- User-selected output format: report\n- User-selected chart types: pie, secret"
        val body = txt("Show quarterly results")
        assertNull(partsMsg(context(legacy), body).visualization)
        assertEquals(
            VisualizationSelection(
                charts = listOf(VisualizationChart.Line, VisualizationChart.Bar),
            ),
            partsMsg(context(charts), body).visualization,
        )
        val event =
            eventParts(
                context("Private notes\n\n$charts\n\n$explicit\n\nOther private context"),
                body,
            )
        val restored = message(HistoryEvent.decode(event.archiveJson()))
        assertEquals(
            VisualizationSelection(VisualizationOutput.Report, listOf(VisualizationChart.Pie)),
            restored.visualization,
        )
        assertEquals("Show quarterly results", restored.blocks.single().text)
        assertNull(
            partsMsg(
                    context(charts),
                    context("# Visualization Selection\n- User-selected output format: unknown"),
                    body,
                )
                .visualization,
        )
        assertNull(
            partsMsg(context("Unrelated\n- User-selected chart types: bar"), body).visualization,
        )
        assertNull(partsMsg(txt(explicit)).visualization)
    }

    private fun assertRoundTrip(event: HistoryEvent, label: String = "") =
        assertEquals(
            label,
            event.archiveJson(),
            HistoryEvent.decode(event.archiveJson()).archiveJson(),
        )

    private fun assertSummary(parts: String, summary: String) {
        assertEquals(parts, summary, partsMsg(parts).blocks.userSummaryText())
        val note = partsMsg(fb(note = parts))
        assertEquals(parts, "Quote\n$summary", note.blocks.userSummaryText())
    }

    @Test
    fun suggestionContextMatchesOptimisticPreviewAndConfirmedHistory() {
        val rawQuote =
            "Issue #54434 diagnostic dump: ArtifactCatalogModel.readPreview lines 1283-1309."
        val title = "Fix image save permission recovery"
        val rationale = "Denied save permissions should stay denied after a 404."
        val note = "Fix this with Option A"
        val customDraft: ComposerDraft =
            Json.decodeFromString(
                """{"draftUserMessage":{"version":1,"parts":[${fb(rawQuote)}]},"draftAttachments":null}""",
            )
        val card =
            ForYouCard.Suggestion(
                suggestionId,
                SuggestionContent(
                    title,
                    rationale,
                    emptyList(),
                    ForYouDirectionTarget(CHAT_PERSONAL, customDraft),
                ),
                null,
                "v1-digest",
            )
        val parts = card.customMessage(listOf(textDraftPart(note)), emptyList())
        val pending = pendingText(title, "event-1", "sort-1", wireMessage(parts))
        val optimistic = optimisticMessage(pending.preview(sending = true))
        val confirmed = message(event("""{"version":1,"parts":${JsonArray(parts)}}"""))

        assertEquals(confirmed.blocks, optimistic.blocks)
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
        val preview =
            pendingText(
                    "Plain hello",
                    "plain-1",
                    "sort-plain",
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
                .preview(sending = true)
        assertNull(preview.blocks)
        assertEquals("Plain hello", preview.text)
    }

    @Test
    fun invalidOrNonAdjacentSuggestionContextFallsBackToRawQuote() {
        val nonAdjacent =
            partsMsg(
                suggestionContextPart(),
                txt("Intervening text"),
                fb("Raw background", txt("User note")),
            )
        val nonAdjacentFeedback = checkNotNull(nonAdjacent.blocks.last().feedback)
        assertEquals(HistoryFeedbackSource.Reply, nonAdjacentFeedback.source)
        assertEquals("Raw background", nonAdjacentFeedback.displayQuote)
        assertNull(nonAdjacentFeedback.suggestionTitle)

        for (invalid in
            listOf(
                suggestionContextPart(optionId = "preset"),
                suggestionContextPart(suggestionId = "not-a-uuid"),
                suggestionContextPart(title = ""),
                suggestionContextPart(title = "a".repeat(121)),
                suggestionContextPart(rationale = "b".repeat(201)),
                suggestionContextPart(extraField = true),
                suggestionContextPart(attachmentIds = """[""]"""),
                """{"type":"additional_info","text":"Okou suggestion context v1:\nnot-json"}""",
            )) {
            val feedback =
                checkNotNull(partsMsg(invalid, fb("Verbatim fallback")).blocks.single().feedback)
            assertEquals(invalid, HistoryFeedbackSource.Reply, feedback.source)
            assertEquals(invalid, "Verbatim fallback", feedback.displayQuote)
        }

        val blankRationale =
            partsMsg(
                suggestionContextPart(title = "Title only", rationale = "   "),
                fb("Raw background"),
            )
        assertEquals(
            "Title only",
            checkNotNull(blankRationale.blocks.single().feedback).displayQuote,
        )
    }

    @Test
    fun workspaceLabelsMatchPublicTextForReferencesOnlyAndMixedFeedback() {
        val file = wsFile("Docs/计划 [v1].md")
        val directory = wsFile("Docs/", "directory")
        val skill = wsSkill("\ufeff review ")
        for ((part, label) in
            listOf(file to "@Docs/计划 [v1].md", directory to "@Docs/", skill to "/review")) {
            val prompt = partsMsg(part)
            assertEquals(label, label, prompt.blocks.userSummaryText())
            assertNull(label, prompt.blocks.single().attachment)
            assertTrue(label, prompt.visibleInConversation())
            assertTrue(
                label,
                prompt.eligibleForConversationShare(
                    HistoryTranscript(listOf(prompt), HistoryExecution.Completed, 0),
                ),
            )
        }
        val inline =
            "${txt("Read ")},$file,${txt(" in ")},$directory,${txt(" with ")},$skill,${txt(".")}"
        val fork =
            """{"type":"chat_fork","threadId":"$CHAT_IN_PROJECT","runId":"$originRunId","titleSnapshot":"Private source","eventId":"$projectId"}"""
        val event =
            eventParts(
                fork,
                """{"type":"additional_info","text":"Hidden context"}""",
                """{"type":"model","selectedModel":"hidden"}""",
                inline,
                fb("Quote", inline),
                filePart(),
            )
        val mixed = message(event)
        val expected = "Read @Docs/计划 [v1].md in @Docs/ with /review."
        assertEquals(
            ConversationLink.Chat(CHAT_IN_PROJECT, MessageLinkAnchor(projectId, false)),
            mixed.trigger?.origin?.destination(),
        )
        assertEquals("$expected\nQuote\n$expected\nbrief.pdf", mixed.blocks.userSummaryText())
        assertRoundTrip(event)

        val invalid = partsMsg(fork.replace(projectId, "invalid"), inline)
        assertNull(invalid.trigger)
        assertEquals(expected, invalid.blocks.userSummaryText())
        assertEquals(HistoryBlockKind.Unsupported, invalid.blocks.first().kind)
    }

    @Test
    fun workspaceAndSuggestionLimitsCountSupplementaryCharactersOnce() {
        val path = "x".repeat(4095) + "🚀"
        val skillPath = "s".repeat(2047) + "🚀"
        val name = "a".repeat(119) + "🚀"
        val rationale = "b".repeat(199) + "🚀"
        val file = wsFile(path)
        val feedback = fb("Original", wsSkill(" $name ", path = skillPath))
        val valid =
            partsMsg(file, suggestionContextPart(title = name, rationale = rationale), feedback)
        assertEquals("@$path\n$name\n$rationale\n/$name", valid.blocks.userSummaryText())

        for (part in
            listOf(
                file.replace(path, "${path}x"),
                feedback.replace(skillPath, "${skillPath}x"),
                feedback.replace(name, "${name}x"),
            )) {
            val block = partsMsg(part).blocks.single()
            assertEquals(
                "part=$part",
                HistoryBlockKind.Unsupported,
                (block.feedback?.note?.single() ?: block).kind,
            )
        }
        for (invalid in
            listOf(
                suggestionContextPart(title = "${name}x"),
                suggestionContextPart(rationale = "${rationale}x"),
            )) {
            assertEquals(
                "invalid=$invalid",
                "Original\n/$name",
                partsMsg(invalid, feedback).blocks.userSummaryText(),
            )
        }
    }

    @Test
    fun shareKeepsWorkspaceLabelsLiteralAcrossPartsAndInNotes() {
        val path = "Reports/artifacts/ab12cd34ef.pdf"
        val directory = wsFile("Reports/artifacts", "directory")
        val suffix = txt("/ab12cd34ef.pdf")
        val skill = wsSkill("ab12cd34ef.pdf", "workspace")
        for (parts in
            listOf(wsFile(path), "$directory,$suffix", "${txt("@Reports/artifacts")},$skill")) {
            assertSummary(parts, "@$path")
        }
        val prompt = partsMsg(directory, filePart(), suffix)
        assertEquals("@$path\nbrief.pdf", prompt.blocks.userSummaryText())
    }

    @Test
    fun shareKeepsSkillsNextToLinksVisibleInPromptsAndNotes() {
        val upload = "https://api.example.test/api/web/file-url?file_id=$artifactId"
        val skill = wsSkill("review")
        for (prefix in listOf("$upload#", "$upload&filename=", "/artifacts/ab12cd34ef.pdf ")) {
            assertSummary("${txt(prefix)},$skill", "$prefix/review")
        }
    }

    @Test
    fun renderedPngMatchesOlderHistoryAndKeepsItsIdentityThroughJournalReplay() {
        val file = filePart("marked", "review.annotated.png", "image/png")
        val document = """{"version":1,"parts":[$file]}"""
        val pending = pendingText("", "input", "sort", Json.decodeFromString(document))
        val restored =
            Json.decodeFromString(
                PendingText.serializer(),
                Json.encodeToString(PendingText.serializer(), pending),
            )
        val sent = message(event(document))
        val projected = optimisticMessage(restored.preview(sending = true))
        assertEquals(sent.blocks, projected.blocks)
        val older =
            """{"type":"file","fileId":"original","filenameSnapshot":"review","contentType":"image/jpeg","annotatedFileId":"marked"}"""
        val stored = Json.parseToJsonElement("""{"version":1,"parts":[$older]}""")
        assertEquals(sent.blocks, projectUserMessageBlocks(stored))
        val block = sent.blocks.single()
        assertEquals("review.annotated.png", sent.blocks.userSummaryText())
        assertEquals(
            ChatAttachmentReference("marked", "review.annotated.png", "image/png"),
            block.attachment,
        )
        assertEquals(block.attachment?.filename, block.sharedFilename())
    }

    @Test
    fun structuredPendingBubbleUsesOnlyTheFilesInTheSend() {
        val parts = """${wsSkill("review")},${filePart("marked", "review.png", "image/png")}"""
        val document = """{"version":1,"parts":[$parts]}"""
        val original = ChatAttachmentReference("original", "review.jpg", "image/jpeg")
        val pending =
            pendingText("Review", "input", "sort", Json.decodeFromString(document))
                .copy(attachmentReferences = listOf(original))
        val blocks = optimisticMessage(pending.preview(sending = true)).blocks
        assertEquals(message(event(document)).blocks.userSummaryText(), blocks.userSummaryText())
        assertEquals(
            listOf(ChatAttachmentReference("marked", "review.png", "image/png")),
            blocks.mapNotNull { it.attachment },
        )
    }

    @Test
    fun redactionWithoutACopyLeavesOnlyTheFilename() {
        val marks =
            """{"marks":[{"id":"cover","shape":"redact","rect":{"x":0.1,"y":0.2,"width":0.6,"height":0.3}}]}"""
        val file =
            """{"type":"file","fileId":"original","filenameSnapshot":"plan.jpg","contentType":"image/jpeg","annotations":$marks}"""
        val document = """{"version":1,"parts":[$file]}"""
        val projected = projectUserMessageBlocks(Json.parseToJsonElement(document))
        val input = event(document)
        val history =
            projectHistory(
                HistoryCheckpoint(
                    CHAT_PERSONAL,
                    listOf(input),
                    HistoryCursor(input.id, input.seqId),
                ),
            )
        for (blocks in listOf(projected, history.messages.single().blocks)) {
            val block = blocks.single()
            assertEquals("plan.jpg", block.title)
            assertNull(block.attachment)
            assertEquals("", block.text)
        }
        assertTrue(conversationShareRows(history).isEmpty())
    }

    @Test
    fun shareReusesTheFirstSelectedFilenameForEachPhysicalAttachment() {
        val original = filePart("photo", "first.png", "image/png")
        val first = message(eventParts(original, id = "first", seq = 1))
        val second =
            message(
                eventParts(filePart("photo", "updated.png", "image/png"), id = "second", seq = 2),
            )
        val rows = listOf(ConversationMessage(second), ConversationMessage(first))
        assertEquals(
            "first.png",
            second.blocks.single().sharedFilename(rows.sharedAttachmentNames()),
        )
        assertEquals(
            "updated.png",
            second.blocks.single().sharedFilename(rows.take(1).sharedAttachmentNames()),
        )
    }

    @Test
    fun summariesOmitUnsupportedBodyAndNoteFields() {
        val file = wsFile("hidden")
        val skill = wsSkill("review", "workspace", "hidden")
        val text = txt("Visible")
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
            val prompt = partsMsg(text, part)
            assertEquals(part, "Visible", prompt.blocks.userSummaryText())
            val note = partsMsg(fb(note = "$part,$text"))
            assertEquals(part, "Quote\nVisible", note.blocks.userSummaryText())
        }
        val automation = """{"type":"automation","workflowName":"Review"}"""
        val mixed = partsMsg(automation, text, """{"type":"future"}""", type = "input.automation")
        assertEquals("Visible", mixed.blocks.userSummaryText())
        val trigger = partsMsg(automation, file, txt(" "), skill, type = "input.automation")
        assertEquals("@hidden /review", trigger.blocks.userSummaryText())
    }

    @Test
    fun feedbackNoteProjectsSupportedPartsAndFlagsUnknownContent() {
        val noteParts =
            listOf(
                    txt("Update "),
                    """{"type":"artifact","artifactId":"$artifactId","titleSnapshot":"Report"}""",
                    txt(" for "),
                    proj("Launch"),
                    txt(" using "),
                    """{"type":"chat_thread","threadId":"$CHAT_IN_PROJECT","titleSnapshot":"Notes"}""",
                    txt(" and "),
                    """{"type":"template","titleSnapshot":"Brief","template":{"type":"document","selection":{"documentTemplateId":"brief"}}}""",
                    """{"type":"future_note","payload":{"keep":true}}""",
                )
                .joinToString(",")
        val event =
            eventParts(
                fb(
                    "Original line",
                    noteParts,
                    """{"type":"artifact","fileId":"file-1","filenameSnapshot":"spec.md","artifactId":"$artifactId"}""",
                ),
                """{"type":"voice","clips":[{"fileId":"$projectId"}]}""",
            )
        val projected = message(event)
        assertEquals(listOf(projectId), projected.blocks.last().voiceClipIds)
        assertEquals(
            listOf(HistoryBlockKind.Feedback, HistoryBlockKind.Voice),
            projected.blocks.map { it.kind },
        )
        val fb = checkNotNull(projected.blocks.first().feedback)
        assertEquals(HistoryFeedbackSource.Artifact("file-1", "spec.md", artifactId), fb.source)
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
        assertEquals(HistoryInlineReference.Artifact(artifactId), fb.note[1].inlineReference)
        assertEquals(HistoryInlineReference.Project(projectId), fb.note[3].inlineReference)
        assertEquals(HistoryInlineReference.Chat(CHAT_IN_PROJECT), fb.note[5].inlineReference)
        assertTrue(fb.note[7].inlineReference is HistoryInlineReference.Template)
        assertEquals(
            "Original line\nUpdate Report for Launch using Notes and Brief",
            projected.blocks.userSummaryText(),
        )
        assertRoundTrip(event)
    }

    @Test
    fun forwardedChatTitleAppliesToNonArtifactFeedbackWithoutMergingDistinctSources() {
        val origin =
            """{"type":"chat_thread","threadId":"$CHAT_IN_PROJECT","runId":"$originRunId","titleSnapshot":"Release review"}"""
        val items =
            partsMsg(
                    origin,
                    fb("From chat"),
                    fb("From mail", src = """{"type":"mail","id":"m-1","status":"draft"}"""),
                    fb(
                        "From doc",
                        src = """{"type":"artifact","fileId":"f-1","filenameSnapshot":"plan.md"}""",
                    ),
                )
                .blocks
                .map { checkNotNull(it.feedback) }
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
        val projected =
            partsMsg(automation, fb("Quoted trigger", txt("Check this")), type = "input.automation")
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
                fb(
                    "Verbose internal stack trace",
                    """${txt("Apply ")},{"type":"artifact","artifactId":"$artifactId","titleSnapshot":"Design Spec"}""",
                ),
                seq = 1,
            )
        val inlineEvent =
            eventParts(
                txt("Compare "),
                proj("Android Core"),
                txt(" rollout on "),
                """{"type":"remote_device","deviceId":"$projectId","nameSnapshot":"Mac","chromeProfiles":[{"profileId":"$artifactId","name":"Office"}]}""",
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
            "Compare Android Core rollout on Mac · Office",
            transcript.messages[1].blocks.userSummaryText(),
        )

        suspend fun find(query: String) =
            conversationFindResults(transcript.messages, rows, false, emptyMap(), query)
        val browse = find("")
        assertEquals(
            listOf(legacyRefOnly.id, inlineEvent.id, suggestionEvent.id),
            browse.map { it.id },
        )
        assertEquals("", browse[0].text)
        assertFalse(browse[0].attachmentOnly)
        assertEquals("Compare Android Core rollout on Mac · Office", browse[1].text)
        assertEquals(inlineEvent.id, find("Office").single().id)
        assertTrue(find(projectId).isEmpty())
        assertEquals(
            "Fix save permission Avoid restoring denied access. Apply Design Spec",
            browse[2].text,
        )

        val noteHit = find("Design Spec").single()
        assertEquals(suggestionEvent.id, noteHit.id)
        assertEquals("Design Spec", noteHit.text.substring(noteHit.match, noteHit.matchEnd))
        assertEquals(suggestionEvent.id, find("Fix save permission").single().id)
        assertTrue(find("Verbose internal stack trace").isEmpty())
        val inlineHit = find("Android Core").single()
        assertEquals(inlineEvent.id, inlineHit.id)
        assertEquals("Android Core", inlineHit.text.substring(inlineHit.match, inlineHit.matchEnd))
    }

    @Test
    fun interveningAttachmentsDoNotSplitInlineSummaryOrFindPassages() = runTest {
        val mixed =
            eventParts(
                txt("See "),
                filePart("f-1", "diagram.png", "image/png"),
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
        for (raw in
            listOf(
                """{"type":"feedback","quote":"","note":[]}""",
                """{"type":"feedback","quote":42,"note":[]}""",
                """{"type":"feedback","quote":"Valid quote"}""",
                """{"type":"feedback","quote":"Valid quote","note":"not-an-array"}""",
                """{"type":"feedback","quote":"Valid quote","source":123,"note":[]}""",
                """{"type":"feedback","quote":"Valid quote","source":{"type":"future_source"},"note":[]}""",
                """{"type":"feedback","quote":"Valid quote","source":{"type":"mail","id":"m-1","status":"unknown"},"note":[]}""",
                """{"type":"feedback","quote":"Valid quote","source":{"type":"artifact","fileId":"f-1","filenameSnapshot":""},"note":[]}""",
            )) {
            val rawEvent = eventParts(raw)
            assertEquals(raw, HistoryBlockKind.Unsupported, message(rawEvent).blocks.single().kind)
            assertRoundTrip(rawEvent, label = raw)
        }

        val malformedNotes =
            partsMsg(
                """{"type":"feedback","quote":"Valid quote","note":[42,{},{"type":""},{"type":"text","text":99},{"type":"future_note","keep":true},{"type":"text","text":"Tail"}]}""",
            )
        val feedback = checkNotNull(malformedNotes.blocks.single().feedback)
        assertEquals(
            List(5) { HistoryBlockKind.Unsupported } + HistoryBlockKind.Text,
            feedback.note.map { it.kind },
        )
        assertEquals("Tail", feedback.note.last().text)
    }

    @Test
    fun metadataOnlyStructuredPendingPreviewFallsBackToPromptText() {
        val preview =
            pendingText(
                    "Preset card title",
                    "meta-1",
                    "sort-meta",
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
                .preview(sending = true)
        assertNull(preview.blocks)
        assertEquals(
            listOf(HistoryBlock(HistoryBlockKind.Text, "Preset card title")),
            optimisticMessage(preview).blocks,
        )
    }

    private fun suggestionContextPart(
        suggestionId: String = this.suggestionId,
        optionId: String = "custom",
        title: String = "Card title",
        rationale: String = "Card rationale",
        attachmentIds: String = "[]",
        extraField: Boolean = false,
    ): String {
        val extra = if (extraField) ""","extra":true""" else ""
        val payload =
            """{"suggestionId":"$suggestionId","draftId":"${this.suggestionId}","optionId":"$optionId","titleSnapshot":${JsonPrimitive(title)},"rationaleSnapshot":${JsonPrimitive(rationale)},"contextVersion":"digest-1","attachmentIds":$attachmentIds$extra}"""
        return """{"type":"additional_info","text":${JsonPrimitive("Okou suggestion context v1:\n$payload")}}"""
    }

    private fun eventParts(
        vararg parts: String,
        id: String = HISTORY_RUN,
        seq: Long = 1,
        type: String = "input.prompt",
    ) = event("""{"version":1,"parts":[${parts.joinToString(",")}]}""", id, seq, type)

    private fun event(
        userMessageJson: String,
        id: String = HISTORY_RUN,
        seq: Long = 1,
        type: String = "input.prompt",
    ) =
        testHistoryEvent(
            id,
            seq,
            type = type,
            payload = """{"userMessage":$userMessageJson}""",
        )

    private fun message(event: HistoryEvent) =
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
