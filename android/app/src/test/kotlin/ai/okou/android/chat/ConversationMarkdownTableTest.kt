package ai.okou.android.chat

import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CopyFeedbackNotice
import ai.okou.android.OkouTheme
import ai.okou.android.R
import ai.okou.android.TestOkouApplication
import android.content.ClipboardManager
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w320dp-h840dp", application = TestOkouApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ConversationMarkdownTableTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val notices = mutableListOf<CopyFeedbackNotice>()

    @Test
    @Config(sdk = [32])
    fun keyboardCopiesOnlyTheNestedTableWithItsEmptyCells() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val wasInTouchMode = compose.runOnIdle { compose.activity.window.decorView.isInTouchMode }
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            show(
                "| Other |\n| --- |\n| Previous |\n\n" +
                    "> | ID | Description | Due |\n> | --- | --- | --- |\n" +
                    "> | 1 | **Code**<br>review | |\n> | 2 | Ship | Fri |\n\nOutside",
            )
            val copy = compose.onAllNodesWithContentDescription("Copy table")[1]
            copy.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            copy.assertIsFocused().performKeyInput { pressKey(Key.Enter) }
            compose.waitUntil(5_000) { notices.isNotEmpty() }
            assertEquals(listOf(CopyFeedbackNotice(R.string.conversation_table_copied)), notices)
            assertEquals("ID\tDescription\tDue\n1\tCode review\t\n2\tShip\tFri", clipboard())
        } finally {
            instrumentation.setInTouchMode(wasInTouchMode)
        }
    }

    @Test
    fun keyColumnLeavesRoomForLongValuesAndTheActionStaysFixedWhenScrolled() {
        val task = "Update the release notes before publishing"
        show("| ID | Task | Due |\n| --- | --- | --- |\n| 1 | $task | Fri |\n| 2 | Draft | Mon |")
        val copy = compose.onNodeWithContentDescription("Copy table")
        val bounds = copy.getUnclippedBoundsInRoot()
        val key = compose.onNodeWithText("ID").getUnclippedBoundsInRoot()
        val value = compose.onNodeWithText("Task").getUnclippedBoundsInRoot()
        assertTrue("key=$key, value=$value", value.left - key.left < 112.dp)
        val grid =
            compose.onNode(
                SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange),
            )
        grid.performSemanticsAction(SemanticsActions.ScrollBy) { assertTrue(it(300f, 0f)) }
        compose.waitUntil(5_000) {
            grid
                .fetchSemanticsNode()
                .config[SemanticsProperties.HorizontalScrollAxisRange]
                .value() > 0f
        }
        compose.onNodeWithText("Fri").assertIsDisplayed()
        assertEquals(bounds, copy.getUnclippedBoundsInRoot())
        copy.performClick()
        compose.waitUntil(5_000) { clipboard() != null }
        assertEquals("ID\tTask\tDue\n1\t$task\tFri\n2\tDraft\tMon", clipboard())
        assertTrue(notices.isEmpty())
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h840dp-420dpi")
    fun boldAndMonospaceValuesFitBesideAWideColumn() {
        show(
            "| Status | Team | Notes |\n| --- | --- | --- |\n" +
                "| **Completed** | `AndroidTeam` | Follow the route past the station to the office |",
        )
        assertSingleLine("Completed")
        assertSingleLine("AndroidTeam")
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h840dp-420dpi")
    fun chatLinkAndColorFitTheirInlineIconsBesideAWideColumn() {
        val note = "Follow the route past the station to the office"
        var opened: ConversationLink? = null
        show(
            "| Thread | Color | Notes |\n| --- | --- | --- |\n" +
                "| [Release](/chats/$CHAT_IN_PROJECT) | #336699 | $note |",
            links =
                ConversationLinkActions(
                    open = { link, _ -> opened = link },
                    restoreKey = null,
                    restored = {},
                ),
        )
        assertSingleLine("Release", withIcon = true)
        assertSingleLine("#336699", withIcon = true)
        compose.onNodeWithText("Release", substring = true).performFirstLinkClick()
        assertEquals(ConversationLink.Chat(CHAT_IN_PROJECT, null), opened)
        compose.onNodeWithContentDescription("Copy table").performClick()
        compose.waitUntil(5_000) { clipboard() != null }
        assertEquals(
            "Thread\tColor\tNotes\nRelease (/chats/$CHAT_IN_PROJECT)\t#336699\t$note",
            clipboard(),
        )
    }

    @Test
    @Config(fontScale = 2f)
    fun shortImageCardKeepsItsTitleAndOpensBesideALongValue() {
        val image = "https://a.okou.io/aaaaaaaaaa.png"
        var opened: String? = null
        show(
            "| Fig | Notes |\n| --- | --- |\n| [Map]($image) | Follow the route past the station |",
            ChatArtifactActions({ link, _ -> opened = link }, null, {}),
        )
        assertSingleLine("Map")
        assertSingleLine("Image")
        compose.onNodeWithText("Map").performClick()
        assertEquals(image, opened)
    }

    private fun assertSingleLine(label: String, withIcon: Boolean = false) {
        val node =
            compose
                .onNodeWithText(label, substring = withIcon, useUnmergedTree = true)
                .assertIsDisplayed()
        val layouts = mutableListOf<TextLayoutResult>()
        node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
            assertTrue(it(layouts))
        }
        val layout = layouts.single()
        if (withIcon) assertTrue(label, checkNotNull(layout.placeholderRects.single()).width > 0f)
        assertEquals(label, 1, layout.lineCount)
        assertFalse(label, layout.didOverflowHeight || layout.isLineEllipsized(0))
        // String semantics can rebuild a wider paragraph. Check the rendered line instead.
        val visible = node.fetchSemanticsNode().boundsInRoot
        assertTrue(label, layout.getLineRight(0) <= visible.width + 1f)
        assertEquals(label, layout.size.height.toFloat(), visible.height, 1f)
    }

    private fun clipboard() =
        compose.activity
            .getSystemService(ClipboardManager::class.java)
            .primaryClip
            ?.getItemAt(0)
            ?.text
            ?.toString()

    private fun show(
        source: String,
        artifacts: ChatArtifactActions? = null,
        links: ConversationLinkActions? = null,
    ) {
        val copy = ConversationCopyActions { notices.add(it) }
        compose.setContent {
            OkouTheme(false) {
                CompositionLocalProvider(LocalConversationCopy provides copy) {
                    HistoryMarkdown(
                        source,
                        MaterialTheme.typography.bodyLarge,
                        artifacts,
                        "reply",
                        "turn",
                        links = links,
                    )
                }
            }
        }
    }
}
