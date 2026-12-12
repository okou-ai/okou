package ai.okou.android.chat

import ai.okou.android.ComposerApiFixture
import ai.okou.android.ComposerWorkflowApiFixture
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = TestOkouApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ComposerWorkflowVisitTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun firstVisibleSuggestionsUseUpdatesReceivedWhileSnackbarSuppressedThem() {
        ComposerApiFixture().use { fixture ->
            ComposerWorkflowApiFixture(fixture).apply { recent = emptyList() }
            val journal = ComposerJournalStore(compose.activity, temporary.root)
            val owners = ViewModelStore()
            try {
                val model =
                    ViewModelProvider.create(
                            owners,
                            viewModelFactory {
                                initializer {
                                    ChatComposerModel(
                                        fixture.service,
                                        journal,
                                        fixture.identity,
                                        { true },
                                        {},
                                        {},
                                    )
                                }
                            },
                        )[ChatComposerModel::class]
                val target = ComposerTarget()
                val feedback = SnackbarHostState()
                compose.runOnIdle { model.open(target) }
                compose.setContent {
                    OkouTheme(false) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                            ChatComposerField(model, target, conversationSnackbar = feedback)
                        }
                    }
                }
                await { model.uiState.value.journal != null }
                val input = compose.onNodeWithTag("message_input")
                compose.runOnIdle {
                    model.viewModelScope.launch {
                        feedback.showSnackbar("Notice", duration = SnackbarDuration.Indefinite)
                    }
                }
                await { feedback.currentSnackbarData != null }
                input.performClick().performTextInput("/")
                await { model.workflowCatalog?.state?.value?.snapshot != null }
                compose.onNodeWithTag("composer-workflow-popup").assertDoesNotExist()
                compose.runOnIdle {
                    // A prior accepted send can settle while this editor's candidates are hidden.
                    model.workflowCatalog?.accepted("/review-changes")
                }
                await {
                    model.workflowCatalog?.state?.value?.snapshot?.recent?.firstOrNull() ==
                        ComposerWorkflowApiFixture.ReviewId
                }
                compose.runOnIdle { feedback.currentSnackbarData?.dismiss() }
                compose.waitUntilExactlyOneExists(hasTestTag("composer-workflow-popup"), 5_000)
                compose.onNodeWithText("Recently used").assertIsDisplayed()
                compose.onNodeWithText("/review-changes").assertIsDisplayed()
            } finally {
                owners.clear()
                runBlocking { journal.close() }
            }
        }
    }

    private fun await(condition: () -> Boolean) {
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            condition()
        }
    }
}
