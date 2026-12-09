package ai.okou.android

import ai.okou.android.state.WorkspaceTarget
import android.graphics.Insets
import android.view.WindowInsets
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w1000dp-h800dp", application = ChatListApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class SecondaryPageMotionTest : ArtifactCatalogRootTestFixture() {
    @Test
    fun findKeepsItsHorizontalPositionWhileNavigatingAndChangingImeInsets() {
        app.fixture.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(
                historyEventWire(payload = """{"content":"Launch checklist"}"""),
            ),
        )
        app.responseGate.countDown()
        awaitText("Personal chat")
        compose.onNodeWithText("Personal chat").performClick()
        awaitText("Launch checklist")
        val conversation = compose.onNodeWithTag("conversation")
        val find = compose.onNodeWithTag("conversation_find")
        val chatList = compose.onNodeWithTag("chat_list")
        val listBounds = chatList.getUnclippedBoundsInRoot()
        val paneStart = conversation.getUnclippedBoundsInRoot().left

        compose.onNodeWithContentDescription("Chat actions").performClick()
        val findAction = compose.onNodeWithText("Find messages").assertIsDisplayed()
        checkPositionInMotion(find, paneStart, imeHeight = 210.dp) {
            findAction.performClick()
        }
        val query = compose.onNodeWithTag("conversation_find_query")
        query.performTextReplacement("checklist")
        awaitText("1 matching message")
        checkPositionInMotion(conversation, paneStart, imeHeight = 0.dp) {
            compose
                .onNode(hasText("Launch checklist", substring = true) and hasClickAction())
                .performClick()
        }
        checkPositionInMotion(find, paneStart) {
            compose.onNodeWithContentDescription("Back").performClick()
        }
        query.assertTextContains("checklist")
        checkPositionInMotion(conversation, paneStart) {
            compose.onNodeWithContentDescription("Back").performClick()
        }
        assertEquals(listBounds, chatList.getUnclippedBoundsInRoot())
    }

    private fun checkPositionInMotion(
        target: SemanticsNodeInteraction,
        settledStart: Dp,
        imeHeight: Dp? = null,
        navigate: () -> Unit,
    ) {
        compose.mainClock.autoAdvance = false
        try {
            navigate()
            compose.mainClock.advanceTimeBy(48)
            if (imeHeight != null) {
                val height = with(compose.density) { imeHeight.roundToPx() }
                compose.runOnIdle {
                    val ime = WindowInsets.Type.ime()
                    compose.activity.window.decorView.dispatchApplyWindowInsets(
                        WindowInsets.Builder()
                            .setInsets(ime, Insets.of(0, 0, 0, height))
                            .setVisible(ime, height > 0)
                            .build(),
                    )
                }
                compose.mainClock.advanceTimeByFrame()
            }
            assertEquals(
                settledStart.value,
                target.getUnclippedBoundsInRoot().left.value,
                1f,
            )
        } finally {
            compose.mainClock.autoAdvance = true
        }
        target.assertIsDisplayed()
    }
}

internal class SecondaryPageDirectionTest {
    private val original = WorkspaceTarget.Chat("original")
    private val peer = WorkspaceTarget.Chat("peer")

    @Test
    fun contextualLinksPushAndPopAfterTheReturnHistoryReachesItsLimit() {
        val origin = main(original, linkDepth = 16)
        val destination = main(peer, linkDepth = 17)
        assertEquals(
            WorkspacePageTransition(WorkspacePageDirection.Push),
            workspaceDetailTransition(origin, destination),
        )
        assertEquals(
            WorkspacePageTransition(WorkspacePageDirection.Pop),
            workspaceDetailTransition(destination, origin),
        )
        assertNull(workspaceDetailTransition(origin, main(peer, linkGeneration = 1)))
    }

    @Test
    fun peerSelectionAnchorAndComposerHandoffUpdateInPlace() {
        val origin = main(original)
        assertNull(workspaceDetailTransition(origin, main(peer)))
        assertNull(workspaceDetailTransition(origin, main(original, linkDepth = 1)))
        val draft = main(WorkspaceTarget.NewChat(null), composerKey = "draft")
        val confirmed = main(original, composerKey = "draft")
        assertEquals(draft.key, confirmed.key)
        assertNull(workspaceDetailTransition(draft, confirmed))
    }

    @Test
    fun conversationUsesFadeThroughForFindAndSharedAxisForResources() {
        val conversation = main(original)
        val find = conversation.copy(page = WorkspaceDetailPage.Find(original.id))
        val resources = conversation.copy(page = WorkspaceDetailPage.Resources(original.id))
        assertEquals(
            WorkspacePageTransition(WorkspacePageDirection.Push, WorkspacePageMotion.FadeThrough),
            workspaceDetailTransition(conversation, find),
        )
        assertEquals(
            WorkspacePageTransition(WorkspacePageDirection.Pop, WorkspacePageMotion.FadeThrough),
            workspaceDetailTransition(find, conversation),
        )
        assertEquals(
            WorkspacePageTransition(WorkspacePageDirection.Push),
            workspaceDetailTransition(conversation, resources),
        )
        assertEquals(
            WorkspacePageTransition(WorkspacePageDirection.Pop),
            workspaceDetailTransition(resources, conversation),
        )
    }

    private fun main(
        target: WorkspaceTarget,
        linkDepth: Int = 0,
        linkGeneration: Int = 0,
        composerKey: String = target.toString(),
    ) =
        WorkspaceDetailRoute(
            WorkspaceDetailPage.Main(target, composerKey),
            linkDepth,
            linkGeneration,
        )
}
