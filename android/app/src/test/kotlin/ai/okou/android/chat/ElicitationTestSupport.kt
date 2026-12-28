package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.auth.FeatureSwitchSnapshot
import ai.okou.android.chat.ConversationActionContext as ActionContext
import ai.okou.android.connectors.*
import ai.okou.android.connectors.MemberConfirmationCallback as Confirmation
import ai.okou.android.settings.CodexResetModel
import ai.okou.android.settings.CodexResetRequest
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
import okio.ByteString.Companion.encodeUtf8
import org.junit.*
import org.robolectric.annotation.*

internal const val ElicitationTestId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
internal const val ElicitationFixtureFields =
    """
    "choice":{"type":"string","title":"Access","oneOf":[{"const":"once","title":"Allow once"}]},
    "tags":{"type":"array","items":{"anyOf":[{"const":"work","title":"Work"},{"const":"home","title":"Home"}]}},
    "include":{"type":"boolean"},
    "limit":{"type":"integer","minimum":0,"maximum":10},
    "reference":{"type":"string","format":"uri"},
    "when":{"type":"string","format":"date-time"}
"""

internal fun elicitationFixtureLink(
    fields: String = "",
    required: String = "",
    thread: String = CHAT_PERSONAL,
): String {
    val payload =
        """{"v":1,"source":"Example tool","title":"Review  request","message":"確認してください 🔎","requestedSchema":{"type":"object","properties":{$fields},"required":[$required]}}"""
    return elicitationLink(payload, thread)
}

internal fun elicitationLink(payload: String, thread: String = CHAT_PERSONAL) =
    "/elicitation/$ElicitationTestId?payload=${payload.encodeUtf8().base64Url().trimEnd('=')}&threadId=$thread"

internal fun elicitationFixtureRequest(fields: String = "", required: String = "") =
    (classifyConversationActionUrl(
            elicitationFixtureLink(fields, required),
            ActionContext(CHAT_PERSONAL),
        )
            as ConversationActionBlock.Elicitation)
        .request

internal fun memberConfirmationFixtureLink(
    payload: String = """{"v":1,"confirmation":"member"}""",
    thread: String = CHAT_PERSONAL,
): String = elicitationLink(payload, thread)

internal fun memberConfirmationFixtureRequest(
    payload: String = """{"v":1,"confirmation":"member"}""",
    thread: String = CHAT_PERSONAL,
): ElicitationActionRequest =
    (classifyConversationActionUrl(
            memberConfirmationFixtureLink(payload, thread),
            ActionContext(thread),
        )
            as ConversationActionBlock.Elicitation)
        .request

internal fun optionsFixtureRequest(
    payload: String = optionsFixturePayload(),
): OptionsActionRequest =
    (classifyConversationActionUrl(
            optionsFixtureLink(payload),
            ActionContext(CHAT_PERSONAL),
        )
            as ConversationActionBlock.Options)
        .request

internal class FakeMemberConfirmationBackend {
    val events = mutableListOf<String>()
    val reads = mutableListOf<Pair<String, String>>()
    val answers = mutableListOf<AnsweredCall>()
    var reverifyCount = 0

    var onRead: suspend (String, String) -> MemberConfirmationForm<McpElicitationPayload> =
        { _, _ ->
            pendingMemberForm()
        }
    var onReverify: suspend () -> Unit = {}
    var onAnswer: suspend (String, String, String, ElicitationResponse) -> Confirmation =
        { _, _, _, response ->
            val message = "Saved callback (${response.action})"
            Confirmation(message = message, refused = response !is ElicitationResponse.Accept)
        }

    data class AnsweredCall(
        val threadId: String,
        val requestId: String,
        val token: String,
        val response: ElicitationResponse,
        val grant: MemberToolGrant?,
    )

    fun service(): MemberConfirmationService =
        MemberConfirmationService(
            readFormAction = { threadId, requestId ->
                events += "read"
                reads += threadId to requestId
                onRead(threadId, requestId)
            },
            reverifyAction = {
                events += "reverify"
                reverifyCount++
                onReverify()
            },
            answerFormAction = { threadId, requestId, token, response, grant ->
                events += "answer:${response.action}"
                answers += AnsweredCall(threadId, requestId, token, response, grant)
                onAnswer(threadId, requestId, token, response)
            },
        )
}

internal const val MemberConfirmationTestToken = "11111111-2222-4333-8444-555555555555"

internal fun memberPayload(
    source: String? = "google-drive",
    title: String? = "Share file?",
    toolContext: String? = "google-drive · share · user@example.com",
    message: String = "Share launch plan with team@example.com?",
    fields: String =
        """"approval_choice":{"type":"string","title":"File access","enum":["ALLOW_ONCE","ALLOW_RESOURCE_ALWAYS","DENY_ONCE"],"enumNames":["Allow once","Always allow this file","Don't allow"]}""",
    required: String = """"approval_choice"""",
): McpElicitationPayload {
    val sourcePart = source?.let { """"source":"$it",""" }.orEmpty()
    val titlePart = title?.let { """"title":"$it",""" }.orEmpty()
    val contextPart = toolContext?.let { """"toolContext":"$it",""" }.orEmpty()
    val json =
        """{"v":1,$sourcePart$titlePart$contextPart"message":"$message","requestedSchema":{"type":"object","properties":{$fields},"required":[$required]}}"""
    return parseMemberConfirmationPayload(parseJsonObject(json))
}

internal fun pendingMemberForm(
    payload: McpElicitationPayload = memberPayload(),
    source: MemberConfirmationSource = MemberConfirmationSource.Provider,
) = MemberConfirmationForm.Pending(payload, MemberConfirmationTestToken, source)

internal fun answeredMemberForm(
    message: String,
    refused: Boolean,
    payload: McpElicitationPayload = memberPayload(),
) = MemberConfirmationForm.Answered(payload, Confirmation(message, refused))

internal fun answeredMemberForm(
    callback: Confirmation,
    payload: McpElicitationPayload = memberPayload(),
) = MemberConfirmationForm.Answered(payload, callback)

internal fun memberGrantRequest() =
    memberConfirmationFixtureRequest(
        """{"v":1,"confirmation":"member","grant":{"slug":"gmail","toolName":"create_label"}}""",
    )

internal fun memberGrantForm() =
    pendingMemberForm(
        memberPayload(
                source = "Okou",
                title = "Allow connector tool?",
                toolContext = null,
                message = "Allow gmail to use create_label?",
                fields =
                    """"duration":{"type":"string","enum":["1h","24h","7d","always"],"default":"1h"}""",
                required = """"duration"""",
            )
            .copy(grant = ElicitationToolGrant("gmail", "create_label")),
        source = MemberConfirmationSource.Okou,
    )

@Config(qualifiers = "en-rUS-w412dp-h892dp")
internal abstract class ConversationActionCardTestFixture : ActivityComposeFixture() {
    private val store = ViewModelStore()
    protected val api = RecordingChatComposerService()
    protected val switches = MutableStateFlow(FeatureSwitchSnapshot())
    protected open val memberConfirmations: MemberConfirmationService? = null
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
                        memberConfirmations = memberConfirmations?.elicitationClient,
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

    protected fun awaitEnabled(label: String) = await(hasText(label) and isEnabled())

    protected fun awaitIn(label: String, scope: SemanticsMatcher) = await(hasText(label) and scope)

    protected fun awaitTag(testTag: String) = await(hasTestTag(testTag))

    protected fun withHeldSend(block: () -> Unit) {
        val release = CompletableDeferred<Unit>()
        api.send = { release.await() }
        completeOnExit(release) { block() }
    }

    protected fun resync(cards: ConversationActionCards, before: () -> Unit = {}): Unit = onIdle {
        before()
        cards.onChatChanges(ChatChanges(resync = true))
    }
}

internal abstract class CodexResetCardFixture : ActivityComposeFixture() {
    private val resetThreadId = "10000000-0000-7000-8000-000000000001"
    protected val resetAccountId = "22222222-2222-4222-8222-222222222222"
    protected val resetKey = "33333333-3333-4333-8333-333333333333"
    protected val resetRequest = CodexResetRequest(resetAccountId, resetKey)
    protected val resetIdentity = "codex-team-account@example.test"
    private val resetLink = "/subscriptions/$resetAccountId/reset?idempotencyKey=$resetKey"
    private val activeCardsJob = AtomicReference<Job?>(null)
    protected val activeResetModel = AtomicReference<CodexResetModel?>(null)

    protected fun openReset() = compose.openApproval("conversation_codex_reset")

    protected fun ChatListApiFixture.stubResetApi(
        onRead: () -> MockResponse,
        onReset: ((RecordedRequest) -> MockResponse)? = null,
    ): Unit = interceptCommand { request ->
        when (request.path) {
            "/api/me/subscriptions/$resetAccountId" -> onRead()
            "/api/me/model-provider-accounts/$resetAccountId/subscription-reset" ->
                onReset?.invoke(request)
            else -> null
        }
    }

    protected fun withResetFixture(block: (ChatListApiFixture) -> Unit): Unit =
        ChatListApiFixture().use { fixture ->
            activeCardsJob.set(null)
            activeResetModel.set(null)
            try {
                block(fixture)
            } finally {
                activeResetModel.set(null)
                try {
                    compose.activityRule.scenario.close()
                } finally {
                    activeCardsJob.getAndSet(null)?.let { job ->
                        compose.runOnUiThread { job.cancel() }
                        waitMainIdle("codex reset cards cancellation to complete") {
                            job.isCompleted
                        }
                    }
                }
            }
        }

    protected fun renderResetCard(
        fixture: ChatListApiFixture,
        fontScale: Float? = 1f,
        invalidations: Flow<Unit> = emptyFlow(),
        showCard: () -> Boolean = { true },
    ): Unit =
        compose.renderMarkdownActionCard(
            threadId = resetThreadId,
            markdown = "[Reset usage]($resetLink)",
            invalidations = invalidations.map { ChatChanges(runModels = true) },
            fontScale = fontScale,
            includeOverlayHost = true,
            showCard = showCard,
        ) { scope ->
            activeCardsJob.set(scope.coroutineContext.job)
            val codexResets = CodexResetModel(fixture.service.conversationActions, {}, scope)
            activeResetModel.set(codexResets)
            ConversationActionCardStores(codexResets = codexResets)
        }
}
