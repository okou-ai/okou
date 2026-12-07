package ai.okou.android.push

import ai.okou.android.api.generated.RegisterAndroidPushRequestApplicationId
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

@Serializable
data class ConfirmedPushBinding(
    val apiOrigin: String,
    val userId: String,
    val sessionId: String,
    val applicationId: RegisterAndroidPushRequestApplicationId,
    val fcmToken: String,
    val revision: Long,
)

@Serializable
data class AttemptedPushSession(
    val apiOrigin: String,
    val userId: String,
    val sessionId: String,
)

data class AndroidPushRecord(
    val installationId: String? = null,
    val revision: Long = 0L,
    val confirmed: ConfirmedPushBinding? = null,
    val attempted: AttemptedPushSession? = null,
    val permissionPrompted: Boolean = false,
)

/** Installation-scoped push registration store kept out of Android device backups. */
class AndroidPushStore
internal constructor(
    private val preferences: DataStore<Preferences>,
    private val generateInstallationId: () -> String = { UUID.randomUUID().toString() },
) {
    private val access = Mutex()
    private val json = Json { ignoreUnknownKeys = true }

    internal companion object {
        private val INSTALLATION_ID = stringPreferencesKey("installation_id")
        private val REVISION = longPreferencesKey("revision")
        private val CONFIRMED = stringPreferencesKey("confirmed_binding")
        private val ATTEMPTED = stringPreferencesKey("attempted_session")
        private val PERMISSION_PROMPTED = booleanPreferencesKey("permission_prompted")

        fun create(
            scope: CoroutineScope,
            generateInstallationId: () -> String = { UUID.randomUUID().toString() },
            file: () -> File,
        ): AndroidPushStore =
            AndroidPushStore(
                PreferenceDataStoreFactory.create(
                    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
                    scope = scope,
                    produceFile = file,
                ),
                generateInstallationId,
            )
    }

    suspend fun read(): AndroidPushRecord = access.withLock {
        try {
            decode(preferences.data.first())
        } catch (_: IOException) {
            AndroidPushRecord()
        }
    }

    suspend fun hasPromptedPermission(): Boolean = read().permissionPrompted

    /**
     * Atomically records that the one-time Android 13+ notification permission prompt has been
     * shown on this installation. Returns true only when transitioning from false to true.
     */
    suspend fun markPermissionPrompted(): Boolean = access.withLock {
        try {
            var flipped = false
            preferences.edit { prefs ->
                if (prefs[PERMISSION_PROMPTED] != true) {
                    prefs[PERMISSION_PROMPTED] = true
                    flipped = true
                }
            }
            flipped
        } catch (_: IOException) {
            false
        }
    }

    /**
     * Atomically allocate/preserve [installationId], increment [revision], and optionally mark an
     * attempted session before issuing an HTTP mutation.
     */
    suspend fun nextMutation(attemptedSession: AttemptedPushSession? = null): Pair<String, Long> =
        access.withLock {
            var allocatedId = ""
            var allocatedRevision = 0L
            preferences.edit { prefs ->
                val currentId =
                    prefs[INSTALLATION_ID]?.takeIf { it.isNotBlank() } ?: generateInstallationId()
                val nextRevision = (prefs[REVISION] ?: 0L) + 1L
                prefs[INSTALLATION_ID] = currentId
                prefs[REVISION] = nextRevision
                if (attemptedSession != null) {
                    prefs[ATTEMPTED] = json.encodeToString(attemptedSession)
                }
                allocatedId = currentId
                allocatedRevision = nextRevision
            }
            allocatedId to allocatedRevision
        }

    suspend fun confirmRegistration(binding: ConfirmedPushBinding) {
        access.withLock {
            try {
                preferences.edit { prefs ->
                    val currentRevision = prefs[REVISION] ?: 0L
                    if (binding.revision < currentRevision) return@edit
                    prefs[CONFIRMED] = json.encodeToString(binding)
                    prefs[ATTEMPTED] =
                        json.encodeToString(
                            AttemptedPushSession(
                                binding.apiOrigin,
                                binding.userId,
                                binding.sessionId,
                            ),
                        )
                }
            } catch (_: IOException) {
                // Next foreground sync will re-confirm with a newer revision.
            }
        }
    }

    suspend fun clearBindingForSession(
        apiOrigin: String,
        userId: String,
        sessionId: String,
        atLeastRevision: Long,
    ) {
        access.withLock {
            try {
                preferences.edit { prefs ->
                    val current = decode(prefs)
                    val confirmed = current.confirmed
                    if (
                        confirmed != null &&
                            confirmed.apiOrigin == apiOrigin &&
                            confirmed.userId == userId &&
                            confirmed.sessionId == sessionId &&
                            confirmed.revision <= atLeastRevision
                    ) {
                        prefs.remove(CONFIRMED)
                    }
                    val attempted = current.attempted
                    if (
                        attempted != null &&
                            attempted.apiOrigin == apiOrigin &&
                            attempted.userId == userId &&
                            attempted.sessionId == sessionId
                    ) {
                        prefs.remove(ATTEMPTED)
                    }
                }
            } catch (_: IOException) {
                // Local cleanup failure leaves revision intact for the next sync.
            }
        }
    }

    suspend fun clearBindingsOutsideSession(
        apiOrigin: String,
        userId: String?,
        sessionId: String?,
    ) {
        access.withLock {
            try {
                val current = decode(preferences.data.first())
                val dropConfirmed =
                    current.confirmed != null &&
                        (current.confirmed.apiOrigin != apiOrigin ||
                            current.confirmed.userId != userId ||
                            current.confirmed.sessionId != sessionId)
                val dropAttempted =
                    current.attempted != null &&
                        (current.attempted.apiOrigin != apiOrigin ||
                            current.attempted.userId != userId ||
                            current.attempted.sessionId != sessionId)
                if (!dropConfirmed && !dropAttempted) return@withLock
                preferences.edit { prefs ->
                    if (dropConfirmed) prefs.remove(CONFIRMED)
                    if (dropAttempted) prefs.remove(ATTEMPTED)
                }
            } catch (_: IOException) {
                // Preserve installationId and revision even if local cleanup fails.
            }
        }
    }

    private fun decode(prefs: Preferences): AndroidPushRecord {
        val installationId = prefs[INSTALLATION_ID]?.takeIf { it.isNotBlank() }
        val revision = (prefs[REVISION] ?: 0L).coerceAtLeast(0L)
        val confirmed =
            prefs[CONFIRMED]?.let { raw ->
                try {
                    json.decodeFromString<ConfirmedPushBinding>(raw)
                } catch (_: SerializationException) {
                    null
                }
            }
        val attempted =
            prefs[ATTEMPTED]?.let { raw ->
                try {
                    json.decodeFromString<AttemptedPushSession>(raw)
                } catch (_: SerializationException) {
                    null
                }
            }
        val permissionPrompted = prefs[PERMISSION_PROMPTED] == true
        return AndroidPushRecord(
            installationId,
            revision,
            confirmed,
            attempted,
            permissionPrompted,
        )
    }
}
