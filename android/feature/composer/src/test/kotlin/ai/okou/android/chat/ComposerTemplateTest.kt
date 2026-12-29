package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.generated.*
import ai.okou.android.api.generated.BuiltinTemplatesPresentationsItemSupportedFormatsItem as PresentationFormat
import ai.okou.android.api.httpError
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class ComposerTemplateTest : ChatComposerModelTestFixture() {
    private val builtins = Json.decodeFromString<BuiltinTemplates>(ComposerTemplateFixture.Builtins)
    private val custom = Json.decodeFromString<UserTemplates>(ComposerTemplateFixture.Workspace)

    @Test
    fun presentationReferencesRespectTheCatalogFormats() {
        val deck = builtins.presentations.single()
        val htmlOnly = deck.copy(supportedFormats = listOf(PresentationFormat.HTML))
        val dual =
            deck.copy(supportedFormats = listOf(PresentationFormat.HTML, PresentationFormat.PPTX))

        fun outputFormat(item: BuiltinTemplatesPresentationsItem, pptx: Boolean): String {
            val choices = builtins.copy(presentations = listOf(item)).choices()
            val reference = choices.single { it.configurable }.reference(pptx)
            val selection = reference.template.getValue("selection").jsonObject
            return selection.getValue("outputFormat").jsonPrimitive.content
        }

        assertEquals("html", outputFormat(htmlOnly, pptx = true))
        for (item in listOf(dual, deck)) {
            assertEquals("html", outputFormat(item, pptx = false))
            assertEquals("pptx", outputFormat(item, pptx = true))
        }
    }

    @Test
    fun pendingImageCategoriesOnlyDelayRestrictedChoicesAndFinalResults() = runTest {
        val poster = builtins.choices().single { it.title == "Poster" }
        for (enabled in listOf(true, false, null)) {
            val categories = CompletableDeferred<Boolean>()
            val service = ComposerTemplateService({ builtins }, { custom })
            val catalog =
                ComposerTemplateCatalog(service, this, { true }, {}, { categories.await() })
            runStep { catalog.show() }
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
                ComposerTemplateService({ builtins }) {
                    if (denied) throw httpError(403)
                    visible
                },
                this,
                { current },
                {},
                { categories },
            )
        settleAfter { catalog.show() }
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
        settleAfter { catalog.refreshWorkspace() }
        assertTrue(catalog.state.workspace.failed)
        assertFalse(catalog.available(replacement))
        assertTrue(catalog.available(deck))
        catalog.close()
        assertTrue(catalog.state.builtins.items.isEmpty())
        categories = true
        settleAfter { catalog.show() }
        assertTrue(catalog.available(poster))
        current = false
        assertFalse(catalog.available(deck))
        catalog.close()
    }
}
