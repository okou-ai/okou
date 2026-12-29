package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.generated.*
import ai.okou.android.api.httpError
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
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
    fun remoteContextIsNeverAdoptedAsAPickerChoiceOrRewritten() {
        for (info in listOf(webReport, "Private instructions\n\n$webReport")) {
            check { service, _, create ->
                val structuredParts = listOf(context(info), textDraftPart("Web"))
                val protected = plainDraftDocument("Web", structuredParts = structuredParts)
                service.drafts[remote] = protected
                val model = openIdle(create)
                assertEquals(ComposerSync.Unsupported, model.sync())
                model.edit(existing, "Local")
                settleAfter { model.editVisualization(existing) { charts } }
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
            val response = service.holdWrite { AcceptedInput(CHAT_PERSONAL) }
            runStep { model.send(existing) }
            assertNull(model.uiState.value.visualization(existing))
            assertEquals(report, model.messages().single().visualization)
            val reopened = openIdle(create, replace = true)
            assertEquals("Saved", reopened.entry().text)
            assertEquals(report, reopened.uiState.value.visualization(existing))
            assertEquals(1, service.requests.size)
        }

    @Test
    fun firstRejectionRestoresTheChoiceUnlessChangedOrClearedByTheFollowUp() {
        for (next in listOf(null, charts, VisualizationSelection())) {
            checkOpened(home) { service, _, model ->
                val response = service.holdFirstInput { throw httpError(422) }
                model.editVisualization(home) { report }
                editAndSend(model, home, "Trend")
                if (next != null) {
                    model.editVisualization(home) { charts }
                    model.editVisualization(home) { next }
                }
                settleAfter { response.complete(Unit) }
                assertEquals("Trend", model.entry(home).text)
                assertEquals((next ?: report).nonEmpty(), model.uiState.value.visualization(home))
            }
        }
    }
}
