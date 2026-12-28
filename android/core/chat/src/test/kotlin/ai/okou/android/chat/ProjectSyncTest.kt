package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_EVENT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CHAT_PROJECT
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.expectFailure
import ai.okou.android.api.generated.ProjectArchive
import ai.okou.android.api.generated.ProjectEvents
import ai.okou.android.api.generated.ProjectRecord
import ai.okou.android.api.generated.ProjectSnapshot
import ai.okou.android.api.generated.ProjectSnapshotVariant1
import ai.okou.android.api.generated.ProjectSnapshotVariant1ProjectsItem
import ai.okou.android.api.generated.ProjectSnapshotVariant2
import ai.okou.android.api.httpError
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

internal class ProjectSyncTest {
    private val archiveUrl = "https://storage.test/projects-archive"
    private val validNames = listOf("\u001C", "\u001D", "\u001E", "\u001F", "a".repeat(119) + "🚀")

    private fun TestScope.sync(reader: Reader) =
        ProjectSync(reader, StandardTestDispatcher(testScheduler))

    private fun projectEventsPage(vararg events: String, hasMore: Boolean = false): ProjectEvents =
        Json.decodeFromString("""{"events":[${events.joinToString(",")}],"hasMore":$hasMore}""")

    @Test
    fun coldAndReplacementSnapshotsKeepBothProjectsForValidUnicodeNames() = runTest {
        for (name in validNames) assertProjectsSurviveRefresh(name)
    }

    private suspend fun TestScope.assertProjectsSurviveRefresh(name: String) {
        val archive =
            ProjectArchive(
                listOf(
                    ConfirmedProject(CHAT_PROJECT, name, CHAT_DATE, CHAT_DATE),
                    ConfirmedProject(CHAT_PERSONAL, "Research", CHAT_DATE, CHAT_DATE),
                ),
                CHAT_EVENT,
                17,
            )
        val reader =
            Reader(
                snapshot = { ProjectSnapshotVariant2(archiveUrl, CHAT_EVENT, 17) },
                archive = { archive },
                events = { since ->
                    if (since == 0L) throw httpError(410) else projectEventsPage()
                },
            )
        val sync = sync(reader)
        val expired = ProjectCheckpoint(ProjectArchive(emptyList(), null, 0))
        for (cached in listOf(null, expired)) {
            val projects = replayProjects(sync.synchronize(cached).checkpoint)
            assertEquals(
                mapOf(CHAT_PROJECT to name, CHAT_PERSONAL to "Research"),
                projects.associate { it.id to it.name },
            )
        }
    }

    @Test
    fun projectReceiptsKeepControlSeparatorsAndNamesAtTheCodePointLimit() {
        for (name in validNames) {
            val record = ProjectRecord(CHAT_PROJECT, name, CHAT_DATE, CHAT_DATE)
            assertEquals(name, record.asConfirmedProject(CHAT_PROJECT).name)
        }
    }

    @Test
    fun projectRecordsAndSnapshotsRejectBlankAndOverlongNames() = runTest {
        for (name in listOf("", " ", "\uFEFF", " \uFEFF\t", "a".repeat(120) + "🚀")) {
            val record = ProjectRecord(CHAT_PROJECT, name, CHAT_DATE, CHAT_DATE)
            expectFailure<ApiFailure.IncompatibleResponse> {
                record.asConfirmedProject(CHAT_PROJECT)
            }
            val project = ConfirmedProject(CHAT_PROJECT, name, CHAT_DATE, CHAT_DATE)
            val reader =
                Reader(
                    snapshot = { ProjectSnapshotVariant2(archiveUrl, CHAT_EVENT, 17) },
                    archive = { ProjectArchive(listOf(project), CHAT_EVENT, 17) },
                )
            expectFailure<ApiFailure.IncompatibleResponse> { sync(reader).synchronize(null) }
        }
    }

    @Test
    fun archivedSnapshotAndRecallPreserveRankAndMetadataAcrossSubsequentRenames() = runTest {
        val cutoff = "2026-11-14T00:00:00.000Z"
        val reader =
            Reader(
                snapshot = {
                    ProjectSnapshotVariant1(
                        projects =
                            listOf(
                                ProjectSnapshotVariant1ProjectsItem(
                                    id = CHAT_PROJECT,
                                    name = "Research",
                                    createdAt = CHAT_DATE,
                                    updatedAt = cutoff,
                                    sortOrder = "a0",
                                    archived = true,
                                    lastArchivedAt = cutoff,
                                    connectionId = CHAT_PERSONAL,
                                    path = "/project",
                                ),
                            ),
                        latestEventId = CHAT_EVENT,
                        latestSeqId = 17,
                    )
                },
            )
        val projectSync = sync(reader)
        val snapshot = projectSync.synchronize(null).checkpoint
        val archived = replayProjects(snapshot).single()
        assertEquals(true, archived.archived)
        assertEquals(cutoff, archived.lastArchivedAt)

        reader.events = {
            projectEventsPage(
                """{"id":"11111111-1111-4111-8111-111111111111","seqId":18,"projectId":"$CHAT_PROJECT","kind":"renamed","name":"Research","archived":false,"lastArchivedAt":"$cutoff","createdAt":"2026-11-14T00:00:01.000Z"}""",
                """{"id":"22222222-2222-4222-8222-222222222222","seqId":19,"projectId":"$CHAT_PROJECT","kind":"renamed","name":"Research plans","createdAt":"2026-11-14T00:00:02.000Z"}""",
            )
        }
        val restored = replayProjects(projectSync.synchronize(snapshot).checkpoint).single()
        assertEquals("Research plans", restored.name)
        assertEquals(false, restored.archived)
        assertEquals(cutoff, restored.lastArchivedAt)
        assertEquals(CHAT_PERSONAL, restored.connectionId)
        assertEquals("/project", restored.path)
        assertEquals("a0", restored.sortOrder)
    }

    @Test
    fun ranksReplayWithLegacyCacheAndPreserveNamesAndRenameRanks() = runTest {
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
        val reader =
            Reader(
                events = {
                    projectEventsPage(
                        """{"id":"11111111-1111-4111-8111-111111111111","seqId":18,"projectId":"$later","kind":"sort_updated","name":null,"sortOrder":"Zz","createdAt":"$CHAT_DATE"}""",
                        """{"id":"22222222-2222-4222-8222-222222222222","seqId":19,"projectId":"$later","kind":"renamed","name":"Moved","createdAt":"$CHAT_DATE"}""",
                        """{"id":"33333333-3333-4333-8333-333333333333","seqId":20,"projectId":"$created","kind":"created","name":"Tie","sortOrder":"Zz","createdAt":"$CHAT_DATE"}""",
                    )
                },
            )
        val confirmed = sync(reader).synchronize(cached).checkpoint
        val ranked = replayProjects(confirmed)
        assertEquals(listOf("Moved", "Tie", "Old"), ranked.map { it.name })
        assertEquals("Zz", ranked.first().sortOrder)
        assertEquals("2026-11-14T00:00:00Z", ranked.first().createdAt)
        val actual =
            replayProjects(
                Json.decodeFromString<ProjectCheckpoint>(
                    Json.encodeToString(ProjectCheckpoint.serializer(), confirmed),
                ),
            )
        assertEquals(ranked, actual)
    }

    @Test
    fun signedSnapshotAndTailPreserveCreatedOrderAndApplyRenamesAndDeletes() = runTest {
        val reader =
            Reader(
                snapshot = { ProjectSnapshotVariant2(archiveUrl, CHAT_EVENT, 17) },
                archive = {
                    ProjectArchive(
                        listOf(ConfirmedProject(CHAT_PROJECT, "Before", CHAT_DATE, CHAT_DATE)),
                        CHAT_EVENT,
                        17,
                    )
                },
                events = {
                    projectEventsPage(
                        """{"id":"77777777-7777-4777-8777-777777777777","seqId":23,"projectId":"$CHAT_PROJECT","kind":"renamed","name":"After","createdAt":"2026-11-14T00:00:00Z"}""",
                    )
                },
            )
        val projectSync = sync(reader)
        val confirmed = projectSync.synchronize(null).checkpoint
        assertEquals(23L, confirmed.cursor.seqId)
        val project = replayProjects(confirmed).single()
        assertEquals("After", project.name)
        assertEquals(CHAT_DATE, project.createdAt)
        assertEquals("2026-11-14T00:00:00Z", project.updatedAt)
        assertEquals(listOf("snapshot", "archive:$archiveUrl", "events:17"), reader.calls)

        reader.events = {
            projectEventsPage(
                """{"id":"88888888-8888-4888-8888-888888888888","seqId":29,"projectId":"$CHAT_PROJECT","kind":"deleted","name":null,"createdAt":"2026-11-15T00:00:00Z"}""",
            )
        }
        assertTrue(replayProjects(projectSync.synchronize(confirmed).checkpoint).isEmpty())
    }

    @Test
    fun validZeroCursorCatchesUpWithoutDependingOnAnotherSnapshot() = runTest {
        val cached =
            ProjectCheckpoint(
                ProjectArchive(
                    listOf(ConfirmedProject(CHAT_PROJECT, "Before", CHAT_DATE, CHAT_DATE)),
                    null,
                    0,
                ),
            )
        val reader =
            Reader(
                snapshot = { throw httpError(503) },
                events = {
                    projectEventsPage(
                        """{"id":"$CHAT_EVENT","seqId":17,"projectId":"$CHAT_PROJECT","kind":"renamed","name":"After","createdAt":"$CHAT_DATE"}""",
                    )
                },
            )
        val confirmed = sync(reader).synchronize(cached).checkpoint
        assertEquals("After", replayProjects(confirmed).single().name)
        assertEquals(listOf("events:0"), reader.calls)
    }

    @Test
    fun compactedZeroCursorRebuildsFromTheServerInsteadOfMissingProjects() = runTest {
        val cached = ProjectCheckpoint(ProjectArchive(emptyList(), null, 0))
        val reader =
            Reader(
                snapshot = {
                    ProjectSnapshotVariant1(
                        listOf(
                            ProjectSnapshotVariant1ProjectsItem(
                                CHAT_PROJECT,
                                "Research",
                                CHAT_DATE,
                                CHAT_DATE,
                            ),
                        ),
                        CHAT_EVENT,
                        17,
                    )
                },
                events = { since ->
                    if (since == 0L) throw httpError(410) else projectEventsPage()
                },
            )
        val confirmed = sync(reader).synchronize(cached).checkpoint
        assertEquals("Research", replayProjects(confirmed).single().name)
        assertEquals(listOf("events:0", "snapshot", "events:17"), reader.calls)
    }

    @Test
    fun expiredProjectsRebuildAfterProgressAndReplayTheCanonicalEventNameWithoutExtraLimits() =
        runTest {
            var snapshotSeq = 20L
            val name = "x".repeat(200)
            val reader =
                Reader(
                    snapshot = {
                        snapshotSeq += 20L
                        ProjectSnapshotVariant1(
                            listOf(
                                ProjectSnapshotVariant1ProjectsItem(
                                    CHAT_PROJECT,
                                    "Before",
                                    CHAT_DATE,
                                    CHAT_DATE,
                                ),
                            ),
                            "00000000-0000-4000-8000-${snapshotSeq.toString().padStart(12, '0')}",
                            snapshotSeq,
                        )
                    },
                    events = { since ->
                        if (since == 17L || since == 41L) throw httpError(410)
                        val next = since + 1L
                        projectEventsPage(
                            """{"id":"00000000-0000-4000-8000-${next.toString().padStart(12, '0')}","seqId":$next,"projectId":"$CHAT_PROJECT","kind":"renamed","name":"$name","createdAt":"$CHAT_DATE"}""",
                            hasMore = next == 41L,
                        )
                    },
                )
            val cached = ProjectCheckpoint(ProjectArchive(emptyList(), CHAT_EVENT, 17))
            val projectSync = sync(reader)
            val confirmed = projectSync.synchronize(cached).checkpoint
            assertEquals(61L, confirmed.cursor.seqId)
            assertEquals(name, replayProjects(confirmed).single().name)

            reader.events = { throw httpError(410) }
            val error = expectFailure<ApiFailure.Http> { projectSync.synchronize(null) }
            assertEquals(410, error.status)
        }

    private class Reader(
        var snapshot: suspend () -> ProjectSnapshot = {
            ProjectSnapshotVariant1(emptyList(), null, 0)
        },
        var archive: suspend (String) -> ProjectArchive = { ProjectArchive(emptyList(), null, 0) },
        var events: suspend (Long) -> ProjectEvents = {
            ProjectEvents(emptyList(), hasMore = false)
        },
    ) : ProjectMetadataReader {
        val calls = mutableListOf<String>()

        override suspend fun projectSnapshot(): ProjectSnapshot {
            calls += "snapshot"
            return snapshot()
        }

        override suspend fun projectArchive(url: String): ProjectArchive {
            calls += "archive:$url"
            return archive(url)
        }

        override suspend fun projectEvents(since: Long): ProjectEvents {
            calls += "events:$since"
            return events(since)
        }
    }
}
