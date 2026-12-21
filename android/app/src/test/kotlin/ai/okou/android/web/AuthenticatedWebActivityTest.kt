package ai.okou.android.web

import ai.okou.android.BuildConfig
import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouThemeMode
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.RequiredUpdate
import ai.okou.android.auth.AuthenticationState
import ai.okou.android.resolvePalette
import ai.okou.android.testAuthenticationState
import android.content.ComponentName
import android.content.Context
import android.content.pm.ActivityInfo
import android.view.ViewGroup
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

class AuthenticatedWebTestApplication : TestOkouApplication() {
    private val testWebScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    val transferCalls = CopyOnWriteArrayList<String>()
    val cleared = CopyOnWriteArrayList<Pair<String, Boolean>>()
    val createdWebViews = CopyOnWriteArrayList<WebView>()
    val supportChecks = AtomicInteger(0)
    var attachSucceeds: Boolean = true
    var authenticatedWebSupportedValue: Boolean = true

    override val authenticatedWebSupported: Boolean
        get() {
            supportChecks.incrementAndGet()
            return authenticatedWebSupportedValue
        }

    override val authenticatedWebProfileStore: AuthenticatedWebProfileStore by lazy {
        AuthenticatedWebProfileStore(
            backend =
                object : AuthenticatedWebProfileBackend {
                    override fun attachProfile(webView: WebView, profileName: String): Boolean =
                        attachSucceeds

                    override suspend fun clearProfileStorage(
                        profileName: String,
                        deleteIfUnused: Boolean,
                    ) {
                        cleared.add(profileName to deleteIfUnused)
                    }
                },
            scope = testWebScope,
        )
    }

    override val authenticatedWebSessionTransfer: AuthenticatedWebSessionTransfer =
        AuthenticatedWebSessionTransfer { _, _, destinationUrl ->
            transferCalls.add(destinationUrl)
            AuthenticatedWebTransferResult.Success
        }

    override fun createAuthenticatedWebView(context: Context): WebView {
        val view =
            object : WebView(context) {
                override fun loadUrl(url: String) = Unit
            }
        createdWebViews.add(view)
        return view
    }

    override fun onTerminate() {
        testWebScope.cancel()
        super.onTerminate()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS", application = AuthenticatedWebTestApplication::class)
class AuthenticatedWebActivityTest {
    @get:Rule val compose = createEmptyComposeRule()

    private val scope =
        AuthenticatedWebSessionScope(
            apiOrigin = BuildConfig.API_ORIGIN,
            userId = "user-a",
            sessionId = "sess-a",
            workspaceId = "org-a",
        )
    private val destination = "${BuildConfig.WEB_ORIGIN}/browsers/thread-1".toHttpUrl()

    private fun withLaunchedActivity(
        app: AuthenticatedWebTestApplication,
        block: (AuthenticatedWebActivity) -> Unit,
    ) {
        val intent =
            AuthenticatedWebActivity.createIntent(
                context = app,
                url = destination,
                title = "Cloud Browser",
                sessionScope = scope,
                launchToken = app.authenticatedWebLaunchToken,
            )
        val controller = Robolectric.buildActivity(AuthenticatedWebActivity::class.java, intent)
        try {
            controller.setup()
            block(controller.get())
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun extractLaunchRequestRejectsStaleTokenAuthPathsAndMismatchedApiOrigin() {
        val app = ApplicationProvider.getApplicationContext<AuthenticatedWebTestApplication>()
        val policy = app.authenticatedWebPolicy
        val validIntent =
            AuthenticatedWebActivity.createIntent(
                context = app,
                url = "$destination?__clerk_handshake=ephemeral".toHttpUrl(),
                title = "  Cloud Browser  ",
                sessionScope = scope,
                launchToken = app.authenticatedWebLaunchToken,
                themeMode = OkouThemeMode.DARK,
                colorPalette = OkouColorPalette.GOLDEN_HOUR,
            )

        assertEquals(
            AuthenticatedWebLaunchRequest(
                url = destination,
                title = "Cloud Browser",
                sessionScope = scope,
                themeMode = OkouThemeMode.DARK,
                colorPalette = OkouColorPalette.GOLDEN_HOUR,
            ),
            AuthenticatedWebActivity.extractLaunchRequest(
                intent = validIntent,
                policy = policy,
                expectedLaunchToken = app.authenticatedWebLaunchToken,
                expectedApiOrigin = BuildConfig.API_ORIGIN,
            ),
        )
        assertNull(
            AuthenticatedWebActivity.extractLaunchRequest(
                intent = validIntent,
                policy = policy,
                expectedLaunchToken = "stale-previous-process-token",
                expectedApiOrigin = BuildConfig.API_ORIGIN,
            ),
        )
        assertNull(
            AuthenticatedWebActivity.extractLaunchRequest(
                intent =
                    AuthenticatedWebActivity.createIntent(
                        context = app,
                        url = "${BuildConfig.WEB_ORIGIN}/sign-in".toHttpUrl(),
                        title = "Sign in",
                        sessionScope = scope,
                        launchToken = app.authenticatedWebLaunchToken,
                    ),
                policy = policy,
                expectedLaunchToken = app.authenticatedWebLaunchToken,
                expectedApiOrigin = BuildConfig.API_ORIGIN,
            ),
        )
        assertNull(
            AuthenticatedWebActivity.extractLaunchRequest(
                intent =
                    AuthenticatedWebActivity.createIntent(
                        context = app,
                        url = destination,
                        title = "Cloud Browser",
                        sessionScope = scope.copy(apiOrigin = "https://other.invalid"),
                        launchToken = app.authenticatedWebLaunchToken,
                    ),
                policy = policy,
                expectedLaunchToken = app.authenticatedWebLaunchToken,
                expectedApiOrigin = BuildConfig.API_ORIGIN,
            ),
        )
    }

    @Test
    fun activityFinishesImmediatelyWhenProcessTokenOrSessionIsInvalid() {
        val app = ApplicationProvider.getApplicationContext<AuthenticatedWebTestApplication>()
        val auth = app.authentication as TestAuthentication
        auth.state.value = testAuthenticationState("user-a", "sess-a", "org-a")

        val staleProcessIntent =
            AuthenticatedWebActivity.createIntent(
                context = app,
                url = destination,
                title = "Cloud Browser",
                sessionScope = scope,
                launchToken = "different-process-token",
            )
        val staleController =
            Robolectric.buildActivity(AuthenticatedWebActivity::class.java, staleProcessIntent)
        try {
            staleController.create()
            assertTrue(staleController.get().isFinishing)
            assertTrue(app.transferCalls.isEmpty())
        } finally {
            staleController.destroy()
        }

        val mismatchedWorkspaceIntent =
            AuthenticatedWebActivity.createIntent(
                context = app,
                url = destination,
                title = "Cloud Browser",
                sessionScope = scope.copy(workspaceId = "org-b"),
                launchToken = app.authenticatedWebLaunchToken,
            )
        val mismatchedController =
            Robolectric.buildActivity(
                AuthenticatedWebActivity::class.java,
                mismatchedWorkspaceIntent,
            )
        try {
            mismatchedController.create()
            assertTrue(mismatchedController.get().isFinishing)
            assertTrue(app.transferCalls.isEmpty())
        } finally {
            mismatchedController.destroy()
        }
    }

    @Test
    fun activityFinishesOnSignOutWorkspaceSwitchOrRequiredUpdate() {
        val app = ApplicationProvider.getApplicationContext<AuthenticatedWebTestApplication>()
        val auth = app.authentication as TestAuthentication

        // Sign-out closes the activity.
        auth.state.value = testAuthenticationState("user-a", "sess-a", "org-a")
        withLaunchedActivity(app) { activity ->
            compose.waitUntil(5_000) { app.transferCalls.size == 1 }
            assertFalse(activity.isFinishing)
            assertEquals(listOf(destination.toString()), app.transferCalls)
            assertEquals(listOf(AUTHENTICATED_WEB_PROFILE_NAME to false), app.cleared)

            auth.state.value = AuthenticationState(initialized = true)
            compose.waitUntil(5_000) { activity.isFinishing }
        }

        // Workspace switch closes the activity.
        auth.state.value = testAuthenticationState("user-a", "sess-a", "org-a")
        withLaunchedActivity(app) { activity ->
            compose.waitUntil(5_000) { app.transferCalls.size == 2 }
            assertFalse(activity.isFinishing)

            auth.state.value = testAuthenticationState("user-a", "sess-a", "org-b")
            compose.waitUntil(5_000) { activity.isFinishing }
        }

        // Required update closes the activity.
        auth.state.value = testAuthenticationState("user-a", "sess-a", "org-a")
        withLaunchedActivity(app) { activity ->
            compose.waitUntil(5_000) { app.transferCalls.size == 3 }
            assertFalse(activity.isFinishing)

            app.updates.requireUpdate(RequiredUpdate("99.0.0"))
            compose.waitUntil(5_000) { activity.isFinishing }
        }
    }

    @Test
    fun manifestDeclaresPrivateSingleTopAuthenticatedWebActivity() {
        val app = ApplicationProvider.getApplicationContext<AuthenticatedWebTestApplication>()
        val info =
            app.packageManager.getActivityInfo(
                ComponentName(app, AuthenticatedWebActivity::class.java),
                0,
            )
        assertFalse(info.exported)
        assertEquals(ActivityInfo.LAUNCH_SINGLE_TOP, info.launchMode)
    }

    @Test
    fun rememberAuthenticatedWebOpenerDefersCapabilityCheckUntilAllowedDestinationIsQueried() {
        val app = ApplicationProvider.getApplicationContext<AuthenticatedWebTestApplication>()
        val controller = Robolectric.buildActivity(ComponentActivity::class.java)
        try {
            controller.setup()
            var opener: AuthenticatedWebOpener? = null
            controller.get().setContent { opener = rememberAuthenticatedWebOpener(scope) }
            compose.waitUntil(5_000) { opener != null }
            val resolved = checkNotNull(opener)
            assertEquals(0, app.supportChecks.get())
            assertFalse(resolved.canOpen("https://pr-42-app.vm6.ai/browsers/thread-1".toHttpUrl()))
            assertEquals(0, app.supportChecks.get())

            assertTrue(resolved.canOpen(destination))
            assertEquals(1, app.supportChecks.get())

            app.authenticatedWebSupportedValue = false
            assertFalse(resolved.canOpen(destination))
            assertEquals(2, app.supportChecks.get())
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun darkThemeActivityMountsMatchParentWebViewAndVisibleCloseButton() {
        val app = ApplicationProvider.getApplicationContext<AuthenticatedWebTestApplication>()
        val auth = app.authentication as TestAuthentication
        auth.state.value = testAuthenticationState("user-a", "sess-a", "org-a")
        val beforeCount = app.createdWebViews.size
        val intent =
            AuthenticatedWebActivity.createIntent(
                context = app,
                url = destination,
                title = "Cloud Browser",
                sessionScope = scope,
                launchToken = app.authenticatedWebLaunchToken,
                themeMode = OkouThemeMode.DARK,
            )
        val controller = Robolectric.buildActivity(AuthenticatedWebActivity::class.java, intent)
        try {
            controller.setup()
            compose.waitUntil(5_000) { app.createdWebViews.size > beforeCount }
            val webView = app.createdWebViews.last()
            val layoutParams = checkNotNull(webView.layoutParams)
            assertEquals(ViewGroup.LayoutParams.MATCH_PARENT, layoutParams.width)
            assertEquals(ViewGroup.LayoutParams.MATCH_PARENT, layoutParams.height)

            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = true)
            val closeButton = compose.onNodeWithContentDescription("Close")
            val pixels = closeButton.captureToImage().toPixelMap()
            var hasOnSurfaceIconPixel = false
            var hasPureBlackPixel = false
            for (y in 0 until pixels.height) {
                for (x in 0 until pixels.width) {
                    val pixel = pixels[x, y]
                    if (pixel == Color.Black) hasPureBlackPixel = true
                    if (
                        abs(pixel.red - colors.onSurface.red) <= 0.05f &&
                            abs(pixel.green - colors.onSurface.green) <= 0.05f &&
                            abs(pixel.blue - colors.onSurface.blue) <= 0.05f
                    ) {
                        hasOnSurfaceIconPixel = true
                    }
                }
            }
            assertTrue(hasOnSurfaceIconPixel)
            assertFalse(hasPureBlackPixel)
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
