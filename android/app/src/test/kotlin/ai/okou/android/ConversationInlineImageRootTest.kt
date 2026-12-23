package ai.okou.android

import ai.okou.android.artifacts.InlineImageRequest
import ai.okou.android.chat.ChatChanges
import android.os.Looper
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.printToString
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.lifecycle.lifecycleScope
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

private val noImageState = SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription)

private fun imageState(description: String, state: String): SemanticsMatcher =
    hasContentDescription(description) and
        SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, state)

private fun loadedImage(description: String, substring: Boolean = false): SemanticsMatcher =
    hasContentDescription(description, substring = substring) and hasClickAction() and noImageState

private fun unavailableImage(description: String): SemanticsMatcher =
    imageState(description, "Image unavailable")

private fun noThumbnailImage(description: String): SemanticsMatcher =
    imageState(description, "No thumbnail") and hasClickAction()

private fun viewerImage(description: String): SemanticsMatcher =
    hasTestTag("artifact_image_transform") and hasContentDescription(description)

internal abstract class InlineImageRootTestFixture : ArtifactCatalogRootTestFixture() {
    protected fun installInlineImage(
        earlier: Boolean = false,
        open: Boolean = true,
        configure: InlineImageFixture.() -> Unit = {},
        earlierText: (InlineImageFixture.() -> String)? = null,
        posterUrls: InlineImageFixture.() -> Map<String, String> = { emptyMap() },
        latest: InlineImageFixture.() -> String? = { null },
    ): InlineImageFixture =
        InlineImageFixture(app.fixture).apply {
            configure()
            val customEarlier = earlierText?.invoke(this)
            if (customEarlier != null) {
                install(
                    latest = latest(),
                    earlier = earlier,
                    earlierText = customEarlier,
                    posterUrls = posterUrls(),
                )
            } else {
                install(latest = latest(), earlier = earlier, posterUrls = posterUrls())
            }
            if (open) openConversation()
        }

    protected fun openConversation() {
        app.responseGate.countDown()
        clickAfter("Personal chat")
    }

    protected fun currentThumbnail(source: String) = compose.runOnIdle {
        ready.chatArtifacts.inlineImages.thumbnail(CHAT_PERSONAL, source)
    }

    protected fun awaitOne(matcher: SemanticsMatcher, timeoutMs: Long = 8_000) =
        waitExists(matcher, timeoutMs)
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w1180dp-h1000dp", application = ChatListApplication::class)
internal class ConversationInlineImageRootTest : InlineImageRootTestFixture() {
    @Test
    fun imageOnlyFootnoteShowsTheAuthorizedThumbnailWithoutOpeningAnotherLink() {
        val fixture = installInlineImage {
            "Evidence[^a]\n\n[^a]: [![](/artifacts/$readyReference)](https://example.com/report)"
        }
        waitExists(loadedImage(fixture.filename), 8_000)
        text("Evidence[1]").performFirstLinkClick()
        awaitText("Footnote 1")

        val preview = hasContentDescription(fixture.filename) and noImageState and !hasClickAction()
        waitExists(preview, 8_000)
        node(preview).assertIsDisplayed()
        node(loadedImage(fixture.filename)).assertExists()
        assertTrue(fixture.originals.isEmpty())
    }

    @Test
    fun authorizedPlaceholderKeepsItsBoundsAndShowsNoFallbackBeforeDecoding() {
        val decode = CountDownLatch(1)
        val fixture =
            installInlineImage(
                open = false,
                configure = {
                    beforeReadyThumbnail = { check(decode.await(10, TimeUnit.SECONDS)) }
                },
            )
        val image = hasContentDescription(fixture.readyAlt)
        val loading = imageState(fixture.readyAlt, "Loading image…") and hasClickAction()
        val followingText = text("The release is ready for review.")
        val (frame, textBounds) =
            releaseLatchesResult(decode) {
                openConversation()
                waitExists(loading)
                text("View original", useUnmergedTree = true).assertDoesNotExist()
                node(loading).bounds() to followingText.bounds()
            }
        val loaded = image and noImageState
        waitExists(loaded)
        assertEquals(frame, node(loaded).bounds())
        assertEquals(textBounds, followingText.bounds())
        text("View original", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun failedThumbnailDecodeKeepsTheFrameAndOpensTheOriginal() {
        val fixture = installInlineImage(configure = { invalidReadyThumbnail = true })
        val fallback = noThumbnailImage(fixture.readyAlt)
        awaitOne(fallback)
        val frame = compose.onNode(fallback).getUnclippedBoundsInRoot()
        assertEquals(200.dp, frame.width)
        assertEquals(180.dp, frame.height)
        // The frame shows the picture glyph alone; its state and action are for TalkBack.
        compose
            .onNodeWithTag("inline_image_placeholder", useUnmergedTree = true)
            .assertIsDisplayed()
        compose.onNodeWithText("View original", useUnmergedTree = true).assertDoesNotExist()
        compose.onNode(fallback).performClick()
        awaitOne(viewerImage(fixture.readyAlt))
        awaitOriginalRequest(fixture)
    }

    @Test
    fun copiesAuthorizedImagesAndTableCellsInReadingOrder() {
        val outer = "https://example.com/rollout"
        val fixture = installInlineImage {
            val ready = "/artifacts/$readyReference"
            "Rollout checks\n\n- Build complete\n- Tests passed\n\n" +
                "![$readyAlt]($ready)\n\n" +
                "| Evidence | Note |\n| --- | --- |\n" +
                "| [![Linked chart]($ready)]($outer) | ![$deniedAlt](/artifacts/$deniedReference) |"
        }
        val ready = "/artifacts/${fixture.readyReference}"
        val mainImage = hasContentDescription(fixture.readyAlt) and hasClickAction()
        val linked = hasContentDescription("Linked chart") and hasClickAction()
        val denied = unavailableImage(fixture.deniedAlt)
        compose.waitUntil(8_000) { listOf(mainImage, linked, denied).all(::hasAny) }
        val references = fixture.references.toList()
        desc("Copy reply").assertIsDisplayed().performClick()
        val clipboard = compose.activity.clipboardManager()
        compose.waitUntil(5_000) { clipboard.primaryClip != null }

        assertEquals(
            "Rollout checks\n\n• Build complete\n• Tests passed\n" +
                "${fixture.readyAlt} [${BuildConfig.WEB_ORIGIN.trimEnd('/')}$ready]\n\n" +
                "Evidence\tNote\nLinked chart [$outer]\t${fixture.deniedAlt}",
            clipboard.primaryClip?.getItemAt(0)?.text?.toString(),
        )
        assertEquals(references, fixture.references.toList())
        assertTrue(fixture.originals.isEmpty())
        text("Reply copied").assertDoesNotExist()
    }

    @Test
    fun opensAuthorizedOriginalAndRestoresTheImageWithoutRefetchingItsThumbnail() {
        val fixture = installInlineImage(earlier = true)
        val image = hasContentDescription(fixture.readyAlt)
        waitAny(loadedImage(fixture.readyAlt))
        val frame = node(image).bounds()
        assertEquals(200.dp, frame.width)
        assertEquals(180.dp, frame.height)
        assertEquals(listOf(fixture.readyReference), fixture.references.toList())
        assertEquals(listOf(fixture.readyReference), fixture.thumbnails.toList())
        assertTrue(fixture.originals.isEmpty())

        // The cached thumbnail can be displayed before the viewer's fresh grant returns.
        val releaseViewerGrant = CountDownLatch(1)
        fixture.beforeReadyReference = { check(releaseViewerGrant.await(10, TimeUnit.SECONDS)) }
        val viewer = viewerImage(fixture.readyAlt)
        releaseLatches(releaseViewerGrant) {
            node(image).assertIsDisplayed().performClick()
            waitExists(viewer)
            node(viewer).assertIsDisplayed()
            tag("artifact_preview_title").assertIsDisplayed()
            assertTrue(fixture.originals.isEmpty())
        }
        awaitOriginalRequest(fixture)
        back()
        waitAny(image)
        node(image).assertIsDisplayed().assertIsNotFocused()
        assertEquals(frame, node(image).bounds())
        assertEquals(listOf(fixture.readyReference), fixture.thumbnails.toList())
        assertEquals(listOf(fixture.readyReference), fixture.originals.toList())
        assertEquals(
            listOf(fixture.readyReference, fixture.readyReference),
            fixture.references.toList(),
        )
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun pagesReplyImagesInOrderAndRefocusesTheOpeningOccurrence() = compose.withKeyboardInput {
        val _ = installInlineImage {
            val ready = "/artifacts/$readyReference"
            val second = "/artifacts/$earlierReference"
            """
                ![First chart]($ready)

                - [List chart]($second)
                - [![Linked chart]($ready)](https://example.com/rollout)

                | Chart |
                | --- |
                | ![Table chart]($ready) |
            """
                .trimIndent()
        }
        val first = hasContentDescription("First chart") and hasClickAction()
        awaitOne(first)
        compose.onNode(first).performClick()
        val pager = compose.onNodeWithTag("image_viewer_pager")
        fun awaitImage(name: String) {
            awaitOne(viewerImage(name))
            compose.onNodeWithTag("artifact_preview_title").assertIsDisplayed()
        }
        awaitImage("First chart")
        pager.performTouchInput { swipeLeft() }
        awaitImage("List chart")
        pager.performTouchInput { swipeLeft() }
        awaitImage("Table chart")
        back()
        awaitOne(first and isFocused())

        val card = hasContentDescription("Preview List chart") and hasClickAction()
        compose.onNode(card).performScrollTo().performClick()
        awaitImage("List chart")
        val actions =
            compose
                .onNode(viewerImage("List chart"))
                .fetchSemanticsNode()
                .config[SemanticsActions.CustomActions]
        assertTrue(
            actions.map { it.label }.containsAll(listOf("Previous image", "Next image", "Zoom in")),
        )
        val previousAction = actions.single { it.label == "Previous image" }
        compose.runOnIdle { assertTrue(previousAction.action()) }
        awaitImage("First chart")
        back()
        awaitOne(card and isFocused())

        val last = hasContentDescription("Table chart") and hasClickAction()
        compose.onNode(last).performScrollTo().performClick()
        awaitImage("Table chart")
        back()
        awaitOne(last and isFocused())
    }

    @Test
    fun keepsTheThumbnailOnForegroundUntilTheServerRevokesAccess() {
        val fixture = installInlineImage()
        val source = "/artifacts/${fixture.readyReference}"
        val loaded = loadedImage(fixture.readyAlt)
        waitExists(loaded)
        val frame = node(loaded).assertIsDisplayed().bounds()
        val images = ready.chatArtifacts.inlineImages
        val smallRequest = awaitSmallThumbnail(source)
        val previousReads = fixture.references.count { it == fixture.readyReference }
        val allowResponse = CountDownLatch(1)
        fixture.beforeReadyReference = { check(allowResponse.await(10, TimeUnit.SECONDS)) }

        releaseLatches(allowResponse) {
            resumeArtifactRoute()
            compose.waitUntil(5_000) {
                fixture.references.count { it == fixture.readyReference } > previousReads
            }
            assertEquals(frame, node(loaded).assertIsDisplayed().bounds())
            assertEquals(listOf(fixture.readyReference), fixture.thumbnails.toList())

            fixture.readyReferenceDenied = true
        }
        val unavailable = unavailableImage(fixture.readyAlt)
        waitExists(unavailable)
        node(unavailable).assert(!hasClickAction())
        assertEquals(frame, node(unavailable).bounds())
        assertEquals(listOf(fixture.readyReference), fixture.thumbnails.toList())
        compose.runOnIdle {
            images.revisit(CHAT_PERSONAL)
            assertNull(images.get(smallRequest)?.bitmap)
            assertNull(images.authorizedNames(CHAT_PERSONAL)[source])
        }
    }

    @Test
    fun refreshesTheAuthorizedFilenameWithoutDownloadingTheSameThumbnailAgain() {
        val fixture = installInlineImage { "![](/artifacts/$readyReference)" }
        val initial = loadedImage(fixture.filename)
        waitExists(initial)
        val frame = node(initial).assertIsDisplayed().bounds()

        val updatedName = "verified-rollout.png"
        fixture.filename = updatedName
        resumeArtifactRoute()

        val validated = loadedImage(updatedName)
        waitExists(validated)
        assertEquals(frame, node(validated).assertIsDisplayed().bounds())
        assertEquals(
            listOf(fixture.readyReference, fixture.readyReference),
            fixture.references.toList(),
        )
        assertEquals(listOf(fixture.readyReference), fixture.thumbnails.toList())
        assertTrue(fixture.originals.isEmpty())
    }

    @Test
    fun aNewDeliveryVersionReplacesTheInlineThumbnailWithTheSameFileId() {
        val fixture = installInlineImage { "![](/artifacts/$readyReference)" }
        val source = "/artifacts/${fixture.readyReference}"
        val images = ready.chatArtifacts.inlineImages
        compose.waitUntil(8_000) { currentThumbnail(source) != null }
        val first = currentThumbnail(source)
        val smallRequest = awaitSmallThumbnail(source)
        val small = compose.runOnIdle { images.get(smallRequest)?.bitmap }
        assertTrue(small != null)
        fixture.revisedImage = "edited.png"
        resumeArtifactRoute()
        compose.waitUntil(8_000) { currentThumbnail(source)?.let { it !== first } == true }
        assertTrue(currentThumbnail(source) !== small)
        assertEquals(listOf(fixture.readyReference, "edited.png"), fixture.thumbnails.toList())
        assertTrue(fixture.originals.isEmpty())
    }

    @Test
    fun rechecksOriginalAccessOnForegroundWhenTheThumbnailIsMissing() {
        val fixture =
            installInlineImage(configure = { missingThumbnail = true }) {
                "![](/artifacts/$readyReference)"
            }
        val missingThumbnail = noThumbnailImage(fixture.filename)
        waitExists(missingThumbnail)
        val frame = node(missingThumbnail).assertIsDisplayed().bounds()

        fixture.readyReferenceDenied = true
        resumeArtifactRoute()

        val unavailable = unavailableImage("Image")
        waitExists(unavailable, 5_000)
        desc(fixture.filename).assertDoesNotExist()
        node(unavailable).assert(!hasClickAction())
        assertEquals(frame, node(unavailable).bounds())
        assertEquals(
            listOf(fixture.readyReference, fixture.readyReference),
            fixture.references.toList(),
        )
        assertTrue(fixture.thumbnails.isEmpty())
        assertTrue(fixture.originals.isEmpty())
    }

    @Test
    fun withdrawsAnInlineImageAndItsSearchableFilenameWhenOriginalAccessIsDenied() {
        val fixture = installInlineImage(earlier = true)
        val image = hasContentDescription(fixture.readyAlt)
        waitAny(loadedImage(fixture.readyAlt))
        val frame = node(image).bounds()

        fixture.readyReferenceDenied = true
        node(image).performClick()
        awaitText("Image unavailable")
        back()
        val unavailable = unavailableImage(fixture.readyAlt)
        waitAny(unavailable)
        node(unavailable).assert(!hasClickAction())
        assertEquals(frame, node(unavailable).bounds())
        assertEquals(listOf(fixture.readyReference), fixture.thumbnails.toList())
        assertTrue(fixture.originals.isEmpty())

        val query = openFind(fixture.filename)
        awaitText("No matching messages")
        query.performTextReplacement(fixture.readyAlt)
        waitExists(hasFindMatchCount(1))
    }

    @Test
    fun cachedExternalBytesRemainUsableWhenTheOriginLaterRejectsReads() {
        val filename = "external-evidence.png"
        val url = app.fixture.server.url("/inline-thumbnail/$filename")
        val fixture = installInlineImage { "![](<$url>)" }
        val loaded = loadedImage(filename)
        waitAny(loaded)
        val frame = node(loaded).bounds()

        fixture.deniedExternalFilename = filename
        node(loaded).performClick()
        waitExists(viewerImage(filename))
        tag("artifact_preview_title").assertTextEquals(filename)
        back()
        waitExists(loaded)
        assertEquals(frame, node(loaded).bounds())
        assertEquals(listOf(filename), fixture.thumbnails.toList())

        openFind(filename)
        waitExists(hasFindMatchCount(1))
    }

    @Test
    // At phone width the table's image column stays narrower than the 200dp standalone tile, so
    // the two placements request different thumbnail sizes.
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun differentExternalThumbnailSizesReuseTheSamePersistentBytes() {
        val filename = "shared-evidence.png"
        val url = app.fixture.server.url("/inline-thumbnail/$filename")
        val fixture =
            installInlineImage(
                earlier = true,
                earlierText = {
                    "| Evidence | A | B | C | D |\n| --- | --- | --- | --- | --- |\n" +
                        "| ![Table evidence](<$url>) | a | b | c | d |"
                },
            ) {
                "![Full-width evidence](<$url>)"
            }
        val full = hasContentDescription("Full-width evidence")
        waitAny(full and hasClickAction())
        val fullWidth = node(full).bounds().width
        assertEquals(listOf(filename), fixture.thumbnails.toList())

        fixture.deniedExternalFilename = filename
        tag("conversation_reply_summary").performClick()
        val table = hasContentDescription("Table evidence")
        waitAny(table)
        node(table).performScrollTo()
        assertTrue(node(table).bounds().width < fullWidth)
        val available = hasClickAction() and noImageState
        waitAny(table and available)
        node(full).assert(available)
        assertEquals(listOf(filename), fixture.thumbnails.toList())
    }

    @Test
    fun restoresAnExternalPreviewAcrossRecreationWithoutSavingTheUrlInActivityState() {
        val filename = "external-preview.png"
        val url =
            app.fixture.server
                .url("/inline-thumbnail/$filename")
                .newBuilder()
                .addQueryParameter("test-signature", "a".repeat(26_000))
                .build()
        val fixture = installInlineImage { "![](<$url>)" }
        val loaded = loadedImage(filename)
        waitAny(loaded)
        node(loaded).performClick()
        val viewer = viewerImage(filename)
        waitExists(viewer)
        assertEquals(listOf(filename), fixture.thumbnails.toList())

        recreate()
        waitExists(viewer)
        tag("artifact_preview").assertIsDisplayed()
        back()
        waitAny(loaded)
        node(loaded).assertIsDisplayed().assertIsNotFocused()
    }

    @Test
    fun hiddenImageLoadsAndGetsFocusOnlyWhenTheFindResultOpens() = compose.withKeyboardInput {
        val fixture = installInlineImage(earlier = true)
        awaitText("The release is ready for review.")
        val latestImage = hasContentDescription(fixture.readyAlt) and noImageState
        waitAny(latestImage)
        node(latestImage).assertIsDisplayed()
        assertTrue(fixture.earlierReference !in fixture.references)

        openFind("Staging baseline")
        waitExists(hasFindMatchCount(1))
        assertTrue(fixture.earlierReference !in fixture.references)
        node(hasText(fixture.earlierAlt, substring = true) and hasClickAction())
            .assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.OnClick)
        val hit = hasTestTag("conversation_find_hit") and hasContentDescription(fixture.earlierAlt)
        try {
            waitAny(hit and isFocused())
        } catch (error: ComposeTimeoutException) {
            throw AssertionError(compose.onRoot().printToString(), error)
        }
        waitAny(hit and noImageState)
        assertTrue(fixture.earlierReference in fixture.thumbnails)
        node(hit).assertIsDisplayed()
    }

    @Test
    fun repeatedBareAndAngleBracketImagesShareAReadAndDeniedReferencesStayStatic() {
        val fixture = installInlineImage {
            "![$readyAlt](/artifacts/$readyReference)\n\n" +
                "![Duplicate](<https://app.okou.ai/artifacts/$readyReference>)\n\n" +
                "![$deniedAlt](/artifacts/$deniedReference)"
        }
        val unavailable = unavailableImage(fixture.deniedAlt)
        waitAny(unavailable)
        val ready = hasContentDescription(fixture.readyAlt)
        node(unavailable).assert(!hasClickAction())
        node(ready).performScrollTo()
        waitAny(ready and noImageState)
        assertEquals(listOf(fixture.readyReference), fixture.thumbnails.toList())
        assertEquals(
            setOf(fixture.readyReference, fixture.deniedReference),
            fixture.references.toSet(),
        )
        assertEquals(2, fixture.references.size)
        assertTrue(fixture.originals.isEmpty())
    }

    @Test
    fun removesAnInvalidatedFilenameFromAnOpenFindVisit() {
        val fixture = installInlineImage(earlier = true)
        waitAny(loadedImage(fixture.readyAlt))
        val query = openFind(fixture.filename)
        waitExists(hasFindMatchCount(1))

        (app.realtimeService as TestRealtimeService).invalidate(
            ChatChanges(artifactThreads = setOf(CHAT_PERSONAL)),
        )
        awaitText("No matching messages")
        query.performTextReplacement(fixture.readyAlt)
        waitExists(hasFindMatchCount(1))
    }

    @Test
    @Config(qualifiers = "en-rUS-w360dp-h890dp")
    fun keepsLinkedImagesInsideTheirScrollableTableCell() {
        val fixture = installInlineImage {
            // A long word holds its column at the widest floor, which takes the table past the
            // page.
            val source = "staging-baseline-".repeat(20)
            "| Evidence | Note | Source | Owner |\n| --- | --- | --- | --- |\n" +
                "| [![$readyAlt](/artifacts/$readyReference)]" +
                "(https://example.com/report) | Passed | $source | Mei |"
        }
        val loaded = loadedImage(fixture.readyAlt)
        waitAny(loaded)
        val horizontal = SemanticsProperties.HorizontalScrollAxisRange
        val grid = node(SemanticsMatcher.keyIsDefined(horizontal) and hasAnyDescendant(loaded))
        assertTrue(grid.fetchSemanticsNode().config[horizontal].maxValue() > 0f)
        val frame = node(loaded).assertIsDisplayed().bounds()
        assertEquals(144.dp, frame.width)
        assertEquals(130.dp, frame.height)
        assertEquals(listOf(fixture.readyReference), fixture.thumbnails.toList())
        assertTrue(fixture.originals.isEmpty())
    }

    @Test
    fun linkedImageOpensTheViewerAndRestoresKeyboardFocus() = compose.withKeyboardInput {
        val fixture = installInlineImage {
            "[![Open comparison](/artifacts/$readyReference)](/artifacts/$earlierReference)"
        }
        val link = hasContentDescription("Open comparison") and hasClickAction()
        waitExists(link)
        node(link).performClick()
        waitExists(viewerImage("staging-baseline.png"))
        waitUntilMainIdle(8_000) { fixture.earlierReference in fixture.originals }
        assertEquals(listOf(fixture.earlierReference), fixture.originals.toList())
        back()
        waitExists(link and isFocused())
    }

    @Test
    @Config(qualifiers = "en-rUS-w1400dp-h1460dp")
    fun keepsAllVisibleTableImagesWhenTheResultCacheIsFull() {
        val names = List(25) { "cell-$it.png" }
        val table = buildString {
            appendLine("| A | B | C | D | E |")
            appendLine("| --- | --- | --- | --- | --- |")
            for (row in names.chunked(5)) {
                appendLine(
                    row.joinToString(" | ", "| ", " |") { name ->
                        "![Table cell $name](${app.fixture.server.url("/inline-thumbnail/$name")})"
                    },
                )
            }
        }
        val fixture = installInlineImage { table }
        val loaded = loadedImage("Table cell ", substring = true)
        compose.waitUntil(10_000) {
            compose.onAllNodes(loaded).fetchSemanticsNodes().size == names.size
        }
        assertEquals(names.sorted(), fixture.thumbnails.sorted())
    }

    private fun openFind(text: String) =
        openChatAction("Find messages").let {
            tag("conversation_find_query").apply { performTextReplacement(text) }
        }

    private fun awaitSmallThumbnail(source: String): InlineImageRequest {
        val smallRequest = InlineImageRequest(CHAT_PERSONAL, source, 80)
        val smallRead = compose.runOnIdle {
            compose.activity.lifecycleScope.launch {
                ready.chatArtifacts.inlineImages.observe(smallRequest).first { it?.bitmap != null }
            }
        }
        waitIdle(8_000) { smallRead.isCompleted }
        return smallRequest
    }

    private fun awaitOriginalRequest(fixture: InlineImageFixture) {
        compose.waitUntil("original image request", 8_000) {
            // The authorization response resumes on Android Main, outside the Compose clock.
            shadowOf(Looper.getMainLooper()).idle()
            fixture.originals.isNotEmpty()
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w1180dp-h1000dp", application = ChatListApplication::class)
internal class ConversationInlineCoverRootTest : InlineImageRootTestFixture() {
    private fun installCover(
        reference: InlineImageFixture.() -> String,
        posterPath: InlineImageFixture.() -> String,
        open: Boolean = true,
        configure: InlineImageFixture.() -> Unit = {},
    ): Pair<InlineImageFixture, String> {
        lateinit var source: String
        val fixture =
            installInlineImage(
                open = open,
                configure = configure,
                posterUrls = {
                    mapOf(reference() to app.fixture.server.url(posterPath()).toString())
                },
            ) {
                "/artifacts/${reference()}".also { source = it }.let { "![Comparison]($it)" }
            }
        return fixture to source
    }

    @Test
    fun aTemporaryReplacementCoverTransferKeepsThePreviousThumbnail() {
        val (fixture, source) =
            installCover({ earlierReference }, { "/artifacts/$readyReference" }, open = false)
        val transferFailed = AtomicBoolean(false)
        interceptPath("/inline-original/updated-cover.png") { _, _ ->
            transferFailed.set(true)
            jsonResponse("""{"error":{"code":"UNAVAILABLE","message":"Try again"}}""")
                .setResponseCode(503)
        }
        openConversation()
        compose.waitUntil(8_000) { currentThumbnail(source) != null }
        val first = currentThumbnail(source)
        fixture.revisedImage = "updated-cover.png"
        resumeArtifactRoute()
        waitIdle(8_000) {
            transferFailed.get() &&
                ready.chatArtifacts.inlineImages.thumbnail(CHAT_PERSONAL, source) === first
        }
        node(loadedImage("Comparison")).assertIsDisplayed()
    }

    @Test
    fun temporaryCoverFailureKeepsTheOriginalActionAndRetiresAReplacedImage() {
        val (fixture, source) =
            installCover({ readyReference }, { "/artifacts/$earlierReference" }, open = false)
        val coverUnavailable = AtomicBoolean(true)
        interceptPath("/api/artifact-references/${fixture.earlierReference}") { req, prev ->
            if (coverUnavailable.get()) {
                jsonResponse("""{"error":{"code":"UNAVAILABLE","message":"Cover unavailable"}}""")
                    .setResponseCode(503)
            } else prev(req)
        }
        openConversation()
        val missing = noThumbnailImage("Comparison")
        waitExists(missing)
        assertTrue(fixture.originals.isEmpty())

        coverUnavailable.set(false)
        resumeArtifactRoute()
        val rendered = loadedImage("Comparison")
        waitExists(rendered)
        assertEquals(listOf(fixture.earlierReference), fixture.originals.toList())

        coverUnavailable.set(true)
        fixture.filename = "renamed-original.png"
        resumeArtifactRoute()
        val images = ready.chatArtifacts.inlineImages
        waitIdle(8_000) { images.authorizedNames(CHAT_PERSONAL)[source] == fixture.filename }
        node(rendered).assertIsDisplayed()

        fixture.revisedImage = "edited-original.png"
        resumeArtifactRoute()
        waitExists(missing)
        assertNull(currentThumbnail(source))
        node(missing).performClick()
        waitExists(viewerImage("Comparison"))
        assertEquals(
            listOf(fixture.earlierReference, "edited-original.png"),
            fixture.originals.toList(),
        )
    }

    @Test
    fun rechecksASeparateCoverAndKeepsTheOriginalActionAfterTheCoverIsRevoked() {
        val (fixture, source) = installCover({ earlierReference }, { "/artifacts/$readyReference" })
        compose.waitUntil(8_000) { currentThumbnail(source) != null }
        val first = currentThumbnail(source)
        assertEquals(listOf(fixture.readyReference), fixture.originals.toList())

        fixture.revisedImage = "updated-cover.png"
        resumeArtifactRoute()
        compose.waitUntil(8_000) { currentThumbnail(source)?.let { it !== first } == true }
        assertEquals(
            listOf(fixture.readyReference, "updated-cover.png"),
            fixture.originals.toList(),
        )

        fixture.readyReferenceDenied = true
        resumeArtifactRoute()
        val unavailableCover = noThumbnailImage("Comparison")
        waitExists(unavailableCover)
        assertNull(currentThumbnail(source))
        node(unavailableCover).performClick()
        waitExists(viewerImage("Comparison"))
        assertTrue(fixture.earlierReference in fixture.originals)
    }

    @Test
    fun deniedCoverTransferLeavesTheSeparatelyAuthorizedOriginalAvailable() {
        val cover = "unavailable-cover.png"
        val (fixture, _) =
            installCover(
                { earlierReference },
                { "/inline-thumbnail/$cover" },
                configure = { deniedExternalFilename = cover },
            )
        val fallback = noThumbnailImage("Comparison")
        waitExists(fallback)
        assertEquals(listOf(cover), fixture.thumbnails.toList())
        assertTrue(fixture.originals.isEmpty())
        node(fallback).performClick()
        waitExists(viewerImage("Comparison"))
        assertTrue(fixture.earlierReference in fixture.originals)
    }
}
