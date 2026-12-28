package ai.okou.android.artifacts

import ai.okou.android.*
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder

class ArtifactPresentationLogicTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun avatarDetailCarriesItsVideoPosterAndRevision() = runBlocking {
        ChatListApiFixture().use { api ->
            val avatarId = "10000000-1000-4000-8000-000000000099"
            val posterUrl = api.server.url("/artifact-bytes/avatar-poster.png").toString()
            val videoUrl = api.server.url("/artifact-bytes/avatar.mp4").toString()
            val updatedAt = "2026-12-14T08:30:00.000Z"
            api.interceptCommandPath("/api/artifacts/catalog/$avatarId") {
                """{"id":"$avatarId","kind":"avatar","title":"Host avatar intro","thumbnail":{"url":"$posterUrl"},"createdAt":"2026-12-14T08:00:00.000Z","updatedAt":"$updatedAt","sourceChatThreadId":"thread-1","file":{"id":"file-avatar-1","filename":"avatar.mp4","contentType":"video/mp4","size":2048,"url":"$videoUrl","previewImageUrl":null},"model":"avatar-v1","durationSeconds":12.5}"""
                    .toJsonResponse()
            }

            val info = api.service.artifacts.info(avatarId)
            assertEquals(ArtifactKind.Avatar, info.item.kind)
            assertEquals(posterUrl, info.item.thumbnail)
            assertEquals(posterUrl, info.thumbnailUrl)
            assertEquals(updatedAt, info.item.updatedAt)
        }
    }

    @Test
    fun webViewKeepsPinchesAndDirectionReversalsUntilGestureEnd() {
        val touch = HostedWebHorizontalTouchCoordinator(touchSlopPx = 10f)
        assertFalse(touch.onActionDown(100f, 100f, false, false))
        assertTrue(touch.onPointerDown())
        assertTrue(touch.onActionMove(160f, 100f, 2))
        assertTrue(touch.onActionMove(160f, 100f, 1))
        assertFalse(touch.onGestureEnd())

        assertTrue(touch.onActionDown(100f, 100f, false, true))
        assertTrue(touch.onActionMove(105f, 100f, 1))
        assertTrue(touch.onActionMove(70f, 100f, 1))
        assertTrue(touch.onActionMove(180f, 100f, 1))
        assertFalse(touch.onGestureEnd())

        assertTrue(touch.onActionDown(100f, 100f, false, true))
        assertFalse(touch.onActionMove(130f, 100f, 1))
    }

    @Test
    fun supportsPdfPasswordUnlockMatchesApiLevelAndSExtensionMatrix() {
        assertFalse(supportsPdfPasswordUnlock(sdkInt = 29) { 15 })
        assertFalse(supportsPdfPasswordUnlock(sdkInt = 30) { 12 })
        assertTrue(supportsPdfPasswordUnlock(sdkInt = 30) { 13 })
        assertTrue(supportsPdfPasswordUnlock(sdkInt = 35) { 0 })
    }

    @Test
    fun copyLocalFileToOutputHandlesSuccessSecurityAndProviderExceptions() = runBlocking {
        val payload = byteArrayOf(7, 8, 9)
        val existing = temporary.newFile("export.bin").apply { writeBytes(payload) }
        val output = ByteArrayOutputStream()
        assertEquals(ArtifactSaveResult.Saved, copyLocalFileToOutput(existing) { output })
        assertTrue(payload.contentEquals(output.toByteArray()))
        val actual = copyLocalFileToOutput(existing) { throw SecurityException("denied") }
        assertEquals(ArtifactSaveResult.Denied, actual)
        val actualValue =
            copyLocalFileToOutput(existing) { throw IllegalArgumentException("broken provider") }
        assertEquals(ArtifactSaveResult.Failed, actualValue)
        assertEquals(ArtifactSaveResult.Failed, copyLocalFileToOutput(existing) { null })
    }
}
