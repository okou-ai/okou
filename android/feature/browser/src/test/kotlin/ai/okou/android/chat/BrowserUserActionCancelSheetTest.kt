package ai.okou.android.chat

import ai.okou.android.OkouTheme
import ai.okou.android.chat.BrowserUserActionState as ActionState
import ai.okou.android.releaseLatches
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.waitUntilAtLeastOneExists
import java.io.Closeable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    application = BrowserTestApplication::class,
    qualifiers = "en-rUS-w412dp-h892dp",
)
class BrowserUserActionCancelSheetTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val cardTag = "browser-user-action-card"
    private val sheetTag = "browser-input-sheet"

    @Test
    fun cancelRequestTapDuringHeldPreflightPreemptsQueuedResyncAndClosesSheet() {
        val preflightEntered = CountDownLatch(1)
        val releasePreflight = CountDownLatch(1)
        val readEntered = CountDownLatch(1)
        val releaseRead = CountDownLatch(1)
        val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
        withApi { api ->
            releaseLatches(releasePreflight, releaseRead) {
                render(api, changes)
                waitCardReady()
                val readsBefore = api.requests.count { it.method == "GET" }
                api.preflight = {
                    preflightEntered.countDown()
                    releasePreflight.await(5, TimeUnit.SECONDS)
                    api.jsonState()
                }
                api.beforeRead = {
                    readEntered.countDown()
                    check(releaseRead.await(5, TimeUnit.SECONDS))
                }
                compose.onNodeWithTag(cardTag).performClick()
                waitLatch(preflightEntered)
                compose.onNodeWithTag(sheetTag).assertIsDisplayed()
                compose.onNodeWithText("Cancel request").assertIsDisplayed().assertIsEnabled()

                compose.runOnIdle { assertTrue(changes.tryEmit(ChatChanges(resync = true))) }
                compose.waitForIdle()
                assertEquals(1L, readEntered.count)

                compose.onNodeWithText("Cancel request").performClick()
                compose.waitUntil(5_000) {
                    compose.onAllNodes(hasTestTag(sheetTag)).fetchSemanticsNodes().isEmpty()
                }
                waitCardText("Follow-up sent")

                assertEquals(1, api.requests.count { it.path.orEmpty().endsWith("/cancel") })
                assertEquals(readsBefore, api.requests.count { it.method == "GET" })
                assertEquals(1L, readEntered.count)
                assertEquals(ActionState.CANCELLED, api.response.state)
                val expectedId = listOf(api.response.callbackIds.cancellation.clientEventId)
                assertEquals(expectedId, api.continuation.sends.map { it.actionId })
            }
        }
    }

    @Test
    fun backDismissalDuringHeldPreflightDrainsQueuedResyncWithoutCancelling() {
        val preflightEntered = CountDownLatch(1)
        val releasePreflight = CountDownLatch(1)
        val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
        withApi { api ->
            releaseLatches(releasePreflight) {
                render(api, changes)
                waitCardReady()
                api.preflight = {
                    preflightEntered.countDown()
                    releasePreflight.await(5, TimeUnit.SECONDS)
                    api.jsonState()
                }
                compose.onNodeWithTag(cardTag).performClick()
                waitLatch(preflightEntered)
                compose.onNodeWithTag(sheetTag).assertIsDisplayed()

                api.response = api.response.copy(title = "Updated after dismissal")
                compose.runOnIdle { assertTrue(changes.tryEmit(ChatChanges(resync = true))) }
                compose.waitForIdle()

                compose.runOnUiThread {
                    (checkNotNull(ShadowDialog.getLatestDialog()) as ComponentDialog)
                        .onBackPressedDispatcher
                        .onBackPressed()
                }
                compose.waitUntil(5_000) {
                    compose.onAllNodes(hasTestTag(sheetTag)).fetchSemanticsNodes().isEmpty()
                }
                waitCardText("Updated after dismissal")

                assertEquals(0, api.requests.count { it.path.orEmpty().endsWith("/cancel") })
                assertTrue(api.continuation.sends.isEmpty())
            }
        }
    }

    private inner class CardScope : Closeable {
        private val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.Main.immediate)
        var actionModel: BrowserUserActionModel? = null

        override fun close() {
            try {
                compose.runOnUiThread { actionModel?.clear() }
            } finally {
                job.cancel()
                compose.waitUntil("browser card cancellation to complete", 5_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    job.isCompleted
                }
            }
        }
    }

    private fun withApi(block: CardScope.(BrowserUserActionTestFixture) -> Unit) {
        BrowserUserActionTestFixture().use { api ->
            CardScope().use { owner -> compose.activityRule.scenario.use { owner.block(api) } }
        }
    }

    private fun CardScope.render(
        api: BrowserUserActionTestFixture,
        changes: Flow<ChatChanges>,
    ) {
        val model = BrowserUserActionModel(api.service, api.continuation, {}, { throw it }, scope)
        actionModel = model
        scope.launch { changes.collect(model::onChatChanges) }
        compose.setContent {
            OkouTheme(dark = false) {
                BrowserUserActionCard(browserInputRequest, model)
                val entry = model.activeEntry(browserInputRequest)
                entry?.editor?.let { editor ->
                    BrowserUserActionSheet(entry, editor, model) {
                        model.dismiss(browserInputRequest)
                    }
                }
            }
        }
    }

    private fun waitCardReady() {
        compose.waitUntilAtLeastOneExists(
            hasTestTag(cardTag) and
                hasClickAction() and
                isEnabled() and
                hasText("Waiting for your confirmation", substring = true),
            5_000,
        )
    }

    private fun waitCardText(text: String) {
        compose.waitUntilAtLeastOneExists(
            hasTestTag(cardTag) and hasText(text, substring = true),
            5_000,
        )
    }

    private fun waitLatch(latch: CountDownLatch) {
        compose.waitUntil(5_000) {
            compose.waitForIdle()
            latch.count == 0L
        }
    }
}
