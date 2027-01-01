package ai.okou.android.remotedevices

import android.content.Intent
import android.net.Uri
import android.os.CancellationSignal
import android.provider.DocumentsContract
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadow.api.Shadow

@Implements(CancellationSignal::class)
class ObservingCancellationSignal {
    @RealObject private lateinit var signal: CancellationSignal

    @Implementation
    fun __constructor__() {
        lastSignal = signal
    }

    companion object {
        @Volatile var lastSignal: CancellationSignal? = null
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-mdpi")
internal class PhoneFolderConcurrencyTest : PhoneFileFixture() {
    private class ProviderGate {
        private val started = CompletableDeferred<Unit>()
        private val release = CompletableDeferred<Unit>()

        fun blockOnce() {
            if (started.complete(Unit)) runBlocking { release.await() }
        }

        suspend fun whileBlocked(action: suspend () -> Unit) {
            try {
                started.await()
                action()
            } finally {
                release.complete(Unit)
            }
        }
    }

    private fun TestScope.store() =
        FolderStore(
            PreferenceDataStoreFactory.create(scope = backgroundScope) {
                File(context.cacheDir, "folders.preferences_pb")
            },
        )

    private val root = DocumentsContract.buildTreeDocumentUri(localAuthority, "r")
    private val second = DocumentsContract.buildTreeDocumentUri(localAuthority, "second")

    private fun FolderStore.owner(key: String) = PhoneFolders({ context }, key) { this }

    @Test
    @Config(shadows = [CountingDocumentResolver::class])
    fun refreshReadsGrantsOnceAndInspectsOnlyReadableRootsInThisWorkspace() = runTest {
        installProvider()
        installProvider(localRoot = context.cacheDir)
        val store = store()
        store.owner("other").addReadOnly(tree)
        val phone = store.owner("one")
        val resolver = Shadow.extract<CountingDocumentResolver>(phone.resolver)
        resolver.queries = 0
        phone.refresh()
        assertEquals(0, resolver.queries)
        assertTrue(checkNotNull(phone.state.value.entries).isEmpty())

        phone.add(phone.inspectSelection(root, flags, null), false)
        phone.add(phone.inspectSelection(second, flags, null), false)
        val reopened = store.owner("one")
        suspend fun refresh(roots: Int, vararg modes: FolderMode): List<FolderEntry> {
            resolver.queries = 0
            documentQueries = 0
            reopened.refresh()
            assertEquals(1, resolver.queries)
            assertEquals(roots, documentQueries)
            val entries = checkNotNull(reopened.state.value.entries)
            assertEquals(modes.toList(), entries.map { it.mode })
            return entries
        }

        refresh(2, FolderMode.Writable, FolderMode.Writable)
        secondName = "Receipts"
        phone.resolver.releasePersistableUriPermission(
            second,
            Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
        )
        val renamed = refresh(2, FolderMode.Writable, FolderMode.ReadOnly)
        assertEquals("Receipts", renamed.last().folder.name)

        phone.resolver.releasePersistableUriPermission(second, flags)
        onRootQuery = { error("Storage offline") }
        val unavailable = refresh(1, FolderMode.Unavailable, FolderMode.Lost)
        assertEquals("Receipts", unavailable.last().folder.name)
        onRootQuery = null
        refresh(1, FolderMode.Writable, FolderMode.Lost)
    }

    @Test
    fun aBlockedRefreshCannotRestoreRevokedAccessOrUndoANewerEdit() = runTest {
        installProvider(localRoot = context.cacheDir)
        val phone = store().owner("one")
        val first = phone.addReadOnly(root)
        val last = phone.addReadOnly(second)
        phone.activate(Long.MAX_VALUE)
        try {
            val session = checkNotNull(phone.session)
            var revoked = false
            val search = session.newTransfer(Long.MAX_VALUE) { revoked = true }
            assertEquals(200, search.open("search", "/$last").status)
            val gate = ProviderGate()
            onRootQuery = gate::blockOnce
            val older = launch { phone.refresh() }
            gate.whileBlocked {
                phone.resolver.releasePersistableUriPermission(second, flags)
                assertEquals(403, session.transfer().open("stat", "/$last").status)
                phone.refresh()
                assertTrue(revoked)
                phone.remove(first)
            }
            older.join()
            val remaining = checkNotNull(phone.state.value.entries).single()
            assertEquals(last, remaining.folder.mount)
            assertEquals(FolderMode.Lost, remaining.mode)
            assertEquals(403, session.transfer().open("stat", "/$last").status)
        } finally {
            phone.deactivate()
        }
    }

    @Test
    fun cleanupReadsEachRetainedListOnceAndStopsWhenAllTreesAreShared() {
        fun folder(id: String) = PhoneFolder(id, "content://docs/tree/$id", id, true)
        val saved = listOf("a", "b", "c").map { Json.encodeToString(listOf(folder(it))) }
        fun check(removed: List<String>, expected: List<String>, expectedReads: Int) {
            var reads = 0
            val remaining =
                unreferencedFolders(removed.map(::folder), saved.asSequence().onEach { reads++ })
            assertEquals(expected.map(::folder), remaining.toList())
            assertEquals(expectedReads, reads)
        }

        check(listOf("e", "d"), listOf("e", "d"), 3)
        check(listOf("a", "d", "c"), listOf("d"), 3)
        check(listOf("a", "b"), emptyList(), 2)
        check(listOf("a"), emptyList(), 1)
    }

    @Test
    @Config(shadows = [CountingDocumentResolver::class])
    fun clearSkipsSharedTreesUntilTheirLastWorkspaceUnlinks() = runTest {
        installProvider()
        val store = store()
        val one = store.owner("one")
        val two = store.owner("two")
        val three = store.owner("three")
        val other = DocumentsContract.buildTreeDocumentUri(authority, "second")
        for (owner in listOf(one, two)) {
            owner.addReadOnly(tree)
            owner.addReadOnly(other)
        }
        three.addReadOnly(tree)
        val resolver = Shadow.extract<CountingDocumentResolver>(one.resolver)
        resolver.queries = 0
        one.clear()
        one.clear()
        assertEquals(0, resolver.queries)
        assertEquals(listOf(tree, other), two.readableEntries().map { it.folder.uri })
        resolver.queries = 0
        two.clear()
        assertEquals(1, resolver.queries)
        assertEquals(tree, one.resolver.persistedUriPermissions.single().uri)
        three.clear()
        assertTrue(one.resolver.persistedUriPermissions.isEmpty())
    }

    @Test
    @Config(shadows = [CountingDocumentResolver::class])
    fun batchReleaseSkipsMissingGrantsUsesHeldFlagsAndContinuesAfterRevocation() = runTest {
        installProvider()
        installProvider(localRoot = context.cacheDir)
        val phone = store().owner("one")
        val other = DocumentsContract.buildTreeDocumentUri(authority, "second")
        val read = Intent.FLAG_GRANT_READ_URI_PERMISSION
        phone.addReadOnly(root)
        phone.addReadOnly(tree)
        phone.add(phone.inspectSelection(other, read, null), true)
        phone.resolver.releasePersistableUriPermission(root, flags)
        phone.resolver.releasePersistableUriPermission(tree, read)
        val resolver = Shadow.extract<CountingDocumentResolver>(phone.resolver)
        val released = mutableListOf<Pair<Uri, Int>>()
        resolver.afterRelease = { uri, mode ->
            released.add(uri to mode)
            if (uri == tree) throw SecurityException("Revoked during release")
        }
        resolver.queries = 0
        phone.clear()
        assertEquals(1, resolver.queries)
        assertEquals(
            listOf(tree to Intent.FLAG_GRANT_WRITE_URI_PERMISSION, other to read),
            released,
        )
        assertTrue(phone.resolver.persistedUriPermissions.isEmpty())
    }

    @Test
    @Config(shadows = [CountingDocumentResolver::class])
    fun anotherWorkspaceCanReacquireATreeAfterBatchRelease() = runTest {
        installProvider()
        val store = store()
        val phone = store.owner("one")
        val other =
            PhoneFolders({ context }, "two", StandardTestDispatcher(testScheduler)) { store }
        val target = DocumentsContract.buildTreeDocumentUri(authority, "second")
        phone.addReadOnly(tree)
        phone.addReadOnly(target)
        val pending = other.inspectSelection(target, flags, null)
        val gate = ProviderGate()
        val resolver = Shadow.extract<CountingDocumentResolver>(phone.resolver)
        resolver.afterRelease = { uri, _ -> if (uri == tree) gate.blockOnce() }
        resolver.queries = 0
        val clear = launch { phone.clear() }
        coroutineScope {
            gate.whileBlocked {
                val add = launch { other.add(pending, true) }
                testScheduler.runCurrent()
                assertFalse(add.isCompleted)
            }
        }
        clear.join()
        assertEquals(1, resolver.queries)
        assertEquals(target, other.readableEntries().single().folder.uri)
        assertEquals(target, phone.resolver.persistedUriPermissions.single().uri)
    }

    @Test
    fun failedAddReleasesOnlyANewGrant() = runTest {
        installProvider()
        val store = store()
        val other = store.owner("one")
        other.addReadOnly(tree)
        val failure = IOException("Cannot save selection")
        val failing =
            object : DataStore<Preferences> by store.data {
                override suspend fun updateData(
                    transform: suspend (t: Preferences) -> Preferences,
                ): Preferences = throw failure
            }
        val phone = FolderStore(failing).owner("two")
        for (uri in listOf(tree, DocumentsContract.buildTreeDocumentUri(authority, "second"))) {
            try {
                phone.addReadOnly(uri)
                fail("Expected the failed write")
            } catch (error: IOException) {
                assertEquals(failure.message, error.message)
            }
            assertEquals(tree, phone.resolver.persistedUriPermissions.single().uri)
        }
    }

    @Test
    fun blockedAddCannotDelayRevocationOrRegrantAccessAfterUnlink() =
        revokeWhileBlocked(adding = true)

    @Test
    fun blockedWriteInspectionCannotDelayRevocationOrRestoreARemovedMount() =
        revokeWhileBlocked(adding = false)

    private fun revokeWhileBlocked(adding: Boolean) = runTest {
        installProvider(localRoot = context.cacheDir)
        val store = store()
        val phone = store.owner("one")
        val other = store.owner("two")
        val shared = phone.inspectSelection(second, flags, null)
        phone.add(shared, false)
        val mount = shared.entry.folder.mount
        assertTrue(phone.selectedFolder(mount, false).writable)
        val otherMount = other.addReadOnly(second)
        val pending = phone.inspectSelection(root, flags, null)
        val gate = ProviderGate()
        if (adding) onChildCheck = { gate.blockOnce() }
        else {
            phone.add(pending, true)
            onRootQuery = gate::blockOnce
        }
        val change = launch {
            try {
                if (adding) phone.add(pending, false)
                else phone.setReadOnly(pending.entry.folder.mount, false)
                fail("Unlink must retire the pending change")
            } catch (error: FolderFailure) {
                assertEquals(FolderProblem.Storage, error.problem)
            }
        }
        gate.whileBlocked {
            phone.setReadOnly(mount, true)
            assertFalse(phone.selectedFolder(mount, false).writable)
            other.remove(otherMount)
            assertTrue(phone.resolver.persistedUriPermissions.any { it.uri == second })
            phone.remove(mount)
            assertFalse(phone.resolver.persistedUriPermissions.any { it.uri == second })
            phone.clear()
            assertTrue(checkNotNull(phone.state.value.entries).isEmpty())
        }
        change.join()
        phone.refresh()
        assertTrue(checkNotNull(phone.state.value.entries).isEmpty())
        assertTrue(phone.resolver.persistedUriPermissions.isEmpty())
    }

    @Test
    fun addRechecksDuplicatesAfterAnotherSelectionWins() =
        competingAdd(tree, FolderProblem.Duplicate)

    @Test
    fun addRechecksOverlapsAfterAnotherSelectionWins() =
        competingAdd(
            DocumentsContract.buildTreeDocumentUri(authority, "sub"),
            FolderProblem.Overlap,
        )

    private fun competingAdd(winner: Uri, expected: FolderProblem) = runTest {
        installProvider()
        val phone = store().owner("one")
        val existing = DocumentsContract.buildTreeDocumentUri(authority, "second")
        phone.addReadOnly(existing)
        val pending = phone.inspectSelection(tree, flags, null)
        val gate = ProviderGate()
        onChildCheck = { gate.blockOnce() }
        val change = launch {
            try {
                phone.add(pending, true)
                fail("Expected $expected")
            } catch (error: FolderFailure) {
                assertEquals(expected, error.problem)
            }
        }
        gate.whileBlocked { phone.addReadOnly(winner) }
        change.join()
        phone.refresh()
        assertEquals(listOf(existing, winner), phone.readableEntries().map { it.folder.uri })
        assertEquals(
            setOf(existing, winner),
            phone.resolver.persistedUriPermissions.map { it.uri }.toSet(),
        )
    }

    @Test
    fun removingAnOverlapDuringValidationLetsTheNewSelectionProceed() = runTest {
        installProvider()
        val phone = store().owner("one")
        val pending = phone.inspectSelection(tree, flags, null)
        val nested = phone.addReadOnly(DocumentsContract.buildTreeDocumentUri(authority, "sub"))
        val gate = ProviderGate()
        onChildCheck = { gate.blockOnce() }
        val add = launch { phone.add(pending, true) }
        gate.whileBlocked { phone.remove(nested) }
        add.join()
        assertEquals(tree, phone.readableEntries().single().folder.uri)
        assertEquals(tree, phone.resolver.persistedUriPermissions.single().uri)
    }

    @Test
    fun aRenameRefreshedDuringValidationSurvivesTheAdd() = runTest {
        installProvider()
        val phone = store().owner("one")
        val mount = phone.addReadOnly(DocumentsContract.buildTreeDocumentUri(authority, "second"))
        val pending = phone.inspectSelection(tree, flags, null)
        val gate = ProviderGate()
        onChildCheck = { gate.blockOnce() }
        val add = launch { phone.add(pending, true) }
        gate.whileBlocked {
            secondName = "Renamed"
            phone.refresh()
        }
        add.join()
        assertEquals("Renamed", phone.selectedFolder(mount, false).folder.name)
        assertEquals(2, phone.readableEntries().size)
    }

    @Test
    @Config(shadows = [ObservingCancellationSignal::class])
    fun cancellationReachesTheProviderAndKeepsTheLastConfirmedAccess() = runTest {
        installProvider(localRoot = context.cacheDir)
        val phone = store().owner("one")
        val mount = phone.addReadOnly(root)
        val confirmed = phone.state.value
        suspend fun cancelDuringQuery(operation: suspend () -> Unit) {
            val gate = ProviderGate()
            lateinit var observed: CancellationSignal
            onDocumentQuery = {
                observed = checkNotNull(ObservingCancellationSignal.lastSignal)
                gate.blockOnce()
                observed.throwIfCanceled()
            }
            val job = launch { operation() }
            gate.whileBlocked {
                job.cancel()
                assertTrue(observed.isCanceled)
            }
            job.join()
            assertEquals(confirmed, phone.state.value)
        }
        cancelDuringQuery { phone.inspectSelection(second, flags, null) }
        cancelDuringQuery { phone.refresh() }
        cancelDuringQuery { phone.setReadOnly(mount, false) }
        onDocumentQuery = null
        phone.refresh()
        assertFalse(phone.selectedFolder(mount, false).writable)
    }

    @Test
    fun cancelledContainmentCheckStopsBeforeTheReverseCallOrGrant() = runTest {
        installProvider()
        val phone = store().owner("one")
        val existing = DocumentsContract.buildTreeDocumentUri(authority, "second")
        phone.addReadOnly(existing)
        val selection = phone.inspectSelection(tree, flags, null)
        val gate = ProviderGate()
        val checks = mutableListOf<String>()
        onChildCheck = { id ->
            checks.add(id)
            gate.blockOnce()
        }
        val add = launch { phone.add(selection, true) }
        gate.whileBlocked { add.cancel() }
        add.join()
        assertEquals(listOf("r"), checks)
        assertEquals(existing, phone.resolver.persistedUriPermissions.single().uri)
        assertEquals(existing, phone.readableEntries().single().folder.uri)
    }

    @Test
    fun addingAndRestoringKeepTheInspectedEntryWithoutAnotherRootQuery() = runTest {
        installProvider()
        val phone = store().owner("one")
        suspend fun confirm(restoring: String?): String {
            val picked = phone.inspectSelection(tree, flags, restoring)
            onRootQuery = { fail("Unexpected lookup during confirmation") }
            phone.add(picked, false)
            onRootQuery = null
            assertEquals(picked.entry, phone.readableEntries().single())
            return picked.entry.folder.mount
        }
        val original = confirm(null)
        assertNotEquals(original, confirm(original))
    }
}
