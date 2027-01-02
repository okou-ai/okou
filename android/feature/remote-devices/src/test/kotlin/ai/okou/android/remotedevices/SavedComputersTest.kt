@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package ai.okou.android.remotedevices

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.expectFailure
import ai.okou.android.api.generated.remotedevices.*
import ai.okou.android.api.generated.remotedevices.RemoteDeviceDirectoryDevicesItemConnectionsItemKind.ANDROID
import ai.okou.android.api.generated.remotedevices.RemoteDeviceDirectoryDevicesItemConnectionsItemKind.DESKTOP
import ai.okou.android.api.httpError
import ai.okou.android.cache.AuthorizedSnapshotFile
import ai.okou.android.cache.WorkspaceSnapshot
import androidx.lifecycle.viewModelScope
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

internal abstract class SavedComputersFixture {
    @get:Rule val temporary = TemporaryFolder()
    protected val serializer = RemoteDeviceSyncPage.serializer()
    protected val studio =
        RemoteDeviceSyncPageUpsertsItem(
            id = "studio",
            displayName = "Studio",
            hostKind = DESKTOP,
            appVersion = "2",
            osVersion = "macOS",
            supportedCapabilities = listOf("terminal"),
        )
    protected val initial =
        RemoteDeviceSyncPage("user", "org", true, 1, false, listOf(studio), emptyList())
    protected val live =
        RemoteDeviceSyncPageLive(
            owned =
                listOf(
                    RemoteDeviceSyncPageLiveOwnedItem(
                        studio.id,
                        true,
                        null,
                        listOf(
                            RemoteDeviceSyncPageLiveOwnedItemConnectionsItem(
                                id = "host",
                                kind = DESKTOP,
                                lastSeenAt = null,
                                presence =
                                    RemoteDeviceSyncPageLiveOwnedItemConnectionsItemPresence(
                                        "channel",
                                        "client",
                                    ),
                            ),
                        ),
                    ),
                ),
            shared = emptyList(),
        )
    protected val unchanged = initial.copy(reset = false, upserts = emptyList(), live = live)
    protected val cursors = mutableListOf<Long?>()
    protected val service = RemoteDeviceDirectoryFixture.FakeService()
    protected var ownedDevicesAreCurrent: suspend () -> Boolean = { false }
    protected var sync: suspend (Long?) -> RemoteDeviceSyncPage? = { null }
    protected var authorized = true
    protected val snapshotLock = Mutex()
    protected lateinit var cache: WorkspaceSnapshot
        private set

    protected lateinit var model: RemoteDeviceDirectoryModel
        private set

    protected val ui
        get() = model.uiState.value

    private fun TestScope.newModel(workspace: String = "org", phone: ThisPhone? = null) =
        RemoteDeviceDirectoryModel(
            object : RemoteDeviceDirectoryService by service {
                override suspend fun syncComputers(since: Long?): RemoteDeviceSyncPage? {
                    cursors += since
                    return sync(since)
                }
            },
            authorized = { authorized },
            snapshotClock = testScheduler.timeSource,
            phone = phone,
            savedComputers = SavedComputers("user", workspace, cache) { ownedDevicesAreCurrent() },
            onSessionFailure = { throw it },
        )

    protected fun TestScope.reopen(workspace: String = "org", phone: ThisPhone? = null) {
        model.viewModelScope.cancel()
        model = newModel(workspace, phone)
        runStep { model.setOpen(true) }
    }

    protected fun withDirectory(
        cacheDirectory: File = temporary.root,
        block: suspend TestScope.() -> Unit,
    ) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        cache =
            WorkspaceSnapshot(
                AuthorizedSnapshotFile(cacheDirectory, "computers.json", "computers", "member") {},
                dispatcher,
                snapshotLock,
            )
        Dispatchers.setMain(dispatcher)
        try {
            model = newModel()
            try {
                block()
            } finally {
                model.viewModelScope.cancel()
            }
        } finally {
            Dispatchers.resetMain()
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class SavedComputerMutationTest : SavedComputersFixture() {
    private val second = studio.copy(id = "office", displayName = "Office")

    @Test
    fun pendingDeviceDecisionDoesNotBlockAConfirmedTitleChange() = withDirectory {
        sync = { initial.copy(live = live) }
        runStep { model.setOpen(true) }
        model.setOpen(false)
        model.onExternalChange()
        sync = { unchanged }
        val decision = CompletableDeferred<Boolean>()
        ownedDevicesAreCurrent = { decision.await() }
        val picker = async { model.listForMentions() }
        try {
            runCurrent()
            assertFalse(picker.isCompleted)
            assertEquals(listOf(null), cursors)
            runStep { model.renameDevice(studio.id, "Lab") }
            assertEquals("Lab", ui.savedComputers.single().displayName)
            assertEquals("Lab", cache.read(serializer)?.upserts?.single()?.displayName)
        } finally {
            decision.complete(true)
        }
        assertEquals("Lab", picker.await().single().displayName)
        assertEquals(listOf(null, 1L, 1L), cursors)
    }

    @Test
    fun confirmedNameSurvivesLatePickerAndRecreationUntilTheNextDelta() = withDirectory {
        val original = initial.copy(upserts = listOf(studio, second), live = live)
        sync = { original }
        runStep { model.setOpen(true) }
        model.setOpen(false)
        model.onExternalChange()
        val old = CompletableDeferred<RemoteDeviceSyncPage>()
        sync = { old.await() }
        val picker = async { model.listForMentions() }
        runCurrent()
        assertEquals(listOf(null, 1L), cursors)
        runStep { model.renameDevice(studio.id, "Requested") }
        assertEquals("Requested", ui.savedComputers.first().displayName)
        sync = { unchanged }
        runStep { old.complete(original.copy(throughSeq = 2)) }
        assertEquals("Requested", picker.await().single().displayName)
        assertEquals(listOf(null, 1L, 1L), cursors)

        val next = CompletableDeferred<RemoteDeviceSyncPage>()
        sync = { next.await() }
        reopen()
        assertEquals(listOf("Requested", "Office"), ui.savedComputers.map { it.displayName })
        assertNull(ui.devices)
        val changed = second.copy(displayName = "Lab")
        runStep { next.complete(unchanged.copy(throughSeq = 3, upserts = listOf(changed))) }
        assertEquals(listOf("Requested", "Lab"), ui.savedComputers.map { it.displayName })
        assertEquals("Requested", ui.myDevices.single().displayName)
    }

    @Test
    fun unreadableCheckpointAtConfirmationCannotRestoreTheOldNameOnReturn() = withDirectory {
        sync = { initial.copy(upserts = listOf(studio, second), live = live) }
        runStep { model.setOpen(true) }
        val response = CompletableDeferred<String>()
        service.renameHandler = { _, _ -> response.await() }
        runStep { model.renameDevice(studio.id, "Lab") }
        model.setOpen(false)

        // Make the old checkpoint unavailable only during the confirmed edit.
        val file = temporary.root.resolve("computers.json")
        val previous = temporary.root.resolve("previous")
        assertTrue(file.renameTo(previous))
        runStep { response.complete("Lab") }
        assertTrue(previous.renameTo(file))

        val recovery = CompletableDeferred<RemoteDeviceSyncPage>()
        sync = { recovery.await() }
        model.onExternalChange()
        runStep { model.setOpen(true) }
        assertNull(ui.devices)
        assertEquals(listOf("Lab", "Office"), ui.savedComputers.map { it.displayName })
        assertEquals(listOf(null, null), cursors)

        val repaired =
            initial.copy(
                throughSeq = 2,
                upserts = listOf(studio.copy(displayName = "Lab"), second),
            )
        runStep { recovery.complete(repaired.copy(live = live)) }
        assertEquals(repaired, cache.read(serializer))
        sync = { awaitCancellation() }
        runStep { model.onExternalChange() }
        assertEquals(2L, cursors.last())
    }

    @Test
    fun rejectedAndCancelledRenamesPreserveTheServerNameAndWorkspaceBoundary() = withDirectory {
        sync = { initial.copy(upserts = listOf(studio, second), live = live) }
        runStep { model.setOpen(true) }
        sync = { awaitCancellation() }
        service.renameHandler = { _, _ -> "Server name" }
        runStep { model.renameDevice(studio.id, "Client name") }
        assertEquals("Server name", ui.myDevices.single().displayName)
        service.renameHandler = { _, _ -> throw httpError(400) }
        var outcome: RemoteDeviceMutationResult? = null
        runStep { model.renameDevice(studio.id, "Rejected") { outcome = it } }
        assertTrue(outcome is RemoteDeviceMutationResult.Failed)
        runStep { model.renameDevice(studio.id, "  ") { outcome = it } }
        assertEquals(RemoteDeviceMutationResult.Cancelled, outcome)

        reopen("other")
        assertTrue(ui.savedComputers.isEmpty())
        sync = { throw httpError(400) }
        reopen()
        assertEquals(RemoteDeviceReadFailure.Transient, ui.directoryFailure)
        assertEquals(listOf("Server name", "Office"), ui.savedComputers.map { it.displayName })
        assertNull(ui.devices)
    }

    @Test
    fun unlinkRemovesTheSavedPhoneTitleBeforeAnotherSync() = withDirectory {
        val store = FileAndroidHostIdentityStore({ temporary.root }, "test-phone")
        val id = "phone-1"
        store.updateHostId(store.getOrCreateInstallationId().installationId, id)
        val phone =
            ThisPhone(
                AndroidNodeHostController(
                    AndroidNodeHostControllerTest.FakeHostApi(),
                    AndroidNodeHostControllerTest.FakeHostEngine(),
                    store,
                    { AndroidHostDeviceInfo("Pixel", "1.0.0", "Android 15") },
                    dispatcher = StandardTestDispatcher(testScheduler),
                ),
            )
        try {
            val pixel = studio.copy(id = id, displayName = "Pixel", hostKind = ANDROID)
            val connection = live.owned.single().connections.single().copy(id = id, kind = ANDROID)
            val owned = live.owned.single().copy(id = id, connections = listOf(connection))
            sync = {
                initial.copy(
                    upserts = listOf(pixel, second),
                    live = live.copy(owned = listOf(owned)),
                )
            }
            reopen(phone = phone)
            assertEquals(id, phone.link.value.linkedId)
            assertEquals(listOf("Pixel", "Office"), ui.savedComputers.map { it.displayName })
            model.setOpen(false)
            runStep { model.unlinkPhone(phone.link.value) {} }
            assertEquals(PhoneLink.Unlinked, phone.link.value)
            assertEquals(listOf("Office"), ui.savedComputers.map { it.displayName })
            sync = { awaitCancellation() }
            reopen()
            assertEquals(listOf("Office"), ui.savedComputers.map { it.displayName })
            assertNull(ui.devices)
        } finally {
            runStep { phone.close() }
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class SavedComputersTest : SavedComputersFixture() {
    @Test
    fun savedTitlesRemainUntilTheLastPageCommitsRenamesAndDeletes() = withDirectory {
        val old =
            initial.copy(upserts = listOf(studio, studio.copy(id = "old", displayName = "Old")))
        cache.write(serializer, old)
        val office = studio.copy(displayName = "Office")
        val last = CompletableDeferred<RemoteDeviceSyncPage>()
        sync = { since ->
            when (since) {
                1L ->
                    initial.copy(
                        reset = false,
                        throughSeq = 2,
                        more = true,
                        upserts = listOf(office.copy(hasLocalAgentSession = true)),
                    )
                2L -> last.await()
                else -> error("Unexpected cursor $since")
            }
        }
        runStep { model.setOpen(true) }
        assertEquals(listOf(1L, 2L), cursors)
        assertEquals(listOf("Studio", "Old"), ui.savedComputers.map { it.displayName })
        assertNull(ui.devices)
        assertEquals(old, cache.read(serializer))
        runStep { last.complete(unchanged.copy(throughSeq = 3, deletes = listOf("old"))) }
        assertEquals(
            listOf(
                SavedComputer("studio", "Office", product = RemoteDeviceSoftwareProduct.DESKTOP),
            ),
            ui.savedComputers,
        )
        assertEquals("Office", ui.myDevices.single().displayName)
        assertEquals("host", ui.myDevices.single().connections.single().id)
        assertEquals(initial.copy(throughSeq = 3, upserts = listOf(office)), cache.read(serializer))
        assertEquals(ui.devices, model.listForMentions())
        assertEquals(listOf(1L, 2L), cursors)
        assertEquals(0, service.listCalls)
    }

    @Test
    fun closingWhileTheDeviceDecisionIsPendingKeepsOnlySavedTitles() = withDirectory {
        cache.write(serializer, initial)
        val decision = CompletableDeferred<Boolean>()
        ownedDevicesAreCurrent = { decision.await() }
        runStep { model.setOpen(true) }
        assertEquals("Studio", ui.savedComputers.single().displayName)
        assertNull(ui.devices)
        assertTrue(cursors.isEmpty())

        runStep { model.setOpen(false) }
        runStep { decision.complete(true) }
        assertTrue(cursors.isEmpty())
        assertEquals("Studio", ui.savedComputers.single().displayName)
        assertNull(ui.devices)
        assertEquals(initial, cache.read(serializer))
    }

    @Test
    fun currentEmptyPersonalDirectoryStillWaitsForSharedComputers() = withDirectory {
        val empty = initial.copy(throughSeq = 0, upserts = emptyList())
        cache.write(serializer, empty)
        ownedDevicesAreCurrent = { true }
        val directory = CompletableDeferred<List<RemoteDeviceItem>>()
        service.listDevicesHandler = { directory.await() }
        runStep { model.setOpen(true) }
        assertNull(ui.devices)
        val shared = RemoteDeviceItem("shared", "Shared Mac", sharedWithMe = true)
        runStep { directory.complete(listOf(shared)) }
        assertEquals(listOf(shared), ui.sharedDevices)
        assertEquals(listOf(shared), model.listForMentions())
        assertEquals(1, service.listCalls)
        assertTrue(cursors.isEmpty())
        assertEquals(empty, cache.read(serializer))
    }

    @Test
    fun sharingComesFromLiveAccessAndStaysOutOfNewAndExistingCheckpoints() = withDirectory {
        ownedDevicesAreCurrent = { true }
        val members =
            RemoteDeviceDirectoryDevicesItemSharingVariant3(
                RemoteDeviceDirectoryDevicesItemSharingVariant3Scope.MEMBERS,
                listOf("member-a"),
            )
        val privateSharing =
            RemoteDeviceDirectoryDevicesItemSharingVariant1(
                RemoteDeviceDirectoryDevicesItemSharingVariant1Scope.PRIVATE,
            )
        val privateDevice = live.owned.single().copy(sharing = privateSharing)
        val personal = studio.copy(sharing = members, hasLocalAgentSession = true)
        val snapshot = initial.copy(upserts = listOf(personal), live = live)
        sync = { snapshot.copy(live = live.copy(owned = listOf(privateDevice))) }
        assertEquals(RemoteDeviceSharingAudience.Private, model.listForMentions().single().sharing)
        assertEquals(initial, cache.read(serializer))

        // A current cursor can still have an old file containing live data.
        cache.write(serializer, snapshot)
        sync = { unchanged }
        runStep { model.setOpen(true) }
        assertNull(ui.myDevices.single().sharing)
        assertEquals("Studio", ui.savedComputers.single().displayName)
        assertEquals(initial, cache.read(serializer))
        assertEquals(listOf(null, 1L), cursors)
        assertEquals(0, service.listCalls)
    }

    @Test
    fun pickerAndDirectorySerializeSyncAndOnlyCurrentLiveRowsGrantAccess() = withDirectory {
        val response = CompletableDeferred<RemoteDeviceSyncPage>()
        sync = { response.await() }
        val picker = async { model.listForMentions() }
        runCurrent()
        runStep { model.setOpen(true) }
        assertEquals(listOf(null), cursors)
        val shared =
            RemoteDeviceDirectoryDevicesItem(
                "lab",
                "Lab",
                false,
                null,
                emptyList(),
                sharedWithMe = true,
            )
        sync = { unchanged.copy(live = live.copy(owned = emptyList())) }
        runStep { response.complete(initial.copy(live = live.copy(shared = listOf(shared)))) }
        assertEquals(listOf("Lab", "Studio"), picker.await().map { it.displayName })
        assertEquals(listOf(null, 1L), cursors)
        assertEquals("Studio", ui.savedComputers.single().displayName)
        assertEquals(emptyList<RemoteDeviceItem>(), ui.devices)
        assertEquals(initial, cache.read(serializer))
        assertEquals(0, service.listCalls)
    }

    @Test
    fun invalidFilesStartColdAndACompleteResetCanReplaceAnAheadCursor() = withDirectory {
        sync = { initial.copy(live = live) }
        for (invalid in
            listOf(
                initial.copy(userId = "other"),
                initial.copy(orgId = "other"),
                initial.copy(more = true),
                initial.copy(reset = false),
                initial.copy(throughSeq = -1),
            )) {
            cache.write(serializer, invalid)
            assertEquals("Studio", model.listForMentions().single().displayName)
            assertNull(cursors.last())
        }
        cache.write(serializer, initial.copy(throughSeq = 9, upserts = emptyList()))
        assertEquals("Studio", model.listForMentions().single().displayName)
        assertEquals(9L, cursors.last())
        assertEquals(initial, cache.read(serializer))
    }

    @Test
    fun rejectedPagesNeverReplaceTheLastCompleteCheckpoint() = withDirectory {
        sync = { unchanged }
        expectFailure<ApiFailure.IncompatibleResponse> { model.listForMentions() }
        assertNull(cache.read(serializer))
        cache.write(serializer, initial)
        val first = unchanged.copy(throughSeq = 2, more = true, live = null)
        for (invalid in
            listOf(
                first,
                first.copy(more = false),
                unchanged,
                first.copy(more = false, deletes = listOf(studio.id)),
                first.copy(more = false, upserts = listOf(studio)),
                initial.copy(more = true),
                initial.copy(orgId = "other"),
                initial.copy(userId = "other"),
            )) {
            val pages = ArrayDeque(listOf(first, invalid))
            sync = { pages.removeFirst() }
            expectFailure<ApiFailure.IncompatibleResponse> { model.listForMentions() }
            assertEquals(initial, cache.read(serializer))
        }
        assertEquals(0, service.listCalls)
    }

    @Test
    fun syncDenialEvictsTitlesAndDiskWithoutListing() = withDirectory {
        cache.write(serializer, initial)
        sync = { throw httpError(403) }
        runStep { model.setOpen(true) }
        assertEquals(RemoteDeviceReadFailure.Unavailable, ui.directoryFailure)
        assertTrue(ui.savedComputers.isEmpty())
        assertNull(cache.read(serializer))
        assertEquals(0, service.listCalls)
    }

    @Test
    fun pickerDenialRetiresSavedTitlesBeforeTheDirectoryReopens() = withDirectory {
        cache.write(serializer, initial)
        sync = { awaitCancellation() }
        runStep { model.setOpen(true) }
        assertEquals("Studio", ui.savedComputers.single().displayName)
        runStep { model.setOpen(false) }

        sync = { throw httpError(403) }
        assertEquals(403, expectFailure<ApiFailure.Http> { model.listForMentions() }.status)
        assertTrue(ui.savedComputers.isEmpty())
        assertNull(cache.read(serializer))

        sync = { awaitCancellation() }
        runStep { model.setOpen(true) }
        assertTrue(ui.directoryRefreshing)
        assertTrue(ui.savedComputers.isEmpty())
        assertEquals(listOf(1L, 1L, null), cursors)
        assertEquals(0, service.listCalls)
    }

    @Test
    fun deniedListWithoutSyncClearsBothDirectorySnapshots() = withDirectory {
        sync = { initial.copy(live = live) }
        runStep { model.setOpen(true) }
        assertEquals("Studio", ui.myDevices.single().displayName)
        runStep { model.setOpen(false) }
        model.onExternalChange()

        sync = { null }
        service.listDevicesHandler = {
            assertEquals(initial, cache.read(serializer))
            throw httpError(403)
        }
        assertEquals(403, expectFailure<ApiFailure.Http> { model.listForMentions() }.status)
        assertEquals(1, service.listCalls)
        assertEquals(listOf(null, 1L), cursors)
        assertNull(ui.devices)
        assertTrue(ui.savedComputers.isEmpty())
        assertNull(cache.read(serializer))
    }

    @Test
    fun directoryWaitsForCancelledPickerToEvictADeniedCheckpoint() = withDirectory {
        cache.write(serializer, initial)
        val response = CompletableDeferred<RemoteDeviceSyncPage?>()
        sync = { response.await() }
        service.listDevicesHandler = { throw httpError(403) }
        val picker = launch { model.listForMentions() }
        runCurrent()
        assertEquals("Studio", ui.savedComputers.single().displayName)

        snapshotLock.withLock {
            runStep { response.complete(null) }
            assertEquals(1, service.listCalls)
            assertTrue(ui.savedComputers.isEmpty())
            picker.cancel()
            sync = { awaitCancellation() }
            runStep { model.setOpen(true) }
            assertTrue(ui.directoryRefreshing)
            assertEquals(listOf(1L), cursors)
        }
        runCurrent()
        assertEquals(listOf(1L, null), cursors)
        assertTrue(ui.savedComputers.isEmpty())
        assertNull(cache.read(serializer))
    }

    @Test
    fun liveDevicesRemainUsableWhenTheCheckpointCannotBeWritten() =
        withDirectory(cacheDirectory = temporary.newFile()) {
            sync = { initial.copy(live = live) }
            runStep { model.setOpen(true) }
            assertNull(ui.directoryFailure)
            assertEquals("Studio", ui.savedComputers.single().displayName)
            assertEquals("host", ui.myDevices.single().connections.single().id)
            assertEquals(ui.devices, model.listForMentions())
            assertNull(cache.read(serializer))
            assertEquals(listOf(null), cursors)
            assertEquals(0, service.listCalls)
        }

    @Test
    fun failedEvictionPreservesTheListDenialAndBlocksStaleRestoration() = withDirectory {
        cache.write(serializer, initial)
        val file = temporary.root.resolve("computers.json")
        val previous = temporary.root.resolve("previous")
        service.listDevicesHandler = {
            // Keep the previous file but make its path impossible to evict.
            assertTrue(file.renameTo(previous))
            temporary.newFolder(file.name).resolve("child").writeText("occupied")
            throw httpError(401)
        }
        assertEquals(401, expectFailure<ApiFailure.Http> { model.listForMentions() }.status)
        assertEquals(1, service.listCalls)
        assertTrue(ui.savedComputers.isEmpty())

        assertTrue(file.renameTo(temporary.root.resolve("blocked")))
        assertTrue(previous.renameTo(file))
        assertEquals(initial, cache.read(serializer))
        val response = CompletableDeferred<RemoteDeviceSyncPage>()
        sync = { response.await() }
        runStep { model.setOpen(true) }
        assertTrue(ui.savedComputers.isEmpty())
        assertEquals(listOf(1L, null), cursors)
        val replacement = initial.copy(throughSeq = 2)
        runStep { response.complete(replacement.copy(live = live)) }
        assertEquals(replacement, cache.read(serializer))
        runStep { model.onExternalChange() }
        assertEquals(listOf(1L, null, 2L), cursors)
    }

    @Test
    fun closingDuringEvictionCannotRestoreDeniedTitlesOrStartAListRequest() = withDirectory {
        for (status in listOf(403, 404)) {
            cache.write(serializer, initial)
            val response = CompletableDeferred<RemoteDeviceSyncPage>()
            sync = { response.await() }
            runStep { model.setOpen(true) }
            assertEquals("Studio", ui.savedComputers.single().displayName)

            // Another directory holds the lease's file lock when the response arrives.
            snapshotLock.withLock {
                runStep { response.completeExceptionally(httpError(status)) }
                assertTrue(ui.savedComputers.isEmpty())
                runStep { model.setOpen(false) }
            }
            runCurrent()
            assertNull(cache.read(serializer))
            assertEquals(0, service.listCalls)
        }
    }

    @Test
    fun lateDenialAfterBackgroundingCannotClearSavedTitles() = withDirectory {
        cache.write(serializer, initial)
        sync = {
            try {
                awaitCancellation()
            } catch (_: CancellationException) {
                throw httpError(403)
            }
        }
        runStep { model.setOpen(true) }
        val titles = ui.savedComputers
        assertEquals("Studio", titles.single().displayName)
        assertEquals(listOf(1L), cursors)
        runStep { model.foregroundChanged(false) }
        assertEquals(titles, ui.savedComputers)
        assertNull(ui.directoryFailure)
        assertEquals(initial, cache.read(serializer))
    }

    @Test
    fun directoryOnlyServiceKeepsTheSavedCheckpoint() = withDirectory {
        cache.write(serializer, initial)
        val devices = listOf(RemoteDeviceItem("desktop", "Desktop"))
        service.listDevicesHandler = { devices }
        assertEquals(devices, model.listForMentions())
        assertEquals(initial, cache.read(serializer))
        assertEquals(listOf(1L), cursors)
        assertEquals(1, service.listCalls)
    }

    @Test
    fun missingDirectoryEvictsSavedTitlesAndPropagatesTheFailure() = withDirectory {
        cache.write(serializer, initial)
        sync = { throw httpError(404) }
        assertEquals(404, expectFailure<ApiFailure.Http> { model.listForMentions() }.status)
        assertNull(cache.read(serializer))
        assertTrue(ui.savedComputers.isEmpty())
        assertEquals(listOf(1L), cursors)
        assertEquals(0, service.listCalls)
    }

    @Test
    fun cancelledOrRetiredReadsCannotReplaceTheSnapshot() = withDirectory {
        cache.write(serializer, initial)
        val late = initial.copy(throughSeq = 2, upserts = emptyList(), live = live)
        sync = {
            try {
                awaitCancellation()
            } catch (_: CancellationException) {
                late
            }
        }
        runStep { model.setOpen(true) }
        assertEquals("Studio", ui.savedComputers.single().displayName)
        runStep { model.setOpen(false) }
        assertEquals(initial, cache.read(serializer))
        sync = {
            authorized = false
            late
        }
        expectFailure<CancellationException> { model.listForMentions() }
        assertEquals(initial, cache.read(serializer))
        assertEquals(listOf(1L, 1L), cursors)
    }
}
