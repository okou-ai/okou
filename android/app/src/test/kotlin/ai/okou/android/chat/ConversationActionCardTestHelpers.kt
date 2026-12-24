package ai.okou.android.chat

import ai.okou.android.OkouTheme
import ai.okou.android.RecordingChatComposerService
import ai.okou.android.TestChatComposerService
import ai.okou.android.api.ApiFailure
import ai.okou.android.artifacts.InlineArtifactImages
import ai.okou.android.drainScopeJobs
import ai.okou.android.remotedevices.RemoteDeviceDuration
import ai.okou.android.remotedevices.RemoteDeviceHostLiveState
import ai.okou.android.runStep
import ai.okou.android.settings.ModelAccountFramework
import ai.okou.android.settings.ModelAccountSubscription
import ai.okou.android.settings.ModelAccountType
import ai.okou.android.textLayoutResult
import ai.okou.android.withTestMain
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.test.ext.junit.rules.ActivityScenarioRule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

internal fun resettableCodexSubscription(
    accountId: String,
    email: String = "$accountId@example.test",
) =
    ModelAccountSubscription(
        id = accountId,
        type = ModelAccountType.CODEX_OAUTH_TOKEN,
        framework = ModelAccountFramework.CODEX,
        accountEmail = email,
        createdAt = "2026-12-07T00:00:00Z",
        updatedAt = "2026-12-07T00:00:00Z",
        needsReconnect = false,
        lastRefreshErrorCode = null,
        subscriptionResetSupported = true,
        subscriptionResetCredits = 1,
    )

internal fun testArtifactActions(
    images: InlineArtifactImages? = null,
    threadId: String = "",
    openInlineImage: ((String, String) -> Unit)? = null,
    open: (String, String) -> Unit = { _, _ -> },
) = ChatArtifactActions(open, null, {}, images, threadId, openInlineImage = openInlineImage)

internal fun testLinkActions(
    canOpenTrigger: (ConversationLink) -> Boolean = { true },
    open: (ConversationLink, String) -> Unit = { _, _ -> },
) = ConversationLinkActions(open, null, {}, canOpenTrigger)

internal fun SemanticsNodeInteraction.assertTextColor(expected: Color) {
    val layout = textLayoutResult().layoutInput
    assertEquals(layout.text.text, expected, layout.style.color)
}

internal fun ComposeTestRule.assertStatusColor(text: String, expected: Color) {
    onNode(hasText(text) and inApprovalSheet, useUnmergedTree = true).assertTextColor(expected)
}

internal val inApprovalSheet = hasAnyAncestor(hasTestTag(ConversationApprovalSheetTag))

/** Taps the summary card tagged [testTag] once it can open, and waits for its sheet. */
internal fun ComposeTestRule.openApproval(testTag: String, timeoutMillis: Long = 10_000) {
    val card = hasTestTag(testTag) and hasClickAction()
    waitUntilAtLeastOneExists(card, timeoutMillis)
    onNode(card).performClick()
    waitUntilAtLeastOneExists(hasTestTag(ConversationApprovalSheetTag), timeoutMillis)
}

internal fun ComposeTestRule.closeApproval() {
    onNode(hasContentDescription("Close") and inApprovalSheet).performClick()
    waitUntilDoesNotExist(hasTestTag(ConversationApprovalSheetTag), 5_000)
}

/** What the open sheet says; its card repeats the status in its one line. */
internal fun ComposeTestRule.onApprovalText(text: String) =
    onNode(hasText(text) and inApprovalSheet)

internal fun ComposeTestRule.waitForCardText(value: String) {
    waitUntilAtLeastOneExists(hasText(value), 10_000)
}

internal fun ComposeTestRule.tapCardAction(value: String, fromDialog: Boolean = false) {
    val button =
        hasText(value) and
            hasClickAction() and
            if (fromDialog) hasAnyAncestor(isDialog()) else !hasAnyAncestor(isDialog())
    waitUntilAtLeastOneExists(button, 10_000)
    onNode(button).performClick()
}

internal fun AndroidComposeTestRule<ActivityScenarioRule<ComponentActivity>, ComponentActivity>
    .reenterForeground() {
    val scenario = activityRule.scenario
    scenario.moveToState(Lifecycle.State.STARTED)
    scenario.moveToState(Lifecycle.State.RESUMED)
}

@Composable
internal fun ActionCardMarkdown(
    source: String,
    actionContext: ConversationActionContext,
    messageId: String = "assistant-message",
    artifactTurnKey: String = messageId,
    links: ConversationLinkActions? = null,
    requireUrlTerminator: Boolean = false,
) {
    HistoryMarkdown(
        source,
        MaterialTheme.typography.bodyLarge,
        null,
        messageId,
        artifactTurnKey,
        actionContext = actionContext,
        links = links,
        requireUrlTerminator = requireUrlTerminator,
    )
}

internal fun ComposeContentTestRule.renderMarkdownActionCard(
    threadId: String,
    markdown: String,
    invalidations: Flow<ChatChanges> = emptyFlow(),
    fontScale: Float? = null,
    dark: Boolean = false,
    includeOverlayHost: Boolean = false,
    showCard: () -> Boolean = { true },
    stores: (CoroutineScope) -> ConversationActionCardStores,
) = setContent {
    val cards = viewModel {
        ConversationActionCards.forTesting(changes = invalidations, build = stores)
    }
    val body: @Composable () -> Unit = {
        OkouTheme(dark = dark) {
            if (includeOverlayHost) ConversationCardOverlayHost(cards)
            if (showCard()) {
                Column(Modifier.width(320.dp).verticalScroll(rememberScrollState())) {
                    ActionCardMarkdown(
                        source = markdown,
                        actionContext = ConversationActionContext(threadId),
                    )
                }
            }
        }
    }
    if (fontScale != null) {
        CompositionLocalProvider(
            LocalConversationActionCards provides cards,
            LocalDensity provides Density(1f, fontScale),
            content = body,
        )
    } else {
        CompositionLocalProvider(LocalConversationActionCards provides cards, content = body)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal suspend fun TestScope.withActionCardModels(
    key: String = "cards",
    build: TestScope.(CoroutineScope) -> ConversationActionCardStores,
    block: suspend TestScope.(ConversationActionCards) -> Unit,
) =
    withTestMain(StandardTestDispatcher(testScheduler)) {
        val store = ViewModelStore()
        var cards: ConversationActionCards? = null
        try {
            val created = ConversationActionCards.forTesting { scope -> build(scope) }
            cards = created
            store.put(key, created)
            block(created)
        } finally {
            val owner = cards?.viewModelScope?.coroutineContext?.get(Job)
            try {
                store.clear()
                runCurrent()
            } finally {
                drainScopeJobs(listOfNotNull(owner))
            }
        }
    }

@OptIn(ExperimentalCoroutinesApi::class)
internal fun runActionCardModelTest(
    key: String = "cards",
    build: TestScope.(CoroutineScope) -> ConversationActionCardStores,
    block: suspend TestScope.(ConversationActionCards) -> Unit,
) = runTest { withActionCardModels(key, build, block) }

internal fun testRemoteDeviceService(
    directory: suspend () -> RemoteDeviceDirectorySnapshot = { error("Unexpected directory") },
    presence: suspend (String) -> RemoteDeviceHostLiveState = {
        error("Unexpected host $it")
    },
    approveConnection: suspend (String, String) -> ApprovedRemoteDevice = { _, _ ->
        error("Unexpected connection approval")
    },
    approveService:
        suspend (
            String,
            RemoteDeviceAccessTarget,
            String,
            RemoteDeviceDuration,
            RemoteDeviceRequest?,
        ) -> Unit =
        { _, _, _, _, _ ->
            error("Unexpected service approval")
        },
): RemoteDeviceActionService =
    object : RemoteDeviceActionService {
        override suspend fun remoteDeviceDirectory() = directory()

        override suspend fun hostPresence(hostId: String) = presence(hostId)

        override suspend fun approveRemoteConnection(threadId: String, deviceId: String) =
            approveConnection(threadId, deviceId)

        override suspend fun approveRemoteDeviceService(
            deviceId: String,
            target: RemoteDeviceAccessTarget,
            threadId: String,
            duration: RemoteDeviceDuration,
            batch: RemoteDeviceRequest?,
        ) = approveService(deviceId, target, threadId, duration, batch)
    }

@OptIn(ExperimentalCoroutinesApi::class)
internal fun ActionCardModelEnv<ElicitationActionModel>.activateReady(
    request: ElicitationActionRequest,
) {
    model.activate(request)
    runCurrent()
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class ActionCardModelEnv<M>(
    val scope: TestScope,
    val api: RecordingChatComposerService,
    val model: M,
    val history: MutableStateFlow<ConversationUiState>,
    val accepted: List<String>,
    val sessionFailures: List<ApiFailure>,
) {
    fun runCurrent() = scope.runCurrent()

    inline fun runStep(action: () -> Unit) = scope.runStep(action)
}

internal fun runElicitationModel(
    key: String = "elicitation",
    onSessionFailure: ((ApiFailure) -> Unit)? = { throw it },
    block: suspend ActionCardModelEnv<ElicitationActionModel>.() -> Unit,
) =
    runComposerActionCardModel(
        key = key,
        onSessionFailure = onSessionFailure,
        buildStores = { api, history, onAccepted, fail, scope ->
            ConversationActionCardStores(
                elicitationActions = ElicitationActionModel(api, history, onAccepted, fail, scope),
            )
        },
        selectModel = { it.elicitationActions },
        block = block,
    )

@OptIn(ExperimentalCoroutinesApi::class)
internal fun <M> runComposerActionCardModel(
    key: String,
    onSessionFailure: ((ApiFailure) -> Unit)? = { throw it },
    buildStores:
        (
            RecordingChatComposerService,
            MutableStateFlow<ConversationUiState>,
            (String) -> Unit,
            (ApiFailure) -> Unit,
            CoroutineScope,
        ) -> ConversationActionCardStores,
    selectModel: (ConversationActionCards) -> M?,
    block: suspend ActionCardModelEnv<M>.() -> Unit,
) {
    val api = RecordingChatComposerService()
    val history = MutableStateFlow(ConversationUiState())
    val accepted = mutableListOf<String>()
    val sessionFailures = mutableListOf<ApiFailure>()
    val failureHandler: (ApiFailure) -> Unit = { error ->
        sessionFailures += error
        onSessionFailure?.invoke(error)
    }
    runActionCardModelTest(
        key = key,
        build = { scope -> buildStores(api, history, { accepted += it }, failureHandler, scope) },
    ) { cards ->
        block(
            ActionCardModelEnv(
                this,
                api,
                checkNotNull(selectModel(cards)),
                history,
                accepted,
                sessionFailures,
            ),
        )
    }
}

internal fun ComposeTestRule.emitUnitChange(
    changes: MutableSharedFlow<Unit>,
    update: () -> Unit,
): Unit = runOnIdle {
    update()
    check(changes.tryEmit(Unit))
}

internal fun SemanticsNodeInteraction.focusAndClick() {
    performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
    assertIsFocused().performClick()
}

internal fun ComposeContentTestRule.setRemoteDeviceCardContent(
    service: RemoteDeviceActionService,
    composer: ChatComposerService = TestChatComposerService(),
    changes: Flow<Unit> = emptyFlow(),
    history: StateFlow<ConversationUiState>? = null,
    dark: Boolean = false,
    density: Density? = null,
    width: Dp? = null,
    scrollable: Boolean = false,
    includeOverlayHost: Boolean = false,
    onCards: (ConversationActionCards) -> Unit = {},
    content: @Composable () -> Unit,
) = setContent {
    val cards = viewModel {
        ConversationActionCards.forTesting(
            changes.map { ChatChanges(remoteDevices = true) },
        ) { scope ->
            ConversationActionCardStores(
                remoteDeviceActions =
                    RemoteDeviceActionModel(
                        service,
                        ChatActionContinuation(composer, history),
                        scope,
                        {},
                        {},
                    ),
            )
        }
    }
    onCards(cards)
    val providers =
        listOfNotNull(
            LocalConversationActionCards provides cards,
            density?.let { LocalDensity provides it },
        )
    CompositionLocalProvider(*providers.toTypedArray()) {
        OkouTheme(dark = dark) {
            if (width != null) {
                val modifier =
                    if (scrollable) {
                        Modifier.width(width).verticalScroll(rememberScrollState())
                    } else {
                        Modifier.width(width)
                    }
                Box(modifier) { content() }
            } else {
                content()
            }
            if (includeOverlayHost) ConversationCardOverlayHost(cards)
        }
    }
}
