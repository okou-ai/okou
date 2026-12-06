package ai.okou.android

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.waitUntilExactlyOneExists
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(application = ForYouRootApplication::class, sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ConversationTopAppBarTypographyTest : ForYouRootFixture() {

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h800dp")
    fun conversationTitlesUseCompact18SpExceptionWhileSettingsAndForYouKeepTitleLarge() {
        application.releaseSummary.countDown()
        val personalChat = hasTestTag("chat_$CHAT_PERSONAL")
        compose.waitUntilExactlyOneExists(personalChat, 10_000)

        compose.onNode(personalChat).performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("chat_input_card"), 10_000)
        assertConversationTitleStyle(compose.onNodeWithText("Personal chat"))
        compose.onNodeWithContentDescription(label(R.string.back)).performClick()

        openProjectChat()
        assertConversationTitleStyle(compose.onNodeWithText("Project chat"))
        assertSubtitleStyle(compose.onNodeWithText("Research"))
        compose.onNodeWithContentDescription(label(R.string.back)).performClick()

        compose.onNodeWithText(label(R.string.composer_new)).performClick()
        val newChatTitle = hasText(label(R.string.composer_new)).and(hasClickAction().not())
        compose.waitUntilExactlyOneExists(newChatTitle, 10_000)
        assertConversationTitleStyle(compose.onNode(newChatTitle))
        compose.onNodeWithContentDescription(label(R.string.back)).performClick()

        compose.waitUntilExactlyOneExists(hasTestTag("for_you_entry"), 10_000)
        compose.onNodeWithTag("for_you_entry").performClick()
        val forYouTitle = hasText(label(R.string.for_you)).and(hasClickAction().not())
        compose.waitUntilExactlyOneExists(forYouTitle, 10_000)
        assertDefaultTitleLargeStyle(compose.onNode(forYouTitle))
        compose.onNodeWithContentDescription(label(R.string.back)).performClick()

        compose.onNodeWithContentDescription(label(R.string.chat_more_actions)).performClick()
        compose.onNodeWithText(label(R.string.settings)).performClick()
        val settingsTitle = hasText(label(R.string.settings)).and(hasClickAction().not())
        compose.waitUntilExactlyOneExists(settingsTitle, 10_000)
        assertDefaultTitleLargeStyle(compose.onNode(settingsTitle))
    }

    @Test
    @Config(qualifiers = "en-rUS-w1200dp-h800dp")
    fun wideTwoPaneWelcomeUsesCompactConversationTitleWhileForYouKeepsTitleLarge() {
        application.releaseSummary.countDown()
        compose.waitUntilExactlyOneExists(hasTestTag("for_you_entry"), 10_000)

        val welcomeTitle = hasText(label(R.string.composer_new)).and(hasClickAction().not())
        compose.waitUntilExactlyOneExists(welcomeTitle, 10_000)
        assertConversationTitleStyle(compose.onNode(welcomeTitle))

        compose.onNodeWithTag("for_you_entry").performClick()
        val forYouTitle = hasText(label(R.string.for_you)).and(hasClickAction().not())
        compose.waitUntilExactlyOneExists(forYouTitle, 10_000)
        assertDefaultTitleLargeStyle(compose.onNode(forYouTitle))
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h800dp")
    fun projectChatTopAppBarExpandsWithoutClippingAtLargeFontScale() {
        val originalScale = RuntimeEnvironment.getFontScale()
        try {
            RuntimeEnvironment.setFontScale(2f)
            compose.activityRule.scenario.recreate()
            assertEquals(2f, compose.activity.resources.configuration.fontScale, 0f)
            application.releaseSummary.countDown()

            openProjectChat()
            val titleNode = compose.onNodeWithText("Project chat")
            val subtitleNode = compose.onNodeWithText("Research")
            assertConversationTitleStyle(titleNode)
            assertSubtitleStyle(subtitleNode)
            val titleBounds = titleNode.getUnclippedBoundsInRoot()
            val subtitleBounds = subtitleNode.getUnclippedBoundsInRoot()
            val composerTop =
                compose.onNodeWithTag("chat_input_card").getUnclippedBoundsInRoot().top
            assertTrue(titleBounds.top >= 0.dp)
            assertTrue(subtitleBounds.top >= titleBounds.bottom)
            assertTrue(subtitleBounds.bottom > subtitleBounds.top)
            assertTrue(subtitleBounds.bottom < composerTop)
        } finally {
            RuntimeEnvironment.setFontScale(originalScale)
        }
    }

    private fun openProjectChat() {
        val projectChat = hasTestTag("chat_$CHAT_IN_PROJECT")
        compose.waitUntilExactlyOneExists(hasText("Research"), 10_000)
        if (compose.onAllNodes(projectChat).fetchSemanticsNodes().isEmpty()) {
            compose.onNodeWithText("Research").performClick()
        }
        compose.waitUntilExactlyOneExists(projectChat, 10_000)
        compose.onNode(projectChat).performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("chat_input_card"), 10_000)
    }

    private fun assertConversationTitleStyle(node: SemanticsNodeInteraction) {
        val layout = textLayout(node)
        assertEquals(1, layout.lineCount)
        assertEquals(18.sp, layout.layoutInput.style.fontSize)
        assertEquals(24.sp, layout.layoutInput.style.lineHeight)
        assertEquals(0.sp, layout.layoutInput.style.letterSpacing)
        assertEquals(FontWeight.Medium, layout.layoutInput.style.fontWeight)
        assertEquals(GeistFontFamily, layout.layoutInput.style.fontFamily)
    }

    private fun assertSubtitleStyle(node: SemanticsNodeInteraction) {
        val layout = textLayout(node)
        assertEquals(1, layout.lineCount)
        assertEquals(OkouTypography.labelMedium.fontSize, layout.layoutInput.style.fontSize)
        assertEquals(OkouTypography.labelMedium.lineHeight, layout.layoutInput.style.lineHeight)
        assertEquals(OkouTypography.labelMedium.fontWeight, layout.layoutInput.style.fontWeight)
        assertEquals(GeistFontFamily, layout.layoutInput.style.fontFamily)
    }

    private fun assertDefaultTitleLargeStyle(node: SemanticsNodeInteraction) {
        val layout = textLayout(node)
        assertEquals(1, layout.lineCount)
        assertEquals(OkouTypography.titleLarge.fontSize, layout.layoutInput.style.fontSize)
        assertEquals(OkouTypography.titleLarge.lineHeight, layout.layoutInput.style.lineHeight)
        assertEquals(OkouTypography.titleLarge.fontWeight, layout.layoutInput.style.fontWeight)
        assertEquals(GeistFontFamily, layout.layoutInput.style.fontFamily)
    }

    private fun textLayout(node: SemanticsNodeInteraction): TextLayoutResult {
        node.assertIsDisplayed()
        val layouts = mutableListOf<TextLayoutResult>()
        node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
            assertTrue(it(layouts))
        }
        return layouts.single()
    }
}
