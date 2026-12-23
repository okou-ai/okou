package ai.okou.android.web

import ai.okou.android.BuildConfig
import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouThemeMode
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.RequiredUpdate
import ai.okou.android.auth.AuthenticationState
import ai.okou.android.auth.SessionModel
import ai.okou.android.auth.SessionStage
import ai.okou.android.auth.WorkspaceSessionFactory
import ai.okou.android.chat.ChatCacheStore
import ai.okou.android.chat.ComposerJournalStore
import ai.okou.android.chat.ProjectExpansionStore
import ai.okou.android.chat.RunControlOwners
import ai.okou.android.containsColor
import ai.okou.android.drainScopeJobs
import ai.okou.android.instructions.PersonalInstructionsDraftStore
import ai.okou.android.preferences.MemberPreferencesCache
import ai.okou.android.resolvePalette
import ai.okou.android.settings.DefaultModelStore
import ai.okou.android.testAuthenticationState
import ai.okou.android.viewModelScopeJobs
import android.content.ComponentName
import android.content.Context
import android.content.Intent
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
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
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
    @get:Rule val temporary = TemporaryFolder()

    private val scope =
        AuthenticatedWebSessionScope(
            apiOrigin = BuildConfig.API_ORIGIN,
            userId = "user-a",
            sessionId = "sess-a",
            workspaceId = "org-a",
        )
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
            intent = intent,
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

        assertEquals(
            AuthenticatedWebLaunchRequest(
                url = destination,
                title = "Cloud Browser",
                sessionScope = scope,
                themeMode = OkouThemeMode.DARK,
                colorPalette = OkouColorPalette.GOLDEN_HOUR,
            ),
            extract(app, validIntent),
        )
        assertNull(extract(app, validIntent, expectedLaunchToken = "stale-previous-process-token"))
        assertNull(
            extract(
                app,
                launchIntent(
                    app,
                    url = "${BuildConfig.WEB_ORIGIN}/sign-in".toHttpUrl(),
                    title = "Sign in",
                ),
            ),
        )
        assertNull(
            extract(
                app,
                launchIntent(app, sessionScope = scope.copy(apiOrigin = "https://other.invalid")),
            ),
        )
    }

    @Test
    fun activityFinishesImmediatelyWhenProcessTokenOrSessionIsInvalid() {
        val app = ApplicationProvider.getApplicationContext<AuthenticatedWebTestApplication>()
        val auth = app.authentication as TestAuthentication
        auth.state.value = testAuthenticationState("user-a", "sess-a", "org-a")

        val invalidIntents =
            listOf(
                launchIntent(app, launchToken = "different-process-token"),
                launchIntent(app, sessionScope = scope.copy(workspaceId = "org-b")),
            )
        for (intent in invalidIntents) {
            val controller = Robolectric.buildActivity(AuthenticatedWebActivity::class.java, intent)
            try {
                controller.create()
                assertTrue(controller.get().isFinishing)
                assertTrue(app.transferCalls.isEmpty())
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
            auth.state.value = testAuthenticationState("user-a", "sess-a", "org-a")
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
        withLaunchedActivity(app, themeMode = OkouThemeMode.DARK) {
            compose.waitUntil(5_000) { app.createdWebViews.size > beforeCount }
            val webView = app.createdWebViews.last()
            val layoutParams = checkNotNull(webView.layoutParams)
            assertEquals(ViewGroup.LayoutParams.MATCH_PARENT, layoutParams.width)
            assertEquals(ViewGroup.LayoutParams.MATCH_PARENT, layoutParams.height)

            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = true)
            val pixels = compose.onNodeWithContentDescription("Close").captureToImage().toPixelMap()
            assertTrue(pixels.containsColor(colors.onSurface, tolerance = 0.05f))
            assertFalse(pixels.containsColor(Color.Black, tolerance = 0f))
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    @Config(application = TestOkouApplication::class)
    fun sessionModelSignOutAndAccountChangeClearIsolatedWebProfile() {
        val dispatcher = StandardTestDispatcher()
        Dispatchers.setMain(dispatcher)
        try {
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
                val profileStore =
                    AuthenticatedWebProfileStore(backend = backend, scope = backgroundScope)

                val auth = TestAuthentication(testAuthenticationState("user-a", "sess-a", "org-a"))
                auth.signOutAction = { auth.state.value = AuthenticationState(initialized = true) }

                val viewModelStore = ViewModelStore()
                val appContext = ApplicationProvider.getApplicationContext<TestOkouApplication>()
                val drafts =
                    PersonalInstructionsDraftStore(appContext, temporary.newFolder(), dispatcher)
                try {
                    val cache = ChatCacheStore(appContext, temporary.newFolder(), dispatcher)
                    try {
                        val journal =
                            ComposerJournalStore(appContext, temporary.newFolder(), dispatcher)
                        try {
                            val prefsCache =
                                MemberPreferencesCache({ temporary.newFolder() }, dispatcher)
                            val expansion =
                                ProjectExpansionStore(
                                    PreferenceDataStoreFactory.create(scope = backgroundScope) {
                                        temporary.newFolder().resolve("expansion.preferences_pb")
                                    },
                                )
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
                                val model =
                                    ViewModelProvider(
                                        viewModelStore,
                                        viewModelFactory {
                                            initializer {
                                                SessionModel(
                                                    auth,
                                                    WorkspaceSessionFactory { identity, tokens ->
                                                        appContext.createWorkspaceSession(
                                                            identity,
                                                            tokens,
                                                        )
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
                                        },
                                    )[SessionModel::class.java]

                                runCurrent()
                                assertEquals(SessionStage.Ready, model.uiState.value.stage)
                                assertTrue(cleared.isEmpty())

                                // Explicit sign-out clears the isolated profile.
                                model.signOut(model.uiState.value.generation)
                                runCurrent()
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
                                auth.state.value = AuthenticationState(initialized = true)
                                runCurrent()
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
                    } finally {
                        withContext(NonCancellable) { cache.close() }
                    }
                } finally {
                    withContext(NonCancellable) { drafts.close() }
                }
            }
        } finally {
            Dispatchers.resetMain()
        }
    }
}
