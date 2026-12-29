package ai.okou.android.artifacts

import ai.okou.android.*
import ai.okou.android.artifacts.ArtifactDocumentFormat as DocumentFormat
import ai.okou.android.core.ui.R as UiR
import android.content.ClipboardManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = ArtifactsTestApplication::class)
internal abstract class ArtifactPreviewFixture {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    protected fun updateAndSettle(action: () -> Unit) {
        compose.runOnIdle(action)
        compose.waitForIdle()
    }

    protected fun text(label: String, substring: Boolean = false) = compose.text(label, substring)

    protected fun tag(name: String) = compose.tag(name)

    protected fun setThemedContent(
        dark: Boolean = false,
        rtl: Boolean = false,
        content: @Composable () -> Unit,
    ) = compose.setContent {
        val themed: @Composable () -> Unit = { OkouTheme(dark, content = content) }
        if (rtl) {
            val layoutDirectionOverride = LocalLayoutDirection provides LayoutDirection.Rtl
            CompositionLocalProvider(layoutDirectionOverride, content = themed)
        } else {
            themed()
        }
    }

    protected fun clipboard(): String? =
        compose.activity
            .getSystemService(ClipboardManager::class.java)
            .primaryClip
            ?.getItemAt(0)
            ?.text
            ?.toString()

    protected fun parseStructured(
        format: DocumentFormat,
        raw: String,
    ): ArtifactStructuredText = checkNotNull(parseArtifactStructuredText(format, raw))

    protected fun copyButton(labelRes: Int) =
        compose.onNodeWithContentDescription(compose.activity.getString(labelRes))
}

@OptIn(ExperimentalTestApi::class)
@Config(qualifiers = "en-rUS-w320dp-h840dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ArtifactLargeTablePreviewTest : ArtifactPreviewFixture() {

    private fun numericTable(rowCount: Int, format: DocumentFormat = DocumentFormat.Csv) =
        (0 until rowCount).joinToString("\n") { row ->
            (0..7).joinToString(if (format == DocumentFormat.Tsv) "\t" else ",") { column ->
                if (row == 0) "Header$column" else (8 * row + column).toString()
            }
        }

    @Test
    fun largeCsvSortAndFilterReachRowsBeyondTheInitialScreen() {
        val raw = numericTable(500)
        val table = parseStructured(DocumentFormat.Csv, raw)
        lateinit var find: PreviewFindController
        setThemedContent {
            find = rememberPreviewFindController("numbers")
            StructuredPreview("csv", "numbers.csv", raw, table, find = find)
        }
        val header = tag("artifact_csv_header_0")
        val width = header.getUnclippedBoundsInRoot().width
        header.performClick()
        header.performClick()
        compose.waitUntilRowOrder("3992", "3984")
        header.performClick()
        compose.waitUntilRowOrder("8", "16")
        updateAndSettle {
            find.open()
            find.commitQuery("3992")
        }
        compose.awaitText("3992")
        assertTrue(text("3992").textLayout().layoutInput.text.spanStyles.isNotEmpty())
        assertEquals(width, header.getUnclippedBoundsInRoot().width)
        copyButton(UiR.string.conversation_table_copy).performClick()
        compose.waitUntil(5_000) { clipboard() != null }
        assertEquals(numericTable(500, DocumentFormat.Tsv), clipboard())
    }
}

@OptIn(ExperimentalTestApi::class)
@Config(qualifiers = "en-rUS-w320dp-h840dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ArtifactStructuredTextPreviewTest : ArtifactPreviewFixture() {

    @Test
    fun malformedStructuredDocumentsFallBackToRawSelectableText() {
        val brokenJson = """{"unclosed": [1, 2,"""
        val parsed = parseArtifactStructuredText(DocumentFormat.Json, brokenJson)
        showPreview(title = "broken.json", text = brokenJson, structured = parsed)
        text(brokenJson).assertIsDisplayed()
        tag("artifact_json_preview").assertDoesNotExist()
    }

    @Test
    fun passiveStructuredPreviewHidesCopyActions() {
        val raw = "a,b\n1,2"
        showPreview("passive.csv", raw, parseStructured(DocumentFormat.Csv, raw), active = false)

        tag("artifact_csv_table").assertIsDisplayed()
        copyButton(UiR.string.conversation_table_copy).assertDoesNotExist()
        assertFalse(
            SemanticsActions.OnClick in tag("artifact_csv_header_0").fetchSemanticsNode().config,
        )
    }

    @Test
    @Config(fontScale = 2f)
    fun csvTableSortableHeadersKeep48dpMinimumHeightAt320dp200PercentScale() {
        val raw = "ID,Monthly recurring revenue total\n1,200\n2,100"
        showPreview("large.csv", raw, parseStructured(DocumentFormat.Csv, raw), dark = true)
        compose.assertStableSortableHeaders("artifact_csv_header")
    }

    private fun showPreview(
        title: String,
        text: String,
        structured: ArtifactStructuredText?,
        active: Boolean = true,
        dark: Boolean = false,
    ) =
        setThemedContent(dark = dark) {
            StructuredPreview("doc-$title", title, text, structured, active = active)
        }

    private companion object {
        const val WIDE_CSV =
            "Col1,Col2,Col3,Col4,Col5,Col6\n" +
                "AlphaValue,BetaValue,GammaValue,DeltaValue,EpsilonValue,ZetaValue"
        val WIDE_JSON = """{"longKey":"${"very_long_segment_".repeat(12)}"}"""
    }
}

@Composable
internal fun StructuredPreview(
    id: String,
    title: String,
    text: String,
    structured: ArtifactStructuredText?,
    modifier: Modifier = Modifier,
    active: Boolean = true,
    find: PreviewFindController? = null,
    wide: Boolean = false,
    position: ScrollState = rememberScrollState(),
) {
    val item = ArtifactItem(id, title, ArtifactKind.File, null)
    val preview =
        ArtifactPreviewState(
            item.id,
            item,
            content = ArtifactContent.Text(text, structured = structured),
        )
    ArtifactPreview(
        source = ViewerMediaSource.Artifact(preview, model = null),
        position = position,
        wide = wide,
        chrome = ViewerPageChrome(onFeedback = null),
        modifier = modifier,
        active = active,
        find = find,
    )
}
