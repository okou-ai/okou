package ai.okou.android.remotedevices

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.UriPermission
import android.net.Uri
import android.os.CancellationSignal
import android.provider.DocumentsContract
import androidx.core.net.toUri
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
internal data class PhoneFolder(
    val mount: String,
    val tree: String,
    val name: String,
    val readOnly: Boolean,
    val source: String? = null,
) {
    val uri: Uri
        get() = tree.toUri()
}

internal enum class FolderMode {
    Writable,
    ReadOnly,
    NoAtomicWrite,
    Lost,
    Unavailable,
}

internal data class FolderEntry(val folder: PhoneFolder, val mode: FolderMode) {
    val visible
        get() = mode != FolderMode.Lost && mode != FolderMode.Unavailable

    val writable
        get() = !folder.readOnly && mode == FolderMode.Writable
}

private fun FolderEntry.readable(grant: UriPermission?): FolderEntry? =
    when {
        !visible || grant == null -> null
        grant.isWritePermission -> this
        else -> copy(mode = FolderMode.ReadOnly)
    }

internal class PhoneSearchScope(val revision: Long, val roots: List<PhoneFolder>)

internal data class FolderSelection(val entry: FolderEntry, val flags: Int, val restoring: String?)

internal enum class FolderProblem {
    Duplicate,
    Overlap,
    Different,
    Storage,
}

internal class FolderFailure(val problem: FolderProblem) : IOException()

internal data class FolderState(val entries: List<FolderEntry>? = null, val failed: Boolean = false)

// Android persists tree permissions for the application. Releasing the last reference
// and accepting a grant in another workspace must be serialized across owners.
internal class FolderStore(val data: DataStore<Preferences>) {
    val lock = Mutex()

    companion object {
        private var instance: FolderStore? = null

        @Synchronized
        fun get(context: Context): FolderStore {
            val directory = context.noBackupFilesDir
            return instance
                ?: FolderStore(
                        PreferenceDataStoreFactory.create {
                            File(directory, "phone-folders.preferences_pb")
                        },
                    )
                    .also { instance = it }
        }
    }
}

private fun Preferences.folders(key: Preferences.Key<String>): List<PhoneFolder> =
    get(key)?.let { Json.decodeFromString<List<PhoneFolder>>(it) }.orEmpty()

/** Workspace-local selection. Persisted system permissions by themselves never grant Run access. */
class PhoneFolders
internal constructor(
    context: () -> Context,
    workspaceKey: String,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val pinDirectory: (ContentResolver, Uri, CancellationSignal) -> PhoneDirectory? =
        ::pinPhoneDirectory,
    storage: () -> FolderStore = { FolderStore.get(context()) },
) {
    private val store by lazy(storage)
    private val packages by lazy { context().packageManager }
    private val key = stringPreferencesKey(workspaceKey)
    internal val resolver by lazy { context().contentResolver }
    private val mutableState = MutableStateFlow(FolderState())
    internal val state = mutableState.asStateFlow()
    private val nextRevision = AtomicLong()
    private var publishedRevision = 0L
    private val mutableActivity = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    internal val activity = mutableActivity.asStateFlow()

    internal fun tree(uri: Uri, signal: CancellationSignal = CancellationSignal()) =
        DocumentTree(resolver, uri, signal, pinDirectory)

    @Synchronized
    internal fun updateActivity(source: PhoneFileSession) {
        if (source === session) mutableActivity.value = source.activity()
    }

    // Never wait on a provider while holding the lock for local commits and grants.
    private val commitLock = Any()
    private var cachedScope: PhoneSearchScope? = null
    private var searchRevision = 0L

    private fun selectedFolders(): List<FolderEntry> {
        val current = state.value
        if (current.failed || current.entries == null)
            throw IOException("Folder selection unavailable")
        return current.entries
    }

    internal fun selectedFolder(mount: String?, writing: Boolean): FolderEntry {
        val entry = selectedFolders().find { it.folder.mount == mount } ?: throw SecurityException()
        if (!entry.visible || writing && !entry.writable) throw SecurityException()
        return entry
    }

    private fun readGrant(uri: Uri) =
        resolver.persistedUriPermissions.find { it.uri == uri && it.isReadPermission }

    internal fun grantedFolder(mount: String?, writing: Boolean): FolderEntry {
        val entry = selectedFolder(mount, writing)
        val granted = entry.readable(readGrant(entry.folder.uri)) ?: throw SecurityException()
        if (writing && !granted.writable) throw SecurityException()
        return granted
    }

    private fun readGrants() =
        resolver.persistedUriPermissions.filter { it.isReadPermission }.associateBy { it.uri }

    internal fun readableEntries(): List<FolderEntry> {
        val grants = readGrants()
        return selectedFolders().mapNotNull { it.readable(grants[it.folder.uri]) }
    }

    // A change to the selected folders or their live Android grants retires the
    // search scope. Rust independently retires cached results on file changes.
    internal fun searchScope(): PhoneSearchScope {
        val grants = readGrants()
        return synchronized(commitLock) {
            val roots = selectedFolders().mapNotNull { it.readable(grants[it.folder.uri])?.folder }
            val current = cachedScope
            if (current != null && current.roots == roots) current
            else PhoneSearchScope(++searchRevision, roots).also { cachedScope = it }
        }
    }

    internal fun <T> commit(operation: () -> T) = synchronized(commitLock, operation)

    @Volatile
    internal var session: PhoneFileSession? = null
        private set

    @Synchronized
    internal fun activate(deadline: Long) {
        val current = session
        if (current == null) session = PhoneFileSession(this, deadline)
        else current.deadline = deadline
    }

    @Synchronized
    internal fun deactivate() {
        val old = session
        session = null
        mutableActivity.value = emptyMap()
        old?.stop()
    }

    internal suspend fun refresh() {
        val revision = nextRevision.incrementAndGet()
        withContext(io) {
            try {
                val folders = store.data.data.first().folders(key)
                val entries = resolveEntries(folders, refresh = true)
                store.lock.withLock {
                    if (store.data.data.first().folders(key) == folders) publish(entries, revision)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                publish(emptyList(), revision, failed = true)
            }
        }
    }

    private fun resolveEntries(folders: List<PhoneFolder>, refresh: Boolean): List<FolderEntry> {
        val previous = state.value.entries.orEmpty().associateBy { it.folder.mount }
        return folders.map { saved ->
            val entry = previous[saved.mount] ?: return@map inspect(saved)
            // Keep the last provider name through settings changes and loss of access.
            val folder = saved.copy(name = entry.folder.name)
            if (refresh) inspect(folder) else entry.copy(folder = folder)
        }
    }

    private fun inspect(folder: PhoneFolder): FolderEntry {
        return try {
            val uri = folder.uri
            val grant = readGrant(uri) ?: return FolderEntry(folder, FolderMode.Lost)
            val tree = tree(uri)
            val root = tree.directory()
            FolderEntry(folder.copy(name = root.name), tree.mode(grant.isWritePermission, root))
        } catch (_: SecurityException) {
            FolderEntry(folder, FolderMode.Lost)
        } catch (_: java.io.FileNotFoundException) {
            FolderEntry(folder, FolderMode.Lost)
        } catch (_: Exception) {
            FolderEntry(folder, FolderMode.Unavailable)
        }
    }

    private fun publish(entries: List<FolderEntry>, revision: Long, failed: Boolean = false) {
        val next = FolderState(entries, failed)
        synchronized(commitLock) {
            // Startup and foreground reads can overlap. A late result must not revoke a
            // newer grant, but a cancelled screen refresh must not discard startup's result.
            if (revision <= publishedRevision) return
            publishedRevision = revision
            if (mutableState.value != next) cachedScope = null
            mutableState.value = next
        }
        session?.revokeChanged(next)
    }

    private fun validate(uri: Uri, restoring: String?, existing: List<PhoneFolder>) {
        if (restoring != null && existing.none { it.mount == restoring && it.uri == uri })
            throw FolderFailure(FolderProblem.Different)
        for (item in existing) {
            if (item.mount == restoring || item.uri.authority != uri.authority) continue
            val old = tree(item.uri)
            val selected = tree(uri)
            if (old.rootId == selected.rootId) throw FolderFailure(FolderProblem.Duplicate)
            if (old.contains(selected.root) || selected.contains(old.root))
                throw FolderFailure(FolderProblem.Overlap)
        }
    }

    internal suspend fun inspectSelection(
        uri: Uri,
        flags: Int,
        restoring: String?,
    ): FolderSelection =
        withContext(io) {
            val permissions =
                flags and
                    (Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            if (
                uri.scheme != "content" ||
                    !DocumentsContract.isTreeUri(uri) ||
                    permissions and Intent.FLAG_GRANT_READ_URI_PERMISSION == 0
            )
                throw FolderFailure(FolderProblem.Storage)
            val existing = store.data.data.first().folders(key)
            validate(uri, restoring, existing)
            val document = tree(uri)
            val root = document.directory()
            val mode =
                document.mode(permissions and Intent.FLAG_GRANT_WRITE_URI_PERMISSION != 0, root)
            val previous = existing.find { it.mount == restoring }
            val folder =
                PhoneFolder(
                    UUID.randomUUID().toString(),
                    uri.toString(),
                    root.name,
                    mode != FolderMode.Writable || previous?.readOnly == true,
                    uri.authority?.let {
                        packages.resolveContentProvider(it, 0)?.loadLabel(packages)?.toString()
                    },
                )
            FolderSelection(FolderEntry(folder, mode), permissions, restoring)
        }

    internal suspend fun add(selection: FolderSelection, readOnly: Boolean) {
        val candidate =
            selection.entry.folder.copy(
                readOnly = readOnly || selection.entry.mode != FolderMode.Writable,
            )
        change(take = { resolver.takePersistableUriPermission(candidate.uri, selection.flags) }) {
            current ->
            validate(candidate.uri, selection.restoring, current)
            current.filterNot { it.mount == selection.restoring } + candidate
        }
    }

    internal suspend fun setReadOnly(mount: String, readOnly: Boolean) = change { current ->
        val folder = current.first { it.mount == mount }
        if (!readOnly && inspect(folder).mode != FolderMode.Writable)
            throw FolderFailure(FolderProblem.Storage)
        current.map { if (it.mount == mount) it.copy(readOnly = readOnly) else it }
    }

    internal suspend fun remove(mount: String) = change { current ->
        current.filterNot { it.mount == mount }
    }

    internal suspend fun clear() {
        try {
            change { emptyList() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            throw IOException("Unable to clear folder access", failure)
        }
    }

    private suspend fun change(
        take: (() -> Unit)? = null,
        transform: (List<PhoneFolder>) -> List<PhoneFolder>,
    ) =
        withContext(io) {
            store.lock.withLock {
                val current = store.data.data.first().folders(key)
                val next = transform(current)
                val added = next.filter { item -> current.none { it.tree == item.tree } }
                withContext(NonCancellable) {
                    val saved =
                        try {
                            take?.invoke()
                            store.data.edit { prefs ->
                                if (next.isEmpty()) prefs.remove(key)
                                else prefs[key] = Json.encodeToString(next)
                            }
                        } catch (failure: Exception) {
                            releaseUnused(added, store.data.data.first())
                            throw failure
                        }
                    publish(resolveEntries(next, refresh = false), nextRevision.incrementAndGet())
                    releaseUnused(
                        current.filter { old -> next.none { it.tree == old.tree } },
                        saved,
                    )
                }
            }
        }

    private fun releaseUnused(removed: List<PhoneFolder>, saved: Preferences) {
        for (folder in removed) {
            val referenced =
                saved.asMap().values.filterIsInstance<String>().any { raw ->
                    Json.decodeFromString<List<PhoneFolder>>(raw).any { it.tree == folder.tree }
                }
            if (!referenced) {
                try {
                    val grant =
                        resolver.persistedUriPermissions.firstOrNull { it.uri == folder.uri }
                            ?: continue
                    val flags =
                        (if (grant.isReadPermission) Intent.FLAG_GRANT_READ_URI_PERMISSION
                        else 0) or
                            (if (grant.isWritePermission) Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                            else 0)
                    resolver.releasePersistableUriPermission(folder.uri, flags)
                } catch (_: SecurityException) {
                    // System revocation already removed this grant.
                }
            }
        }
    }
}
