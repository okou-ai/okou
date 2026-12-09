package ai.okou.android.screenshots

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.ChatListApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.ScreenshotNavigation
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.awaitChatList
import ai.okou.android.jsonResponse
import ai.okou.android.testAuthenticationState
import android.app.UiModeManager
import android.content.res.Configuration
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.takeScreenshot
import androidx.test.core.graphics.writeToTestStorage
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.net.URLEncoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as TestOkouApplication
    private val device = UiDevice.getInstance(instrumentation)
    private val navigation = ScreenshotNavigation(instrumentation)
    private val deviceId = "11111111-1111-4111-8111-222222222222"
    private val requestId = "33333333-3333-4333-8333-222222222222"
    private val accountId = "44444444-4444-4444-8444-222222222222"
    private val browserToken = "vm0_browser_authorization_request_${"A".repeat(43)}"

    @Test fun light() = capture(dark = false, narrow = false)

    @Test fun dark() = capture(dark = true, narrow = false)

    @Test fun lightWithLargeText() = capture(dark = false, narrow = true)

    @Test fun darkWithLargeText() = capture(dark = true, narrow = true)

    private fun capture(dark: Boolean, narrow: Boolean) {
        val appearance = if (dark) "dark" else "light"
        val variant = if (narrow) "$appearance-320dp-200pct" else appearance
        val uiMode = checkNotNull(app.getSystemService(UiModeManager::class.java))
        val nightMode = uiMode.nightMode
        val size = displayOverride("size")
        val density = displayOverride("density")
        val font = device.executeShellCommand("settings get system font_scale").trim()
        val failures = mutableListOf<Throwable>()
        try {
            instrumentation.uiAutomation.adoptShellPermissionIdentity(
                "android.permission.MODIFY_DAY_NIGHT_MODE",
            )
            if (narrow) {
                device.executeShellCommand("wm size 320x800")
                device.executeShellCommand("wm density 160")
            }
            device.executeShellCommand(
                "settings put system font_scale ${if (narrow) "2.0" else "1.0"}",
            )
            uiMode.nightMode =
                if (dark) UiModeManager.MODE_NIGHT_YES else UiModeManager.MODE_NIGHT_NO
            fun screen(name: String, url: String, examine: () -> Unit) {
                runCatching {
                        withChat("$variant-$name", url, dark, narrow) {
                            examine()
                            ScreenshotCapture.capture("$variant-$name.png")
                        }
                    }
                    .exceptionOrNull()
                    ?.let(failures::add)
            }

            val reason = "Open the design file on the studio desktop."
            val approval =
                "/chats/$CHAT_PERSONAL?remoteDeviceApproval=$deviceId&actionId=$requestId" +
                    "&reason=${URLEncoder.encode(reason, "UTF-8")}"
            screen("remote-approval", approval) {
                text("Studio desktop")
                text(reason)
                val allow = action(R.string.chat_remote_allow).visibleBounds
                val cancel = action(R.string.settings_cancel).visibleBounds
                if (narrow)
                    assertTrue("Remote actions wrap in reading order", allow.bottom < cancel.top)
                else assertTrue("Primary appears first", allow.right < cancel.left)
            }
            screen("remote-authorization", "/ssh/authorize/$requestId") {
                text("Authorize SSH in your browser.")
                action(R.string.chat_continue_authorization)
            }
            screen(
                "connector-authorization",
                "/connectors/_design-sandbox/connect?threadId=$CHAT_PERSONAL",
            ) {
                text("Authorize connector in your browser.")
                action(R.string.chat_continue_authorization)
            }
            runCatching { capturePermissionReview(variant, dark, narrow) }
                .exceptionOrNull()
                ?.let(failures::add)
            screen("cloud-browser", "/browser/authorize/$browserToken") {
                text(R.string.conversation_browser_title)
                val allow = action(R.string.conversation_browser_allow).visibleBounds
                val cancel = action(R.string.settings_cancel).visibleBounds
                if (narrow)
                    assertTrue("Browser actions wrap in reading order", allow.bottom < cancel.top)
                else assertTrue("Primary appears first", allow.right < cancel.left)
            }
            if (narrow) device.executeShellCommand("wm size 320x920")
            try {
                screen("codex-reset", "/subscriptions/$accountId/reset?idempotencyKey=$requestId") {
                    text(R.string.conversation_reset_title)
                    text("research@example.test")
                    action(R.string.recovery_reset_title)
                }
            } finally {
                if (narrow) device.executeShellCommand("wm size 320x800")
            }
            screen("billing", "/?settings=billing&billingView=plans") {
                text(app.getString(R.string.handoff_plan_current, "Free"))
                action(R.string.handoff_plan_compare)
            }
            val consent =
                "https://login.link.com/auth?scope=userinfo%3Aread&state=${"a".repeat(43)}"
            screen("link-wallet", consent) {
                text(R.string.handoff_wallet_connect_pending)
                action(R.string.handoff_wallet_authorize)
            }
        } catch (failure: Throwable) {
            failures += failure
        } finally {
            val cleanup =
                listOf<() -> Unit>(
                    { uiMode.nightMode = nightMode },
                    { device.executeShellCommand("wm size ${size ?: "reset"}") },
                    { device.executeShellCommand("wm density ${density ?: "reset"}") },
                    {
                        val command =
                            if (font.toFloatOrNull() == null) "settings delete system font_scale"
                            else "settings put system font_scale $font"
                        device.executeShellCommand(command)
                    },
                    { instrumentation.uiAutomation.dropShellPermissionIdentity() },
                )
            cleanup.forEach { restore ->
                runCatching(restore).exceptionOrNull()?.let(failures::add)
            }
        }
        MultipleFailureException.assertEmpty(failures)
    }

    private fun capturePermissionReview(variant: String, dark: Boolean, narrow: Boolean) {
        val items =
            """[{"connectorSlug":"github","permission":"repo:read"},{"connectorSlug":"slack","permission":"messages:read"}]"""
        val url =
            "/connectors/permissions/batch?items=${URLEncoder.encode(items, "UTF-8")}" +
                "&action=allow&expiresIn=24h&orgId=org-a&userId=user-a"
        withChat("$variant-connector-permission", url, dark, narrow) {
            action(R.string.chat_connector_review)
            ScreenshotCapture.capture("$variant-connector-permission.png")
            action(R.string.chat_connector_review).click()
            text("GitHub")
            text("Slack")
            navigation.reveal(
                By.pkg(app.packageName)
                    .scrollable(true)
                    .hasDescendant(By.text(app.getString(R.string.chat_connector_access_duration))),
                By.pkg(app.packageName).text(app.getString(R.string.chat_connector_duration_day)),
            )
            action(R.string.chat_connector_access_duration)
            val cancel = action(R.string.settings_cancel).visibleBounds
            val confirm = action(R.string.chat_connector_allow).visibleBounds
            assertTrue(
                "Cancel comes before confirmation in reading order",
                cancel.bottom < confirm.top || cancel.right < confirm.left,
            )
            ScreenshotCapture.capture("$variant-permission-panel.png")
            action(R.string.chat_connector_access_duration).click()
            action(R.string.chat_connector_duration_week)
            text(R.string.chat_connector_duration_always)
            ScreenshotCapture.capture("$variant-permission-duration-menu.png")
            action(R.string.chat_connector_duration_week).click()
            assertTrue(
                "Menu dismisses after selection",
                device.wait(
                    Until.gone(
                        By.pkg(app.packageName)
                            .text(app.getString(R.string.chat_connector_duration_always)),
                    ),
                    10_000,
                ),
            )
            action(R.string.chat_connector_access_duration)
            text(R.string.chat_connector_duration_week)
        }
    }

    private fun withChat(
        name: String,
        url: String,
        dark: Boolean,
        narrow: Boolean,
        exercise: () -> Unit,
    ) {
        val authentication = app.authentication as TestAuthentication
        val originalAuth = authentication.state.value
        val originalChats = app.chatService
        val originalConnectors = app.connectorService
        val originalComposer = app.composerService
        val originalPreferences = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val fixture = ChatListApiFixture()
        val failures = mutableListOf<Throwable>()
        var activity: ActivityScenario<MainActivity>? = null
        try {
            fixture.historyReply = "[Review request]($url)"
            configureFixture(fixture)
            app.chatService = fixture.service
            app.connectorService = fixture.service.connectors
            app.composerService = fixture.service
            authentication.state.value = testAuthenticationState()
            activity = ActivityScenario.launch(MainActivity::class.java)
            device.awaitChatList(app)
            activity.onActivity {
                val config = it.resources.configuration
                assertEquals(if (narrow) 2f else 1f, config.fontScale, 0f)
                if (narrow) assertEquals(320, config.screenWidthDp)
                val expected =
                    if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
                assertEquals(expected, config.uiMode and Configuration.UI_MODE_NIGHT_MASK)
            }
            text("Personal chat").click()
            exercise()
        } catch (failure: Throwable) {
            failures += failure
            runCatching { takeScreenshot().writeToTestStorage("$name-failure") }
                .exceptionOrNull()
                ?.let(failure::addSuppressed)
            runCatching {
                    TestStorage().openOutputFile("$name-hierarchy.xml").use {
                        device.dumpWindowHierarchy(it)
                    }
                }
                .exceptionOrNull()
                ?.let(failure::addSuppressed)
        } finally {
            val cleanup =
                listOf<() -> Unit>(
                    { activity?.close() },
                    fixture::close,
                    cache::restore,
                    { app.restoreApiPreferences(originalPreferences) },
                    { app.chatService = originalChats },
                    { app.connectorService = originalConnectors },
                    { app.composerService = originalComposer },
                    { authentication.state.value = originalAuth },
                )
            cleanup.forEach { restore ->
                runCatching(restore).exceptionOrNull()?.let(failures::add)
            }
        }
        MultipleFailureException.assertEmpty(failures)
    }

    private fun configureFixture(fixture: ChatListApiFixture) {
        fixture.commandResponse = { request ->
            val url = checkNotNull(request.requestUrl)
            when (url.encodedPath) {
                "/api/remote-devices/directory" ->
                    jsonResponse(
                        """{"devices":[{"id":"$deviceId","displayName":"Studio desktop","accessAllowed":false,"accessExpiresAt":null,"connections":[]}]}""",
                    )
                "/api/browser/authorization-requests/$browserToken" ->
                    jsonResponse(
                        """{"id":"$requestId","chatThreadId":"$CHAT_PERSONAL","expiresAt":"2099-12-08T01:00:00Z","completedAt":null,"cloudBrowserEnabled":false}""",
                    )
                "/api/me/subscriptions/$accountId" ->
                    jsonResponse(
                        """{"id":"$accountId","type":"codex-oauth-token","framework":"codex","accountEmail":"research@example.test","createdAt":"2026-12-07T00:00:00Z","updatedAt":"2026-12-07T00:00:00Z","needsReconnect":false,"lastRefreshErrorCode":null,"subscriptionResetSupported":true,"subscriptionResetCredits":1,"subscriptionUsage":{"weekly":{"remainingPercent":24,"usedPercent":76,"resetAt":null,"windowSeconds":604800},"fiveHour":{"remainingPercent":0,"usedPercent":100,"resetAt":null,"windowSeconds":18000}}}""",
                    )
                "/api/billing/status" ->
                    jsonResponse(
                        """{"tier":"free","status":"active","canBuyConcurrency":false,"concurrencyPurchaseReviewAvailable":false,"canBuyCredits":false,"showUsagePack":false,"autoRechargeAllowed":false,"restrictedBuiltInModels":true,"workflowWebhookAutomationAllowed":false,"credits":0,"onboardingPaymentPending":false,"subscriptionStatus":null,"currentPeriodEnd":null,"cancelAtPeriodEnd":false,"scheduledChange":null,"canRestorePlan":false,"hasSubscription":false,"autoRecharge":{"enabled":false,"threshold":null,"amount":null},"creditExpiry":{"expiringNextCycle":0,"nextExpiryDate":null},"creditBreakdown":[],"creditGrants":[],"concurrencyLimit":1,"concurrencySubscriptions":[]}""",
                    )
                "/api/wallet/connect/status" -> jsonResponse("""{"status":"pending"}""")
                "/api/connector-catalog/github/permissions" ->
                    permissions("github", "GitHub", "repo:read", "Read repository contents")
                "/api/connector-catalog/slack/permissions" ->
                    permissions("slack", "Slack", "messages:read", "Read channel messages")
                "/api/connector-permissions" -> {
                    check(request.method == "GET")
                    val slug = checkNotNull(url.queryParameter("connectorSlug"))
                    val grants =
                        if (slug == "slack")
                            """[{"permission":"messages:read","action":"allow","expiresAt":null}]"""
                        else "[]"
                    jsonResponse(
                        """{"target":{"kind":"builtin","connectorSlug":"$slug"},"grants":$grants}""",
                    )
                }
                else -> null
            }
        }
    }

    private fun permissions(slug: String, label: String, name: String, description: String) =
        jsonResponse(
            """{"permissions":{"connectorSlug":"$slug","label":"$label","icon":{"url":"https://example.test/icon.png","invertInDarkMode":false},"permissionCount":1,"permissions":[{"name":"$name","description":"$description"}],"categories":null,"defaultPolicy":{"permissionDefault":"ask","unknownPolicy":"ask"}}}""",
        )

    private fun text(id: Int) = text(app.getString(id))

    private fun text(value: String) = navigation.await(By.pkg(app.packageName).text(value))

    private fun action(id: Int) =
        navigation.await(
            By.pkg(app.packageName)
                .clickable(true)
                .enabled(true)
                .hasDescendant(By.text(app.getString(id))),
        )

    private fun displayOverride(key: String): String? =
        device
            .executeShellCommand("wm $key")
            .lineSequence()
            .firstOrNull { it.startsWith("Override $key:") }
            ?.substringAfter(':')
            ?.trim()
}
