package ai.okou.android

import ai.okou.android.chat.*
import ai.okou.android.state.*
import androidx.activity.ComponentActivity
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

private const val TITLE_TEST_DATE = "2026-12-14T00:00:00.000Z"
private const val TITLE_TEST_DATE_NEWER = "2026-12-14T01:00:00.000Z"
private const val TITLE_CHAT_A = "11111111-1111-4111-8111-111111111111"
private const val TITLE_CHAT_B = "22222222-2222-4222-8222-222222222222"

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class WorkspacePageMotionTest : ComposeRuleFixture {
    private val motion = TestMotionDurationScale()
    @get:Rule
    override val compose = createAndroidComposeRule<ComponentActivity>(ComposeUiTestConfig(motion))

    @Test
    fun chatListInitialConfirmedLoadSkipsFrameTwoRecompositionAndAnimatesFirstRowInsertion() {
        val uiState = mutableStateOf(ChatListUiState(source = ChatListSource.Network))
        var headerCompositions = 0
        compose.setOkouContent {
            TestChatListScreen(
                state = uiState.value,
                barLeading = { SideEffect { headerCompositions++ } },
            )
        }
        val rowTagA = "chat_$TITLE_CHAT_A"
        compose.runWithManualClock {
            val beforeConfirm = headerCompositions
            updateAndSettle { uiState.value = titleListState(title = "First chat") }
            advanceUntil("initial confirmed chat appears") { hasAny(hasTestTag(rowTagA)) }
            pumpFrames(3)
            val diagnostic = "rowsShown flip on frame 2 should not recompose ChatListScreen"
            assertEquals(diagnostic, beforeConfirm + 1, headerCompositions)

            val initialTop = tag(rowTagA).bounds().top
            val chatA =
                testConfirmedChat(TITLE_CHAT_A, title = "First chat", sortAt = TITLE_TEST_DATE)
            val chatB =
                testConfirmedChat(TITLE_CHAT_B, "Inserted chat", sortAt = TITLE_TEST_DATE_NEWER)
            updateAndSettle {
                uiState.value =
                    ChatListUiState(
                        threads = listOf(chatB, chatA),
                        confirmedAt = 100L,
                        source = ChatListSource.Network,
                    )
            }
            val sampledTops = buildList {
                repeat(12) {
                    advanceFrame()
                    add(tag(rowTagA).bounds().top)
                }
            }
            advance(300)
            val settledTop = tag(rowTagA).bounds().top
            val message = "Expected row A to shift down: $initialTop -> $settledTop"
            assertTrue(message, settledTop > initialTop)
            val reason =
                "Expected animated placement between $initialTop and $settledTop: $sampledTops"
            assertTrue(reason, sampledTops.any { it > initialTop && it < settledTop })
            updateAndSettle {
                uiState.value =
                    uiState.value.withUpdates(
                        threads = listOf(chatB, chatA.copy(title = "Renamed chat")),
                    )
            }
            advanceUntil("row semantics switch to the current title") {
                hasAny(hasTestTag(rowTagA) and hasText("Renamed chat"))
            }
            node(hasTestTag(rowTagA) and hasText("First chat")).assertDoesNotExist()
        }
    }

    @Test
    fun titleRetargetsDuringRenameAndSnapsOnChatChangeOrReducedMotion() {
        var chat by mutableStateOf(TITLE_CHAT_A)
        var title by mutableStateOf("First chat")
        compose.setOkouContent {
            Box(Modifier.size(200.dp, 48.dp).testTag("title")) { AnimatedTitleText(title, chat) }
        }
        fun pixels() = tag("title").pixels().buffer.copyOf()

        compose.runWithManualClock {
            val first = pixels()
            updateAndSettle { title = "Second title" }
            advanceAndSettle(80)
            text("First chat").assertDoesNotExist()
            text("Second title").assertIsDisplayed()
            val inFlight = pixels()
            assertFalse(first.contentEquals(inFlight))

            updateAndSettle { title = "Final title" }
            advanceAndSettle(64)
            text("Second title").assertDoesNotExist()
            text("Final title").assertIsDisplayed()
            val retargeted = pixels()
            advanceAndSettle(300)
            val settled = pixels()
            assertFalse(retargeted.contentEquals(settled))

            updateAndSettle {
                chat = TITLE_CHAT_B
                title = "First chat"
            }
            nextFrameAndSettle()
            assertTrue(first.contentEquals(pixels()))
            updateAndSettle {
                motion.scaleFactor = 0f
                title = "Final title"
            }
            nextFrameAndSettle()
            assertTrue(settled.contentEquals(pixels()))
        }
    }

    private fun pumpFrames(count: Int) = repeat(count) { nextFrameAndSettle() }

    private fun titleListState(title: String?) =
        ChatListUiState(
            threads =
                listOf(testConfirmedChat(TITLE_CHAT_A, title = title, sortAt = TITLE_TEST_DATE)),
            confirmedAt = 100L,
            source = ChatListSource.Network,
        )

    private fun advanceUntil(description: String, maxFrames: Int = 6, ready: () -> Boolean) {
        repeat(maxFrames) {
            nextFrameAndSettle()
            if (ready()) return
        }
        error("Condition not reached within $maxFrames frames: $description")
    }
}
