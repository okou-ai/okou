package ai.okou.android.artifacts

import ai.okou.android.ChatListApiFixture
import ai.okou.android.chat.DraftChatAttachment
import ai.okou.android.chat.resolvedContentType
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.jsonResponse
import java.io.ByteArrayOutputStream
import java.util.Locale
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ArtifactPresentationLogicTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun avatarArtifactDetailForwardsThumbnailUpdatedAtAndVideoFlags() = runBlocking {
        ChatListApiFixture().use { api ->
            val avatarId = "10000000-1000-4000-8000-000000000099"
            val posterUrl = api.server.url("/artifact-bytes/avatar-poster.png").toString()
            val videoUrl = api.server.url("/artifact-bytes/avatar.mp4").toString()
            val updatedAt = "2026-12-14T08:30:00.000Z"
            api.interceptCommandPath("/api/artifacts/catalog/$avatarId") {
                jsonResponse(
                    """{"id":"$avatarId","kind":"avatar","title":"Host avatar intro","thumbnail":{"url":"$posterUrl"},"createdAt":"2026-12-14T08:00:00.000Z","updatedAt":"$updatedAt","sourceChatThreadId":"thread-1","file":{"id":"file-avatar-1","filename":"avatar.mp4","contentType":"video/mp4","size":2048,"url":"$videoUrl","previewImageUrl":null},"model":"avatar-v1","durationSeconds":12.5}""",
                )
            }

            val info = api.service.artifacts.info(avatarId)
            assertEquals(ArtifactKind.Avatar, info.item.kind)
            assertTrue(info.item.kind.isVideoKind)
            assertEquals(MediaR.string.artifact_avatar, info.item.kind.label())
            assertEquals(MediaR.drawable.okou_ic_videocam, info.item.kind.icon())
            assertEquals(posterUrl, info.item.thumbnail)
            assertEquals(posterUrl, info.thumbnailUrl)
            assertEquals(updatedAt, info.item.updatedAt)
            assertEquals("$avatarId@$updatedAt", info.item.catalogImageIdentity)

            val preview = ArtifactPreviewState(avatarId, info.item, info = info)
            assertTrue(preview.isVideo)
            assertTrue(preview.isFullScreenMedia)
            assertFalse(preview.isImage)
            assertFalse(preview.isHosted)

            val entry = ArtifactPreviewEntry(avatarId, info.item.title, item = info.item)
            assertTrue(entry.isVideo)
            assertFalse(entry.isImage)
            assertFalse(entry.isHostedPresentation)
        }
    }

    @Test
    fun presentationHorizontalTouchCoordinatorRespectsBoundariesVerticalScrollAndPinch() {
        val coordinator = PresentationHorizontalTouchCoordinator(touchSlopPx = 10f)
        fun down(label: String, left: Boolean, right: Boolean, expected: Boolean) =
            assertEquals("$label down", expected, coordinator.onActionDown(100f, 100f, left, right))
        fun move(
            label: String,
            x: Float,
            expected: Boolean,
            owner: PresentationTouchOwner? = null,
            y: Float = 100f,
            pointers: Int = 1,
        ) {
            assertEquals("$label move($x,$y)", expected, coordinator.onActionMove(x, y, pointers))
            if (owner != null) assertEquals("$label owner", owner, coordinator.owner)
        }
        fun end(label: String) = assertFalse("$label end", coordinator.onGestureEnd())

        // No horizontal overflow: horizontal drags hand off; vertical and pinch stay with WebView.
        down("no-overflow horizontal", false, false, false)
        move("no-overflow horizontal", 130f, false, PresentationTouchOwner.Pager)
        end("no-overflow horizontal")
        assertEquals(PresentationTouchOwner.Undecided, coordinator.owner)

        down("no-overflow vertical", false, false, false)
        move("no-overflow vertical", 104f, true, PresentationTouchOwner.WebView, y = 130f)
        end("no-overflow vertical")

        down("no-overflow pinch", false, false, false)
        assertTrue(coordinator.onPointerDown())
        assertEquals(PresentationTouchOwner.WebView, coordinator.owner)
        move("no-overflow pinch", 160f, true, pointers = 2)
        end("no-overflow pinch")

        // Left edge with right overflow: rightward drag (+dx) hands off; leftward drag (-dx) locks.
        down("left-edge rightward", false, true, true)
        move("left-edge slop", 105f, true, PresentationTouchOwner.Undecided)
        move("left-edge handoff", 125f, false, PresentationTouchOwner.Pager)
        end("left-edge rightward")

        down("left-edge leftward", false, true, true)
        move("left-edge lock", 70f, true, PresentationTouchOwner.WebView)
        // Reversing direction mid-gesture keeps WebView ownership until gesture end.
        move("left-edge reverse", 180f, true, PresentationTouchOwner.WebView)
        end("left-edge leftward")

        // Right edge with left overflow: leftward drag (-dx) hands off; rightward drag (+dx) locks.
        down("right-edge leftward", true, false, true)
        move("right-edge handoff", 70f, false, PresentationTouchOwner.Pager)
        end("right-edge leftward")

        down("right-edge rightward", true, false, true)
        move("right-edge lock", 130f, true, PresentationTouchOwner.WebView)
        end("right-edge rightward")

        // Middle of overflowing content: both directions stay owned by WebView.
        down("middle overflow", true, true, true)
        move("middle lock", 130f, true, PresentationTouchOwner.WebView)
        end("middle overflow")
    }

    @Test
    fun resolvesPreviewableDocumentExtensionsToConcreteMimeTypes() {
        val expected =
            mapOf(
                "txt" to "text/plain",
                "log" to "text/plain",
                "md" to "text/markdown",
                "markdown" to "text/markdown",
                "csv" to "text/csv",
                "tsv" to "text/tab-separated-values",
                "json" to "application/json",
                "xml" to "application/xml",
                "yaml" to "text/yaml",
                "yml" to "text/yaml",
                "css" to "text/css",
                "js" to "text/javascript",
                "ts" to "text/plain",
                "kt" to "text/plain",
                "py" to "text/plain",
                "toml" to "text/plain",
                "ini" to "text/plain",
                "sh" to "text/plain",
                "sql" to "text/plain",
                "diff" to "text/plain",
            )
        for ((extension, mime) in expected) {
            val upper = extension.uppercase(Locale.ROOT)
            assertEquals(mime, artifactFileType("application/octet-stream", extension))
            assertEquals(mime, artifactFileType("", extension))
            assertEquals(mime, artifactFileType("", upper))
            assertTrue(isPreviewableDocument("application/octet-stream", "sample.$extension"))
            assertTrue(isPreviewableDocument("", "SAMPLE.$upper"))
        }
        assertEquals("application/pdf", artifactFileType("", "PDF"))
        assertEquals("image/png", artifactFileType("", "PNG"))

        assertEquals(
            "text/plain",
            artifactFileTypeForFilename("application/octet-stream", "Dockerfile"),
        )
        assertTrue(isPreviewableDocument("application/octet-stream", "Makefile"))
        assertTrue(isPreviewableDocument("application/octet-stream", "README"))

        assertEquals("application/zip", artifactFileType("application/zip", "md"))
        assertFalse(isPreviewableDocument("application/zip", "fake.md"))
        assertFalse(isPreviewableDocument("image/png", "notes.txt"))

        assertEquals(
            "application/octet-stream",
            artifactFileType("application/octet-stream", "html"),
        )
        assertFalse(isPreviewableDocument("application/octet-stream", "index.html"))
        assertFalse(isPreviewableDocument("application/octet-stream", "archive.zip"))

        assertEquals(
            "text/markdown",
            DraftChatAttachment("k5", "brief.md", "application/octet-stream").resolvedContentType(),
        )
        assertEquals(
            "application/json",
            DraftChatAttachment("k6", "payload.json", "application/octet-stream")
                .resolvedContentType(),
        )
    }

    @Test
    fun supportsPdfPasswordUnlockMatchesApiLevelAndSExtensionMatrix() {
        assertFalse(supportsPdfPasswordUnlock(sdkInt = 28) { 0 })
        assertFalse(supportsPdfPasswordUnlock(sdkInt = 29) { 0 })
        assertFalse(supportsPdfPasswordUnlock(sdkInt = 30) { 0 })
        assertFalse(supportsPdfPasswordUnlock(sdkInt = 30) { 12 })
        assertTrue(supportsPdfPasswordUnlock(sdkInt = 30) { 13 })
        assertFalse(supportsPdfPasswordUnlock(sdkInt = 34) { 12 })
        assertTrue(supportsPdfPasswordUnlock(sdkInt = 34) { 13 })
        assertTrue(supportsPdfPasswordUnlock(sdkInt = 35) { 0 })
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
}
