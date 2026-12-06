package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_EVENT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CHAT_PROJECT
import ai.okou.android.ChatListApiFixture
import ai.okou.android.HISTORY_LAST_EVENT
import ai.okou.android.TestChatService
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.ChatArchive
import ai.okou.android.api.generated.ChatEvents
import ai.okou.android.api.generated.Indicators
import ai.okou.android.api.generated.IndicatorsThreadsValue
import ai.okou.android.api.generated.ProjectArchive
import ai.okou.android.artifacts.parseArtifactTimestamp
import ai.okou.android.chatEventWire
import ai.okou.android.historyEventWire
import ai.okou.android.jsonResponse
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

    private fun uuid(index: Int): String =
        "00000000-0000-4000-8000-${index.toString().padStart(12, '0')}"

    private fun referenceChatTimestamp(value: String): ChatTimestamp {
        val pattern =
            Regex(
                "(\\d{4}-\\d{2}-\\d{2})[T ](\\d{2}:\\d{2}:\\d{2})(?:\\.(\\d+))?(Z|[+-]\\d{2}:?\\d{2})?",
            )
        val match = checkNotNull(pattern.matchEntire(value))
        val fraction = match.groupValues[3].take(3).padEnd(3, '0')
        val zone =
            match.groupValues[4]
                .ifEmpty { "Z" }
                .let { if (it.length == 5) it.take(3) + ":" + it.takeLast(2) else it }
        val text = "${match.groupValues[1]}T${match.groupValues[2]}.$fraction$zone"
        val parser =
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US).apply {
                isLenient = false
                timeZone = TimeZone.getTimeZone("UTC")
            }
        val position = ParsePosition(0)
        val date = checkNotNull(parser.parse(text, position))
        assertEquals(text.length, position.index)
        return ChatTimestamp(date.time, match.groupValues[3].drop(3).trimEnd('0'))
    }

    private fun decodeEvents(vararg events: String) =
        json
            .decodeFromString<ChatEvents>(
                """{"events":[${events.joinToString(",")}],"hasMore":false}""",
            )
            .events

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
        for (index in 0 until ordered.lastIndex) {
            assertTrue(
                "${ordered[index]} < ${ordered[index + 1]}",
                chatTimestamp(ordered[index]) < chatTimestamp(ordered[index + 1]),
            )
        }
    }

    @Test
    fun chatTimestampAndArtifactTimestampRejectMalformedInputs() {
        val invalid =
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
            )
        for (value in invalid) {
            assertThrows(value, ApiFailure.IncompatibleResponse::class.java) {
                chatTimestamp(value)
            }
            assertThrows(value, ApiFailure.IncompatibleResponse::class.java) { chatTime(value) }
            assertThrows(value, ApiFailure.IncompatibleResponse::class.java) {
                parseArtifactTimestamp(value)
            }
        }
    }

    @Test
    fun isChatIdAndRealtimeChangesValidateUuidShapeExactly() {
        val valid =
            listOf(
                CHAT_PERSONAL,
                "ABCDEF01-2345-6789-abcd-ef0123456789",
                "00000000-0000-0000-0000-000000000000",
            )
        for (id in valid) {
            assertTrue(id, isChatId(id))
            requireChatId(id)
            assertEquals(
                ChatChanges(messageThreads = setOf(id)),
                chatChanges("chatThreadMessageCreated:$id"),
            )
        }
        val invalid =
            listOf(
                "",
                CHAT_PERSONAL.dropLast(1),
                "${CHAT_PERSONAL}0",
                CHAT_PERSONAL.replace('-', '_'),
                "gggggggg-0000-4000-8000-000000000000",
                "00000000-0000-4000-8000-00000000000-",
                "000000000000-4000-8000-0000000000000",
            )
        for (id in invalid) {
            assertFalse(id, isChatId(id))
            assertThrows(id, ApiFailure.IncompatibleResponse::class.java) { requireChatId(id) }
            assertNull(id, chatChanges("chatThreadMessageCreated:$id"))
        }
    }

    @Test
    fun checkpointCopyAndIncomingSyncEventsStillEnforceFullWireValidation() = runTest {
        val baseRow =
            ConfirmedChat(
                id = CHAT_PERSONAL,
                projectId = CHAT_PROJECT,
                title = "Base",
                createdAt = CHAT_DATE,
                updatedAt = CHAT_DATE,
                sortAt = CHAT_DATE,
                pinnedAt = null,
                archived = false,
                renamedAt = null,
            )
        val cursor = ChatCursor(CHAT_EVENT, 10)
        val validChat = ChatCheckpoint(ChatArchive(listOf(baseRow)), cursor, emptyList(), cursor)
        validChat.validate()

        // Mutating via copy() or deserializing JSON resets validation and catches malformed data.
        assertThrows(ApiFailure.IncompatibleResponse::class.java) {
            validChat
                .copy(archive = ChatArchive(listOf(baseRow.copy(sortAt = "bad-date"))))
                .validate()
        }
        assertThrows(ApiFailure.IncompatibleResponse::class.java) {
            json
                .decodeFromString<ChatCheckpoint>(
                    json.encodeToString(validChat).replace(CHAT_PERSONAL, "not-a-uuid"),
                )
                .validate()
        }

        // ChatListSync preserves checkpoint identity when unchanged and rejects malformed incoming
        // event fields even on an already-validated cache.
        ChatListApiFixture().use { fixture ->
            fixture.events = { jsonResponse("""{"events":[],"hasMore":false}""") }
            val unchanged = ChatListSync(fixture.service).synchronize(validChat)
            assertFalse(unchanged.changed)
            assertSame(validChat, unchanged.checkpoint)
        }
        for (badEvent in
            listOf(
                chatEventWire(id = uuid(11), seq = 11, thread = "not-a-uuid", kind = "renamed"),
                chatEventWire(
                    id = uuid(11),
                    seq = 11,
                    kind = "project_updated",
                    extra = ",\"projectId\":\"not-a-uuid\"",
                ),
                chatEventWire(id = uuid(11), seq = 11, kind = "renamed")
                    .replace(CHAT_DATE, "2026-02-29T00:00:00Z"),
            )) {
            ChatListApiFixture().use { fixture ->
                fixture.events = { jsonResponse("""{"events":[$badEvent],"hasMore":false}""") }
                assertTrue(
                    runCatching { ChatListSync(fixture.service).synchronize(validChat) }
                        .exceptionOrNull() is ApiFailure.IncompatibleResponse,
                )
            }
        }

        // ProjectSync validates incoming projectId and preserves checkpoint identity when
        // unchanged.
        val validProject =
            ProjectCheckpoint(
                ProjectArchive(
                    listOf(ConfirmedProject(CHAT_PROJECT, "Work", CHAT_DATE, CHAT_DATE)),
                    CHAT_EVENT,
                    10,
                ),
            )
        validProject.validate()
        assertThrows(ApiFailure.IncompatibleResponse::class.java) {
            validProject
                .copy(
                    archive =
                        ProjectArchive(
                            listOf(ConfirmedProject(CHAT_PROJECT, "   ", CHAT_DATE, CHAT_DATE)),
                            CHAT_EVENT,
                            10,
                        ),
                )
                .validate()
        }
        ChatListApiFixture().use { fixture ->
            fixture.projectEvents = { jsonResponse("""{"events":[],"hasMore":false}""") }
            val unchanged = ProjectSync(fixture.service).synchronize(validProject)
            assertFalse(unchanged.changed)
            assertSame(validProject, unchanged.checkpoint)

            fixture.projectEvents = {
                jsonResponse(
                    """{"events":[{"id":"${uuid(11)}","seqId":11,"projectId":"not-a-uuid","kind":"renamed","name":"Renamed","createdAt":"$CHAT_DATE"}],"hasMore":false}""",
                )
            }
            assertTrue(
                runCatching { ProjectSync(fixture.service).synchronize(validProject) }
                    .exceptionOrNull() is ApiFailure.IncompatibleResponse,
            )
        }

        // HistoryCheckpoint rejects invalid copy mutations and preserves validation on
        // withoutReplaced().
        val row1 = HistoryEvent.decode(historyEventWire(id = HISTORY_LAST_EVENT, seq = 10))
        val validHistory =
            HistoryCheckpoint(
                CHAT_PERSONAL,
                listOf(row1),
                HistoryCursor(row1.id, row1.seqId),
                replaced = true,
            )
        validHistory.validate()
        val persistedHistory = validHistory.withoutReplaced()
        assertFalse(persistedHistory.replaced)
        persistedHistory.validate()
        assertThrows(ApiFailure.IncompatibleResponse::class.java) {
            validHistory.copy(cursor = HistoryCursor(row1.id, 999)).validate()
        }
    }

    @Test
    fun incrementalReplayMatchesFullReplayAcrossAllEventKindsAndDeferredUpdates() {
        val baseCount = 120
        val archiveRows =
            (1..baseCount).map { i ->
                val minute = (i / 60).toString().padStart(2, '0')
                val second = (i % 60).toString().padStart(2, '0')
                val ts = "2026-11-13T00:$minute:$second.000Z"
                ConfirmedChat(
                    id = uuid(i),
                    projectId = if (i % 5 == 0) CHAT_PROJECT else null,
                    title = "Chat $i",
                    createdAt = ts,
                    updatedAt = ts,
                    sortAt = ts,
                    pinnedAt = if (i in listOf(3, 17, 42)) ts else null,
                    pinOrder = if (i == 17) "a0" else null,
                    archived = i % 11 == 0,
                    renamedAt = null,
                    hidden = false,
                    muted = i % 13 == 0,
                )
            }
        val deferredId = uuid(9001)
        val tieId = uuid(9002)
        val snapshotCursor = ChatCursor(uuid(500), 500)
        // Initial checkpoint already carries deferred metadata updates for a thread not yet
        // created.
        val initialEvents =
            decodeEvents(
                chatEventWire(
                        id = uuid(501),
                        seq = 501,
                        thread = deferredId,
                        kind = "project_updated",
                        extra = ",\"projectId\":\"$CHAT_PROJECT\"",
                    )
                    .replace(CHAT_DATE, "2026-11-13T05:00:01.000Z"),
                chatEventWire(
                        id = uuid(502),
                        seq = 502,
                        thread = deferredId,
                        kind = "service_tier_updated",
                        extra = ",\"serviceTier\":\"ultrafast\"",
                    )
                    .replace(CHAT_DATE, "2026-11-13T05:00:02.000Z"),
                chatEventWire(
                        id = uuid(503),
                        seq = 503,
                        thread = deferredId,
                        kind = "model_selection_updated",
                        extra =
                            ",\"selectedModel\":\"codex/test\",\"modelSettingsPatch\":{\"model\":\"codex/test\",\"effort\":\"high\"}",
                    )
                    .replace(CHAT_DATE, "2026-11-13T05:00:03.000Z"),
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
                listOf(
                    chatEventWire(
                            id = uuid(504),
                            seq = 504,
                            thread = uuid(10),
                            kind = "renamed",
                            title = "Renamed 10",
                        )
                        .replace(CHAT_DATE, "2026-11-13T01:00:00.000Z"),
                ),
                // 2. In-place pinOrder update + unpin on pinned rows (sortAt unchanged).
                listOf(
                    chatEventWire(
                        id = uuid(505),
                        seq = 505,
                        thread = uuid(3),
                        kind = "sort_touched",
                        extra = ",\"pinOrder\":\"Zz\"",
                    ),
                    chatEventWire(id = uuid(506), seq = 506, thread = uuid(42), kind = "unpinned"),
                ),
                // 3. SORT_TOUCHED bumping an old row to top + ignoring older sort_touched.
                listOf(
                    chatEventWire(
                            id = uuid(507),
                            seq = 507,
                            thread = uuid(1),
                            kind = "sort_touched",
                        )
                        .replace(CHAT_DATE, "2026-11-13T06:00:00.000005Z"),
                    chatEventWire(
                            id = uuid(508),
                            seq = 508,
                            thread = uuid(120),
                            kind = "sort_touched",
                        )
                        .replace(CHAT_DATE, "2026-11-12T00:00:00.000Z"),
                ),
                // 4. CREATED consuming deferred pending updates across incremental boundaries + tie
                // timestamp.
                listOf(
                    chatEventWire(
                            id = uuid(509),
                            seq = 509,
                            thread = deferredId,
                            kind = "created",
                            title = "Deferred",
                        )
                        .replace(CHAT_DATE, "2026-11-13T05:00:00.000Z"),
                    chatEventWire(
                            id = uuid(510),
                            seq = 510,
                            thread = tieId,
                            kind = "created",
                            title = "Tied",
                        )
                        .replace(CHAT_DATE, "2026-11-13T06:00:00.000005Z"),
                ),
                // 5. Pin new chat, archive/unarchive, mute, hidden, computerUseHost update.
                listOf(
                    chatEventWire(
                        id = uuid(511),
                        seq = 511,
                        thread = deferredId,
                        kind = "pinned",
                        extra = ",\"pinOrder\":\"a1\"",
                    ),
                    chatEventWire(id = uuid(512), seq = 512, thread = uuid(20), kind = "archived"),
                    chatEventWire(
                        id = uuid(513),
                        seq = 513,
                        thread = uuid(21),
                        kind = "sort_touched",
                        extra = ",\"muted\":true",
                    ),
                    chatEventWire(
                        id = uuid(514),
                        seq = 514,
                        thread = uuid(22),
                        kind = "computer_use_host_updated",
                        extra = ",\"computerUseHostId\":\"host-1\",\"cloudBrowserEnabled\":true",
                    ),
                ),
                // 6. Delete + recreate same thread ID + no-op update on absent thread.
                listOf(
                    chatEventWire(id = uuid(515), seq = 515, thread = uuid(50), kind = "deleted"),
                    chatEventWire(
                            id = uuid(516),
                            seq = 516,
                            thread = uuid(50),
                            kind = "created",
                            title = "Recreated",
                        )
                        .replace(CHAT_DATE, "2026-11-13T07:00:00.000Z"),
                    chatEventWire(
                        id = uuid(517),
                        seq = 517,
                        thread = uuid(9999),
                        kind = "renamed",
                        title = "Ghost",
                    ),
                ),
                // 7. Delete only.
                listOf(
                    chatEventWire(id = uuid(518), seq = 518, thread = uuid(17), kind = "deleted"),
                ),
            )

        for (stepWires in steps) {
            val nextEvents = currentCheckpoint.events + decodeEvents(*stepWires.toTypedArray())
            val nextCheckpoint =
                currentCheckpoint.copy(events = nextEvents, cursor = nextEvents.last().cursor())
            val incremental = replayChatList(nextCheckpoint, currentCheckpoint, currentRows)
            val full = replayChatList(nextCheckpoint)
            assertEquals(full, incremental)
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
        val count = 18_000
        val archiveRows =
            (1..count).map { i ->
                val day = 1 + (i % 28)
                val hour = (i / 28) % 24
                val minute = (i / (28 * 24)) % 60
                val second = i % 60
                val ts =
                    "2026-10-${day.toString().padStart(2, '0')}T${hour.toString().padStart(2, '0')}:${minute.toString().padStart(2, '0')}:${second.toString().padStart(2, '0')}.000Z"
                ConfirmedChat(
                    id = uuid(i),
                    projectId = null,
                    title = "Thread $i",
                    createdAt = ts,
                    updatedAt = ts,
                    sortAt = ts,
                    pinnedAt = if (i == 1) ts else null,
                    pinOrder = if (i == 1) "a0" else null,
                    archived = false,
                    renamedAt = null,
                )
            }
        val baseCursor = ChatCursor(uuid(50_000), 50_000)
        val cached = ChatCheckpoint(ChatArchive(archiveRows), baseCursor, emptyList(), baseCursor)
        val baseRows = replayChatList(cached)

        ChatListApiFixture().use { fixture ->
            fixture.events = {
                jsonResponse(
                    """{"events":[${chatEventWire(id = uuid(50_001), seq = 50_001, thread = uuid(2), kind = "sort_touched").replace(CHAT_DATE, "2026-11-15T12:00:00.000Z")}],"hasMore":false}""",
                )
            }
            val result = ChatListSync(fixture.service).synchronize(cached)
            assertTrue(result.changed)
            val incremental = replayChatList(result.checkpoint, cached, baseRows)
            val full = replayChatList(result.checkpoint)
            assertEquals(full, incremental)
            assertEquals(uuid(2), incremental.byRecency.first().id)
            assertEquals(uuid(1), incremental.threads.first().id)

            // Verify small-set lookup helpers and canMarkAllRead across 18k rows.
            val missingId = uuid(99_999)
            val stateWithMissingUnread =
                ChatListUiState(
                    threads = incremental.threads,
                    threadsByRecency = incremental.byRecency,
                    indicators =
                        Indicators(
                            mapOf(missingId to IndicatorsThreadsValue.UNREAD),
                            mapOf(missingId to "2026-11-15T12:00:00.000Z"),
                        ),
                )
            assertTrue(stateWithMissingUnread.canMarkAllRead())
            val stateWithMutedUnread =
                stateWithMissingUnread.copy(
                    threads =
                        incremental.threads.map {
                            if (it.id == uuid(2)) it.copy(muted = true) else it
                        },
                    indicators =
                        Indicators(
                            mapOf(uuid(2) to IndicatorsThreadsValue.UNREAD),
                            mapOf(uuid(2) to "2026-11-15T12:00:00.000Z"),
                        ),
                )
            assertFalse(stateWithMutedUnread.canMarkAllRead())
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
        val single = ConfirmedProject(uuid(1), "Only", CHAT_DATE, CHAT_DATE, sortOrder = null)
        assertEquals(listOf(single), listOf(single).inProjectOrder())
        assertTrue(emptyList<ConfirmedProject>().inProjectOrder().isEmpty())

        val olderFallback =
            ConfirmedProject(uuid(10), "Older", "2026-11-13T00:00:00Z", CHAT_DATE, sortOrder = null)
        val newerOffsetFallback =
            ConfirmedProject(
                uuid(11),
                "Newer",
                "2026-11-13T08:00:01+08:00",
                CHAT_DATE,
                sortOrder = null,
            )
        val explicitEarly =
            ConfirmedProject(uuid(12), "Early", CHAT_DATE, CHAT_DATE, sortOrder = "Zz")
        val explicitTieHigh =
            ConfirmedProject(uuid(20), "TieHigh", CHAT_DATE, CHAT_DATE, sortOrder = "a0")
        val explicitTieLow =
            ConfirmedProject(uuid(19), "TieLow", CHAT_DATE, CHAT_DATE, sortOrder = "a0")
        val nonAscii =
            ConfirmedProject(uuid(21), "NonAscii", CHAT_DATE, CHAT_DATE, sortOrder = "\u00E9")

        val ordered =
            listOf(
                    nonAscii,
                    newerOffsetFallback,
                    explicitTieHigh,
                    olderFallback,
                    explicitTieLow,
                    explicitEarly,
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
            val row1 = HistoryEvent.decode(historyEventWire(id = uuid(10), seq = 10))
            val row2 = HistoryEvent.decode(historyEventWire(id = uuid(11), seq = 11))
            val cached = HistoryCheckpoint(CHAT_PERSONAL, listOf(row1), HistoryCursor(row1.id, 10))
            cached.validate()

            var nextPage: HistoryPage = HistoryPage(emptyList(), cached.cursor, hasMore = false)
            val service =
                object : TestChatService() {
                    override suspend fun historyRows(
                        threadId: String,
                        cursor: HistoryCursor,
                    ): HistoryPage = nextPage
                }

            val unchanged = ConversationHistorySync(service).synchronize(CHAT_PERSONAL, cached)
            assertSame(cached, unchanged)

            nextPage = HistoryPage(listOf(row2), HistoryCursor(row2.id, 11), hasMore = false)
            val appended = ConversationHistorySync(service).synchronize(CHAT_PERSONAL, cached)
            assertEquals(listOf(row1, row2), appended.rows)
            assertEquals(HistoryCursor(row2.id, 11), appended.cursor)
            appended.validate()

            nextPage =
                HistoryPage(
                    listOf(HistoryEvent.decode(historyEventWire(id = uuid(10), seq = 12))),
                    HistoryCursor(uuid(10), 12),
                    hasMore = false,
                )
            assertTrue(
                runCatching { ConversationHistorySync(service).synchronize(CHAT_PERSONAL, cached) }
                    .exceptionOrNull() is ApiFailure.IncompatibleResponse,
            )
        }
}
