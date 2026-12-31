package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.ChatReplayFixture.chatRow
import ai.okou.android.ChatReplayFixture.decodeEvents
import ai.okou.android.ChatReplayFixture.edit
import ai.okou.android.ChatReplayFixture.event as wire
import ai.okou.android.ChatReplayFixture.pad2
import ai.okou.android.ChatReplayFixture.projection
import ai.okou.android.ChatReplayFixture.replay
import ai.okou.android.ChatReplayFixture.row
import ai.okou.android.ChatReplayFixture.snapshot
import ai.okou.android.ChatReplayFixture.time
import ai.okou.android.ChatReplayFixture.uuid as id
import ai.okou.android.api.generated.*
import ai.okou.android.api.generated.ChatEventsEventsItemVariant1Kind as EventKind
import ai.okou.android.chat.ChatRowAction as Action
import org.junit.Assert.*
import org.junit.Test

class ChatListProjectionTest {
    @Test
    fun partialPinRejectionKeepsOnlySubmittedRanksAndAcceptsALateCanonicalUpdate() {
        val baseline = snapshot((1..4).map { row(it, "a0") })
        val projection = ChatListProjection().apply { restore(baseline, replayChatList(baseline)) }
        val edits =
            ChatPinOrder.move(projection.rows().threads, null, id(4), id(3), before = false)
                .mapIndexed { index, update ->
                    ChatRowEdit(
                        update.threadId,
                        id(1001 + index),
                        Action.MovePinDown,
                        update.pinOrder,
                    )
                }
        projection.addEdits(edits)
        assertThreadOrder(projection.rows().threads, 3, 4, 2, 1)

        val submitted = edits.last()
        projection.discardEdits(edits.dropLast(1))
        val partial = projection.rows()
        assertThreadOrder(partial.threads, 4, 3, 2, 1)
        assertEquals(listOf("a0", "a0", "a0", "a3"), partial.threads.map { it.pinOrder })

        projection.confirmEdits(listOf(submitted))
        projection.read(baseline.withEvents(event(submitted, 101, EventKind.SORT_TOUCHED, "a4")))
        assertEquals("a4", projection.rows().threads.last().pinOrder)
    }

    @Test
    fun ultrafastSelectionSurvivesCreatedEventsAndTierUpdates() {
        val created = replay(wire(1, "created", extra = ",\"serviceTier\":\"ultrafast\"")).single()
        assertEquals(ChatArchiveChatThreadsItemServiceTier.ULTRAFAST, created.serviceTier)
        val updated =
            replay(
                    wire(1, "created"),
                    wire(2, "service_tier_updated", extra = ",\"serviceTier\":\"ultrafast\""),
                )
                .single()
        assertEquals(created.serviceTier, updated.serviceTier)
    }

    @Test
    fun projectEventsClearMembership() {
        val row =
            replay(
                    wire(1, "created", extra = ",\"projectId\":\"$CHAT_PROJECT\""),
                    wire(4, "project_updated", extra = ",\"projectId\":null"),
                )
                .single()
        assertNull(row.projectId)
    }

    @Test
    fun sqlAndOffsetTimesUseUtcAndMillisecondPrecisionForHistoricalPins() {
        assertEquals(chatTime("2026-11-13T00:00:00.123Z"), chatTime("2026-11-13 00:00:00.123456"))
        assertEquals(chatTime("2026-11-13T00:00:00Z"), chatTime("2026-11-13T08:00:00+0800"))
        val older =
            wire(1, "created", thread = "99999999-9999-4999-8999-999999999999")
                .replace("00:00:00.000Z", "00:00:00.000001Z")
        val newer = wire(2, "created").replace("00:00:00.000Z", "00:00:00.000002Z")
        assertEquals(CHAT_PERSONAL, replay(older, newer).first().id)
    }

    @Test
    fun incrementalReplayMatchesFullReplayAcrossAllEventKindsAndDeferredUpdates() {
        val archiveRows =
            (1..120).map { i ->
                val ts = "2026-11-13T00:${pad2(i / 60)}:${pad2(i % 60)}.000Z"
                chatRow(
                    id(i),
                    "Chat $i",
                    ts,
                    projectId = if (i % 5 == 0) CHAT_PROJECT else null,
                    pinnedAt = if (i in listOf(3, 17, 42)) ts else null,
                    pinOrder = if (i == 17) "a0" else null,
                    archived = i % 11 == 0,
                    muted = i % 13 == 0,
                )
            }
        val deferredId = id(9001)
        val tieId = id(9002)
        val snapshotCursor = ChatCursor(id(500), 500)
        // Initial checkpoint already carries deferred metadata updates for a thread not yet
        // created.
        val modelExtra =
            ""","selectedModel":"codex/test","modelSettingsPatch":{"model":"codex/test","effort":"high"}"""
        val initialEvents =
            decodeEvents(
                wire(
                    501,
                    "project_updated",
                    deferredId,
                    extra = ""","projectId":"$CHAT_PROJECT"""",
                    at = "2026-11-13T05:00:01.000Z",
                ),
                wire(
                    502,
                    "service_tier_updated",
                    deferredId,
                    extra = ""","serviceTier":"ultrafast"""",
                    at = "2026-11-13T05:00:02.000Z",
                ),
                wire(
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
                listOf(wire(504, "renamed", id(10), "Renamed 10", at = "2026-11-13T01:00:00.000Z")),
                // 2. In-place pinOrder update + unpin on pinned rows (sortAt unchanged).
                listOf(
                    wire(505, "sort_touched", id(3), extra = ""","pinOrder":"Zz""""),
                    wire(506, "unpinned", id(42)),
                ),
                // 3. SORT_TOUCHED bumping an old row to top + ignoring older sort_touched.
                listOf(
                    wire(507, "sort_touched", id(1), at = "2026-11-13T06:00:00.000005Z"),
                    wire(508, "sort_touched", id(120), at = "2026-11-12T00:00:00.000Z"),
                ),
                // 4. CREATED consuming deferred pending updates across incremental boundaries + tie
                // timestamp.
                listOf(
                    wire(509, "created", deferredId, "Deferred", at = "2026-11-13T05:00:00.000Z"),
                    wire(510, "created", tieId, "Tied", at = "2026-11-13T06:00:00.000005Z"),
                ),
                // 5. Pin a new chat, archive, mute and receive a host event after a rename.
                listOf(
                    wire(511, "pinned", deferredId, extra = ""","pinOrder":"a1""""),
                    wire(512, "archived", id(20)),
                    wire(513, "sort_touched", id(21), extra = ""","muted":true"""),
                    wire(
                        514,
                        "computer_use_host_updated",
                        id(10),
                        extra = ""","cloudBrowserEnabled":true""",
                        at = "2026-11-13T06:30:00.000Z",
                    ),
                ),
                // 6. Delete + recreate same thread ID + no-op update on absent thread.
                listOf(
                    wire(515, "deleted", id(50)),
                    wire(516, "created", id(50), "Recreated", at = "2026-11-13T07:00:00.000Z"),
                    wire(517, "renamed", id(9999), "Ghost"),
                ),
                // 7. Delete only.
                listOf(wire(518, "deleted", id(17))),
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

        val renamed = currentRows.byRecency.single { it.id == id(10) }
        assertEquals("Renamed 10", renamed.title)
        assertEquals("2026-11-13T01:00:00.000Z", renamed.updatedAt)
        val deferred = currentRows.byRecency.single { it.id == deferredId }
        assertEquals(CHAT_PROJECT, deferred.projectId)
        assertEquals("codex/test", deferred.selectedModel)
        assertEquals("ULTRAFAST", deferred.serviceTier?.name)
        assertTrue(currentRows.pending.isEmpty())
    }

    private fun assertThreadOrder(actual: List<ConfirmedChat>, vararg expected: Int) =
        assertEquals(expected.map(::id), actual.map { it.id })
}

class ChatRowEditSnapshotTest {
    @Test
    fun aSnapshotThatOnlyCompactsThePreWriteTailKeepsTheEdit() {
        val initial = row(1)
        val projection = projection(initial)
        val prior = event(edit(1, 101, Action.Mute), 101, EventKind.SORT_TOUCHED).copy(muted = true)
        val baseline = snapshot(listOf(initial)).withEvents(prior)
        projection.read(baseline)
        val archive = edit(1, 102, Action.Archive)
        projection.addEdits(listOf(archive))
        projection.acknowledgeRowEdit(archive, baseline.cursor)
        val receipts = projection.acknowledgedEventIds(includeRowEdits = true)

        projection.read(baseline.compacted(), acknowledgedBeforeRead = receipts)
        assertTrue(projection.rows().threads.single().archived)
        assertTrue(projection.hasPendingMutations)
    }

    private fun ChatCheckpoint.compacted() =
        ChatCheckpoint(ChatArchive(replayChats(this)), cursor, emptyList(), cursor)
}

private fun ChatCheckpoint.withEvents(vararg events: ChatEventsEventsItemVariant1) =
    copy(events = events.toList(), cursor = events.last().cursor())

private fun ChatListProjection.read(
    checkpoint: ChatCheckpoint,
    completed: Map<String, ChatListProjection.OutgoingAttempt> = emptyMap(),
    acknowledgedBeforeRead: Set<String> = emptySet(),
) {
    val read = ChatListSync.Result(checkpoint, changed = true)
    reconcile(read, checkpoint, replayChatList(checkpoint), completed, acknowledgedBeforeRead)
}

private fun event(edit: ChatRowEdit, seq: Long, kind: EventKind, pinOrder: String? = null) =
    ChatEventsEventsItemVariant1(
        id = edit.eventId,
        seqId = seq,
        kind = kind,
        chatThreadId = edit.threadId,
        title = null,
        pinOrder = pinOrder,
        selectedModel = null,
        serviceTier = null,
        computerUseHostId = null,
        createdAt = time(9),
    )
