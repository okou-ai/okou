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
        extra: String = "",
    ) =
        """{"type":"file","fileId":"$id","filenameSnapshot":${JsonPrimitive(name)},"contentType":"$mime"$extra}"""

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

    private fun assertRoundTrip(event: HistoryEvent, label: String = "") {
        assertEquals(
            label,
            event.archiveJson(),
            HistoryEvent.decode(event.archiveJson()).archiveJson(),
        )
    }

    private fun assertShare(
        parts: String,
        label: String,
        warning: Boolean,
        summary: String? = null,
    ) {
        val prompt = partsMsg(parts)
        if (summary != null) assertEquals(label, summary, prompt.blocks.userSummaryText())
        assertEquals(label, warning, prompt.hasIncompleteSharePreview())
        val note = partsMsg(fb(note = parts))
        if (summary != null) assertEquals(label, "Quote\n$summary", note.blocks.userSummaryText())
        assertEquals(label, warning, note.hasIncompleteSharePreview())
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
        assertFalse(mixed.hasIncompleteSharePreview())
        assertRoundTrip(event)

        val invalid = partsMsg(fork.replace(projectId, "invalid"), inline)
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
        val file = wsFile(path)
        val feedback = fb("Original", wsSkill(" $name ", path = skillPath))
        val valid =
            partsMsg(file, suggestionContextPart(title = name, rationale = rationale), feedback)
        assertEquals("@$path\n$name\n$rationale\n/$name", valid.blocks.userSummaryText())
        assertFalse(valid.hasIncompleteSharePreview())

        for (part in
            listOf(
                file.replace(path, "${path}x"),
                feedback.replace(skillPath, "${skillPath}x"),
                feedback.replace(name, "${name}x"),
            )) {
            assertTrue("part=$part", partsMsg(part).hasIncompleteSharePreview())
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
            assertShare(parts, label = parts, warning = false, summary = "@$path")
        }
        val prompt = partsMsg(directory, filePart(), suffix)
        assertEquals("@$path\nbrief.pdf", prompt.blocks.userSummaryText())
        assertFalse(prompt.hasIncompleteSharePreview())
    }

    @Test
    fun shareKeepsSkillsNextToLinksVisibleInPromptsAndNotes() {
        val upload = "https://api.example.test/api/web/file-url?file_id=$artifactId"
        val skill = wsSkill("review")
        for (prefix in listOf("$upload#", "$upload&filename=", "/artifacts/ab12cd34ef.pdf ")) {
            assertShare(
                "${txt(prefix)},$skill",
                prefix,
                warning = false,
                summary = "$prefix/review",
            )
        }
    }

    @Test
    fun shareChecksManagedLinksInsideEachBracketedTitleIndependently() {
        val storage = "https://account.r2.cloudflarestorage.com"
        val path = "/bucket/private-artifacts/$artifactId/brief.pdf"
        val file = wsFile("Reports/artifacts/ab12cd34ef.pdf")
        val skill = wsSkill("review", "workspace")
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
            assertShare("$file,${proj(title)},$skill", title, warning)
        }
    }

    @Test
    fun shareChecksWholeUrlsAndAdjacentLinksInPublicTitles() {
        val uploadPath = "/api/web/file-url?file_id=$artifactId"
        val upload = "HTTPS://api.okou.ai$uploadPath"
        val path = "/artifacts/ab12cd34ef.pdf"
        val external = "https://example.org/docs(v2)$path"
        val flagged =
            listOf(
                upload,
                "hTtPs://app.okou.ai$path",
                // Only the Markdown target check folds long s (U+017F) to s.
                "https://example.org/docs[report](http\u017F://example.org)v1$path",
                "http\u017F://example.org$path",
                "https://api.okou.ai/docs)𠀀/..$uploadPath",
                "https://api.okou.ai/docs]𠀀/..$uploadPath",
                "https://api.okou.ai/docs)𝟚/..$uploadPath",
                "https://api.okou.ai/docs]𝟚/..$uploadPath",
                "https://example.org/docs)𠀀$path[report]($path)",
                "https://example.org/docs]𠀀$path[report]($path)",
                "https://example.org/docs)𝟚/info[report]($path)",
                "https://example.org/docs]𝟚/info[report]($path)",
                // Letters added in Unicode 15.1 and 16 can be unassigned on the device.
                "https://api.okou.ai/docs]\uD87A\uDFF0/..$uploadPath",
                "https://api.okou.ai/docs)\u1C89/..$uploadPath",
                "'https://api.okou.ai/docs'\u1C89/..$uploadPath",
                "https://api.okou.ai/files[1](v2)\u1C89/..$uploadPath",
                // The new symbol ends the first URL. The new letter continues the second.
                "https://example.org/)\u2427https://api.okou.ai/docs)\u1C89/..$uploadPath",
                "$external[report]($path)",
                "https://example.org[View file]($upload)",
                "['https://example.org/?q=','$path']",
            )
        val clean =
            listOf(
                "HTTPS://example.org/browse?next=/artifacts/info#",
                external,
                "hTtP://example.org$path",
                "https://example.org/files[1](v2)-draft$path",
                "https://example.org/docs[report](v2)v1$path",
                "https://example.org/O'Reilly$path",
                "https://example.org/docs)二$path",
                "https://example.org/docs)𠀀$path",
                "https://example.org/docs]𠀀$path",
                "https://example.org/docs)𝟚$path",
                "https://example.org/docs]𝟚$path",
                "https://example.org/)\u2427https://example.org/docs)\u1C89/info",
                "https://example.org/docs)\u1C89/info",
                "https://api.okou.ai/docs)😀/..$uploadPath",
                "https://example.org/docs]𝟚/info",
                "[docs](https://example.org/files(v2(draft))$path)",
                "[docs](https://example.org/v2\\)$path)",
            )
        for (title in flagged) assertShare(proj(title), title, warning = true, summary = title)
        for (title in clean) assertShare(proj(title), title, warning = false, summary = title)
    }

    @Test
    fun shareFollowsLinksFromTitleIntoAdjacentTextOnly() {
        val path = "/artifacts/ab12cd34ef.pdf"
        val app = "https://app.okou.ai/docs"
        val label = "https://example.org/docs(v2)[$path"
        val file = filePart(artifactId)
        for ((title, suffix, warning) in
            listOf(
                Triple(app, "/..$path", true),
                Triple(app, " /..$path", false),
                Triple(app, "($path)", false),
                Triple(label, "(notes)", true),
                Triple(label, " (notes)", false),
            )) {
            val project = proj(title)
            val text = txt(suffix)
            assertShare("$project,$text", suffix, warning)
            assertEquals(suffix, warning, partsMsg(project, file, text).hasIncompleteSharePreview())
        }
    }

    @Test
    fun shareReusesTheFirstSelectedFilenameForEachPhysicalAttachment() {
        val original =
            filePart("original", ".photo", "image/jpeg", ""","annotatedFileId":"marked"""")
        val first = message(eventParts(original, id = "first", seq = 1))
        val second =
            message(
                eventParts(filePart("marked", "updated.png", "image/png"), id = "second", seq = 2),
            )
        assertEquals(".photo.annotated.png", first.blocks.userSummaryText())
        val rows = listOf(ConversationMessage(second), ConversationMessage(first))
        assertEquals(
            ".photo.annotated.png",
            second.blocks.single().sharedFilename(rows.sharedAttachmentNames()),
        )
        assertEquals(
            "updated.png",
            second.blocks.single().sharedFilename(rows.take(1).sharedAttachmentNames()),
        )
        assertTrue(partsMsg(original.replace("\"marked\"", "123")).hasIncompleteSharePreview())
    }

    @Test
    fun partialPreviewsFlagUnsupportedBodyAndNotePartsWithoutExposingTheirFields() {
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
            assertTrue(part, prompt.hasIncompleteSharePreview())
            assertEquals(part, "Visible", prompt.blocks.userSummaryText())
            val note = partsMsg(fb(note = "$part,$text"))
            assertTrue(part, note.hasIncompleteSharePreview())
            assertEquals(part, "Quote\nVisible", note.blocks.userSummaryText())
        }
        val automation = """{"type":"automation","workflowName":"Review"}"""
        assertTrue(
            partsMsg(automation, text, """{"type":"future"}""", type = "input.automation")
                .hasIncompleteSharePreview(),
        )
        val trigger = partsMsg(automation, file, txt(" "), skill, type = "input.automation")
        assertEquals("@hidden /review", trigger.blocks.userSummaryText())
        assertFalse(trigger.hasIncompleteSharePreview())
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
                    """{"type":"template","titleSnapshot":"Brief","template":{"type":"document","selection":{"slug":"brief"}}}""",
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
        assertTrue(
            fb.note
                .filter { it.kind == HistoryBlockKind.Reference }
                .all { it.inlineReference == HistoryInlineReference.Title },
        )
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
                txt(" rollout"),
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

        suspend fun find(query: String) =
            conversationFindResults(transcript.messages, rows, false, emptyMap(), query)
        val browse = find("")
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
        HistoryEvent.decode(
            historyEventWire(
                id,
                seq,
                type = type,
                payload = """{"userMessage":$userMessageJson}""",
            ),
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
