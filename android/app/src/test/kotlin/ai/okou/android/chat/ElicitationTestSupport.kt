package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.auth.FeatureSwitchSnapshot
import ai.okou.android.chat.ConversationActionContext as ActionContext
import ai.okou.android.connectors.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import androidx.lifecycle.ViewModelStore
import java.util.concurrent.atomic.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import okhttp3.mockwebserver.*
import org.junit.*
import org.robolectric.annotation.*

internal fun elicitationFixtureRequest(fields: String = "", required: String = "") =
    elicitationModelRequest(ordinaryFormPayload(fields, required))

internal fun optionsFixtureRequest(
    payload: String = optionsFixturePayload(),
): OptionsActionRequest =
    (classifyConversationActionUrl(
            optionsFixtureLink(payload),
            ActionContext(CHAT_PERSONAL),
        )
            as ConversationActionBlock.Options)
        .request

@Config(qualifiers = "en-rUS-w412dp-h892dp")
internal abstract class ConversationActionCardTestFixture : ActivityComposeFixture() {
    private val store = ViewModelStore()
    protected val api = RecordingChatComposerService()
    protected val switches = MutableStateFlow(FeatureSwitchSnapshot())
    protected val inCard = inTag("elicitation-action-card")
    protected val inSheet = inTag("elicitation-action-sheet")
    protected val openableCard = hasTestTag("elicitation-action-card") and hasClickAction()

    @After fun dispose(): Unit = compose.runOnUiThread { store.clear() }

    @Composable
    protected fun RenderQaBlocks(blocks: List<HistoryBlock>) =
        UserMessageBlocks(
            blocks = blocks,
            style = MaterialTheme.typography.bodyLarge,
            foreground = MaterialTheme.colorScheme.onSurface,
            mutedForeground = MaterialTheme.colorScheme.onSurfaceVariant,
            quoteBorderColor = MaterialTheme.colorScheme.outlineVariant,
            trigger = null,
        )

    protected fun openSheet() {
        await(openableCard)
        node(openableCard).clickAndExpect { tag("elicitation-action-sheet").assertIsDisplayed() }
    }

    /** Swiping the sheet away or going back leaves the request unanswered. */
    protected fun closeSheet() {
        node(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss))
            .performSemanticsAction(SemanticsActions.Dismiss)
        waitGone(hasTestTag("elicitation-action-sheet"), 5_000)
        await(openableCard and isEnabled())
    }

    protected fun render(
        history: MutableStateFlow<ConversationUiState> = MutableStateFlow(ConversationUiState()),
        fontScale: Float = 1f,
        onFollowup: ((String) -> Unit)? = null,
        inputModeManager: InputModeManager? = null,
        content: @Composable () -> Unit,
    ): ConversationActionCards {
        val cards = ConversationActionCards.forTesting { scope ->
            ConversationActionCardStores(
                elicitationActions =
                    ElicitationActionModel(
                        composer = api,
                        history = history,
                        onAccepted = {},
                        onSessionFailure = { throw it },
                        scope = scope,
                        featureSwitches = switches,
                    ),
                optionsActions =
                    OptionsActionModel(
                        composer = api,
                        history = history,
                        onAccepted = {},
                        onSessionFailure = { throw it },
                        scope = scope,
                    ),
            )
        }
        store.put("cards", cards)
        compose.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(baseDensity.density, fontScale),
                *conversationActionCardLocals(cards),
                LocalConversationFollowup provides onFollowup,
            ) {
                val body: @Composable () -> Unit = {
                    OkouTheme(dark = false) {
                        content()
                        ConversationCardOverlayHost(cards)
                    }
                }
                if (inputModeManager == null) body()
                else
                    CompositionLocalProvider(
                        LocalInputModeManager provides inputModeManager,
                        content = body,
                    )
            }
        }
        return cards
    }

    protected fun awaitCardText(label: String): SemanticsNodeInteraction {
        await(label)
        return text(label)
    }

    protected fun await(label: String) = await(hasText(label))

    protected fun await(matcher: SemanticsMatcher) =
        compose.waitUntilAtLeastOneExists(matcher, 5_000)

    /** A form's card puts its status and its source on one line. */
    protected fun awaitSubmitted() = await(hasText("Response submitted", substring = true))

    protected fun awaitTag(testTag: String) = await(hasTestTag(testTag))

    protected fun resync(cards: ConversationActionCards, before: () -> Unit = {}): Unit = onIdle {
        before()
        cards.onChatChanges(ChatChanges(resync = true))
    }
}
