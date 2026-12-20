package ai.okou.android.artifacts

import ai.okou.android.TestOkouApplication
import ai.okou.android.chat.ChatAttachmentReference
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class PreviewRoutingUnitTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun previewTargetParsesChatAttachmentsExternalMediaMessageLinksAndArtifacts() {
        fun check(
            id: String,
            kind: ArtifactKind?,
            video: Boolean,
            visual: Boolean? = null,
            expect: (PreviewTarget) -> Unit = {},
        ) {
            val t = parsePreviewTarget(id)
            expect(t)
            assertEquals(kind, t.directKind)
            assertEquals(video, t.isVideo)
            if (visual != null) assertEquals(visual, t.isVisualChatAttachment)
        }

        val imgRef = ChatAttachmentReference("att/1", "team photo (final).png", "image/png")
        val imgId = imgRef.attachmentPreviewId()
        check(imgId, ArtifactKind.Image, video = false, visual = true) {
            assertEquals(imgRef, (it as PreviewTarget.ChatAttachment).attachment)
            assertEquals(imgId, it.inlineRevokeSource)
        }
        val vidId = ChatAttachmentReference("att-2", "clip.mp4", "video/mp4").attachmentPreviewId()
        check(vidId, ArtifactKind.Video, video = true, visual = true)
        val pdfId =
            ChatAttachmentReference("att-3", "spec.pdf", "application/pdf").attachmentPreviewId()
        check(pdfId, ArtifactKind.Pdf, video = false, visual = false)

        val photoId = externalMediaPreviewId("https://cdn.example.test/photo.jpg")
        check(photoId, ArtifactKind.Image, video = false) {
            assertTrue(it is PreviewTarget.ExternalMedia)
            assertEquals(photoId, it.inlineRevokeSource)
        }
        val clipId = externalMediaPreviewId("https://cdn.example.test/demo.mp4".toHttpUrl())
        check(clipId, ArtifactKind.Video, video = true) {
            assertTrue(it is PreviewTarget.ExternalMedia)
        }

        val link = "https://a.okou.io/abc1234567.png"
        check(link, null, video = false) {
            assertTrue(it is PreviewTarget.MessageLink)
            assertEquals(externalMediaPreviewId(link), it.inlineRevokeSource)
        }
        check("https://a.okou.io/abc1234567.mp4", null, video = true) {
            assertTrue(it is PreviewTarget.MessageLink)
        }

        val artifactId = "10000000-1000-4000-8000-000000000001"
        check(artifactId, null, video = false) {
            assertEquals(PreviewTarget.Artifact(artifactId), it)
            assertNull(it.inlineRevokeSource)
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
    fun resolveArtifactPreviewModeUsesDirectTargetKindBeforePreviewLoads() {
        fun attachId(id: String, name: String, mime: String) =
            ChatAttachmentReference(id, name, mime).attachmentPreviewId()
        val id = "10000000-1000-4000-8000-000000000001"
        val std = ArtifactPreviewMode.Standard
        val img = ArtifactPreviewMode.Image
        val vid = ArtifactPreviewMode.Video
        val pres = ArtifactPreviewMode.Presentation
        fun check(
            expected: ArtifactPreviewMode,
            preview: ArtifactPreviewState?,
            fallback: ArtifactPreviewMode,
            selectedId: String? = preview?.id,
        ) = assertEquals(expected, resolveArtifactPreviewMode(preview, fallback, selectedId))

        check(
            ArtifactPreviewMode.Pdf,
            null,
            std,
            attachId("att-pdf", "spec.pdf", "application/pdf"),
        )
        check(img, null, std, attachId("att-img", "photo.png", "image/png"))
        check(vid, null, std, attachId("att-vid", "clip.mp4", "video/mp4"))
        check(img, null, std, externalMediaPreviewId("https://cdn.example.test/photo.jpg"))
        check(vid, null, std, externalMediaPreviewId("https://cdn.example.test/demo.mp4"))
        check(std, null, std, attachId("att-aud", "note.mp3", "audio/mpeg"))
        check(pres, null, pres, id)
        check(vid, null, vid)
        check(
            std,
            ArtifactPreviewState(id, ArtifactItem(id, "Notes", ArtifactKind.File, null)),
            img,
        )
        check(
            pres,
            ArtifactPreviewState(id, ArtifactItem(id, "Deck", ArtifactKind.Presentation, null)),
            std,
        )
    }
}
