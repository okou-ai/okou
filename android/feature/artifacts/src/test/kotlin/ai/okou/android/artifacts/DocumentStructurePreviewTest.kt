package ai.okou.android.artifacts

import androidx.compose.foundation.layout.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

@OptIn(ExperimentalTestApi::class)
@Config(qualifiers = "en-rUS-w320dp-h840dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class DocumentStructurePreviewTest : ArtifactPreviewFixture() {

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
        tag("artifact_json_source").assertIsDisplayed()
        text("Structure").performClick()
        compose.onNodeWithContentDescription("Collapse all").performClick()
        val first = text("[0]: \"release-needle-0\"")
        val last = text("[60]: \"release-needle-60\"")
        first.assertDoesNotExist()
        compose.runOnIdle { find.open() }
        tag("artifact_find_input").performTextInput("needle")
        val matcher = hasText("1 / 2") and hasTestTag("artifact_find_count")
        compose.waitUntilExactlyOneExists(matcher, 5_000)
        first.assertIsDisplayed()
        tag("artifact_find_next").performClick()
        compose.waitUntilExactlyOneExists(hasText("[60]: \"release-needle-60\""), 5_000)
        last.assertIsDisplayed()
        compose.runOnIdle { find.close() }
        first.assertDoesNotExist()
        last.assertDoesNotExist()
        text("items").assert(hasStateDescription("Collapsed"))
        compose.onNodeWithContentDescription("Expand all").performClick()
        first.assertIsDisplayed()
    }
}
