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
    fun sendingToTheMostRecentChatReusesRowsUntilACompetingRefresh() {
        val projection = projection(row(1, "a0"), row(2), row(3))
        val send = id(2001)
        projection.showOutgoing(send, id(3))
        val unchanged = projection.rows()
        assertSame(projection.confirmedRows.byRecency, unchanged.byRecency)
        assertSame(projection.confirmedRows.threads, unchanged.threads)
        assertTrue(projection.hasPendingMutations)

        projection.completeOutgoing(send)
        val beforeRetry = projection.completedOutgoingAttempts()
        projection.showOutgoing(send, id(3))
        val newer = snapshot(listOf(row(1, "a0"), row(2), row(3), row(4)), seq = 101)
        projection.read(newer, beforeRetry)
        val moved = projection.rows()
        assertThreadOrder(moved.byRecency, 3, 4, 2, 1)
        assertThreadOrder(moved.threads, 1, 3, 4, 2)

        projection.addEdits(listOf(edit(3, 1001, Action.MoveProject, id(20))))
        projection.showOutgoing(id(2002), id(2))
        val concurrent = projection.rows()
        assertThreadOrder(concurrent.threads, 1, 2, 3, 4)
        assertEquals(id(20), concurrent.threads[2].projectId)
        projection.completeOutgoing(id(2002), rejected = true)
        assertThreadOrder(projection.rows().threads, 1, 3, 4, 2)

        val receipt =
            event(ChatRowEdit(id(3), send, Action.Pin), 102, EventKind.SORT_TOUCHED)
                .copy(createdAt = time(3))
        projection.read(newer.withEvents(receipt))
        val settled = projection.rows()
        assertThreadOrder(settled.byRecency, 4, 3, 2, 1)
        assertThreadOrder(settled.threads, 1, 4, 3, 2)
        assertEquals(id(20), settled.threads[2].projectId)
    }

    @Test
    fun outgoingRecencyAndMetadataSurviveAddingAndRejectingTheOnlyPin() {
        val projection = projection(row(1), row(2), row(3))
        projection.showOutgoing(id(2001), id(1))
        assertThreadOrder(projection.rows().threads, 1, 3, 2)

        val rename = edit(1, 1001, Action.Rename, "Sent chat")
        projection.addEdits(listOf(rename), optimistic = false)
        projection.acknowledgeRename(rename)
        projection.addEdits(listOf(edit(3, 1002, Action.Mute)))
        val withoutPins = projection.rows()
        assertThreadOrder(withoutPins.threads, 1, 3, 2)
        assertEquals("Sent chat", withoutPins.threads.first().title)
        assertEquals(true, withoutPins.threads[1].muted)

        val pin = edit(2, 1003, Action.Pin, "a0")
        projection.addEdits(listOf(pin))
        assertThreadOrder(projection.rows().threads, 2, 1, 3)
        projection.showOutgoing(id(2002), id(3))
        projection.addEdits(listOf(edit(1, 1004, Action.Archive)))
        assertThreadOrder(projection.rows().threads, 2, 3, 1)

        projection.discardEdits(listOf(pin))
        val rejected = projection.rows()
        assertThreadOrder(rejected.threads, 3, 1, 2)
        assertThreadOrder(rejected.byRecency, 3, 1, 2)
        assertTrue(rejected.threads.all { it.pinnedAt == null })
        assertEquals(true, rejected.threads.first().muted)
        assertEquals("Sent chat", rejected.threads[1].title)
        assertTrue(rejected.threads[1].archived)
    }

    @Test
    fun renameAcknowledgementSurvivesSameRowPinAndUnpinWithoutRevivingSupersededTitles() {
        val original = row(1)
        val projection = projection(original, row(2, "a1"), row(3))
        val pin = edit(1, 1001, Action.Pin, "a0")
        projection.addEdits(listOf(pin))
        assertThreadOrder(projection.rows().threads, 1, 2, 3)

        val rename = edit(1, 1002, Action.Rename, "Saved title")
        projection.addEdits(listOf(rename), optimistic = false)
        assertEquals(original.title, projection.rows().threads.first().title)
        projection.acknowledgeRename(rename)
        assertEquals("Saved title", projection.rows().threads.first().title)

        val unpin = edit(1, 1003, Action.Unpin)
        projection.addEdits(listOf(unpin))
        val unpinned = projection.rows()
        assertThreadOrder(unpinned.threads, 2, 3, 1)
        assertEquals("Saved title", unpinned.threads.last().title)
        assertNull(unpinned.threads.last().pinnedAt)
        projection.discardEdits(listOf(unpin))
        assertThreadOrder(projection.rows().threads, 1, 2, 3)
        projection.discardEdits(listOf(pin))
        assertEquals("Saved title", projection.rows().threads.last().title)

        val newerRename = edit(1, 1004, Action.Rename, "Second submitted title")
        projection.addEdits(listOf(newerRename), optimistic = false)
        val replacement =
            snapshot(
                listOf(
                    original.copy(title = "Other client title", renamedAt = time(8)),
                    row(2, "a1"),
                    row(3),
                ),
                seq = 101,
            )
        projection.restore(replacement, replayChatList(replacement))
        projection.acknowledgeRename(newerRename)
        val canonical = projection.rows().threads.last()
        assertEquals("Other client title", canonical.title)
        assertEquals(time(8), canonical.renamedAt)
    }

    @Test
    fun replacementBaselinesRefreshMetadataAndMembershipWhileOrderingRemainsPending() {
        val initial = listOf(row(1, "a1"), row(2), row(3))
        val projection = projection(*initial.toTypedArray())
        projection.addEdits(listOf(edit(2, 1001, Action.Pin, "a0")))
        projection.showOutgoing(id(2001), id(3))
        assertThreadOrder(projection.rows().threads, 2, 1, 3)

        val refreshed =
            listOf(
                initial[0].copy(title = "Remote title", muted = true, archived = true),
                initial[1].copy(title = "Remote pinned title", selectedModel = "codex/test"),
                initial[2].copy(projectId = id(20)),
            )
        projection.read(snapshot(refreshed, seq = 101))
        val rows = projection.rows()
        assertThreadOrder(rows.threads, 2, 1, 3)
        assertThreadOrder(rows.byRecency, 3, 2, 1)
        assertEquals("Remote pinned title", rows.threads.first().title)
        assertEquals("codex/test", rows.threads.first().selectedModel)
        assertEquals("Remote title", rows.threads[1].title)
        assertEquals(true, rows.threads[1].muted)
        assertTrue(rows.threads[1].archived)
        assertEquals(id(20), rows.threads.last().projectId)

        projection.read(snapshot(listOf(refreshed[1], refreshed[2], row(4, "a1")), seq = 102))
        val replaced = projection.rows()
        assertThreadOrder(replaced.threads, 2, 4, 3)
        assertThreadOrder(replaced.byRecency, 3, 4, 2)
        assertEquals("Remote pinned title", replaced.threads.first().title)
    }

    @Test
    fun reversedRowEditsSettleFromBothTheEventTailAndItsCompactedSnapshot() {
        val initial = row(1).copy(muted = false)
        val edits =
            listOf(
                edit(1, 101, Action.Pin, "a0"),
                edit(1, 102, Action.Mute),
                edit(1, 103, Action.Archive),
            )
        val baseline = snapshot(listOf(initial))
        val tail =
            baseline.withEvents(
                event(edits[0], 101, EventKind.PINNED, "a0"),
                event(edits[1], 102, EventKind.SORT_TOUCHED).copy(muted = true),
                event(edits[2], 103, EventKind.ARCHIVED),
                event(edit(1, 104, Action.Unarchive), 104, EventKind.UNARCHIVED),
                event(edit(1, 105, Action.Unmute), 105, EventKind.SORT_TOUCHED).copy(muted = false),
                event(edit(1, 106, Action.Unpin), 106, EventKind.UNPINNED),
            )
        val canonical = replayChats(tail)
        for (checkpoint in listOf(tail, tail.compacted())) {
            val projection = projection(initial)
            for (edit in edits) {
                val submitted = listOf(edit)
                projection.addEdits(submitted)
                // The write succeeded but the immediate readback failed.
                projection.acknowledgeRowEdit(edit, baseline.cursor)
                projection.settleConfirmedTargets(submitted)
                projection.confirmEdits(submitted)
            }
            val pending = projection.rows().threads.single()
            assertTrue(pending.archived)
            assertEquals(true, pending.muted)
            assertEquals("a0", pending.pinOrder)

            repeat(2) {
                val receipts = projection.acknowledgedEventIds(includeRowEdits = true)
                projection.read(checkpoint, acknowledgedBeforeRead = receipts)
                assertEquals(canonical, projection.rows().threads)
                assertFalse(projection.hasPendingMutations)
            }
        }
    }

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

    @Test
    fun aCompactedPinWaitsForANewReadAndKeepsALaterUnpin() {
        val initial = row(1)
        val projection = projection(initial)
        val pin = edit(1, 101, Action.Pin, "a0")
        val cursor = checkNotNull(projection.confirmedCheckpoint).cursor
        projection.addEdits(listOf(pin))
        val earlierRead = projection.acknowledgedEventIds(includeRowEdits = true)
        projection.acknowledgeRowEdit(pin, cursor)
        val replacement = snapshot(listOf(initial), seq = 102)
        projection.read(replacement, acknowledgedBeforeRead = earlierRead)
        assertEquals("a0", projection.rows().threads.single().pinOrder)

        val laterRead = projection.acknowledgedEventIds(includeRowEdits = true)
        val unpin = edit(1, 103, Action.Unpin)
        projection.addEdits(listOf(unpin))
        projection.read(replacement, acknowledgedBeforeRead = laterRead)
        assertTrue(projection.hasUnsettledEdits(listOf(unpin)))
        projection.discardEdits(listOf(unpin))
        assertNull(projection.rows().threads.single().pinnedAt)
        assertFalse(projection.hasPendingMutations)
    }

    @Test
    fun observingAnOlderPinEditPreservesANewerIntentUntilItsOwnCanonicalEvent() {
        val baseline = snapshot(listOf(row(1, "a0"), row(2, "a1"), row(3, "a2")))
        val projection = ChatListProjection().apply { restore(baseline, replayChatList(baseline)) }
        val unpin = edit(1, 1001, Action.Unpin)
        val repin = edit(1, 1002, Action.Pin, "a3")
        projection.addEdits(listOf(unpin, repin))
        assertEquals("a3", projection.rows().threads.last().pinOrder)

        val unpinnedEvent = event(unpin, 101, EventKind.UNPINNED)
        projection.read(baseline.withEvents(unpinnedEvent))
        val stillPending = projection.rows()
        assertThreadOrder(stillPending.threads, 2, 3, 1)
        assertNotNull(stillPending.threads.last().pinnedAt)
        assertEquals("a3", stillPending.threads.last().pinOrder)

        val pinnedEvent = event(repin, 102, EventKind.PINNED, "a0V")
        projection.read(baseline.withEvents(unpinnedEvent, pinnedEvent))
        val confirmed = projection.rows()
        assertThreadOrder(confirmed.threads, 1, 2, 3)
        assertEquals("a0V", confirmed.threads.first().pinOrder)
    }

    @Test
    fun partialPinRejectionKeepsOnlySubmittedRanksAndAcceptsALateCanonicalUpdate() {
        val baseline = snapshot((1..4).map { row(it, "a0") })
        val projection = ChatListProjection().apply { restore(baseline, replayChatList(baseline)) }
        val edits =
            ChatPinOrder.move(projection.rows().threads, id(4), id(3), before = false).mapIndexed {
                index,
                update ->
                ChatRowEdit(update.threadId, id(1001 + index), Action.MovePinDown, update.pinOrder)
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
    fun outgoingRetrySurvivesAnOlderReadAndYieldsToItsOwnSortEvent() {
        val baseline = snapshot(listOf(row(1, "a0"), row(2), row(3), row(4)))
        val projection = ChatListProjection().apply { restore(baseline, replayChatList(baseline)) }
        val firstSend = id(2001)
        val secondSend = id(2002)
        projection.showOutgoing(firstSend, id(2))
        assertThreadOrder(projection.rows().threads, 1, 2, 4, 3)
        projection.completeOutgoing(firstSend)
        val completedBeforeRetry = projection.completedOutgoingAttempts()
        projection.showOutgoing(firstSend, id(2))
        projection.showOutgoing(secondSend, id(3))
        assertThreadOrder(projection.rows().threads, 1, 3, 2, 4)

        projection.read(baseline, completedBeforeRetry)
        assertThreadOrder(projection.rows().threads, 1, 3, 2, 4)
        projection.completeOutgoing(secondSend, rejected = true)
        assertThreadOrder(projection.rows().threads, 1, 2, 4, 3)

        val sortEvent =
            event(ChatRowEdit(id(2), firstSend, Action.Pin), 101, EventKind.SORT_TOUCHED)
                .copy(createdAt = time(1))
        projection.read(baseline.withEvents(sortEvent))
        assertThreadOrder(projection.rows().threads, 1, 4, 3, 2)
        assertFalse(projection.showOutgoing(firstSend, id(2)))
        assertThreadOrder(projection.rows().threads, 1, 4, 3, 2)
    }

    @Test
    fun acknowledgedModelSurvivesAnOlderReadUntilACoveringSnapshot() {
        val initial = row(1)
        val projection = projection(initial)
        val beforeWrite = projection.acknowledgedEventIds(includeRowEdits = true)
        val request =
            SetThreadModelRequest(
                model = "codex/test",
                reasoningEffort = SetThreadModelRequestReasoningEffort.HIGH,
                codexServiceTier =
                    CanonicalOptional.Present(SetThreadModelRequestCodexServiceTier.FAST),
                eventId = id(1001),
                serviceTierEventId = id(1002),
            )
        projection.beginModelWrite(initial.id, request).use { assertTrue(it.acknowledge()) }
        assertFalse(projection.hasPendingMutations)
        val afterWrite = projection.acknowledgedEventIds(includeRowEdits = true)
        assertEquals(setOf(id(1002)), afterWrite)

        projection.read(snapshot(listOf(initial), seq = 101), acknowledgedBeforeRead = beforeWrite)
        val projected = projection.rows().threads.single()
        assertEquals("codex/test", projected.selectedModel)
        val actualEffort = projected.modelSettings?.get("codex/test")?.effort
        assertEquals(ChatArchiveChatThreadsItemModelSettingsValueEffort.HIGH, actualEffort)
        assertEquals(ChatArchiveChatThreadsItemServiceTier.PRIORITY, projected.serviceTier)

        val confirmed = initial.copy(selectedModel = "codex/other")
        projection.read(snapshot(listOf(confirmed), seq = 102), acknowledgedBeforeRead = afterWrite)
        assertEquals(confirmed, projection.rows().threads.single())
        assertTrue(projection.acknowledgedEventIds(includeRowEdits = true).isEmpty())
    }

    @Test
    fun snapshotSkippingAnInFlightModelWriteSettlesItOnTheNextRead() {
        val initial = row(1)
        val projection = projection(initial)
        val request =
            SetThreadModelRequest("local", eventId = id(101), serviceTierEventId = id(102))
        val other = initial.copy(selectedModel = "other")
        val replacement = snapshot(listOf(other), seq = 104)

        // An expired cursor can force a snapshot past both events before the response arrives.
        projection.beginModelWrite(initial.id, request).use { write ->
            projection.read(replacement)
            assertTrue(write.acknowledge())
        }
        assertEquals("local", projection.rows().threads.single().selectedModel)

        val afterWrite = projection.acknowledgedEventIds(includeRowEdits = true)
        projection.read(replacement, acknowledgedBeforeRead = afterWrite)
        assertEquals(other, projection.rows().threads.single())
        assertTrue(projection.acknowledgedEventIds(includeRowEdits = true).isEmpty())
    }

    @Test
    fun lateModelResponseKeepsTheNewerSelectionAfterCompaction() {
        val initial = row(1).copy(selectedModel = "first")
        val projection = projection(initial)
        val reset =
            SetThreadModelRequest(
                model = null,
                codexServiceTier = CanonicalOptional.Present(null),
                eventId = id(101),
                serviceTierEventId = id(102),
            )
        projection.beginModelWrite(initial.id, reset).use { write ->
            assertTrue(projection.hasPendingMutations)
            val events =
                decodeEvents(
                    wire(101, "model_selection_updated", initial.id),
                    wire(102, "service_tier_updated", initial.id),
                )
            val baseline = snapshot(listOf(initial))
            projection.read(
                baseline.copy(events = events.take(1), cursor = events.first().cursor()),
            )
            assertTrue(projection.hasPendingMutations)

            projection.read(baseline.copy(events = events, cursor = events.last().cursor()))
            assertFalse(projection.hasPendingMutations)
            assertNull(projection.rows().threads.single().selectedModel)

            val newer = initial.copy(selectedModel = "newer")
            projection.read(snapshot(listOf(newer), seq = 104))
            assertFalse(write.acknowledge())
            assertEquals(newer, projection.rows().threads.single())
        }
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
    fun metadataTouchesPreserveActivityAndUnrelatedModelSettings() {
        val row =
            replay(
                    wire(
                        1,
                        "created",
                        extra = ",\"modelSettings\":{\"codex/test\":{\"effort\":\"high\"}}",
                    ),
                    wire(3, "sort_touched", extra = ",\"muted\":true")
                        .replace("00:00:00.000Z", "00:01:00.000Z"),
                    wire(
                        8,
                        "model_selection_updated",
                        extra =
                            ",\"modelSettingsPatch\":{\"model\":\"claude-code/test\",\"effort\":\"extra\"}",
                    ),
                    wire(10, "sort_touched", extra = ",\"hasDraft\":true")
                        .replace("00:00:00.000Z", "00:02:00.000Z"),
                    wire(12, "sort_touched"),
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
                    wire(1, "created", extra = ",\"projectId\":\"$CHAT_PROJECT\""),
                    wire(4, "project_updated", extra = ",\"projectId\":null"),
                )
                .single()
        assertNull(row.projectId)
    }

    @Test
    fun pinRankKeysMatchTheCanonicalBase62Ordering() {
        val legacy = replay(wire(1, "created"), wire(2, "pinned")).single()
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
        val expectedList = listOf(ChatPinOrderUpdate(moved.id, "a0"))
        assertEquals(expectedList, ChatPinOrder.move(pins, moved.id, legacy.id, before = true))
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
    fun replayPreservesRowsAndDeferredStateUntilTheThreadIsCreated() {
        val base = snapshot((1..9).map { row(it) })
        val original = replayChatList(base)
        val host =
            ChatEventsEventsItemVariant1(
                id = id(101),
                seqId = 101,
                kind = EventKind.COMPUTER_USE_HOST_UPDATED,
                chatThreadId = id(1),
                title = null,
                selectedModel = null,
                serviceTier = null,
                computerUseHostId = id(42),
                cloudBrowserEnabled = false,
                createdAt = time(12),
            )
        val beforeCreation = host.copy(id = id(102), seqId = 102, chatThreadId = id(10))
        val waiting = base.withEvents(host, beforeCreation)
        val unchanged = replayChatList(waiting, base, original)
        assertEquals(original, unchanged)
        assertEquals(original, replayChatList(waiting))

        val created =
            beforeCreation.copy(
                id = id(103),
                seqId = 103,
                kind = EventKind.CREATED,
                title = "New chat",
                createdAt = time(10),
            )
        val next = base.withEvents(host, beforeCreation, created)
        val expected = listOf(chatRow(id(10), "New chat", time(10))) + original.threads
        assertEquals(expected, replayChatList(next, waiting, unchanged).threads)
        assertEquals(expected, replayChatList(next).threads)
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

    @Test
    fun projectOrderingPrecomputesKeysAndMatchesUtf8ByteOrder() {
        fun project(
            i: Int,
            name: String,
            createdAt: String = CHAT_DATE,
            sortOrder: String? = null,
        ) = ConfirmedProject(id(i), name, createdAt, CHAT_DATE, sortOrder = sortOrder)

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
        val expected = listOf("Early", "TieLow", "TieHigh", "Older", "Newer", "NonAscii")
        assertEquals(expected, ordered.map { it.name })
    }

    private fun assertThreadOrder(actual: List<ConfirmedChat>, vararg expected: Int) =
        assertEquals(expected.map(::id), actual.map { it.id })

    private fun ChatCheckpoint.withEvents(vararg events: ChatEventsEventsItemVariant1) =
        copy(events = events.toList(), cursor = events.last().cursor())

    private fun ChatCheckpoint.compacted() =
        ChatCheckpoint(ChatArchive(replayChats(this)), cursor, emptyList(), cursor)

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
}
