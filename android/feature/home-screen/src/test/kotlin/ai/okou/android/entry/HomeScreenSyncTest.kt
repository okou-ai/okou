@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.entry

import ai.okou.android.SuspendGate
import ai.okou.android.chat.ConfirmedDraftMarker
import ai.okou.android.completeOnExit
import ai.okou.android.widget.InMemoryWidgetSnapshotStore
import ai.okou.android.widget.StatusChatsWidgetPublisher
import ai.okou.android.widget.WidgetSnapshotStore
import ai.okou.android.widget.widgetPushPayload
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class HomeScreenSyncTest {
    private val identity = homeSurfaceIdentity
    private val owner = Any()
    private val shortcuts = RecordingDynamicShortcutStore()
    private val store = InMemoryWidgetSnapshotStore()
    private val displayed = mutableListOf<String?>()

    private data class Inputs(
        val chats: MutableStateFlow<HomeScreenChatSnapshot>,
        val drafts: MutableStateFlow<HomeScreenDraftFlags> =
            MutableStateFlow(HomeScreenDraftFlags(emptyMap(), emptyMap())),
    ) : HomeScreenInputs {
        override fun confirmedChats() = chats

        override fun draftFlags() = drafts
    }

    private fun inputs(title: String) =
        Inputs(
            MutableStateFlow(
                HomeScreenChatSnapshot(
                    HomeScreenChatInput(
                        threads = listOf(homeSurfaceChat("chat", "10:00:00", title = title)),
                        projects = emptyList(),
                        indicators = emptyMap(),
                        unreadChatIds = emptySet(),
                    ),
                    HomeScreenConfirmation(
                        confirmedAt = 1_000L,
                        draftListReadOrder = 1,
                        confirmationRevision = 1,
                    ),
                ),
            ),
        )

    private fun TestScope.publisher(storage: WidgetSnapshotStore = store) =
        StatusChatsWidgetPublisher(
            storage,
            untitledLabel = { "New chat" },
            onChanged = { displayed += it?.chats?.first()?.title },
            ioDispatcher = StandardTestDispatcher(testScheduler),
        )

    private fun TestScope.coordinator(widget: StatusChatsWidgetPublisher?): HomeScreenSync {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val publisher = OkouDynamicShortcutPublisher(shortcuts, dispatcher) { "New chat" }
        return HomeScreenSync(backgroundScope, { publisher }, { widget }, dispatcher)
    }

    @Test
    fun recreatedOwnerCannotPublishUntilTheSignOutWipeFinishes() = runTest {
        val gate = SuspendGate()
        val heldStore =
            object : WidgetSnapshotStore by store {
                override suspend fun clear(): Boolean {
                    gate.hold()
                    return store.clear()
                }
            }
        val sync = coordinator(publisher(heldStore))
        sync.update(owner, HomeScreenSource.Active(identity, inputs("Private")))
        runCurrent()
        assertEquals(listOf("Private"), displayed)

        completeOnExit(gate.release) {
            val signingOut = launch { sync.clearAndAwait(owner) }
            gate.started.await()
            sync.detach(owner)
            sync.update(Any(), HomeScreenSource.Active(identity, inputs("Replacement")))
            runCurrent()
            assertFalse(signingOut.isCompleted)
            assertTrue(shortcuts.persisted.isEmpty())
            assertEquals(listOf("Private"), displayed)

            gate.release.complete(Unit)
            signingOut.join()
            runCurrent()
            assertEquals(listOf("Private", null, "Replacement"), displayed)
            assertEquals("Replacement", shortcuts.persisted.single().title)
        }
    }

    @Test
    fun conflatedClearStillWipesBeforeReplacementAndStaleDetachIsIgnored() = runTest {
        val sync = coordinator(publisher())
        val original = inputs("Old")
        val replacement = inputs("New")
        val nextOwner = Any()
        sync.update(owner, HomeScreenSource.Active(identity, original))
        runCurrent()

        sync.update(owner, HomeScreenSource.Clear)
        sync.detach(owner)
        sync.update(nextOwner, HomeScreenSource.Active(identity, replacement))
        sync.detach(owner)
        runCurrent()
        assertEquals(listOf("Old", null, "New"), displayed)

        original.chats.value = inputs("Late").chats.value
        replacement.chats.value = inputs("Current").chats.value
        runCurrent()
        assertEquals(listOf("Old", null, "New", "Current"), displayed)
    }

    @Test
    fun holdStopsUpdatesAndOpeningAnotherWorkspaceClearsBeforeInputsArrive() = runTest {
        val sync = coordinator(publisher())
        val source = inputs("Private")
        sync.update(owner, HomeScreenSource.Active(identity, source))
        runCurrent()
        sync.update(owner, HomeScreenSource.Hold)
        runCurrent()
        source.chats.value = inputs("Late").chats.value
        runCurrent()
        assertEquals("Private", shortcuts.persisted.single().title)
        assertEquals(listOf("Private"), displayed)

        sync.update(owner, HomeScreenSource.Active(identity.copy(workspaceId = "other")))
        runCurrent()
        assertTrue(shortcuts.persisted.isEmpty())
        assertNull(store.read())
        assertEquals(listOf("Private", null), displayed)
    }

    @Test
    fun equivalentInputsAndForegroundKeepPushUntilANewConfirmationRevision() = runTest {
        val widget = publisher()
        val sync = coordinator(widget)
        val source = inputs("Chat")
        shortcuts.acceptSet = false
        sync.update(owner, HomeScreenSource.Active(identity, source))
        runCurrent()
        assertTrue(widget.onRunPushReceived(widgetPushPayload(threadId = "chat")))
        assertEquals(1, store.read()?.unreadCount)

        val nextOwner = Any()
        shortcuts.acceptSet = true
        sync.update(nextOwner, HomeScreenSource.Active(identity, source.copy()))
        sync.onForeground(owner)
        runCurrent()
        assertTrue(shortcuts.persisted.isEmpty())
        assertEquals(1, store.read()?.unreadCount)

        sync.onForeground(nextOwner)
        runCurrent()
        assertEquals("Chat", shortcuts.persisted.single().title)
        assertEquals(1, store.read()?.unreadCount)

        val snapshot = source.chats.value
        source.chats.value =
            snapshot.copy(confirmation = snapshot.confirmation.copy(confirmationRevision = 2))
        runCurrent()
        assertEquals(0, store.read()?.unreadCount)
    }

    @Test
    fun draftMarkersRespectReadOrderAndOverridesWithoutRetryingShortcuts() = runTest {
        val sync = coordinator(publisher())
        val source = inputs("Chat")
        shortcuts.acceptSet = false
        sync.update(owner, HomeScreenSource.Active(identity, source))
        runCurrent()
        shortcuts.acceptSet = true

        val saved = mapOf("chat" to ConfirmedDraftMarker(hasContent = true, order = 2))
        source.drafts.value = HomeScreenDraftFlags(saved, emptyMap())
        runCurrent()
        assertTrue(checkNotNull(store.read()).chats.single().hasDraft)
        source.drafts.value = HomeScreenDraftFlags(saved, mapOf("chat" to false))
        runCurrent()
        assertFalse(checkNotNull(store.read()).chats.single().hasDraft)
        source.drafts.value = HomeScreenDraftFlags(saved, emptyMap())
        runCurrent()
        assertTrue(checkNotNull(store.read()).chats.single().hasDraft)

        val snapshot = source.chats.value
        source.chats.value =
            snapshot.copy(confirmation = snapshot.confirmation.copy(draftListReadOrder = 2))
        runCurrent()
        assertFalse(checkNotNull(store.read()).chats.single().hasDraft)
        assertTrue(shortcuts.persisted.isEmpty())
    }

    @Test
    fun confirmedDraftChangeUpdatesOnlyTheWidgetButARenameStillPublishesBoth() = runTest {
        val widget = publisher()
        val sync = coordinator(widget)
        val source = inputs("Original")
        shortcuts.acceptSet = false
        sync.update(owner, HomeScreenSource.Active(identity, source))
        runCurrent()
        assertFalse(checkNotNull(store.read()).chats.single().hasDraft)

        shortcuts.acceptSet = true
        val snapshot = source.chats.value
        val draft = snapshot.input.threads.single().copy(hasDraft = true)
        val withDraft =
            snapshot.copy(
                input = snapshot.input.copy(threads = listOf(draft)),
                confirmation = snapshot.confirmation.copy(confirmationRevision = 2),
            )
        source.chats.value = withDraft
        runCurrent()
        assertTrue(checkNotNull(store.read()).chats.single().hasDraft)
        assertTrue(shortcuts.persisted.isEmpty())

        // An unrelated project can load after the push without confirming the chat list.
        assertTrue(widget.onRunPushReceived(widgetPushPayload(threadId = "chat")))
        val projects = listOf(homeSurfaceProject("other"))
        val refreshed = withDraft.copy(input = withDraft.input.copy(projects = projects))
        source.chats.value = refreshed
        runCurrent()
        assertEquals(setOf("chat"), store.read()?.unreadThreadIds)
        assertTrue(shortcuts.persisted.isEmpty())

        val renamed = draft.copy(title = "Renamed", hasDraft = false)
        source.chats.value =
            refreshed.copy(
                input = refreshed.input.copy(threads = listOf(renamed)),
                confirmation = refreshed.confirmation.copy(confirmationRevision = 3),
            )
        runCurrent()
        val row = checkNotNull(store.read()).chats.single()
        assertEquals("Renamed", row.title)
        assertFalse(row.hasDraft)
        assertEquals("Renamed", shortcuts.persisted.single().title)
    }

    @Test
    fun shortcutOnlyRetriesOnNewConfirmationTimeWithoutCollectingDrafts() = runTest {
        val sync = coordinator(null)
        val source = inputs("Chat")
        shortcuts.acceptSet = false
        sync.update(owner, HomeScreenSource.Active(identity, source))
        runCurrent()
        assertEquals(1, shortcuts.publishCalls.size)
        assertEquals(0, source.drafts.subscriptionCount.value)

        shortcuts.acceptSet = true
        val snapshot = source.chats.value
        val revised = snapshot.confirmation.copy(confirmationRevision = 2)
        source.chats.value = snapshot.copy(confirmation = revised)
        runCurrent()
        assertTrue(shortcuts.persisted.isEmpty())
        source.chats.value = snapshot.copy(confirmation = revised.copy(confirmedAt = 2_000L))
        runCurrent()
        assertEquals("Chat", shortcuts.persisted.single().title)
    }
}
