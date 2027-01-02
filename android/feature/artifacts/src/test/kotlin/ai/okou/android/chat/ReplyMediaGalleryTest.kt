package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.artifacts.*
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class)
@Config(qualifiers = "en-rUS-w320dp-h640dp-mdpi")
internal class ReplyMediaGalleryTest : ArtifactPreviewFixture() {
    private fun spans(source: String) =
        markdownBlocks(
                source.trimIndent(),
                inlineImages = true,
                interactiveLinks = true,
                parseHooks = MarkdownParseHooks(resolveInlineImage = ::inlineImageSource),
            )
            .replyMediaSpans { image, path -> "tile-$path-${image.ordinal}" }

    @Test
    fun repeatsKeepTheFirstKeyUntilALinkedPictureBreaksTheGroup() {
        val spans =
            spans(
                """
                ![Lake](/artifacts/aaaaaaaaaa.png)

                ![Again](/artifacts/aaaaaaaaaa.png) ![Train](/artifacts/bbbbbbbbbb.png)

                [![Open map](/artifacts/aaaaaaaaaa.png)](https://example.org)

                ![Map](/artifacts/aaaaaaaaaa.png)
            """,
            )
        val items = spans.getValue("0").single().items
        assertEquals(listOf("Lake", "Train"), items.map { it.label })
        assertEquals(listOf("tile-0-0", "tile-1-1"), items.map { it.focusKey })
        assertTrue(spans.getValue("1").single().items.isEmpty())
        assertFalse(spans.containsKey("2"))
        assertEquals("tile-3-0", spans.getValue("3").single().items.single().focusKey)
    }

    @Test
    fun aNarrowPagerKeepsItsSelectionAcrossVideoAuthorizationAndRevocation(): Unit =
        ArtifactsTestApi().use { api ->
            api.installFiles {
                file(
                    "clip",
                    "trip.mp4",
                    byteArrayOf(),
                    ref = "bbbbbbbbbb",
                    contentType = "video/mp4",
                )
            }
            // The second item is at the inclusive 10% boundary. The third starts a new row.
            val items =
                spans(
                        """
                        ![Lake](/artifacts/aaaaaaaaaa.png "100x100")
                        ![](/artifacts/bbbbbbbbbb "110x100")
                        ![Map](/artifacts/cccccccccc.png "111x100")
                    """,
                    )
                    .getValue("0")
                    .single()
                    .items
            withFixtureScope(Dispatchers.Main.immediate) { scope ->
                val images = InlineArtifactImages(api.artifacts, scope, ::artifactProblem)
                var visit: Triple<String, String, Boolean>? = null
                val actions =
                    ChatArtifactActions(
                        open = { _, _ -> error("Expected a gallery visit") },
                        restoreKey = null,
                        restored = {},
                        images = images,
                        threadId = TEST_CHAT_PERSONAL,
                        openGalleryItem = { source, key, play ->
                            visit = Triple(source, key, play)
                        },
                    )
                var lifecycle by mutableStateOf(Lifecycle.State.STARTED)
                setThemedContent {
                    ScopedEntryLifecycleOwner(lifecycle) {
                        Box(Modifier.width(180.dp)) {
                            ReplyMediaGallery(items, actions, links = null)
                        }
                    }
                }
                compose.onNodeWithContentDescription("Map").assertIsDisplayed()
                compose.onNodeWithContentDescription("Media thumbnails, 1 of 2").assertIsDisplayed()
                assertEquals(0, api.server.requestCount)

                updateAndSettle { lifecycle = Lifecycle.State.RESUMED }
                val video = hasContentDescription("trip.mp4")
                compose.waitUntilExactlyOneExists(video and isNotSelected(), 5_000)
                compose.onNode(video and isNotSelected()).performClick()
                compose.waitUntilExactlyOneExists(
                    hasContentDescription("Media thumbnails, 2 of 2"),
                    5_000,
                )
                val frame =
                    video and
                        SemanticsMatcher.keyNotDefined(SemanticsProperties.Selected) and
                        hasClickAction()
                compose.waitUntilExactlyOneExists(frame, 5_000)
                compose.onNode(frame).assertIsDisplayed().performClick()
                assertEquals(Triple("/artifacts/bbbbbbbbbb", "tile-0-1", true), visit)

                updateAndSettle { lifecycle = Lifecycle.State.STARTED }
                updateAndSettle { images.revoke("/artifacts/bbbbbbbbbb") }
                compose.onNode(video).assertDoesNotExist()
                compose.onNode(hasContentDescription("Image") and isSelected()).assertIsDisplayed()
                compose
                    .onNode(
                        hasContentDescription("Image") and hasStateDescription("Image unavailable"),
                    )
                    .assertHasNoClickAction()
            }
        }
}
