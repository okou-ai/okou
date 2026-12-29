package ai.okou.android.remotedevices

import android.net.Uri
import android.os.CancellationSignal
import android.provider.DocumentsContract
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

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
    private var onPin: (CancellationSignal) -> Unit = {}

    private fun FolderStore.owner(key: String) =
        PhoneFolders(
            { context },
            key,
            pinDirectory = { _, _, signal ->
                onPin(signal)
                val dir = context.cacheDir
                PhoneDirectory(dir, 1L to 1L, AutoCloseable {}, { dir.path }) { _, _, _ ->
                    error("Unexpected file change")
                }
            },
        ) {
            this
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
    fun cancellationReachesTheProviderAndKeepsTheLastConfirmedAccess() = runTest {
        installProvider(localRoot = context.cacheDir)
        val phone = store().owner("one")
        val mount = phone.addReadOnly(root)
        val confirmed = phone.state.value
        suspend fun cancelDuringPin(operation: suspend () -> Unit) {
            val gate = ProviderGate()
            lateinit var observed: CancellationSignal
            onPin = { signal ->
                observed = signal
                gate.blockOnce()
                signal.throwIfCanceled()
            }
            val job = launch { operation() }
            gate.whileBlocked {
                job.cancel()
                assertTrue(observed.isCanceled)
            }
            job.join()
            assertEquals(confirmed, phone.state.value)
        }
        cancelDuringPin { phone.inspectSelection(second, flags, null) }
        cancelDuringPin { phone.refresh() }
        cancelDuringPin { phone.setReadOnly(mount, false) }
        onPin = {}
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
            phone.add(picked, true)
            onRootQuery = null
            assertEquals(picked.entry, phone.readableEntries().single())
            return picked.entry.folder.mount
        }
        val original = confirm(null)
        assertNotEquals(original, confirm(original))
    }
}
