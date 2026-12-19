package ai.okou.android.web

import ai.okou.android.BuildConfig
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouTheme
import ai.okou.android.OkouThemeMode
import ai.okou.android.TestOkouApplication
import ai.okou.android.chat.BrowserSessionCard
import ai.okou.android.chat.BrowserSessionModel
import ai.okou.android.chat.ConversationActionCardStores
import ai.okou.android.chat.ConversationActionCards
import ai.okou.android.chat.LocalConversationActionCards
import ai.okou.android.chat.browserSessionWire
import ai.okou.android.jsonResponse
import ai.okou.android.resolvePalette
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.emptyFlow
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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

    private val sessionScope =
        AuthenticatedWebSessionScope(
            apiOrigin = BuildConfig.API_ORIGIN,
            userId = "user-1",
            sessionId = "sess-1",
            workspaceId = "org-1",
        )

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun supportedCardRenders24dpChevronLaunchesAuthenticatedWebActivityAndRefreshesOnResume() {
        val reads = AtomicInteger(0)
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
                        rememberAuthenticatedWebOpener(
                            sessionScope = sessionScope,
                            themeMode = { OkouThemeMode.DARK },
                            colorPalette = { OkouColorPalette.BLUE_HORIZON },
                            supportedOverride = true,
                        )
                    OkouTheme(dark = false) {
                        CompositionLocalProvider(
                            LocalConversationActionCards provides cards,
                            LocalAuthenticatedWebOpener provides opener,
                        ) {
                            Box(Modifier.fillMaxWidth()) {
                                BrowserSessionCard(
                                    originalUrl = "/browsers/$CHAT_PERSONAL",
                                    threadId = CHAT_PERSONAL,
                                    model = cards.browserSessions,
                                )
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
                val launched = shadowOf(compose.activity).nextStartedActivity
                assertNotNull(launched)
                assertEquals(
                    AuthenticatedWebActivity::class.java.name,
                    launched.component?.className,
                )
                val app = compose.activity.application as TestOkouApplication
                val request =
                    AuthenticatedWebActivity.extractLaunchRequest(
                        intent = launched,
                        policy = app.authenticatedWebPolicy,
                        expectedLaunchToken = app.authenticatedWebLaunchToken,
                        expectedApiOrigin = BuildConfig.API_ORIGIN,
                    )
                assertEquals(
                    AuthenticatedWebLaunchRequest(
                        url = "${BuildConfig.WEB_ORIGIN}/browsers/$CHAT_PERSONAL".toHttpUrl(),
                        title = "Initial browser",
                        sessionScope = sessionScope,
                        themeMode = OkouThemeMode.DARK,
                        colorPalette = OkouColorPalette.BLUE_HORIZON,
                    ),
                    request,
                )

                // Returning from AuthenticatedWebActivity resumes the host Activity and triggers
                // BrowserSessionCard's LifecycleResumeEffect refresh.
                compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
                compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
                compose.waitUntilAtLeastOneExists(hasText("Refreshed browser"), 5_000)
                assertEquals(2, reads.get())
            } finally {
                compose.runOnIdle { store.clear() }
            }
        }
    }

    @Test
    fun mismatchedOriginCardFallsBackTo20dpOpenInNewAndCustomTabs() {
        val previewUrl = "https://pr-42-app.vm6.ai/browsers/$CHAT_PERSONAL"

        compose.setContent {
            val opener =
                rememberAuthenticatedWebOpener(
                    sessionScope = sessionScope,
                    themeMode = { OkouThemeMode.SYSTEM },
                    colorPalette = { OkouColorPalette.DEFAULT },
                    supportedOverride = true,
                )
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
        assertEquals(previewUrl, shadowOf(compose.activity).nextStartedActivity.dataString)
    }
}
