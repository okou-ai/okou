package ai.okou.android

import ai.okou.android.CatalogStart.*
import ai.okou.android.api.ApiFailure
import ai.okou.android.artifacts.*
import ai.okou.android.auth.SessionStage
import ai.okou.android.chat.*
import ai.okou.android.designsystem.foundations.*
import android.os.*
import android.view.*
import android.webkit.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.unit.*
import java.io.*
import java.util.concurrent.*
import java.util.concurrent.atomic.*
import kotlin.math.*
import kotlinx.coroutines.job
import okhttp3.mockwebserver.*
import org.junit.*
import org.junit.Assert.*
import org.robolectric.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

private val DpRect.cy
    get() = (top.value + bottom.value) / 2f

internal class ArtifactPreviewRootTest : ArtifactCatalogRootTestFixture() {
    private fun FakeMediaPlayerRegistry.withCurrent(block: FakeMediaPlayer.() -> Unit) = onIdle {
        checkNotNull(current).apply(block)
    }

    @Test
    fun signedFile401SkipsVerificationAndCanonicalCatalog401RetiresOnlyAfterConfirmedRevocation() {
        val rejectCatalog = AtomicBoolean()
        val refreshChecks = AtomicInteger()
        val revokeAuth = AtomicBoolean()
        val fixture = installAndOpen()
        val auth = app.authentication as TestAuthentication
        auth.refreshAction = {
            refreshChecks.incrementAndGet()
            if (revokeAuth.get()) throw ApiFailure.Unauthenticated()
        }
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
        // AccessRemoved clears ready before teardown can discover this cache writer.
        retiringCatalogJob = original.chatArtifacts.scope.coroutineContext.job
        openArtifactsHub()
        clickAfter(fixture.summary.title)
        waitMainIdle {
            original.artifacts.observePreview(fixture.summary.id).value?.problem ==
                ArtifactProblem.Unavailable
        }
        assertSame(original, session.uiState.value.ready)
        assertEquals(0, refreshChecks.get())
        backToArtifacts()
        rejectCatalog.set(true)
        selectArtifactFilter("Files")
        waitMainIdle { refreshChecks.get() == 1 }
        assertSame(original, session.uiState.value.ready)
        assertEquals(SessionStage.Ready, session.uiState.value.stage)
        revokeAuth.set(true)
        selectArtifactFilter("Images")
        waitMainIdle { session.uiState.value.stage == SessionStage.AccessRemoved }
        assertNull(session.uiState.value.ready)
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
                assertEquals(loadingFrame.cx, skeleton.cx, 0.5f)
                assertEquals(loadingFrame.cy, skeleton.cy, 0.5f)
                assertEquals(pending.height, loadingFrame.height)
                assertEquals(pending.width.value, loadingFrame.width.value, 1f)
                assertEquals(pending.cy, loadingFrame.cy, 0.5f)
                compose.mainClock.autoAdvance = true
                waitDesc("Image actions")
                assertToolbarButtonSize("Image actions")
                desc("Image actions").clickAndExpect { text("Save image").assertIsEnabled() }
                loadingFrame
            }
        awaitText("Image unavailable")
        assertEquals(pendingFrame, surfaceBounds())
        assertMissing(loading, text("Save image"), desc("Image actions"))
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
        openCatalogVideo(fixture)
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
