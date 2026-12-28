package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.artifacts.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.SemanticsMatcher as Matcher
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.unit.*
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@OptIn(ExperimentalTestApi::class)
@Config(
    qualifiers = "en-rUS-w320dp-h640dp-mdpi",
    application = TestOkouApplication::class,
)
internal class ConversationMediaGalleryTest : ActivityComposeFixture() {
    @Test
    fun markedIllustrationsKeepDescriptionsAndGridTilesOpenIndependently() =
        withMissingThumbnails(
            """
                ![Train](</artifacts/aaaaaaaaaa.png> "image_list 640x640") An express service.

                ![Lake](</artifacts/bbbbbbbbbb.png> "image_grid")

                ![Letter](</artifacts/cccccccccc.png> "image_grid 900x1200")

                ![Report](/artifacts/dddddddddd.png "image_list") See [details](https://example.org).
                """,
        ) {
            assertDisplayed("Train", "An express service.")
            desc("Train").assertHeightIsEqualTo(108.dp)
            assertDisplayed(desc("Lake"), desc("Letter"))
            text("Report See details.").assertIsDisplayed()
            desc("Media thumbnails", substring = true).assertDoesNotExist()
        }

    @Test fun landscapeLoadsFirst() = verifyDelayedPreviews(landscapeFirst = true)

    @Test fun squareLoadsFirst() = verifyDelayedPreviews(landscapeFirst = false)

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun photoAndVideoPosterKeepTheSameMarginsWhenSwitchingPages(): Unit =
        ChatListApiFixture().use { api ->
            val fixture = InlineImageFixture(api).apply { install(earlier = false) }
            val clip = "0123456789ab4def8123456789abcdef"
            val video = api.server.url("/original/clip.mp4")
            val poster = api.server.url("/inline-thumbnail/clip.png")
            api.interceptCommandPath("/api/artifact-references/$clip") {
                """{"url":"$video","downloadUrl":"$video","filename":"clip.mp4","contentType":"video/mp4","previewImageUrl":"$poster","expiresAt":"2099-01-01T00:00:00.000Z","downloadAllowed":true,"target":{"kind":"file","id":"video-1"}}"""
                    .toJsonResponse()
            }
            // Both previews are 16:10 in the same unsized 16:9 row.
            val bytes = testPngBytes(160, 100, android.graphics.Color.MAGENTA)
            for (name in listOf(fixture.readyReference, "clip.png")) {
                api.interceptCommandPath("/inline-thumbnail/$name") {
                    MockResponse()
                        .setHeader("Content-Type", "image/png")
                        .setBody(Buffer().write(bytes))
                }
            }
            val source = "![Sail](/artifacts/${fixture.readyReference}) ![Film](/artifacts/$clip)"
            withGallery(api, { source }) {
                fun margin(label: String): Int {
                    val page =
                        awaitMatch(
                            hasContentDescription(label) and
                                hasClickAction() and
                                Matcher.keyNotDefined(SemanticsProperties.Selected) and
                                Matcher.keyNotDefined(SemanticsProperties.StateDescription),
                        )
                    val image = page.captureToImage().asAndroidBitmap()
                    val y = image.height / 2
                    val inset = image.width / 40
                    val left = image.getPixel(inset, y)
                    assertEquals(left, image.getPixel(image.width - 1 - inset, y))
                    assertNotEquals(left, image.getPixel(image.width / 4, y))
                    return left
                }
                node(hasContentDescription("Film") and isNotSelected()).performClick()
                waitDesc("Media thumbnails, 2 of 2")
                waitExists(hasTestTag("inline_video_play_badge"), useUnmergedTree = true)
                val videoMargin = margin("Film")
                node(hasContentDescription("Sail") and isNotSelected()).performClick()
                waitDesc("Media thumbnails, 1 of 2")
                assertEquals(videoMargin, margin("Sail"))
            }
        }

    @Test
    fun sizedPreviewsReserveSeparateRowsBeforeAnyBitmapArrives() =
        withMissingThumbnails(
            """
                ![Train](</artifacts/aaaaaaaaaa.png> "1600x900")

                ![Lake](</artifacts/bbbbbbbbbb.png> "800x450")

                ![Letter](</artifacts/cccccccccc.png> "900x1200")
                """,
        ) {
            waitDesc("Media thumbnails, 1 of 2")
            val frame = Matcher.keyNotDefined(SemanticsProperties.Selected)
            node(hasContentDescription("Train") and frame).assertHeightIsEqualTo(135.dp)
            desc("Letter").assertHeightIsEqualTo(320.dp)
            node(hasContentDescription("Lake") and isNotSelected()).performClick()
            waitDesc("Media thumbnails, 2 of 2")
            node(hasContentDescription("Lake") and frame).assertHeightIsEqualTo(135.dp)
            desc("Letter").assertHeightIsEqualTo(320.dp)
        }

    @Test
    fun tallPhoneScreenshotsFitAndLongerPagesStopAtTheSameHeight() =
        withMissingThumbnails(
            """
                ![Phone](/artifacts/aaaaaaaaaa.png "1080x2160")
                ![Page](/artifacts/bbbbbbbbbb.png "1080x15040")
                ![Screen](/artifacts/cccccccccc.png "1080x2400")
                """,
            width = 117.dp,
        ) {
            waitDesc("Media thumbnails, 1 of 2")
            val frame = Matcher.keyNotDefined(SemanticsProperties.Selected)
            desc("Phone").assertHeightIsEqualTo(234.dp)
            node(hasContentDescription("Page") and frame).assertHeightIsEqualTo(260.dp)
            node(hasContentDescription("Screen") and isNotSelected()).performClick()
            waitDesc("Media thumbnails, 2 of 2")
            node(hasContentDescription("Screen") and frame).assertHeightIsEqualTo(260.dp)
        }

    @Test
    fun aTenPercentHeightDifferenceStaysTogetherButOneMorePixelSplitsTheRow() =
        withMissingThumbnails(
            """
                ![First](/artifacts/aaaaaaaaaa.png "480x700")
                ![Second](/artifacts/bbbbbbbbbb.png "480x770")
                ![Third](/artifacts/cccccccccc.png "480x771")
                """,
            width = 144.dp,
        ) {
            waitDesc("Media thumbnails, 1 of 2")
            node(hasContentDescription("First") and isSelected()).assertIsDisplayed()
            node(hasContentDescription("Second") and isNotSelected()).performClick()
            waitDesc("Media thumbnails, 2 of 2")
            desc("Third").assertIsDisplayed()
        }

    @Test
    fun proseAfterAGalleryContinuationKeepsOneParagraphGap(): Unit =
        ChatListApiFixture().use { api ->
            api.interceptCommand { MockResponse().setResponseCode(404) }
            var media by mutableStateOf("![First](https://a.okou.io/aaaaaaaaaa.png)\n\n")
            withGallery(api, { "${media}Read on" }) {
                fun anchor() = text("Read on", substring = true).bounds().top
                val top = anchor()
                compose.runOnIdle { media += "![Second](https://a.okou.io/bbbbbbbbbb.png)\n\n" }
                waitDesc("Media thumbnails, 1 of 2")
                assertEquals(top + 64.dp, anchor())
                compose.runOnIdle { media += "![Third](/artifacts/cccccccccc.png)\n\n" }
                waitDesc("Media thumbnails, 1 of 3")
                assertEquals(top + 64.dp, anchor())
            }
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

    @Test
    fun resizingAndSwipingRevealTheSelectedThumbnailInALongRow(): Unit =
        ChatListApiFixture().use { api ->
            api.interceptCommand { MockResponse().setResponseCode(404) }
            val source =
                ('a'..'f').joinToString(" ") {
                    "![Photo $it](/artifacts/${it.toString().repeat(10)}.png)"
                }
            var width by mutableStateOf(240.dp)
            withGallery(api, { source }, width = { width }) {
                fun assertFullyVisible(label: String, position: Int) {
                    val selected = node(hasContentDescription(label) and isSelected())
                    selected.assertIsDisplayed()
                    val bounds = selected.bounds()
                    val row = desc("Media thumbnails, $position of 6")
                    row.assertWidthIsEqualTo(width)
                    val strip = row.bounds()
                    assertTrue(bounds.left >= strip.left && bounds.right <= strip.right)
                }
                val row = desc("Media thumbnails, 1 of 6")
                row.assertWidthIsEqualTo(240.dp).performScrollToIndex(5)
                desc("Photo f").clickAndExpect { waitDesc("Media thumbnails, 6 of 6") }
                assertFullyVisible("Photo f", 6)
                compose.runOnIdle { width = 180.dp }
                assertFullyVisible("Photo f", 6)

                desc("Media thumbnails, 6 of 6").performScrollToIndex(0)
                desc("Photo a").assertIsDisplayed()
                val page = Matcher.keyNotDefined(SemanticsProperties.Selected)
                node(hasContentDescription("Photo f") and page).performTouchInput { swipeRight() }
                waitDesc("Media thumbnails, 5 of 6")
                assertFullyVisible("Photo e", 5)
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
                                    mediaGalleryEnabled = true,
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

    private fun verifyDelayedPreviews(landscapeFirst: Boolean): Unit =
        ChatListApiFixture().use { api ->
            val fixture = InlineImageFixture(api).apply { install(earlier = false) }
            val landscape = "/artifacts/${fixture.readyReference}"
            val square = "/artifacts/${fixture.earlierReference}"
            val wideGate = TestGate()
            val squareGate = TestGate()
            fun delay(source: String, gate: TestGate, bytes: ByteArray): Unit =
                api.interceptCommandPath("/inline-thumbnail/${source.substringAfterLast('/')}") {
                    gate.hold()
                    MockResponse()
                        .setHeader("Content-Type", "image/png")
                        .setBody(Buffer().write(bytes))
                }
            delay(landscape, wideGate, testPngBytes(160, 90))
            delay(square, squareGate, testPngBytes(100, 100))
            compose.withViewModel(
                "gallery",
                { ArtifactCatalogModel(api.service.artifacts) { throw it } },
            ) { catalog ->
                try {
                    var opened: Pair<String, String>? = null
                    var restore by mutableStateOf<String?>(null)
                    val restoration = StateRestorationTester(compose)
                    restoration.setContent {
                        OkouTheme {
                            Column(
                                Modifier.width(240.dp)
                                    .height(340.dp)
                                    .verticalScroll(rememberScrollState()),
                            ) {
                                Spacer(Modifier.height(240.dp))
                                HistoryMarkdown(
                                    source =
                                        "![Wide]($landscape) ![Square]($square)\n\nReading anchor",
                                    style = MaterialTheme.typography.bodyLarge,
                                    artifacts =
                                        ChatArtifactActions(
                                                open = { _, _ ->
                                                    error("Expected the inline viewer")
                                                },
                                                restoreKey = restore,
                                                restored = { restore = null },
                                                images = catalog.inlineImages,
                                                threadId = CHAT_PERSONAL,
                                                openInlineImage = { link, key ->
                                                    opened = link to key
                                                },
                                                mediaGalleryEnabled = true,
                                            )
                                            .toConversationPresentation(),
                                    messageId = "gallery",
                                    artifactTurnKey = "gallery",
                                )
                                Spacer(Modifier.height(340.dp))
                            }
                        }
                    }
                    val anchor =
                        text("Reading anchor").performScrollTo().fetchSemanticsNode().boundsInRoot
                    val page = Matcher.keyNotDefined(SemanticsProperties.Selected)
                    val frame = node(hasContentDescription("Wide") and page).bounds()
                    fun assertStable(label: String) {
                        val actual = text("Reading anchor").fetchSemanticsNode().boundsInRoot
                        assertEquals(anchor, actual)
                        assertEquals(frame, node(hasContentDescription(label) and page).bounds())
                        node(hasContentDescription(label) and isSelected()).assertIsDisplayed()
                    }
                    restoration.emulateSavedInstanceStateRestore()
                    assertStable("Wide")
                    fun release(source: String, gate: TestGate) {
                        gate.open()
                        // The 128px strip can finish first. The main preview must be ready
                        // even if the other page is still selected and blocked on its gate.
                        val frameRequest =
                            InlineImageRequest(CHAT_PERSONAL, source, 240, height = 2048)
                        waitIdle(5_000) {
                            catalog.inlineImages.get(frameRequest)?.status ==
                                InlineImageStatus.Ready
                        }
                    }
                    if (landscapeFirst) release(landscape, wideGate)
                    else release(square, squareGate)
                    assertStable("Wide")
                    desc("Square").clickAndExpect { waitDesc("Media thumbnails, 2 of 2") }
                    assertStable("Square")
                    if (landscapeFirst) release(square, squareGate)
                    else release(landscape, wideGate)
                    val ready =
                        hasContentDescription("Square") and
                            page and
                            hasClickAction() and
                            Matcher.keyNotDefined(SemanticsProperties.StateDescription)
                    waitExists(ready, 5_000)
                    assertStable("Square")
                    node(ready).performClick()
                    val (link, key) = checkNotNull(opened)
                    assertEquals(square, link)
                    desc("Wide").clickAndExpect { waitDesc("Media thumbnails, 1 of 2") }
                    node(hasContentDescription("Wide") and page)
                        .assert(Matcher.keyNotDefined(SemanticsProperties.StateDescription))
                    compose.runOnIdle { restore = key }
                    waitDesc("Media thumbnails, 2 of 2")
                    assertStable("Square")
                } finally {
                    wideGate.open()
                    squareGate.open()
                }
            }
        }
}
