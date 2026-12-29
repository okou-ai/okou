package ai.okou.android

import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.TextDisposition
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Test
import org.robolectric.annotation.Config

/**
 * Cross-feature `:app` integration coverage verifying list, toolbar, composer mounting, preview
 * deduplication, overlay gating, thread/workspace switches, and rotation.
 */
internal class ConversationHostIsolationRootTest : ChatComposerRootTestFixture() {
    private val app
        get() = compose.activity.application as ComposerRootApplication

    @Test
    @Config(qualifiers = "en-rUS-w1200dp-h800dp")
    fun twoPaneWorkspaceSwitchRetiresPreviousComposerAndMountsFreshHost() {
        openReadyChat()
        val firstComposer = readySession().composer

        val switcher = desc("${str(R.string.auth_switch_workspace)}, Workspace A")
        switcher.assertIsDisplayed().performClick()
        awaitLabel("Workspace B").performClick()
        waitIdle("workspace B session ready", 10_000) {
            val current = compose.activity.sessionModel().uiState.value.ready
            current != null &&
                current.identity.workspaceId == "org-b" &&
                current.composer !== firstComposer
        }
        captureOwners()
        val secondComposer = readySession().composer
        assertNotSame(firstComposer, secondComposer)
        awaitLabel("Personal chat").clickAndExpect { waitTag("conversation") }
        awaitConversation { editor?.uiState?.value?.journal != null }
        sendPrompt("Workspace B prompt")
        awaitConversation {
            secondComposer.uiState.value
                .entry(ComposerTarget(CHAT_PERSONAL))
                .receipt
                ?.disposition == TextDisposition.Accepted
        }
        assertNull(firstComposer.uiState.value.entry(ComposerTarget(CHAT_PERSONAL)).receipt)
    }

    private fun openReadyChat(releaseSend: Boolean = true) {
        app.contextGate.countDown()
        if (releaseSend) app.sendGate.countDown()
        awaitLabel("Personal chat").performClick()
        captureOwners()
        awaitConversation { editor?.uiState?.value?.journal != null }
        waitTag("conversation")
    }

    private fun sendPrompt(prompt: String) {
        input().performTextInput(prompt)
        sendButton().assertEnabledAndClick()
    }

    private fun receipt(target: ComposerTarget) =
        editor?.uiState?.value?.entry(target)?.receipt?.disposition
}
