package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.LocalPlatformAnimationScale
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.SignedTransferClient
import ai.okou.android.api.generated.UserPreferencesColorTheme
import ai.okou.android.artifacts.ArtifactImageFiles
import ai.okou.android.jsonResponse
import ai.okou.android.resolvePalette
import ai.okou.android.testImageContext
import android.util.Base64
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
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
@Config(sdk = [35], application = TestOkouApplication::class)
class BrowserSessionCardTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun browserBlock(url: String = "/browsers/$CHAT_PERSONAL") =
        ConversationActionBlock.BrowserSession(url, CHAT_PERSONAL)

    private fun assertOpenedBrowser() {
        assertEquals(
            "${ai.okou.android.BuildConfig.WEB_ORIGIN}/browsers/$CHAT_PERSONAL",
            shadowOf(compose.activity).nextStartedActivity.dataString,
        )
    }

    private fun withBrowserCard(
        api: ChatListApiFixture,
        dark: Boolean = false,
        changes: MutableSharedFlow<ChatChanges>? = null,
        images: ArtifactImageFiles? = null,
        onCleanup: () -> Unit = {},
        content: @Composable (ConversationActionCards) -> Unit = { cards ->
            CompositionLocalProvider(LocalConversationActionCards provides cards) {
                Box(Modifier.fillMaxWidth()) { BrowserSessionCard(browserBlock()) }
            }
        },
        body: () -> Unit,
    ) {
        val store = ViewModelStore()
        val owner =
            object : ViewModelStoreOwner {
                override val viewModelStore = store
            }
        try {
            compose.setContent {
                val cards =
                    androidx.lifecycle.viewmodel.compose.viewModel(viewModelStoreOwner = owner) {
                        val flow = changes ?: emptyFlow()
                        ConversationActionCards.forTesting(changes = flow) { scope ->
                            val service = checkNotNull(api.service.browserSessions)
                            ConversationActionCardStores(
                                browserSessions =
                                    if (images == null) {
                                        BrowserSessionModel(service, { throw it }, scope)
                                    } else {
                                        BrowserSessionModel(service, { throw it }, scope, images)
                                    },
                            )
                        }
                    }
                OkouTheme(dark = dark) { content(cards) }
            }
            body()
        } finally {
            onCleanup()
            compose.runOnIdle { store.clear() }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w768dp-h720dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun pendingSummaryDoesNotBlockTheNativeFrameAndForegroundRefreshesIt() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        ChatListApiFixture().use { api ->
            val reads = AtomicInteger()
            api.commandResponse = { request ->
                if (request.path == "/api/chat-threads/$CHAT_PERSONAL/browser") {
                    val first = reads.incrementAndGet() == 1
                    if (first) {
                        entered.countDown()
                        assertTrue(release.await(10, TimeUnit.SECONDS))
                    }
                    jsonResponse(
                        browserSessionWire(name = if (first) "Old browser" else "Current browser"),
                    )
                } else null
            }
            withBrowserCard(api, onCleanup = release::countDown) {
                compose.waitUntil(5_000) { entered.count == 0L }
                compose.onNodeWithTag("browser-session-card").assertIsDisplayed()
                compose.onNodeWithText("Cloud Browser").assertIsDisplayed()
                compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
                release.countDown()
                compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
                compose.waitUntilAtLeastOneExists(hasText("Current browser"), 5_000)
                val colors = resolvePalette(UserPreferencesColorTheme.DEFAULT, false)
                assertStatusColor("Live", colors.primary)
                compose
                    .onNodeWithTag("browser-session-header", useUnmergedTree = true)
                    .assertHeightIsEqualTo(60.dp)
                val trailingIcon =
                    compose.onNodeWithTag("resource-card-trailing-icon", useUnmergedTree = true)
                trailingIcon.assertWidthIsEqualTo(20.dp).assertHeightIsEqualTo(20.dp)
                assertTrue(
                    "Browser trailing icon should render in OnSurfaceVariant",
                    colors.onSurfaceVariant.toArgb() in
                        trailingIcon.captureToImage().toPixelMap().buffer,
                )
                compose
                    .onNodeWithTag("browser-session-card")
                    .assertWidthIsEqualTo(480.dp)
                    .assertHeightIsEqualTo(360.dp)
                compose.onNodeWithText("Old browser").assertDoesNotExist()
            }
        }
    }

    @Test
    fun streamingAndTableLinksKeepTheirBoundariesAndCurrentThreadOpensOriginalUrl() {
        ChatListApiFixture().use { api ->
            api.commandResponse = { request ->
                if (request.path == "/api/chat-threads/$CHAT_PERSONAL/browser")
                    jsonResponse(browserSessionWire())
                else null
            }
            val source = mutableStateOf("/browsers/$CHAT_PERSONAL")
            val streaming = mutableStateOf(true)
            withBrowserCard(
                api,
                content = { cards ->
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
                },
            ) {
                compose.onAllNodesWithTag("browser-session-card").assertCountEquals(0)
                compose.runOnIdle { source.value += " " }
                compose.waitUntilAtLeastOneExists(hasText("Live"), 5_000)
                compose.onNodeWithText("Research browser").assertIsDisplayed()
                compose.onNodeWithTag("browser-session-card").performClick()
                assertOpenedBrowser()
                compose.runOnIdle {
                    streaming.value = false
                    source.value = "| Browser |\n| --- |\n| [Open](/browsers/$CHAT_PERSONAL) |"
                }
                compose.waitUntilNodeCount(hasTestTag("browser-session-card"), 0, 5_000)
                compose.runOnIdle { source.value = "[Open](/browsers/$CHAT_PERSONAL)" }
                compose.waitUntilAtLeastOneExists(hasText("Live"), 5_000)
                compose.onAllNodesWithTag("browser-session-card").assertCountEquals(1)
            }
        }
    }

    @Test
    fun missingSessionRetainsAKeyboardOpenableStoppedCard() {
        val keyboard = InstrumentationRegistry.getInstrumentation()
        keyboard.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            ChatListApiFixture().use { api ->
                api.commandResponse = { request ->
                    if (request.path == "/api/chat-threads/$CHAT_PERSONAL/browser")
                        MockResponse().setResponseCode(404)
                    else null
                }
                withBrowserCard(api, dark = true) {
                    compose.waitUntilAtLeastOneExists(hasText("Stopped"), 5_000)
                    assertStatusColor(
                        "Stopped",
                        resolvePalette(UserPreferencesColorTheme.DEFAULT, true).onSurfaceVariant,
                    )
                    compose.onNodeWithText("Cloud Browser").assertIsDisplayed()
                    compose.onNodeWithTag("browser-session-card").performSemanticsAction(
                        SemanticsActions.RequestFocus,
                    ) {
                        assertTrue(it())
                    }
                    compose
                        .onNodeWithTag("browser-session-card")
                        .assertIsFocused()
                        .performKeyInput { pressKey(Key.Enter) }
                    assertOpenedBrowser()
                }
            }
        } finally {
            keyboard.setInTouchMode(true)
        }
    }

    @Test
    fun screenshotRejectsUnsafeUrlsAndReusesCacheAcrossForegroundAndSignatureRotation() {
        val png =
            Base64.decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGN4X28IAAQAAaCXWPbdAAAAAElFTkSuQmCC",
                Base64.DEFAULT,
            )
        val recordedImages = CopyOnWriteArrayList<RecordedRequest>()
        val secondAttemptEntered = CountDownLatch(1)
        val secondResumeEntered = CountDownLatch(1)
        val secondResumeRelease = CountDownLatch(1)
        val secondAttempts = AtomicInteger(0)
        MockWebServer().use { imageServer ->
            imageServer.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        recordedImages.add(request)
                        if (request.path?.startsWith("/shot-2.png") == true) {
                            when (secondAttempts.incrementAndGet()) {
                                1 -> {
                                    secondAttemptEntered.countDown()
                                    return MockResponse()
                                        .setResponseCode(503)
                                        .setHeader("Retry-After", "60")
                                }
                                2 -> {
                                    secondResumeEntered.countDown()
                                    assertTrue(secondResumeRelease.await(10, TimeUnit.SECONDS))
                                }
                            }
                        }
                        return MockResponse()
                            .setHeader("Content-Type", "image/png")
                            .setBody(Buffer().write(png))
                    }
                }
            imageServer.start()
            val signedFirst = imageServer.url("/shot-1.png?X-Amz-Signature=sig1").toString()
            val rotatedFirst = imageServer.url("/shot-1.png?X-Amz-Signature=sig2").toString()
            val signedSecond = imageServer.url("/shot-2.png?X-Amz-Signature=sig3").toString()
            val currentShot = AtomicReference<String?>("http://cdn.example/insecure.png")
            val currentName = AtomicReference("Unsafe shot")
            ChatListApiFixture().use { api ->
                api.commandResponse = { request ->
                    if (request.path == "/api/chat-threads/$CHAT_PERSONAL/browser")
                        jsonResponse(
                            browserSessionWire(
                                name = currentName.get(),
                                screenshotUrl = currentShot.get(),
                            ),
                        )
                    else null
                }
                val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 4)
                fun screenshotNodes() =
                    compose.onAllNodesWithTag("browser-session-screenshot", useUnmergedTree = true)
                fun screenshotNode() =
                    compose.onNodeWithTag("browser-session-screenshot", useUnmergedTree = true)
                fun emitShot(name: String, url: String?) {
                    currentName.set(name)
                    currentShot.set(url)
                    assertTrue(
                        changes.tryEmit(ChatChanges(browserSessionThreads = setOf(CHAT_PERSONAL))),
                    )
                    compose.waitUntilAtLeastOneExists(hasText(name), 5_000)
                }
                SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
                    ArtifactImageFiles(::testImageContext, transfers).use { images ->
                        withBrowserCard(
                            api,
                            changes = changes,
                            images = images,
                            onCleanup = secondResumeRelease::countDown,
                        ) {
                            compose.waitUntilAtLeastOneExists(hasText("Unsafe shot"), 5_000)
                            screenshotNodes().assertCountEquals(0)
                            assertEquals(0, recordedImages.size)

                            emitShot("First shot", signedFirst)
                            compose.waitUntil(5_000) {
                                screenshotNodes().fetchSemanticsNodes().isNotEmpty()
                            }
                            assertEquals(1, recordedImages.size)
                            assertNull(recordedImages[0].getHeader("Authorization"))
                            assertNull(recordedImages[0].getHeader("Cookie"))

                            currentName.set("Rotated shot")
                            currentShot.set(rotatedFirst)
                            compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
                            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
                            compose.waitUntilAtLeastOneExists(hasText("Rotated shot"), 5_000)
                            screenshotNode().assertIsDisplayed()
                            assertEquals(1, recordedImages.size)

                            emitShot("Second shot", signedSecond)
                            compose.waitUntil(5_000) { secondAttemptEntered.count == 0L }
                            // Canceling a transient screenshot retry must retain the prior bitmap.
                            compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
                            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
                            compose.waitUntil(5_000) { secondResumeEntered.count == 0L }
                            screenshotNode().assertIsDisplayed()
                            secondResumeRelease.countDown()
                            compose.waitUntil(5_000) {
                                recordedImages.size == 3 &&
                                    screenshotNodes().fetchSemanticsNodes().isNotEmpty()
                            }
                            assertEquals("/shot-2.png?X-Amz-Signature=sig3", recordedImages[2].path)

                            emitShot("Cleared shot", null)
                            screenshotNodes().assertCountEquals(0)

                            // Closing workspace image/transfer owners during retirement must cancel
                            // cleanly.
                            images.close()
                            transfers.close()
                            emitShot(
                                "Third shot",
                                imageServer.url("/shot-3.png?X-Amz-Signature=sig4").toString(),
                            )
                        }
                    }
                }
            }
        }
    }

    @Test
    fun authorizationRequiredAndFirstReadFailureStayOpenableAndReportUnavailableBrowser() {
        val colors = resolvePalette(UserPreferencesColorTheme.DEFAULT, false)
        ChatListApiFixture().use { api ->
            val phase = AtomicInteger(0)
            val reads = AtomicInteger(0)
            api.commandResponse = { request ->
                if (request.path == "/api/chat-threads/$CHAT_PERSONAL/browser") {
                    reads.incrementAndGet()
                    when (phase.get()) {
                        0 ->
                            MockResponse()
                                .setResponseCode(403)
                                .setBody("""{"error":{"code":"FORBIDDEN","message":"Denied"}}""")
                        else ->
                            MockResponse()
                                .setResponseCode(403)
                                .setBody(
                                    """{"error":{"code":"BROWSER_AUTHORIZATION_REQUIRED","message":"Enable"}}""",
                                )
                    }
                } else null
            }
            val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 4)
            val unavailableCount = AtomicInteger()
            val provideModel = mutableStateOf(false)
            val block = mutableStateOf(browserBlock())
            withBrowserCard(
                api,
                changes = changes,
                content = { cards ->
                    CompositionLocalProvider(
                        LocalConversationActionCards provides cards.takeIf { provideModel.value },
                        LocalConversationBrowserUnavailable provides
                            {
                                unavailableCount.incrementAndGet()
                            },
                    ) {
                        BrowserSessionCard(block.value)
                    }
                },
            ) {
                assertStatusColor("Couldn’t load browser details.", colors.onSurfaceVariant)
                compose.onNodeWithText("Cloud Browser").assertIsDisplayed()
                compose
                    .onAllNodesWithTag("browser-session-skeleton", useUnmergedTree = true)
                    .assertCountEquals(0)
                compose.onNodeWithTag("browser-session-card").performClick()
                assertOpenedBrowser()

                compose.runOnIdle { provideModel.value = true }
                compose.waitForIdle()
                compose.waitUntil(5_000) {
                    reads.get() >= 1 &&
                        compose
                            .onAllNodes(hasText("Couldn’t load browser details."))
                            .fetchSemanticsNodes()
                            .isNotEmpty()
                }
                assertStatusColor("Couldn’t load browser details.", colors.onSurfaceVariant)
                compose.onNodeWithText("Cloud Browser").assertIsDisplayed()
                compose.onNodeWithTag("browser-session-card").performClick()
                assertOpenedBrowser()

                phase.set(1)
                assertTrue(
                    changes.tryEmit(ChatChanges(browserSessionThreads = setOf(CHAT_PERSONAL))),
                )
                compose.waitUntilAtLeastOneExists(hasText("Authorization required"), 5_000)
                assertStatusColor("Authorization required", colors.error)
                compose.onNodeWithTag("browser-session-card").performClick()
                assertOpenedBrowser()

                // If the link cannot be resolved/opened, notify the conversation Snackbar host.
                compose.runOnIdle {
                    block.value = browserBlock("https://untrusted.example/browsers/$CHAT_PERSONAL")
                }
                compose.onNodeWithTag("browser-session-card").performClick()
                assertEquals(1, unavailableCount.get())
            }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w768dp-h720dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun headerHeightStaysStableAtDoubleFontScaleBetweenSkeletonAndLoadedStatus() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        ChatListApiFixture().use { api ->
            api.commandResponse = { request ->
                if (request.path == "/api/chat-threads/$CHAT_PERSONAL/browser") {
                    entered.countDown()
                    assertTrue(release.await(10, TimeUnit.SECONDS))
                    jsonResponse(browserSessionWire(name = "Cloud Browser"))
                } else null
            }
            withBrowserCard(
                api,
                onCleanup = release::countDown,
                content = { cards ->
                    val baseDensity = LocalDensity.current
                    CompositionLocalProvider(
                        LocalConversationActionCards provides cards,
                        LocalDensity provides Density(baseDensity.density, fontScale = 2f),
                    ) {
                        Box(Modifier.fillMaxWidth()) { BrowserSessionCard(browserBlock()) }
                    }
                },
            ) {
                compose.waitUntil(5_000) { entered.count == 0L }
                compose.waitUntil(5_000) {
                    compose
                        .onAllNodesWithTag("browser-session-skeleton", useUnmergedTree = true)
                        .fetchSemanticsNodes()
                        .isNotEmpty()
                }
                compose
                    .onNodeWithTag("browser-session-skeleton", useUnmergedTree = true)
                    .assert(
                        SemanticsMatcher.expectValue(
                            SemanticsProperties.ContentDescription,
                            listOf("Loading browser details…"),
                        ),
                    )
                val skeletonHeight =
                    compose
                        .onNodeWithTag("browser-session-header", useUnmergedTree = true)
                        .getUnclippedBoundsInRoot()
                        .height

                release.countDown()
                compose.waitUntilAtLeastOneExists(hasText("Live"), 5_000)
                val loadedHeight =
                    compose
                        .onNodeWithTag("browser-session-header", useUnmergedTree = true)
                        .getUnclippedBoundsInRoot()
                        .height
                assertEquals(skeletonHeight, loadedHeight)
            }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w768dp-h720dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun screenshotSnapsOnReducedMotionAndCacheHit() {
        val png =
            Base64.decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGN4X28IAAQAAaCXWPbdAAAAAElFTkSuQmCC",
                Base64.DEFAULT,
            )
        val recordedImages = CopyOnWriteArrayList<RecordedRequest>()
        val downloadEntered = CountDownLatch(1)
        val releaseDownload = CountDownLatch(1)
        MockWebServer().use { imageServer ->
            imageServer.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        recordedImages.add(request)
                        downloadEntered.countDown()
                        assertTrue(releaseDownload.await(10, TimeUnit.SECONDS))
                        return MockResponse()
                            .setHeader("Content-Type", "image/png")
                            .setBody(Buffer().write(png))
                    }
                }
            imageServer.start()
            val signedShot = imageServer.url("/snap-shot.png?X-Amz-Signature=sig1").toString()
            ChatListApiFixture().use { api ->
                api.commandResponse = { request ->
                    if (request.path == "/api/chat-threads/$CHAT_PERSONAL/browser")
                        jsonResponse(browserSessionWire(screenshotUrl = signedShot))
                    else null
                }
                SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
                    ArtifactImageFiles(::testImageContext, transfers).use { images ->
                        val platformScale = mutableFloatStateOf(0f)
                        val screenshotMatcher = hasTestTag("browser-session-screenshot")

                        // Reduced motion snaps even when newly downloaded from the network.
                        withBrowserCard(
                            api,
                            images = images,
                            onCleanup = releaseDownload::countDown,
                            content = { cards ->
                                CompositionLocalProvider(
                                    LocalConversationActionCards provides cards,
                                    LocalPlatformAnimationScale provides platformScale,
                                ) {
                                    Box(Modifier.fillMaxWidth()) {
                                        BrowserSessionCard(browserBlock())
                                    }
                                }
                            },
                        ) {
                            compose.waitUntilAtLeastOneExists(hasText("Live"), 5_000)
                            compose.waitUntil(
                                "Expected screenshot download; recorded=${recordedImages.size}",
                                5_000,
                            ) {
                                downloadEntered.count == 0L
                            }
                            compose.mainClock.autoAdvance = false
                            try {
                                releaseDownload.countDown()
                                compose.waitUntil(5_000) {
                                    compose.mainClock.advanceTimeByFrame()
                                    compose
                                        .onAllNodes(screenshotMatcher, useUnmergedTree = true)
                                        .fetchSemanticsNodes()
                                        .isNotEmpty()
                                }
                                val card = compose.onNodeWithTag("browser-session-card")
                                val firstFrame = card.captureToImage().toPixelMap().buffer.copyOf()
                                compose.mainClock.advanceTimeBy(300)
                                compose.waitForIdle()
                                val settledFrame = card.captureToImage().toPixelMap().buffer
                                assertTrue(
                                    "Expected reduced-motion screenshot to snap to full opacity on frame 1",
                                    firstFrame.contentEquals(settledFrame),
                                )
                            } finally {
                                compose.mainClock.autoAdvance = true
                            }
                        }

                        // Disk cache hit snaps on frame 1 even with normal platform motion scale.
                        compose.activityRule.scenario.recreate()
                        platformScale.floatValue = 1f
                        val mounted = mutableStateOf(false)
                        withBrowserCard(
                            api,
                            images = images,
                            content = { cards ->
                                CompositionLocalProvider(
                                    LocalConversationActionCards provides cards,
                                    LocalPlatformAnimationScale provides platformScale,
                                ) {
                                    Box(Modifier.fillMaxWidth()) {
                                        if (mounted.value) BrowserSessionCard(browserBlock())
                                    }
                                }
                            },
                        ) {
                            compose.mainClock.autoAdvance = false
                            try {
                                compose.runOnUiThread { mounted.value = true }
                                compose.waitUntil(5_000) {
                                    compose.mainClock.advanceTimeByFrame()
                                    compose
                                        .onAllNodes(screenshotMatcher, useUnmergedTree = true)
                                        .fetchSemanticsNodes()
                                        .isNotEmpty()
                                }
                                val card = compose.onNodeWithTag("browser-session-card")
                                val firstFrame = card.captureToImage().toPixelMap().buffer.copyOf()
                                compose.mainClock.advanceTimeBy(300)
                                compose.waitForIdle()
                                val settledFrame = card.captureToImage().toPixelMap().buffer
                                assertTrue(
                                    "Expected cached screenshot to snap to full opacity on frame 1",
                                    firstFrame.contentEquals(settledFrame),
                                )
                                assertEquals(1, recordedImages.size)
                            } finally {
                                compose.mainClock.autoAdvance = true
                            }
                        }
                    }
                }
            }
        }
    }

    private fun assertStatusColor(label: String, expected: Color) {
        val layouts = mutableListOf<TextLayoutResult>()
        compose
            .onNodeWithText(label, useUnmergedTree = true)
            .assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
                assertTrue(it(layouts))
            }
        assertEquals(expected, layouts.single().layoutInput.style.color)
    }
}
