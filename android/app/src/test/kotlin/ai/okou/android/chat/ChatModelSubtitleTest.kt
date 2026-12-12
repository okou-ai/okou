package ai.okou.android.chat

import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.WorkspaceDetailTopBar
import ai.okou.android.currentWindowSizeDp
import ai.okou.android.settings.DefaultModelOptions
import ai.okou.android.settings.DefaultModelRecord
import ai.okou.android.settings.DefaultModelState
import androidx.activity.ComponentActivity
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.sp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w360dp-h800dp", application = TestOkouApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ChatModelSubtitleTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun theSelectorExtendsAroundTheAlignedTextAndOpensFromThePadding() {
        var project by mutableStateOf("Okou Android")
        var model by mutableStateOf("GPT 6.2 Sol")
        var opened = false
        compose.setContent { Header(model, project, open = { opened = true }) }

        checkText(project)
        checkText(model)
        val button = compose.onNodeWithTag("chat-model-selector")
        val bounds = button.getUnclippedBoundsInRoot()
        val title = text("Chat").getUnclippedBoundsInRoot()
        val context = text(project).getUnclippedBoundsInRoot()
        val selection = text(model).getUnclippedBoundsInRoot()
        assertEquals(64.dp, title.left)
        assertEquals(4.dp, title.left - bounds.left)
        assertEquals(title.left, selection.left)
        assertEquals(16.dp + 10.dp, context.left - selection.right)
        assertEquals(4.dp, bounds.right - context.right)
        assertTrue(title.top - bounds.top >= 4.dp && bounds.bottom - context.bottom >= 4.dp)
        assertTrue(bounds.height >= 48.dp)
        button.performTouchInput { click(Offset(2.dp.toPx(), centerY)) }
        compose.runOnIdle {
            assertTrue(opened)
            project = "AI"
            model = "Claude Sonnet Extended"
        }
        checkText(project)
        checkText(model)
        val modelBounds = text(model).getUnclippedBoundsInRoot()
        compose.runOnIdle { project = "A longer project name than the available toolbar width" }
        checkText(project, truncated = true)
        checkText(model)
        assertEquals(modelBounds, text(model).getUnclippedBoundsInRoot())
        assertEquals(296.dp, text(project).getUnclippedBoundsInRoot().right)
        compose.runOnIdle { model = "Okou" }
        checkText(project, truncated = true)
        checkText(model)
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h800dp")
    fun enlargedTextShortensTheProjectFirstAndKeepsTheActionsSeparate() {
        val project = "Okou Android"
        val model = "GPT 6.2 Sol"
        var queueVisible by mutableStateOf(false)
        compose.setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(LocalDensity.current.density, 2f),
            ) {
                Header(model, project, queue = queueVisible)
            }
        }

        assertEquals(60.dp, text("Chat").getUnclippedBoundsInRoot().left)
        assertEquals(60.dp, text(model).getUnclippedBoundsInRoot().left)
        checkText(project, truncated = true)
        checkText(model)
        compose.runOnIdle { queueVisible = true }
        checkText(project, truncated = true)
        checkText(model, truncated = true)
        val selector = compose.onNodeWithTag("chat-model-selector")
        selector.assertContentDescriptionEquals("Model, $model")
        val bounds = selector.fetchSemanticsNode().touchBoundsInRoot
        val back =
            compose.onNodeWithContentDescription("Back").fetchSemanticsNode().touchBoundsInRoot
        val queue =
            compose.onNodeWithTag("open_conversation_queue").fetchSemanticsNode().touchBoundsInRoot
        val more = compose.onNodeWithTag("more").fetchSemanticsNode().touchBoundsInRoot
        assertTrue(
            back.right <= bounds.left && bounds.right <= queue.left && queue.right <= more.left,
        )
    }

    @Test
    fun theTextStartIsStableAcrossProjectOnlyUnavailableAndModelOnlyStates() {
        var model by mutableStateOf<String?>(null)
        var project by mutableStateOf<String?>("Okou Android")
        compose.setContent { Header(model, project, enabled = project == null) }
        val start = text("Chat").getUnclippedBoundsInRoot().left
        assertEquals(64.dp, start)
        val button = compose.onNodeWithTag("chat-model-selector")
        button.assertDoesNotExist()
        checkText("Okou Android")
        compose.runOnIdle { model = "GPT 6.2 Sol" }
        button.assertIsNotEnabled()
        assertEquals(start, text("Chat").getUnclippedBoundsInRoot().left)
        assertEquals(start, text("GPT 6.2 Sol").getUnclippedBoundsInRoot().left)
        checkText("GPT 6.2 Sol")
        compose.runOnIdle { project = null }
        assertEquals(start, text("GPT 6.2 Sol").getUnclippedBoundsInRoot().left)
        text("Okou Android").assertDoesNotExist()
    }

    @Test
    fun withoutBackTheActionKeepsThePaneTextInset() {
        var model by mutableStateOf<String?>(null)
        compose.setContent { Header(model, "Okou Android", back = false) }
        assertEquals(32.dp, text("Chat").getUnclippedBoundsInRoot().left)
        compose.runOnIdle { model = "GPT 6.2 Sol" }
        assertEquals(32.dp, text("Chat").getUnclippedBoundsInRoot().left)
        assertEquals(32.dp, text("GPT 6.2 Sol").getUnclippedBoundsInRoot().left)
    }

    private fun text(value: String) = compose.onNodeWithText(value, useUnmergedTree = true)

    private fun checkText(value: String, truncated: Boolean = false) {
        val layouts = mutableListOf<TextLayoutResult>()
        text(value).assertIsDisplayed().performSemanticsAction(
            SemanticsActions.GetTextLayoutResult,
        ) {
            assertTrue(it(layouts))
        }
        assertEquals(value, truncated, layouts.single().isLineEllipsized(0))
    }

    @Composable
    private fun Header(
        label: String?,
        project: String?,
        queue: Boolean = false,
        enabled: Boolean = true,
        back: Boolean = true,
        open: () -> Unit = {},
    ) {
        val model = label?.let {
            ChatModelPickerState(
                DefaultModelState(
                    record = DefaultModelRecord(),
                    options = DefaultModelOptions(emptyList()),
                ),
                conversation = null,
                draft = DraftModelSelection(it),
                draftReady = true,
                draftEditable = enabled,
            )
        }
        OkouTheme {
            WorkspaceDetailTopBar(
                title = "Chat",
                titleStyle =
                    MaterialTheme.typography.titleMedium.copy(
                        fontSize = 18.sp,
                        letterSpacing = 0.sp,
                    ),
                titleActionModifier = model?.let { Modifier.chatModelSelector(it, open) },
                subtitle = { ChatModelSubtitle(model, project) },
                onBack = if (back) ({}) else null,
                noBackTitleStartInset = 32.dp,
                horizontalInset = if (currentWindowSizeDp().width < 360) 8.dp else 12.dp,
                actions = {
                    if (queue) ConversationQueueButton(2, {})
                    IconButton({}, Modifier.testTag("more")) {}
                },
            )
        }
    }
}
