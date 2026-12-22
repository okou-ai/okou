package ai.okou.android.artifacts

import ai.okou.android.OkouTheme
import android.content.ClipboardManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasStateDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
    qualifiers = "en-rUS-w320dp-h840dp",
    application = ArtifactsTestApplication::class,
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DocumentStructurePreviewTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun structureFindRevealsCollapsedOffPageValuesThenRestoresExpansion() {
        val entries =
            (0..60).joinToString {
                if (it == 0 || it == 60) "\"release-needle-$it\"" else it.toString()
            }
        val raw = """{"items":[$entries]}"""
        val json = checkNotNull(parseArtifactStructuredText(ArtifactDocumentFormat.Json, raw))
        lateinit var find: PreviewFindController
        setThemedContent {
            find = rememberPreviewFindController(pageKey = "json-tree")
            Column(Modifier.fillMaxSize()) {
                PreviewFindToolbarHost(
                    find = find,
                    wide = false,
                    expanded = false,
                    wideDetailInset = false,
                ) {}
                StructuredPreview(
                    "json-tree",
                    "items.json",
                    raw,
                    json,
                    modifier = Modifier.weight(1f),
                    find = find,
                )
            }
        }
        compose.onNodeWithTag("artifact_json_source").assertIsDisplayed()
        compose.onNodeWithText("Structure").performClick()
        compose.onNodeWithContentDescription("Collapse all").performClick()
        val first = compose.onNodeWithText("[0]: \"release-needle-0\"")
        val last = compose.onNodeWithText("[60]: \"release-needle-60\"")
        first.assertDoesNotExist()
        compose.runOnIdle { find.open() }
        compose.onNodeWithTag("artifact_find_input").performTextInput("needle")
        compose.waitUntilExactlyOneExists(
            hasText("1 / 2") and hasTestTag("artifact_find_count"),
            5_000,
        )
        first.assertIsDisplayed()
        compose.onNodeWithTag("artifact_find_next").performClick()
        compose.waitUntilExactlyOneExists(hasText("[60]: \"release-needle-60\""), 5_000)
        last.assertIsDisplayed()
        compose.runOnIdle { find.close() }
        first.assertDoesNotExist()
        last.assertDoesNotExist()
        compose.onNodeWithText("items").assert(hasStateDescription("Collapsed"))
        compose.onNodeWithContentDescription("Expand all").performClick()
        first.assertIsDisplayed()
    }

    @Test
    @Config(fontScale = 2f)
    fun structureNodeActionsCopyPathAndValueAndReturnToWrappedSource() {
        val raw = "jobs:\n  - name: build\n  - name: deploy"
        val yaml =
            checkNotNull(parseArtifactStructuredText(ArtifactDocumentFormat.Code("yaml"), raw))
        lateinit var find: PreviewFindController
        setThemedContent(dark = true) {
            find = rememberPreviewFindController(pageKey = "workflow")
            StructuredPreview("workflow", "workflow.yml", raw, yaml, find = find)
        }
        compose.onNodeWithContentDescription("Wrap lines").performClick()
        compose.onNodeWithText("Structure").performClick()
        compose.onNodeWithText("[1]").performScrollTo().performClick()
        val value = compose.onNodeWithText("name: deploy")
        assertTrue(value.getUnclippedBoundsInRoot().height >= 48.dp)
        value.performScrollTo().performClick()
        compose.onNodeWithText("$.jobs[1].name").assertIsDisplayed()
        compose.onNodeWithText("Copy path").performClick()
        compose.waitUntil(5_000) { clipboard() == "$.jobs[1].name" }
        compose.onNodeWithText("[1]").performSemanticsAction(SemanticsActions.OnLongClick)
        compose.onNodeWithText("Copy node").performClick()
        compose.waitUntil(5_000) { clipboard() == "name: deploy" }
        value.performClick()
        compose.onNodeWithText("View in source").performClick()
        val source = compose.onNodeWithText(raw)
        source.assertIsDisplayed()
        fun sourceLayout(): TextLayoutResult {
            val layouts = mutableListOf<TextLayoutResult>()
            source.performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
                assertTrue(it(layouts))
            }
            return layouts.single()
        }
        fun hasSourceHighlight() =
            sourceLayout().layoutInput.text.spanStyles.any {
                it.start == raw.lastIndexOf("name:") &&
                    it.end == raw.length &&
                    it.item.background != Color.Unspecified
            }
        assertTrue(sourceLayout().layoutInput.softWrap)
        assertTrue(hasSourceHighlight())
        compose.runOnIdle { find.open() }
        assertFalse(hasSourceHighlight())
        compose.runOnIdle { find.close() }
        assertFalse(hasSourceHighlight())
        compose.onNodeWithContentDescription("Copy code").performScrollTo().performClick()
        compose.waitUntil(5_000) { clipboard() == raw }
    }

    @Test
    fun xmlStructureDistinguishesSiblingsAndDoesNotAcceptDtdOrIncompleteTags() {
        val raw =
            """<manifest xmlns:a="urn:test"><item a:id="A"/><item a:id="B">b &amp; c</item></manifest>"""
        val code =
            checkNotNull(parseArtifactStructuredText(ArtifactDocumentFormat.Code("xml"), raw))
                as ArtifactStructuredText.Code
        val tree = checkNotNull(code.structure)
        val attribute = tree.nodes.single { it.path == "/manifest/item[2]/@a:id" }
        assertEquals("B", attribute.copy())
        assertEquals(raw.lastIndexOf("a:id"), attribute.sourceOffset)
        assertEquals("""<item a:id="B">b &amp; c</item>""", checkNotNull(attribute.parent).copy())
        assertEquals("b & c", tree.nodes.last().copy())
        assertNull(documentStructure("xml", "<!DOCTYPE x SYSTEM 'file:///ignored'><x/>"))
        assertNull(documentStructure("xml", "<x><child></x>"))
        assertNull(documentStructure("xml", "<x/><x/>"))
        assertNull(documentStructure("xml", "<x id='1' id='2'/>"))
        val content =
            "<x>\n  <!-- ignored -->\n  <?hint value?>\n  first &amp; second<y/>\n  <![CDATA[\n  last]]></x>"
        val texts =
            checkNotNull(documentStructure("xml", content)).nodes.filter {
                !it.value.isNullOrBlank()
            }
        assertEquals(
            listOf(content.indexOf("first"), content.indexOf("last")),
            texts.map { it.sourceOffset },
        )
        assertEquals("\n  \n  \n  first & second", texts.first().copy())
        val multiline = "<x>\n  <item\n    title='literal id=value'\n    id='target'/>\n</x>"
        val id = checkNotNull(documentStructure("xml", multiline)).nodes.last()
        assertEquals(multiline.lastIndexOf("id="), id.sourceOffset)
        assertEquals("target", id.copy())
        setThemedContent { StructuredPreview("manifest", "manifest.xml", raw, code) }
        compose.onNodeWithText("Structure").performClick()
        compose.onNodeWithText("item[2]").performClick()
        compose.onNodeWithText("@a:id: B").assertIsDisplayed()
        compose.onNodeWithText("@a:id: A").assertDoesNotExist()
    }

    @Test
    fun passiveAndIncompleteDocumentsExposeNoStructureActions() {
        val raw = "[options]\nflag = true"
        val toml =
            checkNotNull(parseArtifactStructuredText(ArtifactDocumentFormat.Code("toml"), raw))
        val truncated = checkNotNull(prepareCodeForPreview(raw, "toml", byteTruncated = true))
        val active = mutableStateOf(false)
        setThemedContent {
            StructuredPreview(
                "a",
                "a.toml",
                raw,
                if (active.value) truncated else toml,
                active = active.value,
            )
        }
        compose.onNodeWithText("Structure").assertDoesNotExist()
        compose.runOnIdle { active.value = true }
        compose.onNodeWithText("Structure").assertDoesNotExist()
        compose.onNodeWithTag("artifact_code_source").assertIsDisplayed()
    }

    private fun setThemedContent(dark: Boolean = false, content: @Composable () -> Unit) {
        compose.setContent { OkouTheme(dark = dark, content = content) }
    }

    private fun clipboard(): String? =
        compose.activity
            .getSystemService(ClipboardManager::class.java)
            .primaryClip
            ?.getItemAt(0)
            ?.text
            ?.toString()
}
