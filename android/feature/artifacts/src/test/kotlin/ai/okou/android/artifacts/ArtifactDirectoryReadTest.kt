package ai.okou.android.artifacts

import ai.okou.android.api.ApiFailure
import java.io.IOException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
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
            val list =
                async(start = CoroutineStart.UNDISPATCHED) { service.page(ArtifactQuery(), null) }
            val mentions =
                async(start = CoroutineStart.UNDISPATCHED) {
                    service.mentionCandidates("photo") {
                        ArtifactMentionContext(mapOf(TEST_CHAT_PERSONAL to "Personal"))
                    }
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
                        "deletes":[],"favorites":{"reset":true,"more":false,"throughSeq":0,"upserts":[],"deletes":[]}}""",
                    )
            }
            service.refreshDirectory("me", "org")
            assertEquals("Photo", list.await().items.single().title)
            assertEquals("Personal", mentions.await().single().sourceChatTitle)
            assertTrue(
                service.mentionCandidates("photo") { ArtifactMentionContext(emptyMap()) }.isEmpty(),
            )
            val stale = runCatching { service.page(ArtifactQuery(), "old-server-cursor") }
            assertTrue(stale.exceptionOrNull() is ApiFailure.IncompatibleResponse)
            assertEquals(1, api.server.requestCount)
        }
    }

    @Test
    fun readsStarsAndFavoritesLocallyAndCatchesUpWhileTheDirectoryIsUnchanged() = runTest {
        ArtifactsTestApi().use { api ->
            val id = "10000000-1000-4000-8000-000000000010"
            val service = api.artifacts
            val query = ArtifactQuery(ArtifactFilter.Favorites, "photo")
            api.commandResponse = { request ->
                val url = checkNotNull(request.requestUrl)
                check(url.encodedPath == "/api/artifacts/sync")
                val body =
                    when (url.queryParameter("favoritesSince")) {
                        "-1" ->
                            """{"userId":"me","orgId":"org","reset":true,"more":false,"throughSeq":1,
                        "upserts":[{"threadId":null,"artifact":{"id":"$id","kind":"file","title":"Photo",
                        "thumbnail":null,"createdAt":"2026-04-01T12:00:00.000Z","updatedAt":"2026-04-01T12:00:00.000Z"}}],
                        "deletes":[],"favorites":{"reset":true,"more":false,"throughSeq":0,"upserts":[],"deletes":[]}}"""
                        "0" ->
                            """{"userId":"me","orgId":"org","reset":false,"more":false,"throughSeq":1,"upserts":[],"deletes":[],
                        "favorites":{"reset":false,"more":true,"throughSeq":1,"upserts":[{"artifactId":"shared","createdAt":"2026-12-01T00:00:00.000000Z"}],"deletes":[]}}"""
                        "1" ->
                            """{"userId":"me","orgId":"org","reset":false,"more":false,"throughSeq":1,"upserts":[],"deletes":[],
                        "favorites":{"reset":false,"more":false,"throughSeq":2,"upserts":[{"artifactId":"$id","createdAt":"2026-12-02T00:00:00.000000Z"}],"deletes":[]}}"""
                        else -> error("Unexpected favorite cursor")
                    }
                MockResponse().setHeader("Content-Type", "application/json").setBody(body)
            }
            service.refreshDirectory("me", "org")
            assertEquals("Photo", service.page(ArtifactQuery(), null).items.single().title)
            assertEquals(false, service.localFavorites?.containsKey(id))
            assertTrue(service.page(query, null).items.isEmpty())
            assertEquals(1, api.server.requestCount)
            service.refreshDirectory("me", "org")
            assertEquals(true, service.localFavorites?.containsKey(id))
            assertEquals(id, service.page(query, null).items.single().id)
            assertEquals(3, api.server.requestCount)

            // A confirmed write requests a delta even when realtime delivery is unavailable.
            val change =
                async(start = CoroutineStart.UNDISPATCHED) { service.directoryChanges.first() }
            api.commandResponse = { request ->
                check(request.method == "DELETE")
                check(request.requestUrl?.encodedPath == "/api/artifact-favorites/$id")
                MockResponse()
                    .setHeader("Content-Type", "application/json")
                    .setBody("""{"artifactId":"$id","favorited":false}""")
            }
            service.setFavorite(id, false)
            change.await()
            api.commandResponse = { request ->
                val url = checkNotNull(request.requestUrl)
                check(url.encodedPath == "/api/artifacts/sync")
                check(url.queryParameter("favoritesSince") == "2")
                MockResponse()
                    .setHeader("Content-Type", "application/json")
                    .setBody(
                        """{"userId":"me","orgId":"org","reset":false,"more":false,"throughSeq":1,"upserts":[],"deletes":[],
                        "favorites":{"reset":false,"more":false,"throughSeq":3,"upserts":[],"deletes":["$id"]}}""",
                    )
            }
            service.refreshDirectory("me", "org")
            assertTrue(service.page(query, null).items.isEmpty())
            assertEquals(false, service.localFavorites?.containsKey(id))
            assertEquals(5, api.server.requestCount)
        }
    }

    @Test
    fun coldFailureDoesNotChangeTheSelectedSource() = runTest {
        ArtifactsTestApi().use { api ->
            val service = api.artifacts
            val offline = IOException("Offline")
            service.directoryFailed(offline)
            assertEquals(
                offline,
                runCatching { service.page(ArtifactQuery(), null) }.exceptionOrNull(),
            )
            assertEquals(
                offline,
                runCatching { service.mentionCandidates("") { ArtifactMentionContext(emptyMap()) } }
                    .exceptionOrNull(),
            )
            assertEquals(0, api.server.requestCount)
            // A pending startup draft must never switch to the authenticated network lookup.
            assertTrue(
                service
                    .mentionCandidates("photo", localOnly = true) {
                        ArtifactMentionContext(emptyMap())
                    }
                    .isEmpty(),
            )
            assertEquals(0, api.server.requestCount)
        }
    }
}
