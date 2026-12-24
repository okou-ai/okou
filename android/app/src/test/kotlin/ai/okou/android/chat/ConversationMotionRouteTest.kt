package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.R
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.*
import ai.okou.android.artifacts.ArtifactProblem
import ai.okou.android.artifacts.InlineArtifactImages
import ai.okou.android.artifacts.artifactProblem
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.designsystem.foundations.OkouMotion
import ai.okou.android.stateDesc
import android.content.Context
import android.os.Looper
import android.view.ViewGroup
import android.widget.ImageView
import androidx.activity.ComponentActivity
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.core.view.descendants
import androidx.lifecycle.*
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.testing.TestLifecycleOwner
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ConversationMotionRouteTest : ComposeRuleFixture {
    private val scale = mutableFloatStateOf(1f)

    @get:Rule
    override val compose =
        createAndroidComposeRule<ComponentActivity>(
            ComposeUiTestConfig(TestMotionDurationScale(scale)),
        )
    @get:Rule val temporary = TemporaryFolder()

    private val service = HistoryService()
    private val ownerJob = SupervisorJob()
    private val scope = CoroutineScope(ownerJob + Dispatchers.Main.immediate)
    private val controlsStore = ViewModelStore()
    private val heldControls = mutableStateOf<ConversationRunControls?>(null)
    private var latestControls: ConversationRunControls? = null
    private lateinit var model: ConversationHistoryModel
    private lateinit var cache: ChatCacheStore
    private lateinit var lease: ChatCacheStore.Lease

    @Test
    fun shortTranscriptLiftsOnlyLiveRowsAndUpdatesDirectlyAtZeroScale() {
        open(1)
        val first = row(1).bounds()
        compose.runWithManualClock {
            // History can advance before the displayed projection.
            holdControls(true)
            publish(2)
            advanceFrame()
            row(2).assertDoesNotExist()
            holdControls(false)
            val entering = appear(2)
            val before = entering.bounds().top
            advance(224)
            val after = entering.bounds().top
            assertTrue("Expected the live reply to lift from $before to $after", before > after)
            assertEquals(first, row(1).bounds())

            assertAppearsFixed(3, realtime = false)
            compose.runOnIdle { scale.floatValue = 0f }
            advanceFrame()
            assertAppearsFixed(4)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun followingRowsGlideButAnOlderReadingPositionKeepsItsOffset() {
        open(10)
        val newest = row(10)
        val previousTop = newest.bounds().top
        compose.runWithManualClock {
            publish(11)
            appear(11)
            val enteringTop = newest.bounds().top
            advance(224)
            val settledTop = newest.bounds().top
            assertTrue(
                "Expected $enteringTop to glide from $previousTop toward $settledTop",
                enteringTop > settledTop,
            )
        }

        scrollTo(4)
        val anchor = row(8).assertIsDisplayed()
        val oldPosition = anchor.bounds()
        compose.runWithManualClock {
            publish(12)
            awaitNode(
                hasTestTag("conversation_jump") and
                    hasContentDescription(
                        compose.activity.getString(R.string.conversation_new_reply),
                    ),
            )
            assertEquals(oldPosition, anchor.bounds())
            advance(224)
            assertEquals(oldPosition, anchor.bounds())
        }
    }

    @Test
    fun workingHeaderStaysWithItsDisplayedPromptUntilTheTerminalReplyIsPresented() {
        compose.runWithManualClock {
            open(1, running = true)
            val working = label(R.string.conversation_processing).assertIsDisplayed()
            val bounds = avatar().displayedBounds()
            assertEquals(0, avatarImageViewCount())
            val rest = avatarPixels()
            assertAvatarAnimates()
            holdControls(true)
            publish(2)
            advanceFrame()
            row(2).assertDoesNotExist()
            working.assertIsDisplayed()
            assertEquals(bounds, avatar().displayedBounds())

            holdControls(false)
            appear(2)
            nextFrameAndSettle()
            working.assertDoesNotExist()
            // The newest avatar keeps moving after its run ends without restarting to rest.
            assertEquals(bounds, avatar().assertIsDisplayed().bounds())
            assertEquals(0, avatarImageViewCount())
            assertFalse(
                "Expected continuous handoff instead of resetting to the initial frame",
                rest.contentEquals(avatarPixels()),
            )
            assertAvatarAnimates()
        }
    }

    @Test
    fun activeAvatarResumesWithTheActivityAndStopsWhenMotionIsDisabled() {
        compose.runWithManualClock {
            open(1, running = true)
            val bounds = avatar().displayedBounds()
            assertEquals(0, avatarImageViewCount())
            val beforeStop = assertAvatarAnimates()
            val scenario = compose.activityRule.scenario
            scenario.moveToState(Lifecycle.State.CREATED)
            try {
                advance(2_000)
            } finally {
                scenario.moveToState(Lifecycle.State.RESUMED)
            }
            nextFrameAndSettle()
            assertTrue(
                "Expected avatar playback to stay frozen while the Activity is stopped",
                beforeStop.contentEquals(avatarPixels()),
            )
            assertAvatarAnimates()

            compose.runOnIdle { Snapshot.withMutableSnapshot { scale.floatValue = 0f } }
            nextFrameAndSettle()
            assertEquals(bounds, avatar().displayedBounds())
            assertEquals(0, avatarImageViewCount())
            assertAvatarStill()
        }
    }

    @Test
    fun growingFirstReplyKeepsItsTopAndPlacesTheStatusOnTheSameFrame() {
        compose.runWithManualClock {
            open(1, running = true)
            val before = avatar().displayedBounds()
            val footer = label(R.string.conversation_processing)
            val opening = "Opening paragraph"
            assertEquals(0, avatarImageViewCount())
            val rest = avatarPixels()
            assertAvatarAnimates()
            streamChunk(0, opening)
            assertEquals(before, avatar().displayedBounds())
            assertEquals(0, avatarImageViewCount())
            assertFalse(
                "Expected streaming reply handoff to preserve animation progress",
                rest.contentEquals(avatarPixels()),
            )
            val body = text(opening)
            val enteringTop = body.bounds().top
            val firstStatus = footer.bounds()
            advance(224)
            assertTrue(enteringTop > body.bounds().top)
            assertEquals(firstStatus, footer.bounds())

            val reply = row(2)
            val steadyTop = reply.bounds().top
            for (index in 1L..2L) {
                val oldStatusTop = footer.bounds().top
                val paragraph = "Next paragraph $index"
                streamChunk(index, "\n\n$paragraph", visibleText = paragraph)
                assertEquals("chunk $index top", steadyTop, reply.bounds().top)
                val grownStatus = footer.bounds()
                assertTrue("chunk $index status grew", grownStatus.top > oldStatusTop)
                advanceFrame()
                assertEquals("chunk $index frame top", steadyTop, reply.bounds().top)
                assertEquals("chunk $index frame status", grownStatus, footer.bounds())
            }
            assertAvatarAnimates()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun replyAvatarStopsOutsideTheViewportAndRestartsOnReturn() {
        compose.runWithManualClock {
            open(1, running = true)
            streamChunk(0, "Opening paragraph")
            assertEquals(0, avatarImageViewCount())
            assertAvatarAnimates()

            // Keep the reply itself on screen while its header leaves the viewport.
            streamChunk(
                1,
                (1..12).joinToString("") { "\n\nParagraph $it" },
                visibleText = "Paragraph 12",
            )
            assertDisplayed("Paragraph 12")
            avatar().assertExists().assertIsNotDisplayed()
            assertEquals(0, avatarImageViewCount())
            advanceAndSettle(2_000)

            // The reversed list starts with the end spacer, activity, reply and prompt.
            scrollTo(3)
            nextFrameAndSettle()
            row(1).assertIsDisplayed()
            avatar().assertIsDisplayed()
            assertEquals(0, avatarImageViewCount())
            assertAvatarAnimates()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun latestAssistantAvatarAnimatesWhileEarlierGroupsStayStaticAndPauseDuringScroll() {
        compose.runWithManualClock {
            open(10)
            assertEquals(0, avatarImageViewCount())
            val earlierAvatar =
                node(hasTestTag("conversation_reply_avatar") and inTag("message_${eventId(9)}"))
                    .assertIsDisplayed()
            val latestAvatar =
                node(hasTestTag("conversation_reply_avatar") and inTag("message_${eventId(10)}"))
                    .assertIsDisplayed()
            val conversation = tag("conversation")
            val earlierBefore = avatarPixels(earlierAvatar)
            assertAvatarAnimates(latestAvatar)
            assertTrue(
                "Expected earlier assistant group avatar to remain static",
                earlierBefore.contentEquals(avatarPixels(earlierAvatar)),
            )

            conversation.performTouchInput {
                down(center)
                moveBy(Offset(x = 0f, y = 22.dp.toPx()))
            }
            try {
                nextFrameAndSettle()
                latestAvatar.assertIsDisplayed()
                assertAvatarStill(latestAvatar)
            } finally {
                conversation.performTouchInput { cancel() }
            }
            nextFrameAndSettle()
            latestAvatar.assertIsDisplayed()
            assertAvatarAnimates(latestAvatar)
        }
    }

    @Test
    fun replyAvatarPlaybackFollowsFramesAndPausesOnScrollOffscreenLifecycleAndReducedMotion() {
        val scrolling = mutableStateOf(false)
        val reduced = mutableStateOf(false)
        val interactive = mutableStateOf(true)
        val showPrimary = mutableStateOf(true)
        val showReplacement = mutableStateOf(false)
        lateinit var lifecycle: TestLifecycleOwner
        lateinit var playback: ReplyAvatarPlayback
        lateinit var greetingPlayback: ReplyAvatarPlayback
        compose.runWithManualClock {
            compose.setOkouContent {
                lifecycle = remember { TestLifecycleOwner(Lifecycle.State.STARTED) }
                playback = remember {
                    ReplyAvatarPlayback(
                        isScrolling = { scrolling.value },
                        isReducedMotion = { reduced.value },
                    )
                }
                CompositionLocalProvider(
                    LocalLifecycleOwner provides lifecycle,
                    LocalDestinationInteractive provides interactive.value,
                ) {
                    greetingPlayback = rememberReplyAvatarPlayback()
                    LaunchedEffect(playback, lifecycle) {
                        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                            playback.playWhileVisible()
                        }
                    }
                    Column {
                        OkouAvatar(ReplyAvatarSize, playback = greetingPlayback)
                        if (showPrimary.value) {
                            OkouAvatar(
                                ReplyAvatarSize,
                                Modifier.testTag("avatar_primary"),
                                playback = playback,
                            )
                        }
                        if (showReplacement.value) OkouAvatar(ReplyAvatarSize, playback = playback)
                    }
                }
            }

            fun updateState(block: () -> Unit) {
                compose.runOnIdle { Snapshot.withMutableSnapshot(block) }
                nextFrameAndSettle()
            }

            compose.mainClock.advanceTimeUntil(500) {
                playback.elapsedNanos > 0L && greetingPlayback.elapsedNanos > 0L
            }
            val baseline = playback.elapsedNanos
            // Playback advances on every frame without an artificial frame-rate cap.
            nextFrameAndSettle()
            val afterFirstFrame = playback.elapsedNanos
            assertTrue(
                "Expected frame 1 to advance playback: $baseline -> $afterFirstFrame",
                afterFirstFrame > baseline,
            )
            nextFrameAndSettle()
            val afterSecondFrame = playback.elapsedNanos
            assertTrue(
                "Expected frame 2 to advance playback: $afterFirstFrame -> $afterSecondFrame",
                afterSecondFrame > afterFirstFrame,
            )
            assertAvatarAnimates(tag("avatar_primary"))

            // Overlapping host handoff preserves elapsed time without restarting.
            val beforeHandoff = playback.elapsedNanos
            updateState { showReplacement.value = true }
            updateState { showPrimary.value = false }
            advanceAndSettle(100)
            val afterHandoff = playback.elapsedNanos
            assertTrue(afterHandoff > beforeHandoff)

            // Active scroll pauses ticks and resumes where it left off.
            updateState { scrolling.value = true }
            val pausedScroll = playback.elapsedNanos
            advanceAndSettle(1_000)
            assertEquals(pausedScroll, playback.elapsedNanos)
            updateState { scrolling.value = false }
            advanceAndSettle(100)
            assertTrue(
                "Expected scroll resume: $pausedScroll -> ${playback.elapsedNanos}",
                playback.elapsedNanos > pausedScroll,
            )
            assertTrue(playback.elapsedNanos < pausedScroll + 500_000_000L)

            // Activity stop (CREATED) pauses ticks and resumes on STARTED.
            updateState { lifecycle.currentState = Lifecycle.State.CREATED }
            val pausedStop = playback.elapsedNanos
            advanceAndSettle(1_000)
            assertEquals(pausedStop, playback.elapsedNanos)
            updateState { lifecycle.currentState = Lifecycle.State.STARTED }
            advanceAndSettle(100)
            assertTrue(playback.elapsedNanos > pausedStop)

            // Removing all visible hosts pauses ticks and resumes when visible again.
            updateState { showReplacement.value = false }
            val pausedOffscreen = playback.elapsedNanos
            advanceAndSettle(1_000)
            assertEquals(pausedOffscreen, playback.elapsedNanos)
            updateState { showPrimary.value = true }
            advanceAndSettle(100)
            assertTrue(playback.elapsedNanos > pausedOffscreen)

            // Back-stacked NavDisplay underlays pause even while lifecycle remains STARTED.
            updateState { interactive.value = false }
            val pausedUnderlay = greetingPlayback.elapsedNanos
            assertTrue(pausedUnderlay > 0L)
            advanceAndSettle(1_000)
            assertEquals(pausedUnderlay, greetingPlayback.elapsedNanos)
            updateState { interactive.value = true }
            advanceAndSettle(100)
            assertTrue(greetingPlayback.elapsedNanos > pausedUnderlay)

            // Reduced motion resets playback to the rest pose and stops ticking.
            updateState { reduced.value = true }
            assertEquals(0L, playback.elapsedNanos)
            advanceAndSettle(500)
            assertEquals(0L, playback.elapsedNanos)
        }

        // Verify keyframe evaluation matches avd_okou_idle_avatar.xml and wraps cleanly at 0 and 1.
        val rest = evaluateOkouIdlePose(0f)
        assertEquals(1f, rest.breathingScaleX, 1e-4f)
        assertEquals(1f, rest.breathingScaleY, 1e-4f)
        assertEquals(0f, rest.headFloatY, 1e-4f)
        assertEquals(0f, rest.headTurnDeg, 1e-4f)
        assertEquals(0f, rest.backHairDeg, 1e-4f)
        assertEquals(0f, rest.bunBounceDeg, 1e-4f)
        assertEquals(1f, rest.bunScaleX, 1e-4f)
        assertEquals(1f, rest.bunScaleY, 1e-4f)
        assertEquals(0f, rest.faceIdleX, 1e-4f)
        assertEquals(0f, rest.faceIdleY, 1e-4f)
        assertEquals(1f, rest.eyeBlinkScaleY, 1e-4f)
        assertEquals(0f, rest.smileDeg, 1e-4f)
        assertEquals(0f, rest.fringeDeg, 1e-4f)
        assertEquals(rest, evaluateOkouIdlePose(1f))

        assertEquals(-3.8f, evaluateOkouIdlePose(0.18f).headTurnDeg, 1e-4f)
        assertEquals(3.8f, evaluateOkouIdlePose(0.68f).headTurnDeg, 1e-4f)
        assertEquals(0.09f, evaluateOkouIdlePose(0.246f).eyeBlinkScaleY, 1e-4f)
        assertEquals(0.09f, evaluateOkouIdlePose(0.671f).eyeBlinkScaleY, 1e-4f)
        assertEquals(0.09f, evaluateOkouIdlePose(0.741f).eyeBlinkScaleY, 1e-4f)

        val quarter = evaluateOkouIdlePose(0.25f)
        assertEquals(1.008f, quarter.breathingScaleX, 1e-4f)
        assertEquals(1.045f, quarter.breathingScaleY, 1e-4f)
        assertEquals(-4.2f, quarter.headFloatY, 1e-4f)
        assertEquals(1.8f, quarter.backHairDeg, 1e-4f)
        assertEquals(4.2f, quarter.bunBounceDeg, 1e-4f)
        assertEquals(0.98f, quarter.bunScaleX, 1e-4f)
        assertEquals(1.025f, quarter.bunScaleY, 1e-4f)
        assertEquals(-2f, quarter.faceIdleX, 1e-4f)
        assertEquals(-0.7f, quarter.faceIdleY, 1e-4f)
        assertEquals(0.09f, quarter.eyeBlinkScaleY, 1e-4f)
        assertEquals(-1.2f, quarter.smileDeg, 1e-4f)
        assertEquals(0.65f, quarter.fringeDeg, 1e-4f)

        val threeQuarter = evaluateOkouIdlePose(0.75f)
        assertEquals(-1.7f, threeQuarter.backHairDeg, 1e-4f)
        assertEquals(-3.8f, threeQuarter.bunBounceDeg, 1e-4f)
        assertEquals(1.02f, threeQuarter.bunScaleX, 1e-4f)
        assertEquals(0.985f, threeQuarter.bunScaleY, 1e-4f)
        assertEquals(2f, threeQuarter.faceIdleX, 1e-4f)
        assertEquals(0.3f, threeQuarter.faceIdleY, 1e-4f)
        assertEquals(1.2f, threeQuarter.smileDeg, 1e-4f)
        assertEquals(-0.65f, threeQuarter.fringeDeg, 1e-4f)
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun streamGrowthFollowsTheEndAndPreservesAnOlderReadingPosition() {
        open(10, running = true)
        val footer = label(R.string.conversation_processing)
        compose.runWithManualClock {
            streamChunk(0, "Opening paragraph")
            advance(224)
            val atEnd = footer.bounds()
            streamChunk(1, "\n\nMore output", visibleText = "More output")
            assertDisplayed("More output")
            assertEquals(atEnd, footer.bounds())
        }

        scrollTo(6)
        val anchor = row(7).assertIsDisplayed()
        val oldPosition = anchor.bounds()
        streamChunk(2, "\n\nOutput below the viewport", visibleText = null)
        waitIdle(5_000) {
            val block = latestControls?.output?.messages?.singleOrNull()?.blocks?.singleOrNull()
            block?.text?.endsWith("Output below the viewport") == true
        }
        assertEquals(oldPosition, anchor.bounds())
    }

    @Test
    fun onlyNewlyArrivedUsageFadesIn() {
        val run = mutableStateOf("cold")
        val result = mutableStateOf<RunUsageResult?>(null)
        val zero = RunUsageResult(1, SettledRunUsage(CanonicalInteger1, 0, "settled", emptyList()))
        compose.setOkouContent {
            CompositionLocalProvider(LocalPlatformAnimationScale provides scale) {
                Box(Modifier.background(Color.White)) {
                    ConversationReplyActions(
                        actions =
                            ResolvedTurnActions(
                                usageRunId = run.value,
                                usageResult = result.value,
                            ),
                    )
                }
            }
        }
        val row = tag("conversation_reply_actions")
        fun darkestPixel() =
            row.captureToImage().toPixelMap().buffer.minOf { android.graphics.Color.red(it) }

        fun display(id: String, next: RunUsageResult?) {
            compose.runOnIdle {
                run.value = id
                result.value = next
            }
            // Anchor each sample to the frame that applies the result, not the state write.
            repeat(5) {
                nextFrameAndSettle()
                val present = hasAny(hasText("0"))
                if (present == (next?.usage != null)) return
            }
            error("The credit action did not update for $id")
        }

        fun assertFadeIn(id: String): Int {
            display(id, zero)
            advance(64)
            val entering = darkestPixel()
            advance(150)
            val settled = darkestPixel()
            assertTrue(
                "Expected a fade for $id from 255 through $entering to $settled",
                entering in (settled + 1)..254,
            )
            return settled
        }

        advance(300)
        assertEquals(255, darkestPixel())
        compose.runWithManualClock {
            val settled = assertFadeIn("cold")

            display("late", RunUsageResult(0, null))
            row.assertDoesNotExist()
            assertEquals(settled, assertFadeIn("late"))

            display("pending", null)
            display("cached", zero)
            assertEquals(settled, darkestPixel())

            scale.floatValue = 0f
            display("no-motion", null)
            display("no-motion", zero)
            assertEquals(settled, darkestPixel())
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h780dp-420dpi")
    fun usageKeepsOtherActionsInPlaceAtLargeFontScale() {
        val result = mutableStateOf<RunUsageResult?>(null)
        val reply = testReply("Ready.", runId = "run")
        compose.setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f),
            ) {
                OkouTheme {
                    ConversationReplyActions(
                        actions =
                            ResolvedTurnActions(
                                copyReply = listOf(reply),
                                shareReplyId = reply.id,
                                usageRunId = reply.runId,
                                usageResult = result.value,
                            ),
                        onShare = { true },
                    )
                }
            }
        }
        fun bounds() =
            listOf(
                    tag("conversation_reply_actions"),
                    desc("Copy reply"),
                    desc("Share reply"),
                )
                .map { it.bounds() }

        val pending = bounds()
        compose.runOnIdle { result.value = RunUsageResult(0, null) }
        desc("Credit usage").assertDoesNotExist()
        assertEquals(pending, bounds())

        val usage = SettledRunUsage(CanonicalInteger1, 148, "settled", emptyList())
        compose.runOnIdle { result.value = RunUsageResult(1, usage) }
        desc("Credit usage").assertIsDisplayed()
        assertEquals(pending, bounds())
    }

    @Test
    fun mermaidSourceToggleSnapsWhenPlatformMotionIsDisabled() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val renderer = ConversationMermaidRenderer(context)
        val source =
            checkNotNull(
                conversationMarkdownCode(
                    "```mermaid\nflowchart LR\n  A[Draft] --> B[Review]\n  B --> C[Publish]\n```\n",
                    "0",
                ),
            )
        // Keep Compose's MotionDurationScale at 1f so only rememberReducedMotion() disables size
        // animation via LocalPlatformAnimationScale.
        scale.floatValue = 1f
        val platformScale = mutableFloatStateOf(0f)
        compose.setOkouContent {
            CompositionLocalProvider(
                LocalPlatformAnimationScale provides platformScale,
                LocalDestinationInteractive provides true,
            ) {
                Box(Modifier.width(360.dp)) {
                    ConversationCodeCard(
                        source = source,
                        body =
                            ConversationCodeBody(
                                reader =
                                    ConversationCodeActions(
                                        open = null,
                                        returning = null,
                                        restored = {},
                                        feedback = {},
                                        mermaid = renderer,
                                    ),
                                messageId = "msg-1",
                                index = 0,
                                restoreReply = {},
                            ),
                        path = "0",
                    )
                }
            }
        }
        compose.waitUntilAtLeastOneExists(hasText("Diagram source"), 10_000)
        val card = tag("conversation_diagram")
        val collapsedHeight = card.bounds().height

        compose.runWithManualClock {
            text("Diagram source").performClick()
            nextFrameAndSettle()
            val snappedHeight = card.bounds().height
            advanceAndSettle(400)
            val settledHeight = card.bounds().height
            assertTrue(
                "Expected Mermaid source toggle to grow the card ($collapsedHeight -> $settledHeight)",
                settledHeight > collapsedHeight,
            )
            assertEquals(settledHeight, snappedHeight)
        }
    }

    @Test
    fun galleryStripFadesBothWaysWhenTheItemCountCrossesOne() {
        ChatListApiFixture().use { api ->
            // Keep the previews empty so image loading cannot change the sampled pixels.
            api.interceptCommand {
                jsonResponse("""{"error":{"code":"NOT_FOUND","message":"Unavailable"}}""")
                    .setResponseCode(404)
            }
            val images = InlineArtifactImages(api.service.artifacts, scope) { artifactProblem(it) }
            val artifacts = testArtifactActions(images = images, threadId = CHAT_PERSONAL)
            val items =
                listOf(
                    MarkdownMediaItem(
                        "/artifacts/aaaaaaaaaa.png",
                        "First",
                        "first",
                        imageRatio = 1.0,
                    ),
                    MarkdownMediaItem(
                        "/artifacts/bbbbbbbbbb.png",
                        "Second",
                        "second",
                        imageRatio = 1.0,
                    ),
                )
            val platformScale = mutableFloatStateOf(1f)
            var multiple by mutableStateOf(false)
            compose.setOkouContent {
                CompositionLocalProvider(LocalPlatformAnimationScale provides platformScale) {
                    // Let the outer box take the window constraints. Capture exactly the square
                    // and the row's space even when there is only one image.
                    Box(Modifier.background(Color.White)) {
                        Box(Modifier.width(240.dp).height(304.dp).testTag("gallery")) {
                            ConversationMediaGallery(
                                if (multiple) items else items.take(1),
                                artifacts,
                                links = null,
                            )
                        }
                    }
                }
            }
            waitExists(
                hasContentDescription("First") and
                    SemanticsMatcher.expectValue(
                        SemanticsProperties.StateDescription,
                        "Image unavailable",
                    ),
            )
            fun stripPixels(): IntArray {
                val pixels = tag("gallery").captureToImage().toPixelMap()
                return pixels.buffer.copyOfRange(pixels.width * pixels.width, pixels.buffer.size)
            }
            fun toggle() {
                compose.runOnIdle { multiple = !multiple }
                // Start sampling on the frame that applies the new item count.
                repeat(5) {
                    advanceFrame()
                    compose.waitForIdle()
                    val present =
                        compose
                            .onAllNodesWithContentDescription("Second")
                            .fetchSemanticsNodes()
                            .isNotEmpty()
                    if (present == multiple) return
                }
                error("Thumbnail semantics did not follow the item count")
            }
            val hidden = stripPixels()
            val entering = compose.runWithManualClockResult {
                toggle()
                advance(64)
                stripPixels()
            }
            desc("Second").assertIsDisplayed()
            val shown = stripPixels()
            assertFalse("No thumbnails in the sample", shown.contentEquals(hidden))
            fun assertFading(phase: String, frame: IntArray) {
                assertFalse("$phase was fully hidden", frame.contentEquals(hidden))
                assertFalse("$phase was fully visible", frame.contentEquals(shown))
            }
            assertFading("Entry", entering)
            compose.runWithManualClock {
                toggle()
                advance(64)
                desc("Second").assertDoesNotExist()
                assertFading("Exit", stripPixels())
                toggle()
                assertFading("Reversal", stripPixels())
            }
            // Let Compose settle the interrupted transition before comparing the final frame.
            compose.waitForIdle()
            assertArrayEquals(shown, stripPixels())
            toggle()
            assertArrayEquals(hidden, stripPixels())

            compose.runOnIdle { platformScale.floatValue = 0f }
            fun toggleWithoutMotion() {
                val firstFrame = compose.runWithManualClockResult {
                    toggle()
                    stripPixels()
                }
                assertArrayEquals(firstFrame, stripPixels())
            }
            toggleWithoutMotion()
            desc("Second").assertIsDisplayed()
            toggleWithoutMotion()
            desc("Second").assertDoesNotExist()
        }
    }

    @Test
    fun inlineImageSnapsWhenPlatformMotionIsDisabled() {
        val releaseThumbnail = CountDownLatch(1)
        // Keep Compose's MotionDurationScale at 1f so only rememberReducedMotion() disables fade
        // animation via LocalPlatformAnimationScale.
        withInlineImageMotion(
            platformMotionScale = 0f,
            containerTag = "inline_image_motion",
            focusKey = "img-motion",
            configureFixture = {
                beforeReadyThumbnail = { assertTrue(releaseThumbnail.await(10, TimeUnit.SECONDS)) }
            },
        ) { fixture, _, loaded, container ->
            releaseLatches(releaseThumbnail) {
                val loading =
                    hasContentDescription(fixture.readyAlt) and stateDesc("Loading image…")
                waitExists(loading, 8_000)

                compose.runWithManualClock {
                    releaseThumbnail.countDown()
                    awaitLoadedByFrame(loaded)
                    val firstFrame = container.captureToImage().toPixelMap().buffer.copyOf()
                    advanceAndSettle(300)
                    val settledFrame = container.captureToImage().toPixelMap().buffer
                    assertTrue(
                        "Expected inline image to snap to full opacity without intermediate fade frames",
                        firstFrame.contentEquals(settledFrame),
                    )
                }
            }
        }
    }

    @Test
    fun cachedInlineImageSnapsWithoutFadeAtNormalMotionScale() =
        withInlineImageMotion(
            platformMotionScale = 1f,
            containerTag = "inline_image_cache_motion",
            focusKey = "img-cache-motion",
            onImageFailure = { error ->
                artifactProblem(error).also { problem ->
                    if (problem != ArtifactProblem.Missing) throw error
                }
            },
        ) { fixture, source, loaded, container ->
            val readySource = source.value
            val deniedSource = "/artifacts/${fixture.deniedReference}"
            val unavailable =
                hasContentDescription(fixture.readyAlt) and stateDesc("Image unavailable")
            waitExists(loaded, 8_000)
            advanceAndSettle(300)

            // Keep the same composable mounted and visible while dropping bitmap opacity to 0f.
            compose.runOnIdle { source.value = deniedSource }
            waitExists(unavailable, 8_000)
            compose.waitForIdle()

            compose.runWithManualClock {
                compose.runOnUiThread { source.value = readySource }
                awaitLoadedByFrame(loaded)
                val firstFrame = container.captureToImage().toPixelMap().buffer.copyOf()
                advance(64)
                val midFrame = container.captureToImage().toPixelMap().buffer.copyOf()
                advanceAndSettle(300)
                val settledFrame = container.captureToImage().toPixelMap().buffer
                assertEquals(listOf(fixture.readyReference), fixture.thumbnails.toList())
                assertTrue(
                    "Expected cached inline image to snap to full opacity on frame 1",
                    firstFrame.contentEquals(settledFrame),
                )
                assertTrue(
                    "Expected cached inline image to stay at full opacity without fading",
                    midFrame.contentEquals(settledFrame),
                )
            }
        }

    private fun awaitLoadedByFrame(loaded: SemanticsMatcher) =
        compose.waitUntil(8_000) {
            advanceFrame()
            hasAny(loaded)
        }

    private fun withInlineImageMotion(
        platformMotionScale: Float,
        containerTag: String,
        focusKey: String,
        configureFixture: InlineImageFixture.() -> Unit = {},
        onImageFailure: (Exception) -> ArtifactProblem = { throw it },
        block:
            (
                InlineImageFixture,
                MutableState<String>,
                SemanticsMatcher,
                SemanticsNodeInteraction,
            ) -> Unit,
    ) {
        val imageScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        scale.floatValue = 1f
        val platformScale = mutableFloatStateOf(platformMotionScale)
        try {
            ChatListApiFixture().use { api ->
                val fixture =
                    InlineImageFixture(api).apply {
                        configureFixture()
                        install(earlier = false)
                    }
                val source = mutableStateOf("/artifacts/${fixture.readyReference}")
                val images = InlineArtifactImages(api.service.artifacts, imageScope, onImageFailure)
                val artifacts = testArtifactActions(images = images, threadId = "t-1")
                compose.setOkouContent {
                    CompositionLocalProvider(
                        LocalPlatformAnimationScale provides platformScale,
                        LocalDestinationInteractive provides true,
                    ) {
                        Box(Modifier.width(260.dp).testTag(containerTag)) {
                            ConversationInlineImage(
                                alt = fixture.readyAlt,
                                source = source.value,
                                outerLink = null,
                                focusKey = focusKey,
                                artifacts = artifacts,
                                links = null,
                                find = null,
                            )
                        }
                    }
                }
                val loaded =
                    hasContentDescription(fixture.readyAlt) and
                        SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription)
                block(fixture, source, loaded, tag(containerTag))
            }
        } finally {
            imageScope.cancel()
        }
    }

    private fun avatar() = tag("conversation_reply_avatar")

    private fun label(@StringRes id: Int) = text(compose.activity.getString(id))

    private fun holdControls(hold: Boolean) = compose.runOnIdle {
        heldControls.value = if (hold) checkNotNull(latestControls) else null
    }

    private fun scrollTo(index: Int) {
        val _ = tag("conversation").performScrollToIndex(index)
    }

    private fun awaitNode(matcher: SemanticsMatcher) =
        compose.mainClock.advanceTimeUntil(500) { hasAny(matcher) }

    private fun assertAppearsFixed(sequence: Int, realtime: Boolean = true) {
        publish(sequence, realtime = realtime)
        val node = appear(sequence)
        val initial = node.bounds()
        advance(224)
        assertEquals(initial, node.bounds())
    }

    private fun avatarImageViewCount() = compose.runOnIdle {
        (compose.activity.window.decorView as ViewGroup)
            .descendants
            .filterIsInstance<ImageView>()
            .count()
    }

    private fun avatarPixels(node: SemanticsNodeInteraction = avatar()): IntArray =
        node.captureToImage().toPixelMap().buffer.copyOf()

    private fun assertAvatarAnimates(
        node: SemanticsNodeInteraction = avatar(),
        stepMillis: Long = 2_000L,
    ): IntArray {
        val before = avatarPixels(node)
        advanceAndSettle(stepMillis)
        val after = avatarPixels(node)
        assertFalse(
            "Expected avatar pixels to change after ${stepMillis}ms",
            before.contentEquals(after),
        )
        return after
    }

    private fun assertAvatarStill(
        node: SemanticsNodeInteraction = avatar(),
        stepMillis: Long = 2_000L,
    ): IntArray {
        val before = avatarPixels(node)
        advanceAndSettle(stepMillis)
        val after = avatarPixels(node)
        assertTrue(
            "Expected avatar pixels to remain static over ${stepMillis}ms",
            before.contentEquals(after),
        )
        return after
    }

    private fun streamChunk(index: Long, text: String, visibleText: String? = text) {
        compose.runOnIdle {
            val delta =
                SessionOutputDelta(
                    CHAT_PERSONAL,
                    HISTORY_RUN,
                    eventId(service.promptSequence + 1),
                    "stream-event",
                    CHAT_DATE,
                    index,
                    text,
                )
            model.output.receive(
                checkNotNull(model.output.target.value),
                RunOutputSignal.Delta(delta),
            )
        }
        shadowOf(Looper.getMainLooper())
            .idleFor(OkouMotion.streamFlushMillis.toLong(), TimeUnit.MILLISECONDS)
        if (visibleText != null) {
            compose.waitUntil(5_000) {
                advanceFrame()
                hasAny(hasText(visibleText))
            }
        }
    }

    private fun open(initialRows: Int, running: Boolean = false) {
        service.count = initialRows
        if (running) service.promptSequence = initialRows
        cache = ChatCacheStore(compose.activity.application, temporary.newFolder())
        val identity = WorkspaceIdentity("https://fixture.example", "user", "session", "workspace")
        lease = cache.open(identity) { true }
        val chat = testConfirmedChat(title = "Conversation")
        model = compose.runOnUiThread {
            ConversationHistoryModel(service, lease, scope, { true }, {}, {}).also { it.open(chat) }
        }
        val controlsModel = compose.runOnUiThread {
            RunControlsModel(service, RunControlOwners(), identity, model, { true }, {}).also {
                controlsStore.put("controls", it)
            }
        }
        compose.setContent {
            val controls =
                conversationRunControls(
                    controlsModel,
                    model,
                    CHAT_PERSONAL,
                    emptyList(),
                    recoveryInProgress = false,
                )
            SideEffect { latestControls = controls }
            OkouTheme {
                ConversationRoute(
                    model,
                    CHAT_PERSONAL,
                    remember { mutableStateOf(ChatListUiState()) },
                    controls = heldControls.value ?: controls,
                )
            }
        }
        if (compose.mainClock.autoAdvance) {
            waitTag("message_${eventId(initialRows)}", 5_000)
            row(initialRows).assertIsDisplayed()
            waitIdle(5_000) {
                model.uiState.value.phase == HistoryPhase.Ready &&
                    model.readSessionFor(CHAT_PERSONAL) != null
            }
        } else {
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                advanceFrame()
                hasAny(hasTestTag("message_${eventId(initialRows)}")) &&
                    compose.runOnIdle {
                        model.uiState.value.phase == HistoryPhase.Ready &&
                            model.readSessionFor(CHAT_PERSONAL) != null
                    }
            }
            nextFrameAndSettle()
            nextFrameAndSettle()
            row(initialRows).assertIsDisplayed()
        }
    }

    private fun publish(count: Int, realtime: Boolean = true) {
        compose.runOnIdle {
            service.count = count
            if (realtime) model.invalidateLive(CHAT_PERSONAL) else model.invalidate()
        }
        waitIdle(5_000) { model.uiState.value.confirmation?.cursor?.seqId == count.toLong() }
    }

    private fun appear(sequence: Int): SemanticsNodeInteraction {
        awaitNode(hasTestTag("message_${eventId(sequence)}"))
        return row(sequence)
    }

    private fun row(sequence: Int) = tag("message_${eventId(sequence)}")

    @After
    fun close() {
        try {
            compose.runOnIdle {
                controlsStore.clear()
                if (::model.isInitialized) model.close()
                ownerJob.cancel()
                if (::lease.isInitialized) lease.close()
            }
            compose.waitUntil("conversation history owner to finish", 5_000) {
                // Cancelled cache work can resume on Android main after Compose's idle pass.
                shadowOf(Looper.getMainLooper()).idle()
                ownerJob.isCompleted
            }
        } finally {
            if (::cache.isInitialized) runBlocking { cache.close() }
        }
    }

    private class HistoryService : RunControlService {
        @Volatile var count = 0
        var promptSequence = 0

        override suspend fun sendControl(request: SendRequest): AcceptedInput =
            error("No control write expected")

        override suspend fun historySnapshot(threadId: String): HistorySnapshot =
            throw ApiFailure.Http(404, "CHAT_EVENT_SNAPSHOT_NOT_FOUND", null, null)

        override suspend fun historyArchive(url: String): List<HistoryEvent> = error("No archive")

        override suspend fun historyRows(threadId: String, cursor: HistoryCursor): HistoryPage {
            val rows =
                ((cursor.seqId.toInt() + 1)..count).map { seq ->
                    val prompt = seq == promptSequence
                    val completed = promptSequence > 0 && seq == promptSequence + 1
                    val type =
                        when {
                            prompt -> "input.prompt"
                            completed -> "run.completed"
                            else -> "output.message"
                        }
                    val payload =
                        if (prompt)
                            """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Input"}]}}"""
                        else """{"content":"Reply number $seq"}"""
                    val run = HISTORY_RUN.takeIf { prompt || completed }
                    testHistoryEvent(eventId(seq), seq.toLong(), threadId, type, payload, run)
                }
            val last = rows.lastOrNull()
            return HistoryPage(rows, last?.let { HistoryCursor(it.id, it.seqId) } ?: cursor, false)
        }

        override suspend fun threadDetail(threadId: String) = ThreadDetail(null)

        override suspend fun markRead(threadId: String, throughEventId: String?) =
            ReadState(CHAT_DATE)
    }

    companion object {
        private fun eventId(sequence: Int) =
            "aaaaaaaa-aaaa-4aaa-8aaa-${sequence.toString().padStart(12, '0')}"
    }
}
