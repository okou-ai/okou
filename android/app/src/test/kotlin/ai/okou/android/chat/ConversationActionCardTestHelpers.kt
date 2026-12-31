package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.artifacts.InlineArtifactImages
import ai.okou.android.remotedevices.*
import androidx.activity.ComponentActivity
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.*
import androidx.compose.ui.unit.*
import androidx.lifecycle.*
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.test.ext.junit.rules.ActivityScenarioRule
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.test.*
import org.junit.Assert.*

internal fun testArtifactActions(
    images: InlineArtifactImages? = null,
    threadId: String = "",
    openInlineImage: ((String, String) -> Unit)? = null,
    open: (String, String) -> Unit = { _, _ -> },
) = ChatArtifactActions(open, null, {}, images, threadId, openInlineImage = openInlineImage)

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

internal fun ComposeTestRule.waitForCardText(value: String): Unit =
    waitUntilAtLeastOneExists(hasText(value), 10_000)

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
    externalActions: ConversationExternalActions? = WorkspaceExternalActions(),
) =
    HistoryMarkdown(
        source,
        MaterialTheme.typography.bodyLarge,
        null,
        messageId,
        artifactTurnKey,
        actionContext = actionContext,
        links = links,
        requireUrlTerminator = requireUrlTerminator,
        externalActions = externalActions,
    )

internal fun ComposeContentTestRule.renderConversationCard(
    content: @Composable () -> Unit,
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
            if (showCard())
                Column(Modifier.width(320.dp).verticalScroll(rememberScrollState())) {
                    content()
                }
        }
    }
    if (fontScale != null)
        CompositionLocalProvider(
            *conversationActionCardLocals(cards),
            LocalDensity provides Density(1f, fontScale),
            content = body,
        )
    else CompositionLocalProvider(*conversationActionCardLocals(cards), content = body)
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
