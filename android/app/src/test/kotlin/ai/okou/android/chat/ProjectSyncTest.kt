package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_EVENT
import ai.okou.android.CHAT_PROJECT
import ai.okou.android.ChatListApiFixture
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.Indicators
import ai.okou.android.api.generated.ProjectArchive
import ai.okou.android.jsonResponse
import ai.okou.android.requireRequest
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Test

class ProjectSyncTest {
    @Test
    fun archivedSnapshotAndRecallKeepTheRankAndUseTheStrictUnreadCutoff() = runTest {
        ChatListApiFixture().use { fixture ->
            val cutoff = "2026-11-14T00:00:00.000Z"
            fixture.projects = {
                jsonResponse(
                    """{"projects":[{"id":"$CHAT_PROJECT","name":"Research","sortOrder":"a0","archived":true,"lastArchivedAt":"$cutoff","createdAt":"$CHAT_DATE","updatedAt":"$cutoff"}],"latestEventId":"$CHAT_EVENT","latestSeqId":17}""",
                )
            }
            val sync = ProjectSync(fixture.service)
            val snapshot = sync.synchronize(null).checkpoint
            val archived = replayProjects(snapshot).single()
            assertEquals(true, archived.archived)
            assertEquals(cutoff, archived.lastArchivedAt)
            fixture.projectEvents = {
                jsonResponse(
                    """{"events":[
                    {"id":"11111111-1111-4111-8111-111111111111","seqId":18,"projectId":"$CHAT_PROJECT","kind":"renamed","name":"Research","archived":false,"lastArchivedAt":"$cutoff","createdAt":"2026-11-14T00:00:01.000Z"},
                    {"id":"22222222-2222-4222-8222-222222222222","seqId":19,"projectId":"$CHAT_PROJECT","kind":"renamed","name":"Research plans","createdAt":"2026-11-14T00:00:02.000Z"}
                    ],"hasMore":false}""",
                )
            }
            val restored = replayProjects(sync.synchronize(snapshot).checkpoint).single()
            assertEquals(false, restored.archived)
            assertEquals(cutoff, restored.lastArchivedAt)
            assertEquals("a0", restored.sortOrder)
            val old =
                ConfirmedChat(
                    "old",
                    CHAT_PROJECT,
                    "Old unread",
                    CHAT_DATE,
                    CHAT_DATE,
                    CHAT_DATE,
                    pinnedAt = CHAT_DATE,
                    archived = false,
                    renamedAt = null,
                )
            val boundary = old.copy(id = "boundary", archived = true)
            val fresh = old.copy(id = "new", pinnedAt = null)
            val muted = fresh.copy(id = "muted", muted = true)
            val empty = archived.copy(id = "empty")
            val unread =
                Indicators(
                    emptyMap(),
                    mapOf(
                        old.id to CHAT_DATE,
                        boundary.id to cutoff,
                        fresh.id to "2026-11-14T00:00:00.001Z",
                        muted.id to "2026-11-14T00:00:01Z",
                    ),
                )
            val threads = listOf(old, boundary, fresh, muted)
            val state =
                ChatListUiState(
                    threads = threads,
                    projectList = ProjectListUiState(rows = listOf(archived, empty)),
                    indicators = unread,
                )
            fun ChatListUiState.groups(filter: ChatListFilter) =
                chatListGroups(this, filter).filter { it.project != null }

            assertTrue(state.groups(ChatListFilter.Inbox).isEmpty())
            assertTrue(state.groups(ChatListFilter.Unread).isEmpty())
            assertFalse(state.canMarkAllRead())
            assertEquals(
                listOf(threads, emptyList<ConfirmedChat>()),
                state.groups(ChatListFilter.Archived).map { it.threads },
            )
            assertEquals(listOf(muted), state.groups(ChatListFilter.Muted).single().threads)
            val recalled =
                state.copy(projectList = ProjectListUiState(rows = listOf(restored, empty)))
            assertTrue(old.id in recalled.unreadChatIds())
            assertEquals(
                1,
                collapsedProjectActivity(threads, emptyMap(), recalled.projectUnreadChatIds())
                    .unread,
            )
            assertEquals(listOf(fresh), recalled.groups(ChatListFilter.Unread).single().threads)
            assertTrue(recalled.canMarkAllRead())
            assertEquals(
                listOf(old, fresh, muted),
                recalled.groups(ChatListFilter.Inbox).single().threads,
            )
            assertEquals(
                listOf(listOf(boundary), emptyList<ConfirmedChat>()),
                recalled.groups(ChatListFilter.Archived).map { it.threads },
            )
        }
    }

    @Test
    fun ranksReplayWithLegacyCacheAndPreserveNamesAndRenameRanks() = runTest {
        ChatListApiFixture().use { fixture ->
            val later = "99999999-9999-4999-8999-999999999999"
            val created = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
            val cached =
                Json.decodeFromString<ProjectCheckpoint>(
                    """{"archive":{"projects":[
                    {"id":"$later","name":"Later","sortOrder":null,"createdAt":"2026-11-14T00:00:00Z","updatedAt":"$CHAT_DATE"},
                    {"id":"$CHAT_PROJECT","name":"Old","createdAt":"2026-11-13T00:00:00Z","updatedAt":"$CHAT_DATE"}
                    ],"latestEventId":"$CHAT_EVENT","latestSeqId":17}}""",
                )
            assertEquals(listOf("Old", "Later"), replayProjects(cached).map { it.name })
            fixture.projectEvents = {
                jsonResponse(
                    """{"events":[
                    {"id":"11111111-1111-4111-8111-111111111111","seqId":18,"projectId":"$later","kind":"sort_updated","name":null,"sortOrder":"Zz","createdAt":"$CHAT_DATE"},
                    {"id":"22222222-2222-4222-8222-222222222222","seqId":19,"projectId":"$later","kind":"renamed","name":"Moved","createdAt":"$CHAT_DATE"},
                    {"id":"33333333-3333-4333-8333-333333333333","seqId":20,"projectId":"$created","kind":"created","name":"Tie","sortOrder":"Zz","createdAt":"$CHAT_DATE"}
                    ],"hasMore":false}""",
                )
            }
            val confirmed = ProjectSync(fixture.service).synchronize(cached).checkpoint
            val ranked = replayProjects(confirmed)
            assertEquals(listOf("Moved", "Tie", "Old"), ranked.map { it.name })
            assertEquals("Zz", ranked.first().sortOrder)
            assertEquals("2026-11-14T00:00:00Z", ranked.first().createdAt)
            assertEquals(
                ranked,
                replayProjects(
                    Json.decodeFromString<ProjectCheckpoint>(
                        Json.encodeToString(ProjectCheckpoint.serializer(), confirmed),
                    ),
                ),
            )
        }
    }

    @Test
    fun signedSnapshotAndTailPreserveCreatedOrderAndApplyRenamesAndDeletes() = runTest {
        ChatListApiFixture().use { fixture ->
            fixture.projects = {
                jsonResponse(
                    """{"url":"${fixture.server.url("/archive")}","latestEventId":"$CHAT_EVENT","latestSeqId":17}""",
                )
            }
            fixture.archive = {
                jsonResponse(
                    """{"projects":[{"id":"$CHAT_PROJECT","name":"Before","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE"}],"latestEventId":"$CHAT_EVENT","latestSeqId":17}""",
                )
            }
            fixture.projectEvents = {
                jsonResponse(
                    """{"events":[{"id":"77777777-7777-4777-8777-777777777777","seqId":23,"projectId":"$CHAT_PROJECT","kind":"renamed","name":"After","createdAt":"2026-11-14T00:00:00Z"}],"hasMore":false}""",
                )
            }
            val confirmed = ProjectSync(fixture.service).synchronize(null).checkpoint
            assertEquals(23L, confirmed.cursor.seqId)
            val project = replayProjects(confirmed).single()
            assertEquals("After", project.name)
            assertEquals(CHAT_DATE, project.createdAt)
            assertEquals("2026-11-14T00:00:00Z", project.updatedAt)
            fixture.projectEvents = {
                jsonResponse(
                    """{"events":[{"id":"88888888-8888-4888-8888-888888888888","seqId":29,"projectId":"$CHAT_PROJECT","kind":"deleted","name":null,"createdAt":"2026-11-15T00:00:00Z"}],"hasMore":false}""",
                )
            }
            assertTrue(
                replayProjects(ProjectSync(fixture.service).synchronize(confirmed).checkpoint)
                    .isEmpty(),
            )
        }
    }

    @Test
    fun validZeroCursorCatchesUpWithoutDependingOnAnotherSnapshot() = runTest {
        ChatListApiFixture().use { fixture ->
            val cached =
                ProjectCheckpoint(
                    ProjectArchive(
                        listOf(ConfirmedProject(CHAT_PROJECT, "Before", CHAT_DATE, CHAT_DATE)),
                        null,
                        0,
                    ),
                )
            fixture.projects = { MockResponse().setResponseCode(503) }
            fixture.projectEvents = {
                jsonResponse(
                    """{"events":[{"id":"$CHAT_EVENT","seqId":17,"projectId":"$CHAT_PROJECT","kind":"renamed","name":"After","createdAt":"$CHAT_DATE"}],"hasMore":false}""",
                )
            }
            val confirmed = ProjectSync(fixture.service).synchronize(cached).checkpoint
            assertEquals("After", replayProjects(confirmed).single().name)
            assertEquals("/api/projects/events?sinceSeqId=0", fixture.server.requireRequest().path)
        }
    }

    @Test
    fun compactedZeroCursorRebuildsFromTheServerInsteadOfMissingProjects() = runTest {
        ChatListApiFixture().use { fixture ->
            val cached = ProjectCheckpoint(ProjectArchive(emptyList(), null, 0))
            fixture.projects = {
                jsonResponse(
                    """{"projects":[{"id":"$CHAT_PROJECT","name":"Research","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE"}],"latestEventId":"$CHAT_EVENT","latestSeqId":17}""",
                )
            }
            fixture.projectEvents = { request ->
                if (request.requestUrl?.queryParameter("sinceSeqId") == "0")
                    MockResponse().setResponseCode(410)
                else jsonResponse("""{"events":[],"hasMore":false}""")
            }
            val confirmed = ProjectSync(fixture.service).synchronize(cached).checkpoint
            assertEquals("Research", replayProjects(confirmed).single().name)
            assertEquals("/api/projects/events?sinceSeqId=0", fixture.server.requireRequest().path)
            assertEquals("/api/projects/snapshot", fixture.server.requireRequest().path)
            assertEquals("/api/projects/events?sinceSeqId=17", fixture.server.requireRequest().path)
        }
    }

    @Test
    fun expiredProjectsRebuildAfterProgressAndReplayTheCanonicalEventNameWithoutExtraLimits() =
        runTest {
            ChatListApiFixture().use { fixture ->
                var snapshotSeq = 20
                val name = "x".repeat(200)
                fixture.projects = {
                    snapshotSeq += 20
                    jsonResponse(
                        """{"projects":[{"id":"$CHAT_PROJECT","name":"Before","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE"}],"latestEventId":"00000000-0000-4000-8000-${snapshotSeq.toString().padStart(12, '0')}","latestSeqId":$snapshotSeq}""",
                    )
                }
                fixture.projectEvents = { request ->
                    val seq = checkNotNull(request.requestUrl?.queryParameter("sinceSeqId")).toInt()
                    if (seq == 17 || seq == 41) MockResponse().setResponseCode(410)
                    else {
                        val next = seq + 1
                        jsonResponse(
                            """{"events":[{"id":"00000000-0000-4000-8000-${next.toString().padStart(12, '0')}","seqId":$next,"projectId":"$CHAT_PROJECT","kind":"renamed","name":"$name","createdAt":"$CHAT_DATE"}],"hasMore":${next == 41}}""",
                        )
                    }
                }
                val cached = ProjectCheckpoint(ProjectArchive(emptyList(), CHAT_EVENT, 17))
                val confirmed = ProjectSync(fixture.service).synchronize(cached).checkpoint
                assertEquals(61L, confirmed.cursor.seqId)
                assertEquals(name, replayProjects(confirmed).single().name)
                fixture.projectEvents = { MockResponse().setResponseCode(410) }
                val error = runCatching {
                    ProjectSync(fixture.service).synchronize(null)
                }
                    .exceptionOrNull()
                assertTrue(error is ApiFailure.Http && error.status == 410)
            }
        }
}
