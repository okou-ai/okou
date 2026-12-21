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
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = ChatListApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class PrimaryPredictiveBackRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    @Config(sdk = [32])
    fun chatActionsMenuTakesBackBeforeTheConversationMoves() {
        shadowOf(app)
            .grantPermissions("${app.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        startOnList()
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
        val back = startBack()
        compose.onNodeWithText("Personal chat").performClick()
        val conversation = compose.onNodeWithTag("conversation")
        val original = conversation.getUnclippedBoundsInRoot()
        back.drag()
        assertTrue(conversation.getUnclippedBoundsInRoot().left > original.left + 5.dp)
        compose.onNodeWithTag("chat_list").assertDoesNotExist()
        back.cancel()
        assertEquals(original, conversation.getUnclippedBoundsInRoot())

        back.dragCommit()
        compose.onNodeWithTag("chat_list").assertIsDisplayed()
        conversation.assertDoesNotExist()
    }

    @Test
    fun newChatReturnsToTheList() {
        val back = startBack()
        compose.onNodeWithText("New chat").performClick()
        compose.onNodeWithText("New chat").assertIsDisplayed()
        back.dragCommit()
        compose.onNodeWithTag("chat_list").assertIsDisplayed()
    }

    @Test
    fun phoneSearchRevealsHomeAfterReturningFromAChatResult() {
        val back = startBack()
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
        back.drag()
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
        back.cancel()
        query.assertTextContains("personal")
        assertEquals(expanded, query.getUnclippedBoundsInRoot())
        back.dragCommit()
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
        val back = PredictiveBackGesture(compose)
        back.drag()
        assertTrue(query.getUnclippedBoundsInRoot().width < expanded.width)
        query.assertTextContains("personal")
        compose.onNodeWithTag("chat_list").assertDoesNotExist()
        back.commit()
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
        val back = PredictiveBackGesture(compose)
        back.dragCommit()
        search.assertTextContains("com.google.accompanist:accompanist-drawablepainter")
        back.dragCommit()
        compose.onNodeWithText("Open source licenses").performScrollTo().assertIsDisplayed()
        back.dragCommit()
        compose.onNodeWithTag("chat_list").assertIsDisplayed()
    }

    @Test
    fun findMatchReturnsToResultsAndSlidingBackCancellationKeepsTheQuery() {
        val back = openFindMatch()
        val find = compose.onNodeWithTag("conversation_find")
        val query = compose.onNodeWithTag("conversation_find_query")
        val conversation = compose.onNodeWithTag("conversation")
        val matchBounds = conversation.getUnclippedBoundsInRoot()
        back.drag()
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
        back.cancel()
        assertEquals(matchBounds, conversation.getUnclippedBoundsInRoot())
        compose.onNodeWithTag("conversation_find", useUnmergedTree = true).assertDoesNotExist()
        back.dragCommit()
        query.assertTextContains("checklist")

        val before = find.getUnclippedBoundsInRoot()
        back.drag()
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
        back.cancel()
        query.assertTextContains("checklist")
        assertEquals(before, find.getUnclippedBoundsInRoot())
        compose.onNodeWithTag("conversation", useUnmergedTree = true).assertDoesNotExist()
        back.dragCommit()
        conversation.assertIsDisplayed()
        find.assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h1000dp")
    fun openingSettingsCancelsPendingReplyMediaWhileTheConversationStaysMounted() {
        val fixture = InlineImageFixture(app.fixture)
        fixture.install(earlier = false)
        val back = startBack()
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

        back.dragCommit()
        compose.waitUntilExactlyOneExists(image, 8_000)
        compose.onNodeWithTag("artifact_image_transform").assertDoesNotExist()
        compose.onNode(image).performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_image_transform"), 8_000)
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun openingSettingsDuringBackFromAFindMatchRetiresTheOldGesture() {
        val back = openFindMatch()
        val hit = compose.onNodeWithTag("conversation_find_hit").assertIsDisplayed()

        back.drag()
        compose.openChatListSettings()
        val settings = compose.onNodeWithText("Settings").assertIsDisplayed()
        back.commit()
        settings.assertIsDisplayed()

        back.dragCommit()
        hit.assertIsDisplayed()
        back.dragCommit()
        compose.onNodeWithTag("conversation_find_query").assertTextContains("checklist")
    }

    @Test
    fun openingResourcesDuringBackFromAFindMatchKeepsTheMatchOnReturn() {
        val back = openChatActionDuringBackFromMatch("Chat resources")
        val resources = compose.onNodeWithTag("chat_artifact_resources").assertIsDisplayed()
        back.commit()
        resources.assertIsDisplayed()

        val initial = resources.getUnclippedBoundsInRoot()
        back.drag()
        val dragged = resources.getUnclippedBoundsInRoot()
        assertTrue(dragged.left > initial.left)
        assertEquals(initial.width.value, dragged.width.value, 0.5f)
        back.commit()
        assertBackFromMatchReturnsToResults(back)
    }

    @Test
    fun openingShareDuringBackFromAFindMatchRetiresTheOldGesture() {
        val back = openChatActionDuringBackFromMatch("Share conversation")
        val selection = compose.onNodeWithText("Selected: 0").assertIsDisplayed()
        back.commit()
        selection.assertIsDisplayed()

        back.dragCommit()
        selection.assertDoesNotExist()
        assertBackFromMatchReturnsToResults(back)
    }

    private fun openChatActionDuringBackFromMatch(action: String): PredictiveBackGesture {
        val back = openFindMatch()
        compose.onNodeWithTag("conversation_find_hit").assertIsDisplayed()
        back.drag()
        // Predictive drag shifts the trailing actions button off-viewport on a 400dp screen;
        // invoke its semantics action directly to test retiring an in-progress drag mid-gesture.
        compose
            .onNodeWithContentDescription("Chat actions")
            .performSemanticsAction(SemanticsActions.OnClick)
        compose.onNodeWithText(action).performClick()
        return back
    }

    private fun assertBackFromMatchReturnsToResults(back: PredictiveBackGesture) {
        compose.onNodeWithTag("conversation").assertIsDisplayed()
        back.dragCommit()
        compose.onNodeWithTag("conversation_find_query").assertTextContains("checklist")
    }

    private fun openFindMatch(): PredictiveBackGesture {
        app.fixture.historyReply = "Launch checklist"
        val back = startBack()
        compose.onNodeWithText("Personal chat").performClick()
        awaitText("Launch checklist")
        compose.onNodeWithContentDescription("Chat actions").performClick()
        compose.onNodeWithText("Find messages").performClick()
        compose.onNodeWithTag("conversation_find_query").performTextReplacement("checklist")
        compose.waitUntilExactlyOneExists(hasFindMatchCount(1), 10_000)
        compose
            .onNode(hasText("Launch checklist", substring = true) and hasClickAction())
            .performClick()
        return back
    }

    private fun startOnList() {
        app.responseGate.countDown()
        awaitText("Personal chat")
    }

    private fun startBack(): PredictiveBackGesture {
        startOnList()
        return PredictiveBackGesture(compose)
    }

    private fun PredictiveBackGesture.drag() = start(progress = 0.62f)

    private fun PredictiveBackGesture.dragCommit() {
        drag()
        commit()
    }
}
