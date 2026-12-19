package ai.okou.android

import ai.okou.android.feature.settings.R as SettingsR
import android.view.KeyEvent
import android.view.WindowManager
import android.view.inspector.WindowInspector
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import androidx.navigationevent.DirectNavigationEventInput
import androidx.navigationevent.NavigationEvent
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
    @Config(sdk = [32])
    fun chatActionsMenuTakesBackBeforeTheConversationMoves() {
        app.responseGate.countDown()
        awaitText("Personal chat")
        compose.onNodeWithText("Personal chat").performClick()
        val conversation = compose.onNodeWithTag("conversation")
        compose.onNodeWithContentDescription("Chat actions").performClick()
        val popup = compose.onNodeWithTag("workspace_popup").assertIsDisplayed()
        val bounds = conversation.getUnclippedBoundsInRoot()

        compose.runOnIdle {
            val window =
                WindowInspector.getGlobalWindowViews().single {
                    (it.layoutParams as? WindowManager.LayoutParams)?.type ==
                        WindowManager.LayoutParams.TYPE_APPLICATION_SUB_PANEL
                }
            for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                assertTrue(window.dispatchKeyEvent(KeyEvent(action, KeyEvent.KEYCODE_BACK)))
            }
        }
        assertEquals(bounds, conversation.getUnclippedBoundsInRoot())
        popup.assertDoesNotExist()
        conversation.assertIsDisplayed()
    }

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
    fun phoneSearchRevealsHomeAfterReturningFromAChatResult() {
        val input = startOnList()
        val titleBounds = compose.onNodeWithText("Personal chat").fetchSemanticsNode().boundsInRoot
        val home = compose.onRoot().captureToImage().toPixelMap()
        val titleXs = titleBounds.left.toInt() until titleBounds.right.toInt()
        val titleYs = titleBounds.top.toInt() until titleBounds.bottom.toInt()
        val background = home[titleXs.last, titleYs.last].luminance()
        val (inkX, inkY) =
            titleYs
                .flatMap { y -> titleXs.map { x -> x to y } }
                .maxBy { (x, y) -> abs(home[x, y].luminance() - background) }
        val titleInk = home[inkX, inkY].luminance()
        assertTrue(abs(titleInk - background) > 0.25f)
        compose.onNodeWithTag("workspace_search_entry").performClick()
        val query = compose.onNodeWithTag("chat_search_query")
        query.performTextReplacement("personal")
        awaitText("Personal chat")
        compose.onNodeWithText("Personal chat").performClick()
        compose.onNodeWithTag("conversation").assertIsDisplayed()
        query.assertDoesNotExist()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        query.assertIsDisplayed().assertTextContains("personal")

        val expanded = query.getUnclippedBoundsInRoot()
        drag(input)
        val dragging = query.getUnclippedBoundsInRoot()
        assertTrue(
            "Expected Search to contract from $expanded, saw $dragging",
            dragging.width < expanded.width,
        )
        val preview = compose.onRoot().captureToImage().toPixelMap()
        assertEquals(
            "Home chat title during the drag",
            titleInk,
            preview[inkX, inkY].luminance(),
            0.12f,
        )
        compose.runOnIdle { input.backCancelled() }
        query.assertTextContains("personal")
        assertEquals(expanded, query.getUnclippedBoundsInRoot())
        drag(input)
        compose.runOnIdle { input.backCompleted() }
        compose.onNodeWithTag("chat_list").assertIsDisplayed()
        query.assertDoesNotExist()
    }

    @Test
    fun recreatedSearchRevealsHomeAndKeepsItsQueryDuringBack() {
        startOnList()
        compose.onNodeWithTag("workspace_search_entry").performClick()
        compose.onNodeWithTag("chat_search_query").performTextReplacement("personal")
        compose.activityRule.scenario.recreate()
        val query = compose.onNodeWithTag("chat_search_query")
        waitUntilMainIdle(10_000) {
            compose.onAllNodesWithTag("chat_search_query").fetchSemanticsNodes().isNotEmpty()
        }
        query.assertTextContains("personal")
        val expanded = query.getUnclippedBoundsInRoot()
        val input = attachBackInput()
        drag(input)
        assertTrue(query.getUnclippedBoundsInRoot().width < expanded.width)
        query.assertTextContains("personal")
        compose.onNodeWithTag("chat_list").assertDoesNotExist()
        compose.runOnIdle { input.backCompleted() }
        compose.onNodeWithTag("chat_list").assertIsDisplayed()
    }

    @Test
    fun recreatedSettingsDetailPopsToLicensesThenSettingsAndWorkspace() {
        startOnList()
        compose.openChatListSettings()
        compose.onNodeWithText("Open source licenses").performScrollTo().performClick()
        val searchLabel = compose.activity.getString(SettingsR.string.settings_licenses_search)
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
    fun findMatchReturnsToResultsAndSlidingBackCancellationKeepsTheQuery() {
        val input = openFindMatch()
        val find = compose.onNodeWithTag("conversation_find")
        val query = compose.onNodeWithTag("conversation_find_query")
        val conversation = compose.onNodeWithTag("conversation")
        val matchBounds = conversation.getUnclippedBoundsInRoot()
        drag(input)
        val draggedMatch = conversation.getUnclippedBoundsInRoot()
        assertTrue(
            "Expected Find match conversation to slide right from $matchBounds, saw $draggedMatch",
            draggedMatch.left > matchBounds.left + 5.dp,
        )
        assertEquals(matchBounds.width.value, draggedMatch.width.value, 0.5f)
        val revealedFind =
            compose
                .onNodeWithTag("conversation_find", useUnmergedTree = true)
                .getUnclippedBoundsInRoot()
        assertTrue(
            "Expected Find results underlay to parallax left of $matchBounds, saw $revealedFind",
            revealedFind.left < matchBounds.left,
        )
        compose.runOnIdle { input.backCancelled() }
        assertEquals(matchBounds, conversation.getUnclippedBoundsInRoot())
        compose.onNodeWithTag("conversation_find", useUnmergedTree = true).assertDoesNotExist()
        drag(input)
        compose.runOnIdle { input.backCompleted() }
        query.assertTextContains("checklist")

        val before = find.getUnclippedBoundsInRoot()
        drag(input)
        val dragged = find.getUnclippedBoundsInRoot()
        assertTrue(
            "Expected Find results to slide right from $before, saw $dragged",
            dragged.left > before.left + 5.dp,
        )
        assertEquals(before.width.value, dragged.width.value, 0.5f)
        val revealedUnderlay =
            compose.onNodeWithTag("conversation", useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertTrue(
            "Expected conversation underlay to parallax left of $before, saw $revealedUnderlay",
            revealedUnderlay.left < before.left,
        )
        conversation.assertDoesNotExist()
        compose.runOnIdle { input.backCancelled() }
        query.assertTextContains("checklist")
        assertEquals(before, find.getUnclippedBoundsInRoot())
        compose.onNodeWithTag("conversation", useUnmergedTree = true).assertDoesNotExist()
        drag(input)
        compose.runOnIdle { input.backCompleted() }
        conversation.assertIsDisplayed()
        find.assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h1000dp")
    fun openingSettingsCancelsPendingReplyMediaWhileTheConversationStaysMounted() {
        val fixture = InlineImageFixture(app.fixture)
        fixture.install(earlier = false)
        val input = startOnList()
        compose.onNodeWithText("Personal chat").performClick()
        val image = hasContentDescription(fixture.readyAlt) and hasClickAction()
        compose.waitUntilExactlyOneExists(image, 8_000)
        val settings =
            compose
                .onNodeWithContentDescription("Settings")
                .fetchSemanticsNode()
                .config[SemanticsActions.OnClick]
                .action
        compose.onNode(image).performSemanticsAction(SemanticsActions.OnClick) { click ->
            assertTrue(click())
            assertTrue(checkNotNull(settings)())
        }
        awaitText("Settings")
        compose.runOnIdle { assertNull(ready.chatArtifacts.previewVisit) }

        drag(input)
        compose.runOnIdle { input.backCompleted() }
        compose.waitUntilExactlyOneExists(image, 8_000)
        compose.onNodeWithTag("artifact_image_transform").assertDoesNotExist()
        compose.onNode(image).performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_image_transform"), 8_000)
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun openingSettingsDuringBackFromAFindMatchRetiresTheOldGesture() {
        val input = openFindMatch()
        val hit = compose.onNodeWithTag("conversation_find_hit").assertIsDisplayed()

        drag(input)
        compose.openChatListSettings()
        val settings = compose.onNodeWithText("Settings").assertIsDisplayed()
        compose.runOnIdle { input.backCompleted() }
        settings.assertIsDisplayed()

        drag(input)
        compose.runOnIdle { input.backCompleted() }
        hit.assertIsDisplayed()
        drag(input)
        compose.runOnIdle { input.backCompleted() }
        compose.onNodeWithTag("conversation_find_query").assertTextContains("checklist")
    }

    @Test
    fun openingResourcesDuringBackFromAFindMatchKeepsTheMatchOnReturn() {
        val input = openChatActionDuringBackFromMatch("Chat resources")
        val resources = compose.onNodeWithTag("chat_artifact_resources").assertIsDisplayed()
        compose.runOnIdle { input.backCompleted() }
        resources.assertIsDisplayed()

        val initial = resources.getUnclippedBoundsInRoot()
        drag(input)
        val dragged = resources.getUnclippedBoundsInRoot()
        assertTrue(dragged.left > initial.left)
        assertEquals(initial.width.value, dragged.width.value, 0.5f)
        compose.runOnIdle { input.backCompleted() }
        assertBackFromMatchReturnsToResults(input)
    }

    @Test
    fun openingShareDuringBackFromAFindMatchRetiresTheOldGesture() {
        val input = openChatActionDuringBackFromMatch("Share conversation")
        val selection = compose.onNodeWithText("Selected: 0").assertIsDisplayed()
        compose.runOnIdle { input.backCompleted() }
        selection.assertIsDisplayed()

        drag(input)
        compose.runOnIdle { input.backCompleted() }
        selection.assertDoesNotExist()
        assertBackFromMatchReturnsToResults(input)
    }

    private fun openChatActionDuringBackFromMatch(action: String): DirectNavigationEventInput {
        val input = openFindMatch()
        compose.onNodeWithTag("conversation_find_hit").assertIsDisplayed()
        drag(input)
        // Predictive drag shifts the trailing actions button off-viewport on a 400dp screen;
        // invoke its semantics action directly to test retiring an in-progress drag mid-gesture.
        compose
            .onNodeWithContentDescription("Chat actions")
            .performSemanticsAction(SemanticsActions.OnClick)
        compose.onNodeWithText(action).performClick()
        return input
    }

    private fun assertBackFromMatchReturnsToResults(input: DirectNavigationEventInput) {
        compose.onNodeWithTag("conversation").assertIsDisplayed()
        drag(input)
        compose.runOnIdle { input.backCompleted() }
        compose.onNodeWithTag("conversation_find_query").assertTextContains("checklist")
    }

    private fun openFindMatch(): DirectNavigationEventInput {
        app.fixture.historyReply = "Launch checklist"
        val input = startOnList()
        compose.onNodeWithText("Personal chat").performClick()
        awaitText("Launch checklist")
        compose.onNodeWithContentDescription("Chat actions").performClick()
        compose.onNodeWithText("Find messages").performClick()
        compose.onNodeWithTag("conversation_find_query").performTextReplacement("checklist")
        compose.waitUntilExactlyOneExists(hasFindMatchCount(1), 10_000)
        compose
            .onNode(hasText("Launch checklist", substring = true) and hasClickAction())
            .performClick()
        return input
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
