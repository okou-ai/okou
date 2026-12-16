package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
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
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.captureToImage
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
import androidx.compose.ui.unit.dp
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
            val store = ViewModelStore()
            val owner =
                object : ViewModelStoreOwner {
                    override val viewModelStore = store
                }
            try {
                compose.setContent {
                    val cards =
                        androidx.lifecycle.viewmodel.compose.viewModel(
                            viewModelStoreOwner = owner,
                        ) {
                            ConversationActionCards.forTesting { scope ->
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
                    OkouTheme(dark = false) {
                        CompositionLocalProvider(LocalConversationActionCards provides cards) {
                            Box(Modifier.fillMaxWidth()) {
                                BrowserSessionCard(
                                    ConversationActionBlock.BrowserSession(
                                        "/browsers/$CHAT_PERSONAL",
                                        CHAT_PERSONAL,
                                    ),
                                )
                            }
                        }
                    }
                }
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
            } finally {
                release.countDown()
                compose.runOnIdle { store.clear() }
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
            val store = ViewModelStore()
            val owner =
                object : ViewModelStoreOwner {
                    override val viewModelStore = store
                }
            val source = mutableStateOf("/browsers/$CHAT_PERSONAL")
            val streaming = mutableStateOf(true)
            try {
                compose.setContent {
                    val cards =
                        androidx.lifecycle.viewmodel.compose.viewModel(
                            viewModelStoreOwner = owner,
                        ) {
                            ConversationActionCards.forTesting { scope ->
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
                    OkouTheme(dark = false) {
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
                }
                compose.onAllNodesWithTag("browser-session-card").assertCountEquals(0)
                compose.runOnIdle { source.value += " " }
                compose.waitUntilAtLeastOneExists(hasText("Live"), 5_000)
                compose.onNodeWithText("Research browser").assertIsDisplayed()
                compose.onNodeWithTag("browser-session-card").performClick()
                assertEquals(
                    "${ai.okou.android.BuildConfig.WEB_ORIGIN}/browsers/$CHAT_PERSONAL",
                    shadowOf(compose.activity).nextStartedActivity.dataString,
                )
                compose.runOnIdle {
                    streaming.value = false
                    source.value = "| Browser |\n| --- |\n| [Open](/browsers/$CHAT_PERSONAL) |"
                }
                compose.waitUntilNodeCount(hasTestTag("browser-session-card"), 0, 5_000)
                compose.runOnIdle { source.value = "[Open](/browsers/$CHAT_PERSONAL)" }
                compose.waitUntilAtLeastOneExists(hasText("Live"), 5_000)
                compose.onAllNodesWithTag("browser-session-card").assertCountEquals(1)
            } finally {
                compose.runOnIdle { store.clear() }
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
                        okhttp3.mockwebserver.MockResponse().setResponseCode(404)
                    else null
                }
                val store = ViewModelStore()
                val owner =
                    object : ViewModelStoreOwner {
                        override val viewModelStore = store
                    }
                try {
                    compose.setContent {
                        val cards =
                            androidx.lifecycle.viewmodel.compose.viewModel(
                                viewModelStoreOwner = owner,
                            ) {
                                ConversationActionCards.forTesting { scope ->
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
                        OkouTheme(dark = true) {
                            CompositionLocalProvider(LocalConversationActionCards provides cards) {
                                BrowserSessionCard(
                                    ConversationActionBlock.BrowserSession(
                                        "/browsers/$CHAT_PERSONAL",
                                        CHAT_PERSONAL,
                                    ),
                                )
                            }
                        }
                    }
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
                    assertEquals(
                        "${ai.okou.android.BuildConfig.WEB_ORIGIN}/browsers/$CHAT_PERSONAL",
                        shadowOf(compose.activity).nextStartedActivity.dataString,
                    )
                } finally {
                    compose.runOnIdle { store.clear() }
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
                val store = ViewModelStore()
                val owner =
                    object : ViewModelStoreOwner {
                        override val viewModelStore = store
                    }
                SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
                    ArtifactImageFiles(::testImageContext, transfers).use { images ->
                        try {
                            compose.setContent {
                                val cards =
                                    androidx.lifecycle.viewmodel.compose.viewModel(
                                        viewModelStoreOwner = owner,
                                    ) {
                                        ConversationActionCards.forTesting(changes) { scope ->
                                            ConversationActionCardStores(
                                                browserSessions =
                                                    BrowserSessionModel(
                                                        checkNotNull(api.service.browserSessions),
                                                        { throw it },
                                                        scope,
                                                        images,
                                                    ),
                                            )
                                        }
                                    }
                                OkouTheme(dark = false) {
                                    CompositionLocalProvider(
                                        LocalConversationActionCards provides cards,
                                    ) {
                                        BrowserSessionCard(
                                            ConversationActionBlock.BrowserSession(
                                                "/browsers/$CHAT_PERSONAL",
                                                CHAT_PERSONAL,
                                            ),
                                        )
                                    }
                                }
                            }
                            compose.waitUntilAtLeastOneExists(hasText("Unsafe shot"), 5_000)
                            compose
                                .onAllNodesWithTag(
                                    "browser-session-screenshot",
                                    useUnmergedTree = true,
                                )
                                .assertCountEquals(0)
                            assertEquals(0, recordedImages.size)

                            currentName.set("First shot")
                            currentShot.set(signedFirst)
                            assertTrue(
                                changes.tryEmit(
                                    ChatChanges(browserSessionThreads = setOf(CHAT_PERSONAL)),
                                ),
                            )
                            compose.waitUntilAtLeastOneExists(hasText("First shot"), 5_000)
                            compose.waitUntil(5_000) {
                                compose
                                    .onAllNodesWithTag(
                                        "browser-session-screenshot",
                                        useUnmergedTree = true,
                                    )
                                    .fetchSemanticsNodes()
                                    .isNotEmpty()
                            }
                            assertEquals(1, recordedImages.size)
                            assertNull(recordedImages[0].getHeader("Authorization"))
                            assertNull(recordedImages[0].getHeader("Cookie"))

                            currentName.set("Rotated shot")
                            currentShot.set(rotatedFirst)
                            compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
                            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
                            compose.waitUntilAtLeastOneExists(hasText("Rotated shot"), 5_000)
                            compose
                                .onNodeWithTag(
                                    "browser-session-screenshot",
                                    useUnmergedTree = true,
                                )
                                .assertIsDisplayed()
                            assertEquals(1, recordedImages.size)

                            currentName.set("Second shot")
                            currentShot.set(signedSecond)
                            assertTrue(
                                changes.tryEmit(
                                    ChatChanges(browserSessionThreads = setOf(CHAT_PERSONAL)),
                                ),
                            )
                            compose.waitUntilAtLeastOneExists(hasText("Second shot"), 5_000)
                            compose.waitUntil(5_000) { secondAttemptEntered.count == 0L }
                            // Canceling a transient screenshot retry must retain the prior bitmap.
                            compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
                            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
                            compose.waitUntil(5_000) { secondResumeEntered.count == 0L }
                            compose
                                .onNodeWithTag(
                                    "browser-session-screenshot",
                                    useUnmergedTree = true,
                                )
                                .assertIsDisplayed()
                            secondResumeRelease.countDown()
                            compose.waitUntil(5_000) {
                                recordedImages.size == 3 &&
                                    compose
                                        .onAllNodesWithTag(
                                            "browser-session-screenshot",
                                            useUnmergedTree = true,
                                        )
                                        .fetchSemanticsNodes()
                                        .isNotEmpty()
                            }
                            assertEquals("/shot-2.png?X-Amz-Signature=sig3", recordedImages[2].path)

                            currentName.set("Cleared shot")
                            currentShot.set(null)
                            assertTrue(
                                changes.tryEmit(
                                    ChatChanges(browserSessionThreads = setOf(CHAT_PERSONAL)),
                                ),
                            )
                            compose.waitUntilAtLeastOneExists(hasText("Cleared shot"), 5_000)
                            compose
                                .onAllNodesWithTag(
                                    "browser-session-screenshot",
                                    useUnmergedTree = true,
                                )
                                .assertCountEquals(0)

                            // Closing workspace image/transfer owners during retirement must cancel
                            // cleanly.
                            images.close()
                            transfers.close()
                            currentName.set("Third shot")
                            currentShot.set(
                                imageServer.url("/shot-3.png?X-Amz-Signature=sig4").toString(),
                            )
                            assertTrue(
                                changes.tryEmit(
                                    ChatChanges(browserSessionThreads = setOf(CHAT_PERSONAL)),
                                ),
                            )
                            compose.waitUntilAtLeastOneExists(hasText("Third shot"), 5_000)
                        } finally {
                            secondResumeRelease.countDown()
                            compose.runOnIdle { store.clear() }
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
            val store = ViewModelStore()
            val owner =
                object : ViewModelStoreOwner {
                    override val viewModelStore = store
                }
            val unavailableCount = AtomicInteger()
            val provideModel = mutableStateOf(false)
            val block =
                mutableStateOf(
                    ConversationActionBlock.BrowserSession(
                        "/browsers/$CHAT_PERSONAL",
                        CHAT_PERSONAL,
                    ),
                )
            try {
                compose.setContent {
                    val cards =
                        androidx.lifecycle.viewmodel.compose.viewModel(
                            viewModelStoreOwner = owner,
                        ) {
                            ConversationActionCards.forTesting(changes) { scope ->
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
                    OkouTheme(dark = false) {
                        CompositionLocalProvider(
                            LocalConversationActionCards provides
                                cards.takeIf { provideModel.value },
                            LocalConversationBrowserUnavailable provides
                                {
                                    unavailableCount.incrementAndGet()
                                },
                        ) {
                            BrowserSessionCard(block.value)
                        }
                    }
                }
                assertStatusColor("Couldn’t load browser details.", colors.onSurfaceVariant)
                compose.onNodeWithText("Cloud Browser").assertIsDisplayed()
                compose
                    .onAllNodesWithTag("browser-session-skeleton", useUnmergedTree = true)
                    .assertCountEquals(0)
                compose.onNodeWithTag("browser-session-card").performClick()
                assertEquals(
                    "${ai.okou.android.BuildConfig.WEB_ORIGIN}/browsers/$CHAT_PERSONAL",
                    shadowOf(compose.activity).nextStartedActivity.dataString,
                )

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
                assertEquals(
                    "${ai.okou.android.BuildConfig.WEB_ORIGIN}/browsers/$CHAT_PERSONAL",
                    shadowOf(compose.activity).nextStartedActivity.dataString,
                )

                phase.set(1)
                assertTrue(
                    changes.tryEmit(ChatChanges(browserSessionThreads = setOf(CHAT_PERSONAL))),
                )
                compose.waitUntilAtLeastOneExists(hasText("Authorization required"), 5_000)
                assertStatusColor("Authorization required", colors.error)
                compose.onNodeWithTag("browser-session-card").performClick()
                assertEquals(
                    "${ai.okou.android.BuildConfig.WEB_ORIGIN}/browsers/$CHAT_PERSONAL",
                    shadowOf(compose.activity).nextStartedActivity.dataString,
                )

                // If the link cannot be resolved/opened, notify the conversation Snackbar host.
                compose.runOnIdle {
                    block.value =
                        ConversationActionBlock.BrowserSession(
                            "https://untrusted.example/browsers/$CHAT_PERSONAL",
                            CHAT_PERSONAL,
                        )
                }
                compose.onNodeWithTag("browser-session-card").performClick()
                assertEquals(1, unavailableCount.get())
            } finally {
                compose.runOnIdle { store.clear() }
            }
        }
    }

    @Test
    fun screenshotLoadsWhenModelAttachesAndAfterSiblingActivationEvictsCachedWidth() {
        val png =
            Base64.decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGN4X28IAAQAAaCXWPbdAAAAAElFTkSuQmCC",
                Base64.DEFAULT,
            )
        val siblingThread = "55555555-5555-4555-8555-555555555555"
        MockWebServer().use { imageServer ->
            imageServer.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse =
                        MockResponse()
                            .setHeader("Content-Type", "image/png")
                            .setBody(Buffer().write(png))
                }
            imageServer.start()
            val shotUrl = imageServer.url("/retained-width.png?X-Amz-Signature=sig1").toString()
            ChatListApiFixture().use { api ->
                api.commandResponse = { request ->
                    when (request.path) {
                        "/api/chat-threads/$CHAT_PERSONAL/browser" ->
                            jsonResponse(
                                browserSessionWire(
                                    name = "Primary browser",
                                    screenshotUrl = shotUrl,
                                ),
                            )
                        "/api/chat-threads/$siblingThread/browser" ->
                            jsonResponse(
                                browserSessionWire(threadId = siblingThread, name = "Sibling"),
                            )
                        else -> null
                    }
                }
                val store = ViewModelStore()
                val owner =
                    object : ViewModelStoreOwner {
                        override val viewModelStore = store
                    }
                val provideModel = mutableStateOf(false)
                lateinit var browserModel: BrowserSessionModel
                SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
                    ArtifactImageFiles(::testImageContext, transfers).use { images ->
                        try {
                            compose.setContent {
                                val cards =
                                    androidx.lifecycle.viewmodel.compose.viewModel(
                                        viewModelStoreOwner = owner,
                                    ) {
                                        ConversationActionCards.forTesting { scope ->
                                            ConversationActionCardStores(
                                                browserSessions =
                                                    BrowserSessionModel(
                                                        checkNotNull(api.service.browserSessions),
                                                        { throw it },
                                                        scope,
                                                        images,
                                                    ),
                                            )
                                        }
                                    }
                                browserModel = checkNotNull(cards.browserSessions)
                                OkouTheme(dark = false) {
                                    CompositionLocalProvider(
                                        LocalConversationActionCards provides
                                            cards.takeIf { provideModel.value },
                                    ) {
                                        BrowserSessionCard(
                                            ConversationActionBlock.BrowserSession(
                                                "/browsers/$CHAT_PERSONAL",
                                                CHAT_PERSONAL,
                                            ),
                                        )
                                    }
                                }
                            }
                            // Measure layout while model is null, then attach model without resize.
                            compose.waitForIdle()
                            compose.runOnIdle { provideModel.value = true }
                            compose.waitUntilAtLeastOneExists(hasText("Primary browser"), 5_000)
                            compose.waitUntil(5_000) {
                                compose
                                    .onAllNodesWithTag(
                                        "browser-session-screenshot",
                                        useUnmergedTree = true,
                                    )
                                    .fetchSemanticsNodes()
                                    .isNotEmpty()
                            }

                            // Pause primary card, activate sibling to evict hidden width, then
                            // resume primary card at the exact same layout size.
                            compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
                            compose.runOnUiThread {
                                browserModel.activate(siblingThread)
                                browserModel.deactivate(siblingThread)
                            }
                            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
                            compose.waitUntilAtLeastOneExists(hasText("Primary browser"), 5_000)
                            compose.waitUntil(5_000) {
                                compose
                                    .onAllNodesWithTag(
                                        "browser-session-screenshot",
                                        useUnmergedTree = true,
                                    )
                                    .fetchSemanticsNodes()
                                    .isNotEmpty()
                            }
                            compose
                                .onNodeWithTag("browser-session-screenshot", useUnmergedTree = true)
                                .assertIsDisplayed()
                        } finally {
                            compose.runOnIdle { store.clear() }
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
