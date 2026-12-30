package ai.okou.android.chat

import ai.okou.android.OkouTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.*
import androidx.compose.ui.unit.*
import java.util.concurrent.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

class MarkdownTableMeasurementTest {
    @Test
    fun tableColumnsKeepTheirNaturalWidthUntilThePageIsTooNarrow() {
        val natural = listOf(80.dp, 120.dp)
        val floors = listOf(60.dp, 70.dp)
        assertEquals(natural, sharedColumnWidths(natural, floors, available = 300.dp))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w800dp-h1000dp")
class MarkdownLayoutTest {
    @get:Rule val compose = createComposeRule()

    private fun tagBounds(tag: String) = compose.onNodeWithTag(tag).getUnclippedBoundsInRoot()

    @Test
    fun streamedTableCellGainsAndLosesALinkWithoutChangingItsLabel() {
        var cell by mutableStateOf("Details")
        var opened: ConversationLink? = null
        val links = ConversationLinkActions({ link, _ -> opened = link }, null, {})
        compose.setContent {
            OkouTheme {
                MarkdownBlocks(
                    markdownBlocks("| Status |\n| ---: |\n| $cell |", interactiveLinks = true),
                    MaterialTheme.typography.bodyLarge,
                    "reply",
                    links = links,
                )
            }
        }
        val details = compose.onNodeWithText("Details")
        details.assertIsDisplayed()
        compose.runOnIdle { cell = "[Details](https://example.com/status)" }
        details.performFirstLinkClick()
        assertEquals(conversationLink("https://example.com/status"), opened)

        compose.runOnIdle { cell = "Details" }
        val label = details.fetchSemanticsNode().config[SemanticsProperties.Text].single()
        assertTrue(label.getLinkAnnotations(0, label.length).isEmpty())
    }

    @Test
    fun imageAndActionLabelsDoNotReplaceTheirEmbeds() {
        val blocks =
            markdownBlocks(
                "![Chart](https://example.com/chart.png)\n\n[Report](https://example.com/report)",
                inlineImages = true,
                parseHooks = MarkdownParseHooks(classifyAction = { _, _, _ -> "Open report" }),
            )
        compose.setContent {
            OkouTheme {
                MarkdownBlocks(
                    blocks,
                    MaterialTheme.typography.bodyLarge,
                    "reply",
                    embeds =
                        MarkdownEmbedSlots(
                            renderImage = { image, _ -> Text("Preview ${image.description}") },
                            renderAction = { action, _, _ -> Text(action.payload.toString()) },
                        ),
                )
            }
        }
        compose.onNodeWithText("Preview Chart").assertIsDisplayed()
        compose.onNodeWithText("Open report").assertIsDisplayed()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun cachedTableResizesWhenTextOrFontScaleChanges() {
        val cache = MarkdownTableWidthCache()
        var value by mutableStateOf("42%")
        var scale by mutableFloatStateOf(1f)
        compose.setContent {
            val density = Density(LocalDensity.current.density, fontScale = scale)
            CompositionLocalProvider(
                LocalDensity provides density,
                LocalMarkdownTableWidthCache provides cache,
            ) {
                OkouTheme {
                    Box(Modifier.width(320.dp)) {
                        val table =
                            markdownBlocks("| Key | Value |\n| --- | --- |\n| CPU | $value |")
                        MarkdownBlocks(table, MaterialTheme.typography.bodyLarge, "cached-table")
                    }
                }
            }
        }
        fun width() = tagBounds("conversation_table").width
        val compact = width()
        assertEquals(1, cache.size())

        compose.runOnIdle { scale = 2f }
        val enlarged = width()
        assertTrue("Font scaling should widen the table", enlarged > compact)

        compose.runOnIdle { scale = 1f }
        assertEquals(compact, width())
        assertEquals(2, cache.size())
        compose.runOnIdle { value = "42% across all cores" }
        assertTrue("Longer content should widen the table", width() > compact)
        cache.clear()
        assertEquals(0, cache.size())
    }
}
