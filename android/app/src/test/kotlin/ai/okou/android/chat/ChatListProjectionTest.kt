package ai.okou.android.chat

import ai.okou.android.api.generated.ChatArchive
import ai.okou.android.api.generated.ChatEventsEventsItemVariant1
import ai.okou.android.api.generated.ChatEventsEventsItemVariant1Kind
import org.junit.Assert.*
import org.junit.Test

class ChatListProjectionTest {
    @Test
    fun pendingOrderingKeepsMetadataFiltersAndProjectDetachmentCurrent() {
        val projection =
            projection(row(1, "a1"), row(2), row(3), row(4), row(5, "a2"), row(6, "a3"))
        projection.addEdits(listOf(edit(2, 1001, ChatRowAction.Pin, "a0")))
        projection.showOutgoing(id(2001), id(3))
        val expectedOrder = listOf(2, 1, 5, 6, 3, 4).map(::id)
        assertEquals(expectedOrder, projection.rows().threads.map { it.id })

        val rename = edit(1, 1002, ChatRowAction.Rename, "Saved title")
        projection.addEdits(listOf(rename), optimistic = false)
        projection.acknowledgeRename(rename)
        val projectId = id(20)
        projection.addEdits(
            listOf(
                edit(3, 1003, ChatRowAction.MoveProject, projectId),
                edit(4, 1004, ChatRowAction.Mute),
                edit(5, 1005, ChatRowAction.Archive),
                edit(6, 1006, ChatRowAction.Delete),
            ),
        )

        val rows = projection.rows()
        assertEquals(expectedOrder, rows.threads.map { it.id })
        assertEquals(listOf(3, 6, 5, 4, 2, 1).map(::id), rows.byRecency.map { it.id })
        val byId = rows.threads.associateBy { it.id }
        assertEquals("Saved title", byId.getValue(id(1)).title)
        assertEquals(time(1), byId.getValue(id(1)).renamedAt)
        assertEquals(projectId, byId.getValue(id(3)).projectId)
        assertEquals(true, byId.getValue(id(4)).muted)
        assertTrue(byId.getValue(id(5)).archived)
        assertEquals(true, byId.getValue(id(6)).hidden)
        val state = ChatListUiState(threads = rows.threads)
        assertEquals(listOf(3, 2, 1, 4).map(::id), visibleIds(state, ChatListFilter.Inbox))
        assertEquals(listOf(id(5)), visibleIds(state, ChatListFilter.Archived))
        assertEquals(listOf(id(4)), visibleIds(state, ChatListFilter.Muted))
        assertEquals(
            listOf(2, 1, 5, 6, 4).map(::id),
            chatListGroups(state).last().rankScope(state).map { it.id },
        )

        projection.setDetachedProjects(setOf(projectId))
        val detached = projection.rows()
        assertEquals(expectedOrder, detached.threads.map { it.id })
        assertNull(detached.threads.single { it.id == id(3) }.projectId)
        projection.setDetachedProjects(emptySet())
        assertEquals(projectId, projection.rows().threads.single { it.id == id(3) }.projectId)
    }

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

    private fun projection(vararg rows: ConfirmedChat) =
        ChatListProjection().apply {
            val checkpoint = snapshot(rows.toList())
            restore(checkpoint, replayChatList(checkpoint))
        }

    private fun snapshot(rows: List<ConfirmedChat>, seq: Long = 100): ChatCheckpoint {
        val cursor = ChatCursor(id(100_000 + seq.toInt()), seq)
        return ChatCheckpoint(ChatArchive(rows), cursor, emptyList(), cursor)
    }

    private fun ChatCheckpoint.withEvents(vararg events: ChatEventsEventsItemVariant1) =
        copy(events = events.toList(), cursor = events.last().cursor())

    private fun ChatListProjection.read(
        checkpoint: ChatCheckpoint,
        completed: Map<String, ChatListProjection.OutgoingAttempt> = emptyMap(),
    ) {
        reconcile(
            ChatListSync.Result(checkpoint, changed = true),
            checkpoint,
            replayChatList(checkpoint),
            completed,
            emptySet(),
        )
    }

    private fun row(index: Int, pinOrder: String? = null) =
        ConfirmedChat(
            id = id(index),
            title = "Thread $index",
            sortAt = time(index),
            createdAt = time(index),
            updatedAt = time(index),
            pinnedAt = time(0).takeIf { pinOrder != null },
            pinOrder = pinOrder,
            archived = false,
            renamedAt = null,
        )

    private fun edit(thread: Int, event: Int, action: ChatRowAction, value: String? = null) =
        ChatRowEdit(id(thread), id(event), action, value)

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

    private fun visibleIds(state: ChatListUiState, filter: ChatListFilter) =
        chatListGroups(state, filter).flatMap { it.threads }.map { it.id }

    private fun id(value: Int) = "00000000-0000-4000-8000-${value.toString().padStart(12, '0')}"

    private fun time(minute: Int) = "2026-11-13T00:${minute.toString().padStart(2, '0')}:00.000Z"
}
