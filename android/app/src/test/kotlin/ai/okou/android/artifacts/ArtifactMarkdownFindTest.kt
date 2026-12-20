package ai.okou.android.artifacts

import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.chat.ArtifactMarkdownDocument
import ai.okou.android.chat.ChatArtifactActions
import ai.okou.android.chat.ConversationCodeActions
import ai.okou.android.chat.ConversationLinkActions
import ai.okou.android.resolvePalette
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    application = TestOkouApplication::class,
    qualifiers = "en-rUS-w320dp-h800dp-mdpi",
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ArtifactMarkdownFindTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun openFind(source: String) {
        val document = ArtifactMarkdownDocument(source)
        val actions =
            ChatArtifactDocumentActions(
                media = ChatArtifactActions({ _, _ -> }, null, {}),
                links = ConversationLinkActions({ _, _ -> }, null, {}),
                code = ConversationCodeActions({ _, _ -> }, null, {}, {}),
            )
        lateinit var find: PreviewFindController
        compose.setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f),
            ) {
                OkouTheme(dark = true) {
                    find = rememberPreviewFindController(document)
                    Column(Modifier.fillMaxSize()) {
                        PreviewFindToolbarHost(
                            find,
                            wide = false,
                            expanded = false,
                            wideDetailInset = false,
                        ) {}
                        ArtifactReadingPreviewFrame(
                            header = null,
                            wide = false,
                            saveResult = null,
                            sharing = false,
                            shareSnackbar = null,
                            modifier = Modifier.weight(1f),
                        ) {
                            ArtifactTextPreviewBody(
                                text = source,
                                markdown = document,
                                interactiveActive = true,
                                documentActions = actions,
                                truncation = ArtifactTextTruncation(256L * 1024, 400L * 1024),
                                find = find,
                            )
                        }
                    }
                }
            }
        }
        compose.runOnIdle { find.open() }
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_find_bar_two_row"), 5_000)
        compose.onNodeWithTag("artifact_text_truncation_notice").assertIsDisplayed()
        compose.onNodeWithTag("artifact_find_input").performTextInput("hit")
    }

    private fun expectVisibleHit(counter: String, target: SemanticsNodeInteraction) {
        compose.waitUntilExactlyOneExists(hasText(counter), 5_000)
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = true)
        compose.waitUntil(5_000) {
            val layouts = mutableListOf<TextLayoutResult>()
            target.performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
                assertTrue(it(layouts))
            }
            val layout = layouts.singleOrNull() ?: return@waitUntil false
            val text = layout.layoutInput.text
            val active =
                text.spanStyles.lastOrNull {
                    it.item.background == colors.primary && it.item.color == colors.onPrimary
                } ?: return@waitUntil false
            assertTrue(
                text.text.substring(active.start, active.end).equals("hit", ignoreCase = true),
            )
            val node = target.fetchSemanticsNode()
            val center = node.positionInRoot + layout.getBoundingBox(active.start).center
            node.boundsInRoot.contains(center)
        }
    }

    @Test
    fun navigationRevealsOffscreenTableCellAndCodeRangeAndWrapsToHeading() {
        val source = buildString {
            appendLine("# HIT start")
            appendLine()
            repeat(14) { appendLine("Filler $it\n") }
            appendLine("| A | B | C | D | E | Result |")
            appendLine("| - | - | - | - | - | - |")
            appendLine("| 1 | 2 | 3 | 4 | 5 | Hit cell |")
            appendLine()
            appendLine("~~~kotlin")
            appendLine("val longLine = " + "x".repeat(65) + "\thit")
            repeat(11) { appendLine("val n$it = $it") }
            appendLine("hit only in Full Code")
            appendLine("~~~")
        }
        openFind(source)
        val heading = compose.onNodeWithText("HIT start", useUnmergedTree = true)
        val cell = compose.onNodeWithText("Hit cell", useUnmergedTree = true)
        val code = compose.onNodeWithTag("conversation_code_source")
        expectVisibleHit("1 / 3", heading)
        compose.onNodeWithTag("artifact_find_next").performClick()
        expectVisibleHit("2 / 3", cell)
        compose.onNodeWithTag("artifact_find_next").performClick()
        expectVisibleHit("3 / 3", code)
        compose.onNodeWithTag("artifact_find_next").performClick()
        expectVisibleHit("1 / 3", heading)
        compose.onNodeWithTag("artifact_text_truncation_notice").assertExists()
    }

    @Test
    fun previousSkipsMathAndDividerAndHighlightsNestedLinkAfterSwatch() {
        openFind(
            """
            # hit title

            > hit quote
            >
            > - #336699 \(hit\) ~~[\(hit\) Hit link](https://example.com/hit)~~

            ---

            \[hit\]
            """
                .trimIndent(),
        )
        expectVisibleHit("1 / 3", compose.onNodeWithText("hit title", useUnmergedTree = true))
        compose.onNodeWithTag("artifact_find_prev").performClick()
        expectVisibleHit(
            "3 / 3",
            compose.onNodeWithText("Hit link", substring = true, useUnmergedTree = true),
        )
        compose.onNodeWithTag("artifact_find_prev").performClick()
        expectVisibleHit("2 / 3", compose.onNodeWithText("hit quote", useUnmergedTree = true))
        compose.onNodeWithTag("artifact_find_input").performTextReplacement("absent")
        compose.waitUntilExactlyOneExists(hasText("0 / 0"), 5_000)
        compose.onNodeWithTag("artifact_find_next").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Clear search").performClick()
        compose.onNodeWithTag("artifact_find_count").assertDoesNotExist()
        compose.onNodeWithTag("artifact_text_truncation_notice").assertExists()
    }
}
