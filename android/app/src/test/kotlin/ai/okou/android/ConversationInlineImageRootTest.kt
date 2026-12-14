package ai.okou.android

import ai.okou.android.artifacts.InlineImageRequest
import ai.okou.android.chat.ChatChanges
import android.content.ClipboardManager
import android.os.Build
import android.os.Looper
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w1180dp-h1000dp", application = ChatListApplication::class)
internal class ConversationInlineImageRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    fun authorizedPlaceholderKeepsItsBoundsAndShowsNoFallbackBeforeDecoding() {
        val fixture = InlineImageFixture(app.fixture)
        val decode = CountDownLatch(1)
        fixture.beforeReadyThumbnail = { check(decode.await(10, TimeUnit.SECONDS)) }
        fixture.install(earlier = false)
        val image = hasContentDescription(fixture.readyAlt)
        val loading =
            image and
                hasClickAction() and
                SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Loading image…")
        val followingText = compose.onNodeWithText("The release is ready for review.")
        val (frame, textBounds) =
            try {
                openConversation()
                compose.waitUntilExactlyOneExists(loading, 8_000)
                compose.onNodeWithText("View original", useUnmergedTree = true).assertDoesNotExist()
                compose.onNode(loading).getUnclippedBoundsInRoot() to
                    followingText.getUnclippedBoundsInRoot()
            } finally {
                decode.countDown()
            }
        val loaded = image and SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription)
        compose.waitUntilExactlyOneExists(loaded, 8_000)
        assertEquals(frame, compose.onNode(loaded).getUnclippedBoundsInRoot())
        assertEquals(textBounds, followingText.getUnclippedBoundsInRoot())
        compose.onNodeWithText("View original", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun failedThumbnailDecodeShowsTheOriginalActionInsideTheSameFrame() {
        val fixture = InlineImageFixture(app.fixture)
        fixture.invalidReadyThumbnail = true
        fixture.install(earlier = false)
        openConversation()
        val fallback =
            hasContentDescription(fixture.readyAlt) and
                hasClickAction() and
                SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "No thumbnail")
        compose.waitUntilExactlyOneExists(fallback, 8_000)
        val frame = compose.onNode(fallback).getUnclippedBoundsInRoot()
        assertEquals(240.dp, frame.width)
        assertEquals(216.dp, frame.height)
        compose.onNodeWithText("View original", useUnmergedTree = true).assertIsDisplayed()
        compose.onNode(fallback).performClick()
        compose.waitUntilExactlyOneExists(
            hasTestTag("artifact_image_transform") and hasContentDescription(fixture.readyAlt),
            8_000,
        )
        awaitOriginalRequest(fixture)
    }

    @Test
    @Config(sdk = [32, 35])
    fun copiesAuthorizedImagesAndTableCellsInReadingOrder() {
        val fixture = InlineImageFixture(app.fixture)
        val ready = "/artifacts/${fixture.readyReference}"
        val outer = "https://example.com/rollout"
        fixture.install(
            latest =
                "Rollout checks\n\n- Build complete\n- Tests passed\n\n" +
                    "![${fixture.readyAlt}]($ready)\n\n" +
                    "| Evidence | Note |\n| --- | --- |\n" +
                    "| [![Linked chart]($ready)]($outer) | ![${fixture.deniedAlt}](/artifacts/${fixture.deniedReference}) |",
            earlier = false,
        )
        openConversation()
        val mainImage = hasContentDescription(fixture.readyAlt) and hasClickAction()
        val linked = hasContentDescription("Linked chart") and hasClickAction()
        val denied =
            hasContentDescription(fixture.deniedAlt) and
                SemanticsMatcher.expectValue(
                    SemanticsProperties.StateDescription,
                    "Image unavailable",
                )
        compose.waitUntil(8_000) {
            listOf(mainImage, linked, denied).all {
                compose.onAllNodes(it).fetchSemanticsNodes().isNotEmpty()
            }
        }
        val references = fixture.references.toList()
        compose.onNodeWithContentDescription("Copy reply").assertIsDisplayed().performClick()
        val clipboard =
            checkNotNull(compose.activity.getSystemService(ClipboardManager::class.java))
        compose.waitUntil(5_000) { clipboard.primaryClip != null }

        assertEquals(
            "Rollout checks\n\n• Build complete\n• Tests passed\n" +
                "${fixture.readyAlt} [${BuildConfig.WEB_ORIGIN.trimEnd('/')}$ready]\n\n" +
                "Evidence\tNote\nLinked chart [$outer]\t${fixture.deniedAlt}",
            clipboard.primaryClip?.getItemAt(0)?.text?.toString(),
        )
        assertEquals(references, fixture.references.toList())
        assertTrue(fixture.originals.isEmpty())
        if (Build.VERSION.SDK_INT == 32) {
            compose.waitUntilExactlyOneExists(hasText("Reply copied"), 5_000)
        } else {
            compose.onNodeWithText("Reply copied").assertDoesNotExist()
        }
    }

    @Test
    fun opensAuthorizedOriginalAndRestoresTheImageWithoutRefetchingItsThumbnail() {
        val fixture = InlineImageFixture(app.fixture)
        fixture.install()
        openConversation()
        val image = hasContentDescription(fixture.readyAlt)
        val loaded =
            image and
                hasClickAction() and
                SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription)
        compose.waitUntil(8_000) { compose.onAllNodes(loaded).fetchSemanticsNodes().isNotEmpty() }
        val frame = compose.onNode(image).getUnclippedBoundsInRoot()
        assertEquals(240.dp, frame.width)
        assertEquals(216.dp, frame.height)
        assertEquals(listOf(fixture.readyReference), fixture.references.toList())
        assertEquals(listOf(fixture.readyReference), fixture.thumbnails.toList())
        assertTrue(fixture.originals.isEmpty())

        // The cached thumbnail can be displayed before the viewer's fresh grant returns.
        val releaseViewerGrant = CountDownLatch(1)
        fixture.beforeReadyReference = { check(releaseViewerGrant.await(10, TimeUnit.SECONDS)) }
        val viewerImage = hasTestTag("artifact_image_transform") and image
        try {
            compose.onNode(image).assertIsDisplayed().performClick()
            compose.waitUntilExactlyOneExists(viewerImage, 8_000)
            compose.onNode(viewerImage).assertIsDisplayed()
            compose.onNodeWithTag("artifact_preview_scope_title").assertTextEquals("Reply content")
            assertTrue(fixture.originals.isEmpty())
        } finally {
            releaseViewerGrant.countDown()
        }
        awaitOriginalRequest(fixture)
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitUntil(8_000) {
            compose.onAllNodes(image and isFocused()).fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(frame, compose.onNode(image).getUnclippedBoundsInRoot())
        assertEquals(listOf(fixture.readyReference), fixture.thumbnails.toList())
        assertEquals(listOf(fixture.readyReference), fixture.originals.toList())
        assertEquals(
            listOf(fixture.readyReference, fixture.readyReference),
            fixture.references.toList(),
        )
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun browsesReplyImagesInReadingOrderAndReturnsToTheTappedOccurrence() {
        val fixture = InlineImageFixture(app.fixture)
        val ready = "/artifacts/${fixture.readyReference}"
        val second = "/artifacts/${fixture.earlierReference}"
        fixture.install(
            latest =
                """
                ![First chart]($ready)

                - [List chart]($second)
                - [![Linked chart]($ready)](https://example.com/rollout)

                | Chart |
                | --- |
                | ![Table chart]($ready) |
            """
                    .trimIndent(),
            earlier = false,
        )
        openConversation()
        val first = hasContentDescription("First chart") and hasClickAction()
        compose.waitUntilExactlyOneExists(first, 8_000)
        compose.onNode(first).performClick()
        val pager = compose.onNodeWithTag("image_viewer_pager")
        fun awaitImage(name: String) {
            compose.waitUntilExactlyOneExists(
                hasTestTag("artifact_image_transform") and hasContentDescription(name),
                8_000,
            )
            compose.onNodeWithTag("artifact_preview_scope_title").assertTextEquals("Reply content")
        }
        awaitImage("First chart")
        pager.performTouchInput { swipeLeft() }
        awaitImage("List chart")
        pager.performTouchInput { swipeLeft() }
        awaitImage("Table chart")
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitUntilExactlyOneExists(first and isFocused(), 8_000)

        val card = hasText("List chart") and hasClickAction()
        compose.onNode(card).performScrollTo().performClick()
        awaitImage("List chart")
        val actions =
            compose
                .onNode(
                    hasTestTag("artifact_image_transform") and hasContentDescription("List chart"),
                )
                .fetchSemanticsNode()
                .config[SemanticsActions.CustomActions]
        assertTrue(
            actions.map { it.label }.containsAll(listOf("Previous image", "Next image", "Zoom in")),
        )
        val previousAction = actions.single { it.label == "Previous image" }
        compose.runOnIdle { assertTrue(previousAction.action()) }
        awaitImage("First chart")
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitUntilExactlyOneExists(card and isFocused(), 8_000)

        val last = hasContentDescription("Table chart") and hasClickAction()
        compose.onNode(last).performScrollTo().performClick()
        awaitImage("Table chart")
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitUntilExactlyOneExists(last and isFocused(), 8_000)
    }

    @Test
    fun keepsTheThumbnailOnForegroundUntilTheServerRevokesAccess() {
        val fixture = InlineImageFixture(app.fixture)
        val source = "/artifacts/${fixture.readyReference}"
        fixture.install(earlier = false)
        openConversation()
        val image = hasContentDescription(fixture.readyAlt)
        val loaded =
            image and
                hasClickAction() and
                SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription)
        compose.waitUntilExactlyOneExists(loaded, 8_000)
        val frame = compose.onNode(loaded).assertIsDisplayed().getUnclippedBoundsInRoot()
        val images = ready.chatArtifacts.inlineImages
        val smallRequest = InlineImageRequest(CHAT_PERSONAL, source, 80)
        val smallRead = compose.runOnIdle {
            compose.activity.lifecycleScope.launch {
                images.observe(smallRequest).first { it?.bitmap != null }
            }
        }
        compose.waitUntil(8_000) { compose.runOnIdle { smallRead.isCompleted } }
        val previousReads = fixture.references.count { it == fixture.readyReference }
        val allowResponse = CountDownLatch(1)
        fixture.beforeReadyReference = { check(allowResponse.await(10, TimeUnit.SECONDS)) }

        try {
            resumeArtifactRoute()
            compose.waitUntil(5_000) {
                fixture.references.count { it == fixture.readyReference } > previousReads
            }
            assertEquals(
                frame,
                compose.onNode(loaded).assertIsDisplayed().getUnclippedBoundsInRoot(),
            )
            assertEquals(listOf(fixture.readyReference), fixture.thumbnails.toList())

            fixture.readyReferenceDenied = true
        } finally {
            allowResponse.countDown()
        }
        val unavailable =
            image and
                SemanticsMatcher.expectValue(
                    SemanticsProperties.StateDescription,
                    "Image unavailable",
                )
        compose.waitUntilExactlyOneExists(unavailable, 8_000)
        compose.onNode(unavailable).assert(!hasClickAction())
        assertEquals(frame, compose.onNode(unavailable).getUnclippedBoundsInRoot())
        assertEquals(listOf(fixture.readyReference), fixture.thumbnails.toList())
        compose.runOnIdle {
            images.revisit(CHAT_PERSONAL)
            assertNull(images.get(smallRequest)?.bitmap)
            assertNull(images.authorizedNames(CHAT_PERSONAL)[source])
        }
    }

    @Test
    fun refreshesTheAuthorizedFilenameWithoutDownloadingTheSameThumbnailAgain() {
        val fixture = InlineImageFixture(app.fixture)
        fixture.install(latest = "![](/artifacts/${fixture.readyReference})", earlier = false)
        openConversation()
        val ready =
            hasClickAction() and
                SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription)
        val initial = ready and hasContentDescription(fixture.filename)
        compose.waitUntilExactlyOneExists(initial, 8_000)
        val frame = compose.onNode(initial).assertIsDisplayed().getUnclippedBoundsInRoot()

        val updatedName = "verified-rollout.png"
        fixture.filename = updatedName
        resumeArtifactRoute()

        val validated = ready and hasContentDescription(updatedName)
        compose.waitUntilExactlyOneExists(validated, 8_000)
        assertEquals(
            frame,
            compose.onNode(validated).assertIsDisplayed().getUnclippedBoundsInRoot(),
        )
        assertEquals(
            listOf(fixture.readyReference, fixture.readyReference),
            fixture.references.toList(),
        )
        assertEquals(listOf(fixture.readyReference), fixture.thumbnails.toList())
        assertTrue(fixture.originals.isEmpty())
    }

    @Test
    fun aNewDeliveryVersionReplacesTheInlineThumbnailWithTheSameFileId() {
        val fixture = InlineImageFixture(app.fixture)
        val source = "/artifacts/${fixture.readyReference}"
        fixture.install(latest = "![]($source)", earlier = false)
        openConversation()
        val images = ready.chatArtifacts.inlineImages
        compose.waitUntil(8_000) {
            compose.runOnIdle { images.thumbnail(CHAT_PERSONAL, source) != null }
        }
        val first = images.thumbnail(CHAT_PERSONAL, source)
        val smallRequest = InlineImageRequest(CHAT_PERSONAL, source, 80)
        val smallRead = compose.runOnIdle {
            compose.activity.lifecycleScope.launch {
                images.observe(smallRequest).first { it?.bitmap != null }
            }
        }
        compose.waitUntil(8_000) { compose.runOnIdle { smallRead.isCompleted } }
        val small = compose.runOnIdle { images.get(smallRequest)?.bitmap }
        assertTrue(small != null)
        fixture.revisedImage = "edited.png"
        resumeArtifactRoute()
        compose.waitUntil(8_000) {
            compose.runOnIdle {
                images.thumbnail(CHAT_PERSONAL, source)?.let { it !== first } == true
            }
        }
        assertTrue(compose.runOnIdle { images.thumbnail(CHAT_PERSONAL, source) !== small })
        assertEquals(listOf(fixture.readyReference, "edited.png"), fixture.thumbnails.toList())
        assertTrue(fixture.originals.isEmpty())
    }

    @Test
    fun rechecksOriginalAccessOnForegroundWhenTheThumbnailIsMissing() {
        val fixture = InlineImageFixture(app.fixture)
        fixture.missingThumbnail = true
        fixture.install(latest = "![](/artifacts/${fixture.readyReference})", earlier = false)
        openConversation()
        val missingThumbnail =
            hasContentDescription(fixture.filename) and
                hasClickAction() and
                SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "No thumbnail")
        compose.waitUntilExactlyOneExists(missingThumbnail, 8_000)
        val frame = compose.onNode(missingThumbnail).assertIsDisplayed().getUnclippedBoundsInRoot()

        fixture.readyReferenceDenied = true
        resumeArtifactRoute()

        val unavailable =
            hasContentDescription("Image") and
                SemanticsMatcher.expectValue(
                    SemanticsProperties.StateDescription,
                    "Image unavailable",
                )
        compose.waitUntilExactlyOneExists(unavailable, 5_000)
        compose.onNodeWithContentDescription(fixture.filename).assertDoesNotExist()
        compose.onNode(unavailable).assert(!hasClickAction())
        assertEquals(frame, compose.onNode(unavailable).getUnclippedBoundsInRoot())
        assertEquals(
            listOf(fixture.readyReference, fixture.readyReference),
            fixture.references.toList(),
        )
        assertTrue(fixture.thumbnails.isEmpty())
        assertTrue(fixture.originals.isEmpty())
    }

    @Test
    fun withdrawsAnInlineImageAndItsSearchableFilenameWhenOriginalAccessIsDenied() {
        val fixture = InlineImageFixture(app.fixture)
        fixture.install()
        openConversation()
        val image = hasContentDescription(fixture.readyAlt)
        val loaded =
            image and
                hasClickAction() and
                SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription)
        compose.waitUntil(8_000) { compose.onAllNodes(loaded).fetchSemanticsNodes().isNotEmpty() }
        val frame = compose.onNode(image).getUnclippedBoundsInRoot()

        fixture.readyReferenceDenied = true
        compose.onNode(image).performClick()
        awaitText("Image unavailable")
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        val unavailable =
            image and
                SemanticsMatcher.expectValue(
                    SemanticsProperties.StateDescription,
                    "Image unavailable",
                )
        compose.waitUntil(8_000) {
            compose.onAllNodes(unavailable).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNode(unavailable).assert(!hasClickAction())
        assertEquals(frame, compose.onNode(unavailable).getUnclippedBoundsInRoot())
        assertEquals(listOf(fixture.readyReference), fixture.thumbnails.toList())
        assertTrue(fixture.originals.isEmpty())

        compose.onNodeWithContentDescription("Chat actions").performClick()
        compose.onNodeWithText("Find messages").performClick()
        val query = compose.onNodeWithTag("conversation_find_query")
        query.performTextReplacement(fixture.filename)
        awaitText("No matching messages")
        query.performTextReplacement(fixture.readyAlt)
        compose.waitUntilExactlyOneExists(hasFindMatchCount(1), 10_000)
    }

    @Test
    fun cachedExternalBytesRemainUsableWhenTheOriginLaterRejectsReads() {
        val fixture = InlineImageFixture(app.fixture)
        val filename = "external-evidence.png"
        val url = app.fixture.server.url("/inline-thumbnail/$filename")
        fixture.install(latest = "![](<$url>)", earlier = false)
        openConversation()
        val loaded =
            hasContentDescription(filename) and
                hasClickAction() and
                SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription)
        compose.waitUntil(8_000) { compose.onAllNodes(loaded).fetchSemanticsNodes().isNotEmpty() }
        val frame = compose.onNode(loaded).getUnclippedBoundsInRoot()

        fixture.deniedExternalFilename = filename
        compose.onNode(loaded).performClick()
        compose.waitUntilExactlyOneExists(
            hasTestTag("artifact_image_transform") and hasContentDescription(filename),
            8_000,
        )
        compose.onNodeWithTag("artifact_preview_title").assertDoesNotExist()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitUntilExactlyOneExists(loaded, 8_000)
        assertEquals(frame, compose.onNode(loaded).getUnclippedBoundsInRoot())
        assertEquals(listOf(filename), fixture.thumbnails.toList())

        compose.onNodeWithContentDescription("Chat actions").performClick()
        compose.onNodeWithText("Find messages").performClick()
        compose.onNodeWithTag("conversation_find_query").performTextReplacement(filename)
        compose.waitUntilExactlyOneExists(hasFindMatchCount(1), 10_000)
    }

    @Test
    fun differentExternalThumbnailSizesReuseTheSamePersistentBytes() {
        val fixture = InlineImageFixture(app.fixture)
        val filename = "shared-evidence.png"
        val url = app.fixture.server.url("/inline-thumbnail/$filename")
        fixture.install(
            latest = "![Full-width evidence](<$url>)",
            earlierText =
                "| Evidence | A | B | C | D |\n| --- | --- | --- | --- | --- |\n" +
                    "| ![Table evidence](<$url>) | a | b | c | d |",
        )
        openConversation()
        val full = hasContentDescription("Full-width evidence")
        compose.waitUntil(8_000) {
            compose.onAllNodes(full and hasClickAction()).fetchSemanticsNodes().isNotEmpty()
        }
        val fullWidth = compose.onNode(full).getUnclippedBoundsInRoot().width
        assertEquals(listOf(filename), fixture.thumbnails.toList())

        fixture.deniedExternalFilename = filename
        compose.onNodeWithTag("conversation_reply_summary").performClick()
        val table = hasContentDescription("Table evidence")
        compose.waitUntil(8_000) { compose.onAllNodes(table).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(table).performScrollTo()
        assertTrue(compose.onNode(table).getUnclippedBoundsInRoot().width < fullWidth)
        val available =
            hasClickAction() and
                SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription)
        compose.waitUntil(8_000) {
            compose.onAllNodes(table and available).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNode(full).assert(available)
        assertEquals(listOf(filename), fixture.thumbnails.toList())
    }

    @Test
    fun restoresAnExternalPreviewAcrossRecreationWithoutSavingTheUrlInActivityState() {
        val fixture = InlineImageFixture(app.fixture)
        val filename = "external-preview.png"
        val url =
            app.fixture.server
                .url("/inline-thumbnail/$filename")
                .newBuilder()
                .addQueryParameter("test-signature", "a".repeat(26_000))
                .build()
        fixture.install(latest = "![](<$url>)", earlier = false)
        openConversation()
        val loaded =
            hasContentDescription(filename) and
                hasClickAction() and
                SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription)
        compose.waitUntil(8_000) { compose.onAllNodes(loaded).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(loaded).performClick()
        val viewerImage = hasTestTag("artifact_image_transform") and hasContentDescription(filename)
        compose.waitUntilExactlyOneExists(viewerImage, 8_000)
        assertEquals(listOf(filename), fixture.thumbnails.toList())

        compose.activityRule.scenario.recreate()
        compose.waitUntilExactlyOneExists(viewerImage, 8_000)
        compose.onNodeWithTag("artifact_preview").assertIsDisplayed()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitUntil(8_000) {
            compose.onAllNodes(loaded and isFocused()).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test
    fun findsAHiddenTimelineImageWithoutLoadingItUntilTheResultIsOpened() {
        val fixture = InlineImageFixture(app.fixture)
        fixture.install()
        openConversation()
        awaitText("The release is ready for review.")
        val latestImage =
            hasContentDescription(fixture.readyAlt) and
                SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription)
        compose.waitUntil(8_000) {
            compose.onAllNodes(latestImage).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNode(latestImage).assertIsDisplayed()
        assertTrue(fixture.earlierReference !in fixture.references)

        compose.onNodeWithContentDescription("Chat actions").performClick()
        compose.onNodeWithText("Find messages").performClick()
        compose.onNodeWithTag("conversation_find_query").performTextReplacement("Staging baseline")
        compose.waitUntilExactlyOneExists(hasFindMatchCount(1), 10_000)
        assertTrue(fixture.earlierReference !in fixture.references)
        compose
            .onNode(hasText(fixture.earlierAlt, substring = true) and hasClickAction())
            .assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.OnClick)
        val hit = hasTestTag("conversation_find_hit") and hasContentDescription(fixture.earlierAlt)
        try {
            compose.waitUntil(8_000) {
                compose.onAllNodes(hit and isFocused()).fetchSemanticsNodes().isNotEmpty()
            }
        } catch (error: ComposeTimeoutException) {
            throw AssertionError(compose.onRoot().printToString(), error)
        }
        compose.waitUntil(8_000) {
            compose
                .onAllNodes(
                    hit and SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription),
                )
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        assertTrue(fixture.earlierReference in fixture.thumbnails)
        compose.onNode(hit).assertIsDisplayed()
    }

    @Test
    fun repeatedBareAndAngleBracketImagesShareAReadAndDeniedReferencesStayStatic() {
        val fixture = InlineImageFixture(app.fixture)
        fixture.install(
            latest =
                "![${fixture.readyAlt}](/artifacts/${fixture.readyReference})\n\n" +
                    "![Duplicate](<https://app.okou.ai/artifacts/${fixture.readyReference}>)\n\n" +
                    "![${fixture.deniedAlt}](/artifacts/${fixture.deniedReference})",
            earlier = false,
        )
        openConversation()
        val unavailable =
            hasContentDescription(fixture.deniedAlt) and
                SemanticsMatcher.expectValue(
                    SemanticsProperties.StateDescription,
                    "Image unavailable",
                )
        compose.waitUntil(8_000) {
            compose.onAllNodes(unavailable).fetchSemanticsNodes().isNotEmpty()
        }
        val ready = hasContentDescription(fixture.readyAlt)
        compose.onNode(unavailable).assert(!hasClickAction())
        compose.onNode(ready).performScrollTo()
        compose.waitUntil(8_000) {
            compose
                .onAllNodes(
                    ready and SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription),
                )
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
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
        val fixture = InlineImageFixture(app.fixture)
        fixture.install()
        openConversation()
        val loaded =
            hasContentDescription(fixture.readyAlt) and
                hasClickAction() and
                SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription)
        compose.waitUntil(8_000) { compose.onAllNodes(loaded).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("Chat actions").performClick()
        compose.onNodeWithText("Find messages").performClick()
        val query = compose.onNodeWithTag("conversation_find_query")
        query.performTextReplacement(fixture.filename)
        compose.waitUntilExactlyOneExists(hasFindMatchCount(1), 10_000)

        (app.realtimeService as TestRealtimeService).invalidate(
            ChatChanges(artifactThreads = setOf(CHAT_PERSONAL)),
        )
        awaitText("No matching messages")
        query.performTextReplacement(fixture.readyAlt)
        compose.waitUntilExactlyOneExists(hasFindMatchCount(1), 10_000)
    }

    @Test
    @Config(qualifiers = "en-rUS-w360dp-h890dp")
    fun keepsLinkedImagesInsideTheirScrollableTableCell() {
        val fixture = InlineImageFixture(app.fixture)
        fixture.install(
            latest =
                "| Evidence | Note | Source | Owner |\n| --- | --- | --- | --- |\n" +
                    "| [![${fixture.readyAlt}](/artifacts/${fixture.readyReference})]" +
                    "(https://example.com/report) | Passed | Staging | Mei |",
            earlier = false,
        )
        openConversation()
        val loaded =
            hasContentDescription(fixture.readyAlt) and
                hasClickAction() and
                SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription)
        compose.waitUntil(8_000) { compose.onAllNodes(loaded).fetchSemanticsNodes().isNotEmpty() }
        val horizontal = SemanticsProperties.HorizontalScrollAxisRange
        val grid =
            compose.onNode(SemanticsMatcher.keyIsDefined(horizontal) and hasAnyDescendant(loaded))
        assertTrue(grid.fetchSemanticsNode().config[horizontal].maxValue() > 0f)
        val frame = compose.onNode(loaded).assertIsDisplayed().getUnclippedBoundsInRoot()
        assertEquals(144.dp, frame.width)
        assertEquals(130.dp, frame.height)
        assertEquals(listOf(fixture.readyReference), fixture.thumbnails.toList())
        assertTrue(fixture.originals.isEmpty())
    }

    @Test
    fun linkedInlineImageOpensTheTargetInTheImageViewerAndReturnsToTheLink() {
        val fixture = InlineImageFixture(app.fixture)
        fixture.install(
            latest =
                "[![Open comparison](/artifacts/${fixture.readyReference})]" +
                    "(/artifacts/${fixture.earlierReference})",
            earlier = false,
        )
        openConversation()
        val link = hasContentDescription("Open comparison") and hasClickAction()
        compose.waitUntilExactlyOneExists(link, 8_000)
        compose.onNode(link).performClick()
        compose.waitUntilExactlyOneExists(
            hasTestTag("artifact_image_transform") and
                hasContentDescription("staging-baseline.png"),
            8_000,
        )
        waitUntilMainIdle(8_000) { fixture.earlierReference in fixture.originals }
        assertEquals(listOf(fixture.earlierReference), fixture.originals.toList())
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitUntilExactlyOneExists(link and isFocused(), 8_000)
    }

    @Test
    @Config(qualifiers = "en-rUS-w1400dp-h1460dp")
    fun keepsAllVisibleTableImagesWhenTheResultCacheIsFull() {
        val fixture = InlineImageFixture(app.fixture)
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
        fixture.install(latest = table, earlier = false)
        openConversation()
        val loaded =
            hasContentDescription("Table cell ", substring = true) and
                hasClickAction() and
                SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription)
        compose.waitUntil(10_000) {
            compose.onAllNodes(loaded).fetchSemanticsNodes().size == names.size
        }
        assertEquals(names.sorted(), fixture.thumbnails.sorted())
    }

    private fun awaitOriginalRequest(fixture: InlineImageFixture) {
        compose.waitUntil("original image request", 8_000) {
            // The authorization response resumes on Android Main, outside the Compose clock.
            shadowOf(Looper.getMainLooper()).idle()
            fixture.originals.isNotEmpty()
        }
    }

    private fun openConversation() {
        app.responseGate.countDown()
        awaitText("Personal chat")
        compose.onNodeWithText("Personal chat").performClick()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w1180dp-h1000dp", application = ChatListApplication::class)
internal class ConversationInlineCoverRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    fun aTemporaryReplacementCoverTransferKeepsThePreviousThumbnail() {
        val fixture = InlineImageFixture(app.fixture)
        val source = "/artifacts/${fixture.earlierReference}"
        fixture.install(
            latest = "![Comparison]($source)",
            earlier = false,
            posterUrls =
                mapOf(
                    fixture.earlierReference to
                        app.fixture.server.url("/artifacts/${fixture.readyReference}").toString(),
                ),
        )
        val transferFailed = AtomicBoolean(false)
        val respond = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/inline-original/updated-cover.png") {
                transferFailed.set(true)
                jsonResponse("""{"error":{"code":"UNAVAILABLE","message":"Try again"}}""")
                    .setResponseCode(503)
            } else respond(request)
        }
        app.responseGate.countDown()
        awaitText("Personal chat")
        compose.onNodeWithText("Personal chat").performClick()
        val images = ready.chatArtifacts.inlineImages
        fun current() = compose.runOnIdle { images.thumbnail(CHAT_PERSONAL, source) }
        compose.waitUntil(8_000) { current() != null }
        val first = current()
        fixture.revisedImage = "updated-cover.png"
        resumeArtifactRoute()
        compose.waitUntil(8_000) {
            compose.runOnIdle {
                transferFailed.get() && images.thumbnail(CHAT_PERSONAL, source) === first
            }
        }
        compose
            .onNode(
                hasContentDescription("Comparison") and
                    hasClickAction() and
                    SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription),
            )
            .assertIsDisplayed()
    }

    @Test
    fun temporaryCoverFailureKeepsTheOriginalActionAndRetiresAReplacedImage() {
        val fixture = InlineImageFixture(app.fixture)
        val source = "/artifacts/${fixture.readyReference}"
        val coverPath = "/api/artifact-references/${fixture.earlierReference}"
        fixture.install(
            latest = "![Comparison]($source)",
            earlier = false,
            posterUrls =
                mapOf(
                    fixture.readyReference to
                        app.fixture.server.url("/artifacts/${fixture.earlierReference}").toString(),
                ),
        )
        val coverUnavailable = AtomicBoolean(true)
        val respond = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == coverPath && coverUnavailable.get()) {
                jsonResponse("""{"error":{"code":"UNAVAILABLE","message":"Cover unavailable"}}""")
                    .setResponseCode(503)
            } else respond(request)
        }
        app.responseGate.countDown()
        awaitText("Personal chat")
        compose.onNodeWithText("Personal chat").performClick()
        val original = hasContentDescription("Comparison") and hasClickAction()
        val missing =
            original and
                SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "No thumbnail")
        compose.waitUntilExactlyOneExists(missing, 8_000)
        assertTrue(fixture.originals.isEmpty())

        coverUnavailable.set(false)
        resumeArtifactRoute()
        val rendered =
            original and SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription)
        compose.waitUntilExactlyOneExists(rendered, 8_000)
        assertEquals(listOf(fixture.earlierReference), fixture.originals.toList())

        coverUnavailable.set(true)
        fixture.filename = "renamed-original.png"
        resumeArtifactRoute()
        val images = ready.chatArtifacts.inlineImages
        compose.waitUntil(8_000) {
            compose.runOnIdle { images.authorizedNames(CHAT_PERSONAL)[source] == fixture.filename }
        }
        compose.onNode(rendered).assertIsDisplayed()

        fixture.revisedImage = "edited-original.png"
        resumeArtifactRoute()
        compose.waitUntilExactlyOneExists(missing, 8_000)
        assertNull(compose.runOnIdle { images.thumbnail(CHAT_PERSONAL, source) })
        compose.onNode(missing).performClick()
        compose.waitUntilExactlyOneExists(
            hasTestTag("artifact_image_transform") and hasContentDescription("Comparison"),
            8_000,
        )
        assertEquals(
            listOf(fixture.earlierReference, "edited-original.png"),
            fixture.originals.toList(),
        )
    }

    @Test
    fun rechecksASeparateCoverAndKeepsTheOriginalActionAfterTheCoverIsRevoked() {
        val fixture = InlineImageFixture(app.fixture)
        val source = "/artifacts/${fixture.earlierReference}"
        val poster = app.fixture.server.url("/artifacts/${fixture.readyReference}")
        fixture.install(
            latest = "![Comparison]($source)",
            earlier = false,
            posterUrls = mapOf(fixture.earlierReference to poster.toString()),
        )
        app.responseGate.countDown()
        awaitText("Personal chat")
        compose.onNodeWithText("Personal chat").performClick()
        val images = ready.chatArtifacts.inlineImages
        fun current() = compose.runOnIdle { images.thumbnail(CHAT_PERSONAL, source) }
        compose.waitUntil(8_000) { current() != null }
        val first = current()
        assertEquals(listOf(fixture.readyReference), fixture.originals.toList())

        fixture.revisedImage = "updated-cover.png"
        resumeArtifactRoute()
        compose.waitUntil(8_000) { current()?.let { it !== first } == true }
        assertEquals(
            listOf(fixture.readyReference, "updated-cover.png"),
            fixture.originals.toList(),
        )

        fixture.readyReferenceDenied = true
        resumeArtifactRoute()
        val unavailableCover =
            hasContentDescription("Comparison") and
                hasClickAction() and
                SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "No thumbnail")
        compose.waitUntilExactlyOneExists(unavailableCover, 8_000)
        assertNull(current())
        compose.onNode(unavailableCover).performClick()
        compose.waitUntilExactlyOneExists(
            hasTestTag("artifact_image_transform") and hasContentDescription("Comparison"),
            8_000,
        )
        assertTrue(fixture.earlierReference in fixture.originals)
    }

    @Test
    fun deniedCoverTransferLeavesTheSeparatelyAuthorizedOriginalAvailable() {
        val fixture = InlineImageFixture(app.fixture)
        val source = "/artifacts/${fixture.earlierReference}"
        val cover = "unavailable-cover.png"
        fixture.deniedExternalFilename = cover
        fixture.install(
            latest = "![Comparison]($source)",
            earlier = false,
            posterUrls =
                mapOf(
                    fixture.earlierReference to
                        app.fixture.server.url("/inline-thumbnail/$cover").toString(),
                ),
        )
        app.responseGate.countDown()
        awaitText("Personal chat")
        compose.onNodeWithText("Personal chat").performClick()
        val fallback =
            hasContentDescription("Comparison") and
                hasClickAction() and
                SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "No thumbnail")
        compose.waitUntilExactlyOneExists(fallback, 8_000)
        assertEquals(listOf(cover), fixture.thumbnails.toList())
        assertTrue(fixture.originals.isEmpty())
        compose.onNode(fallback).performClick()
        compose.waitUntilExactlyOneExists(
            hasTestTag("artifact_image_transform") and hasContentDescription("Comparison"),
            8_000,
        )
        assertTrue(fixture.earlierReference in fixture.originals)
    }
}
