package ai.okou.android.chat

import ai.okou.android.BuildConfig
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.ComposeRuleFixture
import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouTheme
import ai.okou.android.RecoveryApiFixture
import ai.okou.android.TestChatComposerService
import ai.okou.android.TestMotionDurationScale
import ai.okou.android.TestOkouApplication
import ai.okou.android.advance
import ai.okou.android.api.ApiFailure
import ai.okou.android.assertMissing
import ai.okou.android.focus
import ai.okou.android.httpStatusResponse
import ai.okou.android.jsonResponse
import ai.okou.android.press
import ai.okou.android.releaseLatches
import ai.okou.android.resolvePalette
import ai.okou.android.runWithManualClock
import ai.okou.android.tag
import ai.okou.android.text
import ai.okou.android.waitGone
import ai.okou.android.waitIdle
import ai.okou.android.withKeyboardInput
import ai.okou.android.withViewModelStore
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import okhttp3.mockwebserver.MockResponse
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
@Config(sdk = [35], application = TestOkouApplication::class, qualifiers = "en-rUS-w412dp-h892dp")
internal class ConversationHandoffCardTest : ComposeRuleFixture {
    private val animationScale = mutableFloatStateOf(1f)
    @get:Rule
    override val compose =
        createAndroidComposeRule<ComponentActivity>(
            ComposeUiTestConfig(TestMotionDurationScale(animationScale)),
        )

    private val threadId = "10000000-0000-7000-8000-000000000001"
    private val authorizationId = "11111111-1111-4111-8111-111111111111"
    private val consentUrl =
        "https://login.link.com/auth?scope=userinfo%3Aread&state=${"a".repeat(43)}"
    private val consentMarkdown = "[Authorize Link Wallet]($consentUrl)"
    private val spendUrl = "https://app.link.com/activity/approve/example?signature=a%2Bb_%2f"
    private val spendMarkdown = "[Review purchase]($spendUrl)"

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun firstSpendReadShowsADelayedStaticSkeletonUntilApprovalArrives() {
        val approve = CountDownLatch(1)
        withHandoffFixture(
            "/api/wallet/spend/status",
            {
                check(approve.await(10, TimeUnit.SECONDS))
                statusJson("approved")
            },
        ) { fixture, _ ->
            val skeleton = tag("conversation_handoff_skeleton")
            val fill = resolvePalette(OkouColorPalette.DEFAULT, dark = true).surfaceContainerHigh
            fun skeletonFill() =
                skeleton.captureToImage().toPixelMap().let { it[it.width / 2, it.height / 2] }

            compose.runWithManualClock {
                releaseLatches(approve) {
                    render(fixture, spendMarkdown, fontScale = 2f, dark = true)
                    advance(224)
                    text("Review purchase").assertIsDisplayed()
                    assertMissing(text("Checking request…"), skeleton)

                    advance(64)
                    skeleton.assertContentDescriptionEquals("Checking request…").assertIsDisplayed()
                    assertEquals(fill, skeletonFill())
                    advance(800)
                    assertEquals(fill, skeletonFill())

                    compose.runOnIdle { animationScale.floatValue = 0f }
                    advance(800)
                    assertEquals(fill, skeletonFill())
                }
            }
            compose.waitForCardText("Approved. Waiting to continue.")
            skeleton.assertDoesNotExist()
        }
    }

    @Test
    fun hostedVerificationOpensTheOriginalSignedUrlInACustomTab() {
        ChatListApiFixture().use { fixture ->
            val url = "https://HOOKS.stripe.com/3d_secure_2/hosted/example?signature=a%2Bb_%2f"
            render(fixture, "[Verify purchase]($url)")
            compose.tapCardAction("Open Link")
            assertCustomTabLaunched(url)
        }
    }

    @Test
    fun walletConsentCanOpenInLinkAfterStatusRetriesAreExhausted() =
        withWalletConsent({ httpStatusResponse(503, retryAfter = "0") }) { fixture, reads ->
            render(fixture, consentMarkdown)
            compose.waitForCardText("Couldn’t check authorization.")
            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
            compose.assertStatusColor("Couldn’t check authorization.", colors.onSurfaceVariant)
            assertEquals(3, reads.get())
            text("Continue").assertDoesNotExist()
            compose.tapCardAction("Open Link")
            assertCustomTabLaunched(consentUrl)
        }

    @Test
    fun walletConsentShowsConfirmedProviderFailureInErrorColor() =
        withWalletConsent({ statusJson("failed") }) { fixture, _ ->
            render(fixture, consentMarkdown, dark = true)
            compose.waitForCardText("Authorization not completed")
            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = true)
            compose.assertStatusColor("Authorization not completed", colors.error)
        }

    @Test
    fun walletConsentKeepsContinueAfterAFailedSendAndDoesNotAutoSendOnResume() {
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        val releaseSend = CompletableDeferred<Unit>()
        val sent = mutableListOf<String?>()
        val composer = TestChatComposerService { request ->
            sent += request.clientEventId
            releaseSend.await()
            throw ApiFailure.Http(503, null, null, retryAfterSeconds = 0)
        }
        withWalletConsent { fixture, reads ->
            try {
                render(fixture, consentMarkdown, composer)
                compose.waitForCardText("Authorized")
                compose.tapCardAction("Continue")
                waitIdle(10_000) { sent.isNotEmpty() }
                compose.assertStatusColor("Authorized", colors.onSurfaceVariant)
                text("Sending…").assertIsNotEnabled()
                assertMissing(text("Checking request…"), tag("conversation_handoff_skeleton"))
            } finally {
                releaseSend.complete(Unit)
            }
            val failed = "Couldn’t send the follow-up."
            compose.waitForCardText(failed)
            compose.assertStatusColor(failed, colors.error)
            text("Continue").assertIsEnabled()
            val beforeResume = reads.get()
            compose.reenterForeground()
            compose.waitUntil(timeoutMillis = 10_000) { reads.get() > beforeResume }
            compose.waitForCardText(failed)
            text("Continue").assertIsEnabled()
            assertEquals(listOf(authorizationId), sent)
        }
    }

    @Test
    fun spendApprovalCanOpenInLinkWhenTheChatHasNoStatus() {
        val releaseRefresh = CountDownLatch(1)
        withHandoffFixture(
            "/api/wallet/spend/status",
            { read ->
                if (read == 1) statusJson("unavailable")
                else {
                    check(releaseRefresh.await(5, TimeUnit.SECONDS))
                    statusJson("approved")
                }
            },
        ) { fixture, _ ->
            releaseLatches(releaseRefresh) {
                render(fixture, spendMarkdown)
                compose.waitForCardText("Couldn’t check authorization.")
                compose.tapCardAction("Open Link")
                assertCustomTabLaunched(spendUrl)

                compose.reenterForeground()
                compose.waitForCardText("Checking request…")
                text("Open Link").assertIsNotEnabled()
                text("Couldn’t check authorization.").assertDoesNotExist()
                releaseRefresh.countDown()
                compose.waitForCardText("Approved. Waiting to continue.")
            }
        }
    }

    @Test
    fun uncachedWalletReadErrorKeepsOpenLinkDisabledWithCheckingCopyWhileRefreshing() {
        val refreshStarted = CountDownLatch(1)
        val releaseRefresh = CountDownLatch(1)
        withWalletConsent({ read ->
            when (read) {
                1 -> httpStatusResponse(400)
                2 -> {
                    refreshStarted.countDown()
                    check(releaseRefresh.await(5, TimeUnit.SECONDS))
                    statusJson("pending")
                }
                else -> statusJson("pending")
            }
        }) { fixture, _ ->
            releaseLatches(releaseRefresh) {
                render(fixture, consentMarkdown)
                compose.waitForCardText("Couldn’t check authorization.")
                text("Open Link").assertIsDisplayed().assertIsEnabled()

                compose.reenterForeground()
                assertTrue(refreshStarted.await(5, TimeUnit.SECONDS))
                compose.waitForCardText("Checking request…")
                text("Open Link").assertIsDisplayed().assertIsNotEnabled()
                tag("conversation_handoff_skeleton").assertDoesNotExist()

                releaseRefresh.countDown()
                compose.waitForCardText("Waiting for authorization")
                text("Authorize").assertIsDisplayed().assertIsEnabled()
            }
        }
    }

    @Test
    fun visiblePlanShowsDisplayNamesAndRefreshesOnBillingChangeAndResync() =
        billingPlanTest("[Upgrade](/?settings=billing&billingView=plans)") { emitTier ->
            compose.waitForCardText("Current plan: Free")
            text("Action unavailable").assertIsDisplayed()
            text("Compare plans").assertDoesNotExist()

            emitTier("pro")
            compose.waitForCardText("Current plan: Pro")
            text("Compare plans").assertIsEnabled()

            emitTier("team", ChatChanges(resync = true))
            compose.waitForCardText("Current plan: Team")
            text("Compare plans").assertIsEnabled()

            emitTier(null)
            compose.waitForCardText("Couldn’t check the workspace plan.")
            text("Current plan: Team").assertIsDisplayed()
        }

    @Test
    fun presentationPaywallCardHidesRawUrlAndOpensPreservedDestinationAcrossPlans() {
        val paywallUrl =
            "https://app.okou.ai/?settings=billing&billingView=plans&presentationPaywallRun=$authorizationId"
        billingPlanTest(
            "Free workspaces can create up to 12 slides.\n\n($paywallUrl)",
            nullStatus = 403,
        ) { emitTier ->
            compose.waitForCardText("Current plan: Free")
            text("Free workspaces can create up to 12 slides.").assertIsDisplayed()
            assertMissing(
                text("presentationPaywallRun", substring = true),
                text("(", substring = true),
                text("Action unavailable"),
            )
            text("Compare plans").assertIsEnabled()
            compose.tapCardAction("Compare plans")
            assertCustomTabLaunched(paywallUrl)

            emitTier("pro")
            compose.waitForCardText("Current plan: Pro")
            text("Compare plans").assertIsEnabled()

            emitTier("free")
            compose.waitForCardText("Current plan: Free")
            text("Compare plans").assertIsEnabled()

            emitTier(null)
            compose.waitForCardText("Action unavailable")
            text("Compare plans").assertDoesNotExist()
        }
    }

    @Test
    fun malformedPresentationPaywallFollowsStandardPlanAvailabilityAcrossPlans() {
        val malformedUrl =
            "https://app.okou.ai/?settings=billing&billingView=plans&presentationPaywallRun=not-a-uuid"
        billingPlanTest("Free workspaces can create up to 12 slides.\n\n$malformedUrl") { emitTier
            ->
            compose.waitForCardText("Current plan: Free")
            text("Action unavailable").assertIsDisplayed()
            assertMissing(text("presentationPaywallRun", substring = true), text("Compare plans"))

            emitTier("free")
            compose.waitUntilAtLeastOneExists(hasText("Compare plans") and isEnabled(), 10_000)
            text("Current plan: Free").assertIsDisplayed()
            text("Action unavailable").assertDoesNotExist()

            emitTier("pro")
            compose.waitForCardText("Current plan: Pro")
            compose.tapCardAction("Compare plans")
            assertCustomTabLaunched(malformedUrl)
        }
    }

    @Test
    fun historyReceiptReconcilesWalletConsentCardWithoutCompositionLocalReceipts() {
        val history = MutableStateFlow(ConversationUiState())
        withWalletConsent { fixture, _ ->
            render(fixture, consentMarkdown, TestChatComposerService(), history = history)
            compose.waitForCardText("Authorized")
            text("Continue").assertIsEnabled()

            compose.runOnIdle {
                history.value = historyWithInput(threadId, authorizationId, FollowupDelivery.Sent)
            }
            compose.waitForCardText("Follow-up sent")
            text("Continue").assertDoesNotExist()
        }
    }

    @Test
    fun failedRefreshPreservesReceivedAuthorizationStatusAndFollowupError() {
        val releaseRefresh = CountDownLatch(1)
        val composer = TestChatComposerService {
            throw ApiFailure.Http(503, null, null, retryAfterSeconds = 0)
        }
        withWalletConsent({ read ->
            if (read == 1) {
                authorizedWalletResponse()
            } else {
                check(releaseRefresh.await(5, TimeUnit.SECONDS))
                httpStatusResponse(400)
            }
        }) { fixture, reads ->
            render(fixture, consentMarkdown, composer)
            compose.waitForCardText("Authorized")
            compose.tapCardAction("Continue")
            val failed = "Couldn’t send the follow-up."
            compose.waitForCardText(failed)
            text("Continue").assertIsEnabled()

            // Observe the refresh before waiting for the same error text to reappear.
            releaseLatches(releaseRefresh) {
                compose.reenterForeground()
                compose.waitForCardText("Checking request…")
                text("Continue").assertIsNotEnabled()
            }
            compose.waitForCardText(failed)
            assertTrue(reads.get() >= 2)
            text(failed).assertIsDisplayed()
            text("Continue").assertIsEnabled()
            text("Couldn’t check authorization.").assertDoesNotExist()
        }
    }

    @Test
    fun streamingAndTableLinksKeepTheirBoundariesAndCurrentThreadOpensOriginalUrl() {
        ChatListApiFixture().use { api ->
            api.interceptCommandPath("/api/chat-threads/$CHAT_PERSONAL/browser") {
                jsonResponse(browserSessionWire())
            }
            val source = mutableStateOf("/browsers/$CHAT_PERSONAL")
            val streaming = mutableStateOf(true)
            withOwnedCards(
                buildStores = { scope ->
                    ConversationActionCardStores(
                        browserSessions =
                            BrowserSessionModel(
                                checkNotNull(api.service.browserSessions),
                                { throw it },
                                scope,
                                allowLoopbackCleartext = BuildConfig.DEBUG,
                            ),
                    )
                },
                content = {
                    Column {
                        HandoffMarkdown(
                            source = source.value,
                            messageId = "browser",
                            threadId = CHAT_PERSONAL,
                            requireUrlTerminator = streaming.value,
                        )
                    }
                },
            ) {
                compose.onAllNodesWithTag("browser-session-card").assertCountEquals(0)
                compose.runOnIdle { source.value += " " }
                compose.waitForCardText("Live")
                text("Research browser").assertIsDisplayed()
                tag("browser-session-card").performClick()
                assertEquals(
                    "${BuildConfig.WEB_ORIGIN}/browsers/$CHAT_PERSONAL",
                    shadowOf(compose.activity).nextStartedActivity.dataString,
                )
                compose.runOnIdle {
                    streaming.value = false
                    source.value = "| Browser |\n| --- |\n| [Open](/browsers/$CHAT_PERSONAL) |"
                }
                waitGone(hasTestTag("browser-session-card"), 5_000)
                compose.runOnIdle { source.value = "[Open](/browsers/$CHAT_PERSONAL)" }
                compose.waitForCardText("Live")
                compose.onAllNodesWithTag("browser-session-card").assertCountEquals(1)
            }
        }
    }

    @Test
    fun onlyStandaloneCurrentChatLinksPromoteAndTableLinkRemainsNavigable() {
        BrowserUserActionFixture().use { api ->
            val opened = mutableListOf<ConversationLink>()
            withOwnedCards(
                buildStores = { scope ->
                    ConversationActionCardStores(
                        browserUserActions =
                            BrowserUserActionModel(
                                api.service,
                                ChatActionContinuation(api.composer.service),
                                {},
                                { throw it },
                                scope,
                            ),
                    )
                },
                content = { cards ->
                    HandoffMarkdown(
                        source =
                            "| Request |\n| --- |\n| [Open in browser]($browserInputLink) |\n\n$browserInputLink",
                        messageId = "request-link",
                        threadId = browserInputRequest.threadId,
                        onOpenLink = { opened += it },
                    )
                    ConversationCardOverlayHost(cards)
                },
            ) {
                compose.waitForCardText("Enter input")
                compose.onAllNodesWithTag("browser-user-action-card").assertCountEquals(1)
                text("Open in browser").assertIsDisplayed().performFirstLinkClick()
                assertTrue(opened.single() is ConversationLink.Web)
                assertEquals(1, api.requests.count { it.method == "GET" })
            }
        }
    }

    @Test
    fun dismissingAccountReviewReturnsKeyboardFocusToOriginatingAction() =
        compose.withKeyboardInput {
            withBankingCards(
                content = { cards ->
                    CompositionLocalProvider(LocalConversationBrowserUnavailable provides {}) {
                        ConversationCardOverlayHost(cards)
                        BankingConversationCard(bankingBlock, "message")
                    }
                },
            ) {
                compose.waitForCardText("Select accounts")
                text("Select accounts").focus().assertIsFocused().press(Key.Enter)
                compose.waitForCardText("Allow access")
                text("Cancel").performSemanticsAction(SemanticsActions.OnClick)
                waitGone(hasText("Allow access"), 5_000)
                text("Select accounts").assertIsFocused()
            }
        }

    @Test
    fun bankingLinksStayInlineInTablesAndPromoteInProse() {
        val opened = mutableListOf<ConversationLink>()
        val validUrl = bankingBlock.originalUrl
        val crossThreadUrl = validUrl.replace(bankingRequest.threadId, BANK_ACCOUNT)
        withBankingCards(
            content = {
                HandoffMarkdown(
                    source =
                        "| Valid | Invalid |\n| --- | --- |\n| [Open bank]($validUrl) | [Other chat]($crossThreadUrl) |\n\n$validUrl",
                    messageId = "table-banking",
                    threadId = bankingRequest.threadId,
                    onOpenLink = { opened += it },
                )
            },
        ) {
            compose.waitForCardText("Select accounts")
            compose.onAllNodesWithTag("banking-action-card").assertCountEquals(1)
            compose.onAllNodesWithTag("conversation_unavailable_action_card").assertCountEquals(0)
            text("Open bank").assertIsDisplayed().performFirstLinkClick()
            assertEquals(1, opened.size)
            assertTrue(opened.single() is ConversationLink.Web)
            text("Other chat").assertIsDisplayed()
            assertEquals(
                0,
                text("Other chat")
                    .fetchSemanticsNode()
                    .config
                    .getOrElse(SemanticsProperties.Text, ::emptyList)
                    .sumOf { value -> value.getLinkAnnotations(0, value.length).size },
            )
        }
    }

    @Test
    fun sheetRepairReportsBrowserUnavailableThroughOverlayHostCallback() {
        val visible = mutableStateOf(true)
        val reported = CopyOnWriteArrayList<String>()
        withBankingCards(
            configure = {
                it.status = bankingStatusFixture(granted = true, repair = true)
                it.connectUrl = "https://credential@connect.finicity.com/fixture"
            },
            content = { cards ->
                ConversationCardOverlayHost(cards, onBrowserUnavailable = { reported += it })
                if (visible.value) BankingConversationCard(bankingBlock, "message")
            },
        ) {
            compose.waitForCardText("Manage")
            text("Manage").performClick()
            compose.waitForCardText("Repair")
            compose.runOnIdle { visible.value = false }
            tag("banking-action-card").assertDoesNotExist()
            text("Repair").performClick()
            compose.waitForCardText("Couldn’t start bank connection. Try again.")
            compose.waitUntil(5_000) { reported == listOf(bankingRequest.threadId) }
            assertNull(shadowOf(compose.activity).nextStartedActivity)
        }
    }

    private fun statusJson(status: String) = jsonResponse("""{"status":"$status"}""")

    private fun authorizedWalletResponse() =
        jsonResponse("""{"status":"authorized","authorizationId":"$authorizationId"}""")

    private fun withWalletConsent(
        respond: (Int) -> MockResponse = { authorizedWalletResponse() },
        block: (ChatListApiFixture, AtomicInteger) -> Unit,
    ) = withHandoffFixture("/api/wallet/connect/status", respond, block)

    private fun withHandoffFixture(
        endpoint: String,
        respond: (Int) -> MockResponse,
        block: (ChatListApiFixture, AtomicInteger) -> Unit,
    ) {
        ChatListApiFixture().use { fixture ->
            val reads = AtomicInteger()
            fixture.commandResponse = { request ->
                if (request.path == endpoint) respond(reads.incrementAndGet()) else null
            }
            block(fixture, reads)
        }
    }

    private class TierEmitter(private val emit: (String?, ChatChanges) -> Unit) {
        operator fun invoke(tier: String?, change: ChatChanges = ChatChanges(billing = true)) =
            emit(tier, change)
    }

    private fun billingPlanTest(
        markdown: String,
        nullStatus: Int = 400,
        block: (TierEmitter) -> Unit,
    ) {
        ChatListApiFixture().use { fixture ->
            val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
            val tier = AtomicReference<String?>("limited-free-1")
            fixture.interceptCommandPath("/api/billing/status") {
                tier.get()?.let { value ->
                    jsonResponse(
                        RecoveryApiFixture.billing.replace(
                            "\"tier\":\"free\"",
                            "\"tier\":\"$value\"",
                        ),
                    )
                } ?: httpStatusResponse(nullStatus)
            }
            render(fixture, markdown, invalidations = changes)
            block(
                TierEmitter { nextTier, change ->
                    compose.runOnIdle {
                        tier.set(nextTier)
                        check(changes.tryEmit(change))
                    }
                },
            )
        }
    }

    private fun withBankingCards(
        configure: (BankingApiFixture) -> Unit = {},
        content: @Composable (ConversationActionCards) -> Unit,
        block: () -> Unit,
    ) {
        BankingApiFixture().use { api ->
            configure(api)
            withOwnedCards(
                buildStores = { scope ->
                    ConversationActionCardStores(
                        bankingActions =
                            BankingActionModel(
                                api.service,
                                ChatActionContinuation(api.composer.service),
                                {},
                                { throw it },
                                scope,
                            ),
                    )
                },
                content = { cards ->
                    CompositionLocalProvider(LocalLifecycleOwner provides compose.activity) {
                        content(cards)
                    }
                },
                block = block,
            )
        }
    }

    private fun withOwnedCards(
        buildStores: (CoroutineScope) -> ConversationActionCardStores,
        content: @Composable (ConversationActionCards) -> Unit,
        block: () -> Unit,
    ) {
        compose.withViewModelStore { store ->
            val owner =
                object : ViewModelStoreOwner {
                    override val viewModelStore = store
                }
            compose.setContent {
                val cards =
                    viewModel(viewModelStoreOwner = owner) {
                        ConversationActionCards.forTesting(build = buildStores)
                    }
                CompositionLocalProvider(LocalConversationActionCards provides cards) {
                    OkouTheme(dark = false) { content(cards) }
                }
            }
            block()
        }
    }

    @Composable
    private fun HandoffMarkdown(
        source: String,
        messageId: String,
        threadId: String,
        requireUrlTerminator: Boolean = false,
        onOpenLink: (ConversationLink) -> Unit = {},
    ) {
        HistoryMarkdown(
            source = source,
            style = MaterialTheme.typography.bodyLarge,
            artifacts = null,
            messageId = messageId,
            artifactTurnKey = messageId,
            requireUrlTerminator = requireUrlTerminator,
            links = ConversationLinkActions({ link, _ -> onOpenLink(link) }, null, {}),
            actionContext = ConversationActionContext(threadId),
        )
    }

    private fun assertCustomTabLaunched(expectedUrl: String) {
        val intent = checkNotNull(shadowOf(compose.activity).nextStartedActivity)
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals(expectedUrl, intent.dataString)
        assertTrue(intent.hasExtra(CustomTabsIntent.EXTRA_SESSION))
    }

    private fun render(
        fixture: ChatListApiFixture,
        markdown: String,
        composer: ChatComposerService = TestChatComposerService(),
        fontScale: Float = 1f,
        invalidations: Flow<ChatChanges> = emptyFlow(),
        history: StateFlow<ConversationUiState>? = null,
        dark: Boolean = false,
    ) {
        compose.renderMarkdownActionCard(
            threadId = threadId,
            markdown = markdown,
            invalidations = invalidations,
            fontScale = fontScale,
            dark = dark,
        ) { scope ->
            ConversationActionCardStores(
                conversationHandoffs =
                    ConversationHandoffModel(
                        fixture.service.conversationActions::handoff,
                        composer,
                        {},
                        {},
                        scope = scope,
                        history = history,
                    ),
            )
        }
    }
}
