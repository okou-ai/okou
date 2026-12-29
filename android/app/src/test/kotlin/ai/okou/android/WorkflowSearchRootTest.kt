package ai.okou.android

import ai.okou.android.chat.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.text.*
import androidx.compose.ui.unit.*
import java.util.concurrent.atomic.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.*
import org.junit.*
import org.junit.Assert.*
import org.robolectric.annotation.*

internal class WorkflowSearchRootTest : WorkflowRootTestFixture() {
    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun wideUnsavedWorkflowEditPromptsDiscardWhenSwitchingHubChipOrClosing() {
        openEditInstructions()
        desc("Purpose").performTextReplacement("Updated purpose")
        selectTab("Artifacts")
        text(discardMessage(app.fixture.releaseTitle)).assertIsDisplayed()
        text("Cancel").clickAndExpect { tag("search_type_Workflows").assertIsSelected() }
        desc("Purpose").assertTextContains("Updated purpose")
        selectTab("Artifacts")
        text("Discard").clickAndExpect { tag("search_type_Artifacts").assertIsSelected() }
        tag("artifact_catalog").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h800dp")
    fun discardingAnEditBeforeOpeningMessagesFocusesTheBlankQuery() {
        openEditInstructions()
        desc("Purpose").performTextReplacement("Updated purpose")
        selectTab("Messages")
        text("Discard").clickAndExpect { tag("search_type_Messages").assertIsSelected() }
        waitExists(hasTestTag("chat_search_query") and isFocused())
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun keywordEmptyStatesAlignAcrossWorkspaceSearchCategories() {
        ArtifactApiFixture(app.fixture.chats).install()
        app.gate.countDown()
        awaitTag("workspace_search_entry").performClick()
        tag("chat_search_query").performTextReplacement("unmatched-item")
        fun emptyTabArt(tab: String, title: String): DpRect {
            selectTab(tab)
            waitFor(title)
            return tag("content-empty-illustration").displayedBounds()
        }
        // Copy and action are centred with the art, so longer copy moves the art up a little.
        fun center(art: DpRect, action: String) =
            (art.top + node(hasText(action) and hasClickAction()).bounds().bottom).value / 2
        val chats = emptyTabArt("Chats", "Try another search.")
        val chatsCenter = center(chats, "Search all types")
        val tabBounds =
            listOf("Messages", "Artifacts", "Workflows", "Connectors").associateWith { tab ->
                val title =
                    if (tab == "Messages") "Recent messages may take time to appear in search."
                    else "No matching ${tab.lowercase()}"
                val bounds = emptyTabArt(tab, title)
                if (tab == "Workflows") tag("workflow_create").assertDoesNotExist()
                if (tab == "Connectors") tag("connector-new-custom").assertDoesNotExist()
                val action =
                    when (tab) {
                        "Messages" -> "Search all types"
                        "Artifacts" -> "Clear search"
                        else -> "Clear search"
                    }
                assertEquals("$tab center", chatsCenter, center(bounds, action), 1f)
                assertEquals("$tab left", chats.left.value, bounds.left.value, 1f)
                assertEquals("$tab right", chats.right.value, bounds.right.value, 1f)
                bounds
            }
        val connectors = tabBounds.getValue("Connectors")
        // Clearing search into an empty filtered catalog restores the + New header row above the
        // centered illustration.
        for (option in listOf("Connected only", "Email")) {
            tag("connector_filter").performClick()
            node(hasText(option) and hasAnyAncestor(isPopup())).performClick()
        }
        waitFor("No matching connectors")
        tag("connector-new-custom").assertDoesNotExist()
        text("Clear search").clickAndExpect { waitFor("No connectors in this category") }
        tag("connector-new-custom").assertIsDisplayed()
        val clearedConnectors = tag("content-empty-illustration").displayedBounds()
        assertEquals(connectors.left.value, clearedConnectors.left.value, 1f)
        assertEquals(connectors.right.value, clearedConnectors.right.value, 1f)
        assertTrue(clearedConnectors.top.value > connectors.top.value)
    }
}
