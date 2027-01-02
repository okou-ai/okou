package ai.okou.android.settings

import ai.okou.android.api.ApiTransport
import ai.okou.android.api.generated.settings.DefaultModelPreference as WireDefaultModelPreference
import ai.okou.android.api.generated.settings.SettingsApi
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import retrofit2.Response

/** Prepare each model preference request on the owner dispatcher after token lookup or renewal. */
internal suspend fun <T : Any> ApiTransport.writeModelPreference(
    api: ApiTransport.Service<SettingsApi>,
    onAttemptFailed: () -> Unit,
    prepare: () -> T?,
    send: suspend SettingsApi.(String, T) -> Response<WireDefaultModelPreference>,
): WireDefaultModelPreference {
    val owner = currentCoroutineContext().minusKey(Job)
    return write(api) { token ->
        val update =
            withContext(owner) { prepare() }
                ?: throw CancellationException("Model preference save retired")
        try {
            send(token, update)
        } catch (error: IOException) {
            // The transport can suspend for renewal and invoke this block again.
            withContext(owner) { onAttemptFailed() }
            throw error
        }
    }
}
