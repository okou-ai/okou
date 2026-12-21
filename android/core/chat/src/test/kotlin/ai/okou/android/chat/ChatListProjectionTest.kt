package ai.okou.android.chat

import ai.okou.android.ChatReplayFixture
import ai.okou.android.ChatReplayFixture.edit
import ai.okou.android.ChatReplayFixture.projection
import ai.okou.android.ChatReplayFixture.row
import ai.okou.android.ChatReplayFixture.snapshot
import ai.okou.android.ChatReplayFixture.time
import ai.okou.android.ChatReplayFixture.uuid as id
import ai.okou.android.api.generated.CanonicalOptional
import ai.okou.android.api.generated.ChatArchiveChatThreadsItemModelSettingsValueEffort
import ai.okou.android.api.generated.ChatArchiveChatThreadsItemServiceTier
import ai.okou.android.api.generated.ChatEventsEventsItemVariant1
import ai.okou.android.api.generated.ChatEventsEventsItemVariant1Kind
import ai.okou.android.api.generated.SetThreadModelRequest
import ai.okou.android.api.generated.SetThreadModelRequestCodexServiceTier
import ai.okou.android.api.generated.SetThreadModelRequestReasoningEffort
import org.junit.Assert.*
import org.junit.Test

class ChatListProjectionTest {
    @Test
    fun outgoingRecencyAndMetadataSurviveAddingAndRejectingTheOnlyPin() {
        val projection = projection(row(1), row(2), row(3))
        projection.showOutgoing(id(2001), id(1))
        assertEquals(listOf(1, 3, 2).map(::id), projection.rows().threads.map { it.id })

        val rename = edit(1, 1001, ChatRowAction.Rename, "Sent chat")
        projection.addEdits(listOf(rename), optimistic = false)
        projection.acknowledgeRename(rename)
        projection.addEdits(listOf(edit(3, 1002, ChatRowAction.Mute)))
        val withoutPins = projection.rows()
        assertEquals(listOf(1, 3, 2).map(::id), withoutPins.threads.map { it.id })
        assertEquals("Sent chat", withoutPins.threads.first().title)
        assertEquals(true, withoutPins.threads[1].muted)

        val pin = edit(2, 1003, ChatRowAction.Pin, "a0")
        projection.addEdits(listOf(pin))
        assertEquals(listOf(2, 1, 3).map(::id), projection.rows().threads.map { it.id })
        projection.showOutgoing(id(2002), id(3))
        projection.addEdits(listOf(edit(1, 1004, ChatRowAction.Archive)))
        assertEquals(listOf(2, 3, 1).map(::id), projection.rows().threads.map { it.id })

        projection.discardEdits(listOf(pin))
        val rejected = projection.rows()
        assertEquals(listOf(3, 1, 2).map(::id), rejected.threads.map { it.id })
        assertEquals(listOf(3, 1, 2).map(::id), rejected.byRecency.map { it.id })
        assertTrue(rejected.threads.all { it.pinnedAt == null })
        assertEquals(true, rejected.threads.first().muted)
        assertEquals("Sent chat", rejected.threads[1].title)
        assertTrue(rejected.threads[1].archived)
    }

    @Test
    fun renameAcknowledgementSurvivesSameRowPinAndUnpinWithoutRevivingSupersededTitles() {
        val original = row(1)
        val projection = projection(original, row(2, "a1"), row(3))
        val pin = edit(1, 1001, ChatRowAction.Pin, "a0")
        projection.addEdits(listOf(pin))
        assertEquals(listOf(1, 2, 3).map(::id), projection.rows().threads.map { it.id })

        val rename = edit(1, 1002, ChatRowAction.Rename, "Saved title")
        projection.addEdits(listOf(rename), optimistic = false)
        assertEquals(original.title, projection.rows().threads.first().title)
        projection.acknowledgeRename(rename)
        assertEquals("Saved title", projection.rows().threads.first().title)

        val unpin = edit(1, 1003, ChatRowAction.Unpin)
        projection.addEdits(listOf(unpin))
        val unpinned = projection.rows()
        assertEquals(listOf(2, 3, 1).map(::id), unpinned.threads.map { it.id })
        assertEquals("Saved title", unpinned.threads.last().title)
        assertNull(unpinned.threads.last().pinnedAt)
        projection.discardEdits(listOf(unpin))
        assertEquals(listOf(1, 2, 3).map(::id), projection.rows().threads.map { it.id })
        projection.discardEdits(listOf(pin))
        assertEquals("Saved title", projection.rows().threads.last().title)

        val newerRename = edit(1, 1004, ChatRowAction.Rename, "Second submitted title")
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
        projection.addEdits(listOf(edit(2, 1001, ChatRowAction.Pin, "a0")))
        projection.showOutgoing(id(2001), id(3))
        assertEquals(listOf(2, 1, 3).map(::id), projection.rows().threads.map { it.id })

        val refreshed =
            listOf(
                initial[0].copy(title = "Remote title", muted = true, archived = true),
                initial[1].copy(title = "Remote pinned title", selectedModel = "codex/test"),
                initial[2].copy(projectId = id(20)),
            )
        projection.read(snapshot(refreshed, seq = 101))
        val rows = projection.rows()
        assertEquals(listOf(2, 1, 3).map(::id), rows.threads.map { it.id })
        assertEquals(listOf(3, 2, 1).map(::id), rows.byRecency.map { it.id })
        assertEquals("Remote pinned title", rows.threads.first().title)
        assertEquals("codex/test", rows.threads.first().selectedModel)
        assertEquals("Remote title", rows.threads[1].title)
        assertEquals(true, rows.threads[1].muted)
        assertTrue(rows.threads[1].archived)
        assertEquals(id(20), rows.threads.last().projectId)

        projection.read(snapshot(listOf(refreshed[1], refreshed[2], row(4, "a1")), seq = 102))
        val replaced = projection.rows()
        assertEquals(listOf(2, 4, 3).map(::id), replaced.threads.map { it.id })
        assertEquals(listOf(3, 4, 2).map(::id), replaced.byRecency.map { it.id })
        assertEquals("Remote pinned title", replaced.threads.first().title)
    }

    @Test
    fun observingAnOlderPinEditPreservesANewerIntentUntilItsOwnCanonicalEvent() {
        val baseline = snapshot(listOf(row(1, "a0"), row(2, "a1"), row(3, "a2")))
        val projection = ChatListProjection().apply { restore(baseline, replayChatList(baseline)) }
        val unpin = edit(1, 1001, ChatRowAction.Unpin)
        val repin = edit(1, 1002, ChatRowAction.Pin, "a3")
        projection.addEdits(listOf(unpin, repin))
        assertEquals("a3", projection.rows().threads.last().pinOrder)

        val unpinnedEvent = event(unpin, 101, ChatEventsEventsItemVariant1Kind.UNPINNED)
        val firstRead = baseline.withEvents(unpinnedEvent)
        projection.read(firstRead)
        val stillPending = projection.rows()
        assertEquals(listOf(2, 3, 1).map(::id), stillPending.threads.map { it.id })
        assertNotNull(stillPending.threads.last().pinnedAt)
        assertEquals("a3", stillPending.threads.last().pinOrder)

        val pinnedEvent = event(repin, 102, ChatEventsEventsItemVariant1Kind.PINNED, "a0V")
        projection.read(baseline.withEvents(unpinnedEvent, pinnedEvent))
        val confirmed = projection.rows()
        assertEquals(listOf(1, 2, 3).map(::id), confirmed.threads.map { it.id })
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
                ChatRowEdit(
                    update.threadId,
                    id(1001 + index),
                    ChatRowAction.MovePinDown,
                    update.pinOrder,
                )
            }
        projection.addEdits(edits)
        assertEquals(listOf(3, 4, 2, 1).map(::id), projection.rows().threads.map { it.id })

        val submitted = edits.last()
        projection.discardEdits(edits.dropLast(1))
        val partial = projection.rows()
        assertEquals(listOf(4, 3, 2, 1).map(::id), partial.threads.map { it.id })
        assertEquals(listOf("a0", "a0", "a0", "a3"), partial.threads.map { it.pinOrder })

        projection.confirmEdits(listOf(submitted))
        projection.read(
            baseline.withEvents(
                event(submitted, 101, ChatEventsEventsItemVariant1Kind.SORT_TOUCHED, "a4"),
            ),
        )
        assertEquals("a4", projection.rows().threads.last().pinOrder)
    }

    @Test
    fun outgoingRetrySurvivesAnOlderReadAndYieldsToItsOwnSortEvent() {
        val baseline = snapshot(listOf(row(1, "a0"), row(2), row(3), row(4)))
        val projection = ChatListProjection().apply { restore(baseline, replayChatList(baseline)) }
        val firstSend = id(2001)
        val secondSend = id(2002)
        projection.showOutgoing(firstSend, id(2))
        assertEquals(listOf(1, 2, 4, 3).map(::id), projection.rows().threads.map { it.id })
        projection.completeOutgoing(firstSend)
        val completedBeforeRetry = projection.completedOutgoingAttempts()
        projection.showOutgoing(firstSend, id(2))
        projection.showOutgoing(secondSend, id(3))
        assertEquals(listOf(1, 3, 2, 4).map(::id), projection.rows().threads.map { it.id })

        projection.read(baseline, completedBeforeRetry)
        assertEquals(listOf(1, 3, 2, 4).map(::id), projection.rows().threads.map { it.id })
        projection.completeOutgoing(secondSend, rejected = true)
        assertEquals(listOf(1, 2, 4, 3).map(::id), projection.rows().threads.map { it.id })

        val sortEvent =
            event(
                    ChatRowEdit(id(2), firstSend, ChatRowAction.Pin),
                    101,
                    ChatEventsEventsItemVariant1Kind.SORT_TOUCHED,
                )
                .copy(createdAt = time(1))
        projection.read(baseline.withEvents(sortEvent))
        assertEquals(listOf(1, 4, 3, 2).map(::id), projection.rows().threads.map { it.id })
        assertFalse(projection.showOutgoing(firstSend, id(2)))
        assertEquals(listOf(1, 4, 3, 2).map(::id), projection.rows().threads.map { it.id })
    }

    @Test
    fun acknowledgedModelSurvivesAnOlderReadUntilACoveringSnapshot() {
        val initial = row(1)
        val projection = projection(initial)
        val beforeWrite = projection.acknowledgedEventIds(includeRenames = true)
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
        val afterWrite = projection.acknowledgedEventIds(includeRenames = true)
        assertEquals(setOf(id(1002)), afterWrite)

        projection.read(snapshot(listOf(initial), seq = 101), acknowledgedBeforeRead = beforeWrite)
        val projected = projection.rows().threads.single()
        assertEquals("codex/test", projected.selectedModel)
        assertEquals(
            ChatArchiveChatThreadsItemModelSettingsValueEffort.HIGH,
            projected.modelSettings?.get("codex/test")?.effort,
        )
        assertEquals(ChatArchiveChatThreadsItemServiceTier.PRIORITY, projected.serviceTier)

        val confirmed = initial.copy(selectedModel = "codex/other")
        projection.read(snapshot(listOf(confirmed), seq = 102), acknowledgedBeforeRead = afterWrite)
        assertEquals(confirmed, projection.rows().threads.single())
        assertTrue(projection.acknowledgedEventIds(includeRenames = true).isEmpty())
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

        val afterWrite = projection.acknowledgedEventIds(includeRenames = true)
        projection.read(replacement, acknowledgedBeforeRead = afterWrite)
        assertEquals(other, projection.rows().threads.single())
        assertTrue(projection.acknowledgedEventIds(includeRenames = true).isEmpty())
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
                ChatReplayFixture.decodeEvents(
                    ChatReplayFixture.event(101, "model_selection_updated", initial.id),
                    ChatReplayFixture.event(102, "service_tier_updated", initial.id),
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

    private fun ChatCheckpoint.withEvents(vararg events: ChatEventsEventsItemVariant1) =
        copy(events = events.toList(), cursor = events.last().cursor())

    private fun ChatListProjection.read(
        checkpoint: ChatCheckpoint,
        completed: Map<String, ChatListProjection.OutgoingAttempt> = emptyMap(),
        acknowledgedBeforeRead: Set<String> = emptySet(),
    ) {
        reconcile(
            ChatListSync.Result(checkpoint, changed = true),
            checkpoint,
            replayChatList(checkpoint),
            completed,
            acknowledgedBeforeRead,
        )
    }

    private fun event(
        edit: ChatRowEdit,
        seq: Long,
        kind: ChatEventsEventsItemVariant1Kind,
        pinOrder: String? = null,
    ) =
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
