package ai.okou.android.artifacts

import ai.okou.android.api.ApiFailure
import ai.okou.android.requireRequest
import java.io.IOException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = ArtifactsTestApplication::class)
class ArtifactDirectoryReadTest {
    @Test
    fun coldListsAndMentionsWaitForOneSyncAndNeverSendALegacyCursor() = runTest {
        ArtifactsTestApi().use { api ->
            val service = api.artifacts
            service.prepareDirectory()
            val list =
                async(start = CoroutineStart.UNDISPATCHED) { service.page(ArtifactQuery(), null) }
            val mentions =
                async(start = CoroutineStart.UNDISPATCHED) {
                    service.mentionCandidates("photo") { mapOf(TEST_CHAT_PERSONAL to "Personal") }
                }
            assertFalse(list.isCompleted)
            assertFalse(mentions.isCompleted)
            api.commandResponse = { request ->
                check(request.requestUrl?.encodedPath == "/api/artifacts/sync")
                MockResponse()
                    .setHeader("Content-Type", "application/json")
                    .setBody(
                        """{"userId":"me","orgId":"org","reset":true,"more":false,"throughSeq":1,
                        "upserts":[{"threadId":"$TEST_CHAT_PERSONAL","artifact":{
                        "id":"10000000-1000-4000-8000-000000000010","kind":"file","title":"Photo",
                        "thumbnail":null,"createdAt":"2026-04-01T12:00:00.000Z","updatedAt":"2026-04-01T12:00:00.000Z"}}],
                        "deletes":[]}""",
                    )
            }
            service.refreshDirectory("me", "org")
            assertEquals("Photo", list.await().items.single().title)
            assertEquals("Personal", mentions.await().single().sourceChatTitle)
            assertTrue(service.mentionCandidates("photo") { emptyMap() }.isEmpty())
            val stale = runCatching { service.page(ArtifactQuery(), "old-server-cursor") }
            assertTrue(stale.exceptionOrNull() is ApiFailure.IncompatibleResponse)
            assertEquals(1, api.server.requestCount)
        }
    }

    @Test
    fun coldFailureDoesNotChangeTheSelectedSource() = runTest {
        ArtifactsTestApi().use { api ->
            val service = api.artifacts
            service.prepareDirectory()
            val offline = IOException("Offline")
            service.directoryFailed(offline)
            assertEquals(
                offline,
                runCatching { service.page(ArtifactQuery(), null) }.exceptionOrNull(),
            )
            assertEquals(
                offline,
                runCatching { service.mentionCandidates("") { emptyMap() } }.exceptionOrNull(),
            )
            assertEquals(0, api.server.requestCount)
            service.installDirectory(null)
            // A pending startup draft must never switch to the authenticated network lookup.
            assertTrue(
                service.mentionCandidates("photo", localOnly = true) { emptyMap() }.isEmpty(),
            )
            assertTrue(service.page(ArtifactQuery(), null).items.isEmpty())
            assertEquals(
                "/api/artifacts/catalog",
                api.server.requireRequest().requestUrl?.encodedPath,
            )
        }
    }
}
