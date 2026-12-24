package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ComposerTemplateFixture
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.BuiltinTemplates
import ai.okou.android.api.generated.UserTemplates
import ai.okou.android.api.httpError
import androidx.compose.ui.text.TextRange
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class ComposerTemplateTest : ChatComposerModelTestFixture() {
    private val builtins = Json.decodeFromString<BuiltinTemplates>(ComposerTemplateFixture.Builtins)
    private val custom = Json.decodeFromString<UserTemplates>(ComposerTemplateFixture.Workspace)
    private val remote = ServerDraftTarget(CHAT_PERSONAL)

    @Test
    fun everyCatalogGroupUsesItsPublicSelectionAndOnlyConfigurableDecksSendColor() {
        fun expected(type: String, selection: String) =
            Json.parseToJsonElement("""{"type":"$type","selection":{$selection}}""")
        val variable = builtins.presentations.single()
        val fixed = variable.copy(templateId = "fixed", cardPreviewImagesByTheme = emptyMap())
        val missing = variable.copy(templateId = "missing", colorSystemId = "color-system:gone")
        val items = builtins.copy(presentations = listOf(variable, fixed, missing)).choices()
        assertEquals(
            listOf(
                expected(
                    "presentation",
                    """"templateId":"deck:review","previewUrl":"https://example.org/deck","outputFormat":"html","colorSystemId":"color-system:ink"""",
                ),
                expected(
                    "presentation",
                    """"templateId":"fixed","previewUrl":"https://example.org/deck","outputFormat":"html"""",
                ),
                expected("document", """"documentTemplateId":"doc:brief""""),
                expected("illustration", """"illustrationStyleId":"style:Watercolor""""),
                expected("illustration", """"illustrationStyleId":"style:Poster""""),
                expected("illustration", """"illustrationStyleId":"style:Blueprint""""),
                expected("illustration", """"illustrationStyleId":"style:Product""""),
                expected("website", """"websiteTemplateId":"site:landing""""),
                expected("workflow", """"workflowTemplateId":"flow:daily""""),
                expected("custom", """"userTemplateId":"${ComposerTemplateFixture.CustomId}""""),
            ),
            (items + custom.choices()).map { item ->
                val ref = item.reference()
                assertEquals(ref, ref.messagePart().mentionTarget())
                ref.template
            },
        )
    }

    @Test
    fun pendingImageCategoriesOnlyDelayRestrictedChoicesAndFinalResults() = runTest {
        val poster = builtins.choices().single { it.title == "Poster" }
        for (enabled in listOf(true, false, null)) {
            val categories = CompletableDeferred<Boolean>()
            val catalog =
                ComposerTemplateCatalog(
                    ComposerTemplateService({ builtins }, { custom }),
                    this,
                    { true },
                    {},
                    { categories.await() },
                )
            catalog.show()
            runCurrent()
            val partial = catalog.state
            assertFalse(partial.complete)
            assertTrue(partial.matching("Poster").isEmpty())
            assertFalse(catalog.available(poster))
            assertTrue(catalog.available(partial.matching("Watercolor").single()))
            assertTrue(catalog.available(partial.matching("Lin").single()))

            if (enabled == null) categories.completeExceptionally(httpError(403))
            else categories.complete(enabled)
            advanceUntilIdle()
            assertTrue(catalog.state.complete)
            assertEquals(enabled == true, catalog.available(poster))
            assertEquals(
                if (enabled == true) listOf(poster) else emptyList(),
                catalog.state.matching("Poster"),
            )
            catalog.close()
        }
    }

    @Test
    fun aWorkspaceChangeInvalidatesTheOldIdEvenBeforeTheReadCompletes() = runTest {
        var current = true
        var visible = custom
        var denied = false
        var categories = false
        val catalog =
            ComposerTemplateCatalog(
                ComposerTemplateService(
                    { builtins },
                    {
                        if (denied) throw httpError(403)
                        visible
                    },
                ),
                this,
                { current },
                {},
                { categories },
            )
        catalog.show()
        advanceUntilIdle()
        val previous = catalog.state.workspace.items.single()
        val deck = catalog.state.builtins.items.first()
        val poster = builtins.choices().single { it.title == "Poster" }
        assertFalse(catalog.available(poster))
        assertTrue(catalog.state.builtins.items.any { it.title == "Watercolor" })
        assertTrue(catalog.available(previous))
        visible = listOf(custom.single().copy(id = "94275ba7-29a4-41c4-8248-b623171b1302"))
        catalog.refreshWorkspace()
        assertFalse(catalog.available(previous))
        advanceUntilIdle()
        val replacement = catalog.state.workspace.items.single()
        assertEquals(previous.title, replacement.title)
        assertFalse(catalog.available(previous))
        assertTrue(catalog.available(replacement))
        denied = true
        catalog.refreshWorkspace()
        advanceUntilIdle()
        assertTrue(catalog.state.workspace.failed)
        assertFalse(catalog.available(replacement))
        assertTrue(catalog.available(deck))
        catalog.close()
        assertTrue(catalog.state.builtins.items.isEmpty())
        categories = true
        catalog.show()
        advanceUntilIdle()
        assertTrue(catalog.available(poster))
        current = false
        assertFalse(catalog.available(deck))
        catalog.close()
    }

    @Test
    fun replacingOneEqualTitleAndRemovingAnotherPreservesPlainTextAndRestoresTheNewBinding() =
        check { service, _, create ->
            fun part(id: String) =
                Json.parseToJsonElement(
                        """{"type":"template","titleSnapshot":"Weekly Review","template":{"type":"document","selection":{"documentTemplateId":"$id"}}}""",
                    )
                    .jsonObject
            val lookalike = textDraftPart("Weekly Review ")
            val initial = listOf(lookalike, part("a"), part("b"))
            service.drafts[remote] = plainDraftDocument("Weekly Review ", structuredParts = initial)
            val model = openIdle(create)
            val web = model.uiState.value.inlineContent(existing)
            val first = web.mentions.first()
            val replacement = builtins.choices().first().reference(pptx = true, theme = "warm-sand")
            val result =
                web.atSelection(TextRange(first.start, first.end)).insertTemplate(replacement)
            assertEquals(web.text, result.content.text)
            model.edit(existing, result.content)
            advanceUntilIdle()
            assertEquals(
                listOf(lookalike, replacement.messagePart(), part("b")),
                service.drafts[remote]?.messageParts(),
            )
            val reopened = openIdle(create, replace = true)
            val restored = reopened.uiState.value.inlineContent(existing)
            assertEquals(replacement, restored.mentions.first().target)
            val second = restored.mentions.last()
            reopened.edit(existing, restored.replaceRange(second.start, second.end, ""))
            advanceUntilIdle()
            assertEquals(
                listOf(lookalike, replacement.messagePart()),
                service.drafts[remote]?.messageParts(),
            )
            assertTrue(service.requests.isEmpty())
        }

    @Test
    fun retryKeepsTheExactSelectedDeckAlongsideVisualizationAndSurroundingEdits() =
        checkOpened { service, _, model ->
            val preference = VisualizationSelection(VisualizationOutput.Report)
            model.editVisualization(existing) { preference }
            val deck = builtins.choices().first().reference(pptx = true, theme = "warm-sand")
            val edit = ComposerInlineContent("For !").atSelection(TextRange(4)).insertTemplate(deck)
            model.edit(existing, edit.content.replaceRange(0, 3, "Use"))
            advanceUntilIdle()
            assertTrue(service.requests.isEmpty())
            assertEquals(preference, model.uiState.value.visualization(existing))
            service.write = { throw httpError(422) }
            model.send(existing)
            runCurrent()
            val rejected = model.messages().single()
            assertEquals(TextDisposition.Rejected, rejected.disposition)
            service.write = { AcceptedInput(CHAT_PERSONAL) }
            model.retryRejectedSend(CHAT_PERSONAL, rejected.eventId)
            advanceUntilIdle()
            val original = service.requests.first()
            assertEquals(listOf(original, original), service.requests)
            val part =
                Json.parseToJsonElement(
                    """{"type":"template","titleSnapshot":"Weekly Review","template":{
                    "type":"presentation","selection":{"templateId":"deck:review",
                    "previewUrl":"https://example.org/deck","colorSystemId":"color-system:warm-sand",
                    "outputFormat":"pptx"}}}""",
                )
            assertEquals(
                JsonArray(
                    listOf(preference.part(), textDraftPart("Use "), part, textDraftPart("!")),
                ),
                Json.encodeToJsonElement(original.userMessage).jsonObject["parts"],
            )
            assertNull(model.uiState.value.visualization(existing))
        }
}
