package ai.okou.android

import ai.okou.android.artifacts.ArtifactCatalogRead
import ai.okou.android.artifacts.ArtifactContent
import ai.okou.android.artifacts.ArtifactFilter
import ai.okou.android.artifacts.ArtifactQuery
import ai.okou.android.artifacts.previewBitmap
import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.ChatListReadFailure
import ai.okou.android.chat.ChatReadPhase
import android.os.Looper
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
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
import okhttp3.mockwebserver.RecordedRequest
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
        val listener =
            object : EventListener() {
                override fun decodeStart(
                    request: ImageRequest,
                    decoder: Decoder,
                    options: Options,
                ) {
                    if (request.data is File && "viewport" in request.memoryCacheKeyExtras)
                        request.memoryCacheKey?.let(fittedDecodes::add)
                }
            }
        SingletonImageLoader.setUnsafe(loader.newBuilder().eventListener(listener).build())
        try {
            val grants = AtomicInteger()
            lateinit var transfers: AtomicInteger
            val fixture =
                installImageFixture(extraGallery = 2, clearThumb = true, openHub = true) {
                    imageGrantUrl = { "$it?X-Amz-Signature=${grants.incrementAndGet()}" }
                    transfers = countImageReads(this)
                }
            waitIdle { artifactModel.observeCatalog(ArtifactQuery()).value.page != null }
            fixture.imageThumbnailUrl = serverUrl("/artifacts/thumbnail1.png")
            fixture.imageGrantThumbnailUrl = fixture.imageThumbnailUrl
            selectArtifactFilter("Images")
            awaitText(fixture.image.title)
            awaitThumbnail(fixture.image.id, ArtifactQuery(ArtifactFilter.Images))
            assertEquals(1, transfers.get())
            text(fixture.image.title).performClick()
            fun settled(item: ArtifactApiFixture.Item): String {
                awaitImage(item.title)
                waitIdle {
                    originalImage(item.id)?.let { it.fallback != null && !it.prepared } == true
                }
                return checkNotNull(originalImage(item.id)).source.cacheKey
            }
            val original = settled(fixture.image)
            val pager = tag("image_viewer_pager")
            val route = listOf(fixture.image) + fixture.galleryImages.drop(1)
            val legs = listOf(true to route.drop(1), false to route.dropLast(1).asReversed())
            legs.forEach { (left, items) ->
                items.forEach {
                    pager.performTouchInput { if (left) swipeLeft() else swipeRight() }
                    settled(it)
                }
            }
            val previousGrant = grants.get()
            resumeArtifactRoute()
            waitIdle { (previewGrant(fixture.image.id) ?: 0) > previousGrant }
            assertEquals(original, settled(fixture.image))
            assertEquals(1, transfers.get())
            assertEquals(1, fittedDecodes.count { it == original })
        } finally {
            SingletonImageLoader.setUnsafe(loader)
        }
    }

    @Test
    fun catalogPrefersTheAuthorizedCoverAndPreservesTheOriginalWhenTheCoverChanges() {
        val poster = InlineImageFixture(app.fixture).apply { install(earlier = false) }
        val separateCover = serverUrl("/artifacts/${poster.readyReference}")
        lateinit var originalReads: AtomicInteger
        val fixture =
            installImageFixture(thumbnail = "/artifacts/thumbnail1.png", openHub = true) {
                imageGrantThumbnailUrl = separateCover
                originalReads = countImageReads(this)
            }
        awaitText(fixture.image.title)
        fun thumbnail() = cachedThumbnail(fixture.image.id)
        fun swapCover(url: String?, done: () -> Boolean) {
            fixture.imageGrantThumbnailUrl = url
            resumeArtifactRoute()
            compose.waitUntil(8_000, done)
        }
        compose.waitUntil(8_000) { thumbnail() != null }
        val firstCover = thumbnail()
        assertEquals(listOf(poster.readyReference), poster.references.toList())
        assertEquals(listOf(poster.readyReference), poster.originals.toList())
        assertEquals(0, originalReads.get())
        swapCover(fixture.imageThumbnailUrl) { thumbnail()?.let { it !== firstCover } == true }
        val original = thumbnail()
        assertEquals(1, originalReads.get())
        swapCover(separateCover) { thumbnail()?.let { it !== original } == true }
        swapCover(fixture.imageThumbnailUrl) { thumbnail() === original }
        assertEquals(1, originalReads.get())
        swapCover(serverUrl("/artifacts/${poster.deniedReference}")) {
            poster.deniedReference in poster.references && thumbnail() == null
        }
        text(fixture.image.title).performClick()
        awaitImage(fixture.image.title)
        waitIdle { originalImage(fixture.image.id)?.fallback != null }
        assertEquals(1, originalReads.get())
    }

    @Test
    fun catalogWithdrawsTheOldImageWhenTheNewVersionHasAnUnavailableCover() {
        val coverRequests = AtomicInteger()
        val editedReads = AtomicInteger()
        val unavailable = """{"error":{"code":"UNAVAILABLE","message":"Cover unavailable"}}"""
        val fixture =
            installImageFixture(thumbnail = "/artifacts/thumbnail1.png", openHub = true) {
                interceptCommands { request, respond ->
                    when (request.requestUrl?.encodedPath) {
                        "/api/artifact-references/newcover01.png" -> {
                            coverRequests.incrementAndGet()
                            jsonResponse(unavailable)
                                .setResponseCode(503)
                                .setHeader("Retry-After", "0")
                        }
                        "/artifact-bytes/image-preview-edited" ->
                            imageResponse().also { editedReads.incrementAndGet() }
                        else -> respond(request)
                    }
                }
            }
        awaitText(fixture.image.title)
        awaitThumbnail(fixture.image.id)
        fixture.imageGrantUrl = { "$it-edited" }
        fixture.imageGrantThumbnailUrl = serverUrl("/artifacts/newcover01.png")
        resumeArtifactRoute()
        compose.waitUntil(8_000) {
            coverRequests.get() > 0 && cachedThumbnail(fixture.image.id) == null
        }
        assertEquals(0, editedReads.get())
        text(fixture.image.title).performClick()
        awaitImage(fixture.image.title)
        assertEquals(1, editedReads.get())
    }

    @Test
    fun returningBeyondTheAdjacentRangeReusesTheDecodedImageAndOriginal() =
        verifyReturningToImage(replaced = false)

    @Test
    fun returningToAReplacedFileDropsItsCachedImage() = verifyReturningToImage(replaced = true)

    private fun verifyReturningToImage(replaced: Boolean) {
        val originalReads = AtomicInteger()
        val referenceReads = AtomicInteger()
        val edited = AtomicBoolean()
        val fixture =
            installImageFixture(extraGallery = 1, clearThumb = true) {
                imageGrantUrl = { url ->
                    val delivery = if (edited.get()) "$url-edited" else url
                    "$delivery?X-Amz-Signature=${referenceReads.incrementAndGet()}"
                }
                interceptCommands { request, response ->
                    when (request.requestUrl?.encodedPath) {
                        "/artifact-bytes/image-preview" ->
                            response(request).also { originalReads.incrementAndGet() }
                        "/artifact-bytes/image-preview-edited" -> {
                            originalReads.incrementAndGet()
                            MockResponse().setBody(Buffer().write(sampleImage()))
                        }
                        else -> response(request)
                    }
                }
            }
        val opening = fixture.image
        val neighbor = fixture.galleryImages[1]
        val distant = fixture.galleryImages[2]
        openHubItem(opening.title, filter = "Images", awaitImg = true)
        val openingPreview = artifactModel.observePreview(opening.id)
        val original = compose.runOnIdle { checkNotNull(originalImage(opening.id)).source }

        listOf(neighbor, distant).forEach { pageTo(it.title) }
        // The fitted bitmap may stay cached after the original leaves the pager window.
        waitIdle { original.pin()?.use { false } ?: true }
        val lastGrant = referenceReads.get()
        edited.set(replaced)
        pageTo(neighbor.title, Key.DirectionLeft)
        try {
            waitIdle {
                val prepared = openingPreview.value
                val grant = previewGrant(opening.id)
                grant != null &&
                    grant > lastGrant &&
                    (prepared?.content is ArtifactContent.PreparedImage ||
                        (prepared?.content as? ArtifactContent.OriginalImage)?.prepared == true)
            }
        } catch (error: ComposeTimeoutException) {
            val prepared = openingPreview.value
            throw AssertionError(
                "Expected updated neighbor grant after $lastGrant. " +
                    "Reference requests: ${referenceReads.get()}. " +
                    "neighbor grant: ${prepared?.access?.url?.queryParameter("X-Amz-Signature")}, " +
                    "content: ${prepared?.content?.javaClass?.simpleName}, " +
                    "problem: ${prepared?.problem}",
                error,
            )
        }
        val adjacent = openingPreview.value?.content
        if (replaced) assertNull(adjacent?.previewBitmap)
        else assertNotNull(adjacent?.previewBitmap)
        assertEquals(1, originalReads.get())
        pageTo(opening.title, Key.DirectionLeft)
        waitIdle { originalImage(opening.id)?.prepared == false }
        val returned = checkNotNull(originalImage(opening.id))
        if (replaced) {
            assertTrue(original.cacheKey != returned.source.cacheKey)
            assertEquals(2, originalReads.get())
        } else {
            assertEquals(original.cacheKey, returned.source.cacheKey)
            assertEquals(1, originalReads.get())
        }
    }

    @Test
    fun catalogStartsAtTheTappedImageAndReturnsThereAfterPaging() {
        val fixture = installGallery()
        openArtifactsHub()
        selectArtifactFilter("Images")
        awaitText(fixture.image.title)
        text(fixture.galleryImages.first().title).assertDoesNotExist()
        text(fixture.image.title).performClick()
        val heading = tag("artifact_preview_scope_title")
        awaitImage(fixture.image.title)
        heading.assertTextEquals("Images")
        pageTo(fixture.galleryImages.last().title)
        heading.assertTextEquals("Images")
        openSourceFromImageActions()
        desc("Back to artifact preview").performClick()
        awaitImage(fixture.galleryImages.last().title)
        heading.assertTextEquals("Images")
        desc("Image actions").assertIsFocused()
        desc("Back to artifacts").performClick()
        text(fixture.image.title).assertIsDisplayed()
    }

    @Test
    fun imageDeniedOnSourceReturnKeepsKeyboardPagingAvailable() {
        val fixture = installGallery()
        val denied = fixture.galleryImages.last()
        openHubItem(fixture.image.title, filter = "Images", awaitImg = true)
        pageTo(denied.title)
        openSourceFromImageActions()
        val back = desc("Back to artifact preview").assertIsDisplayed()
        failPath("/api/artifacts/catalog/${denied.id}", 403)
        back.performClick()
        val unavailable = hasContentDescription("Image unavailable")
        waitExists(unavailable)
        node(unavailable).assertIsFocused()
        desc("Image actions").assertDoesNotExist()
        pageTo(fixture.image.title, Key.DirectionLeft)
    }

    @Test
    fun authorizedImageKeepsPagingWhenItsSourceWasTheOnlyAction() {
        val fixture = installGallery()
        val remote = app.fixture.rowEventTail()
        val opened = fixture.galleryImages.last()
        openHubItem(opened.title, filter = "Images", awaitImg = true)
        val actions = hasContentDescription("Image actions")
        openSourceFromImageActions()
        desc("Back to artifact preview").assertIsDisplayed()
        fun setSourceHidden(sequence: Long, hidden: Boolean) {
            val id = UUID.randomUUID().toString()
            val wire =
                chatEventWire(id, sequence, kind = "sort_touched", extra = ",\"hidden\":$hidden")
            remote.add(sequence to wire)
            compose.runOnIdle { ready.chats.refresh() }
        }
        setSourceHidden(24, true)
        val image = hasTestTag("artifact_image_transform") and hasContentDescription(opened.title)
        waitExists(image)
        node(actions).assertDoesNotExist()
        node(image).assertIsFocused()
        setSourceHidden(25, false)
        waitExists(actions)
        node(image).assertIsFocused()
        pageTo(fixture.image.title, Key.DirectionLeft)
    }

    @Test
    fun filesFilterOpensFileBackedPhotosInTheImageViewer() {
        val fixture = installGallery()
        val fileBackedImage = fixture.galleryImages.first()
        openHubItem(fileBackedImage.title, filter = "Files", awaitImg = true)
        tag("artifact_preview_scope_title").assertTextEquals("Files")
        desc("Back to artifacts").performClick()
        assertArtifactFilterSelected("Files")
        text(fileBackedImage.title).assertIsDisplayed()
    }

    @Test
    fun chatResourcesUsesOnlyItsLoadedResults() {
        val fixture = installGallery()
        val (first, last) = fixture.galleryImages
        openChatResources(fixture, first.title, awaitImg = true)
        val heading = tag("artifact_preview_scope_title").assertTextEquals("Chat resources")
        pageTo(fixture.slides.title, image = false)
        pageTo(last.title)
        heading.assertTextEquals("Chat resources")
        backToResources()
        text(first.title).assertIsDisplayed().assertIsFocused()
    }

    @Test
    fun chatResourcesRestoresTheOpeningRowOffsetAfterRefreshMovesItOffscreen() =
        verifyChatResourcesOffsetAfterRefresh(closeDuringRefresh = false)

    @Test
    fun chatResourcesKeepsTheOpeningRowVisibleWhenItMovesAfterReturning() =
        verifyChatResourcesOffsetAfterRefresh(closeDuringRefresh = true)

    private fun verifyChatResourcesOffsetAfterRefresh(closeDuringRefresh: Boolean) {
        val releaseRefresh = CountDownLatch(1)
        withLatch(releaseRefresh) {
            val fixture = installGallery(extraFiles = 24)
            val opening = fixture.allItems.single { it.title == "Launch reference 16" }
            fixture.removedCatalogIds =
                fixture.allItems.drop(1).takeWhile { it != opening }.map { it.id }.toSet()
            openChatResources(fixture)
            awaitText(opening.title)
            val catalog = chatCatalog
            val list = tag("chat_resources_list")
            val opened = text(opening.title)
            val openingOffset = rowOffset(list, opened)
            opened.performClick()
            waitExists(hasTestTag("artifact_preview_title") and hasText(opening.title))

            val refreshStarted = CountDownLatch(1)
            fixture.removedCatalogIds = emptySet()
            fixture.beforeCatalog = { request ->
                if (request.requestUrl?.queryParameter("chatThreadId") == CHAT_PERSONAL) {
                    refreshStarted.countDown()
                    releaseRefresh.waitOrFail()
                }
            }
            resumeArtifactRoute()
            compose.waitUntil("resource catalog refresh started", 8_000) {
                refreshStarted.count == 0L
            }
            val back = desc("Back to chat resources")
            if (closeDuringRefresh) {
                back.performClick()
                opened.assertIsDisplayed().assertIsFocused()
            }
            releaseRefresh.countDown()
            compose.waitUntil("resource catalog refresh finished", 8_000) {
                compose.runOnIdle { catalog.value.reading == null }
            }
            val refreshed = catalog.value
            val refreshedRows = refreshed.page?.items.orEmpty()
            assertTrue(
                "Expected the opening row below the old viewport after refresh. " +
                    "Read failure: ${refreshed.failedRead}. Rows: ${refreshedRows.map { it.title }}",
                refreshedRows.indexOfFirst { it.id == opening.id } >= 16,
            )
            if (!closeDuringRefresh) back.performClick()
            opened.assertIsDisplayed().assertIsFocused()
            assertEquals(openingOffset, rowOffset(list, opened))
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
            val list = tag("chat_resources_list")
            val opened = text(opening.title)
            val openingOffset = rowOffset(list, opened)
            opened.performClick()
            awaitImage(opening.title)

            RuntimeEnvironment.setQualifiers("en-rUS-w400dp-h280dp")
            compose.activityRule.scenario.recreate()
            waitExists(hasContentDescription("Back to chat resources"))
            backToResources()
            opened.assertIsDisplayed().assertIsFocused()
            assertTrue(openingOffset > list.getUnclippedBoundsInRoot().height)
        } finally {
            RuntimeEnvironment.setQualifiers(originalQualifiers)
        }
    }

    @Test
    fun chatResourcesRestoresFocusToTheNextArtifactWhenTheOpeningRowWasRemoved() {
        val fixture = installGallery()
        val opened = fixture.galleryImages.first()
        openChatResources(fixture, opened.title, awaitImg = true)
        fixture.removedCatalogIds = setOf(opened.id)
        resumeArtifactRoute()
        val catalog = chatCatalog
        waitIdle { catalog.value.page?.items?.none { it.id == opened.id } == true }
        backToResources()
        text(opened.title).assertDoesNotExist()
        text(fixture.slides.title).assertIsDisplayed().assertIsFocused()
    }

    @Test
    fun chatResourcesHandsOffFocusWhenAnInFlightRefreshRemovesTheOpeningRow() =
        verifyChatResourcesFocusAfterRefresh(moveFocus = false)

    @Test
    fun chatResourcesKeepsManualFocusWhenAnInFlightRefreshRemovesTheOpeningRow() =
        verifyChatResourcesFocusAfterRefresh(moveFocus = true)

    private fun verifyChatResourcesFocusAfterRefresh(moveFocus: Boolean) {
        val releaseRefresh = CountDownLatch(1)
        withLatch(releaseRefresh) {
            val fixture = installGallery()
            val opening = fixture.galleryImages.first()
            openChatResources(fixture, opening.title, awaitImg = true)
            val opened = text(opening.title)
            fixture.removedCatalogIds = setOf(opening.id)
            fixture.beforeCatalog = { request ->
                if (request.requestUrl?.queryParameter("chatThreadId") == CHAT_PERSONAL) {
                    releaseRefresh.waitOrFail()
                }
            }
            resumeArtifactRoute()
            val catalog = chatCatalog
            compose.waitUntil(8_000) { catalog.value.reading == ArtifactCatalogRead.Refreshing }
            backToResources()
            opened.assertIsFocused()
            val expected = text(if (moveFocus) fixture.checklist.title else fixture.slides.title)
            if (moveFocus) {
                expected.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
                expected.assertIsFocused()
            }
            releaseRefresh.countDown()
            compose.waitUntilDoesNotExist(hasText(opening.title), 8_000)
            expected.assertIsFocused()
        }
    }

    @Test
    fun searchKeepsTheQueryAndResultScopeAfterPaging() {
        val fixture = installGallery()
        desc("Search workspace").performClick()
        val scope = tag("search_type_Artifacts")
        val query = tag("chat_search_query")
        scope.performClick()
        query.performTextReplacement("Launch")
        val first = fixture.galleryImages.first()
        clickAfter(first.title)
        awaitImage(first.title)
        val heading = tag("artifact_preview_scope_title").assertTextEquals("Artifacts")
        pageTo(fixture.slides.title, image = false)
        pageTo(fixture.image.title)
        heading.assertTextEquals("Artifacts")
        desc("Back to artifacts").performClick()
        query.assertTextContains("Launch")
        scope.assertIsSelected()
        text(first.title).assertIsDisplayed()
    }

    @Test
    fun draggingKeepsTheCurrentPageAndPromotesThePreparedNeighborWithoutReadingItAgain() {
        val fixture = installGallery()
        val requests = CopyOnWriteArrayList<String>()
        val releaseSummary = CountDownLatch(1)
        interceptCommands { request, respond ->
            val path = request.requestUrl?.encodedPath
            if (path == "/artifact-bytes/checklist" || path == "/artifact-bytes/summary") {
                requests.add(path)
                if (path.endsWith("/summary")) releaseSummary.waitOrFail()
            }
            val response = respond(request)
            if (path == "/artifact-bytes/summary")
                response?.setBody("~~~kotlin\nval next = true\n~~~")
            else response
        }
        withLatch(releaseSummary) {
            openHubItem(fixture.checklist.title)
            val current = hasContentDescription(fixture.checklist.title)
            waitExists(current)
            awaitText("Check the release notes", partial = true)
            val heading = tag("artifact_preview_scope_title").assertTextEquals("Artifacts")
            waitIdle { requests.size >= 2 }
            assertEquals(
                setOf("/artifact-bytes/checklist", "/artifact-bytes/summary"),
                requests.toSet(),
            )
            val model = artifactModel
            val pager = tag("image_viewer_pager")
            pager.performTouchInput {
                down(center)
                moveBy(Offset(-width * 0.35f, 0f))
            }
            compose.onNode(current).assertIsDisplayed()
            heading.assertTextEquals("Artifacts")
            releaseSummary.countDown()
            waitIdle {
                model.observePreview(fixture.summary.id).value?.content is ArtifactContent.Text
            }
            val prepared = model.observePreview(fixture.summary.id).value?.content
            compose.onNode(current).assertIsDisplayed()
            // The moving neighbor is visible, but its actions belong to the settled page.
            text("val next = true", useUnmergedTree = true).assertIsDisplayed()
            desc("Copy code", useUnmergedTree = true).assertDoesNotExist()
            pager.performTouchInput {
                moveBy(Offset(-width * 0.40f, 0f))
                up()
            }
            waitExists(hasContentDescription(fixture.summary.title))
            waitIdle {
                val visit = checkNotNull(model.previewVisit)
                visit.entries[visit.selectedIndex].source == fixture.summary.id
            }
            assertSame(prepared, model.observePreview(fixture.summary.id).value?.content)
            desc("Copy code").assertIsDisplayed()
            assertEquals(1, requests.count { it == "/artifact-bytes/summary" })
        }
    }

    @Test
    fun returningToAnAuthorizedPreviewResumesPreparingItsNeighbor() {
        val fixture = installGallery()
        val releaseChecklist = CountDownLatch(1)
        val releaseFirstSummary = CountDownLatch(1)
        val checklistReads = AtomicInteger()
        val summaryReads = AtomicInteger()
        interceptCommands { request, respond ->
            when (request.requestUrl?.encodedPath) {
                "/artifact-bytes/checklist" -> {
                    checklistReads.incrementAndGet()
                    releaseChecklist.waitOrFail()
                }
                "/artifact-bytes/summary" ->
                    if (summaryReads.incrementAndGet() == 1) releaseFirstSummary.waitOrFail()
            }
            respond(request)
        }
        withLatch(releaseChecklist, releaseFirstSummary) {
            openHubItem(fixture.checklist.title)
            waitIdle { checklistReads.get() >= 1 && summaryReads.get() >= 1 }
            resumeArtifactRoute()
            waitIdle { checklistReads.get() >= 2 }
            val model = artifactModel
            waitIdle(4_000) {
                model.observePreview(fixture.summary.id).value?.content is ArtifactContent.Text
            }
            tag("image_viewer_pager").performKeyInput { pressKey(Key.DirectionRight) }
            awaitText("help teams move ongoing work forward", partial = true)
            assertEquals(2, summaryReads.get())
        }
    }

    @Test
    fun catalogAccessLossClosesTheOpenPreviewSequence() {
        val fixture = installGallery()
        openHubItem(fixture.checklist.title)
        awaitText("Check the release notes", partial = true)
        failPath("/api/artifacts/catalog", 403)
        resumeArtifactRoute()
        waitExists(hasTestTag("artifact_catalog"))
        tag("image_viewer_pager").assertDoesNotExist()
    }

    private fun serverUrl(path: String) = app.fixture.server.url(path).toString()

    private fun node(matcher: SemanticsMatcher) = compose.onNode(matcher)

    private fun tag(tag: String) = compose.onNodeWithTag(tag)

    private fun text(label: String, useUnmergedTree: Boolean = false) =
        compose.onNodeWithText(label, useUnmergedTree = useUnmergedTree)

    private fun desc(label: String, useUnmergedTree: Boolean = false) =
        compose.onNodeWithContentDescription(label, useUnmergedTree = useUnmergedTree)

    private fun backToResources() = desc("Back to chat resources").performClick()

    private fun awaitThumbnail(id: String, query: ArtifactQuery = ArtifactQuery()) =
        compose.waitUntil(8_000) { cachedThumbnail(id, query) != null }

    private fun clickAfter(title: String) {
        awaitText(title)
        text(title).performClick()
    }

    private fun CountDownLatch.waitOrFail() = check(await(10, TimeUnit.SECONDS))

    private fun waitIdle(timeoutMillis: Long = 8_000, condition: () -> Boolean) =
        compose.waitUntil(timeoutMillis) { compose.runOnIdle(condition) }

    private fun waitExists(matcher: SemanticsMatcher, timeoutMillis: Long = 8_000) =
        compose.waitUntilExactlyOneExists(matcher, timeoutMillis)

    private fun withLatch(vararg latches: CountDownLatch, block: () -> Unit) {
        try {
            block()
        } finally {
            latches.forEach(CountDownLatch::countDown)
        }
    }

    private fun interceptCommands(
        handler: (RecordedRequest, (RecordedRequest) -> MockResponse?) -> MockResponse?,
    ) {
        val previous = app.fixture.commandResponse
        app.fixture.commandResponse = { request -> handler(request, previous) }
    }

    private fun failPath(path: String, code: Int) = interceptCommands { request, respond ->
        if (request.requestUrl?.encodedPath == path) MockResponse().setResponseCode(code)
        else respond(request)
    }

    private fun installImageFixture(
        thumbnail: String? = null,
        extraGallery: Int = 0,
        clearThumb: Boolean = false,
        openHub: Boolean = false,
        configure: ArtifactApiFixture.() -> Unit = {},
    ) =
        ArtifactApiFixture(
                app.fixture,
                imageDownloadAllowed = true,
                imageThumbnailUrl = thumbnail,
                includeGalleryImages = extraGallery > 0,
                extraGalleryImages = extraGallery,
            )
            .apply {
                if (clearThumb) imageThumbnailUrl = null
                install()
                configure()
                awaitGallerySource(this)
                if (openHub) openArtifactsHub()
            }

    private fun countImageReads(fixture: ArtifactApiFixture) =
        AtomicInteger().also { reads ->
            val response = fixture.imageResponse
            fixture.imageResponse = {
                reads.incrementAndGet()
                response()
            }
        }

    private fun cachedThumbnail(id: String, query: ArtifactQuery = ArtifactQuery()) =
        compose.runOnIdle {
            val item = artifactModel.observeCatalog(query).value.page?.items?.find { it.id == id }
            item?.thumbnail?.let { artifactModel.cachedThumbnail(it, item) }
        }

    private fun originalImage(id: String) =
        artifactModel.observePreview(id).value?.content as? ArtifactContent.OriginalImage

    private fun previewGrant(id: String): Int? {
        val url = artifactModel.observePreview(id).value?.access?.url
        return url?.queryParameter("X-Amz-Signature")?.toInt()
    }

    private fun openHubItem(title: String, filter: String? = null, awaitImg: Boolean = false) {
        openArtifactsHub()
        if (filter != null) selectArtifactFilter(filter)
        clickAfter(title)
        if (awaitImg) awaitImage(title)
    }

    private fun openSourceFromImageActions() {
        desc("Image actions").performClick()
        clickAfter("View source conversation")
    }

    private fun rowOffset(list: SemanticsNodeInteraction, item: SemanticsNodeInteraction) =
        item.getUnclippedBoundsInRoot().top - list.getUnclippedBoundsInRoot().top

    private fun installGallery(extraFiles: Int = 0) =
        ArtifactApiFixture(app.fixture, includeGalleryImages = true, extraFiles = extraFiles)
            .apply {
                install()
                awaitGallerySource(this)
            }

    private fun awaitGallerySource(fixture: ArtifactApiFixture) {
        val session = compose.runOnUiThread {
            ViewModelProvider(compose.activity)[SessionModel::class.java].uiState
        }
        val api = app.fixture
        val events = api.events
        val initialResponses = AtomicInteger()
        api.events = { request ->
            events(request).also {
                if (request.requestUrl?.queryParameter("sinceSeqId") == null)
                    initialResponses.incrementAndGet()
            }
        }
        try {
            app.responseGate.countDown()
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
        } catch (error: ComposeTimeoutException) {
            val state = session.value
            val list = state.ready?.chats?.uiState?.value
            val published = list?.threads?.any { it.title == fixture.sourceTitle }
            throw AssertionError(
                "Gallery source title did not appear. Workspace=${state.stage}, " +
                    "initial events responses prepared=${initialResponses.get()}, " +
                    "list=${list?.listPhase}, failure=${list?.listReadFailure}, source published=$published",
                error,
            )
        } finally {
            api.events = events
        }
    }

    private fun openChatResources(
        fixture: ArtifactApiFixture,
        clickTitle: String? = null,
        awaitImg: Boolean = false,
    ) {
        text(fixture.sourceTitle).performClick()
        desc("Chat actions").performClick()
        clickAfter("Chat resources")
        if (clickTitle != null) {
            clickAfter(clickTitle)
            if (awaitImg) awaitImage(clickTitle)
        }
    }

    private fun awaitImage(title: String) =
        waitExists(hasTestTag("artifact_image_transform") and hasContentDescription(title))

    private fun pageTo(title: String, key: Key = Key.DirectionRight, image: Boolean = true) {
        tag("image_viewer_pager").performKeyInput { pressKey(key) }
        if (image) awaitImage(title) else waitExists(hasContentDescription(title))
    }
}
