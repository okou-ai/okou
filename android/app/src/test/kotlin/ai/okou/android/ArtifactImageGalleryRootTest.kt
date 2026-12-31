package ai.okou.android

import ai.okou.android.artifacts.*
import ai.okou.android.chat.*
import android.os.Looper
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.*
import coil3.*
import coil3.request.*
import java.time.Instant
import java.util.concurrent.*
import java.util.concurrent.atomic.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@Config(qualifiers = "en-rUS-w400dp-h850dp")
internal class ArtifactImageGalleryRootTest : ArtifactCatalogRootTestFixture() {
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
                            unavailable.toJsonResponse(503).setHeader("Retry-After", "0")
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
        fixture.imageUpdatedAt = Instant.parse(fixture.image.date).plusSeconds(1).toString()
        resumeArtifactRoute()
        waitMainIdle("the resumed catalog requests the edited image's cover", 8_000) {
            catalogItems()?.find { it.id == fixture.image.id }?.updatedAt ==
                fixture.imageUpdatedAt && coverRequests.get() > 0
        }
        assertNull(cachedThumbnail(fixture.image.id))
        assertEquals(0, editedReads.get())
        text(fixture.image.title).clickAndExpect { awaitImage(fixture.image.title) }
        assertEquals(1, editedReads.get())
    }

    @Test
    @KeyboardInput
    fun imageDeniedOnSourceReturnKeepsKeyboardPagingAvailable() {
        val fixture = installGallery()
        val denied = fixture.galleryImages.last()
        openHubItem(fixture.image.title, filter = "Images", awaitImg = true)
        pageTo(denied.title)
        openSourceFromImageActions()
        val back = desc("Back to artifact preview").assertIsDisplayed()
        failPath("/api/artifacts/catalog/${denied.id}", 403)
        back.performClick()
        awaitMatch(hasContentDescription("Image unavailable")).assertIsFocused()
        desc("Image actions").assertDoesNotExist()
        pageTo(fixture.image.title, Key.DirectionLeft)
    }

    @Test
    fun filesFilterOpensFileBackedPhotosInTheImageViewer() {
        val fileBackedImage = installGallery().galleryImages.first()
        openHubItem(fileBackedImage.title, filter = "Files", awaitImg = true)
        tag("artifact_preview_title").assertTextEquals(fileBackedImage.title)
        desc("Back to artifacts").clickAndExpect { assertArtifactFilterSelected("Files") }
        text(fileBackedImage.title).assertIsDisplayed()
    }

    @Test
    fun catalogAccessLossClosesTheOpenPreviewSequence() {
        openHubItem(installGallery().checklist.title)
        awaitText("Check the release notes", partial = true)
        compose.runOnIdle { artifactModel.evictDeniedCatalogs() }
        waitTag("artifact_catalog")
        tag("image_viewer_pager").assertDoesNotExist()
    }

    private fun awaitThumbnail(id: String, query: ArtifactQuery = ArtifactQuery()) =
        compose.waitUntil(8_000) { cachedThumbnail(id, query) != null }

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

    private fun cachedThumbnail(id: String, query: ArtifactQuery = ArtifactQuery()) = onIdle {
        val item = artifactModel.observeCatalog(query).value.page?.items?.find { it.id == id }
        item?.thumbnail?.let { artifactModel.cachedThumbnail(it, item) }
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

    private fun installGallery(extraFiles: Int = 0) =
        ArtifactApiFixture(app.fixture, includeGalleryImages = true, extraFiles = extraFiles)
            .apply {
                install()
                awaitGallerySource(this)
            }

    private fun awaitGallerySource(fixture: ArtifactApiFixture) {
        val session = compose.runOnUiThread { compose.activity.sessionModel().uiState }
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
                )
                    shadowOf(Looper.getMainLooper()).idleFor(250, TimeUnit.MILLISECONDS)
                hasAny(hasText(fixture.sourceTitle))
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

    private fun awaitImage(title: String) =
        waitExists(hasTestTag("artifact_image_transform") and hasContentDescription(title))

    private fun pageTo(title: String, key: Key = Key.DirectionRight, image: Boolean = true) {
        tag("image_viewer_pager").press(key)
        if (image) awaitImage(title) else waitExists(hasContentDescription(title))
    }
}
