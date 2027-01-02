package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.artifacts.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class)
@Config(
    qualifiers = "en-rUS-w320dp-h640dp-mdpi",
    application = TestOkouApplication::class,
)
internal class ConversationMediaGalleryTest : ActivityComposeFixture() {
    @Test
    fun aGalleryInsideAClosedSectionDoesNotConsumeTheNextImage() =
        withMissingThumbnails(
            """
                <details>
                <summary>Earlier</summary>

                ![Lake](/artifacts/aaaaaaaaaa.png)

                </details>
                ![Train](/artifacts/bbbbbbbbbb.png)
            """,
        ) {
            desc("Train").assertIsDisplayed()
            desc("Lake").assertDoesNotExist()
            text("Earlier").performClick()
            desc("Lake").assertIsDisplayed()
            desc("Train").assertExists()
        }

    @Test
    fun markedIllustrationsKeepDescriptionsAndGridTilesOpenIndependently() =
        withMissingThumbnails(
            """
                ![Train](</artifacts/aaaaaaaaaa.png> "image_list 640x640") An express service.

                ![Lake](</artifacts/bbbbbbbbbb.png> "image_grid")

                ![Letter](</artifacts/cccccccccc.png> "image_grid 900x1200")

                ![Report](/artifacts/dddddddddd.png "image_list") Shows `1 ...` and [details](https://example.org).

                ![Mixed](/artifacts/eeeeeeeeee.png "image_list") Compare ![Other](/artifacts/ffffffffff.png).
                """,
        ) {
            assertDisplayed("Train", "An express service.")
            desc("Train").assertHeightIsEqualTo(108.dp)
            assertDisplayed(desc("Lake"), desc("Letter"))
            assertDisplayed("Report", "Shows 1 ... and details.")
            desc("Report").assertHeightIsEqualTo(108.dp)
            text("Mixed Compare Other.").assertIsDisplayed()
            desc("Media thumbnails", substring = true).assertDoesNotExist()
        }

    @Test
    fun referencesKeepListTextAndPunctuationWithoutCreatingThumbnails(): Unit =
        ChatListApiFixture().use { api ->
            val links =
                ('a'..'i')
                    .mapIndexed { index, name ->
                        "[${index + 1}](/artifacts/${name.toString().repeat(10)}.png)"
                    }
                    .joinToString(" · ")
            val source = "- $links\n- ![Web](/artifacts/aaaaaaaaaa.png), verified."
            withGallery(api, { source }) {
                assertDisplayed("1 · 2 · 3 · 4 · 5 · 6 · 7 · 8 · 9", "Web, verified.")
                desc("Media thumbnails", substring = true).assertDoesNotExist()
            }
        }

    @Test
    fun thumbnailsWithoutAltTextAnnounceOnlyAuthorizedNamesOrMediaTypes(): Unit =
        ChatListApiFixture().use { api ->
            val fixture = InlineImageFixture(api).apply { install(earlier = false) }
            api.interceptCommandPath("/api/artifact-references/recording1.mp4") {
                MockResponse().setResponseCode(404)
            }
            val source =
                "![](/artifacts/${fixture.readyReference}) ![](/artifacts/${fixture.deniedReference}) ![](/artifacts/recording1.mp4)"
            withGallery(api, { source }) {
                waitExists(hasContentDescription(fixture.filename) and isSelected(), 5_000)
                node(hasContentDescription("Video") and isNotSelected()).assertIsDisplayed()
                node(hasContentDescription("Image") and isNotSelected()).performClick()
                waitDesc("Media thumbnails, 2 of 3")
                node(hasContentDescription("Image") and isSelected()).assertIsDisplayed()
            }
        }

    private fun withMissingThumbnails(source: String, width: Dp = 240.dp, verify: () -> Unit) =
        ChatListApiFixture().use { api ->
            api.interceptCommand { MockResponse().setResponseCode(404) }
            val markdown = source.trimIndent()
            withGallery(api, { markdown }, { width }, verify)
        }

    private fun withGallery(
        api: ChatListApiFixture,
        source: () -> String,
        width: () -> Dp = { 240.dp },
        verify: () -> Unit,
    ) {
        compose.withViewModel(
            "gallery",
            { ArtifactCatalogModel(api.service.artifacts) { throw it } },
        ) { catalog ->
            compose.setSystemThemedContent {
                Column(Modifier.width(width())) {
                    HistoryMarkdown(
                        source = source(),
                        style = MaterialTheme.typography.bodyLarge,
                        artifacts =
                            ChatArtifactActions(
                                    open = { _, _ -> },
                                    restoreKey = null,
                                    restored = {},
                                    images = catalog.inlineImages,
                                    threadId = CHAT_PERSONAL,
                                )
                                .toConversationPresentation(),
                        messageId = "gallery",
                        artifactTurnKey = "gallery",
                        links = testLinkActions(),
                    )
                }
            }
            verify()
        }
    }
}
