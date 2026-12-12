package ai.okou.android.chat

import ai.okou.android.ChatListApiFixture
import ai.okou.android.OkouTheme
import ai.okou.android.RecoveryApiFixture
import ai.okou.android.TestChatComposerService
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.SendRequestVariant1
import ai.okou.android.api.generated.UserPreferencesColorTheme
import ai.okou.android.jsonResponse
import ai.okou.android.resolvePalette
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class, qualifiers = "en-rUS-w412dp-h892dp")
class WorkspaceConversationActionCardTest {
    private val animationScale = mutableFloatStateOf(1f)
    private val motion =
        object : MotionDurationScale {
            override val scaleFactor: Float
                get() = animationScale.floatValue
        }
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>(ComposeUiTestConfig(motion))

    private val threadId = "10000000-0000-7000-8000-000000000001"
    private val otherThreadId = "10000000-0000-7000-8000-000000000002"
    private val authorizationId = "11111111-1111-4111-8111-111111111111"
    private val browserToken = "vm0_browser_authorization_request_${"A".repeat(43)}"
    private val otherToken = "vm0_browser_authorization_request_${"B".repeat(43)}"
    private val accountId = "22222222-2222-4222-8222-222222222222"
    private val resetKey = "33333333-3333-4333-8333-333333333333"
    private val identity = "codex-team-account@example.test"
    private val resetLink = "/subscriptions/$accountId/reset?idempotencyKey=$resetKey"

    @Test
    fun browserReadsBackAmbiguousApprovalAndAutomaticallyResendsTheOriginalContinuation() {
        ChatListApiFixture().use { fixture ->
            val approvals = AtomicInteger()
            val approved = AtomicBoolean()
            val recorded = AtomicBoolean()
            val sends = CopyOnWriteArrayList<SendRequestVariant1>()
            fixture.commandResponse = { request ->
                when {
                    request.path == "/api/browser/authorization-requests/$browserToken" ->
                        browserRequest(threadId, approved.get())
                    request.path == "/api/browser/authorization-requests/$browserToken/apply" -> {
                        assertEquals("POST", request.method)
                        assertEquals("{}", request.body.readUtf8())
                        approvals.incrementAndGet()
                        approved.set(true)
                        MockResponse().setResponseCode(503)
                    }
                    else -> null
                }
            }
            val composer =
                object : ChatComposerService by TestChatComposerService() {
                    override suspend fun observeInput(threadId: String, eventId: String) =
                        InputObservation(
                            threadId,
                            eventId,
                            if (recorded.get()) TextDisposition.Consumed else null,
                        )

                    override suspend fun sendInput(request: SendRequestVariant1): Nothing {
                        sends += request
                        if (sends.size == 2) recorded.set(true)
                        throw ApiFailure.Http(503, null, null, retryAfterSeconds = 0)
                    }
                }
            val link =
                "/browser/authorize/$browserToken?threadId=$threadId&callbackPrompt=Continue+the+task"
            render(fixture, "[Enable browser]($link)", composer)
            tap("Allow Cloud Browser")
            waitFor("Follow-up sent")

            assertEquals(1, approvals.get())
            assertEquals(listOf(authorizationId, authorizationId), sends.map { it.clientEventId })
            assertEquals(
                listOf(authorizationId, authorizationId),
                sends.map { it.chatThreadSortEventId },
            )
            assertTrue(sends.all { it.threadId == threadId && it.prompt == "Continue the task" })
            compose.onNodeWithText("Allow Cloud Browser").assertDoesNotExist()
        }
    }

    @Test
    fun browserChecksTheAuthoritativeChatAndCancellationDoesNotSubmit() {
        ChatListApiFixture().use { fixture ->
            val writes = AtomicInteger()
            fixture.commandResponse = { request ->
                when {
                    request.method == "POST" &&
                        request.path?.startsWith("/api/browser/") == true -> {
                        writes.incrementAndGet()
                        MockResponse().setResponseCode(500)
                    }
                    request.path == "/api/browser/authorization-requests/$browserToken" ->
                        browserRequest(threadId, false)
                    request.path == "/api/browser/authorization-requests/$otherToken" ->
                        browserRequest(otherThreadId, false)
                    else -> null
                }
            }
            render(fixture, "/browser/authorize/$browserToken\n\n/browser/authorize/$otherToken")
            waitFor("Action unavailable")
            tap("Cancel")
            waitFor("Request canceled")
            compose.onNodeWithText("Allow Cloud Browser").assertDoesNotExist()
            assertEquals(0, writes.get())
        }
    }

    @Test
    fun unresolvedBrowserApprovalOffersStatusCheckAndContinuesOnResync() {
        ChatListApiFixture().use { fixture ->
            val writes = AtomicInteger()
            val failedReads = AtomicInteger()
            val authorizedReadAvailable = AtomicBoolean(false)
            val releaseFailedRefresh = CountDownLatch(1)
            val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
            val sent = CopyOnWriteArrayList<String?>()
            fixture.commandResponse = { request ->
                when (request.path) {
                    "/api/browser/authorization-requests/$browserToken" ->
                        if (writes.get() > 0 && !authorizedReadAvailable.get()) {
                            if (failedReads.incrementAndGet() > 1)
                                check(releaseFailedRefresh.await(10, TimeUnit.SECONDS))
                            MockResponse().setResponseCode(400)
                        } else browserRequest(threadId, writes.get() > 0)
                    "/api/browser/authorization-requests/$browserToken/apply" -> {
                        writes.incrementAndGet()
                        MockResponse().setResponseCode(503)
                    }
                    else -> null
                }
            }
            val composer =
                object : ChatComposerService by TestChatComposerService() {
                    override suspend fun observeInput(threadId: String, eventId: String) =
                        InputObservation(threadId, eventId, null)

                    override suspend fun sendInput(request: SendRequestVariant1): AcceptedInput {
                        sent += request.clientEventId
                        return AcceptedInput(threadId)
                    }
                }
            val link =
                "/browser/authorize/$browserToken?threadId=$threadId&callbackPrompt=Continue+the+task"
            try {
                render(fixture, "[Enable browser]($link)", composer, invalidations = changes)
                tap("Allow Cloud Browser")
                waitFor("Cloud Browser access is unconfirmed.")
                val colors = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = false)
                assertStatusColor("Cloud Browser access is unconfirmed.", colors.onSurfaceVariant)
                compose.onNodeWithText("Allow Cloud Browser").assertDoesNotExist()

                tap("Check status")
                waitFor("Checking Cloud Browser access…")
                compose.onNodeWithText("Check status").assertIsNotEnabled()
                releaseFailedRefresh.countDown()
                waitFor("Cloud Browser access is unconfirmed.")
                compose.onNodeWithText("Allow Cloud Browser").assertDoesNotExist()

                authorizedReadAvailable.set(true)
                compose.runOnIdle { check(changes.tryEmit(ChatChanges(resync = true))) }
                waitFor("Follow-up sent")
                assertEquals(1, writes.get())
                assertEquals(listOf(authorizationId), sent.toList())
            } finally {
                releaseFailedRefresh.countDown()
            }
        }
    }

    @Test
    fun failedBrowserReadRecoversOnForegroundAndReusesAllowForAFailedSubmission() {
        ChatListApiFixture().use { fixture ->
            val reads = AtomicInteger()
            val writes = AtomicInteger()
            val approved = AtomicBoolean()
            val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
            fixture.commandResponse = { request ->
                when (request.path) {
                    "/api/browser/authorization-requests/$browserToken" ->
                        if (reads.incrementAndGet() == 1) MockResponse().setResponseCode(400)
                        else browserRequest(threadId, approved.get())
                    "/api/browser/authorization-requests/$browserToken/apply" -> {
                        writes.incrementAndGet()
                        MockResponse().setResponseCode(400)
                    }
                    else -> null
                }
            }
            render(fixture, "/browser/authorize/$browserToken", invalidations = changes)
            waitFor("Couldn’t check this Cloud Browser request.")
            val colors = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = false)
            assertStatusColor("Couldn’t check this Cloud Browser request.", colors.onSurfaceVariant)
            compose.onNodeWithText("Try again").assertDoesNotExist()
            val scenario = compose.activityRule.scenario
            scenario.moveToState(Lifecycle.State.STARTED)
            scenario.moveToState(Lifecycle.State.RESUMED)
            tap("Allow Cloud Browser")
            waitFor("Cloud Browser access is unconfirmed.")
            assertStatusColor("Cloud Browser access is unconfirmed.", colors.error)
            compose.onNodeWithText("Allow Cloud Browser").assertIsEnabled()

            compose.runOnIdle {
                approved.set(true)
                check(changes.tryEmit(ChatChanges(resync = true)))
            }
            waitFor("Cloud Browser access allowed")
            compose.onNodeWithText("Allow Cloud Browser").assertDoesNotExist()
            assertEquals(1, writes.get())
        }
    }

    @Test
    fun browserResyncRecoversAnUnreadRequestAndOffersOnlyContinueAfterExternalApproval() {
        ChatListApiFixture().use { fixture ->
            val readable = AtomicBoolean()
            val approved = AtomicBoolean()
            val writes = AtomicInteger()
            val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
            val sent = CopyOnWriteArrayList<String?>()
            fixture.commandResponse = { request ->
                when (request.path) {
                    "/api/browser/authorization-requests/$browserToken" ->
                        if (readable.get()) browserRequest(threadId, approved.get())
                        else MockResponse().setResponseCode(400)
                    "/api/browser/authorization-requests/$browserToken/apply" -> {
                        writes.incrementAndGet()
                        MockResponse().setResponseCode(400)
                    }
                    else -> null
                }
            }
            val composer =
                object : ChatComposerService by TestChatComposerService() {
                    override suspend fun observeInput(threadId: String, eventId: String) =
                        InputObservation(threadId, eventId, null)

                    override suspend fun sendInput(request: SendRequestVariant1): AcceptedInput {
                        sent += request.clientEventId
                        return AcceptedInput(threadId)
                    }
                }
            val link =
                "/browser/authorize/$browserToken?threadId=$threadId&callbackPrompt=Continue+the+task"
            render(fixture, "[Enable browser]($link)", composer, invalidations = changes)
            waitFor("Couldn’t check this Cloud Browser request.")

            compose.runOnIdle {
                readable.set(true)
                check(changes.tryEmit(ChatChanges(resync = true)))
            }
            waitFor("Allow Cloud Browser")
            compose.onNodeWithText("Cancel").assertIsEnabled()

            compose.runOnIdle {
                approved.set(true)
                check(changes.tryEmit(ChatChanges(resync = true)))
            }
            waitFor("Cloud Browser access allowed")
            compose.onNodeWithText("Cancel").assertDoesNotExist()
            assertTrue(sent.isEmpty())
            tap("Continue")
            waitFor("Follow-up sent")
            assertEquals(listOf(authorizationId), sent.toList())
            assertEquals(0, writes.get())
        }
    }

    @Test
    fun browserResyncReconcilesAnUnconfirmedFollowupUsingTheOriginalReceipt() {
        ChatListApiFixture().use { fixture ->
            val approvalWrites = AtomicInteger()
            val recorded = AtomicBoolean()
            val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
            val sent = CopyOnWriteArrayList<String?>()
            fixture.commandResponse = { request ->
                when (request.path) {
                    "/api/browser/authorization-requests/$browserToken" ->
                        browserRequest(threadId, approvalWrites.get() > 0)
                    "/api/browser/authorization-requests/$browserToken/apply" -> {
                        approvalWrites.incrementAndGet()
                        jsonResponse("""{"ok":true,"cloudBrowserEnabled":true}""")
                    }
                    else -> null
                }
            }
            val composer =
                object : ChatComposerService by TestChatComposerService() {
                    override suspend fun observeInput(threadId: String, eventId: String) =
                        InputObservation(
                            threadId,
                            eventId,
                            if (recorded.get()) TextDisposition.Consumed else null,
                        )

                    override suspend fun sendInput(request: SendRequestVariant1): Nothing {
                        sent += request.clientEventId
                        // A conflicting send needs receipt reconciliation before retry.
                        throw ApiFailure.Http(409, null, null, retryAfterSeconds = null)
                    }
                }
            val link =
                "/browser/authorize/$browserToken?threadId=$threadId&callbackPrompt=Continue+the+task"
            render(fixture, "[Enable browser]($link)", composer, invalidations = changes)
            tap("Allow Cloud Browser")
            waitFor("Access allowed. Couldn’t confirm the follow-up.")

            compose.runOnIdle {
                recorded.set(true)
                check(changes.tryEmit(ChatChanges(resync = true)))
            }
            waitFor("Follow-up sent")
            assertEquals(1, approvalWrites.get())
            assertEquals(listOf(authorizationId), sent.toList())
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun firstSpendReadShowsADelayedStaticSkeletonUntilApprovalArrives() {
        ChatListApiFixture().use { fixture ->
            val url = "https://app.link.com/activity/approve/example?signature=a%2Bb_%2f"
            val approve = CountDownLatch(1)
            fixture.commandResponse = { request ->
                if (request.path == "/api/wallet/spend/status") {
                    check(approve.await(10, TimeUnit.SECONDS))
                    jsonResponse("""{"status":"approved"}""")
                } else null
            }
            val skeleton = compose.onNodeWithTag("conversation_handoff_skeleton")
            val fill =
                resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = true).surfaceContainerHigh
            fun skeletonFill() =
                skeleton.captureToImage().toPixelMap().let { it[it.width / 2, it.height / 2] }

            compose.mainClock.autoAdvance = false
            try {
                render(fixture, "[Review purchase]($url)", fontScale = 2f, dark = true)
                compose.mainClock.advanceTimeBy(224)
                compose.onNodeWithText("Review purchase").assertIsDisplayed()
                compose.onNodeWithText("Checking request…").assertDoesNotExist()
                skeleton.assertDoesNotExist()

                compose.mainClock.advanceTimeBy(64)
                skeleton.assertContentDescriptionEquals("Checking request…").assertIsDisplayed()
                assertEquals(fill, skeletonFill())
                compose.mainClock.advanceTimeBy(800)
                assertEquals(fill, skeletonFill())

                compose.runOnIdle { animationScale.floatValue = 0f }
                compose.mainClock.advanceTimeBy(800)
                assertEquals(fill, skeletonFill())
            } finally {
                approve.countDown()
                compose.mainClock.autoAdvance = true
            }
            waitFor("Approved. Waiting to continue.")
            skeleton.assertDoesNotExist()
        }
    }

    @Test
    fun hostedVerificationOpensTheOriginalSignedUrlInACustomTab() {
        ChatListApiFixture().use { fixture ->
            val url = "https://HOOKS.stripe.com/3d_secure_2/hosted/example?signature=a%2Bb_%2f"
            render(fixture, "[Verify purchase]($url)")
            tap("Open Link")
            val intent = checkNotNull(shadowOf(compose.activity).nextStartedActivity)
            assertEquals(Intent.ACTION_VIEW, intent.action)
            assertEquals(url, intent.dataString)
            assertTrue(intent.hasExtra(CustomTabsIntent.EXTRA_SESSION))
        }
    }

    @Test
    fun walletConsentCanOpenInLinkAfterStatusRetriesAreExhausted() {
        ChatListApiFixture().use { fixture ->
            val url = "https://login.link.com/auth?scope=userinfo%3Aread&state=${"a".repeat(43)}"
            val reads = AtomicInteger()
            fixture.commandResponse = { request ->
                if (request.path == "/api/wallet/connect/status") {
                    reads.incrementAndGet()
                    MockResponse().setResponseCode(503).setHeader("Retry-After", "0")
                } else null
            }
            render(fixture, "[Authorize Link Wallet]($url)")
            waitFor("Couldn’t check authorization.")
            val colors = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = false)
            assertStatusColor("Couldn’t check authorization.", colors.onSurfaceVariant)
            assertEquals(3, reads.get())
            compose.onNodeWithText("Continue").assertDoesNotExist()
            tap("Open Link")
            val intent = checkNotNull(shadowOf(compose.activity).nextStartedActivity)
            assertEquals(Intent.ACTION_VIEW, intent.action)
            assertEquals(url, intent.dataString)
            assertTrue(intent.hasExtra(CustomTabsIntent.EXTRA_SESSION))
        }
    }

    @Test
    fun walletConsentShowsConfirmedProviderFailureInErrorColor() {
        ChatListApiFixture().use { fixture ->
            val url = "https://login.link.com/auth?scope=userinfo%3Aread&state=${"a".repeat(43)}"
            fixture.commandResponse = { request ->
                if (request.path == "/api/wallet/connect/status") {
                    jsonResponse("""{"status":"failed"}""")
                } else null
            }
            render(fixture, "[Authorize Link Wallet]($url)", dark = true)
            waitFor("Authorization not completed")
            val colors = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = true)
            assertStatusColor("Authorization not completed", colors.error)
        }
    }

    @Test
    fun walletConsentKeepsContinueAfterAnUnconfirmedSendAndDoesNotSendOnResume() {
        ChatListApiFixture().use { fixture ->
            val url = "https://login.link.com/auth?scope=userinfo%3Aread&state=${"a".repeat(43)}"
            val colors = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = false)
            val releaseVerification = CountDownLatch(1)
            val releaseSend = CompletableDeferred<Unit>()
            val reads = AtomicInteger()
            val composer =
                object : ChatComposerService by TestChatComposerService() {
                    val sent = mutableListOf<String?>()

                    override suspend fun observeInput(threadId: String, eventId: String) =
                        InputObservation(threadId, eventId, null)

                    override suspend fun sendInput(request: SendRequestVariant1): Nothing {
                        sent += request.clientEventId
                        releaseSend.await()
                        throw ApiFailure.Http(503, null, null, retryAfterSeconds = 0)
                    }
                }
            fixture.commandResponse = { request ->
                if (request.path == "/api/wallet/connect/status") {
                    if (reads.incrementAndGet() == 2)
                        check(releaseVerification.await(10, TimeUnit.SECONDS))
                    jsonResponse("""{"status":"authorized","authorizationId":"$authorizationId"}""")
                } else null
            }
            fun assertChecking() {
                assertStatusColor("Checking request…", colors.onSurfaceVariant)
                compose.onNodeWithText("Continue").assertIsNotEnabled()
                compose.onNodeWithTag("conversation_handoff_skeleton").assertDoesNotExist()
            }
            try {
                render(fixture, "[Authorize Link Wallet]($url)", composer)
                waitFor("Authorized")
                tap("Continue")
                compose.waitUntil(10_000) { reads.get() == 2 }
                assertChecking()

                releaseVerification.countDown()
                compose.waitUntil(timeoutMillis = 10_000) {
                    compose.runOnIdle { composer.sent.isNotEmpty() }
                }
                assertChecking()
            } finally {
                releaseVerification.countDown()
                releaseSend.complete(Unit)
            }
            val unconfirmed = "Access allowed. Couldn’t confirm the follow-up."
            waitFor(unconfirmed)
            assertStatusColor(unconfirmed, colors.onSurfaceVariant)
            compose.onNodeWithText("Continue").assertIsEnabled()
            val beforeResume = reads.get()
            val scenario = compose.activityRule.scenario
            scenario.moveToState(Lifecycle.State.STARTED)
            scenario.moveToState(Lifecycle.State.RESUMED)
            compose.waitUntil(timeoutMillis = 10_000) { reads.get() > beforeResume }
            waitFor(unconfirmed)
            compose.onNodeWithText("Continue").assertIsEnabled()
            assertEquals(listOf(authorizationId), composer.sent)
        }
    }

    @Test
    fun spendApprovalCanOpenInLinkWhenTheChatHasNoStatus() {
        ChatListApiFixture().use { fixture ->
            val url = "https://app.link.com/activity/approve/example?signature=a%2Bb_%2f"
            val reads = AtomicInteger()
            val releaseRefresh = CountDownLatch(1)
            fixture.commandResponse = { request ->
                if (request.path != "/api/wallet/spend/status") null
                else if (reads.incrementAndGet() == 1) jsonResponse("""{"status":"unavailable"}""")
                else {
                    check(releaseRefresh.await(5, TimeUnit.SECONDS))
                    jsonResponse("""{"status":"approved"}""")
                }
            }
            try {
                render(fixture, "[Review purchase]($url)")
                waitFor("Couldn’t check authorization.")
                tap("Open Link")
                val intent = checkNotNull(shadowOf(compose.activity).nextStartedActivity)
                assertEquals(Intent.ACTION_VIEW, intent.action)
                assertEquals(url, intent.dataString)
                assertTrue(intent.hasExtra(CustomTabsIntent.EXTRA_SESSION))

                val scenario = compose.activityRule.scenario
                scenario.moveToState(Lifecycle.State.STARTED)
                scenario.moveToState(Lifecycle.State.RESUMED)
                waitFor("Checking request…")
                compose.onNodeWithText("Open Link").assertIsNotEnabled()
                compose.onNodeWithText("Couldn’t check authorization.").assertDoesNotExist()
                releaseRefresh.countDown()
                waitFor("Approved. Waiting to continue.")
            } finally {
                releaseRefresh.countDown()
            }
        }
    }

    @Test
    fun narrowLargeTextResetConfirmsTheExactAccountAndRechecksWithTheOriginalKey() {
        ChatListApiFixture().use { fixture ->
            val writes = CopyOnWriteArrayList<Pair<String, String>>()
            val credits = AtomicInteger(1)
            val releaseRetry = CountDownLatch(1)
            fixture.commandResponse = { request ->
                when (val path = request.path) {
                    "/api/me/subscriptions/$accountId" -> subscriptionResponse(credits.get())
                    "/api/me/model-provider-accounts/$accountId/subscription-reset" -> {
                        assertEquals("POST", request.method)
                        val key =
                            Json.parseToJsonElement(request.body.readUtf8())
                                .jsonObject
                                .getValue("idempotencyKey")
                                .jsonPrimitive
                                .content
                        writes += path to key
                        credits.set(0)
                        if (writes.size == 1) MockResponse().setResponseCode(503)
                        else {
                            check(releaseRetry.await(5, TimeUnit.SECONDS))
                            jsonResponse("""{"outcome":"alreadyRedeemed"}""")
                        }
                    }
                    else -> null
                }
            }
            render(fixture, "[Reset usage]($resetLink)", fontScale = 2f)
            waitFor(identity)
            compose.onNodeWithText("Weekly quota").performScrollTo().assertIsDisplayed()
            val reset = hasText("Reset usage") and hasClickAction()
            compose.onNode(reset).performScrollTo().assertIsDisplayed()
            val bounds = compose.onNode(reset).getUnclippedBoundsInRoot()
            assertTrue(bounds.right <= 320.dp && bounds.bottom - bounds.top >= 48.dp)
            tap("Reset usage")
            waitFor("This uses one reset credit for $identity.")
            tap("Cancel", fromDialog = true)
            assertTrue(writes.isEmpty())
            tap("Reset usage")
            tap("Reset usage", fromDialog = true)
            waitFor("The original reset is still unconfirmed.")
            val colors = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = false)
            assertStatusColor("The original reset is still unconfirmed.", colors.onSurfaceVariant)
            compose.onNodeWithText(identity).performScrollTo().assertIsDisplayed()
            try {
                tap("Check original reset")
                compose.waitUntil(5_000) { writes.size == 2 }
                compose.onNodeWithText(identity).performScrollTo().assertIsDisplayed()
            } finally {
                releaseRetry.countDown()
            }
            waitFor("This reset request has already been redeemed.")
            waitFor("0")
            compose.onNodeWithText(identity).performScrollTo().assertIsDisplayed()
            assertEquals(
                List(2) {
                    "/api/me/model-provider-accounts/$accountId/subscription-reset" to resetKey
                },
                writes,
            )
        }
    }

    @Test
    fun resetKeepsAccountVisibleThroughReadFailureAndRecoversOnForeground() {
        ChatListApiFixture().use { fixture ->
            val reads = AtomicInteger()
            val releaseRefresh = CountDownLatch(1)
            val replacement = "updated@example.test"
            fixture.commandResponse = { request ->
                if (request.path != "/api/me/subscriptions/$accountId") null
                else {
                    when (reads.incrementAndGet()) {
                        1 -> subscriptionResponse(1)
                        2 -> {
                            check(releaseRefresh.await(10, TimeUnit.SECONDS))
                            MockResponse().setResponseCode(400)
                        }
                        else -> subscriptionResponse(1, replacement)
                    }
                }
            }
            try {
                render(fixture, "[Reset usage]($resetLink)")
                waitFor(identity)
                val account = compose.onNodeWithText(identity)
                val reset = compose.onNode(hasText("Reset usage") and hasClickAction())
                reset.assertIsEnabled()

                val scenario = compose.activityRule.scenario
                scenario.moveToState(Lifecycle.State.STARTED)
                scenario.moveToState(Lifecycle.State.RESUMED)
                compose.waitUntil(5_000) { reads.get() == 2 }
                account.assertIsDisplayed()
                reset.assertIsNotEnabled()

                releaseRefresh.countDown()
                waitFor("Recovery options are unavailable.")
                account.assertIsDisplayed()
                reset.assertIsNotEnabled()
                compose.onNodeWithText("Try again").assertDoesNotExist()
                scenario.moveToState(Lifecycle.State.STARTED)
                scenario.moveToState(Lifecycle.State.RESUMED)
                waitFor(replacement)
                account.assertDoesNotExist()
                reset.assertIsEnabled()
            } finally {
                releaseRefresh.countDown()
            }
        }
    }

    @Test
    fun resetAsksForConfirmationAgainWhenTheLiveAccountLabelChanges() {
        ChatListApiFixture().use { fixture ->
            val email = AtomicReference(identity)
            val writes = AtomicInteger()
            val reads = AtomicInteger()
            val preflightStarted = CountDownLatch(1)
            val releasePreflight = CountDownLatch(1)
            val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
            fixture.commandResponse = { request ->
                when (request.path) {
                    "/api/me/subscriptions/$accountId" -> {
                        val response =
                            subscriptionResponse(if (writes.get() == 0) 1 else 0, email.get())
                        if (reads.incrementAndGet() == 2) {
                            preflightStarted.countDown()
                            check(releasePreflight.await(5, TimeUnit.SECONDS))
                        }
                        response
                    }
                    "/api/me/model-provider-accounts/$accountId/subscription-reset" -> {
                        writes.incrementAndGet()
                        jsonResponse("""{"outcome":"reset"}""")
                    }
                    else -> null
                }
            }
            render(fixture, "[Reset usage]($resetLink)", resetInvalidations = changes)
            tap("Reset usage")
            waitFor("This uses one reset credit for $identity.")
            val replacement = "newest@example.test"
            email.set("updated@example.test")
            try {
                tap("Reset usage", fromDialog = true)
                assertTrue(preflightStarted.await(5, TimeUnit.SECONDS))
                compose.onNodeWithText(identity).assertIsDisplayed()
                compose.runOnIdle {
                    email.set(replacement)
                    check(changes.tryEmit(Unit))
                }
            } finally {
                releasePreflight.countDown()
            }
            waitFor(replacement)
            assertEquals(0, writes.get())

            tap("Reset usage")
            waitFor("This uses one reset credit for $replacement.")
            compose
                .onNode(hasText("Reset usage") and hasClickAction() and hasAnyAncestor(isDialog()))
                .assertIsEnabled()
                .performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
            waitFor("Codex usage reset")
            waitFor("0")
            compose.onNodeWithText(replacement).assertIsDisplayed()
            assertEquals(1, writes.get())
        }
    }

    private fun assertStatusColor(text: String, expected: Color) {
        compose.onNodeWithText(text, useUnmergedTree = true).assertTextColor(expected)
    }

    private fun render(
        fixture: ChatListApiFixture,
        markdown: String,
        composer: ChatComposerService = TestChatComposerService(),
        fontScale: Float = 1f,
        resetInvalidations: Flow<Unit> = emptyFlow(),
        invalidations: Flow<ChatChanges> = emptyFlow(),
        dark: Boolean = false,
    ) {
        compose.setContent {
            val model = viewModel {
                WorkspaceConversationActionModel(
                    fixture.service.conversationActions,
                    composer,
                    {},
                    {},
                    invalidations = invalidations,
                    resetInvalidations = resetInvalidations,
                )
            }
            CompositionLocalProvider(
                LocalWorkspaceConversationActions provides model,
                LocalDensity provides Density(1f, fontScale),
            ) {
                OkouTheme(dark = dark) {
                    Column(Modifier.width(320.dp).verticalScroll(rememberScrollState())) {
                        HistoryMarkdown(
                            source = markdown,
                            style = MaterialTheme.typography.bodyLarge,
                            artifacts = null,
                            messageId = "assistant-message",
                            artifactTurnKey = "assistant-message",
                            actionContext = ConversationActionContext(threadId),
                        )
                    }
                }
            }
        }
    }

    @Test
    fun visibleResetRefreshesCreditsWhenAnotherClientUsesTheAccount() {
        ChatListApiFixture().use { fixture ->
            val credits = AtomicInteger(1)
            val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
            fixture.commandResponse = { request ->
                if (request.path == "/api/me/subscriptions/$accountId")
                    subscriptionResponse(credits.get())
                else null
            }
            render(fixture, "[Reset usage]($resetLink)", resetInvalidations = changes)
            val reset = hasText("Reset usage") and hasClickAction()
            compose.waitUntilAtLeastOneExists(reset, 5_000)
            compose.runOnIdle {
                credits.set(0)
                check(changes.tryEmit(Unit))
            }
            waitFor("There are no reset credits available.")
            compose.onNode(reset).assertDoesNotExist()
        }
    }

    @Test
    fun completedResetRefreshesQuotaAndCreditsWithoutLosingTheOutcome() {
        ChatListApiFixture().use { fixture ->
            val writes = AtomicInteger()
            val credits = AtomicInteger(1)
            val remaining = AtomicInteger(62)
            val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
            fixture.commandResponse = { request ->
                when (request.path) {
                    "/api/me/subscriptions/$accountId" ->
                        subscriptionResponse(credits.get(), weeklyRemaining = remaining.get())
                    "/api/me/model-provider-accounts/$accountId/subscription-reset" -> {
                        writes.incrementAndGet()
                        credits.set(0)
                        remaining.set(100)
                        jsonResponse("""{"outcome":"reset"}""")
                    }
                    else -> null
                }
            }
            render(fixture, "[Reset usage]($resetLink)", resetInvalidations = changes)
            tap("Reset usage")
            tap("Reset usage", fromDialog = true)
            waitFor("Codex usage reset")
            waitFor("100%")
            waitFor("0")
            compose.runOnIdle {
                credits.set(2)
                remaining.set(97)
                check(changes.tryEmit(Unit))
            }
            waitFor("97%")
            waitFor("2")
            compose.onNodeWithText("Codex usage reset").assertIsDisplayed()
            compose.onNode(hasText("Reset usage") and hasClickAction()).assertDoesNotExist()
            assertEquals(1, writes.get())
        }
    }

    @Test
    fun nonCodexResetLinkShowsUnsupportedEvenWhenTheAccountReportsCredits() {
        ChatListApiFixture().use { fixture ->
            fixture.commandResponse = { request ->
                if (request.path == "/api/me/subscriptions/$accountId")
                    subscriptionResponse(
                        1,
                        type = "claude-code-oauth-token",
                        framework = "claude-code",
                    )
                else null
            }
            render(fixture, "[Reset usage]($resetLink)")
            waitFor("Usage resets are unavailable for this account.")
            compose.onNodeWithText("Action unavailable").assertDoesNotExist()
            compose.onNode(hasText("Reset usage") and hasClickAction()).assertDoesNotExist()
        }
    }

    @Test
    fun visiblePlanShowsDisplayNamesAndRefreshesOnBillingChangeAndResync() {
        ChatListApiFixture().use { fixture ->
            val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
            val tier = AtomicReference<String?>("limited-free-1")
            fixture.commandResponse = { request ->
                if (request.path != "/api/billing/status") null
                else {
                    tier.get()?.let { value ->
                        jsonResponse(
                            RecoveryApiFixture.billing.replace(
                                "\"tier\":\"free\"",
                                "\"tier\":\"$value\"",
                            ),
                        )
                    } ?: MockResponse().setResponseCode(400)
                }
            }
            render(
                fixture,
                "[Upgrade](/?settings=billing&billingView=plans)",
                invalidations = changes,
            )
            waitFor("Current plan: Free")
            compose.onNodeWithText("Action unavailable").assertIsDisplayed()
            compose.onNodeWithText("Compare plans").assertDoesNotExist()

            compose.runOnIdle {
                tier.set("pro")
                check(changes.tryEmit(ChatChanges(billing = true)))
            }
            waitFor("Current plan: Pro")
            compose.onNodeWithText("Compare plans").assertIsEnabled()

            compose.runOnIdle {
                tier.set("team")
                check(changes.tryEmit(ChatChanges(resync = true)))
            }
            waitFor("Current plan: Team")
            compose.onNodeWithText("Compare plans").assertIsEnabled()

            compose.runOnIdle {
                tier.set(null)
                check(changes.tryEmit(ChatChanges(billing = true)))
            }
            waitFor("Couldn’t check the workspace plan.")
            compose.onNodeWithText("Current plan: Team").assertIsDisplayed()
        }
    }

    private fun waitFor(value: String) = compose.waitUntilAtLeastOneExists(hasText(value), 10_000)

    private fun tap(value: String, fromDialog: Boolean = false) {
        val button =
            hasText(value) and
                hasClickAction() and
                if (fromDialog) hasAnyAncestor(isDialog()) else !hasAnyAncestor(isDialog())
        compose.waitUntilAtLeastOneExists(button, 10_000)
        compose.onNode(button).performClick()
    }

    private fun browserRequest(chatId: String, approved: Boolean): MockResponse {
        val completion = if (approved) "\"2026-12-08T00:00:00Z\"" else "null"
        return jsonResponse(
            """{"id":"$authorizationId","chatThreadId":"$chatId","expiresAt":"2026-12-08T01:00:00Z","completedAt":$completion,"cloudBrowserEnabled":$approved}""",
        )
    }

    private fun subscriptionResponse(
        credits: Int,
        email: String = identity,
        type: String = "codex-oauth-token",
        framework: String = "codex",
        weeklyRemaining: Int = 62,
    ): MockResponse =
        jsonResponse(
            """{"id":"$accountId","type":"$type","framework":"$framework","accountEmail":"$email","createdAt":"2026-12-07T00:00:00Z","updatedAt":"2026-12-07T00:00:00Z","needsReconnect":false,"lastRefreshErrorCode":null,"subscriptionResetSupported":true,"subscriptionResetCredits":$credits,"subscriptionUsage":{"weekly":{"remainingPercent":$weeklyRemaining,"usedPercent":${100 - weeklyRemaining},"resetAt":null,"windowSeconds":604800},"fiveHour":{"remainingPercent":40,"usedPercent":60,"resetAt":null,"windowSeconds":18000}}}""",
        )
}
