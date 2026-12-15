package ai.okou.android

import ai.okou.android.artifacts.ArtifactCatalogRead
import ai.okou.android.artifacts.ArtifactContent
import ai.okou.android.artifacts.previewBitmap
import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.ChatListReadFailure
import ai.okou.android.chat.ChatReadPhase
import android.os.Looper
import android.os.SystemClock
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.unit.height
import androidx.lifecycle.ViewModelProvider
import coil3.EventListener
import coil3.SingletonImageLoader
import coil3.annotation.DelicateCoilApi
import coil3.decode.Decoder
import coil3.request.ImageRequest
import coil3.request.Options
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h850dp", application = ChatListApplication::class)
internal class ArtifactImageGalleryRootTest : ArtifactCatalogRootTestFixture() {
    @OptIn(DelicateCoilApi::class)
    @Test
    fun listSwipeReturnAndForegroundShareTheOriginalAndFittedDecode() {
        val fittedDecodes = CopyOnWriteArrayList<String>()
        val loader = SingletonImageLoader.get(app)
        SingletonImageLoader.setUnsafe(
            loader
                .newBuilder()
                .eventListener(
                    object : EventListener() {
                        override fun decodeStart(
                            request: ImageRequest,
                            decoder: Decoder,
                            options: Options,
                        ) {
                            if (request.data is File && "viewport" in request.memoryCacheKeyExtras)
                                request.memoryCacheKey?.let(fittedDecodes::add)
                        }
                    },
                )
                .build(),
        )
        try {
            val fixture =
                ArtifactApiFixture(
                    app.fixture,
                    imageDownloadAllowed = true,
                    includeGalleryImages = true,
                    extraGalleryImages = 2,
                )
            fixture.imageThumbnailUrl = null
            val grants = AtomicInteger()
            val transfers = AtomicInteger()
            fixture.imageGrantUrl = { "$it?X-Amz-Signature=${grants.incrementAndGet()}" }
            val response = fixture.imageResponse
            fixture.imageResponse = {
                transfers.incrementAndGet()
                response()
            }
            fixture.install()
            awaitGallerySource(fixture)
            openArtifactsHub()
            compose.waitUntil(8_000) {
                compose.runOnIdle { artifactModel.state.value.page != null }
            }
            fixture.imageThumbnailUrl =
                app.fixture.server.url("/artifacts/thumbnail1.png").toString()
            fixture.imageGrantThumbnailUrl = fixture.imageThumbnailUrl
            selectArtifactFilter("Images")
            awaitText(fixture.image.title)
            compose.waitUntil(8_000) {
                compose.runOnIdle {
                    val item =
                        artifactModel.state.value.page?.items?.find { it.id == fixture.image.id }
                    item?.thumbnail?.let { artifactModel.cachedThumbnail(it, item) } != null
                }
            }
            assertEquals(1, transfers.get())
            compose.onNodeWithText(fixture.image.title).performClick()
            fun settled(item: ArtifactApiFixture.Item): String {
                awaitImage(item.title)
                compose.waitUntil(8_000) {
                    compose.runOnIdle {
                        val preview = artifactModel.state.value.preview
                        preview?.id == item.id &&
                            (preview.content as? ArtifactContent.OriginalImage)?.fallback != null
                    }
                }
                return (artifactModel.state.value.preview!!.content
                        as ArtifactContent.OriginalImage)
                    .source
                    .cacheKey
            }
            val original = settled(fixture.image)
            val pager = compose.onNodeWithTag("image_viewer_pager")
            val route = listOf(fixture.image) + fixture.galleryImages.drop(1)
            for (item in route.drop(1)) {
                pager.performTouchInput { swipeLeft() }
                settled(item)
            }
            for (item in route.dropLast(1).asReversed()) {
                pager.performTouchInput { swipeRight() }
                settled(item)
            }
            val previousGrant = grants.get()
            resumeArtifactRoute()
            compose.waitUntil(8_000) {
                compose.runOnIdle {
                    (artifactModel.state.value.preview
                        ?.access
                        ?.url
                        ?.queryParameter("X-Amz-Signature")
                        ?.toInt() ?: 0) > previousGrant
                }
            }
            assertEquals(original, settled(fixture.image))
            assertEquals(1, transfers.get())
            assertEquals(1, fittedDecodes.count { it == original })
        } finally {
            SingletonImageLoader.setUnsafe(loader)
        }
    }

    @Test
    fun catalogPrefersTheAuthorizedCoverAndPreservesTheOriginalWhenTheCoverChanges() {
        val poster = InlineImageFixture(app.fixture)
        poster.install(earlier = false)
        val fixture = ArtifactApiFixture(app.fixture, imageDownloadAllowed = true)
        fixture.imageThumbnailUrl = "/artifacts/thumbnail1.png"
        val separateCover = app.fixture.server.url("/artifacts/${poster.readyReference}").toString()
        fixture.imageGrantThumbnailUrl = separateCover
        val originalReads = AtomicInteger()
        val imageResponse = fixture.imageResponse
        fixture.imageResponse = {
            originalReads.incrementAndGet()
            imageResponse()
        }
        fixture.install()
        awaitGallerySource(fixture)
        openArtifactsHub()
        awaitText(fixture.image.title)
        fun thumbnail() = compose.runOnIdle {
            val item = artifactModel.state.value.page?.items?.find { it.id == fixture.image.id }
            item?.thumbnail?.let { artifactModel.cachedThumbnail(it, item) }
        }
        compose.waitUntil(8_000) { thumbnail() != null }
        val firstCover = thumbnail()
        assertEquals(listOf(poster.readyReference), poster.references.toList())
        assertEquals(listOf(poster.readyReference), poster.originals.toList())
        assertEquals(0, originalReads.get())

        fixture.imageGrantThumbnailUrl = fixture.imageThumbnailUrl
        resumeArtifactRoute()
        compose.waitUntil(8_000) { thumbnail()?.let { it !== firstCover } == true }
        val original = thumbnail()
        assertEquals(1, originalReads.get())

        fixture.imageGrantThumbnailUrl = separateCover
        resumeArtifactRoute()
        compose.waitUntil(8_000) { thumbnail()?.let { it !== original } == true }
        fixture.imageGrantThumbnailUrl = fixture.imageThumbnailUrl
        resumeArtifactRoute()
        compose.waitUntil(8_000) { thumbnail() === original }
        assertEquals(1, originalReads.get())

        fixture.imageGrantThumbnailUrl =
            app.fixture.server.url("/artifacts/${poster.deniedReference}").toString()
        resumeArtifactRoute()
        compose.waitUntil(8_000) {
            poster.deniedReference in poster.references && thumbnail() == null
        }
        compose.onNodeWithText(fixture.image.title).performClick()
        awaitImage(fixture.image.title)
        compose.waitUntil(8_000) {
            compose.runOnIdle {
                (artifactModel.state.value.preview?.content as? ArtifactContent.OriginalImage)
                    ?.fallback != null
            }
        }
        assertEquals(1, originalReads.get())
    }

    @Test
    fun catalogWithdrawsTheOldImageWhenTheNewVersionHasAnUnavailableCover() {
        val fixture = ArtifactApiFixture(app.fixture, imageDownloadAllowed = true)
        fixture.imageThumbnailUrl = "/artifacts/thumbnail1.png"
        fixture.install()
        val cover = "/artifacts/newcover01.png"
        val coverRequests = AtomicInteger()
        val editedReads = AtomicInteger()
        val respond = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            when (request.requestUrl?.encodedPath) {
                "/api/artifact-references/newcover01.png" -> {
                    coverRequests.incrementAndGet()
                    jsonResponse(
                            """{"error":{"code":"UNAVAILABLE","message":"Cover unavailable"}}""",
                        )
                        .setResponseCode(503)
                        .setHeader("Retry-After", "0")
                }
                "/artifact-bytes/image-preview-edited" -> {
                    editedReads.incrementAndGet()
                    fixture.imageResponse()
                }
                else -> respond(request)
            }
        }
        awaitGallerySource(fixture)
        openArtifactsHub()
        awaitText(fixture.image.title)
        fun thumbnail() = compose.runOnIdle {
            val item = artifactModel.state.value.page?.items?.find { it.id == fixture.image.id }
            item?.thumbnail?.let { artifactModel.cachedThumbnail(it, item) }
        }
        compose.waitUntil(8_000) { thumbnail() != null }

        fixture.imageGrantUrl = { "$it-edited" }
        fixture.imageGrantThumbnailUrl = app.fixture.server.url(cover).toString()
        resumeArtifactRoute()
        compose.waitUntil(8_000) { coverRequests.get() > 0 && thumbnail() == null }
        assertEquals(0, editedReads.get())
        compose.onNodeWithText(fixture.image.title).performClick()
        awaitImage(fixture.image.title)
        assertEquals(1, editedReads.get())
    }

    @Test
    fun returningBeyondTheAdjacentRangeReusesTheDecodedImageAndOriginal() =
        verifyReturningToImage(replaced = false)

    @Test
    fun returningToAReplacedFileDropsItsCachedImage() = verifyReturningToImage(replaced = true)

    private fun verifyReturningToImage(replaced: Boolean) {
        val fixture =
            ArtifactApiFixture(
                    app.fixture,
                    imageDownloadAllowed = true,
                    includeGalleryImages = true,
                    extraGalleryImages = 1,
                )
                .apply { imageThumbnailUrl = null }
        fixture.install()
        val originalReads = AtomicInteger()
        val referenceReads = AtomicInteger()
        val edited = AtomicBoolean()
        fixture.imageGrantUrl = { url ->
            val delivery = if (edited.get()) "$url-edited" else url
            "$delivery?X-Amz-Signature=${referenceReads.incrementAndGet()}"
        }
        val response = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            when (request.requestUrl?.encodedPath) {
                "/artifact-bytes/image-preview" -> {
                    originalReads.incrementAndGet()
                    response(request)
                }
                "/artifact-bytes/image-preview-edited" -> {
                    originalReads.incrementAndGet()
                    MockResponse().setBody(Buffer().write(fixture.sampleImage()))
                }
                else -> response(request)
            }
        }
        awaitGallerySource(fixture)
        openArtifactsHub()
        selectArtifactFilter("Images")
        val opening = fixture.image
        val neighbor = fixture.galleryImages[1]
        val distant = fixture.galleryImages[2]
        awaitText(opening.title)
        compose.onNodeWithText(opening.title).performClick()
        awaitImage(opening.title)
        val model = artifactModel
        val original = compose.runOnIdle {
            (model.state.value.preview?.content as ArtifactContent.OriginalImage).source.cacheKey
        }

        pageRight()
        awaitImage(neighbor.title)
        pageRight()
        awaitImage(distant.title)
        compose.waitUntil(8_000) {
            compose.runOnIdle { model.state.value.preview(opening.id) == null }
        }
        val lastGrant = referenceReads.get()
        edited.set(replaced)
        val pager = compose.onNodeWithTag("image_viewer_pager")
        pager.performKeyInput { pressKey(Key.DirectionLeft) }
        awaitImage(neighbor.title)
        try {
            compose.waitUntil(8_000) {
                compose.runOnIdle {
                    val prepared = model.state.value.preview(opening.id)
                    val grant = prepared?.access?.url?.queryParameter("X-Amz-Signature")?.toInt()
                    grant != null &&
                        grant > lastGrant &&
                        (prepared.content is ArtifactContent.PreparedImage ||
                            prepared.content is ArtifactContent.OriginalImage)
                }
            }
        } catch (error: ComposeTimeoutException) {
            val state = model.state.value
            val prepared = state.preview(opening.id)
            throw AssertionError(
                "Expected updated neighbor grant after $lastGrant. " +
                    "Reference requests: ${referenceReads.get()}. " +
                    "Current: ${state.preview?.item?.title}, " +
                    "neighbor grant: ${prepared?.access?.url?.queryParameter("X-Amz-Signature")}, " +
                    "content: ${prepared?.content?.javaClass?.simpleName}, " +
                    "problem: ${prepared?.problem}",
                error,
            )
        }
        val adjacent = model.state.value.preview(opening.id)?.content
        if (replaced) assertNull(adjacent?.previewBitmap)
        else assertNotNull(adjacent?.previewBitmap)
        assertEquals(1, originalReads.get())
        pager.performKeyInput { pressKey(Key.DirectionLeft) }
        awaitImage(opening.title)
        val returned = model.state.value.preview?.content as ArtifactContent.OriginalImage
        if (replaced) {
            assertTrue(original != returned.source.cacheKey)
            assertEquals(2, originalReads.get())
        } else {
            assertEquals(original, returned.source.cacheKey)
            assertEquals(1, originalReads.get())
        }
    }

    @Test
    fun catalogStartsAtTheTappedImageAndReturnsThereAfterPaging() {
        val fixture = installGallery()
        openArtifactsHub()
        selectArtifactFilter("Images")
        awaitText(fixture.image.title)
        compose.onNodeWithText(fixture.galleryImages.first().title).assertDoesNotExist()
        compose.onNodeWithText(fixture.image.title).performClick()
        val heading = compose.onNodeWithTag("artifact_preview_scope_title")
        awaitImage(fixture.image.title)
        heading.assertTextEquals("Images")
        pageRight()
        awaitImage(fixture.galleryImages.last().title)
        heading.assertTextEquals("Images")
        compose.onNodeWithContentDescription("Image actions").performClick()
        awaitText("View source conversation")
        compose.onNodeWithText("View source conversation").performClick()
        compose.onNodeWithContentDescription("Back to artifact preview").performClick()
        awaitImage(fixture.galleryImages.last().title)
        heading.assertTextEquals("Images")
        compose.onNodeWithContentDescription("Image actions").assertIsFocused()
        compose.onNodeWithContentDescription("Back to artifacts").performClick()
        compose.onNodeWithText(fixture.image.title).assertIsDisplayed()
    }

    @Test
    fun imageDeniedOnSourceReturnKeepsKeyboardPagingAvailable() {
        val fixture = installGallery()
        val denied = fixture.galleryImages.last()
        openArtifactsHub()
        selectArtifactFilter("Images")
        awaitText(fixture.image.title)
        compose.onNodeWithText(fixture.image.title).performClick()
        awaitImage(fixture.image.title)
        pageRight()
        awaitImage(denied.title)

        compose.onNodeWithContentDescription("Image actions").performClick()
        awaitText("View source conversation")
        compose.onNodeWithText("View source conversation").performClick()
        val back = compose.onNodeWithContentDescription("Back to artifact preview")
        back.assertIsDisplayed()
        val respond = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/api/artifacts/catalog/${denied.id}")
                MockResponse().setResponseCode(403)
            else respond(request)
        }
        back.performClick()

        val unavailable = hasContentDescription("Image unavailable")
        compose.waitUntilExactlyOneExists(unavailable, 8_000)
        compose.onNode(unavailable).assertIsFocused()
        compose.onNodeWithContentDescription("Image actions").assertDoesNotExist()
        compose.onNodeWithTag("image_viewer_pager").performKeyInput { pressKey(Key.DirectionLeft) }
        awaitImage(fixture.image.title)
    }

    @Test
    fun authorizedImageKeepsPagingWhenItsSourceWasTheOnlyAction() {
        val fixture = installGallery()
        val remote = app.fixture.rowEventTail()
        val opened = fixture.galleryImages.last()
        openArtifactsHub()
        selectArtifactFilter("Images")
        awaitText(opened.title)
        compose.onNodeWithText(opened.title).performClick()
        awaitImage(opened.title)

        val actions = hasContentDescription("Image actions")
        compose.onNode(actions).performClick()
        awaitText("View source conversation")
        compose.onNodeWithText("View source conversation").performClick()
        compose.onNodeWithContentDescription("Back to artifact preview").assertIsDisplayed()

        fun setSourceHidden(sequence: Long, hidden: Boolean) {
            remote.add(
                sequence to
                    chatEventWire(
                        UUID.randomUUID().toString(),
                        sequence,
                        kind = "sort_touched",
                        extra = ",\"hidden\":$hidden",
                    ),
            )
            compose.runOnIdle { ready.chats.refresh() }
        }
        setSourceHidden(24, true)

        val image = hasTestTag("artifact_image_transform") and hasContentDescription(opened.title)
        compose.waitUntilExactlyOneExists(image, 8_000)
        compose.onNode(actions).assertDoesNotExist()
        compose.onNode(image).assertIsFocused()

        setSourceHidden(25, false)
        compose.waitUntilExactlyOneExists(actions, 8_000)
        compose.onNode(image).assertIsFocused()

        compose.onNodeWithTag("image_viewer_pager").performKeyInput { pressKey(Key.DirectionLeft) }
        awaitImage(fixture.image.title)
    }

    @Test
    fun filesFilterOpensFileBackedPhotosInTheImageViewer() {
        val fixture = installGallery()
        val fileBackedImage = fixture.galleryImages.first()
        openArtifactsHub()
        selectArtifactFilter("Files")
        val result = compose.onNodeWithText(fileBackedImage.title)
        awaitText(fileBackedImage.title)
        result.performClick()
        awaitImage(fileBackedImage.title)
        compose.onNodeWithTag("artifact_preview_scope_title").assertTextEquals("Files")
        compose.onNodeWithContentDescription("Back to artifacts").performClick()
        assertArtifactFilterSelected("Files")
        result.assertIsDisplayed()
    }

    @Test
    fun chatResourcesUsesOnlyItsLoadedResults() {
        val fixture = installGallery()
        openChatResources(fixture)
        val (first, last) = fixture.galleryImages
        awaitText(first.title)
        compose.onNodeWithText(first.title).performClick()
        awaitImage(first.title)
        val heading = compose.onNodeWithTag("artifact_preview_scope_title")
        heading.assertTextEquals("Chat resources")
        pageRight()
        compose.waitUntilExactlyOneExists(hasContentDescription(fixture.slides.title), 8_000)
        pageRight()
        awaitImage(last.title)
        heading.assertTextEquals("Chat resources")
        compose.onNodeWithContentDescription("Back to chat resources").performClick()
        compose.onNodeWithText(first.title).assertIsDisplayed().assertIsFocused()
    }

    @Test
    fun chatResourcesRestoresTheOpeningRowOffsetAfterRefreshMovesItOffscreen() =
        verifyChatResourcesOffsetAfterRefresh(closeDuringRefresh = false)

    @Test
    fun chatResourcesKeepsTheOpeningRowVisibleWhenItMovesAfterReturning() =
        verifyChatResourcesOffsetAfterRefresh(closeDuringRefresh = true)

    private fun verifyChatResourcesOffsetAfterRefresh(closeDuringRefresh: Boolean) {
        val releaseRefresh = CountDownLatch(1)
        try {
            val fixture = installGallery(extraFiles = 24)
            val opening = fixture.allItems.single { it.title == "Launch reference 16" }
            fixture.removedCatalogIds =
                fixture.allItems.drop(1).takeWhile { it != opening }.map { it.id }.toSet()
            openChatResources(fixture)
            awaitText(opening.title)
            val model = ready.chatArtifacts
            val list = compose.onNodeWithTag("chat_resources_list")
            val opened = compose.onNodeWithText(opening.title)
            val openingOffset =
                opened.getUnclippedBoundsInRoot().top - list.getUnclippedBoundsInRoot().top
            opened.performClick()
            compose.waitUntilExactlyOneExists(
                hasTestTag("artifact_preview_title") and hasText(opening.title),
                8_000,
            )

            val refreshStarted = CountDownLatch(1)
            fixture.removedCatalogIds = emptySet()
            fixture.beforeCatalog = { request ->
                if (request.requestUrl?.queryParameter("chatThreadId") == CHAT_PERSONAL) {
                    refreshStarted.countDown()
                    check(releaseRefresh.await(10, TimeUnit.SECONDS))
                }
            }
            resumeArtifactRoute()
            compose.waitUntil("resource catalog refresh started", 8_000) {
                refreshStarted.count == 0L
            }
            val back = compose.onNodeWithContentDescription("Back to chat resources")
            if (closeDuringRefresh) {
                back.performClick()
                opened.assertIsDisplayed().assertIsFocused()
            }
            releaseRefresh.countDown()
            compose.waitUntil("resource catalog refresh finished", 8_000) {
                compose.runOnIdle { model.state.value.reading == null }
            }
            val refreshed = model.state.value
            val refreshedRows = refreshed.page?.items.orEmpty()
            assertTrue(
                "Expected the opening row below the old viewport after refresh. " +
                    "Read failure: ${refreshed.failedRead}. Rows: ${refreshedRows.map { it.title }}",
                refreshedRows.indexOfFirst { it.id == opening.id } >= 16,
            )
            if (!closeDuringRefresh) back.performClick()

            opened.assertIsDisplayed().assertIsFocused()
            assertEquals(
                openingOffset,
                opened.getUnclippedBoundsInRoot().top - list.getUnclippedBoundsInRoot().top,
            )
        } finally {
            releaseRefresh.countDown()
        }
    }

    @Test
    fun chatResourcesRevealsTheOpeningRowWhenTheWindowBecomesShorter() {
        val originalQualifiers = RuntimeEnvironment.getQualifiers()
        try {
            val fixture = installGallery()
            openChatResources(fixture)
            val opening = fixture.galleryImages.last()
            awaitText(opening.title)
            val list = compose.onNodeWithTag("chat_resources_list")
            val opened = compose.onNodeWithText(opening.title)
            val openingOffset =
                opened.getUnclippedBoundsInRoot().top - list.getUnclippedBoundsInRoot().top
            opened.performClick()
            awaitImage(opening.title)

            RuntimeEnvironment.setQualifiers("en-rUS-w400dp-h280dp")
            compose.activityRule.scenario.recreate()
            compose.waitUntilExactlyOneExists(
                hasContentDescription("Back to chat resources"),
                8_000,
            )
            compose.onNodeWithContentDescription("Back to chat resources").performClick()

            opened.assertIsDisplayed().assertIsFocused()
            assertTrue(openingOffset > list.getUnclippedBoundsInRoot().height)
        } finally {
            RuntimeEnvironment.setQualifiers(originalQualifiers)
        }
    }

    @Test
    fun chatResourcesRestoresFocusToTheNextArtifactWhenTheOpeningRowWasRemoved() {
        val fixture = installGallery()
        openChatResources(fixture)
        val opened = fixture.galleryImages.first()
        awaitText(opened.title)
        compose.onNodeWithText(opened.title).performClick()
        awaitImage(opened.title)

        fixture.removedCatalogIds = setOf(opened.id)
        resumeArtifactRoute()
        val model = ready.chatArtifacts
        compose.waitUntil(8_000) {
            compose.runOnIdle { model.state.value.page?.items?.none { it.id == opened.id } == true }
        }
        compose.onNodeWithContentDescription("Back to chat resources").performClick()

        compose.onNodeWithText(opened.title).assertDoesNotExist()
        compose.onNodeWithText(fixture.slides.title).assertIsDisplayed().assertIsFocused()
    }

    @Test
    fun chatResourcesHandsOffFocusWhenAnInFlightRefreshRemovesTheOpeningRow() =
        verifyChatResourcesFocusAfterRefresh(moveFocus = false)

    @Test
    fun chatResourcesKeepsManualFocusWhenAnInFlightRefreshRemovesTheOpeningRow() =
        verifyChatResourcesFocusAfterRefresh(moveFocus = true)

    private fun verifyChatResourcesFocusAfterRefresh(moveFocus: Boolean) {
        val releaseRefresh = CountDownLatch(1)
        try {
            val fixture = installGallery()
            openChatResources(fixture)
            val opening = fixture.galleryImages.first()
            val opened = compose.onNodeWithText(opening.title)
            awaitText(opening.title)
            opened.performClick()
            awaitImage(opening.title)
            fixture.removedCatalogIds = setOf(opening.id)
            fixture.beforeCatalog = { request ->
                if (request.requestUrl?.queryParameter("chatThreadId") == CHAT_PERSONAL) {
                    check(releaseRefresh.await(10, TimeUnit.SECONDS))
                }
            }
            resumeArtifactRoute()
            val model = ready.chatArtifacts
            compose.waitUntil(8_000) {
                model.state.value.reading == ArtifactCatalogRead.Refreshing
            }
            compose.onNodeWithContentDescription("Back to chat resources").performClick()
            opened.assertIsFocused()
            val expected =
                compose.onNodeWithText(
                    if (moveFocus) fixture.checklist.title else fixture.slides.title,
                )
            if (moveFocus) {
                expected.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
                expected.assertIsFocused()
            }

            releaseRefresh.countDown()
            compose.waitUntilDoesNotExist(hasText(opening.title), 8_000)
            expected.assertIsFocused()
        } finally {
            releaseRefresh.countDown()
        }
    }

    @Test
    fun searchKeepsTheQueryAndResultScopeAfterPaging() {
        val fixture = installGallery()
        compose.onNodeWithContentDescription("Search workspace").performClick()
        val scope = compose.onNodeWithTag("search_type_Artifacts")
        val query = compose.onNodeWithTag("chat_search_query")
        scope.performClick()
        query.performTextReplacement("Launch")
        val first = fixture.galleryImages.first()
        awaitText(first.title)
        compose.onNodeWithText(first.title).performClick()
        awaitImage(first.title)
        val heading = compose.onNodeWithTag("artifact_preview_scope_title")
        heading.assertTextEquals("Artifacts")
        pageRight()
        compose.waitUntilExactlyOneExists(hasContentDescription(fixture.slides.title), 8_000)
        pageRight()
        awaitImage(fixture.image.title)
        heading.assertTextEquals("Artifacts")
        compose.onNodeWithContentDescription("Back to artifacts").performClick()
        query.assertTextContains("Launch")
        scope.assertIsSelected()
        compose.onNodeWithText(first.title).assertIsDisplayed()
    }

    @Test
    fun draggingKeepsTheCurrentPageAndPromotesThePreparedNeighborWithoutReadingItAgain() {
        val fixture = installGallery()
        val requests = CopyOnWriteArrayList<String>()
        val releaseSummary = CountDownLatch(1)
        val respond = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            val path = request.requestUrl?.encodedPath
            if (path == "/artifact-bytes/checklist" || path == "/artifact-bytes/summary") {
                requests.add(path)
                if (path.endsWith("/summary")) check(releaseSummary.await(10, TimeUnit.SECONDS))
            }
            val response = respond(request)
            if (path == "/artifact-bytes/summary")
                response?.setBody("~~~kotlin\nval next = true\n~~~")
            else response
        }
        try {
            openArtifactsHub()
            awaitText(fixture.checklist.title)
            compose.onNodeWithText(fixture.checklist.title).performClick()
            val current = hasContentDescription(fixture.checklist.title)
            compose.waitUntilExactlyOneExists(current, 8_000)
            awaitText("Check the release notes", partial = true)
            val heading = compose.onNodeWithTag("artifact_preview_scope_title")
            heading.assertTextEquals("Artifacts")
            compose.waitUntil(8_000) { compose.runOnIdle { requests.size >= 2 } }
            assertEquals(
                setOf("/artifact-bytes/checklist", "/artifact-bytes/summary"),
                requests.toSet(),
            )
            val model = artifactModel
            val pager = compose.onNodeWithTag("image_viewer_pager")
            pager.performTouchInput {
                down(center)
                moveBy(Offset(-width * 0.35f, 0f))
            }
            compose.onNode(current).assertIsDisplayed()
            heading.assertTextEquals("Artifacts")
            releaseSummary.countDown()
            compose.waitUntil(8_000) {
                compose.runOnIdle {
                    model.state.value.preview(fixture.summary.id)?.content is ArtifactContent.Text
                }
            }
            val prepared = model.state.value.preview(fixture.summary.id)?.content
            compose.onNode(current).assertIsDisplayed()
            // The moving neighbor is visible, but its actions belong to the settled page.
            compose.onNodeWithText("val next = true", useUnmergedTree = true).assertIsDisplayed()
            compose
                .onNodeWithContentDescription("Copy code", useUnmergedTree = true)
                .assertDoesNotExist()
            pager.performTouchInput {
                moveBy(Offset(-width * 0.40f, 0f))
                up()
            }
            compose.waitUntilExactlyOneExists(hasContentDescription(fixture.summary.title), 8_000)
            compose.waitUntil(8_000) {
                compose.runOnIdle { model.state.value.preview?.id == fixture.summary.id }
            }
            assertSame(prepared, model.state.value.preview?.content)
            compose.onNodeWithContentDescription("Copy code").assertIsDisplayed()
            assertEquals(1, requests.count { it == "/artifact-bytes/summary" })
        } finally {
            releaseSummary.countDown()
        }
    }

    @Test
    fun returningToAnAuthorizedPreviewResumesPreparingItsNeighbor() {
        val fixture = installGallery()
        val releaseChecklist = CountDownLatch(1)
        val releaseFirstSummary = CountDownLatch(1)
        val checklistReads = AtomicInteger()
        val summaryReads = AtomicInteger()
        val respond = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            when (request.requestUrl?.encodedPath) {
                "/artifact-bytes/checklist" -> {
                    checklistReads.incrementAndGet()
                    check(releaseChecklist.await(10, TimeUnit.SECONDS))
                }
                "/artifact-bytes/summary" ->
                    if (summaryReads.incrementAndGet() == 1) {
                        check(releaseFirstSummary.await(10, TimeUnit.SECONDS))
                    }
            }
            respond(request)
        }
        try {
            openArtifactsHub()
            awaitText(fixture.checklist.title)
            compose.onNodeWithText(fixture.checklist.title).performClick()
            compose.waitUntil(8_000) {
                compose.runOnIdle { checklistReads.get() >= 1 && summaryReads.get() >= 1 }
            }

            resumeArtifactRoute()
            compose.waitUntil(8_000) { compose.runOnIdle { checklistReads.get() >= 2 } }
            val model = artifactModel
            compose.waitUntil(4_000) {
                compose.runOnIdle {
                    model.state.value.preview(fixture.summary.id)?.content is ArtifactContent.Text
                }
            }
            pageRight()
            awaitText("help teams move ongoing work forward", partial = true)
            assertEquals(2, summaryReads.get())
        } finally {
            releaseChecklist.countDown()
            releaseFirstSummary.countDown()
        }
    }

    @Test
    fun catalogAccessLossClosesTheOpenPreviewSequence() {
        val fixture = installGallery()
        openArtifactsHub()
        awaitText(fixture.checklist.title)
        compose.onNodeWithText(fixture.checklist.title).performClick()
        awaitText("Check the release notes", partial = true)

        val respond = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/api/artifacts/catalog")
                MockResponse().setResponseCode(403)
            else respond(request)
        }
        resumeArtifactRoute()

        compose.waitUntilExactlyOneExists(hasTestTag("artifact_catalog"), 8_000)
        compose.onNodeWithTag("image_viewer_pager").assertDoesNotExist()
    }

    private fun installGallery(extraFiles: Int = 0): ArtifactApiFixture {
        val fixture =
            ArtifactApiFixture(app.fixture, includeGalleryImages = true, extraFiles = extraFiles)
        fixture.install()
        awaitGallerySource(fixture)
        return fixture
    }

    private fun awaitGallerySource(fixture: ArtifactApiFixture) {
        val session = compose.runOnUiThread {
            ViewModelProvider(compose.activity)[SessionModel::class.java].uiState
        }
        val api = app.fixture
        val events = api.events
        val servedSource = AtomicBoolean()
        val probe = System.getenv("GALLERY_STARTUP_PROBE")
        val failures = if (probe == null || probe == "normal") 0 else 4
        val requests = AtomicInteger()
        api.events = { request ->
            if (requests.incrementAndGet() <= failures) {
                MockResponse().setResponseCode(503)
            } else {
                events(request).also {
                    if (request.requestUrl?.queryParameter("sinceSeqId") == null)
                        servedSource.set(true)
                }
            }
        }
        fun status(): String {
            val state = session.value
            val list = state.ready?.chats?.uiState?.value
            val published = list?.threads?.any { it.title == fixture.sourceTitle }
            return "workspace=${state.stage}, initialEventsServed=${servedSource.get()}, " +
                "list=${list?.listPhase}, failure=${list?.listReadFailure}, sourcePublished=$published"
        }
        app.responseGate.countDown()
        val start = SystemClock.uptimeMillis()
        if (probe == "control") {
            try {
                awaitText(fixture.sourceTitle)
                println(
                    "gallery-probe control rendered after ${SystemClock.uptimeMillis() - start} virtual ms, reads=${requests.get()}, ${status()}",
                )
            } catch (error: ComposeTimeoutException) {
                println(
                    "gallery-probe control $error after ${SystemClock.uptimeMillis() - start} virtual ms, reads=${requests.get()}, ${status()}",
                )
            }
        }
        try {
            compose.waitUntil(10_000) {
                // Drive backoff only while a retry is pending, independently of Compose frames.
                val list = session.value.ready?.chats?.uiState?.value
                if (
                    list?.listPhase == ChatReadPhase.Failed &&
                        list.listReadFailure == ChatListReadFailure.Retrying
                ) {
                    shadowOf(Looper.getMainLooper()).idleFor(250, TimeUnit.MILLISECONDS)
                }
                compose.onAllNodesWithText(fixture.sourceTitle).fetchSemanticsNodes().isNotEmpty()
            }
            if (probe != null) {
                println(
                    "gallery-probe $probe recovered after ${SystemClock.uptimeMillis() - start} virtual ms, reads=${requests.get()}, ${status()}",
                )
                assertTrue(requests.get() > failures)
            }
        } catch (error: ComposeTimeoutException) {
            throw AssertionError("Gallery source title did not appear. ${status()}", error)
        } finally {
            api.events = events
        }
    }

    private fun openChatResources(fixture: ArtifactApiFixture) {
        compose.onNodeWithText(fixture.sourceTitle).performClick()
        compose.onNodeWithContentDescription("Chat actions").performClick()
        awaitText("Chat resources")
        compose.onNodeWithText("Chat resources").performClick()
    }

    private fun awaitImage(title: String) {
        compose.waitUntilExactlyOneExists(
            hasTestTag("artifact_image_transform") and hasContentDescription(title),
            8_000,
        )
    }

    private fun pageRight() {
        compose.onNodeWithTag("image_viewer_pager").performKeyInput { pressKey(Key.DirectionRight) }
    }
}
