package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.*
import ai.okou.android.artifacts.parseArtifactTimestamp
import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class ChatSyncPerformanceTest {
    private val json = Json { ignoreUnknownKeys = true }

    private fun uuid(i: Int) = "00000000-0000-4000-8000-${i.toString().padStart(12, '0')}"

    private fun pad2(v: Int) = v.toString().padStart(2, '0')

    private fun eventsJson(vararg wires: String) =
        """{"events":[${wires.joinToString(",")}],"hasMore":false}"""

    private fun decodeEvents(vararg wires: String) =
        json.decodeFromString<ChatEvents>(eventsJson(*wires)).events

    private fun ev(
        seq: Int,
        thread: String = CHAT_PERSONAL,
        kind: String = "created",
        title: String = "Personal chat",
        extra: String = "",
        at: String? = null,
    ): String {
        val raw = chatEventWire(uuid(seq), seq.toLong(), thread, kind, extra, title)
        return if (at != null) raw.replace(CHAT_DATE, at) else raw
    }

    private fun chatRow(
        id: String,
        title: String,
        ts: String = CHAT_DATE,
        projectId: String? = null,
        pinnedAt: String? = null,
        pinOrder: String? = null,
        archived: Boolean = false,
        muted: Boolean = false,
    ) =
        ConfirmedChat(
            id = id,
            projectId = projectId,
            title = title,
            createdAt = ts,
            updatedAt = ts,
            sortAt = ts,
            pinnedAt = pinnedAt,
            pinOrder = pinOrder,
            archived = archived,
            renamedAt = null,
            hidden = false,
            muted = muted,
        )

    private fun assertIncompatible(msg: String = "", block: () -> Unit) {
        val _ = assertThrows(msg, ApiFailure.IncompatibleResponse::class.java) { block() }
    }

    private suspend fun assertSuspendIncompatible(msg: String = "", block: suspend () -> Unit) {
        val error = runCatching { block() }.exceptionOrNull()
        assertTrue("$msg: $error", error is ApiFailure.IncompatibleResponse)
    }

    private fun referenceChatTimestamp(value: String): ChatTimestamp {
        val match =
            checkNotNull(
                Regex(
                        "(\\d{4}-\\d{2}-\\d{2})[T ](\\d{2}:\\d{2}:\\d{2})(?:\\.(\\d+))?(Z|[+-]\\d{2}:?\\d{2})?",
                    )
                    .matchEntire(value),
            )
        val fraction = match.groupValues[3].take(3).padEnd(3, '0')
        val zone =
            match.groupValues[4]
                .ifEmpty { "Z" }
                .let { if (it.length == 5) "${it.take(3)}:${it.takeLast(2)}" else it }
        val text = "${match.groupValues[1]}T${match.groupValues[2]}.$fraction$zone"
        val parser =
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US).apply {
                isLenient = false
                timeZone = TimeZone.getTimeZone("UTC")
            }
        val pos = ParsePosition(0)
        val date = checkNotNull(parser.parse(text, pos))
        assertEquals(text.length, pos.index)
        return ChatTimestamp(date.time, match.groupValues[3].drop(3).trimEnd('0'))
    }

    @Test
    fun chatTimestampMatchesReferenceParserAcrossValidEdgeCasesAndSubMillisecondOrdering() {
        val samples =
            listOf(
                "1900-03-01T00:00:00Z",
                "1969-12-31T23:59:59.000Z",
                "1969-12-31T23:59:59.001Z",
                "1969-12-31T23:59:59.999Z",
                "1970-01-01T00:00:00Z",
                "1970-01-01T00:00:00.000Z",
                "2000-02-29T12:34:56.789Z",
                "2024-02-29T23:59:59.5Z",
                "2026-11-13 00:00:00",
                "2026-11-13 00:00:00.1",
                "2026-11-13 00:00:00.12",
                "2026-11-13 00:00:00.123000",
                "2026-11-13 00:00:00.123450",
                "2026-11-13T08:00:00+0800",
                "2026-11-13T08:00:00+08:00",
                "2026-11-12T18:30:00-05:30",
                "2026-11-13T00:00:00-00:00",
                "2026-11-13T00:00:00+0000",
                "2026-11-13T23:59:59.999+14:00",
                "2026-11-13T00:00:00.001-12:00",
                "9999-12-31T23:59:59.999Z",
            )
        for (sample in samples) {
            val expected = referenceChatTimestamp(sample)
            assertEquals(sample, expected, chatTimestamp(sample))
            assertEquals(sample, expected.milliseconds, chatTime(sample))
            assertEquals(sample, expected.milliseconds, parseArtifactTimestamp(sample))
        }
        assertEquals(
            chatTime("2026-11-13T00:00:59.999Z"),
            chatTime("2026-11-13T23:59:59.999+23:59"),
        )
        assertEquals(
            chatTime("2026-11-13T23:59:00.001Z"),
            chatTime("2026-11-13T00:00:00.001-23:59"),
        )
        assertEquals(
            chatTime("2026-11-13T00:00:59.999Z"),
            parseArtifactTimestamp("2026-11-13T23:59:59.999+23:59"),
        )
        assertEquals(0L, chatTime("1970-01-01T00:00:00Z"))
        assertEquals(-1L, chatTime("1969-12-31T23:59:59.999Z"))
        assertEquals(-62_135_596_800_000L, chatTime("0001-01-01T00:00:00Z"))
        assertEquals("", chatTimestamp("2026-11-13T00:00:00.123000Z").subMillisecond)
        assertEquals(
            chatTimestamp("2026-11-13T00:00:00.12345Z"),
            chatTimestamp("2026-11-13T00:00:00.1234500Z"),
        )
        val ordered =
            listOf(
                "1969-12-31T23:59:59.000001Z",
                "1969-12-31T23:59:59.000002Z",
                "1969-12-31T23:59:59.001Z",
                "2026-11-13T00:00:00.000001Z",
                "2026-11-13T00:00:00.000002Z",
                "2026-11-13T00:00:00.00001Z",
                "2026-11-13T00:00:00.0001Z",
                "2026-11-13T00:00:00.001Z",
            )
        for (i in 0 until ordered.lastIndex) {
            assertTrue(
                "${ordered[i]} < ${ordered[i + 1]}",
                chatTimestamp(ordered[i]) < chatTimestamp(ordered[i + 1]),
            )
        }
    }

    @Test
    fun chatTimestampAndArtifactTimestampRejectMalformedInputs() {
        for (value in
            listOf(
                "",
                "2026-11-13",
                "2026-11-13T00:00:0",
                "0000-01-01T00:00:00Z",
                "2026-00-13T00:00:00Z",
                "2026-13-13T00:00:00Z",
                "2026-11-00T00:00:00Z",
                "2026-04-31T00:00:00Z",
                "2026-02-29T00:00:00Z",
                "1900-02-29T00:00:00Z",
                "2100-02-29T00:00:00Z",
                "2026-11-13t00:00:00Z",
                "2026-11-13T24:00:00Z",
                "2026-11-13T23:60:00Z",
                "2026-11-13T23:59:60Z",
                "2026-11-13T00:00:00.",
                "2026-11-13T00:00:00.Z",
                "2026-11-13T00:00:00z",
                "2026-11-13T00:00:00+08",
                "2026-11-13T00:00:00+08:00:00",
                "2026-11-13T00:00:00+24:00",
                "2026-11-13T00:00:00-24:00",
                "2026-11-13T00:00:00+01:60",
                "2026-11-13T00:00:00+08:00Z",
                "2026-11-13T00:00:00.000Z extra",
                "2026-11-13T00:00:00.12aZ",
                "\u0662\u0660\u0662\u0666-11-13T00:00:00Z",
            )) {
            assertIncompatible(value) { chatTimestamp(value) }
            assertIncompatible(value) { chatTime(value) }
            assertIncompatible(value) { parseArtifactTimestamp(value) }
        }
    }

    @Test
    fun isChatIdAndRealtimeChangesValidateUuidShapeExactly() {
        for (id in
            listOf(
                CHAT_PERSONAL,
                "ABCDEF01-2345-6789-abcd-ef0123456789",
                "00000000-0000-0000-0000-000000000000",
            )) {
            assertTrue(id, isChatId(id))
            requireChatId(id)
            assertEquals(
                id,
                ChatChanges(messageThreads = setOf(id)),
                chatChanges("chatThreadMessageCreated:$id"),
            )
        }
        for (id in
            listOf(
                "",
                CHAT_PERSONAL.dropLast(1),
                "${CHAT_PERSONAL}0",
                CHAT_PERSONAL.replace('-', '_'),
                "gggggggg-0000-4000-8000-000000000000",
                "00000000-0000-4000-8000-00000000000-",
                "000000000000-4000-8000-0000000000000",
            )) {
            assertFalse(id, isChatId(id))
            assertIncompatible(id) { requireChatId(id) }
            assertNull(id, chatChanges("chatThreadMessageCreated:$id"))
        }
    }

    @Test
    fun checkpointCopyAndIncomingSyncEventsStillEnforceFullWireValidation() = runTest {
        val baseRow = chatRow(CHAT_PERSONAL, "Base", projectId = CHAT_PROJECT)
        val cursor = ChatCursor(CHAT_EVENT, 10)
        val validChat = ChatCheckpoint(ChatArchive(listOf(baseRow)), cursor, emptyList(), cursor)
        validChat.validate()

        // Mutating via copy() or deserializing JSON resets validation and catches malformed data.
        assertIncompatible {
            validChat
                .copy(archive = ChatArchive(listOf(baseRow.copy(sortAt = "bad-date"))))
                .validate()
        }
        assertIncompatible {
            json
                .decodeFromString<ChatCheckpoint>(
                    json.encodeToString(validChat).replace(CHAT_PERSONAL, "not-a-uuid"),
                )
                .validate()
        }

        // ChatListSync preserves checkpoint identity when unchanged and rejects malformed incoming
        // event fields even on an already-validated cache.
        ChatListApiFixture().use { fixture ->
            fixture.events = { jsonResponse(eventsJson()) }
            val unchanged = ChatListSync(fixture.service).synchronize(validChat)
            assertFalse(unchanged.changed)
            assertSame(validChat, unchanged.checkpoint)
            for (bad in
                listOf(
                    ev(11, "not-a-uuid", "renamed"),
                    ev(11, kind = "project_updated", extra = ""","projectId":"not-a-uuid""""),
                    ev(11, kind = "renamed", at = "2026-02-29T00:00:00Z"),
                )) {
                fixture.events = { jsonResponse(eventsJson(bad)) }
                assertSuspendIncompatible(bad) {
                    ChatListSync(fixture.service).synchronize(validChat)
                }
            }

            // ProjectSync validates incoming projectId and preserves checkpoint identity when
            // unchanged.
            fun projectArchive(name: String) =
                ProjectArchive(
                    listOf(ConfirmedProject(CHAT_PROJECT, name, CHAT_DATE, CHAT_DATE)),
                    CHAT_EVENT,
                    10,
                )
            val validProject = ProjectCheckpoint(projectArchive("Work"))
            validProject.validate()
            assertIncompatible { validProject.copy(archive = projectArchive("   ")).validate() }
            fixture.projectEvents = { jsonResponse(eventsJson()) }
            val sameProject = ProjectSync(fixture.service).synchronize(validProject)
            assertFalse(sameProject.changed)
            assertSame(validProject, sameProject.checkpoint)
            fixture.projectEvents = {
                jsonResponse(
                    eventsJson(
                        """{"id":"${uuid(11)}","seqId":11,"projectId":"not-a-uuid","kind":"renamed","name":"Renamed","createdAt":"$CHAT_DATE"}""",
                    ),
                )
            }
            assertSuspendIncompatible { ProjectSync(fixture.service).synchronize(validProject) }
        }

        // HistoryCheckpoint rejects invalid copy mutations and preserves validation on
        // withoutReplaced().
        val row1 = HistoryEvent.decode(historyEventWire(HISTORY_LAST_EVENT, 10))
        val validHistory =
            HistoryCheckpoint(CHAT_PERSONAL, listOf(row1), HistoryCursor(row1.id, row1.seqId), true)
        validHistory.validate()
        val persisted = validHistory.withoutReplaced()
        assertFalse(persisted.replaced)
        persisted.validate()
        assertIncompatible { validHistory.copy(cursor = HistoryCursor(row1.id, 999)).validate() }
    }

    @Test
    fun incrementalReplayMatchesFullReplayAcrossAllEventKindsAndDeferredUpdates() {
        val archiveRows =
            (1..120).map { i ->
                val ts = "2026-11-13T00:${pad2(i / 60)}:${pad2(i % 60)}.000Z"
                chatRow(
                    uuid(i),
                    "Chat $i",
                    ts,
                    projectId = if (i % 5 == 0) CHAT_PROJECT else null,
                    pinnedAt = if (i in listOf(3, 17, 42)) ts else null,
                    pinOrder = if (i == 17) "a0" else null,
                    archived = i % 11 == 0,
                    muted = i % 13 == 0,
                )
            }
        val deferredId = uuid(9001)
        val tieId = uuid(9002)
        val snapshotCursor = ChatCursor(uuid(500), 500)
        // Initial checkpoint already carries deferred metadata updates for a thread not yet
        // created.
        val modelExtra =
            ""","selectedModel":"codex/test","modelSettingsPatch":{"model":"codex/test","effort":"high"}"""
        val initialEvents =
            decodeEvents(
                ev(
                    501,
                    deferredId,
                    "project_updated",
                    extra = ""","projectId":"$CHAT_PROJECT"""",
                    at = "2026-11-13T05:00:01.000Z",
                ),
                ev(
                    502,
                    deferredId,
                    "service_tier_updated",
                    extra = ""","serviceTier":"ultrafast"""",
                    at = "2026-11-13T05:00:02.000Z",
                ),
                ev(
                    503,
                    deferredId,
                    "model_selection_updated",
                    extra = modelExtra,
                    at = "2026-11-13T05:00:03.000Z",
                ),
            )
        var currentCheckpoint =
            ChatCheckpoint(
                ChatArchive(archiveRows),
                snapshotCursor,
                initialEvents,
                initialEvents.last().cursor(),
            )
        var currentRows = replayChatList(currentCheckpoint)

        val steps =
            listOf(
                // 1. In-place rename on unpinned row (sortAt unchanged).
                listOf(ev(504, uuid(10), "renamed", "Renamed 10", at = "2026-11-13T01:00:00.000Z")),
                // 2. In-place pinOrder update + unpin on pinned rows (sortAt unchanged).
                listOf(
                    ev(505, uuid(3), "sort_touched", extra = ""","pinOrder":"Zz""""),
                    ev(506, uuid(42), "unpinned"),
                ),
                // 3. SORT_TOUCHED bumping an old row to top + ignoring older sort_touched.
                listOf(
                    ev(507, uuid(1), "sort_touched", at = "2026-11-13T06:00:00.000005Z"),
                    ev(508, uuid(120), "sort_touched", at = "2026-11-12T00:00:00.000Z"),
                ),
                // 4. CREATED consuming deferred pending updates across incremental boundaries + tie
                // timestamp.
                listOf(
                    ev(509, deferredId, "created", "Deferred", at = "2026-11-13T05:00:00.000Z"),
                    ev(510, tieId, "created", "Tied", at = "2026-11-13T06:00:00.000005Z"),
                ),
                // 5. Pin new chat, archive/unarchive, mute, hidden, computerUseHost update.
                listOf(
                    ev(511, deferredId, "pinned", extra = ""","pinOrder":"a1""""),
                    ev(512, uuid(20), "archived"),
                    ev(513, uuid(21), "sort_touched", extra = ""","muted":true"""),
                    ev(
                        514,
                        uuid(22),
                        "computer_use_host_updated",
                        extra = ""","computerUseHostId":"host-1","cloudBrowserEnabled":true""",
                    ),
                ),
                // 6. Delete + recreate same thread ID + no-op update on absent thread.
                listOf(
                    ev(515, uuid(50), "deleted"),
                    ev(516, uuid(50), "created", "Recreated", at = "2026-11-13T07:00:00.000Z"),
                    ev(517, uuid(9999), "renamed", "Ghost"),
                ),
                // 7. Delete only.
                listOf(ev(518, uuid(17), "deleted")),
            )

        steps.forEachIndexed { index, stepWires ->
            val nextEvents = currentCheckpoint.events + decodeEvents(*stepWires.toTypedArray())
            val nextCheckpoint =
                currentCheckpoint.copy(events = nextEvents, cursor = nextEvents.last().cursor())
            val incremental = replayChatList(nextCheckpoint, currentCheckpoint, currentRows)
            assertEquals("step ${index + 1}", replayChatList(nextCheckpoint), incremental)
            currentCheckpoint = nextCheckpoint
            currentRows = incremental
        }

        val deferred = currentRows.byRecency.single { it.id == deferredId }
        assertEquals(CHAT_PROJECT, deferred.projectId)
        assertEquals("codex/test", deferred.selectedModel)
        assertEquals("ULTRAFAST", deferred.serviceTier?.name)
        assertTrue(currentRows.pending.isEmpty())
    }

    @Test
    fun largeEighteenThousandThreadIncrementalSyncAndReplayMatchFullReplay() = runTest {
        val archiveRows =
            (1..18_000).map { i ->
                val ts =
                    "2026-10-${pad2(1 + i % 28)}T${pad2(i / 28 % 24)}:${pad2(i / (28 * 24) % 60)}:${pad2(i % 60)}.000Z"
                chatRow(
                    uuid(i),
                    "Thread $i",
                    ts,
                    pinnedAt = if (i == 1) ts else null,
                    pinOrder = if (i == 1) "a0" else null,
                )
            }
        val baseCursor = ChatCursor(uuid(50_000), 50_000)
        val cached = ChatCheckpoint(ChatArchive(archiveRows), baseCursor, emptyList(), baseCursor)
        val baseRows = replayChatList(cached)

        ChatListApiFixture().use { fixture ->
            val touchedAt = "2026-11-15T12:00:00.000Z"
            fixture.events = {
                jsonResponse(eventsJson(ev(50_001, uuid(2), "sort_touched", at = touchedAt)))
            }
            val result = ChatListSync(fixture.service).synchronize(cached)
            assertTrue(result.changed)
            val incremental = replayChatList(result.checkpoint, cached, baseRows)
            assertEquals(replayChatList(result.checkpoint), incremental)
            assertEquals(uuid(2), incremental.byRecency.first().id)
            assertEquals(uuid(1), incremental.threads.first().id)

            // Verify small-set lookup helpers and canMarkAllRead across 18k rows.
            fun unread(id: String) =
                Indicators(mapOf(id to IndicatorsThreadsValue.UNREAD), mapOf(id to touchedAt))
            val missingId = uuid(99_999)
            val state =
                ChatListUiState(
                    threads = incremental.threads,
                    threadsByRecency = incremental.byRecency,
                    indicators = unread(missingId),
                )
            assertTrue(state.canMarkAllRead())
            val mutedThreads =
                incremental.threads.map { if (it.id == uuid(2)) it.copy(muted = true) else it }
            assertFalse(
                state.copy(threads = mutedThreads, indicators = unread(uuid(2))).canMarkAllRead(),
            )
            assertEquals(
                setOf(uuid(1), uuid(2)),
                findPresentChatIds(incremental.threads, setOf(uuid(1), uuid(2), missingId)),
            )
            assertEquals(
                setOf(uuid(2)),
                findChatsByIds(incremental.byRecency, setOf(uuid(2), missingId)).keys,
            )
        }
    }

    @Test
    fun projectOrderingPrecomputesKeysAndMatchesUtf8ByteOrder() {
        fun project(
            i: Int,
            name: String,
            createdAt: String = CHAT_DATE,
            sortOrder: String? = null,
        ) = ConfirmedProject(uuid(i), name, createdAt, CHAT_DATE, sortOrder = sortOrder)

        val single = project(1, "Only")
        assertEquals(listOf(single), listOf(single).inProjectOrder())
        assertTrue(emptyList<ConfirmedProject>().inProjectOrder().isEmpty())

        val ordered =
            listOf(
                    project(21, "NonAscii", sortOrder = "\u00E9"),
                    project(11, "Newer", "2026-11-13T08:00:01+08:00"),
                    project(20, "TieHigh", sortOrder = "a0"),
                    project(10, "Older", "2026-11-13T00:00:00Z"),
                    project(19, "TieLow", sortOrder = "a0"),
                    project(12, "Early", sortOrder = "Zz"),
                )
                .inProjectOrder()
        assertEquals(
            listOf("Early", "TieLow", "TieHigh", "Older", "Newer", "NonAscii"),
            ordered.map { it.name },
        )
    }

    @Test
    fun conversationHistorySyncPreservesValidatedCheckpointWhenUnchangedAndAppendsIncrementally() =
        runTest {
            fun row(seq: Long, id: String = uuid(seq.toInt())) =
                HistoryEvent.decode(historyEventWire(id, seq))
            val row1 = row(10)
            val row2 = row(11)
            val cached = HistoryCheckpoint(CHAT_PERSONAL, listOf(row1), HistoryCursor(row1.id, 10))
            cached.validate()

            var nextPage = HistoryPage(emptyList(), cached.cursor, false)
            val service =
                object : TestChatService() {
                    override suspend fun historyRows(threadId: String, cursor: HistoryCursor) =
                        nextPage
                }
            assertSame(cached, ConversationHistorySync(service).synchronize(CHAT_PERSONAL, cached))

            nextPage = HistoryPage(listOf(row2), HistoryCursor(row2.id, 11), false)
            val appended = ConversationHistorySync(service).synchronize(CHAT_PERSONAL, cached)
            assertEquals(listOf(row1, row2), appended.rows)
            assertEquals(HistoryCursor(row2.id, 11), appended.cursor)
            appended.validate()

            nextPage = HistoryPage(listOf(row(12, uuid(10))), HistoryCursor(uuid(10), 12), false)
            assertSuspendIncompatible {
                ConversationHistorySync(service).synchronize(CHAT_PERSONAL, cached)
            }
        }
}
