package ai.okou.android.connectors

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentSender
import androidx.compose.runtime.staticCompositionLocalOf
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Scope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.tasks.await

private val GOOGLE_NATIVE_CONNECTOR_SLUGS: Set<String> =
    setOf(
        "gmail",
        "google-ads",
        "google-analytics",
        "google-calendar",
        "google-cloud",
        "google-contacts",
        "google-docs",
        "google-drive",
        "google-forms",
        "google-maps",
        "google-meet",
        "google-play",
        "google-search-console",
        "google-sheets",
        "youtube",
    )

internal fun isGoogleNativeConnector(slug: String): Boolean = slug in GOOGLE_NATIVE_CONNECTOR_SLUGS

sealed interface GoogleNativeAuthOutcome {
    data class Authorized(val serverAuthCode: String) : GoogleNativeAuthOutcome

    data class NeedsResolution(val intentSender: IntentSender) : GoogleNativeAuthOutcome

    data object Cancelled : GoogleNativeAuthOutcome

    data object FallbackToBrowser : GoogleNativeAuthOutcome
}

interface GoogleNativeAuthorizer {
    fun isAvailable(context: Context): Boolean = true

    suspend fun authorize(
        context: Context,
        request: ConnectorAuthorization.GoogleNative,
    ): GoogleNativeAuthOutcome

    fun parseResolutionResult(
        context: Context,
        resultCode: Int,
        data: Intent?,
    ): GoogleNativeAuthOutcome
}

val LocalGoogleNativeAuthorizer =
    staticCompositionLocalOf<GoogleNativeAuthorizer> { PlayServicesGoogleNativeAuthorizer }

internal object PlayServicesGoogleNativeAuthorizer : GoogleNativeAuthorizer {
    override fun isAvailable(context: Context): Boolean {
        val activity = context.findActivity() ?: return false
        return try {
            GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(activity) ==
                ConnectionResult.SUCCESS
        } catch (_: LinkageError) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    override suspend fun authorize(
        context: Context,
        request: ConnectorAuthorization.GoogleNative,
    ): GoogleNativeAuthOutcome {
        val activity = context.findActivity() ?: return GoogleNativeAuthOutcome.FallbackToBrowser
        if (!isAvailable(activity)) {
            return GoogleNativeAuthOutcome.FallbackToBrowser
        }
        val authRequest =
            try {
                AuthorizationRequest.builder()
                    .setRequestedScopes(request.scopes.map(::Scope))
                    .requestOfflineAccess(request.serverClientId)
                    .setPrompt(
                        AuthorizationRequest.Prompt.CONSENT or
                            AuthorizationRequest.Prompt.SELECT_ACCOUNT,
                    )
                    .build()
            } catch (_: IllegalArgumentException) {
                return GoogleNativeAuthOutcome.FallbackToBrowser
            } catch (_: LinkageError) {
                return GoogleNativeAuthOutcome.FallbackToBrowser
            }
        return try {
            val result = Identity.getAuthorizationClient(activity).authorize(authRequest).await()
            if (result.hasResolution()) {
                val pendingIntent = result.pendingIntent
                if (pendingIntent != null) {
                    GoogleNativeAuthOutcome.NeedsResolution(pendingIntent.intentSender)
                } else {
                    GoogleNativeAuthOutcome.FallbackToBrowser
                }
            } else {
                val code = result.serverAuthCode?.takeIf(String::isNotBlank)
                if (code != null) GoogleNativeAuthOutcome.Authorized(code)
                else GoogleNativeAuthOutcome.FallbackToBrowser
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: ApiException) {
            if (error.statusCode == CommonStatusCodes.CANCELED) {
                GoogleNativeAuthOutcome.Cancelled
            } else {
                GoogleNativeAuthOutcome.FallbackToBrowser
            }
        } catch (_: SecurityException) {
            GoogleNativeAuthOutcome.FallbackToBrowser
        } catch (_: IllegalStateException) {
            GoogleNativeAuthOutcome.FallbackToBrowser
        } catch (_: IllegalArgumentException) {
            GoogleNativeAuthOutcome.FallbackToBrowser
        } catch (_: LinkageError) {
            GoogleNativeAuthOutcome.FallbackToBrowser
        }
    }

    override fun parseResolutionResult(
        context: Context,
        resultCode: Int,
        data: Intent?,
    ): GoogleNativeAuthOutcome {
        if (resultCode == Activity.RESULT_CANCELED && data == null) {
            return GoogleNativeAuthOutcome.Cancelled
        }
        val activity = context.findActivity() ?: return GoogleNativeAuthOutcome.FallbackToBrowser
        return try {
            val result =
                Identity.getAuthorizationClient(activity).getAuthorizationResultFromIntent(data)
            if (resultCode != Activity.RESULT_OK) {
                return if (resultCode == Activity.RESULT_CANCELED) {
                    GoogleNativeAuthOutcome.Cancelled
                } else {
                    GoogleNativeAuthOutcome.FallbackToBrowser
                }
            }
            val code = result.serverAuthCode?.takeIf(String::isNotBlank)
            if (code != null) GoogleNativeAuthOutcome.Authorized(code)
            else GoogleNativeAuthOutcome.FallbackToBrowser
        } catch (error: ApiException) {
            if (error.statusCode == CommonStatusCodes.CANCELED) {
                GoogleNativeAuthOutcome.Cancelled
            } else {
                GoogleNativeAuthOutcome.FallbackToBrowser
            }
        } catch (_: SecurityException) {
            GoogleNativeAuthOutcome.FallbackToBrowser
        } catch (_: IllegalStateException) {
            GoogleNativeAuthOutcome.FallbackToBrowser
        } catch (_: LinkageError) {
            GoogleNativeAuthOutcome.FallbackToBrowser
        }
    }
}

internal tailrec fun Context.findActivity(): Activity? =
    when (this) {
        is Activity -> this
        is ContextWrapper -> baseContext.findActivity()
        else -> null
    }
