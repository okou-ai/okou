package ai.okou.android.chat

import ai.okou.android.ActivityFileFixture
import ai.okou.android.OkouTheme
import ai.okou.android.R
import ai.okou.android.api.generated.CanonicalInteger1
import ai.okou.android.api.generated.ChatArchiveChatThreadsItemServiceTier
import ai.okou.android.api.generated.SendRequestVariant1UserMessage
import ai.okou.android.api.generated.SettledRunUsage
import ai.okou.android.api.generated.SettledRunUsageBreakdownItem
import ai.okou.android.api.generated.SettledRunUsageBreakdownItemProvidersItem
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.testPngBytes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import java.io.File
import java.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-rUS-w412dp-h892dp")
internal class ConversationRenderingBoundaryTest : ActivityFileFixture() {
    private val threadId = "10000000-0000-4000-8000-000000000101"
    private val otherThreadId = "20000000-0000-4000-8000-000000000202"
    private val requestId = "30000000-0000-4000-8000-000000000303"

    private data class FakeExternalAction(
        override val originalUrl: String,
        val badge: String,
    ) : ConversationActionBlock.External

    private data class FakeExternalActions(val enabled: Boolean) : ConversationExternalActions {
        override val cacheKey: Any
            get() = enabled

        override fun classifyUrl(
            value: String,
            context: ConversationActionContext,
        ): ConversationActionBlock? =
            if (enabled && value.endsWith("/external/custom-card")) {
                FakeExternalAction(value, "Host External Card")
            } else {
                null
            }

        @Composable
        override fun Card(
            action: ConversationActionBlock.External,
            messageBlock: String,
            focusPrefix: String,
            links: ConversationLinkActions?,
            modifier: Modifier,
            inlineText: @Composable () -> Unit,
        ) {
            val custom = action as FakeExternalAction
            Text(custom.badge, modifier.testTag("fake-external-card"))
        }
    }

    private class FakeDocumentContinuation : ConversationDocumentContinuation {
        val sentDocuments = mutableListOf<Pair<String, String>>()
        val sentPlain = mutableListOf<Pair<String, String>>()

        override fun recorded(threadId: String, actionId: String): FollowupDelivery? = null

        override suspend fun send(
            threadId: String,
            actionId: String,
            prompt: String,
            sortEventId: String,
        ): FollowupDelivery {
            sentPlain += actionId to prompt
            return FollowupDelivery.Sent
        }

        override suspend fun sendDocument(
            threadId: String,
            actionId: String,
            prompt: String,
            userMessage: SendRequestVariant1UserMessage,
            sortEventId: String,
        ): FollowupDelivery {
            sentDocuments += actionId to prompt
            return FollowupDelivery.Sent
        }

        override suspend fun observeInput(
            threadId: String,
            eventId: String,
        ): ConversationInputObservation = ConversationInputObservation(threadId, eventId, null)
    }

    private class FakeConfirmationClient(
        private val pendingPayload: McpElicitationPayload,
        private val source: ElicitationConfirmationSource,
    ) : ElicitationConfirmationClient {
        var reverifyCount = 0
        var answerCount = 0
        var lastGrant: ElicitationToolGrant? = null
        var lastResponse: ElicitationResponse? = null

        override suspend fun readForm(
            threadId: String,
            requestId: String,
        ): ElicitationConfirmationForm<McpElicitationPayload> =
            ElicitationConfirmationForm.Pending(pendingPayload, "token-1", source)

        override suspend fun reverify() {
            reverifyCount++
        }

        override suspend fun answerForm(
            threadId: String,
            requestId: String,
            token: String,
            response: ElicitationResponse,
            grant: ElicitationToolGrant?,
        ): ElicitationConfirmationCallback {
            answerCount++
            lastGrant = grant
            lastResponse = response
            return ElicitationConfirmationCallback("Confirmed by member", refused = false)
        }
    }

    private fun encodePayload(json: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray(Charsets.UTF_8))

    @Test
    fun plainLinksFallbackWhenExternalActionsAreAbsentAndCacheInvalidatesOnCapabilityChange() {
        val opened = mutableListOf<ConversationLink>()
        val cache = ReplyMarkdownCache()
        var externalEnabled by mutableStateOf(false)
        var latestLayout: ReplyMarkdown? = null
        val externalUrl = "https://app.okou.ai/external/custom-card"
        val badBuiltIn = "$ElicitationPath$requestId?payload=invalid&threadId=$otherThreadId"
        val source = "[Open external]($externalUrl)\n\n[Broken question]($badBuiltIn)"
        val blocks = listOf(HistoryBlock(HistoryBlockKind.Text, source))
        val context = ConversationActionContext(threadId)

        compose.setContent {
            val actions = remember(externalEnabled) { FakeExternalActions(externalEnabled) }
            val links = remember {
                ConversationLinkActions(
                    open = { link, _ -> opened += link },
                    restoreKey = null,
                    restored = {},
                )
            }
            CompositionLocalProvider(LocalReplyMarkdownCache provides cache) {
                OkouTheme {
                    val (layout, _) =
                        rememberReplyMarkdown(
                            messageId = "reply-1",
                            blocks = blocks,
                            earlier = emptyList(),
                            artifacts = null,
                            interactiveLinks = true,
                            showCode = false,
                            requireUrlTerminator = false,
                            actionContext = context,
                            beforeParsedLayout = null,
                            externalActions = actions,
                        )
                    SideEffect { latestLayout = layout }
                    HistoryMarkdown(
                        source = source,
                        style = MaterialTheme.typography.bodyLarge,
                        artifacts = null,
                        messageId = "reply-1",
                        artifactTurnKey = "reply-1",
                        links = links,
                        actionContext = context,
                        externalActions = actions,
                    )
                }
            }
        }

        compose.onNodeWithText("Open external").assertIsDisplayed()
        compose.onNodeWithTag("fake-external-card").assertDoesNotExist()
        compose.onNodeWithTag("conversation_unavailable_action_card").assertIsDisplayed()
        val firstLayout = compose.runOnIdle { checkNotNull(latestLayout) }

        compose.runOnIdle { externalEnabled = true }
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasTestTag("fake-external-card")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Host External Card").assertIsDisplayed()
        val secondLayout = compose.runOnIdle { checkNotNull(latestLayout) }
        assertNotSame(firstLayout, secondLayout)
        assertTrue(opened.isEmpty())
    }

    @Test
    fun userAttachmentsUseDecoupledVisualSourceAndArtifactPresentation() {
        val localPng = File(temporary.root, "photo.png").apply { writeBytes(testPngBytes(16, 16)) }
        val imageRef = ChatAttachmentReference("att-1", "photo.png", "image/png", 128L)
        val failedRef = ChatAttachmentReference("att-2", "remote.png", "image/png", 256L)
        val docRef = ChatAttachmentReference("att-3", "notes.txt", "text/plain", 64L)
        val opened = mutableListOf<Pair<Int, String>>()
        val retried = mutableListOf<String>()

        val visualSource =
            object : ConversationAttachmentVisualSource {
                override fun canUseUploadedVisual(attachment: ChatAttachmentReference): Boolean =
                    true

                @Composable
                override fun observeRemoteVisual(
                    attachment: ChatAttachmentReference,
                    widthPx: Int,
                    fetch: Boolean,
                ): ConversationRemoteVisual? =
                    if (attachment.id == failedRef.id) {
                        ConversationRemoteVisual(
                            bitmap = null,
                            isAnimated = false,
                            status = ConversationRemoteVisualStatus.Unavailable,
                        )
                    } else null

                override fun retryFailedVisual(attachment: ChatAttachmentReference) {
                    retried += attachment.id
                }
            }

        val presentation =
            object : ConversationArtifactPresentation {
                override val parser = object : ConversationArtifactParser {}
                override val visualSource = visualSource

                override fun withRestoreKey(key: String?): ConversationArtifactPresentation = this

                override fun openMessageAttachments(
                    attachments: List<ChatAttachmentReference>,
                    index: Int,
                    localFiles: Map<String, File>,
                    focusKey: String,
                ) {
                    opened += index to focusKey
                }

                @Composable
                override fun rememberMarkdownEmbeds(
                    blocks: List<MarkdownBlock>,
                    compactReply: Boolean,
                    focusPrefix: String,
                    artifactTurnKey: String,
                    links: ConversationLinkActions?,
                    highlight: ConversationFindHighlight?,
                    findImage: String?,
                    renderAction: MarkdownActionSlot,
                ): MarkdownEmbedSlots = MarkdownEmbedSlots(renderAction = renderAction)
            }

        compose.setContent {
            OkouTheme {
                Column(Modifier.width(320.dp)) {
                    ChatMessageAttachments(
                        messageId = "user-msg-1",
                        attachments = listOf(imageRef, docRef, failedRef),
                        artifacts = presentation,
                        localFiles = mapOf(imageRef.id to localPng, failedRef.id to localPng),
                    )
                }
            }
        }

        compose.onNodeWithText("notes.txt").assertIsDisplayed().performClick()
        assertEquals(listOf(1 to "chat-attachment/user-msg-1/1/att-3"), opened)

        compose.onNode(hasContentDescription("Try again")).assertIsDisplayed().performClick()
        assertEquals(listOf("att-2"), retried)
    }

    @Test
    fun modelNoticeUsagePanelWorkflowRecapAndVoiceHookRenderWithoutFeatureImports() {
        val played = mutableListOf<List<String>>()
        val voiceHook =
            object : ConversationVoicePlayback {
                @Composable
                override fun MessagePlayer(clipIds: List<String>) {
                    Text(
                        "Host voice ${clipIds.joinToString(",")}",
                        Modifier.testTag("fake-voice-player"),
                    )
                    SideEffect { if (played.isEmpty()) played += clipIds }
                }
            }
        var attachVoice by mutableStateOf(true)
        var connectorLabels by mutableStateOf(mapOf("github" to "GitHub Workspace"))
        val usage =
            SettledRunUsage(
                CanonicalInteger1,
                25L,
                "2026-12-25T00:00:00Z",
                listOf(
                    SettledRunUsageBreakdownItem(
                        "model",
                        25L,
                        listOf(SettledRunUsageBreakdownItemProvidersItem("acme", "Acme Pro", 25L)),
                    ),
                ),
            )
        val recap =
            HistoryWorkflowRecap(
                workflowId = "wf-1",
                title = "Nightly check",
                subtitle = null,
                icon = "zap",
                steps = listOf(HistoryWorkflowRecap.Step("Sync", connectors = listOf("github"))),
                outputs = emptyList(),
            )
        val voiceMessage =
            ConversationMessage(
                HistoryMessage(
                    id = "voice-msg",
                    runId = null,
                    role = HistoryRole.User,
                    blocks =
                        listOf(
                            HistoryBlock(HistoryBlockKind.Voice, "", voiceClipIds = listOf("c1")),
                        ),
                ),
            )
        val recapMessage =
            ConversationMessage(
                HistoryMessage(
                    id = "recap-msg",
                    runId = "run-1",
                    role = HistoryRole.Assistant,
                    blocks =
                        listOf(
                            HistoryBlock(HistoryBlockKind.WorkflowRecap, "", workflowRecap = recap),
                        ),
                ),
            )
        val modelChange =
            HistoryModelChange(
                HistoryModelChangeKind.Model,
                HistoryModelSelection(
                    selectedModel = "custom-model-id",
                    serviceTier = ChatArchiveChatThreadsItemServiceTier.PRIORITY,
                ),
            )
        val autoChange =
            HistoryModelChange(
                HistoryModelChangeKind.Model,
                HistoryModelSelection(selectedModel = "auto"),
            )
        var resolvedCustom = ""
        var resolvedAuto = ""

        compose.setContent {
            val recapNames =
                remember(connectorLabels) { WorkflowRecapConnectorNames { connectorLabels } }
            CompositionLocalProvider(
                LocalConversationVoicePlayback provides if (attachVoice) voiceHook else null,
                LocalWorkflowRecapConnectorNames provides recapNames,
            ) {
                OkouTheme {
                    Column(Modifier.width(360.dp)) {
                        resolvedCustom =
                            conversationModelNoticeLabel(
                                modelChange,
                                mapOf("custom-model-id" to "Custom Model"),
                            )
                        resolvedAuto = conversationModelNoticeLabel(autoChange)
                        ConversationModelNotice(resolvedCustom)
                        ConversationMessageRow(voiceMessage)
                        ConversationMessageRow(recapMessage)
                        ConversationUsagePanel(
                            usage = usage,
                            onDismiss = {},
                            formatRows = {
                                listOf(ConversationUsageRow("host", "Host Model Row", 25L))
                            },
                        )
                    }
                }
            }
        }

        assertTrue(resolvedCustom.contains("Custom Model"))
        assertTrue(resolvedAuto.contains(compose.activity.getString(UiR.string.app_name)))
        compose.onNodeWithTag("fake-voice-player").assertIsDisplayed()
        assertEquals(listOf(listOf("c1")), played)
        compose.onAllNodesWithText("GitHub Workspace").onFirst().assertIsDisplayed()
        compose.onNodeWithText("Host Model Row").assertIsDisplayed()

        compose.runOnIdle {
            attachVoice = false
            connectorLabels = mapOf("github" to "GitHub Renamed")
        }
        compose.onNodeWithTag("fake-voice-player").assertDoesNotExist()
        compose.onNodeWithTag("voice-clip").assertIsDisplayed().assertIsNotEnabled()
        compose.onAllNodesWithText("GitHub Renamed").onFirst().assertIsDisplayed()
    }

    @Test
    fun builtInOptionsAndMemberConfirmationWorkThroughPureBoundaryFakes() {
        val continuation = FakeDocumentContinuation()
        val history = MutableStateFlow(ConversationUiState())
        val optionsJson =
            """{"title":"Pick cadence","options":[{"id":"daily","label":"Daily","preview":"Run daily"},{"id":"weekly","label":"Weekly","preview":"Run weekly"}],"actions":[{"type":"confirm","label":"Confirm"}]}"""
        val optionsRequest = checkNotNull(parseOptionsFence(optionsJson, threadId, "msg-opt/0", 0))
        val grantJson =
            """{"v":1,"source":"Okou","grant":{"slug":"calendar","toolName":"create_event"},"title":"Allow tool?","message":"Allow calendar to create events?","requestedSchema":{"type":"object","properties":{"duration":{"type":"string","enum":["1h","24h","7d","always"],"default":"1h"}},"required":["duration"]}}"""
        val authoritativePayload =
            parseMemberConfirmationPayload(Json.parseToJsonElement(grantJson).jsonObject)
                .copy(grant = ElicitationToolGrant("calendar", "create_event"))
        val grantPayload =
            encodePayload(
                """{"v":1,"confirmation":"member","grant":{"slug":"calendar","toolName":"create_event"}}""",
            )
        val grantUrl = "$ElicitationPath$requestId?payload=$grantPayload&threadId=$threadId"
        val grantAction =
            classifyBuiltInConversationActionUrl(grantUrl, ConversationActionContext(threadId))
                as ConversationActionBlock.Elicitation
        val confirmations =
            FakeConfirmationClient(authoritativePayload, ElicitationConfirmationSource.Okou)
        val approvalPresentation =
            object : ConversationApprovalPresentation {
                @Composable
                override fun GrantDurationPicker(
                    selectedWireValue: String,
                    enabled: Boolean,
                    onSelect: (String) -> Unit,
                ) {
                    Button(
                        onClick = { onSelect("24h") },
                        enabled = enabled,
                        modifier = Modifier.testTag("fake-duration-picker"),
                    ) {
                        Text("Duration: $selectedWireValue")
                    }
                }

                @Composable
                override fun GmailProviderLogo() {
                    Text("Gmail")
                }
            }

        compose.setContent {
            val scope = rememberCoroutineScope()
            val builtIn =
                remember(scope) {
                    val overlays = ConversationOverlayCoordinator(scope)
                    val optionsModel =
                        OptionsActionModel(continuation, history, {}, { throw it }, scope)
                    val elicitationModel =
                        ElicitationActionModel(
                            continuation = continuation,
                            history = history,
                            onAccepted = {},
                            onSessionFailure = { throw it },
                            scope = scope,
                            memberConfirmations = confirmations,
                        )
                    ConversationBuiltInCards(
                        overlays = overlays,
                        elicitationActions = elicitationModel,
                        optionsActions = optionsModel,
                        approvalPresentation = approvalPresentation,
                    )
                }
            CompositionLocalProvider(LocalConversationBuiltInCards provides builtIn) {
                OkouTheme {
                    Column(Modifier.width(360.dp)) {
                        OptionsActionCard(optionsRequest)
                        ElicitationActionCard(grantAction.request)
                    }
                    ConversationOverlayContentHost(builtIn.overlays)
                }
            }
        }

        val selector = hasTestTag("options-action-selector") and hasClickAction()
        compose.waitUntil(5_000) { compose.onAllNodes(selector).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(selector).performClick()
        compose.onNode(hasText("Weekly")).assertIsDisplayed().performClick()
        compose.onNodeWithTag("options-action-confirm").performClick()
        compose.waitUntil(5_000) { continuation.sentDocuments.isNotEmpty() }
        assertEquals(optionsRequest.requestId, continuation.sentDocuments.first().first)

        val allowLabel = compose.activity.getString(R.string.elicitation_allow)
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasText(allowLabel)).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("fake-duration-picker").assertIsDisplayed().performClick()
        compose.onNodeWithText("Duration: 24h").assertIsDisplayed()
        compose.onNodeWithText(allowLabel).performClick()
        compose.waitUntil(5_000) { confirmations.answerCount == 1 }
        assertEquals(1, confirmations.reverifyCount)
        assertEquals(ElicitationToolGrant("calendar", "create_event"), confirmations.lastGrant)
        assertEquals(
            JsonObject(mapOf("duration" to JsonPrimitive("24h"))),
            (confirmations.lastResponse as ElicitationResponse.Accept).content,
        )
    }

    @Test
    fun builtInElicitationFormUsesCoreUiDateClearControlsWithoutFeatureBrowser() {
        val continuation = FakeDocumentContinuation()
        val history = MutableStateFlow(ConversationUiState())
        val formJson =
            """{"v":1,"title":"Schedule","message":"Pick a date","requestedSchema":{"type":"object","properties":{"day":{"type":"string","format":"date","title":"Launch day","default":"2026-12-25"}},"required":[]}}"""
        val formUrl =
            "$ElicitationPath$requestId?payload=${encodePayload(formJson)}&threadId=$threadId"
        val formAction =
            classifyBuiltInConversationActionUrl(formUrl, ConversationActionContext(threadId))
                as ConversationActionBlock.Elicitation
        lateinit var builtInRef: ConversationBuiltInCards

        compose.setContent {
            val scope = rememberCoroutineScope()
            val builtIn =
                remember(scope) {
                    val overlays = ConversationOverlayCoordinator(scope)
                    val elicitationModel =
                        ElicitationActionModel(
                            continuation = continuation,
                            history = history,
                            onAccepted = {},
                            onSessionFailure = { throw it },
                            scope = scope,
                        )
                    ConversationBuiltInCards(
                        overlays = overlays,
                        elicitationActions = elicitationModel,
                    )
                }
            builtInRef = builtIn
            CompositionLocalProvider(LocalConversationBuiltInCards provides builtIn) {
                OkouTheme {
                    ElicitationActionCard(formAction.request)
                    ConversationOverlayContentHost(builtIn.overlays)
                }
            }
        }

        val openCard =
            hasTestTag("elicitation-action-card") and
                hasText("Schedule", substring = true) and
                hasClickAction()
        compose.waitUntil(5_000) { compose.onAllNodes(openCard).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(openCard).performClick()
        val chooseDate = compose.activity.getString(UiR.string.browser_input_choose_date)
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasText(chooseDate)).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText(chooseDate).assertIsDisplayed()
        assertSame(
            ConversationFormOverlay::class.java,
            builtInRef.overlays.activeOverlay?.javaClass,
        )
        val clearLabel = compose.activity.getString(UiR.string.browser_input_clear)
        compose.onNodeWithText(clearLabel).assertIsDisplayed().performClick()
        compose.runOnIdle {
            val editor =
                checkNotNull(builtInRef.elicitationActions?.currentCard(formAction.request)?.editor)
            assertEquals("", editor.textInputs["day"]?.state?.text?.toString())
        }
    }

    @Test
    fun builtInDateAndTimeConversionRoundTripsInCoreUi() {
        val millis = checkNotNull(isoDateMillis("2026-12-25"))
        assertEquals("2026-12-25", isoDateFromMillis(millis))
        assertEquals(IsoClockTime(14, 30, 0, 0), isoLocalTime("14:30"))
        assertEquals(null, isoLocalTime("25:00"))
    }
}
