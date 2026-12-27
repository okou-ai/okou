package ai.okou.android

import ai.okou.android.CatalogStart.*
import ai.okou.android.artifacts.*
import ai.okou.android.auth.SessionStage
import ai.okou.android.chat.*
import ai.okou.android.designsystem.foundations.*
import android.graphics.Color
import android.os.*
import android.view.*
import android.webkit.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.lifecycle.Lifecycle
import java.io.*
import java.util.concurrent.*
import java.util.concurrent.atomic.*
import kotlin.math.*
import okhttp3.mockwebserver.*
import okio.Buffer
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.robolectric.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

private val DpRect.cy
    get() = (top.value + bottom.value) / 2f

internal class ArtifactPreviewRootTest : ArtifactCatalogRootTestFixture() {
    private val FakeMediaPlayerRegistry.active
        get() = compose.runOnIdle { current }

    private fun FakeMediaPlayerRegistry.withCurrent(block: FakeMediaPlayer.() -> Unit) = onIdle {
        checkNotNull(current).apply(block)
    }

    private fun SemanticsNodeInteraction.hasAction(label: String) =
        customActions().any { it.label == label }

    private fun SemanticsNodeInteraction.waitAction(
        label: String,
        present: Boolean = true,
    ) = compose.waitUntil(5_000) { hasAction(label) == present }

    @Test
    fun signedFile401LeavesTheWorkspaceOpenAndCanonicalCatalog401RetiresIt() {
        val rejectCatalog = AtomicBoolean()
        val fixture = installAndOpen()
        interceptCommands { request, respond ->
            when (request.requestUrl?.encodedPath) {
                "/artifact-bytes/summary" -> httpStatusResponse(401)
                "/api/artifacts/catalog" ->
                    if (rejectCatalog.get()) httpStatusResponse(401) else respond(request)
                else -> respond(request)
            }
        }
        val session = compose.activity.sessionModel()
        val original = ready
        openArtifactsHub()
        clickAfter(fixture.summary.title)
        waitMainIdle {
            original.artifacts.observePreview(fixture.summary.id).value?.problem ==
                ArtifactProblem.Unavailable
        }
        assertSame(original, session.uiState.value.ready)
        backToArtifacts()
        rejectCatalog.set(true)
        selectArtifactFilter("Files")
        waitMainIdle { session.uiState.value.stage == SessionStage.Unavailable }
        assertNull(session.uiState.value.ready)
    }

    @Test
    fun uncachedDocumentKeepsTheSharedDelayBeforeShowingItsPlaceholder() {
        val releaseDocument = CountDownLatch(1)
        val fixture = installAndOpen(HUB, awaitItem = { it.summary.title })
        holdPath("/artifact-bytes/summary", releaseDocument)
        manualClock(releaseDocument) {
            text(fixture.summary.title).performClick()
            val placeholder = tag("artifact_preview_loading")
            advanceAndExpect(160) { placeholder.assertDoesNotExist() }
            advanceAndExpect(160) { placeholder.assertIsDisplayed() }
        }
        awaitText("Positioning: help teams move ongoing work forward", partial = true)
        tag("artifact_preview_loading").assertDoesNotExist()
        assertTrue(fixture.requestedReferences.isNotEmpty())
    }

    private fun openImageFixture(
        body: ByteArray? = null,
        thumbnail: String? = null,
        clearThumb: Boolean = false,
        openHub: Boolean = false,
        await: Boolean = false,
        click: Boolean = false,
        block: ArtifactApiFixture.() -> Unit = {},
    ) =
        installAndOpen(
            if (openHub) HUB else CatalogStart.LIST,
            ArtifactApiFixture(
                app.fixture,
                imageBody = body,
                imageDownloadAllowed = true,
                imageThumbnailUrl = thumbnail,
            ),
            awaitItem = if (await) ({ it.image.title }) else null,
            clickItem = if (click) ({ it.image.title }) else null,
        ) {
            if (clearThumb) imageThumbnailUrl = null
            block()
        }

    private fun imageNode(title: String) =
        hasTestTag("artifact_image_transform") and hasContentDescription(title)

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun unreadableImageShowsAPreviewFailureAndKeepsAuthorizedSave() {
        openImageFixture(body = "Invalid raster".encodeToByteArray(), openHub = true, click = true)
        awaitText("Couldn’t load image")
        desc("Image actions").clickAndExpect { text("Save image").assertIsEnabled() }
        val frame = surfaceBounds()
        val status = text("Couldn’t load image").bounds()
        assertTrue(status.top >= frame.top && status.bottom <= frame.bottom)
        text("Image details").performClick()
        awaitText("Original image details are unavailable.")
        text("14 B").assertExists()
        assertMissing("Original resolution")
    }

    @Test
    fun imagePreviewReservesItsFrameBeforeShowingLoadingAndAccessLoss() {
        val originalGate = LatchGate()
        val fixture =
            openImageFixture(clearThumb = true, openHub = true, await = true) {
                imageResponse = {
                    originalGate.hold(10)
                    httpStatusResponse(403)
                }
            }
        val surface = tag("artifact_preview_surface")
        val loading = desc("Loading image…")
        val toolbar = tag("artifact_image_toolbar")
        val pendingFrame =
            manualClockResult(originalGate.release) {
                text(fixture.image.title).performClick()
                advance(160)
                val pending = surface.displayedBounds()
                loading.assertDoesNotExist()
                assertEquals(64.dp, toolbar.bounds().height)
                assertEquals(toolbar.bounds().bottom.value, pending.top.value, 0.5f)
                // The read mark precedes the bytes request. Let Compose observe it before
                // advancing the loading delay, then render the frame after the delay.
                awaitLatch(originalGate.started, "original image request", 5_000)
                advanceFrame()
                advance(ContentReadFeedbackDelayMillis)
                advanceFrame()
                assertDisplayedWithout(loading, text("Loading image…"))
                val loadingFrame = surfaceBounds()
                val skeleton = loading.bounds()
                assertEquals(260.dp, skeleton.width)
                assertEquals(195.dp, skeleton.height)
                assertEquals(loadingFrame.cx, skeleton.cx, 0.5f)
                assertEquals(loadingFrame.cy, skeleton.cy, 0.5f)
                assertEquals(pending.height, loadingFrame.height)
                assertEquals(pending.width.value, loadingFrame.width.value, 1f)
                assertEquals(pending.cy, loadingFrame.cy, 0.5f)
                compose.mainClock.autoAdvance = true
                waitDesc("Image actions")
                assertToolbarButtonSize("Back to artifacts")
                assertToolbarButtonSize("Image actions")
                desc("Image actions").clickAndExpect { text("Save image").assertIsEnabled() }
                loadingFrame
            }
        awaitText("Image unavailable")
        assertEquals(pendingFrame, surfaceBounds())
        assertMissing(loading, text("Save image"), desc("Image actions"))
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @KeyboardInput
    fun wideImageKeepsItsZoomWhenExpandedAndCollapsed() {
        val fixture = openImageFixture(openHub = true, click = true)
        // Exercise the wide-layout controls after the original has replaced the list thumbnail.
        waitIdle(8_000) {
            (artifactModel.observePreview(fixture.image.id).value?.content
                    as? ArtifactContent.OriginalImage)
                ?.fallback != null
        }
        val image = awaitZoomableImage(fixture.image.title)
        val pane = surfaceBounds()
        val paneWidth = pane.width
        assertEquals(64.dp, tag("artifact_image_toolbar").bounds().height)
        val back = desc("Back to artifacts").fetchSemanticsNode()
        val actualLeft = with(compose.density) { back.touchBoundsInRoot.left.toDp() } - pane.left
        assertEquals(12.dp, actualLeft)
        assertToolbarButtonSize("Back to artifacts")
        val heading = tag("artifact_preview_title").assertTextEquals(fixture.image.title)
        val backBounds = desc("Back to artifacts").bounds()
        assertTrue(heading.bounds().left >= backBounds.right)
        val headingLayout = heading.textLayoutResult().layoutInput
        assertEquals(1, headingLayout.maxLines)
        assertEquals(TextOverflow.MiddleEllipsis, headingLayout.overflow)
        val expand = desc("Expand image viewer")
        val menu = desc("Image actions")
        waitDesc("Image actions")
        assertToolbarButtonSize("Expand image viewer")
        val expandTouch = expand.fetchSemanticsNode().touchBoundsInRoot
        val menuTouch = menu.fetchSemanticsNode().touchBoundsInRoot
        // Share, the bar's one direct action, stands between the two.
        val shareTouch = desc("Share image").fetchSemanticsNode().touchBoundsInRoot
        assertTrue(shareTouch.left >= expandTouch.right && shareTouch.right <= menuTouch.left)
        fun scale() = image.fetchSemanticsNode().config[SemanticsProperties.StateDescription]
        assertEquals("Fitted to screen", scale())
        assertTrue(image.customActions().none { it.label.startsWith("Pan ") })
        val zoom = image.customActions().single { it.label == "Zoom in" }
        compose.runOnIdle { assertTrue(zoom.action()) }
        image.waitAction("Fit image")
        image.waitAction("Pan right")
        assertTrue(scale().endsWith("%"))
        expand.clickAndExpect { assertTrue(surfaceBounds().width > paneWidth) }
        assertTrue(image.hasAction("Fit image"))
        desc("Collapse image viewer").performClick()
        assertEquals(paneWidth, surfaceBounds().width)
        assertTrue(image.hasAction("Fit image"))
        image.press(Key.Zero)
        image.waitAction("Fit image", present = false)
        assertEquals("Fitted to screen", scale())
        image.performTouchInput { doubleClick() }
        image.waitAction("Fit image")
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @KeyboardInput
    fun decodedOriginalKeepsZoomAndUsesTheFullViewportUntilFit() {
        val bytes = testPngBytes(512, 256, Color.rgb(20, 70, 220))
        val releaseOriginal = CountDownLatch(1)
        releaseLatches(releaseOriginal) {
            val fixture =
                openImageFixture(openHub = true, click = true) {
                    imageResponse = {
                        releaseOriginal.await()
                        MockResponse().setBody(Buffer().write(bytes))
                    }
                }
            val image = awaitZoomableImage(fixture.image.title)
            fun blueAt(x: (Int) -> Int): Boolean {
                val frame = image.captureToImage()
                val pixel = frame.toPixelMap()[x(frame.width), frame.height / 2]
                return pixel.blue > 0.75f && pixel.red < 0.2f
            }
            assertTrue(!blueAt { it / 2 })
            image.performTouchInput { doubleClick() }
            image.waitAction("Fit image")
            releaseOriginal.countDown()
            compose.waitUntil(10_000) { image.hasAction("Fit image") && blueAt { 2 } }
            image.press(Key.Zero)
            image.waitAction("Fit image", present = false)
            assertTrue(blueAt { 2 })
            assertTrue(fixture.requestedDownloads.isEmpty())
        }
    }

    private fun awaitZoomableImage(title: String): SemanticsNodeInteraction {
        val image = imageNode(title)
        waitExists(image and hasCustomAction("Zoom in"))
        return node(image)
    }

    @Test
    fun missingOriginalRemovesOriginalActionsAndShowsUnavailable() {
        val cover = InlineImageFixture(app.fixture).apply { install(earlier = false) }
        val releaseOriginal = CountDownLatch(1)
        val extraInfoReads = AtomicInteger()
        val originalMissing = AtomicBoolean()
        val thumbUrl = app.fixture.server.url("/artifacts/${cover.readyReference}").toString()
        releaseLatches(releaseOriginal) {
            val fixture =
                openImageFixture(thumbnail = thumbUrl, openHub = true, await = true) {
                    imageResponse = {
                        releaseOriginal.await()
                        originalMissing.set(true)
                        httpStatusResponse(404)
                    }
                }
            interceptPath("/api/artifacts/catalog/${fixture.image.id}") { req, respond ->
                if (originalMissing.get()) extraInfoReads.incrementAndGet()
                respond(req)
            }
            waitIdle {
                val item = catalogItems()?.find { it.id == fixture.image.id }
                item?.thumbnail?.let { artifactModel.cachedThumbnail(it, item) } != null
            }
            text(fixture.image.title).performClick()
            val actions = desc("Image actions")
            waitDesc("Image actions")
            waitExists(imageNode(fixture.image.title))
            releaseOriginal.signalAndAwait { waitGone(hasContentDescription("Image actions")) }
            awaitText("Image unavailable")
            assertMissing(actions, text("Original image unavailable"))
            assertEquals(0, extraInfoReads.get())
            assertEquals(listOf(cover.readyReference), cover.originals.toList())
            assertAllTrue(cover.thumbnails.isEmpty(), fixture.requestedDownloads.isEmpty())
        }
    }

    @Test
    fun showsIndependentThumbnailBeforeOriginalGrantFailsUnavailable() {
        val grantGate = LatchGate()
        releaseLatches(grantGate.release) {
            val fixture = openImageFixture()
            interceptPath("/api/artifact-references/thumbnail1.png") { _, _ ->
                grantGate.hold(10)
                errorResponse("NOT_FOUND", "Artifact unavailable", 404)
            }
            openArtifactsHub()
            clickAfter(fixture.image.title)
            tag("artifact_image_toolbar").assertIsDisplayed()
            awaitLatch(grantGate.started, "original grant requested", 5_000)
            awaitMatch(imageNode(fixture.image.title), 5_000).assertIsDisplayed()
            assertMissing(desc("Loading image…"), desc("Image actions"))
        }
        awaitText("Image unavailable")
        assertMissing(text("Original image unavailable"), desc("Image actions"))
    }

    @Test
    fun openingAnImageFromSearchCompletesWhenThumbnailReadIsInFlight() {
        val imageReads = AtomicInteger()
        val release = CountDownLatch(1)
        releaseLatches(release) {
            val fixture = openImageFixture(thumbnail = "/artifacts/thumbnail1.png")
            holdPath("/artifact-bytes/image-preview", release) { imageReads.incrementAndGet() }
            openWorkspaceSearch("avatar")
            tag("search_type_Artifacts").performClick()
            val row = hasText(fixture.image.title) and hasClickAction()
            waitExists(row)
            compose.waitUntil(10_000) { imageReads.get() == 1 }
            node(row).clickAndExpect { waitDesc("Loading image…") }
            release.signalAndAwait { waitDesc(fixture.image.title) }
            assertTrue(imageReads.get() in 1..2)
        }
    }

    @Test
    fun mediaStartsOnlyAfterPlayAndKeepsItsFrameWhenPlaybackFails() {
        val players = registerPlayers()
        val server = app.fixture.server
        val initialUrl = server.url("/artifact-bytes/video?grant=1").toString()
        val refreshedUrl = server.url("/artifact-bytes/video?grant=2").toString()
        val grant = AtomicReference(initialUrl)
        val video = openVideoPreview(installVideoGrantFixture(grant::get))
        val frame = surfaceBounds()
        assertTrue(frame.height > 200.dp)
        assertNull(players.current)
        assertToolbarButtonSize("Play")
        desc("Play").performClick()
        val player = players.withCurrent {
            assertEquals(initialUrl, currentUriString)
            assertTrue(isPlaying)
            seekTo(1_500L)
        }
        assertEquals(frame, surfaceBounds())
        compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        assertTrue(compose.runOnUiThread { !player.isPlaying })
        grant.set(refreshedUrl)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        assertTrue(compose.runOnIdle { !player.isPlaying })
        // A refresh can clear a failure reported against the previous grant.
        waitIdle("player loaded the refreshed video grant") {
            players.current?.currentUriString == refreshedUrl
        }
        players.withCurrent {
            assertEquals(refreshedUrl, currentUriString)
            assertEquals(1_500L, currentPosition)
            assertPaused(this)
            emitGenericError()
        }
        awaitText("Couldn’t load preview")
        assertEquals(frame, surfaceBounds())
        assertNull(players.active)
        backToArtifacts()
        text(video.title).assertIsDisplayed()
        assertArtifactFilterSelected("Files")
    }

    @Test
    fun failedVideoShowsOneStatusWhenTheGrantRefreshAlsoFails() {
        val players = registerPlayers()
        val failRefresh = AtomicBoolean()
        val fixture =
            ArtifactApiFixture(app.fixture, includeVideo = true).apply {
                install()
                failPath("/api/artifacts/catalog/${video.id}", 503, "0", failRefresh)
            }
        openVideoPreview(fixture)
        desc("Play").performClick()
        players.withCurrent { emitGenericError() }
        val failure = "Couldn’t load preview"
        awaitText(failure)
        failRefresh.set(true)
        resumeArtifactRoute()
        awaitPreviewRefreshFailure(fixture.video.id)
        text(failure).assertIsDisplayed()
    }

    @Test
    fun mediaDoesNotStartWhenThePlayFrameArrivesAfterPause() {
        val players = registerPlayers()
        openVideoPreview()
        val scenario = compose.activityRule.scenario
        manualClock {
            desc("Play").clickAndExpect { assertNull(players.current) }
            scenario.moveToState(Lifecycle.State.STARTED)
            advanceFrame()
            val player = compose.runOnUiThread {
                checkNotNull(players.current).also(::assertPaused)
            }
            scenario.moveToState(Lifecycle.State.RESUMED)
            compose.runOnIdle { assertPaused(player) }
        }
    }

    @Test
    fun failedVideoRecoversAfterSuccessfulRefreshWithTheSameUrl() {
        val players = registerPlayers()
        val url = app.fixture.server.url("/artifact-bytes/video").toString()
        val grants = AtomicInteger()
        val releaseGrant = CountDownLatch(1)
        val fixture = installVideoGrantFixture {
            if (grants.incrementAndGet() == 2) releaseGrant.waitOrFail()
            url
        }
        releaseLatches(releaseGrant) {
            openVideoPreview(fixture)
            val frame = surfaceBounds()
            desc("Play").performClick()
            players.withCurrent {
                assertEquals(url, currentUriString)
                emitGenericError()
            }
            val failure = "Couldn’t load preview"
            awaitText(failure)
            assertEquals(1, grants.get())
            resumeArtifactRoute()
            waitMainIdle { grants.get() == 2 }
            text(failure).assertIsDisplayed()
            assertNull(players.active)
            releaseGrant.signalAndAwait { waitIdle { players.current?.currentUriString == url } }
            val recovered = players.withCurrent {
                assertPaused(this)
                seekTo(1_500L)
            }
            text(failure).assertDoesNotExist()
            assertEquals(frame, surfaceBounds())
            val preview = artifactModel.observePreview(fixture.video.id)
            val content = preview.value?.content
            resumeArtifactRoute()
            waitMainIdle { grants.get() == 3 && preview.value?.content !== content }
            compose.runOnIdle {
                assertTrue(players.current === recovered)
                assertEquals(1_500L, recovered.currentPosition)
                assertPaused(recovered)
            }
        }
    }

    private fun assertPaused(player: FakeMediaPlayer) =
        assertTrue(!player.isPlaying && !player.playWhenReady)

    private fun installVideoGrantFixture(grantUrl: () -> String): ArtifactApiFixture {
        val fixture = ArtifactApiFixture(app.fixture, includeVideo = true).apply { install() }
        val reference = "walk000001.mp4"
        interceptCommands { request, respond ->
            when (request.requestUrl?.encodedPath) {
                "/api/artifacts/catalog/${fixture.video.id}" -> {
                    val body = JSONObject(checkNotNull(respond(request)?.getBody()).readUtf8())
                    body.getJSONObject("file").put("url", "/artifacts/$reference")
                    body.toString().toJsonResponse()
                }
                "/api/artifact-references/$reference" -> {
                    val url = grantUrl()
                    """{"url":"$url","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"$url","filename":"walkthrough.mp4","contentType":"video/mp4","downloadAllowed":true,"target":{"kind":"file","id":"${fixture.video.id}"}}"""
                        .toJsonResponse()
                }
                else -> respond(request)
            }
        }
        return fixture
    }

    private fun openVideoPreview(
        fixture: ArtifactApiFixture =
            ArtifactApiFixture(app.fixture, includeVideo = true).apply { install() },
    ): ArtifactApiFixture.Item {
        openFilteredItem(fixture, "Files", fixture.video.title)
        waitDesc("Play")
        return fixture.video
    }

    @Test
    fun sentAudioWithAGenericMimeTypeUsesTheAudioTitleAndPlayer() {
        val api = app.fixture
        val attachment = "launch-recording"
        val filename = "Release recording.mp3"
        val playback = api.server.url("/artifact-bytes/recording.mp3")
        val fixture = ArtifactApiFixture(api).apply { install() }
        val payload =
            """{"userMessage":{"version":1,"parts":[{"type":"file","fileId":"$attachment","filenameSnapshot":"$filename","contentType":"application/octet-stream"}]}}"""
        val prompt = promptPayloadWire("77777777-7777-4777-8777-777777777777", 17, payload)
        api.setChatHistory(prompt, completedEventWire())
        interceptPath("/api/web/file-url") { request, _ ->
            assertEquals(attachment, request.requestUrl?.queryParameter("file_id"))
            """{"url":"$playback","downloadUrl":"$playback","expiresAt":"2099-01-01T00:00:00.000Z","publicUrl":null}"""
                .toJsonResponse()
        }
        startChat(fixture)
        clickAfter(filename)
        waitTag("artifact_audio_player")
        tag("artifact_preview_title").assertTextEquals(filename)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun cachedDocumentAndImageStayReadableWhileTheirRefreshIsPending() {
        // Viewing a thumbnail alone does not populate the decoded preview cache.
        val fixture = installAndOpen(HUB) { imageThumbnailUrl = null }
        clickAfter(fixture.summary.title)
        val documentText = "Positioning: help teams move ongoing work forward"
        awaitText(documentText, partial = true)
        backToArtifacts()
        clickAfter(fixture.image.title)
        waitDesc(fixture.image.title)
        backToArtifacts()
        val release = CountDownLatch(1)
        val imageRefresh = CountDownLatch(1)
        val documentRefresh = CountDownLatch(1)
        interceptCommands { request, respond ->
            val refresh =
                when (request.requestUrl?.encodedPath) {
                    "/api/artifacts/catalog/${fixture.image.id}" -> imageRefresh
                    "/api/artifacts/catalog/${fixture.summary.id}" -> documentRefresh
                    else -> null
                }
            if (refresh != null) {
                refresh.signalAndAwait { release.await() }
            }
            respond(request)
        }
        releaseLatches(release) {
            text(fixture.image.title).performClick()
            awaitLatch(imageRefresh, "image refresh requested")
            desc(fixture.image.title).assertIsDisplayed()
            backToArtifacts()
            text(fixture.summary.title).performClick()
            awaitLatch(documentRefresh, "document refresh requested")
            partialText(documentText).assertIsDisplayed()
        }
    }

    @Test
    fun exhaustedPreviewRetriesKeepTheCachedDocumentAndShowTheFailure() {
        val fixture = installAndOpen(HUB, clickItem = { it.summary.title })
        val body = fixture.summaryBody.lineSequence().first().substringAfter(". ")
        awaitText(body, partial = true)
        val originalBounds = surfaceBounds()
        val failures = CopyOnWriteArrayList<Long>()
        val respond =
            interceptPath("/artifact-bytes/summary") { _, _ ->
                failures.add(SystemClock.uptimeMillis())
                httpStatusResponse(503)
            }
        resumeArtifactRoute()
        compose.waitForRetryError("Couldn’t load preview")
        partialText(body).assertIsDisplayed()
        assertEquals(originalBounds, surfaceBounds())
        assertEquals(3, failures.size)
        assertTrue(failures.zipWithNext().all { (first, next) -> next - first >= 3_000 })
        shadowOf(Looper.getMainLooper()).idleFor(12, TimeUnit.SECONDS)
        assertEquals(3, failures.size)
        val rejectedReferences = AtomicInteger()
        app.fixture.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/api/artifact-references/artifacts2.md") {
                rejectedReferences.incrementAndGet()
                httpStatusResponse(403)
            } else respond(request)
        }
        openSource()
        backToPreview()
        awaitText("You don’t have access to this artifact")
        partialText(body).assertDoesNotExist()
        awaitSource()
        assertEquals(1, rejectedReferences.get())
    }
}
