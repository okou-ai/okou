package ai.okou.android.web

import ai.okou.android.*
import ai.okou.android.BuildConfig
import ai.okou.android.api.RequiredUpdate
import ai.okou.android.api.generated.Organization
import ai.okou.android.api.generated.OrganizationRole
import ai.okou.android.api.httpError
import ai.okou.android.auth.*
import android.content.*
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.Looper
import android.view.ViewGroup
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.core.view.WindowCompat
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

class AuthenticatedWebTestApplication : TestOkouApplication() {
    private val testWebScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    val transferCalls = CopyOnWriteArrayList<String>()
    val cleared = CopyOnWriteArrayList<Pair<String, Boolean>>()
    val createdWebViews = CopyOnWriteArrayList<WebView>()
    val webViewBackgroundColors = ConcurrentHashMap<WebView, Int>()
    val supportChecks = AtomicInteger(0)
    var attachSucceeds: Boolean = true
    var onTransferClear: () -> Unit = {}
    var onTransfer: suspend () -> Unit = {}
    var authenticatedWebSupportedValue: Boolean = true

    override val authenticatedWebSupported: Boolean
        get() {
            supportChecks.incrementAndGet()
            return authenticatedWebSupportedValue
        }

    override val authenticatedWebProfileStore: AuthenticatedWebProfileStore by lazy {
        AuthenticatedWebProfileStore(
            authentication = authentication,
            backend =
                object : AuthenticatedWebProfileBackend {
                    override fun attachProfile(webView: WebView, profileName: String): Boolean =
                        attachSucceeds

                    override suspend fun clearProfileStorage(
                        profileName: String,
                        deleteIfUnused: Boolean,
                    ) {
                        cleared.add(profileName to deleteIfUnused)
                        if (!deleteIfUnused) onTransferClear()
                    }
                },
            scope = testWebScope,
        )
    }

    override val authenticatedWebSessionTransfer: AuthenticatedWebSessionTransfer =
        AuthenticatedWebSessionTransfer { _, _, destinationUrl ->
            transferCalls.add(destinationUrl)
            onTransfer()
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
internal class AuthenticatedWebActivityTest : SessionModelTestFixture(), ComposeRuleFixture {
    @get:Rule override val compose = createEmptyComposeRule()

    private val identity = WorkspaceIdentity(BuildConfig.API_ORIGIN, "user-a", "sess-a", "org-a")
    private val destination = "${BuildConfig.WEB_ORIGIN}/browsers/thread-1".toHttpUrl()

    private fun AuthenticatedWebTestApplication.signIn(
        initial: AuthenticationState = testAuthenticationState("user-a", "sess-a"),
    ) = (authentication as TestAuthentication).apply { state.value = initial }

    private fun launchIntent(
        app: AuthenticatedWebTestApplication,
        url: HttpUrl = destination,
        title: String = "Cloud Browser",
        sessionScope: AuthenticatedWebSessionScope =
            app.authenticatedWebProfileStore.sessionScope(identity),
        themeMode: OkouThemeMode = OkouThemeMode.SYSTEM,
        colorPalette: OkouColorPalette = OkouColorPalette.DEFAULT,
    ): Intent =
        AuthenticatedWebActivity.createIntent(
            context = app,
            url = url,
            title = title,
            sessionScope = sessionScope,
            themeMode = themeMode,
            colorPalette = colorPalette,
        )

    private fun extract(
        app: AuthenticatedWebTestApplication,
        intent: Intent,
        expectedLaunchToken: String = app.authenticatedWebProfileStore.launchToken.value,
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
        val scope = app.authenticatedWebProfileStore.sessionScope(identity)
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
        app.signIn()
        val scope = app.authenticatedWebProfileStore.sessionScope(identity)

        val invalidIntents =
            listOf(
                launchIntent(
                    app,
                    sessionScope = scope.copy(launchToken = "different-process-token"),
                ),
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
                waitMainIdle(5_000) { activity.isFinishing }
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
            val scope = app.authenticatedWebProfileStore.sessionScope(identity)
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

    @Test
    fun stoppedActivityClosesOnlyForChangesToTheSelectedMembership() {
        val app = ApplicationProvider.getApplicationContext<AuthenticatedWebTestApplication>()
        val cancelled = CompletableDeferred<Unit>()
        app.onTransfer = {
            try {
                awaitCancellation()
            } finally {
                cancelled.complete(Unit)
            }
        }
        val auth = app.authentication as TestAuthentication
        val admin = MembershipAccess("org-a", "org:admin", listOf("org:manage"))
        val member = admin.copy(role = "org:member", permissions = emptyList())
        val initial =
            testAuthenticationState("user-a", "sess-a").copy(membershipAccess = listOf(admin))
        auth.state.value = initial
        val controller =
            Robolectric.buildActivity(AuthenticatedWebActivity::class.java, launchIntent(app))
        try {
            controller.setup()
            compose.waitUntil(5_000) { app.transferCalls.isNotEmpty() }
            controller.pause().stop()
            auth.state.value =
                initial.copy(membershipAccess = listOf(admin, member.copy(workspaceId = "org-b")))
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(controller.get().isFinishing)
            assertFalse(cancelled.isCompleted)
            auth.state.value = initial.copy(membershipAccess = listOf(member))
            waitMainIdle(5_000) { controller.get().isFinishing && cancelled.isCompleted }
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun revocationDuringProfileCleanupPreventsSsoTransfer() {
        val app = ApplicationProvider.getApplicationContext<AuthenticatedWebTestApplication>()
        val auth = app.authentication as TestAuthentication
        auth.state.value = testAuthenticationState("user-a", "sess-a")
        app.onTransferClear = { app.authenticatedWebProfileStore.clearAllAsync() }
        withLaunchedActivity(app) { activity ->
            waitMainIdle(5_000) { activity.isFinishing }
            assertTrue(app.transferCalls.isEmpty())
            assertEquals(AUTHENTICATED_WEB_PROFILE_NAME to true, app.cleared.last())
        }
    }

    @Test
    fun nativeAccessRemovalClosesWebAndRejectsAnAlreadyCreatedIntent() {
        val app = ApplicationProvider.getApplicationContext<AuthenticatedWebTestApplication>()
        val auth = app.authentication as TestAuthentication
        val signedIn = testAuthenticationState("user-a", "sess-a")
        auth.state.value = signedIn
        val pending = launchIntent(app)
        withLaunchedActivity(app) { activity ->
            compose.waitUntil(5_000) { app.transferCalls.isNotEmpty() }
            check(
                auth,
                configure = { it.verifyOrganization = { throw httpError(403, "FORBIDDEN") } },
                authenticatedWebProfileStore = app.authenticatedWebProfileStore,
            ) { model, _ ->
                expectCurrent {
                    assertEquals(SessionStage.AccessRemoved, model.uiState.value.stage)
                }
                assertEquals(signedIn, auth.state.value)
            }
            waitMainIdle(5_000) { activity.isFinishing }
            assertEquals(AUTHENTICATED_WEB_PROFILE_NAME to true, app.cleared.last())
            assertNull(extract(app, pending))
        }
    }

    @Test
    fun organizationRefreshRevokesWebOnRoleChangeAndAllowsANewLaunch() {
        val app = ApplicationProvider.getApplicationContext<AuthenticatedWebTestApplication>()
        val auth = app.authentication as TestAuthentication
        val signedIn = testAuthenticationState("user-a", "sess-a")
        auth.state.value = signedIn
        auth.available = listOf(WorkspaceMembership("org-a", "Workspace A", "org:admin"))
        var organization = testOrganization().copy(role = OrganizationRole.ADMIN)
        val pending = launchIntent(app)
        withLaunchedActivity(app) { activity ->
            compose.waitUntil(5_000) { app.transferCalls.isNotEmpty() }
            check(
                auth,
                configure = { it.verifyOrganization = { organization } },
                authenticatedWebProfileStore = app.authenticatedWebProfileStore,
            ) { model, _ ->
                val original = expectCurrent { checkNotNull(model.uiState.value.webSessionScope) }
                organization = organization.copy(computerLimit = 12L)
                runStep { model.foregroundChanged(true) }
                assertEquals(12L, model.readyWorkspace().organization.computerLimit)
                assertEquals(original, model.uiState.value.webSessionScope)
                assertNotNull(extract(app, pending))

                model.foregroundChanged(false)
                organization = organization.copy(role = OrganizationRole.MEMBER)
                runStep { model.foregroundChanged(true) }
                assertEquals(OrganizationRole.MEMBER, model.readyWorkspace().organization.role)
                assertEquals(signedIn, auth.state.value)
                assertNull(extract(app, pending))
                val current = checkNotNull(model.uiState.value.webSessionScope)
                val fresh = launchIntent(app, sessionScope = current)
                assertNotNull(
                    AuthenticatedWebActivity.extractLaunchRequest(
                        fresh,
                        app.authenticatedWebPolicy,
                        app.authenticatedWebProfileStore.launchToken.value,
                        model.readyWorkspace().identity.apiOrigin,
                    ),
                )
            }
            waitMainIdle(5_000) { activity.isFinishing }
            assertEquals(AUTHENTICATED_WEB_PROFILE_NAME to true, app.cleared.last())
        }
    }

    @Test
    fun chooserRefreshRevokesWebOnlyWhenTheSelectedRoleChanges() {
        val app = ApplicationProvider.getApplicationContext<AuthenticatedWebTestApplication>()
        val auth = app.signIn()
        val pending = launchIntent(app)
        check(auth, authenticatedWebProfileStore = app.authenticatedWebProfileStore) { model, _ ->
            expectCurrent { assertEquals(SessionStage.Ready, model.uiState.value.stage) }
            val (selected, other) = auth.available
            auth.available = listOf(selected, other.copy(role = "org:admin"))
            runStep { model.refreshWorkspaceChooser(model.uiState.value.generation) }
            assertNotNull(extract(app, pending))
            auth.available = listOf(selected.copy(role = "org:admin"), other)
            runStep { model.refreshWorkspaceChooser(model.uiState.value.generation) }
            assertNull(extract(app, pending))
            assertEquals(listOf(AUTHENTICATED_WEB_PROFILE_NAME to true), app.cleared)
        }
    }

    @Test
    fun firstOrganizationReadRevokesAnOpeningLaunchWhenClerkStillReportsAdmin() {
        val app = ApplicationProvider.getApplicationContext<AuthenticatedWebTestApplication>()
        val admin = MembershipAccess("org-a", "org:admin", emptyList())
        val auth =
            app.signIn(
                testAuthenticationState("user-a", "sess-a").copy(membershipAccess = listOf(admin)),
            )
        auth.available = listOf(auth.available.first().copy(role = admin.role))
        val organization = CompletableDeferred<Organization>()
        val store = app.authenticatedWebProfileStore
        check(
            auth,
            configure = { it.verifyOrganization = { organization.await() } },
            authenticatedWebProfileStore = store,
        ) { model, _ ->
            val opening = expectCurrent { checkNotNull(model.uiState.value.webSessionScope) }
            assertTrue(model.uiState.value.opening is OpeningWorkspace.Authorized)
            assertTrue(store.prepareTransfer(opening))

            runStep { organization.complete(testOrganization()) }
            assertEquals(SessionStage.Ready, model.uiState.value.stage)
            assertFalse(store.isCurrent(opening))
            val current = checkNotNull(model.uiState.value.webSessionScope)
            assertFalse(store.prepareTransfer(current))
            auth.refreshedMembership = { admin.copy(role = "org:member") }
            assertTrue(store.prepareTransfer(current))
            assertEquals(1, app.cleared.count { it.second })
        }
    }

    @Test
    fun freshChooserReadSupersedesAnIntermediateRoleAfterClerkRebuildsTheWorkspace() {
        val app = ApplicationProvider.getApplicationContext<AuthenticatedWebTestApplication>()
        val admin = MembershipAccess("org-a", "org:admin", emptyList())
        val initial =
            testAuthenticationState("user-a", "sess-a").copy(membershipAccess = listOf(admin))
        val auth = app.signIn(initial)
        val selected = auth.available.first()
        auth.available = listOf(selected.copy(role = admin.role))
        auth.cachedMembership = { auth.available.single() }
        var organization = testOrganization().copy(role = OrganizationRole.ADMIN)
        val store = app.authenticatedWebProfileStore
        check(
            auth,
            configure = { it.verifyOrganization = { organization } },
            authenticatedWebProfileStore = store,
        ) { model, _ ->
            expectCurrent { assertEquals(SessionStage.Ready, model.uiState.value.stage) }
            auth.available = listOf(selected.copy(role = "org:viewer"))
            runStep { model.refreshWorkspaceChooser(model.uiState.value.generation) }
            val intermediate = checkNotNull(model.uiState.value.webSessionScope)
            assertFalse(store.prepareTransfer(intermediate))

            // Clerk skips viewer. The replacement presentation already caches member.
            auth.available = listOf(selected)
            organization = testOrganization()
            val member = admin.copy(role = selected.role)
            runStep { auth.state.value = initial.copy(membershipAccess = listOf(member)) }
            assertEquals(SessionStage.Ready, model.uiState.value.stage)
            assertFalse(store.isCurrent(intermediate))
            assertTrue(store.prepareTransfer(checkNotNull(model.uiState.value.webSessionScope)))
            assertEquals(2, app.cleared.count { it.second })
        }
    }

    @Test
    fun organizationChooserAndClerkRevokeWebOncePerRoleChange() {
        val app = ApplicationProvider.getApplicationContext<AuthenticatedWebTestApplication>()
        val access = MembershipAccess("org-a", "org:member", emptyList())
        val admin = access.copy(role = "org:admin")
        val initial =
            testAuthenticationState("user-a", "sess-a").copy(membershipAccess = listOf(access))
        val auth = app.signIn(initial)
        val member = auth.available.first()
        auth.available = listOf(member)
        var organization = testOrganization()
        check(
            auth,
            configure = { it.verifyOrganization = { organization } },
            authenticatedWebProfileStore = app.authenticatedWebProfileStore,
        ) { model, _ ->
            expectCurrent { assertEquals(SessionStage.Ready, model.uiState.value.stage) }
            val original = launchIntent(app)
            organization = organization.copy(role = OrganizationRole.ADMIN)
            runStep { model.foregroundChanged(true) }
            assertNull(extract(app, original))
            val adminLaunch = launchIntent(app)
            auth.refreshedMembership = { admin }
            val store = app.authenticatedWebProfileStore
            assertTrue(store.prepareTransfer(checkNotNull(model.uiState.value.webSessionScope)))
            auth.available = listOf(member.copy(role = "org:admin"))
            runStep { model.refreshWorkspaceChooser(model.uiState.value.generation) }
            assertEquals("org:admin", model.uiState.value.memberships.single().role)
            runStep { auth.state.value = initial.copy(membershipAccess = listOf(admin)) }
            assertEquals(SessionStage.Ready, model.uiState.value.stage)
            assertNotNull(extract(app, adminLaunch))

            auth.available = listOf(member)
            runStep { model.refreshWorkspaceChooser(model.uiState.value.generation) }
            assertNull(extract(app, adminLaunch))
            val memberLaunch = launchIntent(app)
            model.foregroundChanged(false)
            organization = organization.copy(role = OrganizationRole.MEMBER)
            runStep { model.foregroundChanged(true) }
            assertEquals(OrganizationRole.MEMBER, model.readyWorkspace().organization.role)
            auth.refreshedMembership = { access }
            runStep { auth.state.value = initial }
            assertNotNull(extract(app, memberLaunch))
            assertEquals(2, app.cleared.count { it.second })

            auth.available = listOf(member.copy(role = "org:viewer"))
            runStep { model.refreshWorkspaceChooser(model.uiState.value.generation) }
            assertNull(extract(app, memberLaunch))
        }
    }

    @Test
    fun reopenedWebWaitsForClerkAndSurvivesDelayedConfirmationUntilPermissionsChange() {
        val app = ApplicationProvider.getApplicationContext<AuthenticatedWebTestApplication>()
        val admin = MembershipAccess("org-a", "org:admin", listOf("org:manage"))
        val member = admin.copy(role = "org:member", permissions = emptyList())
        val initial =
            testAuthenticationState("user-a", "sess-a").copy(membershipAccess = listOf(admin))
        val auth = app.signIn(initial)
        val store = app.authenticatedWebProfileStore
        val pending = launchIntent(app)
        store.observeRole(OrganizationRole.MEMBER)
        assertNull(extract(app, pending))

        withLaunchedActivity(app) { activity ->
            val retry = awaitTagNode("authenticated-web-retry")
            assertTrue(app.transferCalls.isEmpty())
            store.observeRole(member.role)
            auth.refreshedMembership = { member }
            retry.performClick()
            compose.waitUntil(5_000) { app.transferCalls.size == 1 }
            auth.state.value = initial.copy(membershipAccess = listOf(member))
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(activity.isFinishing)
            assertEquals(1, app.cleared.count { it.second })

            val changed = member.copy(permissions = listOf("org:read"))
            auth.state.value = initial.copy(membershipAccess = listOf(changed))
            waitMainIdle(5_000) { activity.isFinishing }
            assertEquals(2, app.cleared.count { it.second })
        }
    }

    @Test
    fun clerkConfirmationSkipsRefreshAndFurtherMembershipChangesFencePendingTransfers() = runTest {
        val app = ApplicationProvider.getApplicationContext<AuthenticatedWebTestApplication>()
        val admin = MembershipAccess("org-a", "org:admin", emptyList())
        val member = admin.copy(role = "org:member")
        val initial =
            testAuthenticationState("user-a", "sess-a").copy(membershipAccess = listOf(admin))
        val auth = app.signIn(initial)
        val store = app.authenticatedWebProfileStore
        val old = store.sessionScope(identity)
        auth.state.value = initial.copy(membershipAccess = listOf(member))
        assertFalse(store.isCurrent(old))
        val current = store.sessionScope(identity)
        store.observeRole(member.role)
        store.observeRole(OrganizationRole.MEMBER)
        auth.refreshAction = { fail("Clerk already confirmed this role") }
        assertTrue(store.prepareTransfer(current))
        assertEquals(1, app.cleared.count { it.second })

        store.observeRole("org:viewer")
        assertFalse(store.isCurrent(current))
        auth.refreshedMembership = { member.copy(role = "org:viewer") }
        val changed = member.copy(permissions = listOf("org:read"))
        for (memberships in listOf(listOf(changed), emptyList())) {
            val release = CompletableDeferred<Unit>()
            auth.refreshAction = { release.await() }
            val request = store.sessionScope(identity)
            val transfer =
                async(start = CoroutineStart.UNDISPATCHED) { store.prepareTransfer(request) }
            assertFalse(transfer.isCompleted)
            auth.state.value = initial.copy(membershipAccess = memberships)
            release.complete(Unit)
            assertFalse(transfer.await())
            assertFalse(store.isCurrent(request))
            assertEquals(AUTHENTICATED_WEB_PROFILE_NAME to true, app.cleared.last())
        }
        assertEquals(1, app.cleared.count { !it.second })
    }

    @Test
    fun removalConfirmedByTheMembershipListRevokesTheSameSession() {
        val app = ApplicationProvider.getApplicationContext<AuthenticatedWebTestApplication>()
        val auth = app.signIn()
        val pending = launchIntent(app)
        check(auth, authenticatedWebProfileStore = app.authenticatedWebProfileStore) { model, _ ->
            expectCurrent { assertEquals(SessionStage.Ready, model.uiState.value.stage) }
            auth.available = auth.available.filter { it.id != "org-a" }
            runStep { model.refreshWorkspaceChooser(model.uiState.value.generation) }
            assertEquals(SessionStage.ChooseWorkspace, model.uiState.value.stage)
            assertEquals(listOf(AUTHENTICATED_WEB_PROFILE_NAME to true), app.cleared)
            assertNull(extract(app, pending))
        }
    }

    @Test
    fun selectedPermissionChangeClearsTheProfileButOtherMembershipsDoNot() {
        val app = ApplicationProvider.getApplicationContext<AuthenticatedWebTestApplication>()
        val access = MembershipAccess("org-a", "org:member", listOf("org:manage"))
        val initial = testAuthenticationState().copy(membershipAccess = listOf(access))
        val auth = app.signIn(initial)
        check(auth, authenticatedWebProfileStore = app.authenticatedWebProfileStore) { model, _ ->
            expectCurrent { assertEquals(SessionStage.Ready, model.uiState.value.stage) }
            runStep {
                auth.state.value =
                    initial.copy(
                        membershipAccess = listOf(access, access.copy(workspaceId = "org-b")),
                    )
            }
            assertTrue(app.cleared.isEmpty())
            runStep {
                auth.state.value =
                    initial.copy(membershipAccess = listOf(access.copy(permissions = emptyList())))
            }
            assertEquals(listOf(AUTHENTICATED_WEB_PROFILE_NAME to true), app.cleared)
        }
    }

    @Test
    fun sessionModelSignOutAndAccountChangeClearIsolatedWebProfile() {
        val app = ApplicationProvider.getApplicationContext<AuthenticatedWebTestApplication>()
        val auth = app.signIn()
        auth.signOutAction = { auth.state.value = AuthenticationState(initialized = true) }
        val cleared = app.cleared
        check(auth, authenticatedWebProfileStore = app.authenticatedWebProfileStore) { model, _ ->
            expectCurrent { assertEquals(SessionStage.Ready, model.uiState.value.stage) }
            assertTrue(cleared.isEmpty())

            runStep { model.signOut(model.uiState.value.generation) }
            assertEquals(SessionStage.SignIn, model.uiState.value.stage)
            assertTrue(cleared.any { it == (AUTHENTICATED_WEB_PROFILE_NAME to true) })

            runStep { auth.state.value = testAuthenticationState("user-b", "sess-b", "org-b") }
            val clearCountBeforeReplace = cleared.size
            runStep { auth.state.value = testAuthenticationState("user-c", "sess-c", "org-b") }
            assertEquals(SessionStage.Ready, model.uiState.value.stage)
            assertEquals(clearCountBeforeReplace + 1, cleared.size)
            assertEquals(AUTHENTICATED_WEB_PROFILE_NAME to true, cleared.last())

            cleared.clear()
            runStep { auth.state.value = AuthenticationState(initialized = true) }
            assertEquals(SessionStage.SignIn, model.uiState.value.stage)
            assertTrue(cleared.any { it == (AUTHENTICATED_WEB_PROFILE_NAME to true) })
        }
    }
}
