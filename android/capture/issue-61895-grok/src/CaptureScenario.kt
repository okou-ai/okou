package ai.okou.android.capture

import ai.okou.android.*
import android.os.SystemClock
import android.view.KeyEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    @Test
    fun subscriptions() =
        runNativeCase("grok-failure.png", "grok-hierarchy.xml") {
            val auth = preserveAuth()
            preserveAppState()
            withDisplayOverrides(size = "864x2304", density = 420, fontScale = "1.35") {
                device.assertEventually("Narrow layout with large text") {
                    val cfg = app.resources.configuration
                    cfg.fontScale >= 1.3f && cfg.screenWidthDp in 300..360
                }
                val api = autoClose(ChatListApiFixture())
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                val observed = Instant.now().minusSeconds(600)
                val reset = observed.plusSeconds(259200)
                val window =
                    """{"usedPercent":32,"remainingPercent":68,"resetAt":"$reset","windowSeconds":null}"""
                fun account(
                    id: String,
                    type: String,
                    framework: String,
                    email: String,
                    plan: String,
                    active: Boolean = true,
                    monthly: Boolean = false,
                ): String {
                    val weekly = if (monthly || !active) "null" else window
                    val month = if (monthly && active) window else "null"
                    val seen = if (active) ""","subscriptionUsageCachedAt":"$observed"""" else ""
                    return """{"id":"$id","type":"$type","framework":"$framework","createdAt":"$observed","updatedAt":"$observed","isActive":$active,"accountEmail":"$email","planType":"$plan","needsReconnect":false,"lastRefreshErrorCode":null,"subscriptionUsage":{"fiveHour":null,"weekly":$weekly,"monthly":$month}$seen}"""
                }
                val accounts =
                    listOf(
                            account(
                                "one",
                                "codex-oauth-token",
                                "codex",
                                "personal@example.com",
                                "Plus",
                            ),
                            account(
                                "two",
                                "claude-code-oauth-token",
                                "claude-code",
                                "work@example.com",
                                "Max",
                            ),
                            account("three", "antigravity", "codex", "team@example.com", "Pro"),
                            account(
                                "four",
                                "grok",
                                "grok",
                                "long.address.for.testing@example.com",
                                "SuperGrok",
                                monthly = true,
                            ),
                            account(
                                "five",
                                "grok",
                                "grok",
                                "studio@example.com",
                                "Premium",
                                active = false,
                            ),
                        )
                        .joinToString(",")
                api.interceptCommandPath("/api/feature-switches/enabled") {
                    """{"enabled":["_grokSubscription"]}""".toJsonResponse()
                }
                api.interceptCommandPath("/api/me/model-providers") {
                    entered.countDown()
                    check(release.await(30, TimeUnit.SECONDS))
                    """{"modelProviders":[$accounts]}""".toJsonResponse()
                }
                api.interceptCommandPath("/api/v2/models") {
                    """{"preference":{"selectedModel":"auto","serviceTier":null,"modelSettings":{},"selectedImageModel":null,"updatedAt":null},"providerClis":{"grok":{"name":"Grok","version":"2.0.31"}},"models":[{"id":"auto","name":"Okou","shortName":"Okou","provider":"built-in"},{"id":"grok-4.7","name":"Grok 4.7","provider":"grok","shortName":"4.7","efforts":["low","high"],"defaultEffort":"low"},{"id":"grok-restricted","name":"Grok restricted","provider":"grok","shortName":"Restricted","availability":"plan_restricted"}]}"""
                        .toJsonResponse()
                }
                replace(app::chatService, api.service)
                replace(app::recoveryService, api.service.settings)
                auth.state.value = testAuthenticationState()
                val scenario = launchMainAndTrackReadyJobs(releaseBeforeClose = release::countDown)
                val nav = CaptureNavigation(instrumentation)
                fun label(text: String) = By.pkg(app.packageName).textContains(text)
                val scroll = By.pkg(app.packageName).scrollable(true)
                fun capture(name: String) {
                    instrumentation.waitForIdleSync()
                    device.waitForIdle(1200)
                    ScreenCapture.takeScreenshot("$name.png")
                }
                device.openChatListSettings(app)
                device.revealSetting(scenario, label("Subscriptions"), "Subscriptions").click()
                check(entered.await(10, TimeUnit.SECONDS))
                nav.await(label("Choose the subscription"))
                val shown = SystemClock.uptimeMillis()
                device.assertEventually("All providers are visible past the skeleton deadline") {
                    SystemClock.uptimeMillis() - shown >= ContentReadFeedbackDelayMillis &&
                        hasObject(label("Grok")) &&
                        hasObject(label("ChatGPT"))
                }
                capture("loading")
                release.countDown()
                nav.await(label("Weekly limit"))
                capture("subscriptions")
                nav.scrollToEnd(scroll)
                nav.await(label("Usage unavailable"))
                nav.await(label("Monthly limit"))
                capture("grok")
                check(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
                device.revealSetting(scenario, label("Default model"), "Default model").click()
                nav.await(
                        app.pkgSelector()
                            .clickable(true)
                            .enabled(true)
                            .hasDescendant(app.pkgText("Model")),
                    )
                    .click()
                nav.await(label("Grok 4.7"))
                capture("models")
            }
        }
}
