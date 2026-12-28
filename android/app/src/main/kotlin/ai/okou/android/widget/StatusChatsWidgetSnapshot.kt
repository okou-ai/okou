package ai.okou.android.widget

import ai.okou.android.api.OkouJson
import ai.okou.android.auth.AuthenticationState
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException

internal const val STATUS_CHATS_SNAPSHOT_VERSION = 3
internal const val WIDGET_AUTH_READY_TIMEOUT_MS = 5_000L

@Serializable
enum class WidgetChatState {
    Unread,
    Working,
    Idle,
}

@Serializable
data class WidgetChatRow(
    val threadId: String,
    val title: String,
    val state: WidgetChatState,
    val hasDraft: Boolean,
    val sortAtMillis: Long,
    val untitled: Boolean = false,
)

@Serializable
data class StatusChatsWidgetSnapshot(
    val version: Int,
    val userId: String,
    val sessionId: String,
    val workspaceId: String,
    val updatedAtMillis: Long,
    val chats: List<WidgetChatRow>,
    val unreadThreadIds: Set<String>,
    val workingThreadIds: Set<String>,
) {
    val unreadCount: Int
        get() = unreadThreadIds.size

    val workingCount: Int
        get() = workingThreadIds.size
}

internal fun AuthenticationState.authorizesWidgetSnapshot(
    snapshot: StatusChatsWidgetSnapshot,
): Boolean {
    if (!initialized || failed || !complete) return false
    val current = session ?: return false
    if (!current.active || current.choosingWorkspace) return false
    if (
        current.userId != snapshot.userId ||
            current.sessionId != snapshot.sessionId ||
            current.workspaceId != snapshot.workspaceId
    ) {
        return false
    }
    val memberships = membershipAccess
    if (memberships != null && memberships.none { it.workspaceId == snapshot.workspaceId }) {
        return false
    }
    return true
}

interface WidgetSnapshotStore {
    val hasCachedValue: Boolean

    fun peekCached(): StatusChatsWidgetSnapshot?

    suspend fun read(): StatusChatsWidgetSnapshot?

    suspend fun write(snapshot: StatusChatsWidgetSnapshot): Boolean

    suspend fun clear(): Boolean
}

/**
 * Process-owned DataStore persistence for the confirmed Status & Chats home-screen widget snapshot,
 * stored under `noBackupFilesDir` so private conversation titles stay out of cloud backup.
 */
class DataStoreWidgetSnapshotStore
internal constructor(private val preferences: DataStore<Preferences>) : WidgetSnapshotStore {
    private val access = Mutex()
    @Volatile private var cacheInitialized = false
    @Volatile private var cached: StatusChatsWidgetSnapshot? = null

    override val hasCachedValue: Boolean
        get() = cacheInitialized

    override fun peekCached(): StatusChatsWidgetSnapshot? = cached

    override suspend fun read(): StatusChatsWidgetSnapshot? = access.withLock {
        if (cacheInitialized) return@withLock cached
        val loaded =
            try {
                decode(preferences.data.first())
            } catch (_: IOException) {
                return@withLock null
            }
        cached = loaded
        cacheInitialized = true
        loaded
    }

    override suspend fun write(snapshot: StatusChatsWidgetSnapshot): Boolean = access.withLock {
        currentCoroutineContext().ensureActive()
        val encoded = OkouJson.encodeToString(snapshot)
        var settled = false
        try {
            preferences.edit { prefs -> prefs[SNAPSHOT_KEY] = encoded }
            cached = snapshot
            cacheInitialized = true
            settled = true
            true
        } catch (_: IOException) {
            // Keep in-memory cache accurate; callers may retry persistence on the next sync.
            cached = snapshot
            cacheInitialized = true
            settled = true
            false
        } finally {
            if (!settled) {
                // Cancellation or unexpected failure leaves disk state uncertain; reload on read.
                cached = null
                cacheInitialized = false
            }
        }
    }

    override suspend fun clear(): Boolean =
        withContext(NonCancellable) {
            access.withLock {
                cached = null
                cacheInitialized = true
                try {
                    preferences.edit { prefs -> prefs.remove(SNAPSHOT_KEY) }
                    true
                } catch (_: IOException) {
                    // Memory cache is already cleared; report persistence failure for recovery.
                    false
                }
            }
        }

    private fun decode(prefs: Preferences): StatusChatsWidgetSnapshot? {
        val raw = prefs[SNAPSHOT_KEY] ?: return null
        val parsed =
            try {
                OkouJson.decodeFromString<StatusChatsWidgetSnapshot>(raw)
            } catch (_: SerializationException) {
                return null
            } catch (_: IllegalArgumentException) {
                return null
            }
        if (
            parsed.version != STATUS_CHATS_SNAPSHOT_VERSION ||
                parsed.userId.isBlank() ||
                parsed.sessionId.isBlank() ||
                parsed.workspaceId.isBlank()
        ) {
            return null
        }
        return parsed
    }

    companion object {
        private val SNAPSHOT_KEY = stringPreferencesKey("snapshot")

        fun create(scope: CoroutineScope, file: () -> File): DataStoreWidgetSnapshotStore =
            DataStoreWidgetSnapshotStore(
                PreferenceDataStoreFactory.create(
                    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
                    scope = scope,
                    produceFile = file,
                ),
            )
    }
}
