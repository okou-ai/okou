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
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.takeScreenshot
import androidx.test.core.graphics.writeToTestStorage
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test
    fun showsCurrentPlan() {
        withChat(
            "billing",
            "[Review your workspace plan](/?settings=billing&billingView=plans)",
            prepare = { fixture ->
                fixture.commandResponse = { request ->
                    if (request.path == "/api/billing/status")
                        jsonResponse(
                            """{"tier":"free","status":"active","canBuyConcurrency":false,"concurrencyPurchaseReviewAvailable":false,"canBuyCredits":false,"showUsagePack":false,"autoRechargeAllowed":false,"restrictedBuiltInModels":true,"workflowWebhookAutomationAllowed":false,"credits":0,"onboardingPaymentPending":false,"subscriptionStatus":null,"currentPeriodEnd":null,"cancelAtPeriodEnd":false,"scheduledChange":null,"canRestorePlan":false,"hasSubscription":false,"autoRecharge":{"enabled":false,"threshold":null,"amount":null},"creditExpiry":{"expiringNextCycle":0,"nextExpiryDate":null},"creditBreakdown":[],"creditGrants":[],"concurrencyLimit":1,"concurrencySubscriptions":[]}""",
                        )
                    else null
                }
            },
        ) { ui, _ ->
            ui.text(ui.app.getString(R.string.handoff_plan_current, "Free"))
            ui.action(R.string.handoff_plan_compare)
            ScreenshotCapture.capture("workspace-plan.png")
        }
    }

    @Test
    fun returnsToVerifiedConsentAndContinuesWithTheAuthorizationId() {
        val authId = "10000000-0000-7000-8000-000000000011"
        val state = "a".repeat(43)
        val status = java.util.concurrent.atomic.AtomicBoolean(false)
        val sends = java.util.concurrent.CopyOnWriteArrayList<String>()
        val link = "https://login.link.com/auth?scope=userinfo%3Aread&state=$state"
        withChat(
            "wallet-consent",
            "[Authorize Link Wallet]($link)",
            prepare = { fixture ->
                fixture.commandResponse = { request ->
                    when (request.path) {
                        "/api/wallet/connect/status" -> {
                            val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
                            assertEquals(state, body.getValue("state").jsonPrimitive.content)
                            if (status.get())
                                jsonResponse(
                                    """{"status":"authorized","authorizationId":"$authId"}""",
                                )
                            else jsonResponse("""{"status":"pending"}""")
                        }
                        "/api/chat-threads/$CHAT_PERSONAL/inputs/$authId/status" ->
                            jsonResponse(
                                """{"threadId":"$CHAT_PERSONAL","eventId":"$authId","input":null,"replacement":null,"status":"unavailable","runId":null,"terminal":null}""",
                            )
                        "/api/chat/events" -> {
                            val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
                            assertEquals(
                                authId,
                                body.getValue("chatThreadSortEventId").jsonPrimitive.content,
                            )
                            sends += body.getValue("clientEventId").jsonPrimitive.content
                            jsonResponse("""{"threadId":"$CHAT_PERSONAL"}""").setResponseCode(201)
                        }
                        else -> null
                    }
                }
            },
        ) { ui, activity ->
            ui.text(R.string.handoff_wallet_connect_pending)
            ScreenshotCapture.capture("wallet-consent-pending.png")
            activity.moveToState(Lifecycle.State.STARTED)
            status.set(true)
            activity.moveToState(Lifecycle.State.RESUMED)
            ui.text(R.string.handoff_wallet_authorized)
            assertEquals(emptyList<String>(), sends.toList())
            ScreenshotCapture.capture("wallet-consent-authorized.png")
            ui.action(R.string.recovery_continue).click()
            ui.text(R.string.chat_remote_followup_sent)
            assertEquals(listOf(authId), sends.toList())
        }
    }

    @Test
    fun returnsToStoppedSpend() {
        val url = "https://app.link.com/activity/approve/example?signature=a%2Bb_"
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        withChat(
            "wallet-spend",
            "[Review purchase]($url)",
            prepare = { fixture ->
                fixture.commandResponse = { request ->
                    if (request.path == "/api/wallet/spend/status") {
                        val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
                        assertEquals(url, body.getValue("approvalUrl").jsonPrimitive.content)
                        assertEquals(CHAT_PERSONAL, body.getValue("threadId").jsonPrimitive.content)
                        if (cancelled.get()) jsonResponse("""{"status":"stopped"}""")
                        else jsonResponse("""{"status":"pending"}""")
                    } else null
                }
            },
        ) { ui, activity ->
            ui.text(R.string.handoff_wallet_spend_pending)
            ScreenshotCapture.capture("wallet-spend-pending.png")
            activity.moveToState(Lifecycle.State.STARTED)
            cancelled.set(true)
            activity.moveToState(Lifecycle.State.RESUMED)
            ui.text(R.string.handoff_wallet_stopped)
            ScreenshotCapture.capture("wallet-spend-stopped.png")
        }
    }

    private class NativeChat(val app: TestOkouApplication, val navigation: ScreenshotNavigation) {
        fun text(id: Int) = text(app.getString(id))

        fun text(value: String) = navigation.await(By.pkg(app.packageName).text(value))

        fun action(id: Int) =
            navigation.await(
                By.pkg(app.packageName)
                    .clickable(true)
                    .enabled(true)
                    .hasDescendant(By.text(app.getString(id))),
            )
    }

    private fun withChat(
        name: String,
        reply: String,
        prepare: (ChatListApiFixture) -> Unit,
        exercise: (NativeChat, ActivityScenario<MainActivity>) -> Unit,
    ) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val authentication = app.authentication as TestAuthentication
        val originalAuth = authentication.state.value
        val originalChats = app.chatService
        val originalComposer = app.composerService
        val originalPreferences = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val fixture = ChatListApiFixture()
        val device = UiDevice.getInstance(instrumentation)
        val ui = NativeChat(app, ScreenshotNavigation(instrumentation))
        val failures = mutableListOf<Throwable>()
        var activity: ActivityScenario<MainActivity>? = null
        try {
            fixture.historyReply = reply
            prepare(fixture)
            app.chatService = fixture.service
            app.composerService = fixture.service
            authentication.state.value = testAuthenticationState()
            activity = ActivityScenario.launch(MainActivity::class.java)
            device.awaitChatList(app)
            ui.text("Personal chat").click()
            exercise(ui, activity)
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
            for (cleanup in
                listOf<() -> Unit>(
                    { activity?.close() },
                    fixture::close,
                    cache::restore,
                    { app.restoreApiPreferences(originalPreferences) },
                    { app.chatService = originalChats },
                    { app.composerService = originalComposer },
                    { authentication.state.value = originalAuth },
                )) {
                runCatching(cleanup).exceptionOrNull()?.let(failures::add)
            }
        }
        MultipleFailureException.assertEmpty(failures)
    }
}
