package ai.okou.android

import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isOff
import androidx.compose.ui.test.isOn
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h780dp", application = ChatListApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@OptIn(ExperimentalTestApi::class)
internal class ResponseFeedbackRootTest : ArtifactCatalogRootTestFixture() {
    private val path = "/api/chat-threads/$CHAT_PERSONAL/response-feedback"
    private val good = hasContentDescription("Good response")
    private val bad = hasContentDescription("Bad response")
    private val sheet = hasTestTag("response_feedback_sheet")
    private val comment = hasSetTextAction() and hasAnyAncestor(sheet)
    private val writes = CopyOnWriteArrayList<JsonObject>()

    private fun open(rejectFirst: Boolean = false) {
        ConversationUsageApiFixture(app.fixture)
        app.fixture.interceptCommandPath("$path/$HISTORY_RUN", "PUT") { request ->
            val body = request.jsonBody()
            writes.add(body)
            if (rejectFirst && writes.size == 1) httpStatusResponse(403)
            else jsonResponse(JsonObject(body + ("runId" to JsonPrimitive(HISTORY_RUN))).toString())
        }
        app.responseGate.countDown()
        awaitText("Personal chat")
        compose.onNodeWithText("Personal chat").performClick()
        awaitText(USAGE_REPLY)
    }

    private fun openForm() {
        compose.waitUntilExactlyOneExists(bad and isEnabled() and isOff(), 10_000)
        compose.onNode(bad).performClick()
        awaitText("What could be better?")
    }

    @Test
    fun ratingAndRemovalAnnounceSavingOnOnlyThePendingToggleUntilConfirmed() {
        open()
        val target = "$path/$HISTORY_RUN"
        app.fixture.interceptCommandPath(target, "DELETE") { MockResponse().setResponseCode(204) }
        val saving = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Saving…")
        val polite =
            SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
        val selected = resolvePalette(OkouColorPalette.DEFAULT, dark = false).secondaryContainer
        fun change(removing: Boolean) {
            val before = if (removing) isOn() else isOff()
            val after = if (removing) isOff() else isOn()
            val release = CountDownLatch(1)
            holdPath(target, release)
            releaseLatches(release) {
                compose.onNode(good and before and isEnabled()).performClick()
                compose.waitUntilExactlyOneExists(good and saving and polite, 10_000)
                val toggle = compose.onNode(good and before).assertIsNotEnabled()
                // Sample inside the checked circle, above the progress indicator.
                val pixels = toggle.captureToImage().toPixelMap()
                val fill = pixels[pixels.width / 2, pixels.height / 8]
                assertEquals(removing, fill.toArgb() == selected.toArgb())
                compose.onNode(bad and saving).assertDoesNotExist()
            }
            compose.waitUntilExactlyOneExists(good and after and isEnabled(), 10_000)
            compose.onNode(good and saving).assertDoesNotExist()
        }

        compose.waitUntilExactlyOneExists(good and isOff() and isEnabled(), 10_000)
        change(removing = false)
        change(removing = true)
    }

    @Test
    fun reopeningWhileRatingsAreLoadingRestoresTheCurrentVoteBeforeTheOldReadFinishes() {
        val firstRead = CountDownLatch(1)
        val release = CountDownLatch(1)
        app.fixture.interceptCommandPath(path, "GET") {
            firstRead.countDown()
            check(release.await(15, TimeUnit.SECONDS))
            jsonResponse("""{"feedback":[]}""")
        }
        releaseLatches(release) {
            open()
            waitUntilMainIdle { firstRead.count == 0L }
            compose.onNode(bad).assertIsNotEnabled()
            back()
            val row = hasTestTag("chat_$CHAT_PERSONAL")
            compose.waitUntilExactlyOneExists(row, 10_000)
            app.fixture.interceptCommandPath(path, "GET") {
                jsonResponse(
                    """{"feedback":[{"runId":"$HISTORY_RUN","rating":"down","reasons":["slow"],"comment":"Too slow"}]}""",
                )
            }
            compose.onNode(row).performClick()
            compose.waitUntilExactlyOneExists(bad and isOn() and isEnabled(), 10_000)
        }
        app.fixture.interceptCommandPath("$path/$HISTORY_RUN", "DELETE") {
            MockResponse().setResponseCode(204)
        }
        compose.onNode(bad).performClick()
        compose.waitUntilExactlyOneExists(bad and isOff() and isEnabled(), 10_000)
        compose.onNode(sheet).assertDoesNotExist()
        assertTrue(writes.isEmpty())
    }

    @Test
    fun reopeningPreservesBothRatingColorsUntilTheRefreshFails() {
        app.fixture.interceptCommandPath(path, "GET") {
            jsonResponse(
                """{"feedback":[{"runId":"$HISTORY_RUN","rating":"up","reasons":[],"comment":""}]}""",
            )
        }
        open()
        compose.waitUntilExactlyOneExists(good and isOn() and isEnabled(), 10_000)
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        fun assertRatingColors() {
            val up = compose.onNode(good and isOn()).captureToImage().toPixelMap()
            val down = compose.onNode(bad and isOff()).captureToImage().toPixelMap()
            assertTrue(up.containsColor(colors.secondaryContainer))
            assertTrue(up.containsColor(colors.onSecondaryContainer))
            assertTrue(down.containsColor(colors.onSurfaceVariant))
        }
        assertRatingColors()
        back()
        val row = hasTestTag("chat_$CHAT_PERSONAL")
        compose.waitUntilExactlyOneExists(row, 10_000)
        val read = CountDownLatch(1)
        val release = CountDownLatch(1)
        failPath(path, 400, latch = release) { read.countDown() }
        releaseLatches(release) {
            compose.onNode(row).performClick()
            waitUntilMainIdle { read.count == 0L }
            compose.onNode(good).assertIsNotEnabled()
            compose.onNode(bad).assertIsNotEnabled()
            assertRatingColors()
        }
        awaitText("Couldn’t load feedback.")
        val up = compose.onNode(good and isOn()).assertIsNotEnabled().captureToImage().toPixelMap()
        assertTrue(up.containsColor(colors.secondaryContainer))
        assertFalse(up.containsColor(colors.onSecondaryContainer))
    }

    @Test
    fun reopeningTheSameChatDoesNotRepeatAnEarlierRatingFailure() {
        open(rejectFirst = true)
        compose.waitUntilExactlyOneExists(good and isOff() and isEnabled(), 10_000)
        compose.onNode(good).performClick()
        val error = "Couldn’t save feedback."
        awaitText(error)
        compose.onNodeWithText(error).assertIsDisplayed()
        compose.onNode(good and isOff()).assertIsDisplayed()

        back()
        val row = hasTestTag("chat_$CHAT_PERSONAL")
        compose.waitUntilExactlyOneExists(row, 10_000)
        app.fixture.interceptCommandPath(path, "GET") {
            jsonResponse(
                """{"feedback":[{"runId":"$HISTORY_RUN","rating":"down","reasons":[],"comment":""}]}""",
            )
        }
        compose.onNode(row).performClick()
        compose.waitUntilExactlyOneExists(bad and isOn(), 10_000)
        compose.onNodeWithText(error).assertDoesNotExist()
    }

    @Test
    fun restoredVoteSurvivesDismissalAndRejectedSubmissionThenCanBeChangedAndRemoved() {
        val read = CountDownLatch(1)
        val release = CountDownLatch(1)
        app.fixture.interceptCommandPath(path, "GET") {
            read.countDown()
            check(release.await(15, TimeUnit.SECONDS))
            jsonResponse(
                """{"feedback":[{"runId":"$HISTORY_RUN","rating":"up","reasons":[],"comment":""}]}""",
            )
        }
        releaseLatchesResult(release) {
            open(rejectFirst = true)
            waitUntilMainIdle { read.count == 0L }
            compose.onNodeWithText(USAGE_REPLY).assertIsDisplayed()
            val up = compose.onNode(good).assertIsNotEnabled().captureToImage().toPixelMap()
            assertTrue(
                up.containsColor(
                    resolvePalette(OkouColorPalette.DEFAULT, dark = false).onSurfaceVariant,
                ),
            )
        }
        compose.waitUntilExactlyOneExists(good and isOn(), 10_000)
        openForm()
        compose.onNodeWithText("Other").performClick()
        compose.onNodeWithText("Cancel").performClick()
        compose.waitUntilDoesNotExist(sheet, 10_000)
        compose.onNode(good and isOn()).assertIsDisplayed()
        assertTrue(writes.isEmpty())

        openForm()
        compose.onNodeWithText("Incomplete content").performClick()
        compose.onNodeWithText("Other").performClick()
        compose.onNode(comment).performTextInput("Keep the checklist.")
        val submit = compose.onNodeWithText("Submit feedback")
        submit.performClick()
        awaitText("Couldn’t save feedback.")
        compose.onNodeWithText("Incomplete content").assertIsSelected()
        compose.onNodeWithText("Other").assertIsSelected()
        compose.onNode(comment).assertTextContains("Keep the checklist.")
        assertEquals(1, writes.size)
        submit.performClick()
        compose.waitUntilExactlyOneExists(bad and isOn() and isEnabled(), 10_000)
        val expected =
            Json.parseToJsonElement(
                """{"rating":"down","reasons":["incomplete","other"],"comment":"Keep the checklist."}""",
            )
        assertEquals(listOf(expected, expected), writes.toList())

        compose.onNode(good).performClick()
        compose.waitUntilExactlyOneExists(good and isOn() and isEnabled(), 10_000)
        assertEquals(
            Json.parseToJsonElement("""{"rating":"up","reasons":[],"comment":""}"""),
            writes.last(),
        )
        app.fixture.interceptCommandPath("$path/$HISTORY_RUN", "DELETE") {
            MockResponse().setResponseCode(204)
        }
        compose.onNode(good).performClick()
        compose.waitUntilExactlyOneExists(good and isOff() and isEnabled(), 10_000)
        compose.onNode(bad and isOff()).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h640dp")
    fun downvoteAllowsEmptyDetailsAndTappingItAgainRemovesWithoutOpeningAnEditor() {
        open()
        openForm()
        compose.onNodeWithText("Submit feedback").assertIsDisplayed().performClick()
        compose.waitUntilExactlyOneExists(bad and isOn() and isEnabled(), 10_000)
        assertEquals(
            Json.parseToJsonElement("""{"rating":"down","reasons":[],"comment":""}"""),
            writes.single(),
        )
        app.fixture.interceptCommandPath("$path/$HISTORY_RUN", "DELETE") {
            MockResponse().setResponseCode(204)
        }
        compose.onNode(bad).performClick()
        compose.waitUntilExactlyOneExists(bad and isOff() and isEnabled(), 10_000)
        compose.onNode(sheet).assertDoesNotExist()
    }
}
