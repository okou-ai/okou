package ai.okou.android

import ai.okou.android.api.generated.*
import ai.okou.android.artifacts.*
import ai.okou.android.auth.*
import ai.okou.android.chat.*
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.foryou.*
import ai.okou.android.state.*
import ai.okou.android.updates.*
import ai.okou.android.workflows.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.input.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.focus.*
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.*
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import androidx.lifecycle.*
import androidx.navigationevent.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.GraphicsMode

@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class OkouLiveTransitionTest : OkouLiveTransitionFixture() {
    private val keyboardMode = testInputModeManager({ InputMode.Keyboard }) { true }

    @Test
    fun inactiveCategoryReturnPreservesKeyboardFocusUntilInteractive() {
        val search = ChatSearchState().apply { requestTypeFocus() }
        renderNav(LocalInputModeManager provides keyboardMode) {
            WorkspaceSearchScreen(ChatListUiState(confirmedAt = 1L), search, onOpen = {})
        }
        drag()
        onIdle { assertTrue(search.typeFocusRequested) }
        commitBack()
        onIdle { assertFalse(search.typeFocusRequested) }
        tag("search_type_All").assertIsFocused()
    }

    @Test
    fun coveredComposerIgnoresSendAndCanSubmitItsDraftOnReturn() {
        var interactive by mutableStateOf(true)
        val target = ComposerTarget(threadId = CHAT_PERSONAL)
        ComposerApiFixture().use { fixture ->
            withComposerModels { viewModels, journal ->
                val composer = viewModels.createComposer(fixture.service, journal, fixture.identity)
                renderStaticLayer("Composer", { interactive }, useOkouTheme = true) {
                    ChatComposerField(composer, target)
                }
                waitMainIdle { composer.uiState.value.journal != null }
                tag("message_input").performTextInput("Keep this draft")
                val send = desc(compose.activity.getString(UiR.string.composer_send))
                val click = send.clickAction()

                updateAndSettle { interactive = false }
                onIdle { assertTrue(click()) }
                updateAndSettle { interactive = true }
                tag("message_input").assertTextContains("Keep this draft")
                assertTrue(fixture.inputs.isEmpty())

                send.assertEnabledAndClick()
                waitMainIdle { composer.uiState.value.entry(target).receipt != null }
                val accepted = fixture.inputs.values.single()
                assertEquals(CHAT_PERSONAL, accepted.stringField("threadId"))
                assertEquals("Keep this draft", accepted.stringField("prompt"))
            }
        }
    }

    private fun withComposerModels(block: (ViewModelStore, ComposerJournalStore) -> Unit) {
        val models = ViewModelStore()
        val journal = ComposerJournalStore(compose.activity, temporary.newFolder())
        var jobs = emptyList<Job>()
        runWithCleanups(
            { compose.activityRule.scenario.close() },
            {
                compose.runOnUiThread {
                    jobs = models.viewModelScopeJobs()
                    models.clear()
                }
            },
            { awaitJobs(jobs) },
            { runBlocking { withTimeout(5_000) { journal.close() } } },
        ) {
            block(models, journal)
        }
    }

    private fun ViewModelStore.createComposer(
        service: ChatComposerService,
        journal: ComposerJournalStore,
        identity: WorkspaceIdentity = testIdentity,
    ) = own("composer", ChatComposerModel(service, journal, identity, { true }, {}, {}))
}
