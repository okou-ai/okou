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
import ai.okou.android.api.ApiFailure
import ai.okou.android.httpStatusResponse
import ai.okou.android.jsonResponse
import ai.okou.android.releaseLatches
import ai.okou.android.resolvePalette
import ai.okou.android.text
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
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.height
import androidx.lifecycle.ViewModelStore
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

    private val spendUrl = "https://app.link.com/activity/approve/example?signature=a%2Bb_%2f"

    @Test
    fun firstSpendReadKeepsTheCardClosedUntilTheStatusArrives() {
        ChatListApiFixture().use { fixture ->
            val approve = CountDownLatch(1)
            fixture.commandResponse = { request ->
                if (request.path == "/api/wallet/spend/status") {
                    check(approve.await(10, TimeUnit.SECONDS))
                    jsonResponse("""{"status":"approved"}""")
                } else null
            }
            releaseLatches(approve) {
                render(
                    fixture,
                    "[Review purchase]($spendUrl)",
                    fontScale = 2f,
                    dark = true,
                    open = false,
                )
                val card = compose.onNodeWithTag("conversation_handoff")
                card.assertIsDisplayed().assertHasNoClickAction()
                val height = card.getUnclippedBoundsInRoot().height
                approve.countDown()
                compose.waitForCardText("Approved · Continuing")
                assertEquals(height, card.getUnclippedBoundsInRoot().height)
                compose.openApproval("conversation_handoff")
                compose.onApprovalText("Approved · Continuing").assertIsDisplayed()
            }
        }
    }

    @Test
    fun hostedVerificationOpensTheOriginalSignedUrlInACustomTab() {
        ChatListApiFixture().use { fixture ->
            val url = "https://HOOKS.stripe.com/3d_secure_2/hosted/example?signature=a%2Bb_%2f"
            render(fixture, "[Verify purchase]($url)")
            compose.tapCardAction("Open in Link", fromDialog = true)
            assertCustomTabLaunched(url)
        }
    }

    @Test
    fun walletConsentCanOpenInLinkAfterStatusRetriesAreExhausted() {
        ChatListApiFixture().use { fixture ->
            val reads = AtomicInteger()
            fixture.commandResponse = { request ->
                if (request.path == "/api/wallet/connect/status") {
                    reads.incrementAndGet()
                    httpStatusResponse(503, retryAfter = "0")
                } else null
            }
            render(fixture, "[Authorize Link Wallet]($consentUrl)")
            compose.waitForCardText("Couldn’t check authorization.")
            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
            compose.assertStatusColor("Couldn’t check authorization.", colors.onSurfaceVariant)
            assertEquals(3, reads.get())
            compose.onNodeWithText("Continue").assertDoesNotExist()
            compose.tapCardAction("Open in Link", fromDialog = true)
            assertCustomTabLaunched(consentUrl)
        }
    }

    @Test
    fun walletConsentShowsConfirmedProviderFailureInErrorColor() =
        withHandoffFixture(
            "/api/wallet/connect/status",
            { jsonResponse("""{"status":"failed"}""") },
        ) { fixture, _ ->
            render(fixture, "[Authorize Link Wallet]($consentUrl)", dark = true)
            compose.waitForCardText("Authorization failed")
            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = true)
            compose.assertStatusColor("Authorization failed", colors.error)
        }

    @Test
    fun walletConsentKeepsContinueAfterAFailedSendAndDoesNotAutoSendOnResume() {
        ChatListApiFixture().use { fixture ->
            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
            val releaseSend = CompletableDeferred<Unit>()
            val reads = AtomicInteger()
            val sent = mutableListOf<String?>()
            val composer = TestChatComposerService { request ->
                sent += request.clientEventId
                releaseSend.await()
                throw ApiFailure.Http(503, null, null, retryAfterSeconds = 0)
            }
            fixture.commandResponse = { request ->
                if (request.path == "/api/wallet/connect/status") {
                    reads.incrementAndGet()
                    jsonResponse("""{"status":"authorized","authorizationId":"$authorizationId"}""")
                } else null
            }
            fun assertSending() {
                compose.assertStatusColor("Link Wallet connected", colors.onSurfaceVariant)
                compose.onApprovalText("Sending…").assertIsNotEnabled()
                compose.onApprovalText("Checking request…").assertDoesNotExist()
            }
            try {
                render(fixture, "[Authorize Link Wallet]($consentUrl)", composer)
                compose.waitForCardText("Link Wallet connected")
                compose.tapCardAction("Continue", fromDialog = true)
                compose.waitUntil(timeoutMillis = 10_000) {
                    compose.runOnIdle { sent.isNotEmpty() }
                }
                assertSending()
            } finally {
                val _ = releaseSend.complete(Unit)
            }
            val failed = "Couldn’t send the follow-up."
            compose.waitForCardText(failed)
            compose.assertStatusColor(failed, colors.error)
            compose.onNodeWithText("Continue").assertIsEnabled()
            val beforeResume = reads.get()
            compose.reenterForeground()
            compose.waitUntil(timeoutMillis = 10_000) { reads.get() > beforeResume }
            compose.waitForCardText(failed)
            compose.onNodeWithText("Continue").assertIsEnabled()
            assertEquals(listOf(authorizationId), sent)
        }
    }

    @Test
    fun spendApprovalCanOpenInLinkWhenTheChatHasNoStatus() {
        ChatListApiFixture().use { fixture ->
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
            releaseLatches(releaseRefresh) {
                render(fixture, "[Review purchase]($spendUrl)")
                compose.waitForCardText("Couldn’t check authorization.")
                compose.tapCardAction("Open in Link", fromDialog = true)
                assertCustomTabLaunched(spendUrl)

                compose.reenterForeground()
                compose.waitForCardText("Checking request…")
                compose.onNodeWithText("Open in Link").assertIsNotEnabled()
                compose.onApprovalText("Couldn’t check authorization.").assertDoesNotExist()
                releaseRefresh.countDown()
                compose.waitForCardText("Approved · Continuing")
            }
        }
    }

    @Test
    fun uncachedWalletReadErrorKeepsOpenLinkDisabledWithCheckingCopyWhileRefreshing() {
        ChatListApiFixture().use { fixture ->
            val url = "https://login.link.com/auth?scope=userinfo%3Aread&state=${"a".repeat(43)}"
            val reads = AtomicInteger()
            val refreshStarted = CountDownLatch(1)
            val releaseRefresh = CountDownLatch(1)
            fixture.commandResponse = { request ->
                if (request.path != "/api/wallet/connect/status") null
                else {
                    when (reads.incrementAndGet()) {
                        1 -> httpStatusResponse(400)
                        2 -> {
                            refreshStarted.countDown()
                            check(releaseRefresh.await(5, TimeUnit.SECONDS))
                            jsonResponse("""{"status":"pending"}""")
                        }
                        else -> jsonResponse("""{"status":"pending"}""")
                    }
                }
            }
            releaseLatches(releaseRefresh) {
                render(fixture, "[Authorize Link Wallet]($url)")
                compose.waitForCardText("Couldn’t check authorization.")
                compose.onNodeWithText("Open in Link").assertIsDisplayed().assertIsEnabled()

                compose.reenterForeground()
                assertTrue(refreshStarted.await(5, TimeUnit.SECONDS))
                compose.waitForCardText("Checking request…")
                compose.onNodeWithText("Open in Link").assertIsDisplayed().assertIsNotEnabled()

                releaseRefresh.countDown()
                compose.waitForCardText("Waiting for connection")
                compose.onNodeWithText("Authorize").assertIsDisplayed().assertIsEnabled()
            }
        }
    }

    @Test
    fun visiblePlanShowsDisplayNamesAndRefreshesOnBillingChangeAndResync() {
        ChatListApiFixture().use { fixture ->
            val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
            val tier = AtomicReference<String?>("limited-free-1")
            fixture.stubBillingTier(tier, nullStatus = 400)
            render(
                fixture,
                "[Upgrade](/?settings=billing&billingView=plans)",
                invalidations = changes,
            )
            compose.waitForCardText("Current plan: Free")
            compose.onApprovalText("Action unavailable").assertIsDisplayed()
            compose.onNodeWithText("Compare plans on Web").assertDoesNotExist()

            compose.runOnIdle {
                tier.set("pro")
                check(changes.tryEmit(ChatChanges(billing = true)))
            }
            compose.waitForCardText("Current plan: Pro")
            compose.onNodeWithText("Compare plans on Web").assertIsEnabled()

            compose.runOnIdle {
                tier.set("team")
                check(changes.tryEmit(ChatChanges(resync = true)))
            }
            compose.waitForCardText("Current plan: Team")
            compose.onNodeWithText("Compare plans on Web").assertIsEnabled()

            compose.runOnIdle {
                tier.set(null)
                check(changes.tryEmit(ChatChanges(billing = true)))
            }
            compose.waitForCardText("Couldn’t check the workspace plan.")
            compose.onApprovalText("Current plan: Team").assertIsDisplayed()
        }
    }

    @Test
    fun presentationPaywallCardHidesRawUrlAndOpensPreservedDestinationAcrossPlans() {
        ChatListApiFixture().use { fixture ->
            val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
            val tier = AtomicReference<String?>("limited-free-1")
            val paywallUrl =
                "https://app.okou.ai/?settings=billing&billingView=plans&presentationPaywallRun=$authorizationId"
            fixture.stubBillingTier(tier, nullStatus = 403)
            render(
                fixture,
                "Free workspaces can create up to 12 slides.\n\n($paywallUrl)",
                invalidations = changes,
            )
            compose.waitForCardText("Current plan: Free")
            compose
                .onNodeWithText("Free workspaces can create up to 12 slides.")
                .assertIsDisplayed()
            compose.onNodeWithText("presentationPaywallRun", substring = true).assertDoesNotExist()
            compose.onNodeWithText("(", substring = true).assertDoesNotExist()
            compose.onApprovalText("Action unavailable").assertDoesNotExist()
            compose.onNodeWithText("Compare plans on Web").assertIsEnabled()
            compose.tapCardAction("Compare plans on Web", fromDialog = true)
            assertCustomTabLaunched(paywallUrl)

            compose.runOnIdle {
                tier.set("pro")
                check(changes.tryEmit(ChatChanges(billing = true)))
            }
            compose.waitForCardText("Current plan: Pro")
            compose.onNodeWithText("Compare plans on Web").assertIsEnabled()

            compose.runOnIdle {
                tier.set("free")
                check(changes.tryEmit(ChatChanges(billing = true)))
            }
            compose.waitForCardText("Current plan: Free")
            compose.onNodeWithText("Compare plans on Web").assertIsEnabled()

            compose.runOnIdle {
                tier.set(null)
                check(changes.tryEmit(ChatChanges(billing = true)))
            }
            compose.waitForCardText("Action unavailable")
            compose.onNodeWithText("Compare plans on Web").assertDoesNotExist()
        }
    }

    @Test
    fun malformedPresentationPaywallFollowsStandardPlanAvailabilityAcrossPlans() {
        ChatListApiFixture().use { fixture ->
            val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
            val tier = AtomicReference<String?>("limited-free-1")
            val malformedUrl =
                "https://app.okou.ai/?settings=billing&billingView=plans&presentationPaywallRun=not-a-uuid"
            fixture.stubBillingTier(tier)
            render(
                fixture,
                "Free workspaces can create up to 12 slides.\n\n$malformedUrl",
                invalidations = changes,
            )
            compose.waitForCardText("Current plan: Free")
            compose.onNodeWithText("presentationPaywallRun", substring = true).assertDoesNotExist()
            compose.onApprovalText("Action unavailable").assertIsDisplayed()
            compose.onNodeWithText("Compare plans on Web").assertDoesNotExist()

            compose.runOnIdle {
                tier.set("free")
                check(changes.tryEmit(ChatChanges(billing = true)))
            }
            compose.waitUntil(timeoutMillis = 10_000) {
                runCatching {
                        compose.onNodeWithText("Compare plans on Web").assertIsEnabled()
                        true
                    }
                    .getOrDefault(false)
            }
            compose.onApprovalText("Current plan: Free").assertIsDisplayed()
            compose.onApprovalText("Action unavailable").assertDoesNotExist()

            compose.runOnIdle {
                tier.set("pro")
                check(changes.tryEmit(ChatChanges(billing = true)))
            }
            compose.waitForCardText("Current plan: Pro")
            compose.tapCardAction("Compare plans on Web", fromDialog = true)
            assertCustomTabLaunched(malformedUrl)
        }
    }

    @Test
    fun historyReceiptReconcilesWalletConsentCardWithoutCompositionLocalReceipts() {
        ChatListApiFixture().use { fixture ->
            val history = MutableStateFlow(ConversationUiState())
            fixture.commandResponse = { request ->
                if (request.path == "/api/wallet/connect/status") {
                    jsonResponse("""{"status":"authorized","authorizationId":"$authorizationId"}""")
                } else null
            }
            render(
                fixture,
                "[Authorize Link Wallet]($consentUrl)",
                TestChatComposerService(),
                history = history,
            )
            compose.waitForCardText("Link Wallet connected")
            compose.onNodeWithText("Continue").assertIsEnabled()

            compose.runOnIdle {
                history.value = historyWithInput(threadId, authorizationId, FollowupDelivery.Sent)
            }
            compose.waitForCardText("Follow-up sent")
            compose.onNodeWithText("Continue").assertDoesNotExist()
        }
    }

    @Test
    fun failedRefreshPreservesReceivedAuthorizationStatusAndFollowupError() {
        ChatListApiFixture().use { fixture ->
            val reads = AtomicInteger()
            val releaseRefresh = CountDownLatch(1)
            val composer = TestChatComposerService {
                throw ApiFailure.Http(503, null, null, retryAfterSeconds = 0)
            }
            fixture.commandResponse = { request ->
                if (request.path != "/api/wallet/connect/status") null
                else if (reads.incrementAndGet() == 1) {
                    jsonResponse("""{"status":"authorized","authorizationId":"$authorizationId"}""")
                } else {
                    check(releaseRefresh.await(5, TimeUnit.SECONDS))
                    httpStatusResponse(400)
                }
            }
            render(fixture, "[Authorize Link Wallet]($consentUrl)", composer)
            compose.waitForCardText("Link Wallet connected")
            compose.tapCardAction("Continue", fromDialog = true)
            val failed = "Couldn’t send the follow-up."
            compose.waitForCardText(failed)
            compose.onNodeWithText("Continue").assertIsEnabled()

            // Observe the refresh before waiting for the same error text to reappear.
            releaseLatches(releaseRefresh) {
                compose.reenterForeground()
                compose.waitForCardText("Checking request…")
                compose.onNodeWithText("Continue").assertIsNotEnabled()
            }
            compose.waitForCardText(failed)
            assertTrue(reads.get() >= 2)
            compose.onApprovalText(failed).assertIsDisplayed()
            compose.onNodeWithText("Continue").assertIsEnabled()
            compose.onApprovalText("Couldn’t check authorization.").assertDoesNotExist()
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
            compose.withViewModelStore { store ->
                renderOwnedCards(
                    store = store,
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
                ) { cards ->
                    CompositionLocalProvider(LocalConversationActionCards provides cards) {
                        Column {
                            HistoryMarkdown(
                                source.value,
                                MaterialTheme.typography.bodyLarge,
                                artifacts = null,
                                messageId = "browser",
                                artifactTurnKey = "browser",
                                requireUrlTerminator = streaming.value,
                                links =
                                    ConversationLinkActions(
                                        open = { _, _ -> },
                                        restoreKey = null,
                                        restored = {},
                                    ),
                                actionContext = ConversationActionContext(CHAT_PERSONAL),
                            )
                        }
                    }
                }
                compose.onAllNodesWithTag("browser-session-card").assertCountEquals(0)
                compose.runOnIdle { source.value += " " }
                compose.waitUntilAtLeastOneExists(hasText("Live", substring = true), 5_000)
                compose.onNodeWithText("Research browser", substring = true).assertIsDisplayed()
                compose.onNodeWithTag("browser-session-card").performClick()
                assertEquals(
                    "${BuildConfig.WEB_ORIGIN}/browsers/$CHAT_PERSONAL",
                    shadowOf(compose.activity).nextStartedActivity.dataString,
                )
                compose.runOnIdle {
                    streaming.value = false
                    source.value = "| Browser |\n| --- |\n| [Open](/browsers/$CHAT_PERSONAL) |"
                }
                compose.waitUntilNodeCount(hasTestTag("browser-session-card"), 0, 5_000)
                compose.runOnIdle { source.value = "[Open](/browsers/$CHAT_PERSONAL)" }
                compose.waitUntilAtLeastOneExists(hasText("Live", substring = true), 5_000)
                compose.onAllNodesWithTag("browser-session-card").assertCountEquals(1)
            }
        }
    }

    @Test
    fun onlyStandaloneCurrentChatLinksPromoteAndTableLinkRemainsNavigable() {
        BrowserUserActionFixture().use { api ->
            val opened = mutableListOf<ConversationLink>()
            compose.withViewModelStore { store ->
                renderOwnedCards(
                    store = store,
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
                ) { cards ->
                    CompositionLocalProvider(LocalConversationActionCards provides cards) {
                        HistoryMarkdown(
                            source =
                                """
                                | Request |
                                | --- |
                                | [Open in browser]($browserInputLink) |

                                $browserInputLink
                            """
                                    .trimIndent(),
                            style = MaterialTheme.typography.bodyLarge,
                            artifacts = null,
                            messageId = "request-link",
                            artifactTurnKey = "request-link",
                            links =
                                ConversationLinkActions(
                                    open = { link, _ -> opened += link },
                                    restoreKey = null,
                                    restored = {},
                                ),
                            actionContext = ConversationActionContext(browserInputRequest.threadId),
                        )
                        ConversationCardOverlayHost(cards)
                    }
                }
                compose.waitUntilAtLeastOneExists(hasTestTag("browser-user-action-card"), 5_000)
                assertEquals(
                    1,
                    compose
                        .onAllNodesWithTag("browser-user-action-card")
                        .fetchSemanticsNodes()
                        .size,
                )
                text("Open in browser").assertIsDisplayed().performFirstLinkClick()
                assertTrue(opened.single() is ConversationLink.Web)
                compose.waitUntil(5_000) { api.requests.any { it.method == "GET" } }
                assertEquals(1, api.requests.count { it.method == "GET" })
            }
        }
    }

    @Test
    fun dismissingAccountReviewReturnsKeyboardFocusToOriginatingAction() =
        compose.withKeyboardInput {
            withBankingSession { api, store ->
                renderBankingCards(api, store) { cards ->
                    CompositionLocalProvider(
                        LocalLifecycleOwner provides compose.activity,
                        LocalConversationActionCards provides cards,
                        LocalConversationBrowserUnavailable provides {},
                    ) {
                        ConversationCardOverlayHost(cards)
                        BankingConversationCard(bankingBlock, "message")
                    }
                }
                val card = hasTestTag("banking-action-card") and hasClickAction()
                compose.waitUntilAtLeastOneExists(
                    card and hasText("Select accounts to allow", substring = true),
                    5_000,
                )
                compose.onNode(card).performSemanticsAction(
                    SemanticsActions.RequestFocus,
                ) {
                    assertTrue(it())
                }
                compose.onNode(card).assertIsFocused()
                compose.onNode(card).performKeyInput { pressKey(Key.Enter) }
                compose.waitUntilAtLeastOneExists(hasText("Allow selected accounts"), 5_000)
                compose.closeApproval()
                compose.onNode(card).assertIsFocused()
            }
        }

    @Test
    fun bankingLinksStayInlineInTablesAndPromoteInProse() = withBankingSession { api, store ->
        val opened = mutableListOf<ConversationLink>()
        val validUrl = bankingBlock.originalUrl
        val crossThreadUrl = validUrl.replace(bankingRequest.threadId, BANK_ACCOUNT)
        val source =
            """
            | Valid | Invalid |
            | --- | --- |
            | [Open bank]($validUrl) | [Other chat]($crossThreadUrl) |

            $validUrl
            """
                .trimIndent()
        renderBankingCards(api, store) { cards ->
            CompositionLocalProvider(LocalConversationActionCards provides cards) {
                HistoryMarkdown(
                    source = source,
                    style = MaterialTheme.typography.bodyLarge,
                    artifacts = null,
                    messageId = "table-banking",
                    artifactTurnKey = "table-banking",
                    links =
                        ConversationLinkActions(
                            open = { link, _ -> opened += link },
                            restoreKey = null,
                            restored = {},
                        ),
                    actionContext = ConversationActionContext(bankingRequest.threadId),
                )
            }
        }
        compose.waitUntilAtLeastOneExists(
            hasText("Select accounts to allow", substring = true),
            5_000,
        )
        assertEquals(
            1,
            compose.onAllNodes(hasTestTag("banking-action-card")).fetchSemanticsNodes().size,
        )
        assertEquals(
            0,
            compose
                .onAllNodes(hasTestTag("conversation_unavailable_action_card"))
                .fetchSemanticsNodes()
                .size,
        )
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

    @Test
    fun sheetRepairReportsBrowserUnavailableThroughOverlayHostCallback() =
        withBankingSession({
            it.status = bankingStatusFixture(granted = true, repair = true)
            it.connectUrl = "https://credential@connect.finicity.com/fixture"
        }) { api, store ->
            val visible = mutableStateOf(true)
            val reported = CopyOnWriteArrayList<String>()
            renderBankingCards(api, store) { cards ->
                CompositionLocalProvider(
                    LocalLifecycleOwner provides compose.activity,
                    LocalConversationActionCards provides cards,
                ) {
                    ConversationCardOverlayHost(cards, onBrowserUnavailable = { reported += it })
                    if (visible.value) BankingConversationCard(bankingBlock, "message")
                }
            }
            compose.openApproval("banking-action-card")
            compose.waitUntilAtLeastOneExists(hasText("Repair"), 5_000)
            compose.runOnIdle { visible.value = false }
            compose.onNodeWithTag("banking-action-card").assertDoesNotExist()
            compose.onNodeWithText("Repair").performClick()
            compose.waitUntilAtLeastOneExists(
                hasText("Couldn’t start bank connection. Try again."),
                5_000,
            )
            compose.waitUntil(5_000) { reported == listOf(bankingRequest.threadId) }
            assertNull(shadowOf(compose.activity).nextStartedActivity)
        }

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

    private fun billingPlanTest(
        markdown: String,
        nullStatus: Int = 400,
        block: (emitTier: (String?, ChatChanges) -> Unit) -> Unit,
    ) {
        ChatListApiFixture().use { fixture ->
            val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
            val tier = AtomicReference<String?>("limited-free-1")
            fixture.stubBillingTier(tier, nullStatus = nullStatus)
            render(fixture, markdown, invalidations = changes)
            block { nextTier, change ->
                compose.runOnIdle {
                    tier.set(nextTier)
                    check(changes.tryEmit(change))
                }
            }
        }
    }

    private fun ChatListApiFixture.stubBillingTier(
        tier: AtomicReference<String?>,
        nullStatus: Int = 400,
    ) {
        interceptCommandPath("/api/billing/status") {
            tier.get()?.let { value ->
                jsonResponse(
                    RecoveryApiFixture.billing.replace("\"tier\":\"free\"", "\"tier\":\"$value\""),
                )
            } ?: httpStatusResponse(nullStatus)
        }
    }

    private fun withBankingSession(
        configure: (BankingApiFixture) -> Unit = {},
        block: (BankingApiFixture, ViewModelStore) -> Unit,
    ) {
        BankingApiFixture().use { api ->
            configure(api)
            compose.withViewModelStore { store -> block(api, store) }
        }
    }

    private fun renderBankingCards(
        api: BankingApiFixture,
        store: ViewModelStore,
        content: @Composable (ConversationActionCards) -> Unit,
    ) =
        renderOwnedCards(
            store = store,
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
            content = content,
        )

    private fun renderOwnedCards(
        store: ViewModelStore,
        buildStores: (CoroutineScope) -> ConversationActionCardStores,
        content: @Composable (ConversationActionCards) -> Unit,
    ) {
        val owner =
            object : ViewModelStoreOwner {
                override val viewModelStore = store
            }
        compose.setContent {
            val cards =
                viewModel(viewModelStoreOwner = owner) {
                    ConversationActionCards.forTesting(build = buildStores)
                }
            OkouTheme(dark = false) { content(cards) }
        }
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
        open: Boolean = true,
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
        if (open) compose.openApproval("conversation_handoff")
    }
}
