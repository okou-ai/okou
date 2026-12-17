package ai.okou.android

import ai.okou.android.artifacts.ArtifactContent
import ai.okou.android.artifacts.ArtifactItem
import ai.okou.android.artifacts.ArtifactKind
import ai.okou.android.artifacts.ArtifactPreviewState
import ai.okou.android.artifacts.AudioArtifactPreview
import ai.okou.android.artifacts.VideoViewerPage
import ai.okou.android.artifacts.ViewerMediaSource
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.ChatAttachmentReference
import ai.okou.android.chat.ComposerJournal
import ai.okou.android.chat.ComposerJournalStore
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.DraftChatAttachment
import ai.okou.android.chat.EditableComposerDraft
import ai.okou.android.chat.TextDisposition
import ai.okou.android.core.media.R as MediaR
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.testing.TestLifecycleOwner
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.nio.file.Files
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h1200dp", application = ChatListApplication::class)
internal class ArtifactVideoViewerRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    fun inlineExtensionlessVideoTileShowsPosterWithoutDownloadingVideoAndAutoPlaysOnTap() {
        val players = FakeMediaPlayerRegistry()
        app.mediaPlayerFactory = players.factory()
        val videoDownloads = AtomicInteger()
        val ref = "0123456789ab4def8123456789abcdef"
        val posterUrl = app.fixture.server.url("/artifact-bytes/video-poster.png").toString()
        val videoUrl =
            app.fixture.server.url("/artifact-bytes/demo-video?X-Amz-Signature=1").toString()

        installChatReplyFixture(
            reply = "Watch the walkthrough:\n\n![Demo walkthrough](/artifacts/$ref)",
            extraHandler = { request ->
                when (request.requestUrl?.encodedPath) {
                    "/api/artifact-references/$ref" ->
                        jsonResponse(
                            """{"url":"$videoUrl","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"$videoUrl","filename":"demo.mp4","contentType":"video/mp4","previewImageUrl":"$posterUrl","downloadAllowed":true,"target":{"kind":"file","id":"vid-inline-1"}}""",
                        )
                    "/artifact-bytes/video-poster.png" ->
                        MockResponse()
                            .setHeader("Content-Type", "image/png")
                            .setBody(Buffer().write(testPosterPng()))
                    "/artifact-bytes/demo-video" -> {
                        videoDownloads.incrementAndGet()
                        MockResponse().setBody("video-bytes")
                    }
                    else -> null
                }
            },
        )

        openPersonalChat()
        compose.waitUntilExactlyOneExists(
            hasTestTag("inline_video_play_badge"),
            10_000,
            useUnmergedTree = true,
        )
        compose.onNodeWithText("No thumbnail", useUnmergedTree = true).assertDoesNotExist()
        assertEquals(0, videoDownloads.get())
        assertNull(players.current)

        compose.onNodeWithContentDescription("Demo walkthrough").performClick()
        compose.waitUntil(10_000) { compose.runOnIdle { players.current?.isPlaying == true } }
        val player = checkNotNull(compose.runOnIdle { players.current })
        assertTrue(player.video)
        assertEquals(videoUrl, player.currentUriString)
        assertNotNull(player.currentCacheKey)
        assertEquals(1, players.maxActiveCount)

        compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        assertTrue(compose.runOnUiThread { !player.isPlaying })
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        assertTrue(compose.runOnIdle { !player.isPlaying })
    }

    @Test
    fun inlineVideoWithoutPosterAndPublicHttpsVideoOpenPlayableWithoutThumbnailError() {
        val players = FakeMediaPlayerRegistry()
        app.mediaPlayerFactory = players.factory()
        val ref = "fedcba98765442108edcba9876543210"
        val privateVideoUrl = app.fixture.server.url("/artifact-bytes/no-poster.mp4").toString()
        val externalVideoUrl = "https://cdn.example.test/demos/launch.mp4"
        val videoDownloads = AtomicInteger()

        installChatReplyFixture(
            reply =
                "Two clips:\n\n![Clip without poster](/artifacts/$ref)\n\n![External demo]($externalVideoUrl)",
            extraHandler = { request ->
                when (request.requestUrl?.encodedPath) {
                    "/api/artifact-references/$ref" ->
                        jsonResponse(
                            """{"url":"$privateVideoUrl","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"$privateVideoUrl","filename":"clip.mp4","contentType":"video/mp4","downloadAllowed":true,"target":{"kind":"file","id":"vid-no-poster"}}""",
                        )
                    "/artifact-bytes/no-poster.mp4" -> {
                        videoDownloads.incrementAndGet()
                        MockResponse().setBody("video-bytes")
                    }
                    else -> null
                }
            },
        )

        openPersonalChat()
        compose.waitUntil(10_000) {
            compose
                .onAllNodesWithTag("inline_video_play_badge", useUnmergedTree = true)
                .fetchSemanticsNodes()
                .size == 2
        }
        compose.onNodeWithText("No thumbnail", useUnmergedTree = true).assertDoesNotExist()
        assertEquals(0, videoDownloads.get())

        compose.onNodeWithContentDescription("Clip without poster").performClick()
        compose.waitUntil(10_000) { compose.runOnIdle { players.current?.isPlaying == true } }
        val firstPlayer = checkNotNull(compose.runOnIdle { players.current })
        assertEquals(privateVideoUrl, firstPlayer.currentUriString)

        compose.onNodeWithTag("image_viewer_pager").performTouchInput { swipeLeft() }
        compose.waitUntil(10_000) { compose.runOnIdle { firstPlayer.released } }
        compose.waitUntilExactlyOneExists(hasContentDescription("Play"), 10_000)
        assertNull(compose.runOnIdle { players.current })
        assertEquals(1, players.maxActiveCount)

        compose.onNodeWithContentDescription("Play").performClick()
        compose.waitUntil(10_000) { compose.runOnIdle { players.current?.isPlaying == true } }
        val secondPlayer = checkNotNull(compose.runOnIdle { players.current })
        assertEquals(externalVideoUrl, secondPlayer.currentUriString)
        assertNotNull(secondPlayer.currentCacheKey)
        assertEquals(1, players.maxActiveCount)
    }

    @Test
    fun markdownDocumentInlineVideoOpensVideoViewerAndAutoPlays() {
        val players = FakeMediaPlayerRegistry()
        app.mediaPlayerFactory = players.factory()
        val ref = "docvid0001.mp4"
        val secondRef = "docvid0002"
        val docVideoUrl = app.fixture.server.url("/artifact-bytes/doc-video.mp4").toString()
        val secondVideoUrl = app.fixture.server.url("/artifact-bytes/doc-video-2.mp4").toString()
        val posterUrl = app.fixture.server.url("/artifact-bytes/image").toString()
        val fixture = ArtifactApiFixture(app.fixture).apply { install() }
        val baseHandler = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            when (request.requestUrl?.encodedPath) {
                "/artifact-bytes/summary" ->
                    MockResponse()
                        .setBody(
                            "Launch notes\n\n![Doc walkthrough](/artifacts/$ref)\n\n![](/artifacts/$secondRef)",
                        )
                "/api/artifact-references/$ref" ->
                    jsonResponse(
                        """{"url":"$docVideoUrl","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"$docVideoUrl","filename":"doc.mp4","contentType":"video/mp4","downloadAllowed":true,"target":{"kind":"file","id":"doc-vid-1"}}""",
                    )
                "/api/artifact-references/$secondRef" ->
                    jsonResponse(
                        """{"url":"$secondVideoUrl","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"$secondVideoUrl","previewImageUrl":"$posterUrl","filename":"second-doc.mp4","contentType":"video/mp4","downloadAllowed":true,"target":{"kind":"file","id":"doc-vid-2"}}""",
                    )
                else -> baseHandler(request)
            }
        }

        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        openArtifactsHub()
        awaitText(fixture.summary.title)
        compose.onNodeWithText(fixture.summary.title).performClick()
        compose.waitUntil(10_000) {
            compose
                .onAllNodesWithTag("inline_video_play_badge", useUnmergedTree = true)
                .fetchSemanticsNodes()
                .size == 2
        }
        compose.onNodeWithContentDescription("second-doc.mp4").assertIsDisplayed()
        compose.onNodeWithContentDescription("Doc walkthrough").performClick()

        compose.waitUntil(10_000) { compose.runOnIdle { players.current?.isPlaying == true } }
        assertEquals(docVideoUrl, compose.runOnIdle { players.current?.currentUriString })

        compose.onNodeWithTag("image_viewer_pager").performTouchInput { swipeLeft() }
        compose.waitUntilExactlyOneExists(hasContentDescription("second-doc.mp4"), 10_000)
        assertNull(compose.runOnIdle { players.current })

        compose.onNodeWithContentDescription("Back to artifact preview").performClick()
        compose.waitUntilExactlyOneExists(hasText("Launch notes"), 10_000)
        assertEquals(0, players.activeCount)
    }

    @Test
    fun videoArtifactLinkCardOpensPausedUntilPlayIsTapped() {
        val players = FakeMediaPlayerRegistry()
        app.mediaPlayerFactory = players.factory()
        val ref = "cardvid001.mp4"
        val videoUrl = app.fixture.server.url("/artifact-bytes/card-video.mp4").toString()

        installChatReplyFixture(
            reply = "Review the recording:\n\n[Launch demo](/artifacts/$ref)",
            extraHandler = { request ->
                when (request.requestUrl?.encodedPath) {
                    "/api/artifact-references/$ref" ->
                        jsonResponse(
                            """{"url":"$videoUrl","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"$videoUrl","filename":"launch-demo.mp4","contentType":"video/mp4","downloadAllowed":true,"target":{"kind":"file","id":"card-vid-1"}}""",
                        )
                    else -> null
                }
            },
        )

        openPersonalChat()
        awaitText("Launch demo")
        compose.onNodeWithText("Launch demo").performClick()
        compose.waitUntilExactlyOneExists(hasContentDescription("Play"), 10_000)
        assertNull(players.current)

        compose.onNodeWithContentDescription("Play").performClick()
        compose.waitUntil(10_000) { compose.runOnIdle { players.current?.isPlaying == true } }
        assertEquals(videoUrl, compose.runOnIdle { players.current?.currentUriString })
    }

    @Test
    fun pagerSwipePausesPlaybackEnforcesSingleActivePlayerAndPreservesPosition() {
        val players = FakeMediaPlayerRegistry()
        app.mediaPlayerFactory = players.factory()
        val ref1 = "vid0000001.mp4"
        val imgRef = "img0000001.png"
        val ref2 = "vid0000002.mp4"
        val url1 = app.fixture.server.url("/artifact-bytes/vid-1.mp4").toString()
        val imgUrl = app.fixture.server.url("/artifact-bytes/mid-img.png").toString()
        val url2 = app.fixture.server.url("/artifact-bytes/vid-2.mp4").toString()

        installChatReplyFixture(
            reply =
                "Gallery:\n\n![First clip](/artifacts/$ref1)\n\n![Middle chart](/artifacts/$imgRef)\n\n" +
                    "| Recording |\n| --- |\n| [Second clip](/artifacts/$ref2) |",
            extraHandler = { request ->
                when (request.requestUrl?.encodedPath) {
                    "/api/artifact-references/$ref1" ->
                        jsonResponse(
                            """{"url":"$url1","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"$url1","filename":"first.mp4","contentType":"video/mp4","downloadAllowed":true,"target":{"kind":"file","id":"vid-1"}}""",
                        )
                    "/api/artifact-references/$imgRef" ->
                        jsonResponse(
                            """{"url":"$imgUrl","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"$imgUrl","filename":"chart.png","contentType":"image/png","previewImageUrl":"$imgUrl","downloadAllowed":true,"target":{"kind":"file","id":"img-1"}}""",
                        )
                    "/api/artifact-references/$ref2" ->
                        jsonResponse(
                            """{"url":"$url2","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"$url2","filename":"second.mp4","contentType":"video/mp4","downloadAllowed":true,"target":{"kind":"file","id":"vid-2"}}""",
                        )
                    "/artifact-bytes/mid-img.png" ->
                        MockResponse()
                            .setHeader("Content-Type", "image/png")
                            .setBody(Buffer().write(testPosterPng()))
                    else -> null
                }
            },
        )

        openPersonalChat()
        compose.waitUntil(10_000) {
            compose
                .onAllNodesWithTag("inline_video_play_badge", useUnmergedTree = true)
                .fetchSemanticsNodes()
                .size == 1
        }
        compose.onNodeWithContentDescription("First clip").performClick()
        compose.waitUntil(10_000) { compose.runOnIdle { players.current?.isPlaying == true } }
        val firstPlayer = checkNotNull(compose.runOnIdle { players.current })
        compose.runOnIdle { firstPlayer.seekTo(4_200L) }

        val pager = compose.onNodeWithTag("image_viewer_pager")
        pager.performTouchInput { swipeLeft() }
        compose.waitUntil(10_000) { compose.runOnIdle { firstPlayer.released } }
        assertEquals(0, players.activeCount)
        assertEquals(1, players.maxActiveCount)

        pager.performTouchInput { swipeLeft() }
        compose.waitUntilExactlyOneExists(hasContentDescription("Play"), 10_000)
        assertEquals(0, players.activeCount)

        compose.onNodeWithContentDescription("Play").performClick()
        compose.waitUntil(10_000) { compose.runOnIdle { players.current?.isPlaying == true } }
        val secondPlayer = checkNotNull(compose.runOnIdle { players.current })
        assertEquals(url2, secondPlayer.currentUriString)
        compose.runOnIdle { secondPlayer.seekTo(2_100L) }
        assertEquals(1, players.maxActiveCount)

        pager.performTouchInput { swipeRight() }
        compose.waitUntil(10_000) { compose.runOnIdle { secondPlayer.released } }
        pager.performTouchInput { swipeRight() }
        compose.waitUntil(10_000) {
            compose.runOnIdle { players.current?.currentUriString == url1 }
        }
        compose.runOnIdle {
            val restored = checkNotNull(players.current)
            assertEquals(4_200L, restored.currentPosition)
            assertTrue(!restored.isPlaying)
        }
        assertEquals(1, players.maxActiveCount)
    }

    @Test
    fun presignedUrlRotationForSameCacheKeyKeepsHealthyPlayerAliveAndPreservesPosition() {
        val players = FakeMediaPlayerRegistry()
        app.mediaPlayerFactory = players.factory()
        val server = app.fixture.server
        val grant = AtomicInteger(1)
        val fixture = installCatalogVideoReferenceFixture {
            server.url("/artifact-bytes/video?X-Amz-Signature=${grant.get()}").toString()
        }

        openCatalogVideo(fixture)
        compose.onNodeWithContentDescription("Play").performClick()
        val original = checkNotNull(compose.runOnIdle { players.current })
        compose.runOnIdle { original.seekTo(3_000L) }

        grant.set(2)
        resumeArtifactRoute()
        compose.waitUntil(10_000) {
            compose.runOnIdle {
                artifactModel
                    .observePreview(fixture.video.id)
                    .value
                    ?.access
                    ?.url
                    ?.queryParameter("X-Amz-Signature") == "2"
            }
        }
        compose.runOnIdle {
            assertSame(original, players.current)
            assertEquals(3_000L, original.currentPosition)
        }
    }

    @Test
    fun http403DuringPlaybackRenewsUrlOncePreservingPositionAndCacheKey() {
        val players = FakeMediaPlayerRegistry(autoReady = false)
        app.mediaPlayerFactory = players.factory()
        val server = app.fixture.server
        val grant = AtomicInteger(0)
        val fixture = installCatalogVideoReferenceFixture {
            val n = grant.incrementAndGet()
            server.url("/artifact-bytes/video?X-Amz-Signature=$n").toString()
        }

        openCatalogVideo(fixture)
        compose.onNodeWithContentDescription("Play").performClick()
        val player = checkNotNull(compose.runOnIdle { players.current })
        compose.runOnIdle {
            player.emitReady(18_000L)
            player.seekTo(5_000L)
        }
        val originalKey = player.currentCacheKey
        assertNotNull(originalKey)
        assertEquals(1, grant.get())

        compose.runOnIdle { player.emitHttpError(403) }
        val renewedUrl = server.url("/artifact-bytes/video?X-Amz-Signature=2").toString()
        compose.waitUntil(10_000) {
            compose.runOnIdle { player.currentUriString == renewedUrl }
        }
        compose.runOnIdle {
            assertEquals(2, grant.get())
            assertEquals(originalKey, player.currentCacheKey)
            assertEquals(5_000L, player.currentPosition)
            assertTrue(player.playWhenReady)
            // A second 403 before reaching STATE_READY must not retry indefinitely.
            player.emitHttpError(403)
        }
        awaitText("Couldn’t load preview")
        assertEquals(2, grant.get())
        assertNull(compose.runOnIdle { players.current })
    }

    @Test
    fun pausingDuringHttp403RenewalKeepsPlayerPausedAfterFreshUrlArrives() {
        val players = FakeMediaPlayerRegistry(autoReady = false)
        app.mediaPlayerFactory = players.factory()
        val server = app.fixture.server
        val grant = AtomicInteger(0)
        val renewalEntered = CountDownLatch(1)
        val releaseRenewal = CountDownLatch(1)
        val fixture = installCatalogVideoReferenceFixture {
            val n = grant.incrementAndGet()
            if (n == 2) {
                renewalEntered.countDown()
                assertTrue(releaseRenewal.await(10, TimeUnit.SECONDS))
            }
            server.url("/artifact-bytes/video?X-Amz-Signature=$n").toString()
        }

        try {
            openCatalogVideo(fixture)
            compose.onNodeWithContentDescription("Play").performClick()
            val player = checkNotNull(compose.runOnIdle { players.current })
            compose.runOnIdle {
                player.emitReady(18_000L)
                player.seekTo(4_000L)
                player.emitHttpError(403)
            }
            compose.waitUntil(10_000) { renewalEntered.count == 0L }
            compose.runOnIdle { player.pause() }
            releaseRenewal.countDown()

            val renewedUrl = server.url("/artifact-bytes/video?X-Amz-Signature=2").toString()
            compose.waitUntil(10_000) {
                compose.runOnIdle { player.currentUriString == renewedUrl }
            }
            compose.runOnIdle {
                assertEquals(2, grant.get())
                assertEquals(4_000L, player.currentPosition)
                assertTrue(!player.playWhenReady)
            }
        } finally {
            releaseRenewal.countDown()
        }
    }

    @Test
    fun http403RenewalRevocationShowsAccessDeniedAndReleasesPlayer() {
        val players = FakeMediaPlayerRegistry()
        app.mediaPlayerFactory = players.factory()
        val server = app.fixture.server
        val revoked = AtomicBoolean(false)
        val fixture = ArtifactApiFixture(app.fixture, includeVideo = true).apply { install() }
        val respond = app.fixture.commandResponse
        val ref = "revoke0001.mp4"
        app.fixture.commandResponse = { request ->
            when (request.requestUrl?.encodedPath) {
                "/api/artifacts/catalog/${fixture.video.id}" -> {
                    val response = respond(request)
                    val body = JSONObject(checkNotNull(response?.getBody()).readUtf8())
                    body.getJSONObject("file").put("url", "/artifacts/$ref")
                    jsonResponse(body.toString())
                }
                "/api/artifact-references/$ref" -> {
                    if (revoked.get()) {
                        MockResponse().setResponseCode(403).setBody("""{"error":"forbidden"}""")
                    } else {
                        val url = server.url("/artifact-bytes/video?X-Amz-Signature=1").toString()
                        jsonResponse(
                            """{"url":"$url","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"$url","filename":"walkthrough.mp4","contentType":"video/mp4","downloadAllowed":true,"target":{"kind":"file","id":"${fixture.video.id}"}}""",
                        )
                    }
                }
                else -> respond(request)
            }
        }

        openCatalogVideo(fixture)
        compose.onNodeWithContentDescription("Play").performClick()
        val player = checkNotNull(compose.runOnIdle { players.current })
        revoked.set(true)
        compose.runOnIdle { player.emitHttpError(403) }

        awaitText("You don’t have access to this artifact")
        assertNull(compose.runOnIdle { players.current })
    }

    @Test
    fun audioHttp403RenewsUrlOnceAndPreservesPosition() {
        val players = FakeMediaPlayerRegistry()
        app.mediaPlayerFactory = players.factory()
        val api = app.fixture
        val server = api.server
        val fixture = ArtifactApiFixture(api).apply { install() }
        val attachment = "launch-audio-403"
        val filename = "Voice brief.mp3"
        api.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(
                historyEventWire(
                    id = "77777777-7777-4777-8777-777777777771",
                    seq = 17,
                    type = "input.prompt",
                    payload =
                        """{"userMessage":{"version":1,"parts":[{"type":"file","fileId":"$attachment","filenameSnapshot":"$filename","contentType":"audio/mpeg"}]}}""",
                ),
                historyEventWire(type = "run.completed", payload = "null"),
            ),
        )
        val grants = AtomicInteger(0)
        val respond = api.commandResponse
        api.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/api/web/file-url") {
                val n = grants.incrementAndGet()
                val playback = server.url("/artifact-bytes/brief.mp3?X-Amz-Signature=$n").toString()
                jsonResponse(
                    """{"url":"$playback","downloadUrl":"$playback","expiresAt":"2099-01-01T00:00:00.000Z","publicUrl":null}""",
                )
            } else respond(request)
        }

        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        compose.onNodeWithText(fixture.sourceTitle).performClick()
        awaitText(filename)
        compose.onNodeWithText(filename).performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_audio_player"), 10_000)

        compose.onNodeWithContentDescription("Play").performClick()
        val player = checkNotNull(compose.runOnIdle { players.current })
        assertTrue(!player.video)
        val cacheKey = player.currentCacheKey
        assertNotNull(cacheKey)
        compose.runOnIdle {
            player.seekTo(2_500L)
            player.emitHttpError(403)
        }
        val renewedUrl = server.url("/artifact-bytes/brief.mp3?X-Amz-Signature=2").toString()
        compose.waitUntil(10_000) { compose.runOnIdle { player.currentUriString == renewedUrl } }
        compose.runOnIdle {
            assertEquals(2, grants.get())
            assertEquals(cacheKey, player.currentCacheKey)
            assertEquals(2_500L, player.currentPosition)
        }
    }

    @Test
    fun staleRotatedUrlStillRenewsOnceAndCompletedPlaybackResetsSavedPosition() {
        val players = FakeMediaPlayerRegistry()
        app.mediaPlayerFactory = players.factory()
        val server = app.fixture.server
        val grant = AtomicInteger(0)
        val fixture = installCatalogVideoReferenceFixture {
            val n = grant.incrementAndGet()
            server.url("/artifact-bytes/video?X-Amz-Signature=$n").toString()
        }

        openCatalogVideo(fixture)
        compose.onNodeWithContentDescription("Play").performClick()
        val player = checkNotNull(compose.runOnIdle { players.current })
        compose.runOnIdle { player.seekTo(6_000L) }
        assertEquals(1, grant.get())

        // Foreground refresh rotates content.url to sig=2 while keeping the healthy player on
        // sig=1.
        resumeArtifactRoute()
        compose.waitUntil(10_000) {
            compose.runOnIdle {
                artifactModel
                    .observePreview(fixture.video.id)
                    .value
                    ?.access
                    ?.url
                    ?.queryParameter("X-Amz-Signature") == "2"
            }
        }
        assertEquals(2, grant.get())

        // First 403 switches to sig=2; if sig=2 also expired, live renewal still fetches sig=3
        // once.
        val sig2 = server.url("/artifact-bytes/video?X-Amz-Signature=2").toString()
        val sig3 = server.url("/artifact-bytes/video?X-Amz-Signature=3").toString()
        compose.runOnIdle { player.emitHttpError(403) }
        compose.waitUntil(10_000) { compose.runOnIdle { player.currentUriString == sig2 } }
        compose.runOnIdle { player.emitHttpError(403) }
        compose.waitUntil(10_000) { compose.runOnIdle { player.currentUriString == sig3 } }
        compose.runOnIdle {
            assertEquals(3, grant.get())
            assertEquals(6_000L, player.currentPosition)
            player.emitEnded()
        }

        // Swiping away after completion and returning starts back at 0ms rather than stuck at EOF.
        val pager = compose.onNodeWithTag("image_viewer_pager")
        pager.performTouchInput { swipeRight() }
        compose.waitUntil(10_000) { compose.runOnIdle { player.released } }
        pager.performTouchInput { swipeLeft() }
        compose.waitUntil(10_000) { compose.runOnIdle { players.current != null } }
        compose.runOnIdle {
            val reopened = checkNotNull(players.current)
            assertEquals(0L, reopened.currentPosition)
            assertTrue(!reopened.isPlaying)
        }
    }

    private fun installChatReplyFixture(
        reply: String,
        extraHandler: (okhttp3.mockwebserver.RecordedRequest) -> MockResponse?,
    ) {
        val fixture = ArtifactApiFixture(app.fixture).apply { install() }
        app.fixture.historyReply = reply
        val base = app.fixture.commandResponse
        app.fixture.commandResponse = { request -> extraHandler(request) ?: base(request) }
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
    }

    private fun openPersonalChat() {
        compose.onNodeWithText("Review release copy and assets").performClick()
    }

    private fun installCatalogVideoReferenceFixture(grantUrl: () -> String): ArtifactApiFixture {
        val fixture = ArtifactApiFixture(app.fixture, includeVideo = true).apply { install() }
        val respond = app.fixture.commandResponse
        val ref = "walk000001.mp4"
        app.fixture.commandResponse = { request ->
            when (request.requestUrl?.encodedPath) {
                "/api/artifacts/catalog/${fixture.video.id}" -> {
                    val response = respond(request)
                    val body = JSONObject(checkNotNull(response?.getBody()).readUtf8())
                    body.getJSONObject("file").put("url", "/artifacts/$ref")
                    jsonResponse(body.toString())
                }
                "/api/artifact-references/$ref" -> {
                    val url = grantUrl()
                    jsonResponse(
                        """{"url":"$url","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"$url","filename":"walkthrough.mp4","contentType":"video/mp4","downloadAllowed":true,"target":{"kind":"file","id":"${fixture.video.id}"}}""",
                    )
                }
                else -> respond(request)
            }
        }
        return fixture
    }

    private fun openCatalogVideo(fixture: ArtifactApiFixture) {
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        openArtifactsHub()
        selectArtifactFilter("Files")
        awaitText(fixture.video.title)
        compose.onNodeWithText(fixture.video.title).performClick()
        compose.waitUntilExactlyOneExists(hasContentDescription("Play"), 10_000)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w1180dp-h1000dp", application = ChatListApplication::class)
internal class ArtifactVideoWidePaneRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    fun widePaneExpandAndCollapsePreservesVideoPlaybackPosition() {
        val players = FakeMediaPlayerRegistry()
        app.mediaPlayerFactory = players.factory()
        val fixture = ArtifactApiFixture(app.fixture, includeVideo = true).apply { install() }

        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        openArtifactsHub()
        selectArtifactFilter("Files")
        awaitText(fixture.video.title)
        compose.onNodeWithText(fixture.video.title).performClick()
        compose.waitUntilExactlyOneExists(hasContentDescription("Play"), 10_000)

        compose.onNodeWithContentDescription("Play").performClick()
        val initial = checkNotNull(compose.runOnIdle { players.current })
        compose.runOnIdle {
            initial.pause()
            initial.seekTo(3_750L)
        }

        compose.onNodeWithContentDescription("Expand preview").performClick()
        compose.waitUntilExactlyOneExists(hasContentDescription("Collapse preview"), 10_000)
        compose.waitUntil(10_000) { compose.runOnIdle { players.current != null } }
        assertEquals(3_750L, compose.runOnIdle { players.current?.currentPosition })
        assertEquals(1, players.maxActiveCount)

        compose.onNodeWithContentDescription("Collapse preview").performClick()
        compose.waitUntilExactlyOneExists(hasContentDescription("Expand preview"), 10_000)
        compose.waitUntil(10_000) { compose.runOnIdle { players.current != null } }
        assertEquals(3_750L, compose.runOnIdle { players.current?.currentPosition })
        assertEquals(1, players.maxActiveCount)
    }

    @Test
    fun widePaneExpandAndCollapsePreservesStandaloneAudioPlaybackPosition() {
        val players = FakeMediaPlayerRegistry()
        app.mediaPlayerFactory = players.factory()
        val api = app.fixture
        val server = api.server
        val fixture = ArtifactApiFixture(api, includeVideo = true).apply { install() }
        val audioUrl = server.url("/artifact-bytes/standalone.mp3").toString()
        val respond = api.commandResponse
        api.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/api/artifacts/catalog/${fixture.video.id}") {
                val response = respond(request)
                val body = JSONObject(checkNotNull(response?.getBody()).readUtf8())
                body
                    .getJSONObject("file")
                    .put("url", audioUrl)
                    .put("filename", "walkthrough.mp3")
                    .put("contentType", "audio/mpeg")
                jsonResponse(body.toString())
            } else respond(request)
        }

        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        openArtifactsHub()
        selectArtifactFilter("Files")
        awaitText(fixture.video.title)
        compose.onNodeWithText(fixture.video.title).performClick()
        compose.runOnIdle { artifactModel.showArtifactVisit(null) }
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_audio_player"), 10_000)
        compose.onNodeWithContentDescription("Play").performClick()
        val initial = checkNotNull(compose.runOnIdle { players.current })
        compose.runOnIdle {
            initial.pause()
            initial.seekTo(4_500L)
        }

        compose.onNodeWithContentDescription("Expand preview").performClick()
        compose.waitUntilExactlyOneExists(hasContentDescription("Collapse preview"), 10_000)
        compose.waitUntil(10_000) { compose.runOnIdle { players.current != null } }
        assertEquals(4_500L, compose.runOnIdle { players.current?.currentPosition })
        assertEquals(1, players.maxActiveCount)

        compose.onNodeWithContentDescription("Collapse preview").performClick()
        compose.waitUntilExactlyOneExists(hasContentDescription("Expand preview"), 10_000)
        compose.waitUntil(10_000) { compose.runOnIdle { players.current != null } }
        assertEquals(4_500L, compose.runOnIdle { players.current?.currentPosition })
        assertEquals(1, players.maxActiveCount)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class ArtifactMediaNarrowLargeFontTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun narrowWindowAt200PercentFontScaleKeepsVideoAndAudioSlidersScrubbable() {
        val app = ApplicationProvider.getApplicationContext<TestOkouApplication>()
        val players = FakeMediaPlayerRegistry(defaultDurationMs = 3_723_000L)
        app.mediaPlayerFactory = players.factory()
        val pauseLabel = app.getString(MediaR.string.artifact_pause)
        val playLabel = app.getString(MediaR.string.artifact_play)
        val sliderLabel = app.getString(MediaR.string.artifact_play_media)
        val item = ArtifactItem("vid-1", "Long walkthrough", ArtifactKind.Video, null)
        val media =
            ArtifactContent.Media(
                url = "https://cdn.example.test/walkthrough.mp4".toHttpUrl(),
                video = true,
            )
        val audioMedia =
            ArtifactContent.Media(
                url = "https://cdn.example.test/briefing.mp3".toHttpUrl(),
                video = false,
            )
        val showAudio = mutableStateOf(false)

        try {
            compose.setContent {
                val lifecycle = remember { TestLifecycleOwner(Lifecycle.State.RESUMED) }
                val baseDensity = LocalDensity.current
                CompositionLocalProvider(
                    LocalLifecycleOwner provides lifecycle,
                    LocalDensity provides Density(baseDensity.density, fontScale = 2.0f),
                ) {
                    MaterialTheme {
                        Box(Modifier.size(320.dp, 640.dp)) {
                            if (!showAudio.value) {
                                VideoViewerPage(
                                    source =
                                        ViewerMediaSource.Artifact(
                                            ArtifactPreviewState(item.id, item, content = media),
                                            model = null,
                                        ),
                                    description = item.title,
                                    modifier = Modifier.size(320.dp, 640.dp),
                                    active = true,
                                    paging = false,
                                    autoPlay = false,
                                    playerOpened = remember { mutableStateOf(false) },
                                    playbackPosition = remember { mutableLongStateOf(0L) },
                                )
                            } else {
                                Column(Modifier.size(320.dp, 640.dp).padding(horizontal = 20.dp)) {
                                    AudioArtifactPreview(
                                        source =
                                            ViewerMediaSource.Artifact(
                                                ArtifactPreviewState(
                                                    item.id,
                                                    item,
                                                    content = audioMedia,
                                                ),
                                                model = null,
                                            ),
                                        active = true,
                                        playerOpened = remember { mutableStateOf(false) },
                                        playbackPosition = remember { mutableLongStateOf(0L) },
                                        onPlaybackFailure = {},
                                    )
                                }
                            }
                        }
                    }
                }
            }

            compose.onNodeWithContentDescription(playLabel).performClick()
            compose.waitUntil(5_000) {
                compose.onAllNodes(hasContentDescription(pauseLabel)).fetchSemanticsNodes().size ==
                    1
            }
            val videoControls =
                compose.onNodeWithTag("artifact_video_controls").getUnclippedBoundsInRoot()
            val videoSlider =
                compose.onNodeWithContentDescription(sliderLabel).getUnclippedBoundsInRoot()
            val videoDuration =
                compose.onNodeWithText("1:02:03", substring = true).getUnclippedBoundsInRoot()
            val pauseTouch =
                compose
                    .onNodeWithContentDescription(pauseLabel)
                    .fetchSemanticsNode()
                    .touchBoundsInRoot
            assertTrue(
                "Expected scrubbable video slider, got $videoSlider",
                videoSlider.width >= 96.dp,
            )
            with(compose.density) {
                assertTrue(pauseTouch.width.toDp() >= 48.dp && pauseTouch.height.toDp() >= 48.dp)
            }
            assertTrue(
                "Expected video time inside controls ($videoDuration vs $videoControls)",
                videoDuration.bottom <= videoControls.bottom + 1.dp &&
                    videoDuration.right <= videoControls.right + 1.dp,
            )

            showAudio.value = true
            compose.onNodeWithContentDescription(playLabel).performClick()
            compose.waitUntil(5_000) {
                compose.onAllNodes(hasContentDescription(pauseLabel)).fetchSemanticsNodes().size ==
                    1
            }
            val audioPlayer =
                compose.onNodeWithTag("artifact_audio_player").getUnclippedBoundsInRoot()
            val audioSlider =
                compose.onNodeWithContentDescription(sliderLabel).getUnclippedBoundsInRoot()
            val audioDuration =
                compose.onNodeWithText("1:02:03", substring = true).getUnclippedBoundsInRoot()
            assertTrue(
                "Expected scrubbable audio slider, got $audioSlider",
                audioSlider.width >= 96.dp,
            )
            assertTrue(
                "Expected audio time inside player ($audioDuration vs $audioPlayer)",
                audioDuration.bottom <= audioPlayer.bottom + 1.dp &&
                    audioDuration.right <= audioPlayer.right + 1.dp,
            )
        } finally {
            app.mediaPlayerFactory = null
        }
    }
}

internal class ChatPendingMediaApplication : ChatListApplication() {
    internal lateinit var directory: File
    internal lateinit var store: ComposerJournalStore
    internal lateinit var videoFile: File
    internal lateinit var audioFile: File
    internal val pending = CountDownLatch(1)
    internal val accept = CountDownLatch(1)
    internal val remoteMediaRequests = AtomicInteger()
    private val identity = WorkspaceIdentity(BuildConfig.API_ORIGIN, "user-a", "session-a", "org-a")

    override fun onCreate() {
        super.onCreate()
        composerService = fixture.service
        directory = Files.createTempDirectory(cacheDir.toPath(), "pending-media-").toFile()
        store = ComposerJournalStore(this, directory)
        journalStore = store
        val attachmentDir = store.attachmentDirectory(identity).apply { mkdirs() }
        val videoKey = UUID.randomUUID().toString()
        val audioKey = UUID.randomUUID().toString()
        videoFile = attachmentDir.resolve(videoKey).apply { writeBytes(ByteArray(256)) }
        audioFile = attachmentDir.resolve(audioKey).apply { writeBytes(ByteArray(128)) }
        runBlocking {
            store
                .persist(
                    identity,
                    ComposerJournal(
                        format = 4,
                        drafts =
                            mapOf(
                                "thread:$CHAT_PERSONAL" to
                                    EditableComposerDraft(
                                        "Attached local media",
                                        dirty = true,
                                        revision = 1,
                                        attachments =
                                            listOf(
                                                DraftChatAttachment(
                                                    key = videoKey,
                                                    filename = "Demo clip.mp4",
                                                    contentType = "video/mp4",
                                                    size = videoFile.length(),
                                                    staged = true,
                                                    reference =
                                                        ChatAttachmentReference(
                                                            "file-local-video-1",
                                                            "Demo clip.mp4",
                                                            "video/mp4",
                                                        ),
                                                ),
                                                DraftChatAttachment(
                                                    key = audioKey,
                                                    filename = "Voice memo.mp3",
                                                    contentType = "audio/mpeg",
                                                    size = audioFile.length(),
                                                    staged = true,
                                                    reference =
                                                        ChatAttachmentReference(
                                                            "file-local-audio-1",
                                                            "Voice memo.mp3",
                                                            "audio/mpeg",
                                                        ),
                                                ),
                                            ),
                                    ),
                            ),
                    ),
                )
                .await()
        }
        val previous = fixture.commandResponse
        fixture.commandResponse = { request ->
            when {
                request.requestUrl?.encodedPath == "/api/web/file-url" -> {
                    remoteMediaRequests.incrementAndGet()
                    MockResponse().setResponseCode(503)
                }
                request.method == "POST" &&
                    request.requestUrl?.encodedPath == "/api/chat/events" -> {
                    val body = Json.parseToJsonElement(request.body.clone().readUtf8()).jsonObject
                    val event = body.getValue("clientEventId").jsonPrimitive.content
                    val message = body.getValue("userMessage")
                    pending.countDown()
                    check(accept.await(10, TimeUnit.SECONDS))
                    fixture.setHistoryEvents(
                        CHAT_PERSONAL,
                        listOf(
                            historyEventWire(
                                event,
                                40,
                                type = "input.prompt",
                                payload = """{"userMessage":$message}""",
                            ),
                            historyEventWire(type = "run.completed", payload = "null"),
                        ),
                    )
                    jsonResponse("""{"threadId":"$CHAT_PERSONAL","createdAt":"$CHAT_DATE"}""")
                        .setResponseCode(201)
                }
                else -> previous(request)
            }
        }
    }

    internal fun closeJournal() {
        runBlocking { store.close() }
        videoFile.delete()
        audioFile.delete()
        check(directory.deleteRecursively())
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h850dp",
    application = ChatPendingMediaApplication::class,
    shadows = [DraftVideoMetadataRetriever::class],
)
internal class ChatPendingMediaPlaybackRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    fun sentLocalVideoAndAudioPlayFromLocalFilesWithoutRemoteMediaBytes() {
        val pendingApp = app as ChatPendingMediaApplication
        val players = FakeMediaPlayerRegistry()
        pendingApp.mediaPlayerFactory = players.factory()
        try {
            app.responseGate.countDown()
            awaitText("Personal chat")
            compose.onNodeWithText("Personal chat").performClick()
            awaitText("Attached local media")
            compose
                .onNodeWithContentDescription(app.getString(R.string.composer_send))
                .performClick()
            waitUntilMainIdle(10_000) { pendingApp.pending.count == 0L }

            val videoTile =
                hasContentDescription("Demo clip.mp4") and
                    hasAnyAncestor(hasTestTag("chat-message-attachments"))
            compose.waitUntilExactlyOneExists(videoTile, 10_000)
            compose
                .onNodeWithTag("chat_attachment_video_play_badge", useUnmergedTree = true)
                .assertIsDisplayed()
            compose.onNodeWithText("Voice memo.mp3").assertIsDisplayed()
            compose.waitForIdle()
            assertEquals(0, pendingApp.remoteMediaRequests.get())

            compose.onNode(videoTile).performClick()
            compose.waitUntil(10_000) { compose.runOnIdle { players.current?.isPlaying == true } }
            val videoPlayer = checkNotNull(compose.runOnIdle { players.current })
            assertTrue(videoPlayer.video)
            assertEquals(
                "file://${pendingApp.videoFile.absolutePath}",
                videoPlayer.currentUriString,
            )
            assertNull(videoPlayer.currentCacheKey)

            compose.onNodeWithTag("image_viewer_pager").performTouchInput { swipeLeft() }
            compose.waitUntilExactlyOneExists(hasTestTag("artifact_audio_player"), 10_000)
            assertTrue(compose.runOnIdle { videoPlayer.released })
            compose.onNodeWithContentDescription("Play").performClick()
            compose.waitUntil(10_000) { compose.runOnIdle { players.current?.isPlaying == true } }
            val audioPlayer = checkNotNull(compose.runOnIdle { players.current })
            assertTrue(!audioPlayer.video)
            assertEquals(
                "file://${pendingApp.audioFile.absolutePath}",
                audioPlayer.currentUriString,
            )
            assertNull(audioPlayer.currentCacheKey)

            pendingApp.accept.countDown()
            compose.waitUntil(10_000) {
                compose.runOnIdle {
                    ready.composer.uiState.value
                        .entry(ComposerTarget(CHAT_PERSONAL))
                        .receipt
                        ?.disposition == TextDisposition.Accepted
                }
            }
        } finally {
            pendingApp.accept.countDown()
            compose.runOnIdle { compose.activity.viewModelStore.clear() }
            pendingApp.closeJournal()
        }
    }
}

private fun testPosterPng(): ByteArray =
    Base64.getDecoder()
        .decode(
            "iVBORw0KGgoAAAANSUhEUgAAAEAAAAAwCAIAAAAuKetIAAAAZElEQVR4nO3PUQkAIBTAwBfMsBaxmyH8OITBAtxm7fN1wwUNaEEDWtCAFjSgBQ1oQQNa0IAWNKAFDWhBA1rQgBY0oAUNaEEDWtCAFjSgBQ1oQQNa0IAWNKAFDWhBA1rQgBY8dgGMXi0e63sIfgAAAABJRU5ErkJggg==",
        )
