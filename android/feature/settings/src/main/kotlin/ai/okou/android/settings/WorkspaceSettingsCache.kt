package ai.okou.android.settings

import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.auth.scopeHash
import ai.okou.android.auth.workspaceStorageKey
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl

@Serializable data class ConfirmedSetting<T>(val value: T, val readAt: Long)

/** Last confirmed settings data. Android keeps it out of device backups. */
class WorkspaceSettingsCache(
    private val preferences: DataStore<Preferences>,
    private val scope: CoroutineScope,
) {
    private val access = Mutex()

    companion object {
        fun create(scope: CoroutineScope, file: () -> File) =
            WorkspaceSettingsCache(
                PreferenceDataStoreFactory.create(
                    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
                    scope = scope,
                    produceFile = file,
                ),
                scope,
            )
    }

    suspend fun <T> load(
        identity: WorkspaceIdentity,
        resource: String,
        serializer: KSerializer<T>,
    ): ConfirmedSetting<T>? = load(key(identity, resource), serializer)

    private suspend fun <T> load(
        key: Preferences.Key<String>,
        serializer: KSerializer<T>,
    ): ConfirmedSetting<T>? = access.withLock {
        try {
            preferences.data.first().decode(key, ConfirmedSetting.serializer(serializer))
        } catch (_: IOException) {
            null
        }
    }

    private fun <T> Preferences.decode(
        key: Preferences.Key<String>,
        serializer: KSerializer<T>,
    ): T? =
        try {
            this[key]?.let { Json.decodeFromString(serializer, it) }
        } catch (_: SerializationException) {
            null
        }

    internal fun saveProactive(
        identity: WorkspaceIdentity,
        values: Map<ProactiveSetting, ProactivePreference>,
        readAt: Long,
    ) = edit { stored ->
        // Proactive always refreshes on entry. Compare with stored values so the next read
        // can retry a failed cache write even when the UI already shows the confirmation.
        val serializer = ConfirmedSetting.serializer(ProactivePreference.serializer())
        for ((setting, value) in values) {
            val key = key(identity, setting.cacheKey)
            if (stored.decode(key, serializer)?.value != value) {
                stored[key] = Json.encodeToString(serializer, ConfirmedSetting(value, readAt))
            }
        }
    }

    fun <T> save(
        identity: WorkspaceIdentity,
        resource: String,
        serializer: KSerializer<T>,
        data: ConfirmedSetting<T>?,
    ) = save(key(identity, resource), serializer, data)

    private fun <T> save(
        key: Preferences.Key<String>,
        serializer: KSerializer<T>,
        data: ConfirmedSetting<T>?,
    ) = edit {
        if (data == null) it.remove(key)
        else it[key] = Json.encodeToString(ConfirmedSetting.serializer(serializer), data)
    }

    private fun edit(transform: suspend (MutablePreferences) -> Unit) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            // Queue accepted writes ahead of later restores, even when the page is closed.
            access.withLock {
                try {
                    preferences.edit(transform)
                } catch (_: IOException) {
                    // The server remains authoritative when device storage is unavailable.
                }
            }
        }
    }

    suspend fun loadEmail(
        identity: WorkspaceIdentity,
    ): ConfirmedSetting<EmailSubscription>? =
        load(emailKey(identity), EmailSubscription.serializer())

    fun saveEmail(
        identity: WorkspaceIdentity,
        data: ConfirmedSetting<EmailSubscription>?,
    ) = save(emailKey(identity), EmailSubscription.serializer(), data)

    private fun emailKey(identity: WorkspaceIdentity) =
        stringPreferencesKey(
            "${scopeHash(listOf(identity.apiOrigin.toHttpUrl().toString(), identity.userId))}-email-subscription",
        )

    private fun key(identity: WorkspaceIdentity, resource: String) =
        stringPreferencesKey(
            "${identity.workspaceStorageKey()}-${identity.authorizationScope}-$resource",
        )
}
