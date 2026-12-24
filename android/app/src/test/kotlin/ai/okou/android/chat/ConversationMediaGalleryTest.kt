package ai.okou.android.chat

import ai.okou.android.ActivityComposeFixture
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.InlineImageFixture
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.artifacts.ArtifactCatalogModel
import ai.okou.android.testPngBytes
import ai.okou.android.withViewModel
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w320dp-h640dp-mdpi",
    application = TestOkouApplication::class,
)
internal class ConversationMediaGalleryTest : ActivityComposeFixture() {
    @Test fun firstPictureLoadsFirst() = verifyDelayedPreviews(earlierFirst = true)

    @Test fun secondPictureLoadsFirst() = verifyDelayedPreviews(earlierFirst = false)

    // Both frames fit on the screen, as they would in the scrolling transcript.
    @Config(qualifiers = "en-rUS-w320dp-h960dp-mdpi")
    @Test
    fun aMeasuredPictureTakesItsOwnShapeAndAnUnlikeNeighbourItsOwnFrame() {
        ChatListApiFixture().use { api ->
            val fixture = InlineImageFixture(api).apply { install(earlier = false) }
            val sizes =
                mapOf(
                    fixture.readyReference to (90 to 120),
                    fixture.earlierReference to (50 to 200),
                )
            for ((name, size) in sizes) api.interceptCommandPath("/inline-thumbnail/$name") {
                MockResponse()
                    .setHeader("Content-Type", "image/png")
                    .setBody(Buffer().write(testPngBytes(size.first, size.second)))
            }
            var source by mutableStateOf("![Portrait](/artifacts/${fixture.readyReference})")
            withGallery(api, { source }) {
                fun height(label: String) =
                    node(
                            hasContentDescription(label) and
                                SemanticsMatcher.keyNotDefined(SemanticsProperties.Selected),
                        )
                        .getUnclippedBoundsInRoot()
                        .height
                compose.waitUntil(5_000) { height("Portrait") == 320.dp }
                compose.runOnIdle { source += " ![Tall](/artifacts/${fixture.earlierReference})" }
                waitExists(
                    hasContentDescription("Tall") and
                        SemanticsMatcher.keyNotDefined(SemanticsProperties.Selected),
                    5_000,
                )
                // The tallest frame is 9:16, and a frame of one picture has no thumbnails.
                compose.waitUntil(5_000) { height("Tall") in 426.dp..427.dp }
                assertEquals(320.dp, height("Portrait"))
                desc("Media thumbnails", substring = true).assertDoesNotExist()
            }
        }
    }

    @Test
    fun rowsCompareTheirWholeRangeOfShapes() {
        fun rows(vararg ratios: Float?) =
            galleryRows(
                    ratios.indices.map { MarkdownMediaItem("$it", "$it", "$it") },
                    ratios.withIndex().mapNotNull { (i, r) -> r?.let { "$i" to it } }.toMap(),
                )
                .map { row -> row.items.map { it.source.toInt() } to row.ratio }

        assertEquals(listOf(listOf(0, 1) to null), rows(null, null))
        assertEquals(listOf(listOf(0, 1) to 1.5f), rows(null, 1.5f))
        // Each step is under 10%, but the third is not within 10% of the first.
        assertEquals(
            listOf(listOf(0, 1) to 1f, listOf(2, 3) to 1.16f),
            rows(1f, 1.08f, 1.16f, null),
        )
    }

    @Test
    fun proseAfterAGalleryContinuationKeepsOneParagraphGap() {
        ChatListApiFixture().use { api ->
            api.interceptCommand { MockResponse().setResponseCode(404) }
            var media by mutableStateOf("[First](https://a.okou.io/aaaaaaaaaa.png)\n\n")
            withGallery(api, { "${media}Read on" }) {
                fun anchor() = text("Read on", substring = true).getUnclippedBoundsInRoot().top
                val top = anchor()
                compose.runOnIdle { media += "[Second](https://a.okou.io/bbbbbbbbbb.png) " }
                waitDesc("Media thumbnails, 1 of 2")
                assertEquals(top + 64.dp, anchor())
                compose.runOnIdle { media += "\n\n![Third](/artifacts/cccccccccc.png) " }
                waitDesc("Media thumbnails, 1 of 3")
                assertEquals(top + 64.dp, anchor())
            }
        }
    }

    @Test
    fun thumbnailsWithoutAltTextAnnounceOnlyAuthorizedNamesOrMediaTypes() {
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
    }

    @Test
    fun resizingAndSwipingRevealTheSelectedThumbnailInALongRow() {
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
                    val bounds = selected.getUnclippedBoundsInRoot()
                    val row = desc("Media thumbnails, $position of 6")
                    row.assertWidthIsEqualTo(width)
                    val strip = row.getUnclippedBoundsInRoot()
                    assertTrue(bounds.left >= strip.left && bounds.right <= strip.right)
                }
                val row = desc("Media thumbnails, 1 of 6")
                row.assertWidthIsEqualTo(240.dp).performScrollToIndex(5)
                desc("Photo f").performClick()
                waitDesc("Media thumbnails, 6 of 6")
                assertFullyVisible("Photo f", 6)
                compose.runOnIdle { width = 180.dp }
                assertFullyVisible("Photo f", 6)

                desc("Media thumbnails, 6 of 6").performScrollToIndex(0)
                desc("Photo a").assertIsDisplayed()
                val page = SemanticsMatcher.keyNotDefined(SemanticsProperties.Selected)
                node(hasContentDescription("Photo f") and page).performTouchInput { swipeRight() }
                waitDesc("Media thumbnails, 5 of 6")
                assertFullyVisible("Photo e", 5)
            }
        }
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
            compose.setContent {
                OkouTheme {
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
                                ),
                            messageId = "gallery",
                            artifactTurnKey = "gallery",
                            links = ConversationLinkActions({ _, _ -> }, null, {}),
                        )
                    }
                }
            }
            verify()
        }
    }

    private fun verifyDelayedPreviews(earlierFirst: Boolean) {
        ChatListApiFixture().use { api ->
            val fixture = InlineImageFixture(api).apply { install(earlier = false) }
            val first = "/artifacts/${fixture.readyReference}"
            val second = "/artifacts/${fixture.earlierReference}"
            val firstGate = TestGate()
            val secondGate = TestGate()
            fun delay(source: String, gate: TestGate, bytes: ByteArray) {
                api.interceptCommandPath("/inline-thumbnail/${source.substringAfterLast('/')}") {
                    gate.hold()
                    MockResponse()
                        .setHeader("Content-Type", "image/png")
                        .setBody(Buffer().write(bytes))
                }
            }
            delay(first, firstGate, testPngBytes(160, 90))
            delay(second, secondGate, testPngBytes(320, 180))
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
                                        "![First]($first) ![Second]($second)\n\nReading anchor",
                                    style = MaterialTheme.typography.bodyLarge,
                                    artifacts =
                                        ChatArtifactActions(
                                            open = { _, _ -> error("Expected the inline viewer") },
                                            restoreKey = restore,
                                            restored = { restore = null },
                                            images = catalog.inlineImages,
                                            threadId = CHAT_PERSONAL,
                                            openInlineImage = { link, key -> opened = link to key },
                                            mediaGalleryEnabled = true,
                                        ),
                                    messageId = "gallery",
                                    artifactTurnKey = "gallery",
                                )
                                Spacer(Modifier.height(340.dp))
                            }
                        }
                    }
                    val anchor =
                        text("Reading anchor").performScrollTo().fetchSemanticsNode().boundsInRoot
                    val page = SemanticsMatcher.keyNotDefined(SemanticsProperties.Selected)
                    val frame =
                        node(hasContentDescription("First") and page).getUnclippedBoundsInRoot()
                    fun assertStable(label: String) {
                        assertEquals(
                            anchor,
                            text("Reading anchor").fetchSemanticsNode().boundsInRoot,
                        )
                        assertEquals(
                            frame,
                            node(hasContentDescription(label) and page).getUnclippedBoundsInRoot(),
                        )
                        node(hasContentDescription(label) and isSelected()).assertIsDisplayed()
                    }
                    restoration.emulateSavedInstanceStateRestore()
                    assertStable("First")
                    fun release(source: String, gate: TestGate) {
                        gate.open()
                        waitIdle(5_000) {
                            catalog.inlineImages.thumbnail(CHAT_PERSONAL, source) != null
                        }
                    }
                    if (earlierFirst) release(first, firstGate) else release(second, secondGate)
                    assertStable("First")
                    desc("Second").performClick()
                    waitDesc("Media thumbnails, 2 of 2")
                    assertStable("Second")
                    if (earlierFirst) release(second, secondGate) else release(first, firstGate)
                    val ready =
                        hasContentDescription("Second") and
                            page and
                            hasClickAction() and
                            SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription)
                    waitExists(ready, 5_000)
                    assertStable("Second")
                    node(ready).performClick()
                    val (link, key) = checkNotNull(opened)
                    assertEquals(second, link)
                    desc("First").performClick()
                    waitDesc("Media thumbnails, 1 of 2")
                    compose.runOnIdle { restore = key }
                    waitDesc("Media thumbnails, 2 of 2")
                    assertStable("Second")
                } finally {
                    firstGate.open()
                    secondGate.open()
                }
            }
        }
    }
}
