package ai.okou.android.web

import ai.okou.android.BuildConfig
import ai.okou.android.OkouApplication
import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouTheme
import ai.okou.android.OkouThemeMode
import ai.okou.android.auth.AuthenticationState
import ai.okou.android.state.SavedStatePolicy
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.core.graphics.drawable.toDrawable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal const val MAX_AUTHENTICATED_WEB_TITLE_CHARS = 256

internal data class AuthenticatedWebLaunchRequest(
    val url: HttpUrl,
    val title: String,
    val sessionScope: AuthenticatedWebSessionScope,
    val themeMode: OkouThemeMode,
    val colorPalette: OkouColorPalette,
)

internal fun AuthenticationState.matchesScope(scope: AuthenticatedWebSessionScope): Boolean {
    if (!initialized || failed || !complete) return false
    val current = session ?: return false
    return current.active &&
        current.userId == scope.userId &&
        current.sessionId == scope.sessionId &&
        current.workspaceId == scope.workspaceId
}

@Composable
internal fun rememberAuthenticatedWebOpener(
    sessionScope: AuthenticatedWebSessionScope,
    themeMode: () -> OkouThemeMode = { OkouThemeMode.SYSTEM },
    colorPalette: () -> OkouColorPalette = { OkouColorPalette.DEFAULT },
    supportedOverride: Boolean? = null,
): AuthenticatedWebOpener? {
    val context = LocalContext.current
    val app = context.applicationContext as? OkouApplication ?: return null
    val deviceSupported = remember(context) { canOpenInAppAuthWeb(context) }
    val enabled = supportedOverride ?: deviceSupported
    if (!enabled) return null
    val policy = app.authenticatedWebPolicy
    val latestThemeMode by rememberUpdatedState(themeMode)
    val latestColorPalette by rememberUpdatedState(colorPalette)
    return remember(context, app, policy, sessionScope) {
        AuthenticatedWebOpener(
            canOpen = policy::isAllowedDestination,
            open = { url, title ->
                val cleanUrl = policy.stripClerkQueryParams(url)
                val launchIntent =
                    AuthenticatedWebActivity.createIntent(
                        context = context,
                        url = cleanUrl,
                        title = title,
                        sessionScope = sessionScope,
                        launchToken = app.authenticatedWebLaunchToken,
                        themeMode = latestThemeMode(),
                        colorPalette = latestColorPalette(),
                    )
                try {
                    context.startActivity(launchIntent)
                } catch (_: ActivityNotFoundException) {
                    // Private activity resolves within this application package.
                } catch (_: SecurityException) {
                    // System rejected activity launch.
                }
            },
        )
        private fun Context.findActivity(): Activity? {
            var current: Context? = this
            while (current is ContextWrapper) {
                if (current is Activity) return current
                current = current.baseContext
            }
            return current as? Activity
        }
    }
}

class AuthenticatedWebActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val app = application as? OkouApplication
        val request = app?.let {
            extractLaunchRequest(
                intent = intent,
                policy = it.authenticatedWebPolicy,
                expectedLaunchToken = it.authenticatedWebLaunchToken,
                expectedApiOrigin = BuildConfig.API_ORIGIN,
            )
        }
        if (
            app == null ||
                request == null ||
                app.updates.required.value ||
                !app.authentication.state.value.matchesScope(request.sessionScope)
        ) {
            finish()
            return
        }
        setContent {
            val authState by app.authentication.state.collectAsStateWithLifecycle()
            val updateRequired by app.updates.required.collectAsStateWithLifecycle()
            val sessionValid = !updateRequired && authState.matchesScope(request.sessionScope)
            LaunchedEffect(sessionValid) {
                if (!sessionValid) finish()
            }
            val systemDark = isSystemInDarkTheme()
            val dark = request.themeMode.resolveDark(systemDark)
            LaunchedEffect(dark) {
                val style =
                    if (dark) SystemBarStyle.dark(Color.TRANSPARENT)
                    else SystemBarStyle.light(Color.TRANSPARENT, Color.BLACK)
                enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
            }
            OkouTheme(dark, request.colorPalette) {
                val colors = MaterialTheme.colorScheme
                val windowBackground = colors.background.toArgb()
                LaunchedEffect(windowBackground) {
                    window.setBackgroundDrawable(windowBackground.toDrawable())
                }
                if (sessionValid) {
                    AuthenticatedWebScreen(
                        destinationUrl = request.url,
                        initialTitle = request.title,
                        sessionScope = request.sessionScope,
                        policy = app.authenticatedWebPolicy,
                        profileStore = app.authenticatedWebProfileStore,
                        sessionTransfer = app.authenticatedWebSessionTransfer,
                        onClose = ::finish,
                        modifier =
                            Modifier.fillMaxSize()
                                .background(colors.background)
                                .windowInsetsPadding(WindowInsets.safeDrawing),
                        webViewFactory = app::createAuthenticatedWebView,
                    )
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (BuildConfig.DEBUG) SavedStatePolicy.verify(outState)
    }

    override fun onStart() {
        super.onStart()
        (application as? OkouApplication)?.updates?.windowStarted()
    }

    override fun onStop() {
        (application as? OkouApplication)?.updates?.windowStopped()
        super.onStop()
    }

    internal companion object {
        private const val EXTRA_URL = "ai.okou.android.web.extra.URL"
        private const val EXTRA_TITLE = "ai.okou.android.web.extra.TITLE"
        private const val EXTRA_API_ORIGIN = "ai.okou.android.web.extra.API_ORIGIN"
        private const val EXTRA_USER_ID = "ai.okou.android.web.extra.USER_ID"
        private const val EXTRA_SESSION_ID = "ai.okou.android.web.extra.SESSION_ID"
        private const val EXTRA_WORKSPACE_ID = "ai.okou.android.web.extra.WORKSPACE_ID"
        private const val EXTRA_LAUNCH_TOKEN = "ai.okou.android.web.extra.LAUNCH_TOKEN"
        private const val EXTRA_THEME_MODE = "ai.okou.android.web.extra.THEME_MODE"
        private const val EXTRA_COLOR_PALETTE = "ai.okou.android.web.extra.COLOR_PALETTE"

        fun createIntent(
            context: Context,
            url: HttpUrl,
            title: String,
            sessionScope: AuthenticatedWebSessionScope,
            launchToken: String,
            themeMode: OkouThemeMode = OkouThemeMode.SYSTEM,
            colorPalette: OkouColorPalette = OkouColorPalette.DEFAULT,
        ): Intent =
            Intent(context, AuthenticatedWebActivity::class.java).apply {
                if (context.findActivity() == null) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(EXTRA_URL, url.toString())
                putExtra(EXTRA_TITLE, title.trim().take(MAX_AUTHENTICATED_WEB_TITLE_CHARS))
                putExtra(EXTRA_API_ORIGIN, sessionScope.apiOrigin)
                putExtra(EXTRA_USER_ID, sessionScope.userId)
                putExtra(EXTRA_SESSION_ID, sessionScope.sessionId)
                putExtra(EXTRA_WORKSPACE_ID, sessionScope.workspaceId)
                putExtra(EXTRA_LAUNCH_TOKEN, launchToken)
                putExtra(EXTRA_THEME_MODE, themeMode.name)
                putExtra(EXTRA_COLOR_PALETTE, colorPalette.name)
            }

        internal fun extractLaunchRequest(
            intent: Intent?,
            policy: AuthenticatedWebPolicy,
            expectedLaunchToken: String,
            expectedApiOrigin: String,
        ): AuthenticatedWebLaunchRequest? {
            if (intent == null) return null
            if (intent.getStringExtra(EXTRA_LAUNCH_TOKEN) != expectedLaunchToken) return null
            val parsedUrl = intent.getStringExtra(EXTRA_URL)?.toHttpUrlOrNull() ?: return null
            if (!policy.isAllowedDestination(parsedUrl)) return null
            val apiOrigin =
                intent.getStringExtra(EXTRA_API_ORIGIN)?.takeIf { it.isNotBlank() } ?: return null
            if (apiOrigin != expectedApiOrigin) return null
            val userId =
                intent.getStringExtra(EXTRA_USER_ID)?.takeIf { it.isNotBlank() } ?: return null
            val sessionId =
                intent.getStringExtra(EXTRA_SESSION_ID)?.takeIf { it.isNotBlank() } ?: return null
            val workspaceId =
                intent.getStringExtra(EXTRA_WORKSPACE_ID)?.takeIf { it.isNotBlank() } ?: return null
            val title =
                intent
                    .getStringExtra(EXTRA_TITLE)
                    .orEmpty()
                    .trim()
                    .take(
                        MAX_AUTHENTICATED_WEB_TITLE_CHARS,
                    )
            val themeMode =
                intent.getStringExtra(EXTRA_THEME_MODE)?.let { name ->
                    OkouThemeMode.entries.firstOrNull { it.name == name }
                } ?: OkouThemeMode.SYSTEM
            val colorPalette =
                intent.getStringExtra(EXTRA_COLOR_PALETTE)?.let { name ->
                    OkouColorPalette.entries.firstOrNull { it.name == name }
                } ?: OkouColorPalette.DEFAULT
            return AuthenticatedWebLaunchRequest(
                url = policy.stripClerkQueryParams(parsedUrl),
                title = title,
                sessionScope =
                    AuthenticatedWebSessionScope(
                        apiOrigin = apiOrigin,
                        userId = userId,
                        sessionId = sessionId,
                        workspaceId = workspaceId,
                    ),
                themeMode = themeMode,
                colorPalette = colorPalette,
            )
        }

        private fun Context.findActivity(): Activity? {
            var current: Context? = this
            while (current is ContextWrapper) {
                if (current is Activity) return current
                current = current.baseContext
            }
            return current as? Activity
        }
    }
}
