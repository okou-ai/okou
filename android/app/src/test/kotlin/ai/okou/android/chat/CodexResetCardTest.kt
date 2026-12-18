package ai.okou.android.chat

import ai.okou.android.ChatListApiFixture
import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.jsonResponse
import ai.okou.android.resolvePalette
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.job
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class, qualifiers = "en-rUS-w412dp-h892dp")
class CodexResetCardTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val threadId = "10000000-0000-7000-8000-000000000001"
    private val accountId = "22222222-2222-4222-8222-222222222222"
    private val resetKey = "33333333-3333-4333-8333-333333333333"
    private val identity = "codex-team-account@example.test"
    private val resetLink = "/subscriptions/$accountId/reset?idempotencyKey=$resetKey"
    private val activeCardsJob = AtomicReference<Job?>(null)

    @Test
    fun narrowLargeTextResetConfirmsTheExactAccountAndRechecksWithTheOriginalKey() {
        withFixture { fixture ->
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
            val visible = mutableStateOf(true)
            render(
                fixture,
                "[Reset usage]($resetLink)",
                fontScale = 2f,
                showCard = { visible.value },
            )
            waitFor(identity)
            compose.onNodeWithText("Weekly quota").performScrollTo().assertIsDisplayed()
            val reset = hasText("Reset usage") and hasClickAction()
            compose.onNode(reset).performScrollTo().assertIsDisplayed()
            val bounds = compose.onNode(reset).getUnclippedBoundsInRoot()
            assertTrue(bounds.right <= 320.dp && bounds.bottom - bounds.top >= 48.dp)
            tap("Reset usage")
            waitFor("This uses one reset credit for $identity.")
            compose.runOnIdle { visible.value = false }
            compose.onNodeWithText(identity).assertDoesNotExist()
            compose.onNodeWithText("This uses one reset credit for $identity.").assertIsDisplayed()
            compose.runOnIdle { visible.value = true }
            tap("Cancel", fromDialog = true)
            assertTrue(writes.isEmpty())
            compose.waitUntilAtLeastOneExists(reset and isEnabled(), 10_000)
            compose.onNode(reset).performScrollTo()
            tap("Reset usage")
            tap("Reset usage", fromDialog = true)
            waitFor("The original reset is still unconfirmed.")
            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
            assertStatusColor("The original reset is still unconfirmed.", colors.onSurfaceVariant)
            compose.onNodeWithText(identity).performScrollTo().assertIsDisplayed()
            try {
                tap("Check original reset")
                compose.waitUntil(5_000) { writes.size == 2 }
                waitFor("Checking the original request…")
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
        withFixture { fixture ->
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
                val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
                assertStatusColor("Weekly quota", colors.onSurface)
                val weeklyLabelBounds =
                    compose
                        .onNodeWithText("Weekly quota", useUnmergedTree = true)
                        .getUnclippedBoundsInRoot()
                val weeklyValueBounds =
                    compose.onNodeWithText("62%", useUnmergedTree = true).getUnclippedBoundsInRoot()
                assertTrue(weeklyValueBounds.left >= weeklyLabelBounds.right)

                val scenario = compose.activityRule.scenario
                scenario.moveToState(Lifecycle.State.STARTED)
                scenario.moveToState(Lifecycle.State.RESUMED)
                compose.waitUntil(5_000) { reads.get() == 2 }
                account.assertIsDisplayed()
                reset.assertIsNotEnabled()

                releaseRefresh.countDown()
                waitFor("Couldn’t check this request.")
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
        withFixture { fixture ->
            val email = AtomicReference(identity)
            val writes = AtomicInteger()
            val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
            fixture.commandResponse = { request ->
                when (request.path) {
                    "/api/me/subscriptions/$accountId" ->
                        subscriptionResponse(if (writes.get() == 0) 1 else 0, email.get())
                    "/api/me/model-provider-accounts/$accountId/subscription-reset" -> {
                        writes.incrementAndGet()
                        jsonResponse("""{"outcome":"reset"}""")
                    }
                    else -> null
                }
            }
            render(fixture, "[Reset usage]($resetLink)", invalidations = changes)
            tap("Reset usage")
            waitFor("This uses one reset credit for $identity.")
            val replacement = "newest@example.test"
            compose.runOnIdle {
                email.set(replacement)
                check(changes.tryEmit(Unit))
            }
            waitFor(replacement)
            compose
                .onNode(hasText("Reset usage") and hasClickAction() and hasAnyAncestor(isDialog()))
                .assertIsNotEnabled()
            assertEquals(0, writes.get())

            tap("Cancel", fromDialog = true)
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

    @Test
    fun visibleResetRefreshesCreditsWhenAnotherClientUsesTheAccount() {
        withFixture { fixture ->
            val credits = AtomicInteger(1)
            val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
            fixture.commandResponse = { request ->
                if (request.path == "/api/me/subscriptions/$accountId")
                    subscriptionResponse(credits.get())
                else null
            }
            render(fixture, "[Reset usage]($resetLink)", invalidations = changes)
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
        withFixture { fixture ->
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
            render(fixture, "[Reset usage]($resetLink)", invalidations = changes)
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
        withFixture { fixture ->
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
    fun refreshPreservesWarningNoticesAndApplyingKeepsDisabledButton() {
        withFixture { fixture ->
            val credits = AtomicInteger(0)
            val reads = AtomicInteger()
            val refreshEntered = CountDownLatch(1)
            val releaseRefresh = CountDownLatch(1)
            val applyEntered = CountDownLatch(1)
            val releaseApply = CountDownLatch(1)
            val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
            fixture.commandResponse = { request ->
                when (request.path) {
                    "/api/me/subscriptions/$accountId" -> {
                        val count = reads.incrementAndGet()
                        if (count == 2) {
                            refreshEntered.countDown()
                            check(releaseRefresh.await(5, TimeUnit.SECONDS))
                        }
                        subscriptionResponse(credits.get())
                    }
                    "/api/me/model-provider-accounts/$accountId/subscription-reset" -> {
                        applyEntered.countDown()
                        check(releaseApply.await(5, TimeUnit.SECONDS))
                        credits.set(0)
                        jsonResponse("""{"outcome":"reset"}""")
                    }
                    else -> null
                }
            }
            try {
                render(fixture, "[Reset usage]($resetLink)", invalidations = changes)
                val noCredits = "There are no reset credits available."
                waitFor(noCredits)
                val resetButton =
                    hasText("Reset usage") and hasClickAction() and !hasAnyAncestor(isDialog())
                compose.onNode(resetButton).assertDoesNotExist()

                credits.set(1)
                compose.runOnIdle { check(changes.tryEmit(Unit)) }
                assertTrue(refreshEntered.await(5, TimeUnit.SECONDS))
                compose.waitForIdle()
                compose.onNodeWithText(noCredits).assertIsDisplayed()

                releaseRefresh.countDown()
                compose.waitUntilAtLeastOneExists(resetButton and isEnabled(), 10_000)

                tap("Reset usage")
                tap("Reset usage", fromDialog = true)
                assertTrue(applyEntered.await(5, TimeUnit.SECONDS))
                waitFor("Resetting Codex usage…")
                compose
                    .onNode(hasText("Resetting Codex usage…") and hasClickAction())
                    .assertIsDisplayed()
                    .assertIsNotEnabled()
            } finally {
                releaseRefresh.countDown()
                releaseApply.countDown()
            }
            waitFor("Codex usage reset")
            waitFor("0")
        }
    }

    @Test
    fun retryResetRetainsKeyboardFocusWhileApplying() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            withFixture { fixture ->
                val writes = AtomicInteger()
                val retryEntered = CountDownLatch(1)
                val releaseRetry = CountDownLatch(1)
                fixture.commandResponse = { request ->
                    when (request.path) {
                        "/api/me/subscriptions/$accountId" -> subscriptionResponse(1)
                        "/api/me/model-provider-accounts/$accountId/subscription-reset" -> {
                            if (writes.incrementAndGet() == 1) MockResponse().setResponseCode(503)
                            else {
                                retryEntered.countDown()
                                check(releaseRetry.await(5, TimeUnit.SECONDS))
                                jsonResponse("""{"outcome":"alreadyRedeemed"}""")
                            }
                        }
                        else -> null
                    }
                }
                try {
                    render(fixture, "[Reset usage]($resetLink)")
                    tap("Reset usage")
                    tap("Reset usage", fromDialog = true)
                    waitFor("The original reset is still unconfirmed.")
                    val retryButton = hasText("Check original reset") and hasClickAction()
                    compose.onNode(retryButton).performSemanticsAction(
                        SemanticsActions.RequestFocus,
                    ) {
                        assertTrue(it())
                    }
                    compose.onNode(retryButton).assertIsFocused().performClick()
                    assertTrue(retryEntered.await(5, TimeUnit.SECONDS))
                    waitFor("Checking the original request…")
                    compose
                        .onNode(hasText("Checking the original request…") and hasClickAction())
                        .assertIsNotEnabled()
                        .assertIsFocused()
                } finally {
                    releaseRetry.countDown()
                }
                waitFor("This reset request has already been redeemed.")
            }
        } finally {
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    fun resetCardOmitsAccountFactAndUuidWhenAccountIdentityIsHidden() {
        withFixture { fixture ->
            fixture.commandResponse = { request ->
                if (request.path == "/api/me/subscriptions/$accountId") {
                    subscriptionResponse(1, email = null)
                } else {
                    null
                }
            }
            render(fixture, "[Reset usage]($resetLink)")
            waitFor("Weekly quota")
            compose.onNodeWithText("Model account").assertDoesNotExist()
            compose.onNodeWithText(accountId).assertDoesNotExist()
            tap("Reset usage")
            waitFor("This uses one reset credit for Model account.")
            compose.onNodeWithText(accountId, substring = true).assertDoesNotExist()
        }
    }

    private fun assertStatusColor(text: String, expected: Color) {
        compose.onNodeWithText(text, useUnmergedTree = true).assertTextColor(expected)
    }

    private fun withFixture(block: (ChatListApiFixture) -> Unit) {
        ChatListApiFixture().use { fixture ->
            activeCardsJob.set(null)
            try {
                block(fixture)
            } finally {
                try {
                    compose.activityRule.scenario.close()
                } finally {
                    activeCardsJob.getAndSet(null)?.let { job ->
                        compose.runOnUiThread { job.cancel() }
                        compose.waitUntil("codex reset cards cancellation to complete", 10_000) {
                            shadowOf(Looper.getMainLooper()).idle()
                            job.isCompleted
                        }
                    }
                }
            }
        }
    }

    private fun render(
        fixture: ChatListApiFixture,
        markdown: String,
        fontScale: Float = 1f,
        invalidations: Flow<Unit> = emptyFlow(),
        showCard: () -> Boolean = { true },
    ) {
        compose.setContent {
            val cards = viewModel {
                ConversationActionCards.forTesting(
                    invalidations.map { ChatChanges(runModels = true) },
                ) { scope ->
                    activeCardsJob.set(scope.coroutineContext.job)
                    ConversationActionCardStores(
                        codexResets =
                            CodexResetModel(fixture.service.conversationActions, {}, scope),
                    )
                }
            }
            CompositionLocalProvider(
                LocalConversationActionCards provides cards,
                LocalDensity provides Density(1f, fontScale),
            ) {
                OkouTheme(dark = false) {
                    ConversationCardOverlayHost(cards)
                    if (showCard())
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

    private fun waitFor(value: String) = compose.waitUntilAtLeastOneExists(hasText(value), 10_000)

    private fun tap(value: String, fromDialog: Boolean = false) {
        val button =
            hasText(value) and
                hasClickAction() and
                if (fromDialog) hasAnyAncestor(isDialog()) else !hasAnyAncestor(isDialog())
        compose.waitUntilAtLeastOneExists(button, 10_000)
        compose.onNode(button).performClick()
    }

    private fun subscriptionResponse(
        credits: Int,
        email: String? = identity,
        type: String = "codex-oauth-token",
        framework: String = "codex",
        weeklyRemaining: Int = 62,
    ): MockResponse {
        val emailJson = email?.let { """"$it"""" } ?: "null"
        return jsonResponse(
            """{"id":"$accountId","type":"$type","framework":"$framework","accountEmail":$emailJson,"createdAt":"2026-12-07T00:00:00Z","updatedAt":"2026-12-07T00:00:00Z","needsReconnect":false,"lastRefreshErrorCode":null,"subscriptionResetSupported":true,"subscriptionResetCredits":$credits,"subscriptionUsage":{"weekly":{"remainingPercent":$weeklyRemaining,"usedPercent":${100 - weeklyRemaining},"resetAt":null,"windowSeconds":604800},"fiveHour":{"remainingPercent":40,"usedPercent":60,"resetAt":null,"windowSeconds":18000}}}""",
        )
    }
}
