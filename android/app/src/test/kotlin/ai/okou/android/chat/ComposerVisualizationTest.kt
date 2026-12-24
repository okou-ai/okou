package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CHAT_PROJECT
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
    fun choicesSurviveSwitchingAndReopenWithoutSavingSharedDraftsOrEnablingSend() =
        check { service, store, create ->
            val model = openIdle(create)
            model.editVisualization(existing) { charts }
            model.open(home)
            advanceUntilIdle()
            assertNull(model.uiState.value.visualization(home))
            model.editVisualization(home) { report }
            advanceUntilIdle()
            assertFalse(model.canSend(home))
            assertFalse(model.canSend())
            assertEquals(
                report,
                model.uiState.value.visualization(ComposerTarget(projectId = CHAT_PROJECT)),
            )
            assertEquals(
                mapOf(
                    existing.key to DraftVisualization(charts),
                    home.key to DraftVisualization(report),
                ),
                store.journal().visualizations,
            )
            assertTrue(service.drafts.isEmpty())
            assertTrue(service.requests.isEmpty())

            service.draftRead = { throw networkError() }
            val reopened = openIdle(create, replace = true)
            assertEquals(charts, reopened.uiState.value.visualization(existing))
            reopened.editVisualization(existing) { VisualizationSelection() }
            advanceUntilIdle()
            assertEquals(
                mapOf(home.key to DraftVisualization(report)),
                store.journal().visualizations,
            )
            assertTrue(service.drafts.isEmpty())
        }

    @Test
    fun webEditsAndLocalQuoteSavesKeepReferencesAndFilesButOnlySendIncludesTheChoice() =
        check { service, _, create ->
            val file = attachmentRef()
            val chat = ComposerMentionTarget.Chat(CHAT_PERSONAL, "Planning")
            val body = listOf(textDraftPart("Compare "), chat.messagePart(), file.draftPart())
            val model = openIdle(create)
            model.editVisualization(existing) { report }
            advanceUntilIdle()
            assertTrue(service.drafts.isEmpty())
            service.drafts[remote] = plainDraftDocument("Compare ", listOf(file), body)
            model.open(existing)
            advanceUntilIdle()
            assertEquals(report, model.uiState.value.visualization(existing))
            assertEquals(body, service.drafts[remote]?.messageParts())
            assertTrue(model.addFeedback(existing, ComposerFeedbackSelection("Quote")))
            advanceUntilIdle()
            val saved = checkNotNull(service.drafts[remote])
            val draft = checkNotNull(saved.editableContent())
            assertEquals("Quote", draft.feedbackBlocks.single().quote)
            assertEquals(chat, draft.textGaps.first().mentions.single().target)
            assertEquals(listOf(file), draft.attachments)
            model.send(existing)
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
            assertNull(model.uiState.value.visualization(existing))
        }

    @Test
    fun choicesDuringSignedReadSaveAndResetDoNotCauseCommitsOrChangeTheBody() =
        check { service, _, create ->
            val version = DraftReceiptSync(1, 1, "initial", "first")
            val read = service.gate()
            service.draftRead = {
                read.await()
                plainDraftDocument("Web") + ("sync" to Json.encodeToJsonElement(version))
            }
            val save = service.gate()
            val commits = mutableListOf<ComposerDraft>()
            service.draftCommit = { target, document ->
                assertEquals(remote, target)
                commits += document
                save.await()
                DraftReceipt(version.copy(revision = commits.size + 1L), refresh = false)
            }
            val model = openModel(create)
            model.editVisualization(existing) { charts }
            model.editVisualization(existing) { VisualizationSelection() }
            read.complete(Unit)
            advanceUntilIdle()
            assertEquals("Web", model.entry().text)
            assertTrue(commits.isEmpty())
            model.edit(existing, "Edited")
            advanceUntilIdle()
            assertEquals(listOf(textDraftPart("Edited")), commits.single().messageParts())
            model.editVisualization(existing) { charts }
            save.complete(Unit)
            advanceUntilIdle()
            assertEquals(1, commits.size)
            assertEquals(charts, model.uiState.value.visualization(existing))
            val response = service.gate()
            service.write = {
                response.await()
                AcceptedInput(CHAT_PERSONAL)
            }
            model.send(existing)
            runCurrent()
            model.editVisualization(existing) { report }
            response.complete(Unit)
            advanceUntilIdle()
            assertEquals(
                listOf(JsonPrimitive(false), JsonPrimitive(true)),
                commits.map { it["sent"] },
            )
            assertEquals(emptyList<JsonObject>(), commits.last().messageParts())
            assertEquals(report, model.uiState.value.visualization(existing))
            val message = service.requests.single().userMessage
            assertEquals(wireMessage(listOf(charts.part(), textDraftPart("Edited"))), message)
            val text = checkNotNull(charts.part().stringField("text"))
            assertTrue(text.contains("- Preferred output format: report\n"))
            assertTrue(
                text.endsWith(
                    "- User-selected output format: none\n- User-selected chart types: bar, line",
                ),
            )
        }

    @Test
    fun aChoiceDuringAPatchDoesNotOverwriteALaterWebEdit() = check { service, _, create ->
        val model = openIdle(create)
        val response = service.gate()
        service.draftWrite = { target, _ ->
            response.await()
            service.drafts[target] = plainDraftDocument("From Web")
        }
        model.edit(existing, "Saved")
        advanceUntilIdle()
        assertEquals("Saved", service.saves.single().second)
        model.editVisualization(existing) { report }
        model.open(existing)
        runCurrent()
        response.complete(Unit)
        advanceUntilIdle()
        assertEquals("From Web", model.entry().text)
        assertEquals(report, model.uiState.value.visualization(existing))
        assertEquals(plainDraftDocument("From Web"), service.drafts[remote])
        assertEquals(1, service.saves.size)
    }

    @Test
    fun remoteContextIsNeverAdoptedAsAPickerChoiceOrRewritten() {
        for (info in listOf(webReport, "Private instructions\n\n$webReport")) {
            check { service, _, create ->
                val protected =
                    plainDraftDocument(
                        "Web",
                        structuredParts = listOf(context(info), textDraftPart("Web")),
                    )
                service.drafts[remote] = protected
                val model = openIdle(create)
                assertEquals(ComposerSync.Unsupported, model.sync())
                model.edit(existing, "Local")
                model.editVisualization(existing) { charts }
                advanceUntilIdle()
                assertEquals(protected, service.drafts[remote])
                assertEquals("Local", model.entry().text)
                assertNull(model.uiState.value.visualization(existing))
            }
        }
    }

    @Test
    fun interruptedReplyReopensTheSavedChoiceWithoutReplayingTheRequest() =
        check { service, _, create ->
            service.drafts[remote] = plainDraftDocument("Saved")
            val model = openIdle(create)
            model.editVisualization(existing) { report }
            val response = service.gate()
            service.write = {
                response.await()
                AcceptedInput(CHAT_PERSONAL)
            }
            model.send(existing)
            runCurrent()
            assertNull(model.uiState.value.visualization(existing))
            assertEquals(report, model.messages().single().visualization)
            val reopened = openIdle(create, replace = true)
            assertEquals("Saved", reopened.entry().text)
            assertEquals(report, reopened.uiState.value.visualization(existing))
            assertEquals(1, service.requests.size)
        }

    @Test
    fun acceptanceClearsOnlyTheSubmittedChoiceEvenWhenTheSameChoiceIsPickedAgain() {
        for (pickAgain in listOf(false, true)) {
            checkOpened { service, store, model ->
                val response = service.gate()
                service.write = {
                    response.await()
                    AcceptedInput(CHAT_PERSONAL)
                }
                model.editVisualization(existing) { report }
                editAndSend(model, existing, "Trend")
                assertNull(model.uiState.value.visualization(existing))
                if (pickAgain) model.editVisualization(existing) { report }
                response.complete(Unit)
                advanceUntilIdle()
                val expected = report.takeIf { pickAgain }
                assertEquals(expected, model.uiState.value.visualization(existing))
                assertEquals(expected, store.journal().visualizations[existing.key]?.selection)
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
            assertEquals(charts, model.uiState.value.visualization(existing))
            assertTrue(service.drafts.values.all { it.messageParts().orEmpty().isEmpty() })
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
                    model.uiState.value.visualization(home),
                )
            }
        }
    }

    @Test
    fun followUpFromAnotherNewChatEntryStaysInTheWorkspace() =
        checkOpened(home) { service, store, model ->
            val response = service.holdFirstInput()
            editAndSend(model, home, "First")
            val project = ComposerTarget(projectId = CHAT_PROJECT)
            model.open(project)
            model.editVisualization(project) { charts }
            response.complete(Unit)
            advanceUntilIdle()
            val created = ComposerTarget(service.firstInputs.single().clientThreadId)
            assertNull(model.uiState.value.visualization(created))
            assertEquals(charts, model.uiState.value.visualization(project))
            assertEquals(
                mapOf(home.key to DraftVisualization(charts)),
                store.journal().visualizations,
            )
        }

    @Test
    fun acceptanceMovesOnlyTheFollowUpChoiceAndLeavesTheWorkspaceMessageInPlace() =
        check { service, store, create ->
            val workspace = ServerDraftTarget()
            val original = plainDraftDocument("Workspace", listOf(attachmentRef()))
            service.drafts[workspace] = original
            val read = service.gate()
            val readDraft = service.draftRead
            service.draftRead = {
                if (it == workspace) read.await()
                readDraft(it)
            }
            val response = service.holdFirstInput()
            val model = openModel(create, home)
            model.editVisualization(home) { report }
            editAndSend(model, home, "First")
            model.editVisualization(home) { charts }
            read.complete(Unit)
            runCurrent()
            response.complete(Unit)
            advanceUntilIdle()
            val request = service.firstInputs.single()
            assertEquals(
                wireMessage(listOf(context(webReport), textDraftPart("First"))),
                request.userMessage,
            )
            val created = ComposerTarget(request.clientThreadId)
            assertEquals(charts, model.uiState.value.visualization(created))
            assertEquals(
                mapOf(created.key to DraftVisualization(charts)),
                store.journal().visualizations,
            )
            assertEquals(mapOf(workspace to original), service.drafts)
            assertEquals(original, store.journal().drafts.getValue(home.key).draftDocument())
        }
}
