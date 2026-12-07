package ai.okou.android.push

import ai.okou.android.BuildConfig
import ai.okou.android.api.generated.RegisterAndroidPushRequestApplicationId
import android.content.Context
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.messaging.FirebaseMessaging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal data class FirebasePushConfig(
    val applicationId: String,
    val apiApplicationId: RegisterAndroidPushRequestApplicationId,
    val firebaseAppId: String,
    val apiKey: String,
    val projectId: String,
    val gcmSenderId: String,
    val storageBucket: String,
)

internal object FirebasePushConfigs {
    private const val PROJECT_ID = "vm0-ai-488909"
    private const val GCM_SENDER_ID = "662642595011"
    private const val STORAGE_BUCKET = "vm0-ai-488909.firebasestorage.app"
    // Public Firebase Android client identifier for vm0-ai-488909 (non-secret client config).
    private const val PUBLIC_CLIENT_KEY =
        "AIzaSyBFP2xDgQqdqmHSnbTfKlhKFOGI0LFaF5M" // gitleaks:allow

    fun forApplicationId(applicationId: String): FirebasePushConfig? =
        when (applicationId) {
            "ai.okou.android" ->
                FirebasePushConfig(
                    applicationId = applicationId,
                    apiApplicationId = RegisterAndroidPushRequestApplicationId.AI_OKOU_ANDROID,
                    firebaseAppId = "1:662642595011:android:ebbda5d6953a70cad33e76",
                    apiKey = PUBLIC_CLIENT_KEY,
                    projectId = PROJECT_ID,
                    gcmSenderId = GCM_SENDER_ID,
                    storageBucket = STORAGE_BUCKET,
                )
            "ai.okou.android.debug" ->
                FirebasePushConfig(
                    applicationId = applicationId,
                    apiApplicationId =
                        RegisterAndroidPushRequestApplicationId.AI_OKOU_ANDROID_DEBUG,
                    firebaseAppId = "1:662642595011:android:927751588203112cd33e76",
                    apiKey = PUBLIC_CLIENT_KEY,
                    projectId = PROJECT_ID,
                    gcmSenderId = GCM_SENDER_ID,
                    storageBucket = STORAGE_BUCKET,
                )
            else -> null
        }
}

sealed interface PushTokenResult {
    data class Available(val token: String) : PushTokenResult

    data object Unavailable : PushTokenResult

    data object TransientFailure : PushTokenResult
}

fun interface PushTokenProvider {
    suspend fun fetchToken(): PushTokenResult

    suspend fun isAvailable(): Boolean = true
}

internal class FirebasePushTokenProvider(
    private val context: Context,
    private val applicationId: String = BuildConfig.APPLICATION_ID,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val timeoutMillis: Long = 10_000L,
) : PushTokenProvider {
    private val appContext = context.applicationContext

    override suspend fun isAvailable(): Boolean =
        withContext(dispatcher) {
            FirebasePushConfigs.forApplicationId(applicationId) != null &&
                isPlayServicesAvailable(appContext)
        }

    override suspend fun fetchToken(): PushTokenResult =
        withContext(dispatcher) {
            val config =
                FirebasePushConfigs.forApplicationId(applicationId)
                    ?: return@withContext PushTokenResult.Unavailable
            if (!isPlayServicesAvailable(appContext)) {
                return@withContext PushTokenResult.Unavailable
            }
            if (!ensureFirebaseInitialized(config)) {
                return@withContext PushTokenResult.Unavailable
            }
            try {
                // Default FCM token flow; v1 register()/onRegistered() requires opt-in metadata.
                @Suppress("DEPRECATION")
                val token =
                    withTimeoutOrNull(timeoutMillis) {
                        FirebaseMessaging.getInstance().token.await()
                    }
                if (token.isNullOrBlank()) PushTokenResult.TransientFailure
                else PushTokenResult.Available(token)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: SecurityException) {
                PushTokenResult.Unavailable
            } catch (_: IllegalStateException) {
                PushTokenResult.Unavailable
            } catch (_: LinkageError) {
                PushTokenResult.Unavailable
            } catch (_: Exception) {
                if (!isPlayServicesAvailable(appContext)) PushTokenResult.Unavailable
                else PushTokenResult.TransientFailure
            }
        }

    private fun ensureFirebaseInitialized(config: FirebasePushConfig): Boolean =
        synchronized(firebaseInitLock) {
            try {
                if (FirebaseApp.getApps(appContext).isNotEmpty()) return@synchronized true
                val options =
                    FirebaseOptions.Builder()
                        .setApplicationId(config.firebaseAppId)
                        .setApiKey(config.apiKey)
                        .setProjectId(config.projectId)
                        .setGcmSenderId(config.gcmSenderId)
                        .setStorageBucket(config.storageBucket)
                        .build()
                FirebaseApp.initializeApp(appContext, options)
                true
            } catch (_: LinkageError) {
                false
            } catch (_: Exception) {
                false
            }
        }

    private companion object {
        val firebaseInitLock = Any()
    }
}

internal fun isPlayServicesAvailable(context: Context): Boolean =
    try {
        GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context) ==
            ConnectionResult.SUCCESS
    } catch (_: LinkageError) {
        false
    } catch (_: Exception) {
        false
    }
