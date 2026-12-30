package ai.okou.android.updates.play

import ai.okou.android.api.RequiredUpdate
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.google.android.play.core.appupdate.AppUpdateManager
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

private val blockedVersion = stringPreferencesKey("blocked-version")

data class PlayUpdateState(
    val installedVersion: String,
    val preparing: Boolean = true,
    val required: Boolean = false,
)

class PlayUpdates(
    private val version: String,
    private val store: DataStore<Preferences>,
    private val scope: CoroutineScope,
) {
    private val mutable = MutableStateFlow(PlayUpdateState(version))
    val state = mutable.asStateFlow()
    private var session: PlayUpdateFlow? = null

    internal fun flow(createManager: () -> AppUpdateManager): PlayUpdateFlow =
        session ?: PlayUpdateFlow(createManager()).also { session = it }

    // Do not grant access before the installed version's saved decision is known.
    val required: StateFlow<Boolean?> =
        state
            .filter { it.required || !it.preparing }
            .map { it.required }
            .stateIn(scope, SharingStarted.Eagerly, null)

    init {
        scope.launch {
            val blocked =
                try {
                    store.data.first()[blockedVersion] == version
                } catch (_: IOException) {
                    // The server will reassert the version floor on the next request.
                    false
                }
            mutable.update { it.copy(preparing = false, required = it.required || blocked) }
        }
    }

    // A 426 is binding even when the server cannot supply a parseable minimum.
    fun requireUpdate(requirement: RequiredUpdate) {
        mutable.update { it.copy(required = true) }
        scope.launch {
            try {
                store.edit { it[blockedVersion] = version }
            } catch (_: IOException) {
                // Keep the live rejection in force even if it cannot survive a restart.
            }
        }
    }
}
