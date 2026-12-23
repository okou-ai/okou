package ai.okou.android.chat

import ai.okou.android.ComposeRuleFixture
import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouTheme
import ai.okou.android.TestMotionDurationScale
import ai.okou.android.TestOkouApplication
import ai.okou.android.designsystem.foundations.okouColors
import ai.okou.android.resolvePalette
import ai.okou.android.tag
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = TestOkouApplication::class)
internal class ChatListViewportTest : ComposeRuleFixture {
    private val animationScale = mutableFloatStateOf(1f)
    @get:Rule
    override val compose =
        createComposeRule(ComposeUiTestConfig(TestMotionDurationScale(animationScale)))

    @Test
    fun floatingActionKeepsListGeometryStableUnderFeedback() {
        verifyFeedbackOverlay(480.dp, floatingAction = true)
    }

    @Test
    fun inlineActionKeepsListGeometryStableUnderFeedback() {
        verifyFeedbackOverlay(200.dp, floatingAction = false)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun disabledNewChatUsesMaterialColorsAndIgnoresTouch() {
        val enabled = mutableStateOf(false)
        var opens = 0
        renderViewport(
            dark = false,
            background = true,
            newChatEnabled = { enabled.value },
            newChat = { opens++ },
        )

        val action = compose.onNode(hasText("New Message") and hasClickAction())
        action
            .assertIsDisplayed()
            .assertIsNotEnabled()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))

        // The flat capsule (iOS draws glass) keeps its surface and edge when disabled and dims its
        // placeholder glyph and label to Material's 38 %.
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        val okou = okouColors(dark = false)
        val container = okou.floatingControl
        val content = okou.placeholder.copy(alpha = 0.38f).compositeOver(container)
        fun Color.matches(expected: Color): Boolean {
            val tolerance = 2f / 255f
            return abs(red - expected.red) <= tolerance &&
                abs(green - expected.green) <= tolerance &&
                abs(blue - expected.blue) <= tolerance
        }
        val buttonPixels = action.captureToImage().toPixelMap()
        assertTrue(
            "Disabled container keeps the floating surface",
            buttonPixels[buttonPixels.width / 2, buttonPixels.height / 6].matches(container),
        )
        assertTrue(
            "Disabled container keeps its edge at full strength",
            buttonPixels[buttonPixels.width / 2, 0].matches(okou.floatingControlEdge),
        )
        assertTrue(
            "Disabled content uses 38% of the placeholder color over the container",
            (0 until buttonPixels.width).any { x ->
                (0 until buttonPixels.height).any { y -> buttonPixels[x, y].matches(content) }
            },
        )

        val viewport = compose.onNodeWithTag("viewport")
        val buttonBounds = action.getUnclippedBoundsInRoot()
        val viewportBounds = viewport.getUnclippedBoundsInRoot()
        val pixels = viewport.captureToImage().toPixelMap()
        with(compose.density) {
            val center = ((buttonBounds.left + buttonBounds.right) / 2 - viewportBounds.left)
            val bottom = buttonBounds.bottom - viewportBounds.top
            assertEquals(colors.background, pixels[center.roundToPx(), bottom.roundToPx()])
        }

        action.performTouchInput { click() }
        compose.runOnIdle {
            assertEquals(0, opens)
            enabled.value = true
        }
        action.assertIsEnabled().performTouchInput { click() }
        compose.runOnIdle { assertEquals(1, opens) }
    }

    private fun verifyFeedbackOverlay(height: Dp, floatingAction: Boolean) {
        val feedbackHeight = mutableStateOf(0.dp)
        renderViewport(
            height = { height },
            feedback = {
                if (feedbackHeight.value > 0.dp) {
                    Box(
                        Modifier.fillMaxWidth().height(feedbackHeight.value).testTag("feedback"),
                    )
                }
            },
        ) { listState, bottomSpace, inline ->
            LazyColumn(
                Modifier.fillMaxWidth().testTag("rows"),
                state = listState,
                contentPadding = PaddingValues(bottom = bottomSpace),
            ) {
                if (inline != null) item(content = { inline() })
                items(20) { index ->
                    Box(Modifier.fillMaxWidth().height(52.dp)) { Text("Chat $index") }
                }
            }
        }
        val rows = compose.onNodeWithTag("rows")
        val row = compose.onNodeWithText("Chat 19")
        val feedback = compose.onNodeWithTag("feedback")
        rows.performScrollToIndex(if (floatingAction) 19 else 20)
        val rowBounds = row.assertIsDisplayed().getUnclippedBoundsInRoot()
        val feedbackBottom =
            if (floatingAction)
                compose
                    .onNode(hasText("New Message") and hasClickAction())
                    .getUnclippedBoundsInRoot()
                    .top - 8.dp
            else compose.onNodeWithTag("viewport").getUnclippedBoundsInRoot().bottom - 8.dp

        for (height in listOf(48.dp, 100.dp, 0.dp)) {
            compose.runOnIdle { feedbackHeight.value = height }
            assertEquals(rowBounds, row.getUnclippedBoundsInRoot())
            if (height == 0.dp) feedback.assertDoesNotExist()
            else assertEquals(feedbackBottom, feedback.getUnclippedBoundsInRoot().bottom)
        }

        rows.performScrollToIndex(7)
        val midList = compose.onNodeWithText(if (floatingAction) "Chat 7" else "Chat 6")
        val midBounds = midList.getUnclippedBoundsInRoot()
        compose.runOnIdle { feedbackHeight.value = 100.dp }
        assertEquals(midBounds, midList.getUnclippedBoundsInRoot())
    }

    @Test
    @Config(qualifiers = "en-rUS-w900dp-h460dp")
    fun newChatSharesTheRowEndAcrossTheShortHeightBreakpoint() {
        val height = mutableStateOf(320.dp)
        val inset = 24.dp
        renderViewport(height = { height.value }, contentInset = inset) {
            listState,
            bottomSpace,
            inline ->
            LazyColumn(
                Modifier.fillMaxWidth(),
                state = listState,
                contentPadding = PaddingValues(start = inset, end = inset, bottom = bottomSpace),
            ) {
                if (inline != null) item(content = { inline() })
                item { Box(Modifier.fillMaxWidth().height(56.dp).testTag("chat_row")) }
            }
        }
        val action = compose.onNode(hasText("New Message") and hasClickAction())
        val row = compose.onNodeWithTag("chat_row")
        val viewport = compose.onNodeWithTag("viewport").getUnclippedBoundsInRoot()
        val floating = action.getUnclippedBoundsInRoot()
        assertEquals(114.dp, viewport.right - floating.right)
        assertEquals(16.dp, viewport.bottom - floating.bottom)
        assertEquals(row.getUnclippedBoundsInRoot().right, floating.right)

        compose.runOnIdle { height.value = 200.dp }
        val inline = action.getUnclippedBoundsInRoot()
        assertEquals(floating.right, inline.right)
        assertEquals(row.getUnclippedBoundsInRoot().right, inline.right)
    }

    @Test
    fun aReaderAtTheEndFollowsNewRowsAndViewportChanges() {
        val height = mutableStateOf(480.dp)
        val projectCount = mutableStateOf(0)
        val rowCount = mutableStateOf(30)
        var clickedChat: Int? = null
        renderViewport(
            height = { height.value },
            tag = null,
            contentChangeKey = { projectCount.value to "chat_${rowCount.value - 1}" },
        ) { listState, bottomSpace, _ ->
            LazyColumn(
                Modifier.widthIn(max = 280.dp).fillMaxWidth().testTag("rows"),
                state = listState,
                contentPadding = PaddingValues(bottom = bottomSpace),
            ) {
                items(projectCount.value, key = { "project_$it" }) { index ->
                    Box(Modifier.fillMaxWidth().height(52.dp)) { Text("Project $index") }
                }
                items(rowCount.value, key = { it }) { index ->
                    Box(
                        Modifier.fillMaxWidth()
                            .height(52.dp)
                            .clickable { clickedChat = index }
                            .testTag("chat_$index"),
                    ) {
                        Text("Chat $index")
                    }
                }
            }
        }
        val rows = compose.onNodeWithTag("rows")
        rows.performScrollToIndex(29)
        compose.onNodeWithTag("chat_29").assertIsDisplayed()

        compose.runOnIdle { rowCount.value = 32 }

        val lastRow = compose.onNodeWithTag("chat_31")
        lastRow.assertIsDisplayed()

        compose.runOnIdle { projectCount.value = 160 }
        lastRow.assertIsDisplayed()

        compose.runOnIdle { height.value = 280.dp }

        lastRow.assertIsDisplayed()
        val action = compose.onNodeWithText("New Message").getUnclippedBoundsInRoot()
        assertTrue(lastRow.getUnclippedBoundsInRoot().bottom < action.top)

        rows.performScrollToIndex(projectCount.value + 8)
        val visibleRow = compose.onNodeWithTag("chat_8")
        val position = visibleRow.getUnclippedBoundsInRoot().top
        visibleRow.performTouchInput { click(Offset(center.x, 1.dp.toPx())) }
        compose.runOnIdle { assertEquals(8, clickedChat) }

        compose.runOnIdle { rowCount.value = 33 }

        assertEquals(position, visibleRow.getUnclippedBoundsInRoot().top)
    }

    private fun renderViewport(
        height: () -> Dp = { 280.dp },
        dark: Boolean? = null,
        background: Boolean = false,
        tag: String? = "viewport",
        contentInset: Dp = 16.dp,
        contentChangeKey: () -> Any? = { null },
        newChatEnabled: () -> Boolean = { true },
        newChat: () -> Unit = {},
        openProjectCreation: (() -> Unit)? = null,
        feedback: @Composable () -> Unit = {},
        content: @Composable (LazyListState, Dp, (@Composable () -> Unit)?) -> Unit = { _, _, _ ->
            Box(Modifier.fillMaxWidth())
        },
    ) {
        compose.setContent {
            val body: @Composable () -> Unit = {
                val listState = rememberLazyListState()
                val modifier =
                    Modifier.fillMaxWidth()
                        .height(height())
                        .let {
                            if (background) it.background(MaterialTheme.colorScheme.background)
                            else it
                        }
                        .let { if (tag != null) it.testTag(tag) else it }
                ChatListViewport(
                    modifier,
                    listState,
                    contentInset = contentInset,
                    contentChangeKey = contentChangeKey(),
                    newChatEnabled = newChatEnabled(),
                    newChat = newChat,
                    openProjectCreation = openProjectCreation,
                    feedback = feedback,
                ) { _, bottomSpace, inline ->
                    content(listState, bottomSpace, inline)
                }
            }
            if (dark != null) OkouTheme(dark = dark) { body() } else OkouTheme { body() }
        }
    }
}
