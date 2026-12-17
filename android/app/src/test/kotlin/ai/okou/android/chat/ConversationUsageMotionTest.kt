package ai.okou.android.chat

import ai.okou.android.ChatListApiFixture
import ai.okou.android.InlineImageFixture
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.LocalPlatformAnimationScale
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.CanonicalInteger1
import ai.okou.android.api.generated.SettledRunUsage
import ai.okou.android.artifacts.ArtifactProblem
import ai.okou.android.artifacts.InlineArtifactImages
import ai.okou.android.artifacts.artifactProblem
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ConversationUsageMotionTest {
    private val scale = mutableFloatStateOf(1f)
    private val motion =
        object : MotionDurationScale {
            override val scaleFactor: Float
                get() = scale.floatValue
        }

    @get:Rule val compose = createComposeRule(ComposeUiTestConfig(motion))

    @Test
    fun onlyNewlyArrivedUsageFadesIn() {
        val run = mutableStateOf("cold")
        val result = mutableStateOf<RunUsageResult?>(null)
        val zero = RunUsageResult(1, SettledRunUsage(CanonicalInteger1, 0, "settled", emptyList()))
        compose.setContent {
            OkouTheme(dark = false) {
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
        }
        val row = compose.onNodeWithTag("conversation_reply_actions")
        fun darkestPixel() =
            row.captureToImage().toPixelMap().buffer.minOf { android.graphics.Color.red(it) }

        fun display(id: String, next: RunUsageResult?) {
            compose.runOnIdle {
                run.value = id
                result.value = next
            }
            // Anchor each sample to the frame that applies the result, not the state write.
            repeat(5) {
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
                val present = compose.onAllNodesWithText("0").fetchSemanticsNodes().isNotEmpty()
                if (present == (next?.usage != null)) return
            }
            error("The credit action did not update for $id")
        }

        fun assertFadeIn(id: String): Int {
            display(id, zero)
            compose.mainClock.advanceTimeBy(64)
            val entering = darkestPixel()
            compose.mainClock.advanceTimeBy(150)
            val settled = darkestPixel()
            assertTrue(
                "Expected a fade for $id from 255 through $entering to $settled",
                entering in (settled + 1)..254,
            )
            return settled
        }

        compose.mainClock.advanceTimeBy(300)
        assertEquals(255, darkestPixel())
        compose.mainClock.autoAdvance = false
        try {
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
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h780dp-420dpi")
    fun usageKeepsOtherActionsInPlaceAtLargeFontScale() {
        val result = mutableStateOf<RunUsageResult?>(null)
        val reply =
            HistoryMessage(
                id = "reply",
                runId = "run",
                role = HistoryRole.Assistant,
                blocks = listOf(HistoryBlock(HistoryBlockKind.Text, "Ready.")),
            )
        compose.setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f),
            ) {
                OkouTheme {
                    ConversationReplyActions(
                        actions =
                            ResolvedTurnActions(
                                copyReply = reply,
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
                    compose.onNodeWithTag("conversation_reply_actions"),
                    compose.onNodeWithContentDescription("Copy reply"),
                    compose.onNodeWithContentDescription("Share reply"),
                )
                .map { it.getUnclippedBoundsInRoot() }

        val pending = bounds()
        compose.runOnIdle { result.value = RunUsageResult(0, null) }
        compose.onNodeWithContentDescription("Credit usage").assertDoesNotExist()
        assertEquals(pending, bounds())

        val usage = SettledRunUsage(CanonicalInteger1, 148, "settled", emptyList())
        compose.runOnIdle { result.value = RunUsageResult(1, usage) }
        compose.onNodeWithContentDescription("Credit usage").assertIsDisplayed()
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
        compose.setContent {
            OkouTheme(dark = false) {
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
        }
        compose.waitUntilAtLeastOneExists(hasText("Show source"), 10_000)
        val card = compose.onNodeWithTag("conversation_code_card")
        val collapsedHeight = card.getUnclippedBoundsInRoot().height

        compose.mainClock.autoAdvance = false
        try {
            compose.onNodeWithText("Show source").performClick()
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            val snappedHeight = card.getUnclippedBoundsInRoot().height
            compose.mainClock.advanceTimeBy(400)
            compose.waitForIdle()
            val settledHeight = card.getUnclippedBoundsInRoot().height
            assertTrue(
                "Expected Mermaid source toggle to grow the card ($collapsedHeight -> $settledHeight)",
                settledHeight > collapsedHeight,
            )
            assertEquals(settledHeight, snappedHeight)
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun inlineImageSnapsWhenPlatformMotionIsDisabled() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        // Keep Compose's MotionDurationScale at 1f so only rememberReducedMotion() disables fade
        // animation via LocalPlatformAnimationScale.
        scale.floatValue = 1f
        val platformScale = mutableFloatStateOf(0f)
        val releaseThumbnail = CountDownLatch(1)
        try {
            ChatListApiFixture().use { api ->
                val fixture = InlineImageFixture(api)
                fixture.beforeReadyThumbnail = {
                    assertTrue(releaseThumbnail.await(10, TimeUnit.SECONDS))
                }
                fixture.install(earlier = false)
                val images = InlineArtifactImages(api.service.artifacts, scope) { throw it }
                val artifacts =
                    ChatArtifactActions(
                        threadId = "t-1",
                        open = { _, _ -> },
                        restoreKey = null,
                        restored = {},
                        images = images,
                    )
                compose.setContent {
                    OkouTheme(dark = false) {
                        CompositionLocalProvider(
                            LocalPlatformAnimationScale provides platformScale,
                            LocalDestinationInteractive provides true,
                        ) {
                            Box(Modifier.width(260.dp).testTag("inline_image_motion")) {
                                ConversationInlineImage(
                                    alt = fixture.readyAlt,
                                    source = "/artifacts/${fixture.readyReference}",
                                    outerLink = null,
                                    focusKey = "img-motion",
                                    artifacts = artifacts,
                                    links = null,
                                    find = null,
                                )
                            }
                        }
                    }
                }
                val loading =
                    hasContentDescription(fixture.readyAlt) and
                        SemanticsMatcher.expectValue(
                            SemanticsProperties.StateDescription,
                            "Loading image…",
                        )
                compose.waitUntilExactlyOneExists(loading, 8_000)
                val loaded =
                    hasContentDescription(fixture.readyAlt) and
                        SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription)
                val container = compose.onNodeWithTag("inline_image_motion")

                compose.mainClock.autoAdvance = false
                try {
                    releaseThumbnail.countDown()
                    compose.waitUntil(8_000) {
                        compose.mainClock.advanceTimeByFrame()
                        compose.onAllNodes(loaded).fetchSemanticsNodes().isNotEmpty()
                    }
                    val firstFrame = container.captureToImage().toPixelMap().buffer.copyOf()
                    compose.mainClock.advanceTimeBy(300)
                    compose.waitForIdle()
                    val settledFrame = container.captureToImage().toPixelMap().buffer
                    assertTrue(
                        "Expected inline image to snap to full opacity without intermediate fade frames",
                        firstFrame.contentEquals(settledFrame),
                    )
                } finally {
                    compose.mainClock.autoAdvance = true
                }
            }
        } finally {
            releaseThumbnail.countDown()
            scope.cancel()
        }
    }

    @Test
    fun cachedInlineImageSnapsWithoutFadeAtNormalMotionScale() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        scale.floatValue = 1f
        val platformScale = mutableFloatStateOf(1f)
        try {
            ChatListApiFixture().use { api ->
                val fixture = InlineImageFixture(api)
                fixture.install(earlier = false)
                val readySource = "/artifacts/${fixture.readyReference}"
                val deniedSource = "/artifacts/${fixture.deniedReference}"
                val source = mutableStateOf(readySource)
                val images =
                    InlineArtifactImages(api.service.artifacts, scope) { error ->
                        artifactProblem(error).also { problem ->
                            if (problem != ArtifactProblem.Missing) throw error
                        }
                    }
                val artifacts =
                    ChatArtifactActions(
                        threadId = "t-1",
                        open = { _, _ -> },
                        restoreKey = null,
                        restored = {},
                        images = images,
                    )
                compose.setContent {
                    OkouTheme(dark = false) {
                        CompositionLocalProvider(
                            LocalPlatformAnimationScale provides platformScale,
                            LocalDestinationInteractive provides true,
                        ) {
                            Box(Modifier.width(260.dp).testTag("inline_image_cache_motion")) {
                                ConversationInlineImage(
                                    alt = fixture.readyAlt,
                                    source = source.value,
                                    outerLink = null,
                                    focusKey = "img-cache-motion",
                                    artifacts = artifacts,
                                    links = null,
                                    find = null,
                                )
                            }
                        }
                    }
                }
                val loaded =
                    hasContentDescription(fixture.readyAlt) and
                        SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription)
                val unavailable =
                    hasContentDescription(fixture.readyAlt) and
                        SemanticsMatcher.expectValue(
                            SemanticsProperties.StateDescription,
                            "Image unavailable",
                        )
                compose.waitUntilExactlyOneExists(loaded, 8_000)
                compose.mainClock.advanceTimeBy(300)
                compose.waitForIdle()

                // Keep the same composable mounted and visible while dropping bitmap opacity to 0f.
                compose.runOnIdle { source.value = deniedSource }
                compose.waitUntilExactlyOneExists(unavailable, 8_000)
                compose.waitForIdle()

                val container = compose.onNodeWithTag("inline_image_cache_motion")
                compose.mainClock.autoAdvance = false
                try {
                    compose.runOnUiThread { source.value = readySource }
                    compose.waitUntil(8_000) {
                        compose.mainClock.advanceTimeByFrame()
                        compose.onAllNodes(loaded).fetchSemanticsNodes().isNotEmpty()
                    }
                    val firstFrame = container.captureToImage().toPixelMap().buffer.copyOf()
                    compose.mainClock.advanceTimeBy(64)
                    val midFrame = container.captureToImage().toPixelMap().buffer.copyOf()
                    compose.mainClock.advanceTimeBy(300)
                    compose.waitForIdle()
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
                } finally {
                    compose.mainClock.autoAdvance = true
                }
            }
        } finally {
            scope.cancel()
        }
    }
}
