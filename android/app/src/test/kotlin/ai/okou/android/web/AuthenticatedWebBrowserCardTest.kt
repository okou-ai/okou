package ai.okou.android.web

import ai.okou.android.BuildConfig
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.WorkspaceOuterHost
import ai.okou.android.WorkspaceScreen
import ai.okou.android.chat.BrowserSessionCard
import ai.okou.android.chat.BrowserSessionModel
import ai.okou.android.chat.ConversationActionCardStores
import ai.okou.android.chat.ConversationActionCards
import ai.okou.android.chat.LocalConversationActionCards
import ai.okou.android.chat.browserSessionWire
import ai.okou.android.jsonResponse
import ai.okou.android.resolvePalette
import ai.okou.android.state.AuthenticatedWebVisit
import ai.okou.android.state.rememberAuthenticatedWebVisit
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.emptyFlow
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w768dp-h720dp-mdpi",
    application = TestOkouApplication::class,
)
class AuthenticatedWebBrowserCardTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val policy =
        AuthenticatedWebPolicy.forApp(
            webOrigin = BuildConfig.WEB_ORIGIN,
            publishableKey = BuildConfig.CLERK_PUBLISHABLE_KEY,
        )

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun supportedCardRenders24dpChevronOpensInAppAndRefreshesOnOuterHostReturn() {
        val reads = AtomicInteger(0)
        val opened = CopyOnWriteArrayList<Pair<HttpUrl, String>>()
        var activeVisit by mutableStateOf<AuthenticatedWebVisit?>(null)
        val store = ViewModelStore()
        val owner =
            object : ViewModelStoreOwner {
                override val viewModelStore = store
            }

        ChatListApiFixture().use { api ->
            api.commandResponse = { request ->
                if (request.path == "/api/chat-threads/$CHAT_PERSONAL/browser") {
                    val count = reads.incrementAndGet()
                    jsonResponse(
                        browserSessionWire(
                            name = if (count == 1) "Initial browser" else "Refreshed browser",
                        ),
                    )
                } else null
            }
            try {
                compose.setContent {
                    val cards =
                        androidx.lifecycle.viewmodel.compose.viewModel(
                            viewModelStoreOwner = owner,
                        ) {
                            ConversationActionCards.forTesting(changes = emptyFlow()) { scope ->
                                ConversationActionCardStores(
                                    browserSessions =
                                        BrowserSessionModel(
                                            checkNotNull(api.service.browserSessions),
                                            { throw it },
                                            scope,
                                        ),
                                )
                            }
                        }
                    val opener =
                        AuthenticatedWebOpener(
                            canOpen = policy::isAllowedDestination,
                            open = { url, title ->
                                opened.add(url to title)
                                activeVisit = AuthenticatedWebVisit(url.toString(), title)
                            },
                        )
                    val backStack =
                        activeVisit?.let {
                            listOf(
                                WorkspaceScreen.Workspace(0),
                                WorkspaceScreen.AuthenticatedWeb(it, 10),
                            )
                        } ?: listOf(WorkspaceScreen.Workspace(0))
                    OkouTheme(dark = false) {
                        CompositionLocalProvider(
                            LocalConversationActionCards provides cards,
                            LocalAuthenticatedWebOpener provides opener,
                        ) {
                            WorkspaceOuterHost(
                                backStack = backStack,
                                modifier = Modifier.fillMaxSize(),
                                animate = false,
                                onBack =
                                    if (activeVisit != null) {
                                        { activeVisit = null }
                                    } else null,
                            ) { screen ->
                                when (screen) {
                                    is WorkspaceScreen.Workspace ->
                                        Box(Modifier.fillMaxWidth()) {
                                            BrowserSessionCard(
                                                originalUrl = "/browsers/$CHAT_PERSONAL",
                                                threadId = CHAT_PERSONAL,
                                                model = cards.browserSessions,
                                            )
                                        }
                                    is WorkspaceScreen.AuthenticatedWeb ->
                                        Box(Modifier.fillMaxSize())
                                    else -> Unit
                                }
                            }
                        }
                    }
                }

                compose.waitUntilAtLeastOneExists(hasText("Initial browser"), 5_000)
                val colors = resolvePalette(OkouColorPalette.DEFAULT, false)
                val trailingIcon =
                    compose.onNodeWithTag("resource-card-trailing-icon", useUnmergedTree = true)
                trailingIcon.assertWidthIsEqualTo(24.dp).assertHeightIsEqualTo(24.dp)
                assertTrue(
                    "In-app trailing chevron should render in OnSurfaceVariant",
                    colors.onSurfaceVariant.toArgb() in
                        trailingIcon.captureToImage().toPixelMap().buffer,
                )

                compose.onNodeWithTag("browser-session-card").performClick()
                compose.waitUntil(5_000) { opened.size == 1 && activeVisit != null }
                assertEquals(
                    "${BuildConfig.WEB_ORIGIN}/browsers/$CHAT_PERSONAL".toHttpUrl(),
                    opened.first().first,
                )
                assertEquals("Initial browser", opened.first().second)

                // Returning from WorkspaceScreen.AuthenticatedWeb restores Workspace to RESUMED and
                // triggers BrowserSessionCard's LifecycleResumeEffect refresh.
                compose.runOnIdle { activeVisit = null }
                compose.waitUntilAtLeastOneExists(hasText("Refreshed browser"), 5_000)
                assertEquals(2, reads.get())
            } finally {
                compose.runOnIdle { store.clear() }
            }
        }
    }

    @Test
    fun mismatchedOriginCardFallsBackTo20dpOpenInNewAndCustomTabs() {
        val openedInApp = CopyOnWriteArrayList<HttpUrl>()
        val previewUrl = "https://pr-42-app.vm6.ai/browsers/$CHAT_PERSONAL"
        val opener =
            AuthenticatedWebOpener(
                canOpen = policy::isAllowedDestination,
                open = { url, _ -> openedInApp.add(url) },
            )

        compose.setContent {
            OkouTheme(dark = false) {
                CompositionLocalProvider(LocalAuthenticatedWebOpener provides opener) {
                    Box(Modifier.fillMaxWidth()) {
                        BrowserSessionCard(
                            originalUrl = previewUrl,
                            threadId = CHAT_PERSONAL,
                            model = null,
                        )
                    }
                }
            }
        }

        compose
            .onNodeWithTag("resource-card-trailing-icon", useUnmergedTree = true)
            .assertWidthIsEqualTo(20.dp)
            .assertHeightIsEqualTo(20.dp)
        compose.onNodeWithTag("browser-session-card").performClick()
        assertTrue(openedInApp.isEmpty())
        assertEquals(previewUrl, shadowOf(compose.activity).nextStartedActivity.dataString)
    }

    @Test
    fun savedAuthenticatedWebVisitRestoresAllowedDestinationAndDropsClerkTransferUrls() {
        val restoration = StateRestorationTester(compose)
        var restored: AuthenticatedWebVisit? = null
        lateinit var stateHolder: androidx.compose.runtime.MutableState<AuthenticatedWebVisit?>

        restoration.setContent {
            stateHolder = rememberAuthenticatedWebVisit(policy)
            restored = stateHolder.value
        }

        val valid =
            AuthenticatedWebVisit(
                url = "${BuildConfig.WEB_ORIGIN}/browsers/$CHAT_PERSONAL",
                title = "Cloud Browser",
            )
        compose.runOnIdle {
            stateHolder.value =
                valid.copy(url = "${valid.url}?__clerk_handshake=ephemeral-handshake")
        }
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle { assertEquals(valid, restored) }

        // Clerk transfer URLs and /sign-in URLs must never survive Bundle persistence.
        compose.runOnIdle {
            stateHolder.value =
                AuthenticatedWebVisit(
                    url = "https://clerk.okou.ai/v1/client/sessions/s1/transfer?token=secret",
                    title = "Transfer",
                )
        }
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle { assertNull(restored) }

        compose.runOnIdle {
            stateHolder.value =
                AuthenticatedWebVisit(
                    url = "${BuildConfig.WEB_ORIGIN}/sign-in",
                    title = "Sign in",
                )
        }
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle { assertNull(restored) }
    }
}
