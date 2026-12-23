package ai.okou.android

import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsActions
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
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@Config(qualifiers = "en-rUS-w412dp-h780dp")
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
        text("Personal chat").performClick()
        awaitText(USAGE_REPLY)
    }

    private fun openForm() {
        waitExists(bad and isEnabled() and isOff())
        node(bad).performClick()
        awaitText("What could be better?")
    }

    @Test
    fun ratingAndRemovalAnnounceSavingOnOnlyThePendingToggleUntilConfirmed() {
        open()
        val target = "$path/$HISTORY_RUN"
        app.fixture.interceptCommandPath(target, "DELETE") { MockResponse().setResponseCode(204) }
        val saving = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Saving…")
        val selected = resolvePalette(OkouColorPalette.DEFAULT, dark = false).secondaryContainer
        fun change(removing: Boolean) {
            val before = if (removing) isOn() else isOff()
            val after = if (removing) isOff() else isOn()
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            holdPath(target, release) { started.countDown() }
            releaseLatches(release) {
                // A touch ripple can still tint the fill when the saving announcement appears.
                node(good and before and isEnabled())
                    .assertIsDisplayed()
                    .performSemanticsAction(SemanticsActions.OnClick)
                awaitLatch(started, "rating request started")
                waitExists(good and saving and politeLiveRegion)
                val toggle = node(good and before).assertIsNotEnabled()
                // Sample inside the checked circle, above the progress indicator.
                val pixels = toggle.captureToImage().toPixelMap()
                val fill = pixels[pixels.width / 2, pixels.height / 8].toArgb()
                if (removing) assertEquals(selected.toArgb(), fill)
                else assertNotEquals(selected.toArgb(), fill)
                node(bad and saving).assertDoesNotExist()
            }
            waitExists(good and after and isEnabled())
            node(good and saving).assertDoesNotExist()
        }

        waitExists(good and isOff() and isEnabled())
        change(removing = false)
        change(removing = true)
    }

    @Test
    fun reopeningPreservesBothRatingColorsUntilTheRefreshFails() {
        app.fixture.interceptCommandPath(path, "GET") {
            jsonResponse(
                """{"feedback":[{"runId":"$HISTORY_RUN","rating":"up","reasons":[],"comment":""}]}""",
            )
        }
        open()
        waitExists(good and isOn() and isEnabled())
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        fun assertRatingColors() {
            val up = node(good and isOn()).captureToImage().toPixelMap()
            val down = node(bad and isOff()).captureToImage().toPixelMap()
            assertTrue(up.containsColor(colors.secondaryContainer))
            assertTrue(up.containsColor(colors.onSecondaryContainer))
            assertTrue(down.containsColor(colors.onSurfaceVariant))
        }
        assertRatingColors()
        back()
        val row = hasTestTag("chat_$CHAT_PERSONAL")
        waitExists(row)
        val read = CountDownLatch(1)
        val release = CountDownLatch(1)
        failPath(path, 400, latch = release) { read.countDown() }
        releaseLatches(release) {
            node(row).performClick()
            waitMainIdle { read.count == 0L }
            node(good).assertIsNotEnabled()
            node(bad).assertIsNotEnabled()
            assertRatingColors()
        }
        awaitText("Couldn’t load feedback.")
        val up = node(good and isOn()).assertIsNotEnabled().captureToImage().toPixelMap()
        assertTrue(up.containsColor(colors.secondaryContainer))
        assertFalse(up.containsColor(colors.onSecondaryContainer))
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
            waitMainIdle { read.count == 0L }
            text(USAGE_REPLY).assertIsDisplayed()
            val up = node(good).assertIsNotEnabled().captureToImage().toPixelMap()
            assertTrue(
                up.containsColor(
                    resolvePalette(OkouColorPalette.DEFAULT, dark = false).onSurfaceVariant,
                ),
            )
        }
        waitExists(good and isOn())
        openForm()
        text("Other").performClick()
        text("Cancel").performClick()
        waitGone(sheet)
        node(good and isOn()).assertIsDisplayed()
        assertTrue(writes.isEmpty())

        openForm()
        text("Incomplete content").performClick()
        text("Other").performClick()
        node(comment).performTextInput("Keep the checklist.")
        val submit = text("Submit feedback")
        submit.performClick()
        awaitText("Couldn’t save feedback.")
        text("Incomplete content").assertIsSelected()
        text("Other").assertIsSelected()
        node(comment).assertTextContains("Keep the checklist.")
        assertEquals(1, writes.size)
        submit.performClick()
        waitExists(bad and isOn() and isEnabled())
        val expected =
            Json.parseToJsonElement(
                """{"rating":"down","reasons":["incomplete","other"],"comment":"Keep the checklist."}""",
            )
        assertEquals(listOf(expected, expected), writes.toList())

        node(good).performClick()
        waitExists(good and isOn() and isEnabled())
        assertEquals(
            Json.parseToJsonElement("""{"rating":"up","reasons":[],"comment":""}"""),
            writes.last(),
        )
        app.fixture.interceptCommandPath("$path/$HISTORY_RUN", "DELETE") {
            MockResponse().setResponseCode(204)
        }
        node(good).performClick()
        waitExists(good and isOff() and isEnabled())
        node(bad and isOff()).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h640dp")
    fun downvoteAllowsEmptyDetailsAndTappingItAgainRemovesWithoutOpeningAnEditor() {
        open()
        openForm()
        text("Submit feedback").assertIsDisplayed().performClick()
        waitExists(bad and isOn() and isEnabled())
        assertEquals(
            Json.parseToJsonElement("""{"rating":"down","reasons":[],"comment":""}"""),
            writes.single(),
        )
        app.fixture.interceptCommandPath("$path/$HISTORY_RUN", "DELETE") {
            MockResponse().setResponseCode(204)
        }
        node(bad).performClick()
        waitExists(bad and isOff() and isEnabled())
        node(sheet).assertDoesNotExist()
    }
}
