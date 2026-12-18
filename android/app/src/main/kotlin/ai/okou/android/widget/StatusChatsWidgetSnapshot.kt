package ai.okou.android.widget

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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

internal const val STATUS_CHATS_SNAPSHOT_VERSION = 1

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
    val version: Int = STATUS_CHATS_SNAPSHOT_VERSION,
    val userId: String,
    val workspaceId: String,
    val unreadCount: Int,
    val workingCount: Int,
    val updatedAtMillis: Long,
    val chats: List<WidgetChatRow>,
)

interface WidgetSnapshotStore {
    val hasCachedValue: Boolean

    fun peekCached(): StatusChatsWidgetSnapshot?

    suspend fun read(): StatusChatsWidgetSnapshot?

    suspend fun write(snapshot: StatusChatsWidgetSnapshot)

    suspend fun clear()
}

/**
 * Process-owned DataStore persistence for the confirmed Status & Chats home-screen widget snapshot,
 * stored under `noBackupFilesDir` so private conversation titles stay out of cloud backup.
 */
class DataStoreWidgetSnapshotStore
internal constructor(private val preferences: DataStore<Preferences>) : WidgetSnapshotStore {
    private val access = Mutex()
    private val json = Json { ignoreUnknownKeys = true }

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
                null
            }
        cached = loaded
        cacheInitialized = true
        loaded
    }

    override suspend fun write(snapshot: StatusChatsWidgetSnapshot) {
        access.withLock {
            cached = snapshot
            cacheInitialized = true
            try {
                val encoded = json.encodeToString(snapshot)
                preferences.edit { prefs -> prefs[SNAPSHOT_KEY] = encoded }
            } catch (_: IOException) {
                // Keep in-memory cache accurate; next confirmed sync will persist again.
            }
        }
    }

    override suspend fun clear() {
        withContext(NonCancellable) {
            access.withLock {
                cached = null
                cacheInitialized = true
                try {
                    preferences.edit { prefs -> prefs.remove(SNAPSHOT_KEY) }
                } catch (_: IOException) {
                    // Best-effort local clear; memory cache is already cleared.
                }
            }
        }
    }

    private fun decode(prefs: Preferences): StatusChatsWidgetSnapshot? {
        val raw = prefs[SNAPSHOT_KEY] ?: return null
        val parsed =
            try {
                json.decodeFromString<StatusChatsWidgetSnapshot>(raw)
            } catch (_: SerializationException) {
                return null
            } catch (_: IllegalArgumentException) {
                return null
            }
        if (
            parsed.version != STATUS_CHATS_SNAPSHOT_VERSION ||
                parsed.userId.isBlank() ||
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
