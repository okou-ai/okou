package ai.okou.android.chat

import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.auth.workspaceStorageKey
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json

/** Keep only run IDs and ratings on disk. The editor and analytics own the submitted details. */
internal class LocalResponseFeedbackService(
    identity: WorkspaceIdentity,
    private val preferences: () -> DataStore<Preferences>,
    private val capture: (String, String, ResponseFeedback?) -> Unit,
) : ResponseFeedbackService {
    private val workspace = identity.workspaceStorageKey()

    private fun key(threadId: String) = stringPreferencesKey("$workspace:$threadId")

    private fun decode(value: String?): Map<String, ResponseRating> =
        if (value == null) emptyMap() else Json.decodeFromString<Map<String, ResponseRating>>(value)

    override suspend fun ratings(threadId: String) =
        decode(preferences().data.first()[key(threadId)])

    override suspend fun update(threadId: String, runId: String, feedback: ResponseFeedback?) {
        val key = key(threadId)
        preferences().edit { values ->
            val saved = decode(values[key])
            val next = if (feedback == null) saved - runId else saved + (runId to feedback.rating)
            if (next.isEmpty()) values.remove(key) else values[key] = Json.encodeToString(next)
        }
        capture(threadId, runId, feedback)
    }
}
