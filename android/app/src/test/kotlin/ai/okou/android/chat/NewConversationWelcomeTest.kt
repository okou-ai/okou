package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.R
import ai.okou.android.auth.*
import ai.okou.android.designsystem.foundations.OkouMotion
import ai.okou.android.runWithManualClock
import android.content.res.Configuration
import android.os.LocaleList
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlin.math.abs
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class NewConversationWelcomeTest {
    private val motion = TestMotionDurationScale()
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>(ComposeUiTestConfig(motion))

    @Test
    fun theGreetingUsesTheFirstNameWhenTheAccountHasOne() {
        show(NativeAccount("user", "mia@example.test", "Mia Chen", firstName = "Mia"))
        assertOneGreeting(
            compose.activity.resources.getStringArray(R.array.conversation_taglines_named).map {
                String.format(it, "Mia")
            },
        )
    }

    @Test
    fun theGreetingDoesWithoutANameInsteadOfLeavingAGap() {
        show(NativeAccount("user", "mia@example.test", firstName = " "))
        assertOneGreeting(
            compose.activity.resources.getStringArray(R.array.conversation_taglines).toList(),
        )
    }

    @Test
    fun reducedMotionShowsGreetingAtRestImmediately() {
        motion.scaleFactor = 0f
        compose.runWithManualClock {
            showGreeting { "Welcome back, Mia." }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()

            val actual = compose.onAllNodesWithText("Welcome back, Mia.").fetchSemanticsNodes().size
            assertEquals(1, actual)
            val diagnostic = "Expected visible greeting pixels immediately under reduced motion"
            assertTrue(diagnostic, nonWhitePixelCount(capturePixels("greeting-host")) > 200)
        }
    }

    @Test
    fun sharedEntranceStaggersWordsAndSettlesVisibly() = compose.runWithManualClock {
        showGreeting { "Hello brave new world" }
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
        val start = capturePixels("greeting-host")

        compose.mainClock.advanceTimeBy(180L)
        compose.waitForIdle()
        val mid = capturePixels("greeting-host")

        compose.mainClock.advanceTimeBy(1_200L)
        compose.waitForIdle()
        val settled = capturePixels("greeting-host")

        val diagnostic = "Expected visible entrance progress during greeting stagger"
        assertFalse(diagnostic, start.buffer.contentEquals(mid.buffer))
        assertFalse(
            "Expected greeting to continue settling after mid-entrance frame",
            mid.buffer.contentEquals(settled.buffer),
        )
        val failureMessage = "Expected settled greeting to render avatar and words"
        assertTrue(failureMessage, nonWhitePixelCount(settled) > nonWhitePixelCount(start) + 200)
        val actual = compose.onAllNodesWithText("Hello brave new world").fetchSemanticsNodes().size
        assertEquals(1, actual)
    }

    @Test
    fun extendingTaglineMidEntranceSettlesAllWords() {
        var tagline by mutableStateOf("Welcome back.")
        compose.runWithManualClock {
            showGreeting { tagline }
            compose.mainClock.advanceTimeBy(200L)
            compose.waitForIdle()

            compose.runOnIdle { tagline = "What are we working on, Mia?" }
            compose.mainClock.advanceTimeBy(1_100L)
            compose.waitForIdle()

            assertEquals(
                1,
                compose
                    .onAllNodesWithText("What are we working on, Mia?")
                    .fetchSemanticsNodes()
                    .size,
            )
            val diagnostic = "Expected extended tagline to finish settling cleanly"
            assertTrue(diagnostic, nonWhitePixelCount(capturePixels("greeting-host")) > 200)
        }
    }

    @Test
    fun segmentGreetingHandlesMultilingualScriptsHyphensAndPunctuationLosslessly() {
        val cases =
            listOf(
                Triple(
                    Locale.US,
                    "What are we working on, Mia?",
                    listOf("What ", "are ", "we ", "working ", "on, ", "Mia?"),
                ),
                Triple(
                    Locale.FRANCE,
                    "Sur quoi travaillons-nous, Mia\u00A0?",
                    listOf("Sur ", "quoi ", "travaillons-nous, ", "Mia\u00A0?"),
                ),
                Triple(
                    Locale.forLanguageTag("es-ES"),
                    "¿Cuál es el plan, Mia?",
                    listOf("¿Cuál ", "es ", "el ", "plan, ", "Mia?"),
                ),
                Triple(
                    Locale.forLanguageTag("hi-IN"),
                    "वापसी पर स्वागत है।",
                    listOf("वापसी ", "पर ", "स्वागत ", "है।"),
                ),
                Triple(
                    Locale.US,
                    "Welcome back, محمد.",
                    listOf("Welcome ", "back, ", "محمد."),
                ),
            )
        for ((locale, input, expected) in cases) {
            val segments = segmentGreeting(input, locale)
            assertEquals(expected, segments.map { input.substring(it.start, it.end) })
            assertEquals(input, segments.joinToString("") { input.substring(it.start, it.end) })
            for (segment in segments) {
                assertFalse(input.substring(segment.start, segment.drawnEnd).endsWith(' '))
            }
        }

        val zh = "今天有什么新想法，Mia？"
        val zhSegments = segmentGreeting(zh, Locale.SIMPLIFIED_CHINESE)
        assertTrue("Expected Chinese greeting to segment into multiple words", zhSegments.size >= 3)
        assertEquals(zh, zhSegments.joinToString("") { zh.substring(it.start, it.end) })
        assertFalse(zhSegments.any { zh.substring(it.start, it.end) == "？" })

        val ja = "Miaさん、今日を実りある一日にしましょう。"
        val jaSegments = segmentGreeting(ja, Locale.JAPANESE)
        assertTrue("Expected Japanese greeting to segment into words", jaSegments.size >= 4)
        assertEquals(ja, jaSegments.joinToString("") { ja.substring(it.start, it.end) })
        assertFalse(jaSegments.any { ja.substring(it.start, it.end) == "。" })

        val emojiOnly = "👋"
        val emojiSegments = segmentGreeting(emojiOnly, Locale.US)
        assertEquals(listOf(GreetingSegment(0, emojiOnly.length, emojiOnly.length)), emojiSegments)
    }

    @Test
    fun greetingStepMillisKeepsDefaultUpToEightSegmentsAndCapsLongSentences() {
        assertEquals(OkouMotion.greetingWordStepMillis, greetingStepMillis(1))
        assertEquals(OkouMotion.greetingWordStepMillis, greetingStepMillis(6))
        assertEquals(OkouMotion.greetingWordStepMillis, greetingStepMillis(8))
        val tenStep = greetingStepMillis(10)
        assertTrue(tenStep < OkouMotion.greetingWordStepMillis)
        assertTrue(tenStep * 10 <= 560)
    }

    @Test
    fun frenchGreetingResourcesUseNonBreakingSpaceBeforeQuestionMark() {
        val frenchContext =
            compose.activity.createConfigurationContext(
                Configuration(compose.activity.resources.configuration).apply {
                    setLocales(LocaleList(Locale.FRENCH))
                },
            )
        val taglines =
            frenchContext.resources.getStringArray(R.array.conversation_taglines).toList() +
                frenchContext.resources.getStringArray(R.array.conversation_taglines_named).toList()
        val questions = taglines.filter { it.contains('?') }
        assertEquals(13, questions.size)
        for (question in questions) {
            assertFalse("Unexpected ASCII space before ? in $question", question.contains(" ?"))
            assertTrue("Expected NBSP before ? in $question", question.contains("\u00A0?"))
        }
    }

    @Test
    fun cjkGreetingStaggersAcrossSegmentsAndWrapsCenteredAtLargeFontScale() {
        val text = "今天有什么新想法，Mia"
        compose.runWithManualClock {
            compose.setOkouContent {
                val baseConfig = LocalConfiguration.current
                val zhConfig =
                    remember(baseConfig) {
                        Configuration(baseConfig).apply {
                            setLocales(LocaleList(Locale.SIMPLIFIED_CHINESE))
                        }
                    }
                val baseDensity = LocalDensity.current
                val largeDensity =
                    remember(baseDensity) { Density(baseDensity.density, fontScale = 2f) }
                CompositionLocalProvider(
                    LocalConfiguration provides zhConfig,
                    LocalDensity provides largeDensity,
                ) {
                    Box(Modifier.width(240.dp).background(Color.White).testTag("greeting-host")) {
                        ConversationGreeting(text, Modifier.fillMaxWidth())
                    }
                }
            }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            val start = capturePixels("greeting-host")

            compose.mainClock.advanceTimeBy(180L)
            compose.waitForIdle()
            val mid = capturePixels("greeting-host")

            compose.mainClock.advanceTimeBy(1_300L)
            compose.waitForIdle()
            val settled = capturePixels("greeting-host")

            assertFalse(
                "Expected mid-entrance CJK stagger frame",
                start.buffer.contentEquals(mid.buffer),
            )
            assertFalse(
                "Expected CJK greeting to keep progressing after mid-entrance",
                mid.buffer.contentEquals(settled.buffer),
            )
            assertEquals(1, compose.onAllNodesWithText(text).fetchSemanticsNodes().size)
            val bounds = compose.onNodeWithTag("greeting-host").getUnclippedBoundsInRoot()
            assertTrue(
                "Expected narrow 200% fontScale CJK greeting to wrap onto multiple lines",
                bounds.bottom - bounds.top > 130.dp,
            )
            val bottomBandStart = (settled.height - 40).coerceAtLeast(0)
            val horizontalMargins = horizontalInkMargins(settled, bottomBandStart, settled.height)
            assertNotNull("Expected visible wrapped text pixels in lower band", horizontalMargins)
            val (leftMargin, rightMargin) = checkNotNull(horizontalMargins)
            assertTrue(
                "Expected wrapped line to stay centered (left=$leftMargin, right=$rightMargin)",
                leftMargin >= 8 && rightMargin >= 8 && abs(leftMargin - rightMargin) <= 16,
            )
        }
    }

    private fun showGreeting(text: () -> String) = compose.setOkouContent {
        Box(Modifier.fillMaxWidth().background(Color.White).testTag("greeting-host")) {
            ConversationGreeting(text(), Modifier.fillMaxWidth())
        }
    }

    private fun show(account: NativeAccount) = compose.setContent {
        CompositionLocalProvider(LocalWorkspaceAccount provides account) {
            OkouTheme { NewConversationWelcome() }
        }
    }

    private fun assertOneGreeting(greetings: List<String>) =
        assertEquals(
            1,
            greetings.sumOf { compose.onAllNodesWithText(it).fetchSemanticsNodes().size },
        )

    private fun capturePixels(tag: String): PixelMap = compose.onNodeWithTag(tag).pixels()

    private fun nonWhitePixelCount(pixels: PixelMap): Int {
        var count = 0
        for (y in 0 until pixels.height) {
            for (x in 0 until pixels.width) {
                val p = pixels[x, y]
                if (p.red < 0.95f || p.green < 0.95f || p.blue < 0.95f) count++
            }
        }
        return count
    }

    private fun horizontalInkMargins(pixels: PixelMap, startY: Int, endY: Int): Pair<Int, Int>? {
        var minX = Int.MAX_VALUE
        var maxX = -1
        for (y in startY until endY) {
            for (x in 0 until pixels.width) {
                val p = pixels[x, y]
                if (p.red < 0.95f || p.green < 0.95f || p.blue < 0.95f) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                }
            }
        }
        return if (maxX < minX) null else minX to (pixels.width - 1 - maxX)
    }
}
