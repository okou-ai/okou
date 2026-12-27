package ai.okou.android

import ai.okou.android.chat.ChatComposerModel
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ReplyForkOrigin
import ai.okou.android.chat.withDraftComposer
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-rUS-w412dp-h780dp")
internal class WorkspaceReplyForkHostTest : ActivityFileFixture() {
    private val snackbar = SnackbarHostState()
    private val opened = mutableListOf<String>()
    private var source by mutableStateOf<ConfirmedChat?>(testConfirmedChat())

    @Test
    fun secondForkReplacesTheVisibleActionAndGetsItsOwnTimeout() = withHost { model ->
        val first = acceptFork(model, "First")
        advanceAndSettle(2_000)
        text("Open").assertIsDisplayed()
        checkSecondFork(model, first)
    }

    @Test
    fun secondForkStillOpensAfterTheFirstActionExpires() = withHost { model ->
        val first = acceptFork(model, "First")
        text("Open").assertIsDisplayed()
        advanceAndSettle(5_000)
        text("Open").assertDoesNotExist()
        checkSecondFork(model, first)
    }

    @Test
    fun forkActionWaitsForAnErrorAndDisappearsOnSourceExit() = withHost { model ->
        onIdle {
            compose.activity.lifecycleScope.launch {
                snackbar.showFeedbackFailure("Could not refresh")
            }
        }
        acceptFork(model, "Fork")
        text("Could not refresh").assertIsDisplayed()
        text("Open").assertDoesNotExist()
        advanceAndSettle(5_000)
        text("Open").assertIsDisplayed()
        onIdle { source = null }
        advanceAndSettle(500)
        text("Open").assertDoesNotExist()
        assertTrue(opened.isEmpty())
    }

    private fun checkSecondFork(model: ChatComposerModel, first: String) {
        val second = acceptFork(model, "Second")
        assertNotEquals(first, second)
        // Past the first action's deadline, but still within the second action's five seconds.
        advanceAndSettle(4_000)
        text("Open").assertDisplayedAndClick()
        advanceAndSettle(500)
        assertEquals(listOf(second), opened)
        text("Open").assertDoesNotExist()
    }

    private fun acceptFork(model: ChatComposerModel, prompt: String): String {
        val target = onIdle {
            assertTrue(
                model.startFork(ReplyForkOrigin(CHAT_PERSONAL, null, HISTORY_RUN, CHAT_EVENT)),
            )
            val fork = checkNotNull(model.replyFork)
            model.edit(fork, prompt)
            model.send(fork)
            fork
        }
        // Hold the frame clock until the host can consume the accepted ID and close the sheet.
        waitMainIdle { model.uiState.value.entry(target).createdThreadId != null }
        val id = checkNotNull(model.uiState.value.entry(target).createdThreadId)
        advanceAndSettle(500)
        return id
    }

    private fun withHost(block: (ChatComposerModel) -> Unit) = withDraftComposer { model ->
        waitMainIdle { model.uiState.value.journal != null }
        compose.setOkouContent {
            WorkspaceFeedbackHost(snackbar, Modifier)
            WorkspaceReplyForkHost(
                model = model,
                thread = source,
                projects = emptyList(),
                defaultModel = null,
                picker = null,
                images = null,
                snackbar = snackbar,
                isSourceVisible = { _, _ -> true },
                open = { opened += it },
            )
        }
        compose.runWithManualClock { block(model) }
    }
}
