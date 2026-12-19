package ai.okou.android

import ai.okou.android.chat.ChatReadPhase
import ai.okou.android.core.ui.R as UiR
import androidx.annotation.StringRes
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = ChatListApplication::class)
internal class ChatListRefreshFeedbackRootTest : ChatListRootTestFixture() {
    private val app: ChatListApplication
        get() = compose.activity.application as ChatListApplication

    private fun string(@StringRes id: Int) = app.getString(id)

    private fun tag(value: String) = compose.onNodeWithTag(value)

    private fun text(value: String) = compose.onNodeWithText(value)

    private fun text(@StringRes id: Int) = text(string(id))

    private fun waitNode(matcher: SemanticsMatcher) =
        compose.waitUntilExactlyOneExists(matcher, 5_000)

    private fun waitText(value: String) = waitNode(hasText(value))

    private fun feedbackSnackbar(@StringRes id: Int) =
        hasText(string(id)) and hasAnyAncestor(hasTestTag("chat_list_feedback"))

    @Test
    fun backToInboxKeepsKeyboardFocusWhenUnreadResultsChange() =
        compose.withKeyboardInput(recreate = true) {
            val unread = AtomicBoolean(true)
            app.fixture.indicators = {
                if (unread.get()) {
                    jsonResponse(
                        """{"threads":{"$CHAT_PERSONAL":"unread"},"unreadAt":{"$CHAT_PERSONAL":"$CHAT_DATE"}}""",
                    )
                } else jsonResponse("""{"threads":{},"unreadAt":{}}""")
            }
            app.responseGate.countDown()
            awaitListAndNames()
            compose.onNodeWithContentDescription("Filter").performClick()
            text("Unread").performClick()
            text("Personal chat").assertIsDisplayed()

            val back = text("Back to Inbox")
            back.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
            val before = back.getUnclippedBoundsInRoot()
            unread.set(false)
            refreshWorkspaceChats()
            waitText("No unread chats")
            back.assertIsDisplayed().assertIsFocused()
            assertEquals(before, back.getUnclippedBoundsInRoot())

            unread.set(true)
            refreshWorkspaceChats()
            waitText("Personal chat")
            back.assertIsFocused()
            assertEquals(before, back.getUnclippedBoundsInRoot())
            back.performKeyInput { pressKey(Key.Enter) }
            tag("chat_list").assertIsFocused()
            back.assertDoesNotExist()
        }

    @Test
    fun emptyInboxWaitsForProjectsAndRecoversFromTheirFirstFailure() {
        val finishProjects = CountDownLatch(1)
        app.fixture.events = { jsonResponse("""{"events":[],"hasMore":false}""") }
        app.fixture.projects = {
            check(finishProjects.await(10, TimeUnit.SECONDS))
            httpStatusResponse(400)
        }
        val loading = hasContentDescription(string(R.string.chat_loading))
        val inboxEmpty = text(R.string.chat_empty)
        val filter = compose.onNodeWithContentDescription("Filter")
        val newChat = text(UiR.string.composer_new)
        val failure = hasTestTag("content-read-failure-illustration")
        val sitting = tag("content-empty-illustration")

        releaseLatches(finishProjects) {
            app.responseGate.countDown()
            compose.waitUntil(10_000) { currentList()?.confirmedAt != null }
            waitNode(loading)
            inboxEmpty.assertDoesNotExist()
            sitting.assertDoesNotExist()
            filter.performClick()
            text("Archived").performClick()
            text("No archived chats").assertIsDisplayed()
            sitting.assertIsDisplayed()
            text("Back to Inbox").performClick()

            finishProjects.countDown()
            waitNode(failure)
            compose.onNode(failure).assertIsDisplayed()
            compose.onNode(loading).assertDoesNotExist()
            inboxEmpty.assertDoesNotExist()
            sitting.assertDoesNotExist()
            newChat.assertIsDisplayed()
            text(R.string.chat_metadata_unavailable).assertDoesNotExist()

            app.fixture.projects = {
                jsonResponse("""{"projects":[],"latestEventId":null,"latestSeqId":0}""")
            }
            refreshWorkspaceChats()
            waitText(string(R.string.chat_empty))
            inboxEmpty.assertIsDisplayed()
            compose.onNode(failure).assertDoesNotExist()
            sitting.assertIsDisplayed()
        }
    }

    @Test
    fun aTerminalIndicatorFailureNotifiesWhenTheFirstListArrives() {
        val finishList = CountDownLatch(1)
        val listEvents = app.fixture.events
        app.fixture.events = { request ->
            check(finishList.await(10, TimeUnit.SECONDS))
            listEvents(request)
        }
        app.fixture.indicators = { httpStatusResponse(400) }
        val snackbar = feedbackSnackbar(R.string.chat_refresh_failed)

        releaseLatches(finishList) {
            app.responseGate.countDown()
            compose.waitUntil(10_000) { currentList()?.indicatorsPhase == ChatReadPhase.Failed }
            assertNull(currentList()?.confirmedAt)
            text(R.string.chat_refresh_failed).assertDoesNotExist()

            finishList.countDown()
            awaitListAndNames()
            text("Personal chat").assertIsDisplayed()
            waitNode(snackbar)
            compose.onNode(snackbar).assertIsDisplayed()
        }
    }

    @Test
    fun aLateProjectFailureDoesNotNotifyAfterReturningToTheList() {
        app.responseGate.countDown()
        awaitListAndNames()
        val started = CountDownLatch(1)
        val finishProject = CountDownLatch(1)
        app.fixture.projectEvents = {
            started.countDown()
            check(finishProject.await(10, TimeUnit.SECONDS))
            httpStatusResponse(400)
        }
        val snackbar = feedbackSnackbar(R.string.chat_metadata_unavailable)

        releaseLatches(finishProject) {
            refreshWorkspaceChats()
            compose.waitUntil(10_000) { started.count == 0L }
            text("Personal chat").performClick()
            tag("conversation").assertIsDisplayed()
            tag("chat_list").assertDoesNotExist()
            compose.onNodeWithContentDescription("Back").performClick()
            text("Personal chat").assertIsDisplayed()

            finishProject.countDown()
            compose.waitUntil(10_000) { currentList()?.projectsPhase == ChatReadPhase.Failed }
            text(R.string.chat_metadata_unavailable).assertDoesNotExist()

            refreshWorkspaceChats()
            waitNode(snackbar)
            compose.onNode(snackbar).assertIsDisplayed()
        }
    }
}
