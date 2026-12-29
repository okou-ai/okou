package ai.okou.android

import ai.okou.android.chat.*
import ai.okou.android.core.ui.R as UiR
import androidx.compose.ui.test.*
import java.io.File
import java.util.UUID
import java.util.concurrent.*
import java.util.concurrent.atomic.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-rUS-w400dp-h1200dp")
internal class ArtifactVideoViewerRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    fun http403DuringPlaybackRenewsUrlOncePreservingPositionAndCacheKey() {
        val grant = AtomicInteger(0)
        val (players, _, player) =
            playCatalogVideo(autoReady = false) { it.signedVideoUrl(grant.incrementAndGet()) }
        compose.runOnIdle {
            player.emitReady(18_000L)
            player.seekTo(5_000L)
        }
        val originalKey = player.currentCacheKey
        assertNotNull(originalKey)
        assertEquals(1, grant.get())
        clickThrough(tag("artifact_media_speed"), text("1.5x"))
        desc("Mute").performClick()
        compose.runOnIdle { player.emitHttpError(403) }
        awaitRenewed(player, signedVideoUrl(2)) {
            assertEquals(2, grant.get())
            assertEquals(originalKey, currentCacheKey)
            assertEquals(5_000L, currentPosition)
            assertEquals(1.5f, playbackParameters.speed, 0f)
            assertEquals(0f, volume, 0f)
            assertTrue(playWhenReady)
            // A second 403 before reaching STATE_READY must not retry indefinitely.
            emitHttpError(403)
        }
        awaitText("Couldn’t load preview")
        assertEquals(2, grant.get())
        assertNoPlayer(players)
    }

    @Test
    fun pausingDuringHttp403RenewalKeepsPlayerPausedAfterFreshUrlArrives() {
        val grant = AtomicInteger(0)
        val renewalEntered = CountDownLatch(1)
        val releaseRenewal = CountDownLatch(1)
        releaseLatches(releaseRenewal) {
            val (_, _, player) =
                playCatalogVideo(autoReady = false) { server ->
                    val n = grant.incrementAndGet()
                    if (n == 2) {
                        renewalEntered.countDown()
                        assertTrue(releaseRenewal.await(10, TimeUnit.SECONDS))
                    }
                    server.signedVideoUrl(n)
                }
            compose.runOnIdle {
                player.emitReady(18_000L)
                player.seekTo(4_000L)
                player.emitHttpError(403)
            }
            compose.waitUntil(10_000) { renewalEntered.count == 0L }
            compose.runOnIdle { player.pause() }
            releaseRenewal.countDown()
            awaitRenewed(player, signedVideoUrl(2)) {
                assertEquals(2, grant.get())
                assertEquals(4_000L, currentPosition)
                assertTrue(!playWhenReady)
            }
        }
    }

    @Test
    fun http403RenewalRevocationShowsAccessDeniedAndReleasesPlayer() {
        val revoked = AtomicBoolean(false)
        val (players, _, player) =
            playCatalogVideoRef(ref = "revoke0001.mp4") { server, id ->
                if (revoked.get()) {
                    MockResponse().setResponseCode(403).setBody("""{"error":"forbidden"}""")
                } else referenceJson(server.signedVideoUrl(1), "walkthrough.mp4", id)
            }
        revoked.set(true)
        compose.runOnIdle { player.emitHttpError(403) }
        awaitText("You don’t have access to this artifact")
        assertNoPlayer(players)
    }

    @Test
    fun audioHttp403RenewsUrlOnceAndPreservesPosition() {
        val players = registerPlayers()
        val api = app.fixture
        val server = api.server
        val fixture = ArtifactApiFixture(api).apply { install() }
        val filename = "Voice brief.mp3"
        val prompt =
            """{"userMessage":{"version":1,"parts":[{"type":"file","fileId":"launch-audio-403","filenameSnapshot":"$filename","contentType":"audio/mpeg"}]}}"""
        val input = promptPayloadWire("77777777-7777-4777-8777-777777777771", 17, prompt)
        api.setChatHistory(input, completedEventWire())
        val grants = AtomicInteger(0)
        interceptCommands { request, respond ->
            if (request.requestUrl?.encodedPath == "/api/web/file-url") {
                val url =
                    server
                        .url(
                            "/artifact-bytes/brief.mp3?X-Amz-Signature=${grants.incrementAndGet()}",
                        )
                        .toString()
                """{"url":"$url","downloadUrl":"$url","expiresAt":"2099-01-01T00:00:00.000Z","publicUrl":null}"""
                    .toJsonResponse()
            } else respond(request)
        }
        app.responseGate.countDown()
        clickAfter(fixture.sourceTitle)
        clickAfter(filename)
        waitExists(hasTestTag("artifact_audio_player"))
        val player = clickPlay(players)
        assertTrue(!player.video)
        val cacheKey = player.currentCacheKey
        assertNotNull(cacheKey)
        compose.runOnIdle {
            player.seekTo(2_500L)
            player.emitHttpError(403)
        }
        awaitRenewed(player, server.url("/artifact-bytes/brief.mp3?X-Amz-Signature=2").toString()) {
            assertEquals(2, grants.get())
            assertEquals(cacheKey, currentCacheKey)
            assertEquals(2_500L, currentPosition)
        }
    }

    @Test
    fun staleRotatedUrlStillRenewsOnceAndCompletedPlaybackResetsSavedPosition() {
        val grant = AtomicInteger(0)
        val (players, fixture, player) =
            playCatalogVideo { it.signedVideoUrl(grant.incrementAndGet()) }
        compose.runOnIdle { player.seekTo(6_000L) }
        assertEquals(1, grant.get())
        // Foreground refresh rotates content.url to sig=2 while keeping the healthy player on
        // sig=1.
        resumeArtifactRoute()
        awaitVideoSignature(fixture.video.id, "2")
        assertEquals(2, grant.get())
        // First 403 switches to sig=2; if sig=2 also expired, live renewal still fetches sig=3
        // once.
        for (sig in listOf(2, 3)) {
            val targetUrl = signedVideoUrl(sig)
            compose.runOnIdle { player.emitHttpError(403) }
            waitIdle("player switches to sig=$sig ($targetUrl)") {
                player.currentUriString == targetUrl
            }
        }
        compose.runOnIdle {
            assertEquals(3, grant.get())
            assertEquals(6_000L, player.currentPosition)
            player.emitEnded()
        }
        // Swiping away after completion and returning starts back at 0ms rather than stuck at EOF.
        swipePager(left = false, awaitReleased = player)
        swipePager(left = true)
        waitIdle { players.current != null }
        assertPausedAt(players, 0L)
    }

    private fun signedVideoUrl(sig: Int) = app.fixture.server.signedVideoUrl(sig)

    private fun MockWebServer.signedVideoUrl(sig: Int) =
        url("/artifact-bytes/video?X-Amz-Signature=$sig").toString()

    private fun playCatalogVideo(autoReady: Boolean = true, grantUrl: (MockWebServer) -> String) =
        playCatalogVideoRef(autoReady = autoReady) { server, id ->
            referenceJson(grantUrl(server), "walkthrough.mp4", id)
        }

    private fun playCatalogVideoRef(
        autoReady: Boolean = true,
        ref: String = "walk000001.mp4",
        onReference: (MockWebServer, String) -> MockResponse,
    ): Triple<FakeMediaPlayerRegistry, ArtifactApiFixture, FakeMediaPlayer> {
        val players = registerPlayers(autoReady)
        val server = app.fixture.server
        val fixture = ArtifactApiFixture(app.fixture, includeVideo = true).apply { install() }
        interceptCommands { request, respond ->
            when (request.requestUrl?.encodedPath) {
                "/api/artifacts/catalog/${fixture.video.id}" -> {
                    val body = JSONObject(checkNotNull(respond(request)?.getBody()).readUtf8())
                    body.getJSONObject("file").put("url", "/artifacts/$ref")
                    body.toString().toJsonResponse()
                }
                "/api/artifact-references/$ref" -> onReference(server, fixture.video.id)
                else -> respond(request)
            }
        }
        openCatalogVideo(fixture)
        return Triple(players, fixture, clickPlay(players))
    }

    private fun awaitVideoSignature(id: String, signature: String) = waitIdle {
        artifactModel.observePreview(id).value?.access?.url?.queryParameter("X-Amz-Signature") ==
            signature
    }

    @Test
    @Config(
        qualifiers = "en-rUS-w400dp-h850dp",
        application = ChatPendingMediaApplication::class,
        shadows = [DraftVideoMetadataRetriever::class],
    )
    fun sentLocalVideoAndAudioPlayFromLocalFilesWithoutRemoteMediaBytes() =
        withPendingAttachmentApp<ChatPendingMediaApplication> { pendingApp ->
            val players = registerPlayers()
            fun assertLocalPlayer(expectedVideo: Boolean, file: File): FakeMediaPlayer =
                awaitPlaying(players).also { player ->
                    assertEquals(expectedVideo, player.video)
                    assertEquals("file://${file.absolutePath}", player.currentUriString)
                    assertNull(player.currentCacheKey)
                }
            app.responseGate.countDown()
            clickAfter("Personal chat")
            awaitText("Attached local media")
            desc(app.getString(UiR.string.composer_send)).performClick()
            waitMainIdle(10_000) { pendingApp.pending.count == 0L }
            val videoTile =
                hasContentDescription("Demo clip.mp4") and inTag("chat-message-attachments")
            waitExists(videoTile)
            assertDisplayed(node(videoTile), text("Voice memo.mp3"))
            compose.expectAfterIdle { assertEquals(0, pendingApp.remoteMediaRequests.get()) }
            node(videoTile).performClick()
            val videoPlayer = assertLocalPlayer(expectedVideo = true, pendingApp.videoFile)
            swipePager(left = true)
            waitExists(hasTestTag("artifact_audio_player"))
            assertTrue(compose.runOnIdle { videoPlayer.released })
            desc("Play").performClick()
            assertLocalPlayer(expectedVideo = false, pendingApp.audioFile)
            pendingApp.accept.countDown()
            waitIdle {
                ready.composer.uiState.value
                    .entry(ComposerTarget(CHAT_PERSONAL))
                    .receipt
                    ?.disposition == TextDisposition.Accepted
            }
        }
}

class ChatPendingMediaApplication : PendingChatAttachmentApplication("pending-media-") {
    internal lateinit var videoFile: File

    internal lateinit var audioFile: File

    internal val remoteMediaRequests = AtomicInteger()

    override fun seedPendingAttachments() {
        val attachmentDir = store.attachmentDirectory(identity).apply { mkdirs() }
        val videoKey = UUID.randomUUID().toString()
        val audioKey = UUID.randomUUID().toString()
        videoFile = attachmentDir.resolve(videoKey).apply { writeBytes(ByteArray(256)) }
        audioFile = attachmentDir.resolve(audioKey).apply { writeBytes(ByteArray(128)) }
        fun staged(key: String, id: String, name: String, type: String, file: File) =
            DraftChatAttachment(
                key,
                name,
                type,
                file.length(),
                staged = true,
                reference = ChatAttachmentReference(id, name, type),
            )
        val attachments =
            listOf(
                staged(videoKey, "file-local-video-1", "Demo clip.mp4", "video/mp4", videoFile),
                staged(audioKey, "file-local-audio-1", "Voice memo.mp3", "audio/mpeg", audioFile),
            )
        val draft =
            EditableComposerDraft(
                "Attached local media",
                dirty = true,
                revision = 1,
                attachments = attachments,
            )
        val journal = ComposerJournal(format = 4, drafts = mapOf("thread:$CHAT_PERSONAL" to draft))
        runBlocking { store.persist(identity, journal).await() }
    }

    override fun handleExtraCommand(request: RecordedRequest): MockResponse? =
        if (request.requestUrl?.encodedPath == "/api/web/file-url")
            MockResponse().setResponseCode(503).also { remoteMediaRequests.incrementAndGet() }
        else null

    override fun deleteStagedFiles() {
        videoFile.delete()
        audioFile.delete()
    }
}

private fun ArtifactCatalogRootTestFixture.awaitRenewed(
    player: FakeMediaPlayer,
    url: String,
    block: FakeMediaPlayer.() -> Unit,
) {
    waitIdle { player.currentUriString == url }
    compose.runOnIdle { player.block() }
}

private fun ArtifactCatalogRootTestFixture.assertNoPlayer(players: FakeMediaPlayerRegistry) =
    assertNull(compose.runOnIdle { players.current })

private fun ArtifactCatalogRootTestFixture.awaitPlaying(
    players: FakeMediaPlayerRegistry,
): FakeMediaPlayer {
    waitIdle { players.current?.isPlaying == true }
    return checkNotNull(compose.runOnIdle { players.current })
}

private fun ArtifactCatalogRootTestFixture.clickPlay(players: FakeMediaPlayerRegistry) =
    desc("Play").performClick().let { checkNotNull(compose.runOnIdle { players.current }) }

private fun ArtifactCatalogRootTestFixture.swipePager(
    left: Boolean,
    awaitReleased: FakeMediaPlayer? = null,
) {
    tag("image_viewer_pager").performTouchInput { if (left) swipeLeft() else swipeRight() }
    if (awaitReleased != null) waitIdle { awaitReleased.released }
}

private fun ArtifactCatalogRootTestFixture.assertPausedAt(
    players: FakeMediaPlayerRegistry,
    positionMs: Long,
) = compose.runOnIdle {
    val player = checkNotNull(players.current)
    assertEquals(positionMs, player.currentPosition)
    assertTrue(!player.isPlaying)
}
