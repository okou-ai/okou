package ai.okou.android.artifacts

import ai.okou.android.ArtifactApiFixture
import ai.okou.android.ChatListApiFixture
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.chat.ChatAttachmentReference
import android.content.Intent
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.testing.TestLifecycleOwner
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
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
    fun viewerMediaSourceAccessorsAndOffMainThreadLocalFileReadabilityWork() {
        val existing = temporary.newFile("ready.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val missing = File(temporary.root, "missing.png")
        val preview =
            ArtifactPreviewState(
                id = "img-1",
                item = ArtifactItem("img-1", "Photo", ArtifactKind.Image, null),
            )
        val localSource = ViewerMediaSource.Local(LocalFileState.Ready(existing))
        assertNull(localSource.preview)
        assertNull(localSource.model)
        assertEquals(LocalFileState.Ready(existing), localSource.localState)

        var localFailedCalls = 0
        val hybridSource =
            ViewerMediaSource.Hybrid(
                preview = preview,
                model = null,
                localFile = existing,
                onLocalFileFailed = { localFailedCalls++ },
            )
        assertEquals(preview, hybridSource.preview)
        assertNull(hybridSource.localState)
        hybridSource.onLocalFileFailed?.invoke()
        assertEquals(1, localFailedCalls)

        val fileState = mutableStateOf<File?>(null)
        val interactive = mutableStateOf(false)
        val lifecycle = TestLifecycleOwner(Lifecycle.State.STARTED)
        var observed: LocalFileReadability? = null
        compose.setContent {
            CompositionLocalProvider(
                LocalDestinationInteractive provides interactive.value,
                LocalLifecycleOwner provides lifecycle,
            ) {
                OkouTheme(dark = false) {
                    observed = rememberLocalFileReadability(fileState.value)
                }
            }
        }
        compose.waitForIdle()
        assertEquals(LocalFileReadability.Unreadable, observed)

        // Neighbor pages and STARTED windows still resolve local readability off-main-thread.
        compose.runOnIdle { fileState.value = existing }
        compose.waitUntil(5_000) { compose.runOnIdle { observed == LocalFileReadability.Readable } }

        compose.runOnIdle {
            interactive.value = true
            lifecycle.currentState = Lifecycle.State.RESUMED
            fileState.value = missing
        }
        compose.waitUntil(5_000) {
            compose.runOnIdle { observed == LocalFileReadability.Unreadable }
        }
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
    fun previewSlotAndStoreIsolateRootAndOverlayLifecycle() {
        val slot = PreviewSlot(isOverlay = false)
        assertNull(slot.switchSelection("a", "chat-1", retainPrevious = true))
        slot.adjacentIds.addAll(listOf("b", "c"))
        assertTrue(slot.contains("a"))
        assertTrue(slot.contains("b"))
        assertFalse(slot.contains("d"))
        assertEquals(setOf("a", "b", "c"), slot.allIds())
        assertEquals("a", slot.switchSelection("b", "chat-2", retainPrevious = true))
        assertEquals("b", slot.selectedId)
        assertEquals("chat-2", slot.sourceChatId)
        assertEquals(setOf("b", "c", "a"), slot.allIds())
        assertEquals("b", slot.switchSelection("d", null, retainPrevious = false))
        assertEquals(setOf("d"), slot.allIds())
        slot.clear()
        assertNull(slot.selectedId)
        assertNull(slot.sourceChatId)
        assertTrue(slot.allIds().isEmpty())

        val viewModels = ViewModelStore()
        try {
            ChatListApiFixture().use { api ->
                val fixture = ArtifactApiFixture(api).apply { install() }
                val model = compose.runOnUiThread {
                    ViewModelProvider.create(
                            viewModels,
                            viewModelFactory {
                                initializer {
                                    ArtifactCatalogModel(api.service.artifacts) {
                                        throw AssertionError(it)
                                    }
                                }
                            },
                        )[ArtifactCatalogModel::class]
                        .apply { setActive(true, showCatalog = false) }
                }
                val doc =
                    ArtifactItem(fixture.summary.id, fixture.summary.title, ArtifactKind.File, null)
                val img =
                    ArtifactItem(fixture.image.id, fixture.image.title, ArtifactKind.Image, null)
                val overlayVisit =
                    ArtifactPreviewVisit(
                        threadId = null,
                        entries = listOf(img.previewEntry()),
                        start = 0,
                    )

                compose.runOnUiThread { model.select(doc.id, doc) }
                compose.waitUntil(5_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    val preview = model.observePreview(doc.id).value
                    (preview?.content as? ArtifactContent.Text)?.markdown != null
                }
                compose.runOnUiThread {
                    assertTrue(model.openDocumentVisit(doc.id, "img-link", overlayVisit))
                    model.selectForVisit(overlayVisit, img.id, img, overlay = true)
                }
                compose.runOnUiThread {
                    assertEquals(doc.id, model.previewStore.rootSlot.selectedId)
                    assertEquals(img.id, model.previewStore.overlaySlot.selectedId)
                }

                compose.runOnUiThread { model.closeDocumentOverlay() }
                compose.runOnUiThread {
                    assertEquals(doc.id, model.previewStore.rootSlot.selectedId)
                    assertNull(model.previewStore.overlaySlot.selectedId)
                    assertNull(model.documentOverlay)
                }
            }
        } finally {
            compose.runOnUiThread { viewModels.clear() }
        }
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
}
