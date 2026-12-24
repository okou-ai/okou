package ai.okou.android

import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.ChatAttachmentReference
import ai.okou.android.chat.ComposerJournal
import ai.okou.android.chat.ComposerJournalStore
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.DraftChatAttachment
import ai.okou.android.chat.EditableComposerDraft
import ai.okou.android.chat.TextDisposition
import ai.okou.android.core.ui.R as UiR
import androidx.activity.ComponentDialog
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.lifecycle.Lifecycle
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@Config(qualifiers = "en-rUS-w400dp-h1200dp")
internal class ArtifactVideoViewerRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    fun inlineExtensionlessVideoTileShowsPosterWithoutDownloadingVideoAndAutoPlaysOnTap() {
        val players = registerPlayers()
        val videoDownloads = AtomicInteger()
        val ref = "0123456789ab4def8123456789abcdef"
        val posterUrl = serverUrl("/artifact-bytes/video-poster.png")
        val videoUrl = serverUrl("/artifact-bytes/demo-video?X-Amz-Signature=1")
        openChatReply("Watch the walkthrough:\n\n![Demo walkthrough](/artifacts/$ref)") {
            when (it.requestUrl?.encodedPath) {
                "/api/artifact-references/$ref" ->
                    referenceJson(videoUrl, "demo.mp4", "vid-inline-1", previewImageUrl = posterUrl)
                "/artifact-bytes/video-poster.png" -> posterResponse()
                "/artifact-bytes/demo-video" -> countedVideoBytes(videoDownloads)
                else -> null
            }
        }
        waitExists(hasTestTag("inline_video_play_badge"), useUnmergedTree = true)
        unmergedText("No thumbnail").assertDoesNotExist()
        assertEquals(0, videoDownloads.get())
        assertNull(players.current)
        desc("Demo walkthrough").performClick()
        val player = awaitPlaying(players)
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
        val players = registerPlayers()
        val ref = "fedcba98765442108edcba9876543210"
        val privateVideoUrl = serverUrl("/artifact-bytes/no-poster.mp4")
        val externalVideoUrl = "https://cdn.example.test/demos/launch.mp4"
        val videoDownloads = AtomicInteger()
        openChatReply(
            "Two clips:\n\n![Clip without poster](/artifacts/$ref)\n\n![External demo]($externalVideoUrl)",
        ) {
            when (it.requestUrl?.encodedPath) {
                "/api/artifact-references/$ref" ->
                    referenceJson(privateVideoUrl, "clip.mp4", "vid-no-poster")
                "/artifact-bytes/no-poster.mp4" -> countedVideoBytes(videoDownloads)
                else -> null
            }
        }
        awaitPosterlessVideos(2)
        unmergedText("No thumbnail").assertDoesNotExist()
        assertEquals(0, videoDownloads.get())
        desc("Clip without poster").performClick()
        val firstPlayer = awaitPlaying(players)
        assertEquals(privateVideoUrl, firstPlayer.currentUriString)
        swipePager(left = true, awaitReleased = firstPlayer)
        waitExists(hasContentDescription("Play"))
        assertNoPlayer(players)
        assertEquals(1, players.maxActiveCount)
        desc("Play").performClick()
        val secondPlayer = awaitPlaying(players)
        assertEquals(externalVideoUrl, secondPlayer.currentUriString)
        assertNotNull(secondPlayer.currentCacheKey)
        assertEquals(1, players.maxActiveCount)
    }

    @Test
    fun markdownDocumentInlineVideoOpensVideoViewerAndAutoPlays() {
        val players = registerPlayers()
        val ref = "docvid0001.mp4"
        val secondRef = "docvid0002"
        val docVideoUrl = serverUrl("/artifact-bytes/doc-video.mp4")
        val secondVideoUrl = serverUrl("/artifact-bytes/doc-video-2.mp4")
        val posterUrl = serverUrl("/artifact-bytes/image")
        val fixture = ArtifactApiFixture(app.fixture).apply { install() }
        val body =
            "Launch notes\n\n![Doc walkthrough](/artifacts/$ref)\n\n![](/artifacts/$secondRef)"
        interceptCommands { request, base ->
            when (request.requestUrl?.encodedPath) {
                "/artifact-bytes/summary" -> MockResponse().setBody(body)
                "/api/artifact-references/$ref" ->
                    referenceJson(docVideoUrl, "doc.mp4", "doc-vid-1")
                "/api/artifact-references/$secondRef" ->
                    referenceJson(
                        secondVideoUrl,
                        "second-doc.mp4",
                        "doc-vid-2",
                        previewImageUrl = posterUrl,
                    )
                else -> base(request)
            }
        }
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        openArtifactsHub()
        clickAfter(fixture.summary.title)
        awaitPosterlessVideos(1)
        waitExists(hasTestTag("inline_video_play_badge"), useUnmergedTree = true)
        desc("second-doc.mp4").assertIsDisplayed()
        desc("Doc walkthrough").performClick()
        assertEquals(docVideoUrl, awaitPlaying(players).currentUriString)
        swipePager(left = true)
        waitExists(hasContentDescription("second-doc.mp4"))
        assertNoPlayer(players)
        desc("Back to artifact preview").performClick()
        waitExists(hasText("Launch notes"))
        assertEquals(0, players.activeCount)
    }

    @Test
    fun videoArtifactLinkCardOpensPausedUntilPlayIsTapped() {
        val players = registerPlayers()
        val ref = "cardvid001.mp4"
        val videoUrl = serverUrl("/artifact-bytes/card-video.mp4")
        openChatReply("Review the recording:\n\n[Launch demo](/artifacts/$ref)") {
            if (it.requestUrl?.encodedPath == "/api/artifact-references/$ref")
                referenceJson(videoUrl, "launch-demo.mp4", "card-vid-1")
            else null
        }
        val card = hasContentDescription("Preview Launch demo")
        waitExists(card)
        node(card).performClick()
        waitExists(hasContentDescription("Play"))
        assertNull(players.current)
        desc("Play").performClick()
        assertEquals(videoUrl, awaitPlaying(players).currentUriString)
    }

    @Test
    fun pagerSwipePausesPlaybackEnforcesSingleActivePlayerAndPreservesPosition() {
        val players = registerPlayers()
        val ref1 = "vid0000001.mp4"
        val imgRef = "img0000001.png"
        val ref2 = "vid0000002.mp4"
        val url1 = serverUrl("/artifact-bytes/vid-1.mp4")
        val imgUrl = serverUrl("/artifact-bytes/mid-img.png")
        val url2 = serverUrl("/artifact-bytes/vid-2.mp4")
        openChatReply(
            "Gallery:\n\n![First clip](/artifacts/$ref1)\n\n![Middle chart](/artifacts/$imgRef)\n\n" +
                "| Recording |\n| --- |\n| [Second clip](/artifacts/$ref2) |",
        ) {
            when (it.requestUrl?.encodedPath) {
                "/api/artifact-references/$ref1" -> referenceJson(url1, "first.mp4", "vid-1")
                "/api/artifact-references/$imgRef" ->
                    referenceJson(imgUrl, "chart.png", "img-1", "image/png", imgUrl)
                "/api/artifact-references/$ref2" -> referenceJson(url2, "second.mp4", "vid-2")
                "/artifact-bytes/mid-img.png" -> posterResponse()
                else -> null
            }
        }
        // The clip and the chart, neither of which has a thumbnail of its own.
        awaitPosterlessVideos(2)
        desc("First clip").performClick()
        val firstPlayer = awaitPlaying(players)
        compose.runOnIdle { firstPlayer.seekTo(4_200L) }
        swipePager(left = true, awaitReleased = firstPlayer)
        assertEquals(0, players.activeCount)
        assertEquals(1, players.maxActiveCount)
        swipePager(left = true)
        waitExists(hasContentDescription("Play"))
        assertEquals(0, players.activeCount)
        desc("Play").performClick()
        val secondPlayer = awaitPlaying(players)
        assertEquals(url2, secondPlayer.currentUriString)
        compose.runOnIdle { secondPlayer.seekTo(2_100L) }
        assertEquals(1, players.maxActiveCount)
        swipePager(left = false, awaitReleased = secondPlayer)
        swipePager(left = false)
        waitIdle { players.current?.currentUriString == url1 }
        assertPausedAt(players, 4_200L)
        assertEquals(1, players.maxActiveCount)
    }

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
        compose.runOnIdle { player.emitHttpError(403) }
        awaitRenewed(player, signedVideoUrl(2)) {
            assertEquals(2, grant.get())
            assertEquals(originalKey, currentCacheKey)
            assertEquals(5_000L, currentPosition)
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
        val input =
            historyEventWire(
                "77777777-7777-4777-8777-777777777771",
                17,
                type = "input.prompt",
                payload = prompt,
            )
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
                jsonResponse(
                    """{"url":"$url","downloadUrl":"$url","expiresAt":"2099-01-01T00:00:00.000Z","publicUrl":null}""",
                )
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

    private fun countedVideoBytes(counter: AtomicInteger): MockResponse {
        counter.incrementAndGet()
        return MockResponse().setBody("video-bytes")
    }

    private fun openChatReply(reply: String, extraHandler: (RecordedRequest) -> MockResponse?) {
        val fixture = ArtifactApiFixture(app.fixture).apply { install() }
        app.fixture.historyReply = reply
        interceptCommands { request, base -> extraHandler(request) ?: base(request) }
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        text("Review release copy and assets").performClick()
    }

    private fun playCatalogVideo(
        autoReady: Boolean = true,
        grantUrl: (MockWebServer) -> String,
    ) =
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
                    jsonResponse(body.toString())
                }
                "/api/artifact-references/$ref" -> onReference(server, fixture.video.id)
                else -> respond(request)
            }
        }
        openCatalogVideo(fixture)
        return Triple(players, fixture, clickPlay(players))
    }

    @Test
    fun previewOnlyVideoKeepsCanvasClearAndReportsPreviewOnlyInDetails() {
        playCatalogVideoRef { server, id ->
            val videoUrl = server.signedVideoUrl(1)
            jsonResponse(
                """{"artifactId":"$id","url":"$videoUrl","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"$videoUrl","filename":"walkthrough.mp4","contentType":"video/mp4","downloadAllowed":false,"target":{"kind":"file","id":"$id"}}""",
            )
        }
        text("Preview only").assertDoesNotExist()
        desc("Share file").assertDoesNotExist()
        desc("More actions").performClick()
        awaitText("Details")
        assertMissing("Open with", "Save file")
        text("Details").performClick()
        awaitText("Access")
        awaitText("Preview only")
        compose.runOnIdle {
            val sheet = checkNotNull(ShadowDialog.getLatestDialog())
            (sheet as ComponentDialog).onBackPressedDispatcher.onBackPressed()
        }
        waitGone(hasText("Preview only"))
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h1000dp")
    fun widePaneExpandAndCollapsePreservesVideoPlaybackPosition() =
        verifyExpandCollapse(3_750L, audio = false)

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h1000dp")
    fun widePaneExpandAndCollapsePreservesStandaloneAudioPlaybackPosition() =
        verifyExpandCollapse(4_500L, audio = true)

    private fun awaitVideoSignature(id: String, signature: String) = waitIdle {
        artifactModel.observePreview(id).value?.access?.url?.queryParameter("X-Amz-Signature") ==
            signature
    }

    private fun verifyExpandCollapse(positionMs: Long, audio: Boolean) {
        val players = registerPlayers()
        val fixture = ArtifactApiFixture(app.fixture, includeVideo = true).apply { install() }
        if (audio) {
            val audioUrl = serverUrl("/artifact-bytes/standalone.mp3")
            interceptCommands { request, respond ->
                if (
                    request.requestUrl?.encodedPath == "/api/artifacts/catalog/${fixture.video.id}"
                ) {
                    val body = JSONObject(checkNotNull(respond(request)?.getBody()).readUtf8())
                    body
                        .getJSONObject("file")
                        .put("url", audioUrl)
                        .put("filename", "walkthrough.mp3")
                        .put("contentType", "audio/mpeg")
                    jsonResponse(body.toString())
                } else respond(request)
            }
        }
        openCatalogVideo(fixture, awaitPlay = !audio)
        if (audio) {
            compose.runOnIdle { artifactModel.showArtifactVisit(null) }
            waitExists(hasTestTag("artifact_audio_player"))
        }
        val initial = clickPlay(players)
        compose.runOnIdle {
            initial.pause()
            initial.seekTo(positionMs)
        }
        listOf("Expand preview" to "Collapse preview", "Collapse preview" to "Expand preview")
            .forEach { (action, next) ->
                desc(action).performClick()
                waitExists(hasContentDescription(next))
                waitIdle("player ready after $action") { players.current != null }
                assertEquals(
                    "position after $action",
                    positionMs,
                    compose.runOnIdle { players.current?.currentPosition },
                )
                assertEquals("maxActiveCount after $action", 1, players.maxActiveCount)
            }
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
            node(videoTile).assertIsDisplayed()
            text("Voice memo.mp3").assertIsDisplayed()
            compose.waitForIdle()
            assertEquals(0, pendingApp.remoteMediaRequests.get())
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

abstract class PendingChatAttachmentApplication(private val tempPrefix: String) :
    ChatListApplication() {
    protected lateinit var directory: File
    protected lateinit var store: ComposerJournalStore
    internal val pending = CountDownLatch(1)
    internal val accept = CountDownLatch(1)
    protected val identity =
        WorkspaceIdentity(BuildConfig.API_ORIGIN, "user-a", "session-a", "org-a")

    protected abstract fun seedPendingAttachments()

    protected open fun handleExtraCommand(request: RecordedRequest): MockResponse? = null

    protected open fun buildAcceptedHistory(event: String, message: JsonElement): List<String> =
        listOf(
            historyEventWire(
                event,
                40,
                type = "input.prompt",
                payload = """{"userMessage":$message}""",
            ),
            completedEventWire(),
        )

    protected open fun deleteStagedFiles() = Unit

    override fun onCreate() {
        super.onCreate()
        composerService = fixture.service
        directory = Files.createTempDirectory(cacheDir.toPath(), tempPrefix).toFile()
        store = ComposerJournalStore(this, directory)
        journalStore = store
        seedPendingAttachments()
        val previous = fixture.commandResponse
        fixture.commandResponse = { request ->
            handleExtraCommand(request)
                ?: if (
                    request.method == "POST" &&
                        request.requestUrl?.encodedPath == "/api/chat/events"
                ) {
                    val body = Json.parseToJsonElement(request.body.clone().readUtf8()).jsonObject
                    val event = body.getValue("clientEventId").jsonPrimitive.content
                    val message = body.getValue("userMessage")
                    pending.countDown()
                    check(accept.await(10, TimeUnit.SECONDS))
                    fixture.setHistoryEvents(CHAT_PERSONAL, buildAcceptedHistory(event, message))
                    jsonResponse("""{"threadId":"$CHAT_PERSONAL","createdAt":"$CHAT_DATE"}""")
                        .setResponseCode(201)
                } else {
                    previous(request)
                }
        }
    }

    internal fun closeJournal() {
        runBlocking { store.close() }
        deleteStagedFiles()
        check(directory.deleteRecursively())
    }
}

internal inline fun <reified A : PendingChatAttachmentApplication> ArtifactCatalogRootTestFixture
    .withPendingAttachmentApp(vararg extraLatches: CountDownLatch, noinline block: (A) -> Unit) {
    val pendingApp = app as A
    runWithCleanups(
        { pendingApp.accept.countDown() },
        { extraLatches.forEach(CountDownLatch::countDown) },
        { compose.runOnIdle { compose.activity.viewModelStore.clear() } },
        { pendingApp.closeJournal() },
    ) {
        block(pendingApp)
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
        if (request.requestUrl?.encodedPath == "/api/web/file-url") {
            MockResponse().setResponseCode(503).also { remoteMediaRequests.incrementAndGet() }
        } else {
            null
        }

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

/** A video without a poster shows the video glyph; the play mark lies over a picture only. */
private fun ArtifactCatalogRootTestFixture.awaitPosterlessVideos(count: Int) =
    compose.waitUntil(10_000) {
        nodeCount(hasTestTag("inline_image_placeholder"), useUnmergedTree = true) == count
    }

private fun ArtifactCatalogRootTestFixture.assertPausedAt(
    players: FakeMediaPlayerRegistry,
    positionMs: Long,
) = compose.runOnIdle {
    val player = checkNotNull(players.current)
    assertEquals(positionMs, player.currentPosition)
    assertTrue(!player.isPlaying)
}

private fun ArtifactCatalogRootTestFixture.openCatalogVideo(
    fixture: ArtifactApiFixture,
    awaitPlay: Boolean = true,
) {
    app.responseGate.countDown()
    awaitText(fixture.sourceTitle)
    openArtifactsHub()
    selectArtifactFilter("Files")
    clickAfter(fixture.video.title)
    if (awaitPlay) waitExists(hasContentDescription("Play"))
}
