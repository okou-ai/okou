package ai.okou.android.chat

import ai.okou.android.ActivityFileFixture
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.setOkouContent
import ai.okou.android.testConfirmedChat
import ai.okou.android.waitMainIdle
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.onEach
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-rUS-w400dp-h800dp")
internal class ComposerMentionDirectoryHostUiTest : ActivityFileFixture() {
    private fun openComposerField(model: ChatComposerModel, target: ComposerTarget) {
        compose.runOnUiThread { model.open(target) }
        compose.setOkouContent {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                ChatComposerField(model, target)
            }
        }
    }

    @Test
    fun inlineMentionPickerReusesInitialSnapshotDeliversPreCollectionChangesAndRevalidatesRevocation() {
        verifyMentionPickerPreCollectionAndRevocation(compactSheet = false)
    }

    @Test
    @Config(qualifiers = "en-rUS-w600dp-h180dp")
    fun compactMentionSheetDeliversPreCollectionChangesAndRejectsRevokedSelection() {
        verifyMentionPickerPreCollectionAndRevocation(compactSheet = true)
    }

    private fun verifyMentionPickerPreCollectionAndRevocation(compactSheet: Boolean) {
        val gammaId = "a1b2c3d4-0000-4000-8000-000000000003"
        val alphaChat = testConfirmedChat(CHAT_PERSONAL, title = "Alpha chat")
        val gammaChat = testConfirmedChat(gammaId, title = "Gamma chat")
        val listState = MutableStateFlow(ChatListUiState(confirmedThreads = listOf(alphaChat)))
        val rawDirectory = listState.composerMentionDirectory()
        val pauseUpdates = MutableStateFlow<CompletableDeferred<Unit>?>(null)
        var injectedBeforeCollection = false
        val directory =
            object : ComposerMentionDirectory by rawDirectory {
                override fun observe(
                    destination: MentionDestination,
                ): ComposerMentionCatalogObservation {
                    val base = rawDirectory.observe(destination)
                    if (!injectedBeforeCollection) {
                        injectedBeforeCollection = true
                        // Mutate after initial read and before collection starts.
                        listState.value =
                            listState.value.withUpdates(
                                confirmedThreads = listOf(gammaChat, alphaChat),
                            )
                    }
                    return ComposerMentionCatalogObservation(
                        initial = base.initial,
                        updates = base.updates.onEach { pauseUpdates.value?.await() },
                        currentProject = base.currentProject,
                    )
                }
            }
        val mentions =
            ComposerMentions(
                directory = directory,
                loadComputers = null,
                loadArtifacts = null,
                invalidations = emptyFlow(),
                authorized = { true },
                sessionFailure = { throw it },
            )
        val target = ComposerTarget()
        val gate = CompletableDeferred<Unit>()
        try {
            withDraftComposer(compose.activity, temporary.root, mentionSource = mentions) { model ->
                openComposerField(model, target)
                waitMainIdle { model.uiState.value.journal != null }
                assertEquals(0, listState.subscriptionCount.value)

                val input = tag("message_input")
                input.performClick().performTextInput("@")
                if (compactSheet) waitExists(hasTestTag("composer-mention-search"))
                // Change published between initial read and flow collection reaches the picker.
                waitDesc("Gamma chat, chat")
                if (!compactSheet) waitDesc("Alpha chat, chat")
                assertEquals(1, listState.subscriptionCount.value)

                // Pause UI update delivery, then hide Gamma chat before tapping it.
                pauseUpdates.value = gate
                listState.value =
                    listState.value.withUpdates(
                        confirmedThreads = listOf(gammaChat.copy(hidden = true), alphaChat),
                    )
                desc("Gamma chat, chat").performClick()
                compose.waitForIdle()
                assertTrue(model.uiState.value.mentions(target).isEmpty())

                val _ = gate.complete(Unit)
                pauseUpdates.value = null
                waitMainIdle {
                    compose
                        .onAllNodesWithContentDescription("Gamma chat, chat")
                        .fetchSemanticsNodes()
                        .isEmpty()
                }
                waitDesc("Alpha chat, chat")
                desc("Alpha chat, chat").performClick()
                waitMainIdle {
                    model.uiState.value.mentions(target).singleOrNull()?.target ==
                        ComposerMentionTarget.Chat(CHAT_PERSONAL, "Alpha chat")
                }
                waitMainIdle { listState.subscriptionCount.value == 0 }
            }
        } finally {
            val _ = gate.complete(Unit)
        }
    }
}
