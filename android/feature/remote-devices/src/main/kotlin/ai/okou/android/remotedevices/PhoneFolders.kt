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
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.suspendCancellableCoroutine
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

// Evidence from the system storage provider's open descriptor. Keep it in
// memory only. Neither a SAF document ID nor a mount UUID proves separation.
internal data class LocalRoot(val path: Path, val identity: Pair<Long, Long>) {
    fun independentOf(other: LocalRoot) =
        identity != other.identity && !path.startsWith(other.path) && !other.path.startsWith(path)
}

internal data class FolderEntry(
    val folder: PhoneFolder,
    val mode: FolderMode,
    val localRoot: LocalRoot? = null,
) {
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

internal data class FolderSelection(
    val entry: FolderEntry,
    val flags: Int,
    val restoring: String?,
    val revision: Long,
)

internal enum class FolderProblem {
    Duplicate,
    Overlap,
    Different,
    Storage,
}

internal class FolderFailure(val problem: FolderProblem) : IOException()

internal data class FolderState(
    val entries: List<FolderEntry>? = null,
    val failed: Boolean = false,
) {
    fun independentMounts(source: String?, destination: String?): List<String> {
        val folders = entries ?: return emptyList()
        val changed =
            listOfNotNull(source ?: return emptyList(), destination).map { id ->
                folders.find { it.folder.mount == id }?.localRoot ?: return emptyList()
            }
        return folders.mapNotNull { entry ->
            val root = entry.localRoot ?: return@mapNotNull null
            entry.folder.mount.takeIf { changed.all(root::independentOf) }
        }
    }
}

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

private fun decodeFolders(raw: String) = Json.decodeFromString<List<PhoneFolder>>(raw)

private fun Preferences.folders(key: Preferences.Key<String>): List<PhoneFolder> =
    get(key)?.let(::decodeFolders).orEmpty()

internal fun unreferencedFolders(
    removed: List<PhoneFolder>,
    saved: Sequence<String>,
): Collection<PhoneFolder> {
    val retained = saved.map(::decodeFolders)
    if (removed.size == 1) {
        val tree = removed.first().tree
        if (retained.any { folders -> folders.any { it.tree == tree } }) return emptyList()
        return removed
    }

    val unused = removed.associateByTo(linkedMapOf()) { it.tree }
    for (folders in retained) {
        for (folder in folders) unused.remove(folder.tree)
        if (unused.isEmpty()) break
    }
    return unused.values
}

// Run on the caller's IO dispatcher. Job completion would be too late to interrupt a query.
private suspend fun <T> queryProvider(query: (CancellationSignal) -> T): T =
    suspendCancellableCoroutine { continuation ->
        val signal = CancellationSignal()
        continuation.invokeOnCancellation { signal.cancel() }
        continuation.resumeWith(runCatching { query(signal) })
    }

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
    internal val transferCache by lazy { context().cacheDir }
    private val mutableState = MutableStateFlow(FolderState())
    internal val state = mutableState.asStateFlow()
    private val nextRevision = AtomicLong()
    private var publishedRevision = 0L
    private var lastClearRevision = 0L
    private val mutableActivity = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    internal val activity = mutableActivity.asStateFlow()

    internal fun tree(uri: Uri, signal: CancellationSignal) =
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

    internal fun isCurrentSearch(revision: Long) =
        synchronized(commitLock) { cachedScope?.revision == revision }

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
                val saved = store.data.data.first()
                val entries = queryProvider { signal ->
                    resolveEntries(saved.folders(key), state.value, signal, refresh = true)
                }
                store.lock.withLock {
                    if (store.data.data.first()[key] == saved[key]) {
                        ensureActive()
                        publish(entries, revision)
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                publish(emptyList(), revision, failed = true)
            }
        }
    }

    private fun resolveEntries(
        folders: List<PhoneFolder>,
        snapshot: FolderState,
        signal: CancellationSignal,
        refresh: Boolean = false,
        selected: FolderEntry? = null,
    ): List<FolderEntry> {
        val previous = snapshot.entries.orEmpty().associateBy { it.folder.mount }
        // Defer the lookup to inspect for cancellation and per-folder error handling.
        val grants by lazy(LazyThreadSafetyMode.NONE) { readGrants() }
        return folders.map { saved ->
            if (selected != null && saved.mount == selected.folder.mount)
                return@map selected.copy(folder = saved)
            val entry = previous[saved.mount]
            // Keep the last provider name through settings changes and loss of access.
            val folder = if (entry == null) saved else saved.copy(name = entry.folder.name)
            when {
                !refresh && entry != null -> entry.copy(folder = folder)
                refresh && folders.size > 1 -> inspect(folder, signal) { grants[it] }
                else -> inspect(folder, signal)
            }
        }
    }

    private inline fun inspect(
        folder: PhoneFolder,
        signal: CancellationSignal,
        grantFor: (Uri) -> UriPermission? = ::readGrant,
    ): FolderEntry {
        signal.throwIfCanceled()
        return try {
            val uri = folder.uri
            val grant = grantFor(uri) ?: return FolderEntry(folder, FolderMode.Lost)
            val tree = tree(uri, signal)
            val root = tree.directory()
            val (mode, localRoot) = tree.access(grant.isWritePermission, root)
            FolderEntry(folder.copy(name = root.name), mode, localRoot)
        } catch (error: CancellationException) {
            throw error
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
            // Mark affected sessions cancelled before another publication can start.
            session?.revokeChanged(next)
        }
    }

    private fun validate(
        uri: Uri,
        restoring: String?,
        existing: List<PhoneFolder>,
        signal: CancellationSignal,
    ): DocumentTree {
        if (restoring != null && existing.none { it.mount == restoring && it.uri == uri })
            throw FolderFailure(FolderProblem.Different)
        val selected = tree(uri, signal)
        for (item in existing) {
            if (item.mount == restoring || item.uri.authority != uri.authority) continue
            val old = tree(item.uri, signal)
            if (old.rootId == selected.rootId) throw FolderFailure(FolderProblem.Duplicate)
            if (old.contains(selected.root) || selected.contains(old.root))
                throw FolderFailure(FolderProblem.Overlap)
        }
        return selected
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
            val revision = nextRevision.get()
            val existing = store.data.data.first().folders(key)
            val (root, access) =
                queryProvider { signal ->
                    val document = validate(uri, restoring, existing, signal)
                    val root = document.directory()
                    root to
                        document.access(
                            permissions and Intent.FLAG_GRANT_WRITE_URI_PERMISSION != 0,
                            root,
                        )
                }
            val (mode, localRoot) = access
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
            FolderSelection(FolderEntry(folder, mode, localRoot), permissions, restoring, revision)
        }

    internal suspend fun add(selection: FolderSelection, readOnly: Boolean) {
        val candidate =
            selection.entry.folder.copy(
                readOnly = readOnly || selection.entry.mode != FolderMode.Writable,
            )
        change(selection) { current, signal ->
            validate(candidate.uri, selection.restoring, current, signal)
            current.filterNot { it.mount == selection.restoring } + candidate
        }
    }

    internal suspend fun setReadOnly(mount: String, readOnly: Boolean) = change { current, signal ->
        val folder =
            current.find { it.mount == mount } ?: throw FolderFailure(FolderProblem.Storage)
        if (!readOnly && inspect(folder, signal).mode != FolderMode.Writable)
            throw FolderFailure(FolderProblem.Storage)
        current.map { if (it.mount == mount) it.copy(readOnly = readOnly) else it }
    }

    internal suspend fun remove(mount: String) = change { current, _ ->
        current.filterNot { it.mount == mount }
    }

    internal suspend fun clear() {
        try {
            withContext(io) {
                store.lock.withLock {
                    val current = store.data.data.first().folders(key)
                    save(current, emptyList(), emptyList(), null)
                    // A picker or add that was waiting on storage cannot undo unlink.
                    lastClearRevision = nextRevision.get()
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            throw IOException("Unable to clear folder access", failure)
        }
    }

    private suspend fun change(
        selection: FolderSelection? = null,
        transform: (List<PhoneFolder>, CancellationSignal) -> List<PhoneFolder>,
    ) =
        withContext(io) {
            while (true) {
                val saved = store.data.data.first()
                val current = saved.folders(key)
                val snapshot = state.value
                val (next, entries) =
                    try {
                        queryProvider { signal ->
                            val next = transform(current, signal)
                            next to
                                resolveEntries(next, snapshot, signal, selected = selection?.entry)
                        }
                    } catch (error: Exception) {
                        // A concurrent removal can invalidate an overlap or revoke its URI.
                        if (
                            error is CancellationException ||
                                store.data.data.first()[key] == saved[key]
                        )
                            throw error
                        continue
                    }
                store.lock.withLock {
                    if (selection != null && selection.revision < lastClearRevision)
                        throw FolderFailure(FolderProblem.Storage)
                    // A refresh can also update a provider name or mode without editing the store.
                    if (store.data.data.first()[key] != saved[key] || state.value != snapshot)
                        return@withLock
                    save(current, next, entries, selection)
                    return@withContext
                }
            }
        }

    private suspend fun save(
        current: List<PhoneFolder>,
        next: List<PhoneFolder>,
        entries: List<FolderEntry>,
        selection: FolderSelection?,
    ) {
        currentCoroutineContext().ensureActive()
        withContext(NonCancellable) {
            val saved =
                try {
                    if (selection != null)
                        resolver.takePersistableUriPermission(
                            selection.entry.folder.uri,
                            selection.flags,
                        )
                    store.data.edit { prefs ->
                        if (next.isEmpty()) prefs.remove(key)
                        else prefs[key] = Json.encodeToString(next)
                    }
                } catch (failure: Exception) {
                    val added = next.filter { item -> current.none { it.tree == item.tree } }
                    releaseUnused(added, store.data.data.first())
                    throw failure
                }
            publish(entries, nextRevision.incrementAndGet())
            releaseUnused(current.filter { old -> next.none { it.tree == old.tree } }, saved)
        }
    }

    private fun releaseUnused(removed: List<PhoneFolder>, saved: Preferences) {
        if (removed.isEmpty()) return
        val values = saved.asMap().values
        val unused =
            if (values.isEmpty()) removed
            else unreferencedFolders(removed, values.asSequence().filterIsInstance<String>())
        if (unused.isEmpty()) return

        val grants =
            try {
                resolver.persistedUriPermissions
            } catch (_: SecurityException) {
                return
            }
        if (unused.size == 1) {
            val uri = unused.first().uri
            grants.firstOrNull { it.uri == uri }?.let(::release)
        } else {
            val byUri = grants.associateBy { it.uri }
            for (folder in unused) byUri[folder.uri]?.let(::release)
        }
    }

    private fun release(grant: UriPermission) {
        val flags =
            (if (grant.isReadPermission) Intent.FLAG_GRANT_READ_URI_PERMISSION else 0) or
                (if (grant.isWritePermission) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
        try {
            resolver.releasePersistableUriPermission(grant.uri, flags)
        } catch (_: SecurityException) {
            // Android may revoke a grant after the snapshot was taken.
        }
    }
}
