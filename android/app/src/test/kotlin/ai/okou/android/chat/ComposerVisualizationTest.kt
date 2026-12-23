package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.ComposerDraft
import ai.okou.android.api.generated.DraftReceipt
import ai.okou.android.api.generated.DraftReceiptSync
import ai.okou.android.api.httpError
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class ComposerVisualizationTest : ChatComposerModelTestFixture() {
    private val remote = ServerDraftTarget(CHAT_PERSONAL)
    private val home = ComposerTarget()
    private val report =
        VisualizationSelection(VisualizationOutput.Report, listOf(VisualizationChart.Line))
    private val charts =
        VisualizationSelection(charts = listOf(VisualizationChart.Bar, VisualizationChart.Line))
    private val webReport =
        """
        # Visualization
        The user wants a visualized result for this run.
        - Preferred output format: report
        - Preferred chart types: line
        Chart selections are preferences, not requirements. Never invent or alter data to force a preferred chart; use another suitable visual treatment when the data does not support one.
        Where this run's message asks for a different output or visual treatment, the message wins.

        # Visualization Selection
        These are the preferences the user explicitly selected in the composer:
        - User-selected output format: report
        - User-selected chart types: line
        """
            .trimIndent()

    private fun context(text: String) = buildJsonObject {
        put("type", "additional_info")
        put("text", text)
    }

    @Test
    fun webDraftRoundTripsMentionsQuotesAndAttachmentsAndClearsOnlyTheSelection() =
        check { service, store, create ->
            val file = attachmentRef()
            val chat = ComposerMentionTarget.Chat(CHAT_PERSONAL, "Planning")
            val body = listOf(textDraftPart("Compare "), chat.messagePart(), file.draftPart())
            service.drafts[remote] = draftDocument(listOf(context(webReport)) + body, listOf(file))
            val model = openIdle(create)
            assertEquals(report, model.uiState.value.draft(existing)?.visualization)
            model.editVisualization(existing) { charts }
            advanceUntilIdle()
            val saved = checkNotNull(service.drafts[remote]?.messageParts())
            assertEquals(body, saved.drop(1))
            val chartText = checkNotNull(saved.first().stringField("text"))
            assertTrue(chartText.contains("- Preferred output format: report\n"))
            assertTrue(
                chartText.endsWith(
                    "- User-selected output format: none\n- User-selected chart types: bar, line",
                ),
            )
            assertEquals(charts, store.journal().drafts.getValue(existing.key).visualization)

            model.open(home)
            advanceUntilIdle()
            assertNull(model.uiState.value.draft(home)?.visualization)
            val reopened = openIdle(create, replace = true)
            assertEquals(charts, reopened.uiState.value.draft(existing)?.visualization)
            service.drafts[remote] = draftDocument(listOf(context(webReport)) + body, listOf(file))
            reopened.open(existing)
            advanceUntilIdle()
            assertEquals(report, reopened.uiState.value.draft(existing)?.visualization)
            reopened.editVisualization(existing) { VisualizationSelection() }
            advanceUntilIdle()
            assertEquals(body, service.drafts[remote]?.messageParts())
            assertTrue(reopened.addFeedback(existing, ComposerFeedbackSelection("Quote")))
            reopened.editVisualization(existing) { report }
            advanceUntilIdle()
            val draft = checkNotNull(service.drafts[remote]?.editableContent())
            assertEquals("Quote", draft.feedbackBlocks.single().quote)
            assertEquals(chat, draft.textGaps.first().mentions.single().target)
            assertEquals(listOf(file), draft.attachments)
            assertEquals(report, draft.visualization)
            reopened.send(existing)
            runCurrent()
            assertEquals(
                wireMessage(
                    listOf(context(webReport)) +
                        body.take(2) +
                        draft.feedbackBlocks.single().toDraftPart(trimForSend = true) +
                        file.draftPart(),
                ),
                service.requests.single().userMessage,
            )
        }

    @Test
    fun selectionDuringHydrationKeepsTheWebBodyAndNextSelectionFollowsTheSendReset() =
        check { service, _, create ->
            val gate = service.gate()
            val file = attachmentRef()
            val artifact =
                ComposerMentionTarget.Artifact("22222222-2222-4222-8222-222222222222", "Q4 sales")
            val body = listOf(textDraftPart("Compare "), artifact.messagePart(), file.draftPart())
            val initial = DraftReceiptSync(1, 1, "initial", "first")
            service.draftRead = {
                gate.await()
                draftDocument(listOf(context(webReport)) + body, listOf(file)) +
                    ("sync" to Json.encodeToJsonElement(initial))
            }
            val commits = mutableListOf<ComposerDraft>()
            service.draftCommit = { target, document ->
                assertEquals(remote, target)
                commits += document
                DraftReceipt(initial.copy(revision = commits.size + 1L), refresh = false)
            }
            val model = openModel(create)
            assertEquals(ComposerSync.Loading, model.sync())
            model.editVisualization(existing) { charts }
            gate.complete(Unit)
            advanceUntilIdle()
            assertEquals(listOf(charts.part()) + body, commits.single().messageParts())
            assertEquals(Json.encodeToJsonElement(initial), commits.single()["sync"])
            assertEquals(listOf(file), commits.single().attachmentReferences())
            val accepted = service.gate()
            service.write = {
                accepted.await()
                AcceptedInput(CHAT_PERSONAL)
            }
            model.send(existing)
            runCurrent()
            model.editVisualization(existing) { report }
            runCurrent()
            assertEquals(1, commits.size)
            accepted.complete(Unit)
            advanceUntilIdle()
            assertEquals(
                listOf(false, true, false).map { JsonPrimitive(it) },
                commits.map { it["sent"] },
            )
            assertEquals(emptyList<JsonObject>(), commits[1].messageParts())
            assertEquals(listOf(report.part()), commits[2].messageParts())
            assertEquals(report, model.uiState.value.draft(existing)?.visualization)
        }

    @Test
    fun firstReadDuringAQuickReplyKeepsTheWebMessageWithTheNextChoice() =
        check { service, _, create ->
            val read = service.gate()
            val send = service.gate()
            val file = attachmentRef()
            val body = listOf(textDraftPart("From Web"), file.draftPart())
            val version = DraftReceiptSync(1, 4, "remote", "current")
            service.draftRead = {
                read.await()
                draftDocument(body, listOf(file)) + ("sync" to Json.encodeToJsonElement(version))
            }
            val commits = mutableListOf<ComposerDraft>()
            service.draftCommit = { _, document ->
                commits += document
                DraftReceipt(version.copy(revision = 5), refresh = false)
            }
            service.write = {
                send.await()
                AcceptedInput(CHAT_PERSONAL)
            }
            val model = openModel(create)
            editAndSend(model, existing, "Quick reply")
            model.editVisualization(existing) { charts }
            read.complete(Unit)
            runCurrent()
            assertEquals("From Web", model.entry().text)
            assertTrue(commits.isEmpty())
            send.complete(Unit)
            advanceUntilIdle()
            val saved = commits.single()
            assertEquals(JsonPrimitive(false), saved["sent"])
            assertEquals(Json.encodeToJsonElement(version), saved["sync"])
            assertEquals(listOf(charts.part()) + body, saved.messageParts())
            assertEquals(listOf(file), saved.attachmentReferences())
            assertEquals("Quick reply", service.requests.single().prompt)
        }

    @Test
    fun aRefreshAfterAcceptanceAppliesTheNextEditOnlyToTheReplacementDraft() {
        for (replacement in listOf(false, true)) {
            check { service, _, create ->
                val original = plainDraftDocument("Original")
                service.drafts[remote] = original
                val model = openIdle(create)
                val send = service.gate()
                service.write = {
                    send.await()
                    AcceptedInput(CHAT_PERSONAL)
                }
                model.send(existing)
                runCurrent()
                val read = service.gate()
                service.draftRead = {
                    read.await()
                    if (replacement) plainDraftDocument("From Web") else original
                }
                model.open(existing)
                runCurrent()
                send.complete(Unit)
                runCurrent()
                assertNull(model.entry().pending)
                model.editVisualization(existing) { report }
                read.complete(Unit)
                advanceUntilIdle()
                val expected = if (replacement) "From Web" else ""
                assertEquals(expected, model.entry().text)
                val saved = checkNotNull(service.drafts[remote]?.editableContent())
                assertEquals(expected, saved.text)
                assertEquals(report, saved.visualization)
            }
        }
    }

    @Test
    fun aResetThatRequiresReloadKeepsTheReplacementOrPausesForHiddenContext() {
        for (opaque in listOf(false, true)) {
            check { service, _, create ->
                val initial = DraftReceiptSync(1, 4, "original", "first")
                val next = DraftReceiptSync(2, 6, "replacement", "second")
                service.drafts[remote] =
                    plainDraftDocument("Sent") + ("sync" to Json.encodeToJsonElement(initial))
                val file = attachmentRef()
                val parts = buildList {
                    if (opaque) add(context("Private context"))
                    add(textDraftPart("From Web"))
                    add(file.draftPart())
                }
                val reset = service.gate()
                val commits = mutableListOf<ComposerDraft>()
                service.draftCommit = { _, document ->
                    commits += document
                    if (commits.size == 1) {
                        reset.await()
                        service.drafts[remote] =
                            draftDocument(parts, listOf(file)) +
                                ("sync" to Json.encodeToJsonElement(next))
                        DraftReceipt(next, refresh = true)
                    } else DraftReceipt(next.copy(revision = 7), refresh = false)
                }
                val model = openIdle(create)
                model.send(existing)
                runCurrent()
                assertEquals(JsonPrimitive(true), commits.single()["sent"])
                model.editVisualization(existing) { charts }
                reset.complete(Unit)
                advanceUntilIdle()
                assertEquals(charts, model.uiState.value.draft(existing)?.visualization)
                if (opaque) {
                    assertEquals(ComposerSync.Unsupported, model.sync())
                    assertEquals(1, commits.size)
                } else {
                    assertEquals("From Web", model.entry().text)
                    assertEquals(2, commits.size)
                    val saved = commits.last()
                    assertEquals(JsonPrimitive(false), saved["sent"])
                    assertEquals(Json.encodeToJsonElement(next), saved["sync"])
                    assertEquals(listOf(charts.part()) + parts, saved.messageParts())
                    assertEquals(listOf(file), saved.attachmentReferences())
                }
            }
        }
    }

    @Test
    fun aChoiceOrClearDuringAPatchKeepsTheLatestBodyAfterThePatchCompletes() {
        for ((editAgain, clear) in listOf(false to false, false to true, true to false)) {
            check { service, _, create ->
                val model = openIdle(create)
                val response = service.gate()
                service.draftWrite = { target, text ->
                    if (text == "Saved") {
                        response.await()
                        service.drafts[target] =
                            draftDocument(
                                listOf(charts.part(), textDraftPart("From Web")),
                                emptyList(),
                            )
                    } else service.drafts[target] = plainDraftDocument(text)
                }
                model.edit(existing, "Saved")
                advanceUntilIdle()
                assertEquals("Saved", service.saves.single().second)
                model.editVisualization(existing) { report }
                if (clear) model.editVisualization(existing) { VisualizationSelection() }
                if (editAgain) model.edit(existing, "New local edit")
                model.open(existing)
                runCurrent()
                response.complete(Unit)
                advanceUntilIdle()
                val expected = if (editAgain) "New local edit" else "From Web"
                assertEquals(expected, model.entry().text)
                assertEquals(
                    listOfNotNull(report.part().takeUnless { clear }, textDraftPart(expected)),
                    service.drafts.getValue(remote).messageParts(),
                )
            }
        }
    }

    @Test
    fun firstSendMovesOnlyTheNextChoiceAndLeavesAnUnseenWorkspaceDraftInPlace() {
        for ((readFirst, clear) in listOf(false to false, true to false, false to true)) {
            check { service, _, create ->
                val workspace = ServerDraftTarget()
                val file = attachmentRef()
                val original =
                    draftDocument(
                        listOf(report.part(), textDraftPart("Workspace"), file.draftPart()),
                        listOf(file),
                    )
                service.drafts[workspace] = original
                val read = service.gate()
                val readDraft = service.draftRead
                service.draftRead = {
                    if (it == workspace) read.await()
                    readDraft(it)
                }
                val send = service.holdFirstInput()
                val model = openModel(create, home)
                editAndSend(model, home, "First")
                if (readFirst) {
                    read.complete(Unit)
                    runCurrent()
                    assertEquals("", model.entry(home).text)
                }
                model.editVisualization(home) { charts }
                if (clear) model.editVisualization(home) { VisualizationSelection() }
                if (!readFirst) {
                    read.complete(Unit)
                    runCurrent()
                }
                send.complete(Unit)
                advanceUntilIdle()
                val thread = ServerDraftTarget(service.firstInputs.single().clientThreadId)
                if (clear) assertNull(service.drafts[thread])
                else assertEquals(listOf(charts.part()), service.drafts[thread]?.messageParts())
                assertEquals(original, service.drafts[workspace])
                val saved = checkNotNull(model.uiState.value.journal?.drafts?.get("new:"))
                assertEquals(original, saved.draftDocument())
            }
        }
    }

    @Test
    fun firstRejectionKeepsTheWorkspaceMessageAndFileWithTheLatestChoiceOrClear() {
        for ((readFirst, clear) in listOf(true to false, false to false, false to true)) {
            check { service, _, create ->
                val file = attachmentRef()
                val version = DraftReceiptSync(1, 4, "remote", "current")
                val read = service.gate()
                service.draftRead = {
                    read.await()
                    draftDocument(
                        listOf(report.part(), textDraftPart("Workspace"), file.draftPart()),
                        listOf(file),
                    ) + ("sync" to Json.encodeToJsonElement(version))
                }
                val commits = mutableListOf<ComposerDraft>()
                service.draftCommit = { target, document ->
                    assertEquals(ServerDraftTarget(), target)
                    commits += document
                    DraftReceipt(version.copy(revision = 5), refresh = false)
                }
                val send = service.gate()
                service.firstWrite = {
                    send.await()
                    throw httpError(422)
                }
                val model = openModel(create, home)
                editAndSend(model, home, "First")
                model.editVisualization(home) { charts }
                if (clear) model.editVisualization(home) { VisualizationSelection() }
                if (readFirst) {
                    read.complete(Unit)
                    runCurrent()
                }
                send.complete(Unit)
                runCurrent()
                if (!readFirst) read.complete(Unit)
                advanceUntilIdle()
                val saved = commits.single()
                assertEquals(Json.encodeToJsonElement(version), saved["sync"])
                assertEquals(
                    listOfNotNull(
                        charts.part().takeUnless { clear },
                        textDraftPart("First\n\nWorkspace"),
                        file.draftPart(),
                    ),
                    saved.messageParts(),
                )
                assertEquals(listOf(file), saved.attachmentReferences())
                assertEquals("First\n\nWorkspace", model.entry(home).text)
            }
        }
    }

    @Test
    fun reopeningAnOfflineRejectionNeitherRepeatsTheBodyNorReplacesNewEdits() {
        for ((incoming, editBody) in listOf("First" to false, "Web" to false, "Web" to true)) {
            check { service, _, create ->
                service.draftRead = { throw networkError() }
                service.firstWrite = { throw httpError(422) }
                val model = openIdle(create, home)
                model.editVisualization(home) { report }
                editAndSend(model, home, "First")
                advanceUntilIdle()
                if (editBody) model.edit(home, "Changed")
                model.editVisualization(home) { charts }
                advanceUntilIdle()
                val file = attachmentRef()
                service.draftRead = {
                    draftDocument(listOf(textDraftPart(incoming), file.draftPart()), listOf(file))
                }
                val reopened = openIdle(create, home, replace = true)
                val expected =
                    when {
                        editBody -> "Changed"
                        incoming == "First" -> "First"
                        else -> "First\n\nWeb"
                    }
                assertEquals(expected, reopened.entry(home).text)
                assertEquals(
                    listOfNotNull(
                        charts.part(),
                        textDraftPart(expected),
                        file.draftPart().takeUnless { editBody },
                    ),
                    service.drafts.getValue(ServerDraftTarget()).messageParts(),
                )
            }
        }
    }

    @Test
    fun clearingBeforeTheFirstReadCompletesDoesNotEraseTheWebMessage() =
        check { service, _, create ->
            val gate = service.gate()
            service.draftRead = {
                gate.await()
                draftDocument(listOf(context(webReport), textDraftPart("Web")), emptyList())
            }
            val model = openModel(create)
            model.editVisualization(existing) { charts }
            model.editVisualization(existing) { VisualizationSelection() }
            gate.complete(Unit)
            advanceUntilIdle()
            assertEquals("Web", model.entry().text)
            assertEquals(plainDraftDocument("Web"), service.drafts[remote])
        }

    @Test
    fun mixedPrivateAndFutureSelectionsRemainProtectedAgainstPartialWrites() =
        check { service, _, create ->
            val protected =
                draftDocument(
                    listOf(context("Private instructions\n\n$webReport"), textDraftPart("Web")),
                    emptyList(),
                )
            service.drafts[remote] = protected
            val model = openIdle(create)
            assertEquals(ComposerSync.Unsupported, model.sync())
            model.edit(existing, "Local")
            model.editVisualization(existing) { charts }
            advanceUntilIdle()
            assertEquals(protected, service.drafts[remote])
            assertEquals("Local", model.entry().text)
            assertNull(model.uiState.value.draft(existing)?.visualization)
            val future =
                context(webReport.replace("chart types: line", "chart types: line, future"))
            assertNull(draftDocument(listOf(future), emptyList()).editableContent())
            assertNull(
                draftDocument(listOf(report.part(), charts.part()), emptyList()).editableContent(),
            )
        }

    @Test
    fun selectionAloneSurvivesAnOfflineJournalReopenWithoutMakingSendAvailable() =
        check { service, store, create ->
            service.draftRead = { throw networkError() }
            val model = openIdle(create)
            model.editVisualization(existing) { charts }
            advanceUntilIdle()
            assertFalse(model.canSend())
            assertEquals(charts, store.journal().drafts.getValue(existing.key).visualization)
            val reopened = openIdle(create, replace = true)
            assertEquals(charts, reopened.uiState.value.draft(existing)?.visualization)
            reopened.editVisualization(existing) { VisualizationSelection() }
            advanceUntilIdle()
            assertFalse(store.journal().drafts.getValue(existing.key).hasContent)
        }

    @Test
    fun offlineSelectionMergesWithTheUnseenWebDraftOnlyUntilTheBodyIsEdited() {
        for (editBody in listOf(false, true)) {
            check { service, _, create ->
                val file = attachmentRef()
                val body = listOf(textDraftPart("Web"), file.draftPart())
                val read = service.draftRead
                service.draftRead = { throw networkError() }
                val model = openIdle(create)
                model.editVisualization(existing) { report }
                if (editBody) model.edit(existing, "Android")
                model.editVisualization(existing) { charts }
                advanceUntilIdle()

                service.drafts[remote] =
                    if (editBody) plainDraftDocument("Web")
                    else draftDocument(listOf(context(webReport)) + body, listOf(file))
                service.draftRead = read
                val reopened = openIdle(create, replace = true)
                val saved = checkNotNull(service.drafts[remote])
                val expected = if (editBody) listOf(textDraftPart("Android")) else body
                assertEquals(listOf(charts.part()) + expected, saved.messageParts())
                if (!editBody) assertEquals(listOf(file), saved.attachmentReferences())
                assertEquals(if (editBody) "Android" else "Web", reopened.entry().text)
                assertEquals(charts, reopened.uiState.value.draft(existing)?.visualization)
            }
        }
    }

    @Test
    fun retryUsesTheFrozenMessageAndLeavesTheNextSelectionAlone() =
        checkOpened { service, _, model ->
            val response = service.gate()
            service.write = {
                response.await()
                throw httpError(422)
            }
            model.editVisualization(existing) { report }
            editAndSend(model, existing, "Trend")
            val preview = model.messages().single()
            assertEquals(report, preview.visualization)
            assertEquals("Trend", preview.text)
            model.editVisualization(existing) { charts }
            response.complete(Unit)
            runCurrent()
            assertEquals(TextDisposition.Rejected, model.messages().single().disposition)
            service.write = { AcceptedInput(CHAT_PERSONAL) }
            model.retryRejectedSend(CHAT_PERSONAL, preview.eventId)
            advanceUntilIdle()
            val original = service.requests.first()
            assertEquals(listOf(original, original), service.requests)
            assertEquals(
                wireMessage(listOf(context(webReport), textDraftPart("Trend"))),
                original.userMessage,
            )
            assertEquals(charts, model.uiState.value.draft(existing)?.visualization)
            assertEquals(charts, service.drafts[remote]?.editableContent()?.visualization)
            assertFalse(model.canSend())
        }

    @Test
    fun firstRejectionRestoresTheChoiceUnlessChangedOrClearedByTheFollowUp() {
        for (next in listOf(null, charts, VisualizationSelection())) {
            checkOpened(home) { service, _, model ->
                val response = service.gate()
                service.firstWrite = {
                    response.await()
                    throw httpError(422)
                }
                model.editVisualization(home) { report }
                editAndSend(model, home, "Trend")
                if (next != null) {
                    model.editVisualization(home) { charts }
                    model.editVisualization(home) { next }
                }
                response.complete(Unit)
                advanceUntilIdle()
                assertEquals("Trend", model.entry(home).text)
                assertEquals(
                    (next ?: report).nonEmpty(),
                    model.uiState.value.draft(home)?.visualization,
                )
            }
        }
    }

    @Test
    fun acceptanceMovesASelectionOnlyFollowUpToTheCreatedChat() =
        checkOpened(home) { service, _, model ->
            val response = service.gate()
            service.firstWrite = {
                response.await()
                AcceptedInput(it.clientThreadId)
            }
            model.editVisualization(home) { report }
            editAndSend(model, home, "First")
            model.editVisualization(home) { charts }
            response.complete(Unit)
            advanceUntilIdle()
            val request = service.firstInputs.single()
            assertEquals(
                wireMessage(listOf(context(webReport), textDraftPart("First"))),
                request.userMessage,
            )
            val created = ComposerTarget(request.clientThreadId)
            assertEquals(charts, model.uiState.value.draft(created)?.visualization)
            assertNull(model.uiState.value.journal?.drafts?.get("new:")?.visualization)
        }
}
