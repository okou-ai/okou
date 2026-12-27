package ai.okou.android.web

import ai.okou.android.*
import ai.okou.android.BuildConfig
import ai.okou.android.api.RequiredUpdate
import ai.okou.android.auth.*
import ai.okou.android.chat.*
import ai.okou.android.instructions.PersonalInstructionsDraftStore
import ai.okou.android.preferences.MemberPreferencesCache
import ai.okou.android.settings.DefaultModelStore
import android.content.*
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.view.ViewGroup
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.core.view.WindowCompat
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.*
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.*

class AuthenticatedWebTestApplication : TestOkouApplication() {
    private val testWebScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    val transferCalls = CopyOnWriteArrayList<String>()
    val cleared = CopyOnWriteArrayList<Pair<String, Boolean>>()
    val createdWebViews = CopyOnWriteArrayList<WebView>()
    val webViewBackgroundColors = ConcurrentHashMap<WebView, Int>()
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

                override fun setBackgroundColor(color: Int) {
                    webViewBackgroundColors[this] = color
                    super.setBackgroundColor(color)
                }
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
    @get:Rule val temporary = TemporaryFolder()

    private val scope =
        AuthenticatedWebSessionScope(BuildConfig.API_ORIGIN, "user-a", "sess-a", "org-a")
    private val destination = "${BuildConfig.WEB_ORIGIN}/browsers/thread-1".toHttpUrl()

    private fun launchIntent(
        app: AuthenticatedWebTestApplication,
        url: HttpUrl = destination,
        title: String = "Cloud Browser",
        sessionScope: AuthenticatedWebSessionScope = scope,
        launchToken: String = app.authenticatedWebLaunchToken,
        themeMode: OkouThemeMode = OkouThemeMode.SYSTEM,
        colorPalette: OkouColorPalette = OkouColorPalette.DEFAULT,
    ): Intent =
        AuthenticatedWebActivity.createIntent(
            context = app,
            url = url,
            title = title,
            sessionScope = sessionScope,
            launchToken = launchToken,
            themeMode = themeMode,
            colorPalette = colorPalette,
        )

    private fun extract(
        app: AuthenticatedWebTestApplication,
        intent: Intent,
        expectedLaunchToken: String = app.authenticatedWebLaunchToken,
    ): AuthenticatedWebLaunchRequest? =
        AuthenticatedWebActivity.extractLaunchRequest(
            intent,
            policy = app.authenticatedWebPolicy,
            expectedLaunchToken = expectedLaunchToken,
            expectedApiOrigin = BuildConfig.API_ORIGIN,
        )

    private fun withLaunchedActivity(
        app: AuthenticatedWebTestApplication,
        themeMode: OkouThemeMode = OkouThemeMode.SYSTEM,
        block: (AuthenticatedWebActivity) -> Unit,
    ) {
        val controller =
            Robolectric.buildActivity(
                AuthenticatedWebActivity::class.java,
                launchIntent(app, themeMode = themeMode),
            )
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
        val validIntent =
            launchIntent(
                app,
                url = "$destination?__clerk_handshake=ephemeral".toHttpUrl(),
                title = "  Cloud Browser  ",
                themeMode = OkouThemeMode.DARK,
                colorPalette = OkouColorPalette.GOLDEN_HOUR,
            )

        val expected =
            AuthenticatedWebLaunchRequest(
                url = destination,
                title = "Cloud Browser",
                sessionScope = scope,
                themeMode = OkouThemeMode.DARK,
                colorPalette = OkouColorPalette.GOLDEN_HOUR,
            )
        assertEquals(expected, extract(app, validIntent))
        assertNull(extract(app, validIntent, expectedLaunchToken = "stale-previous-process-token"))
        val signIn = "${BuildConfig.WEB_ORIGIN}/sign-in".toHttpUrl()
        assertNull(extract(app, launchIntent(app, signIn, "Sign in")))
        val otherOrigin = scope.copy(apiOrigin = "https://other.invalid")
        assertNull(extract(app, launchIntent(app, sessionScope = otherOrigin)))
    }

    @Test
    fun activityFinishesImmediatelyWhenProcessTokenOrSessionIsInvalid() {
        val app = ApplicationProvider.getApplicationContext<AuthenticatedWebTestApplication>()
        val auth = app.authentication as TestAuthentication
        auth.state.value = testAuthenticationState("user-a", "sess-a")

        val invalidIntents =
            listOf(
                launchIntent(app, launchToken = "different-process-token"),
                launchIntent(app, sessionScope = scope.copy(workspaceId = "org-b")),
            )
        for (intent in invalidIntents) {
            val controller = Robolectric.buildActivity(AuthenticatedWebActivity::class.java, intent)
            try {
                controller.create()
                assertAllTrue(controller.get().isFinishing, app.transferCalls.isEmpty())
            } finally {
                controller.destroy()
            }
        }
    }

    @Test
    fun activityFinishesOnSignOutWorkspaceSwitchOrRequiredUpdate() {
        val app = ApplicationProvider.getApplicationContext<AuthenticatedWebTestApplication>()
        val auth = app.authentication as TestAuthentication

        val triggers =
            listOf<() -> Unit>(
                { auth.state.value = AuthenticationState(initialized = true) },
                { auth.state.value = testAuthenticationState("user-a", "sess-a", "org-b") },
                { app.updates.requireUpdate(RequiredUpdate("99.0.0")) },
            )
        triggers.forEachIndexed { index, trigger ->
            auth.state.value = testAuthenticationState("user-a", "sess-a")
            withLaunchedActivity(app) { activity ->
                compose.waitUntil(5_000) { app.transferCalls.size == index + 1 }
                assertFalse(activity.isFinishing)
                if (index == 0) {
                    assertEquals(listOf(destination.toString()), app.transferCalls)
                    assertEquals(listOf(AUTHENTICATED_WEB_PROFILE_NAME to false), app.cleared)
                }

                trigger()
                compose.waitUntil(5_000) { activity.isFinishing }
            }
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
        assertEquals(EXPECTED_RUNTIME_CONFIG_CHANGES, info.configChanges)
        assertEquals(0, info.configChanges and EXCLUDED_RUNTIME_CONFIG_CHANGES)
    }

    @Test
    @Config(qualifiers = "en-rUS-w411dp-h731dp-notnight-mdpi-nokeys")
    fun runtimeConfigChangesKeepWebViewAndUpdateBarsWhileDensityRecreates() = withQualifiers {
        val app = ApplicationProvider.getApplicationContext<AuthenticatedWebTestApplication>()
        val auth = app.authentication as TestAuthentication
        auth.state.value = testAuthenticationState("user-a", "sess-a")
        val beforeTransfers = app.transferCalls.size
        val beforeWebViews = app.createdWebViews.size
        val controller =
            Robolectric.buildActivity(
                AuthenticatedWebActivity::class.java,
                launchIntent(app, themeMode = OkouThemeMode.SYSTEM),
            )
        try {
            controller.setup()
            compose.waitUntil(5_000) {
                app.transferCalls.size == beforeTransfers + 1 &&
                    app.createdWebViews.size == beforeWebViews + 1
            }
            val initialActivity = controller.get()
            val initialWebView = app.createdWebViews.last()
            val lightBg = resolvePalette(OkouColorPalette.DEFAULT, dark = false).background.toArgb()
            val darkBg = resolvePalette(OkouColorPalette.DEFAULT, dark = true).background.toArgb()
            fun webViewBackground(): Int? = app.webViewBackgroundColors[initialWebView]
            fun hasBars(activity: AuthenticatedWebActivity, light: Boolean): Boolean {
                val bars =
                    WindowCompat.getInsetsController(activity.window, activity.window.decorView)
                return bars.isAppearanceLightStatusBars == light &&
                    bars.isAppearanceLightNavigationBars == light
            }
            compose.waitUntil(5_000) {
                hasBars(initialActivity, light = true) && webViewBackground() == lightBg
            }

            RuntimeEnvironment.setQualifiers("en-rUS-w731dp-h411dp-land-night-mdpi-qwerty")
            controller.configurationChange()
            assertSame(initialActivity, controller.get())
            assertEquals(
                Configuration.ORIENTATION_LANDSCAPE,
                controller.get().resources.configuration.orientation,
            )
            assertEquals(beforeTransfers + 1, app.transferCalls.size)
            assertEquals(beforeWebViews + 1, app.createdWebViews.size)
            assertSame(initialWebView, app.createdWebViews.last())
            compose.waitUntil(5_000) {
                hasBars(initialActivity, light = false) && webViewBackground() == darkBg
            }

            RuntimeEnvironment.setQualifiers("+xxhdpi")
            controller.configurationChange()
            assertNotSame(initialActivity, controller.get())
        } finally {
            controller.pause().stop().destroy()
        }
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
            assertFalse(resolved.canOpen("https://pr-42-app.vm7.ai/browsers/thread-1".toHttpUrl()))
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
    @Config(qualifiers = "en-rUS-notnight")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun darkThemeActivityMountsMatchParentWebViewAndVisibleCloseButton() {
        val app = ApplicationProvider.getApplicationContext<AuthenticatedWebTestApplication>()
        val auth = app.authentication as TestAuthentication
        auth.state.value = testAuthenticationState("user-a", "sess-a")
        val beforeCount = app.createdWebViews.size
        withLaunchedActivity(app, themeMode = OkouThemeMode.DARK) { activity ->
            compose.waitUntil(5_000) { app.createdWebViews.size > beforeCount }
            compose.runOnIdle {
                assertEquals(
                    Configuration.UI_MODE_NIGHT_YES,
                    activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK,
                )
            }
            val layoutParams = checkNotNull(app.createdWebViews.last().layoutParams)
            assertEquals(ViewGroup.LayoutParams.MATCH_PARENT, layoutParams.width)
            assertEquals(ViewGroup.LayoutParams.MATCH_PARENT, layoutParams.height)

            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = true)
            val pixels = compose.onNodeWithContentDescription("Close").pixels()
            assertTrue(pixels.containsColor(colors.onSurface, tolerance = 0.05f))
            assertFalse(pixels.containsColor(Color.Black, tolerance = 0f))
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    @Config(application = TestOkouApplication::class)
    fun sessionModelSignOutAndAccountChangeClearIsolatedWebProfile() {
        val dispatcher = StandardTestDispatcher()
        withTestMain(dispatcher) {
            runTest(dispatcher) {
                val cleared = mutableListOf<Pair<String, Boolean>>()
                val backend =
                    object : AuthenticatedWebProfileBackend {
                        override fun attachProfile(webView: WebView, profileName: String): Boolean =
                            true

                        override suspend fun clearProfileStorage(
                            profileName: String,
                            deleteIfUnused: Boolean,
                        ) {
                            cleared.add(profileName to deleteIfUnused)
                        }
                    }
                val profileStore = AuthenticatedWebProfileStore(backend, scope = backgroundScope)

                val auth = TestAuthentication(testAuthenticationState("user-a", "sess-a"))
                auth.signOutAction = { auth.state.value = AuthenticationState(initialized = true) }

                val viewModelStore = ViewModelStore()
                val appContext = ApplicationProvider.getApplicationContext<TestOkouApplication>()
                val drafts =
                    PersonalInstructionsDraftStore(appContext, temporary.newFolder(), dispatcher)
                try {
                    ChatCacheStore(appContext, temporary.newFolder(), dispatcher).useCache { cache
                        ->
                        val journal =
                            ComposerJournalStore(appContext, temporary.newFolder(), dispatcher)
                        try {
                            val prefsCache =
                                MemberPreferencesCache({ temporary.newFolder() }, dispatcher)
                            val preferences =
                                PreferenceDataStoreFactory.create(scope = backgroundScope) {
                                    temporary.newFolder().resolve("expansion.preferences_pb")
                                }
                            val expansion = ProjectExpansionStore(preferences)
                            val defaultModel =
                                DefaultModelStore(
                                    PreferenceDataStoreFactory.create(scope = backgroundScope) {
                                        temporary
                                            .newFolder()
                                            .resolve("default-model.preferences_pb")
                                    },
                                    backgroundScope,
                                )
                            try {
                                val model = viewModelStore.testModel {
                                    SessionModel(
                                        auth,
                                        WorkspaceSessionFactory { identity, tokens ->
                                            appContext.createWorkspaceSession(identity, tokens)
                                        },
                                        "https://api.okou.ai",
                                        cache,
                                        drafts,
                                        journal,
                                        RunControlOwners(),
                                        prefsCache,
                                        expansion,
                                        defaultModel,
                                        dispatcher,
                                        updatesRequired = flowOf(false),
                                        authenticatedWebProfileStore = profileStore,
                                    )
                                }

                                runCurrent()
                                assertEquals(SessionStage.Ready, model.uiState.value.stage)
                                assertTrue(cleared.isEmpty())

                                // Explicit sign-out clears the isolated profile.
                                runStep { model.signOut(model.uiState.value.generation) }
                                assertEquals(SessionStage.SignIn, model.uiState.value.stage)
                                assertTrue(
                                    cleared.any { it == (AUTHENTICATED_WEB_PROFILE_NAME to true) },
                                )

                                // Signing in as user-b and directly replacing with user-c clears on
                                // replacement.
                                auth.state.value =
                                    testAuthenticationState("user-b", "sess-b", "org-b")
                                runCurrent()
                                val clearCountBeforeReplace = cleared.size
                                auth.state.value =
                                    testAuthenticationState("user-c", "sess-c", "org-c")
                                runCurrent()
                                assertEquals(clearCountBeforeReplace + 1, cleared.size)
                                assertEquals(AUTHENTICATED_WEB_PROFILE_NAME to true, cleared.last())

                                // Clerk can end the session without an Okou sign-out.
                                cleared.clear()
                                runStep {
                                    auth.state.value = AuthenticationState(initialized = true)
                                }
                                assertEquals(SessionStage.SignIn, model.uiState.value.stage)
                                assertTrue(
                                    cleared.any { it == (AUTHENTICATED_WEB_PROFILE_NAME to true) },
                                )
                            } finally {
                                val jobs = viewModelStore.viewModelScopeJobs()
                                try {
                                    viewModelStore.clear()
                                } finally {
                                    drainScopeJobs(jobs)
                                }
                            }
                        } finally {
                            withContext(NonCancellable) { journal.close() }
                        }
                    }
                } finally {
                    withContext(NonCancellable) { drafts.close() }
                }
            }
        }
    }
}
