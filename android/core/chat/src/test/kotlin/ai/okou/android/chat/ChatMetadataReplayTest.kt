package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CHAT_PROJECT
import ai.okou.android.ChatReplayFixture.chatRow
import ai.okou.android.ChatReplayFixture.decodeEvents
import ai.okou.android.ChatReplayFixture.event
import ai.okou.android.ChatReplayFixture.pad2
import ai.okou.android.ChatReplayFixture.replay
import ai.okou.android.ChatReplayFixture.uuid
import ai.okou.android.api.generated.ChatArchive
import ai.okou.android.api.generated.ChatArchiveChatThreadsItemServiceTier
import org.junit.Assert.*
import org.junit.Test

class ChatMetadataReplayTest {
    @Test
    fun ultrafastSelectionSurvivesCreatedEventsAndTierUpdates() {
        val created = replay(event(1, "created", extra = ",\"serviceTier\":\"ultrafast\"")).single()
        assertEquals(ChatArchiveChatThreadsItemServiceTier.ULTRAFAST, created.serviceTier)
        val updated =
            replay(
                    event(1, "created"),
                    event(2, "service_tier_updated", extra = ",\"serviceTier\":\"ultrafast\""),
                )
                .single()
        assertEquals(created.serviceTier, updated.serviceTier)
    }

    @Test
    fun metadataTouchesPreserveActivityAndUnrelatedModelSettings() {
        val row =
            replay(
                    event(
                        1,
                        "created",
                        extra = ",\"modelSettings\":{\"codex/test\":{\"effort\":\"high\"}}",
                    ),
                    event(3, "sort_touched", extra = ",\"muted\":true")
                        .replace("00:00:00.000Z", "00:01:00.000Z"),
                    event(
                        8,
                        "model_selection_updated",
                        extra =
                            ",\"modelSettingsPatch\":{\"model\":\"claude-code/test\",\"effort\":\"extra\"}",
                    ),
                    event(10, "sort_touched", extra = ",\"hasDraft\":true")
                        .replace("00:00:00.000Z", "00:02:00.000Z"),
                    event(12, "sort_touched"),
                )
                .single()

        assertEquals(true, row.hasDraft)
        assertEquals(true, row.muted)
        assertEquals("2026-11-13T00:00:00.000Z", row.sortAt)
        assertEquals(setOf("codex/test", "claude-code/test"), row.modelSettings?.keys)
        assertEquals("HIGH", row.modelSettings?.get("codex/test")?.effort?.name)
    }

    @Test
    fun projectEventsClearMembership() {
        val row =
            replay(
                    event(1, "created", extra = ",\"projectId\":\"$CHAT_PROJECT\""),
                    event(4, "project_updated", extra = ",\"projectId\":null"),
                )
                .single()
        assertNull(row.projectId)
    }

    @Test
    fun pinRankKeysMatchTheCanonicalBase62Ordering() {
        val legacy = replay(event(1, "created"), event(2, "pinned")).single()
        val smallest = "A" + "0".repeat(26)
        assertEquals("a0", ChatPinOrder.first(emptyList()))
        assertEquals("a0", ChatPinOrder.first(listOf(legacy)))
        for ((upper, expected) in
            listOf(
                "a1" to "a0",
                "a0" to "Zz",
                "Z0" to "Yzz",
                "b00" to "az",
                "a0V" to "a0",
                smallest.dropLast(1) + "1" to smallest + "V",
                smallest + "V" to smallest + "G",
                smallest + "01" to smallest + "00V",
            )) {
            assertEquals(upper, expected, ChatPinOrder.first(listOf(legacy.copy(pinOrder = upper))))
        }

        val moved = legacy.copy(id = "moved", pinOrder = "d0000")
        for ((lower, upper, expected) in
            listOf(
                Triple("a0", "a1", "a0V"),
                Triple("a0V", "a1", "a0l"),
                Triple("Zz", "a0", "ZzV"),
                Triple("Zz", "a1", "a0"),
                Triple("a0", "a0V", "a0G"),
                Triple("b125", "b129", "b127"),
            )) {
            val left = legacy.copy(id = "left", pinOrder = lower)
            val right = legacy.copy(id = "right", pinOrder = upper)
            val updates =
                ChatPinOrder.move(listOf(left, right, moved), moved.id, right.id, before = true)
            assertEquals(listOf(ChatPinOrderUpdate(moved.id, expected)), updates)
        }
        val pins = listOf(legacy, moved)
        assertEquals(
            listOf(ChatPinOrderUpdate(moved.id, "a0")),
            ChatPinOrder.move(pins, moved.id, legacy.id, before = true),
        )
    }

    @Test
    fun sqlAndOffsetTimesUseUtcAndMillisecondPrecisionForHistoricalPins() {
        assertEquals(chatTime("2026-11-13T00:00:00.123Z"), chatTime("2026-11-13 00:00:00.123456"))
        assertEquals(chatTime("2026-11-13T00:00:00Z"), chatTime("2026-11-13T08:00:00+0800"))
        val older =
            event(1, "created", thread = "99999999-9999-4999-8999-999999999999")
                .replace("00:00:00.000Z", "00:00:00.000001Z")
        val newer = event(2, "created").replace("00:00:00.000Z", "00:00:00.000002Z")
        assertEquals(CHAT_PERSONAL, replay(older, newer).first().id)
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
                event(
                    501,
                    "project_updated",
                    deferredId,
                    extra = ""","projectId":"$CHAT_PROJECT"""",
                    at = "2026-11-13T05:00:01.000Z",
                ),
                event(
                    502,
                    "service_tier_updated",
                    deferredId,
                    extra = ""","serviceTier":"ultrafast"""",
                    at = "2026-11-13T05:00:02.000Z",
                ),
                event(
                    503,
                    "model_selection_updated",
                    deferredId,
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
                listOf(
                    event(504, "renamed", uuid(10), "Renamed 10", at = "2026-11-13T01:00:00.000Z"),
                ),
                // 2. In-place pinOrder update + unpin on pinned rows (sortAt unchanged).
                listOf(
                    event(505, "sort_touched", uuid(3), extra = ""","pinOrder":"Zz""""),
                    event(506, "unpinned", uuid(42)),
                ),
                // 3. SORT_TOUCHED bumping an old row to top + ignoring older sort_touched.
                listOf(
                    event(507, "sort_touched", uuid(1), at = "2026-11-13T06:00:00.000005Z"),
                    event(508, "sort_touched", uuid(120), at = "2026-11-12T00:00:00.000Z"),
                ),
                // 4. CREATED consuming deferred pending updates across incremental boundaries + tie
                // timestamp.
                listOf(
                    event(509, "created", deferredId, "Deferred", at = "2026-11-13T05:00:00.000Z"),
                    event(510, "created", tieId, "Tied", at = "2026-11-13T06:00:00.000005Z"),
                ),
                // 5. Pin new chat, archive/unarchive, mute, hidden, computerUseHost update.
                listOf(
                    event(511, "pinned", deferredId, extra = ""","pinOrder":"a1""""),
                    event(512, "archived", uuid(20)),
                    event(513, "sort_touched", uuid(21), extra = ""","muted":true"""),
                    event(
                        514,
                        "computer_use_host_updated",
                        uuid(22),
                        extra = ""","computerUseHostId":"host-1","cloudBrowserEnabled":true""",
                    ),
                ),
                // 6. Delete + recreate same thread ID + no-op update on absent thread.
                listOf(
                    event(515, "deleted", uuid(50)),
                    event(516, "created", uuid(50), "Recreated", at = "2026-11-13T07:00:00.000Z"),
                    event(517, "renamed", uuid(9999), "Ghost"),
                ),
                // 7. Delete only.
                listOf(event(518, "deleted", uuid(17))),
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
}
