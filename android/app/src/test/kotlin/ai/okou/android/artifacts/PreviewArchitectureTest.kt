package ai.okou.android.artifacts

import ai.okou.android.ArtifactApiFixture
import ai.okou.android.ChatListApiFixture
import ai.okou.android.ContentReadFeedbackDelayMillis
import ai.okou.android.FakeMediaPlayerRegistry
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.chat.ChatAttachmentReference
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.jsonResponse
import ai.okou.android.markContentReadStart
import ai.okou.android.state.ArtifactPageState
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.testing.TestLifecycleOwner
import com.github.panpf.zoomimage.compose.rememberZoomState
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    application = TestOkouApplication::class,
    qualifiers = "en-rUS-w412dp-h892dp-mdpi",
)
class PreviewArchitectureTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun previewTargetParsesChatAttachmentsExternalMediaMessageLinksAndArtifacts() {
        val imageRef = ChatAttachmentReference("att/1", "team photo (final).png", "image/png")
        val imageTarget = parsePreviewTarget(imageRef.attachmentPreviewId())
        assertTrue(imageTarget is PreviewTarget.ChatAttachment)
        assertEquals(imageRef, (imageTarget as PreviewTarget.ChatAttachment).attachment)
        assertEquals(ArtifactKind.Image, imageTarget.directKind)
        assertFalse(imageTarget.isVideo)
        assertTrue(imageTarget.isVisualChatAttachment)
        assertEquals(imageRef.attachmentPreviewId(), imageTarget.inlineRevokeSource)

        val videoRef = ChatAttachmentReference("att-2", "clip.mp4", "video/mp4")
        val videoTarget = parsePreviewTarget(videoRef.attachmentPreviewId())
        assertEquals(ArtifactKind.Video, videoTarget.directKind)
        assertTrue(videoTarget.isVideo)
        assertTrue(videoTarget.isVisualChatAttachment)

        val pdfRef = ChatAttachmentReference("att-3", "spec.pdf", "application/pdf")
        val pdfTarget = parsePreviewTarget(pdfRef.attachmentPreviewId())
        assertEquals(ArtifactKind.Pdf, pdfTarget.directKind)
        assertFalse(pdfTarget.isVideo)
        assertFalse(pdfTarget.isVisualChatAttachment)

        val externalPhotoId = externalMediaPreviewId("https://cdn.example.test/photo.jpg")
        val externalPhoto = parsePreviewTarget(externalPhotoId)
        assertTrue(externalPhoto is PreviewTarget.ExternalMedia)
        assertFalse(externalPhoto.isVideo)
        assertEquals(ArtifactKind.Image, externalPhoto.directKind)
        assertEquals(externalPhotoId, externalPhoto.inlineRevokeSource)

        val externalClipId = externalMediaPreviewId("https://cdn.example.test/demo.mp4".toHttpUrl())
        val externalClip = parsePreviewTarget(externalClipId)
        assertTrue(externalClip is PreviewTarget.ExternalMedia)
        assertTrue(externalClip.isVideo)
        assertEquals(ArtifactKind.Video, externalClip.directKind)

        val publishedLink = "https://a.okou.io/abc1234567.png"
        val messageTarget = parsePreviewTarget(publishedLink)
        assertTrue(messageTarget is PreviewTarget.MessageLink)
        assertNull(messageTarget.directKind)
        assertFalse(messageTarget.isVideo)
        assertEquals(externalMediaPreviewId(publishedLink), messageTarget.inlineRevokeSource)

        val publishedVideoLink = "https://a.okou.io/abc1234567.mp4"
        val messageVideoTarget = parsePreviewTarget(publishedVideoLink)
        assertTrue(messageVideoTarget is PreviewTarget.MessageLink)
        assertNull(messageVideoTarget.directKind)
        assertTrue(messageVideoTarget.isVideo)

        val artifactId = "10000000-1000-4000-8000-000000000001"
        val artifactTarget = parsePreviewTarget(artifactId)
        assertEquals(PreviewTarget.Artifact(artifactId), artifactTarget)
        assertNull(artifactTarget.directKind)
        assertFalse(artifactTarget.isVideo)
        assertNull(artifactTarget.inlineRevokeSource)
    }

    @Test
    fun rememberReadableFileStateResolvesOffMainThreadAcrossLifecycles() {
        val existing = temporary.newFile("ready.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val missing = File(temporary.root, "missing.png")
        val fileState = mutableStateOf<File?>(null)
        val interactive = mutableStateOf(false)
        val lifecycle = TestLifecycleOwner(Lifecycle.State.STARTED)
        var observed: LocalFileState? = LocalFileState.Unavailable
        compose.setContent {
            CompositionLocalProvider(
                LocalDestinationInteractive provides interactive.value,
                LocalLifecycleOwner provides lifecycle,
            ) {
                OkouTheme(dark = false) { observed = rememberReadableFileState(fileState.value) }
            }
        }
        compose.waitForIdle()
        assertNull(observed)

        // Neighbor pages and STARTED windows still resolve local readability off-main-thread.
        compose.runOnIdle { fileState.value = existing }
        compose.waitUntil(5_000) {
            compose.runOnIdle { observed == LocalFileState.Ready(existing) }
        }

        compose.runOnIdle {
            interactive.value = true
            lifecycle.currentState = Lifecycle.State.RESUMED
            fileState.value = missing
        }
        compose.waitUntil(5_000) { compose.runOnIdle { observed == LocalFileState.Unavailable } }
    }

    @Test
    fun copyLocalFileToOutputHandlesSuccessSecurityAndProviderExceptions() = runBlocking {
        val payload = byteArrayOf(7, 8, 9)
        val existing = temporary.newFile("export.bin").apply { writeBytes(payload) }
        val output = ByteArrayOutputStream()
        assertEquals(ArtifactSaveResult.Saved, copyLocalFileToOutput(existing) { output })
        assertTrue(payload.contentEquals(output.toByteArray()))

        assertEquals(
            ArtifactSaveResult.Denied,
            copyLocalFileToOutput(existing) { throw SecurityException("denied") },
        )
        assertEquals(
            ArtifactSaveResult.Failed,
            copyLocalFileToOutput(existing) { throw IllegalArgumentException("broken provider") },
        )
        assertEquals(ArtifactSaveResult.Failed, copyLocalFileToOutput(existing) { null })
    }

    @Test
    fun browserReturnFocusHandlesReturnResetKeyAndLaunchFailure() {
        val enabled = mutableStateOf(true)
        val hasBrowserUrl = mutableStateOf(true)
        val resetKey = mutableStateOf<String?>("slides-1")
        val lifecycle = TestLifecycleOwner(Lifecycle.State.RESUMED)
        lateinit var focus: BrowserReturnFocus
        compose.setContent {
            CompositionLocalProvider(
                LocalDestinationInteractive provides true,
                LocalLifecycleOwner provides lifecycle,
            ) {
                OkouTheme(dark = false) {
                    focus =
                        rememberBrowserReturnFocus(
                            enabled = enabled.value,
                            hasBrowserUrl = hasBrowserUrl.value,
                            resetKey = resetKey.value,
                        )
                }
            }
        }

        val url = "https://slides.okou.app/deck".toHttpUrl()
        compose.runOnIdle { focus.launch(compose.activity, url, onLaunchFailure = null) }
        val launchIntent = checkNotNull(shadowOf(compose.activity).nextStartedActivity)
        assertEquals(Intent.ACTION_VIEW, launchIntent.action)
        assertTrue(focus.restorePending)
        assertFalse(focus.returned)

        // Transient null resetKey (e.g. while preview reloads) preserves pending browser return.
        compose.runOnIdle {
            lifecycle.currentState = Lifecycle.State.STARTED
            hasBrowserUrl.value = false
            resetKey.value = null
        }
        compose.waitForIdle()
        assertTrue(focus.restorePending)

        compose.runOnIdle { lifecycle.currentState = Lifecycle.State.RESUMED }
        compose.waitForIdle()
        assertTrue(focus.returned)
        assertFalse(focus.shouldRestore(hasAction = false))
        assertTrue(focus.shouldRestore(hasAction = true))

        // Consuming clears both flags.
        compose.runOnIdle {
            resetKey.value = "slides-1"
            hasBrowserUrl.value = true
            focus.consume()
        }
        compose.waitForIdle()
        assertFalse(focus.returned)
        assertFalse(focus.restorePending)

        // Switching to a different resetKey clears stale pending return.
        compose.runOnIdle { focus.launch(compose.activity, url, onLaunchFailure = null) }
        assertTrue(focus.restorePending)
        compose.runOnIdle { resetKey.value = "slides-2" }
        compose.waitForIdle()
        assertFalse(focus.restorePending)
        assertFalse(focus.returned)

        // Disabling clears pending return.
        compose.runOnIdle { focus.launch(compose.activity, url, onLaunchFailure = null) }
        assertTrue(focus.restorePending)
        compose.runOnIdle { enabled.value = false }
        compose.waitForIdle()
        assertFalse(focus.restorePending)

        // Launch failure clears restorePending and reports failure.
        compose.runOnIdle { enabled.value = true }
        compose.waitForIdle()
        var failures = 0
        val appShadow = shadowOf(compose.activity.application)
        appShadow.checkActivities(true)
        try {
            compose.runOnIdle {
                focus.launch(compose.activity, url, onLaunchFailure = { failures++ })
            }
            compose.waitForIdle()
            assertEquals(1, failures)
            assertFalse(focus.restorePending)
        } finally {
            appShadow.checkActivities(false)
        }
    }

    @Test
    fun resolveArtifactPreviewModeUsesDirectTargetKindBeforePreviewLoads() {
        val pdfId =
            ChatAttachmentReference("att-pdf", "spec.pdf", "application/pdf").attachmentPreviewId()
        val imageId =
            ChatAttachmentReference("att-img", "photo.png", "image/png").attachmentPreviewId()
        val videoId =
            ChatAttachmentReference("att-vid", "clip.mp4", "video/mp4").attachmentPreviewId()
        val audioId =
            ChatAttachmentReference("att-aud", "note.mp3", "audio/mpeg").attachmentPreviewId()
        val externalPhotoId = externalMediaPreviewId("https://cdn.example.test/photo.jpg")
        val externalVideoId = externalMediaPreviewId("https://cdn.example.test/demo.mp4")
        val artifactId = "10000000-1000-4000-8000-000000000001"

        assertEquals(
            ArtifactPreviewMode.Pdf,
            resolveArtifactPreviewMode(null, ArtifactPreviewMode.Standard, pdfId),
        )
        assertEquals(
            ArtifactPreviewMode.Image,
            resolveArtifactPreviewMode(null, ArtifactPreviewMode.Standard, imageId),
        )
        assertEquals(
            ArtifactPreviewMode.Video,
            resolveArtifactPreviewMode(null, ArtifactPreviewMode.Standard, videoId),
        )
        assertEquals(
            ArtifactPreviewMode.Image,
            resolveArtifactPreviewMode(null, ArtifactPreviewMode.Standard, externalPhotoId),
        )
        assertEquals(
            ArtifactPreviewMode.Video,
            resolveArtifactPreviewMode(null, ArtifactPreviewMode.Standard, externalVideoId),
        )
        assertEquals(
            ArtifactPreviewMode.Standard,
            resolveArtifactPreviewMode(null, ArtifactPreviewMode.Standard, audioId),
        )
        assertEquals(
            ArtifactPreviewMode.Presentation,
            resolveArtifactPreviewMode(null, ArtifactPreviewMode.Presentation, artifactId),
        )
        assertEquals(
            ArtifactPreviewMode.Video,
            resolveArtifactPreviewMode(null, ArtifactPreviewMode.Video),
        )

        val filePreview =
            ArtifactPreviewState(
                id = artifactId,
                item = ArtifactItem(artifactId, "Notes", ArtifactKind.File, createdAt = null),
            )
        assertEquals(
            ArtifactPreviewMode.Standard,
            resolveArtifactPreviewMode(filePreview, ArtifactPreviewMode.Image, artifactId),
        )
        val presentationPreview =
            ArtifactPreviewState(
                id = artifactId,
                item =
                    ArtifactItem(artifactId, "Deck", ArtifactKind.Presentation, createdAt = null),
            )
        assertEquals(
            ArtifactPreviewMode.Presentation,
            resolveArtifactPreviewMode(
                presentationPreview,
                ArtifactPreviewMode.Standard,
                artifactId,
            ),
        )
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun standaloneAudioPreviewPreservesOpenedAndPositionAcrossReloadRestore() {
        val app = compose.activity.application as TestOkouApplication
        val previousFactory = app.mediaPlayerFactory
        val players = FakeMediaPlayerRegistry()
        app.mediaPlayerFactory = players.factory()
        val owners = ViewModelStore()
        val audioGate = CountDownLatch(1)
        try {
            ChatListApiFixture().use { api ->
                val fixture = ArtifactApiFixture(api, includeVideo = true).apply { install() }
                val audioUrl = api.server.url("/artifact-bytes/standalone.mp3").toString()
                val gateDetail = AtomicBoolean(false)
                val respond = api.commandResponse
                api.commandResponse = { request ->
                    if (
                        request.requestUrl?.encodedPath ==
                            "/api/artifacts/catalog/${fixture.video.id}"
                    ) {
                        if (gateDetail.get()) {
                            audioGate.await(10, TimeUnit.SECONDS)
                        }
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
                fun newModel(key: String) =
                    ArtifactCatalogModel(api.service.artifacts) {
                            throw AssertionError("Unexpected session failure", it)
                        }
                        .also { owners.put(key, it) }
                val firstModel = newModel("first")
                val restoredModel = newModel("restored")
                firstModel.setActive(true, showCatalog = false)
                firstModel.select(fixture.video.id)
                val lifecycle = TestLifecycleOwner(Lifecycle.State.RESUMED)
                val page = ArtifactPageState()
                var mounts = 0
                val restoration = StateRestorationTester(compose)
                restoration.setContent {
                    val model = remember { if (mounts++ == 0) firstModel else restoredModel }
                    CompositionLocalProvider(
                        LocalDestinationInteractive provides true,
                        LocalLifecycleOwner provides lifecycle,
                    ) {
                        OkouTheme(dark = false) {
                            val saveLauncher = rememberArtifactSaveLauncher(model, page)
                            ArtifactSelectionPreview(
                                model = model,
                                page = page,
                                selectedId = fixture.video.id,
                                wide = false,
                                saveLauncher = saveLauncher,
                                onBack = {},
                                backLabel = UiR.string.back,
                                openingMode = ArtifactPreviewMode.Standard,
                            )
                        }
                    }
                }
                compose.waitUntilExactlyOneExists(hasTestTag("artifact_audio_player"), 10_000)
                compose.onNodeWithContentDescription("Play").performClick()
                compose.waitUntil(10_000) { compose.runOnIdle { players.current != null } }
                val initial = checkNotNull(compose.runOnIdle { players.current })
                compose.runOnIdle {
                    initial.pause()
                    initial.seekTo(4_500L)
                }
                compose.waitForIdle()
                assertEquals(4_500L, compose.runOnIdle { initial.currentPosition })
                compose.runOnIdle { lifecycle.currentState = Lifecycle.State.STARTED }
                compose.waitForIdle()

                gateDetail.set(true)
                restoredModel.setActive(true, showCatalog = false)
                restoredModel.select(fixture.video.id)
                restoration.emulateSavedInstanceStateRestore()
                compose.runOnIdle { lifecycle.currentState = Lifecycle.State.RESUMED }
                compose.waitUntil(10_000) {
                    compose.runOnIdle {
                        restoredModel.observePreview(fixture.video.id).value?.let {
                            it.content == null && it.readStartedAt != null
                        } == true
                    }
                }
                compose.onNodeWithTag("artifact_audio_player").assertDoesNotExist()
                assertTrue(initial.released)

                audioGate.countDown()
                compose.waitUntilExactlyOneExists(hasTestTag("artifact_audio_player"), 10_000)
                compose.waitUntil(10_000) { compose.runOnIdle { players.current != null } }
                assertEquals(4_500L, compose.runOnIdle { players.current?.currentPosition })
            }
        } finally {
            app.mediaPlayerFactory = previousFactory
            audioGate.countDown()
            owners.clear()
        }
    }

    @Test
    fun hybridArtifactImageFallsBackToReadStartSkeletonWhenLocalFileIsUnavailable() {
        val owners = ViewModelStore()
        try {
            ChatListApiFixture().use { api ->
                val model =
                    ArtifactCatalogModel(api.service.artifacts) {
                        throw AssertionError("Unexpected session failure", it)
                    }
                owners.put("artifactCatalog", model)
                val clock = TestTimeSource()
                val elapsedStart = markContentReadStart(clock)
                clock += ContentReadFeedbackDelayMillis.milliseconds
                val freshStart = markContentReadStart(clock)
                val missing = File(temporary.root, "missing-photo.png")
                val preview =
                    mutableStateOf(
                        ArtifactPreviewState(id = "photo-1", item = null, readStartedAt = null),
                    )
                compose.setContent {
                    CompositionLocalProvider(LocalDestinationInteractive provides true) {
                        OkouTheme(dark = false) {
                            Surface(Modifier.size(320.dp, 300.dp)) {
                                ImageViewerPage(
                                    source =
                                        ViewerMediaSource.Artifact(
                                            preview = preview.value,
                                            model = model,
                                            localFile = missing,
                                        ),
                                    description = "Photo",
                                    zoom = rememberZoomState(),
                                    viewer = null,
                                    modifier = Modifier,
                                    animationScale = 0f,
                                )
                            }
                        }
                    }
                }
                val skeleton = compose.onNodeWithTag("artifact_image_loading_skeleton")
                compose.mainClock.advanceTimeBy(ContentReadFeedbackDelayMillis + 48)
                compose.waitUntil(5_000) {
                    compose
                        .onAllNodesWithTag("artifact_image_loading_skeleton")
                        .fetchSemanticsNodes()
                        .isEmpty()
                }
                compose.mainClock.advanceTimeBy(ContentReadFeedbackDelayMillis + 48)
                skeleton.assertDoesNotExist()

                compose.mainClock.autoAdvance = false
                try {
                    compose.runOnIdle {
                        Snapshot.withMutableSnapshot {
                            preview.value =
                                ArtifactPreviewState(
                                    id = "photo-1",
                                    item = null,
                                    readStartedAt = elapsedStart,
                                )
                        }
                    }
                    compose.mainClock.advanceTimeByFrame()
                    skeleton.assertIsDisplayed()

                    compose.runOnIdle {
                        Snapshot.withMutableSnapshot {
                            preview.value =
                                ArtifactPreviewState(
                                    id = "photo-1",
                                    item = null,
                                    readStartedAt = freshStart,
                                )
                        }
                    }
                    compose.mainClock.advanceTimeByFrame()
                    skeleton.assertDoesNotExist()
                    compose.mainClock.advanceTimeBy(ContentReadFeedbackDelayMillis + 48)
                    skeleton.assertIsDisplayed()
                } finally {
                    compose.mainClock.autoAdvance = true
                }
            }
        } finally {
            owners.clear()
        }
    }
}
