package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.designsystem.foundations.okouColors
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.*
import kotlin.math.abs
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp")
internal class ChatListViewportTest : ComposeRuleFixture {
    private val animationScale = mutableFloatStateOf(1f)
    @get:Rule
    override val compose =
        createComposeRule(ComposeUiTestConfig(TestMotionDurationScale(animationScale)))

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
        // The flat capsule (iOS draws glass) keeps its surface when disabled and dims its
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
        val buttonPixels = action.pixels()
        assertTrue(
            "Disabled container keeps the floating surface",
            buttonPixels[buttonPixels.width / 2, buttonPixels.height / 6].matches(container),
        )
        val diagnostic = "The capsule has no outline"
        assertTrue(diagnostic, buttonPixels[buttonPixels.width / 2, 1].matches(container))
        assertTrue(
            "Disabled content uses 38% of the placeholder color over the container",
            (0 until buttonPixels.width).any { x ->
                (0 until buttonPixels.height).any { y -> buttonPixels[x, y].matches(content) }
            },
        )
        val viewport = tag("viewport")
        val buttonBounds = action.bounds()
        val viewportBounds = viewport.bounds()
        val pixels = viewport.pixels()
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

    private fun renderViewport(
        height: () -> Dp = { 280.dp },
        dark: Boolean? = null,
        background: Boolean = false,
        tag: String? = "viewport",
        contentInset: Dp = 16.dp,
        contentChangeKey: () -> Any? = { null },
        newChatEnabled: () -> Boolean = { true },
        newChat: () -> Unit = {},
        feedback: @Composable () -> Unit = {},
        content: @Composable (LazyListState, Dp, (@Composable () -> Unit)?) -> Unit = { _, _, _ ->
            Box(Modifier.fillMaxWidth())
        },
    ) = compose.setContent {
        val body: @Composable () -> Unit = {
            val listState = rememberLazyListState()
            val modifier =
                Modifier.fillMaxWidth()
                    .height(height())
                    .let {
                        if (background) it.background(MaterialTheme.colorScheme.background) else it
                    }
                    .let { if (tag != null) it.testTag(tag) else it }
            ChatListViewport(
                modifier,
                listState,
                contentInset = contentInset,
                contentChangeKey = contentChangeKey(),
                newChatEnabled = newChatEnabled(),
                newChat = newChat,
                openProjectCreation = null,
                feedback = feedback,
            ) { _, bottomSpace, inline ->
                content(listState, bottomSpace, inline)
            }
        }
        if (dark != null) OkouTheme(dark = dark) { body() } else OkouTheme { body() }
    }
}
