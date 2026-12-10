package ai.okou.android

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import androidx.navigationevent.DirectNavigationEventInput
import androidx.navigationevent.NavigationEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = ChatListApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class PrimaryPredictiveBackRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    fun phoneConversationPreviewsTheListAndCommitsToIt() {
        val input = startOnList()
        compose.onNodeWithText("Personal chat").performClick()
        val conversation = compose.onNodeWithTag("conversation")
        val original = conversation.getUnclippedBoundsInRoot()
        drag(input)
        assertTrue(conversation.getUnclippedBoundsInRoot().left > original.left + 5.dp)
        compose.onNodeWithTag("chat_list").assertDoesNotExist()
        compose.runOnIdle { input.backCancelled() }
        assertEquals(original, conversation.getUnclippedBoundsInRoot())

        drag(input)
        compose.runOnIdle { input.backCompleted() }
        compose.onNodeWithTag("chat_list").assertIsDisplayed()
        conversation.assertDoesNotExist()
    }

    @Test
    fun newChatReturnsToTheList() {
        val input = startOnList()
        compose.onNodeWithText("New chat").performClick()
        compose.onNodeWithText("New chat").assertIsDisplayed()
        drag(input)
        compose.runOnIdle { input.backCompleted() }
        compose.onNodeWithTag("chat_list").assertIsDisplayed()
    }

    @Test
    fun sourceSearchRemainsLiveUntilBackCompletes() {
        val input = startOnList()
        compose.onNodeWithTag("workspace_search_entry").performClick()
        val query = compose.onNodeWithTag("chat_search_query")
        query.performTextReplacement("personal")
        val expanded = query.getUnclippedBoundsInRoot()
        drag(input)
        assertTrue(query.getUnclippedBoundsInRoot().width < expanded.width)
        compose.runOnIdle { input.backCancelled() }
        query.assertTextContains("personal")
        assertEquals(expanded, query.getUnclippedBoundsInRoot())
        drag(input)
        compose.runOnIdle { input.backCompleted() }
        compose.onNodeWithTag("chat_list").assertIsDisplayed()
        query.assertDoesNotExist()
    }

    @Test
    fun recreatedSettingsDetailPopsToLicensesThenSettingsAndWorkspace() {
        startOnList()
        compose.openChatListSettings()
        compose.onNodeWithText("Open source licenses").performScrollTo().performClick()
        val searchLabel = compose.activity.getString(R.string.settings_licenses_search)
        val search = compose.onNodeWithContentDescription(searchLabel)
        waitUntilMainIdle(10_000) {
            compose.onAllNodesWithContentDescription(searchLabel).fetchSemanticsNodes().isNotEmpty()
        }
        search.performTextReplacement("com.google.accompanist:accompanist-drawablepainter")
        compose.onNodeWithText("Accompanist Drawable Painter library").performClick()
        compose.onNodeWithText("License text").assertIsDisplayed()

        compose.activityRule.scenario.recreate()
        awaitText("License text")
        val input = attachBackInput()
        drag(input)
        compose.runOnIdle { input.backCompleted() }
        search.assertTextContains("com.google.accompanist:accompanist-drawablepainter")
        drag(input)
        compose.runOnIdle { input.backCompleted() }
        compose.onNodeWithText("Open source licenses").performScrollTo().assertIsDisplayed()
        drag(input)
        compose.runOnIdle { input.backCompleted() }
        compose.onNodeWithTag("chat_list").assertIsDisplayed()
    }

    @Test
    fun findKeepsItsExistingBackPriorityOverThePhoneStack() {
        app.fixture.historyReply = "Launch checklist"
        val input = startOnList()
        compose.onNodeWithText("Personal chat").performClick()
        awaitText("Launch checklist")
        compose.onNodeWithContentDescription("Chat actions").performClick()
        compose.onNodeWithText("Find messages").performClick()
        val find = compose.onNodeWithTag("conversation_find")
        val before = find.getUnclippedBoundsInRoot()
        drag(input)
        assertEquals(before, find.getUnclippedBoundsInRoot())
        compose.runOnIdle { input.backCompleted() }
        compose.onNodeWithTag("conversation").assertIsDisplayed()
        find.assertDoesNotExist()
    }

    private fun startOnList(): DirectNavigationEventInput {
        app.responseGate.countDown()
        awaitText("Personal chat")
        return attachBackInput()
    }

    private fun attachBackInput() =
        DirectNavigationEventInput().also { input ->
            compose.runOnIdle { compose.activity.navigationEventDispatcher.addInput(input) }
        }

    private fun drag(input: DirectNavigationEventInput) {
        compose.runOnIdle {
            input.backStarted(NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT))
            input.backProgressed(
                NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT, progress = 0.62f),
            )
        }
    }
}
