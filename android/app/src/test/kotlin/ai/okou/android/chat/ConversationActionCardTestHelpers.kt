package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.artifacts.InlineArtifactImages
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.*
import androidx.compose.ui.unit.*
import androidx.lifecycle.*
import androidx.lifecycle.viewmodel.compose.viewModel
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

internal val inApprovalSheet = hasAnyAncestor(hasTestTag(ConversationApprovalSheetTag))

/** Taps the summary card tagged [testTag] once it can open, and waits for its sheet. */
internal fun ComposeTestRule.openApproval(testTag: String, timeoutMillis: Long = 10_000) {
    val card = hasTestTag(testTag) and hasClickAction()
    waitUntilAtLeastOneExists(card, timeoutMillis)
    onNode(card).performClick()
    waitUntilAtLeastOneExists(hasTestTag(ConversationApprovalSheetTag), timeoutMillis)
}

/** What the open sheet says; its card repeats the status in its one line. */
internal fun ComposeTestRule.onApprovalText(text: String) =
    onNode(hasText(text) and inApprovalSheet)

internal fun ComposeTestRule.waitForCardText(value: String): Unit =
    waitUntilAtLeastOneExists(hasText(value), 10_000)

internal fun ComposeTestRule.tapDialogAction(value: String) {
    val button = hasText(value) and hasClickAction() and hasAnyAncestor(isDialog())
    waitUntilAtLeastOneExists(button, 10_000)
    onNode(button).performClick()
}

@Composable
internal fun ActionCardMarkdown(
    source: String,
    actionContext: ConversationActionContext,
    messageId: String = "assistant-message",
    links: ConversationLinkActions? = null,
) =
    HistoryMarkdown(
        source,
        MaterialTheme.typography.bodyLarge,
        null,
        messageId,
        messageId,
        actionContext = actionContext,
        links = links,
        requireUrlTerminator = false,
        externalActions = WorkspaceExternalActions(),
    )

internal fun ComposeContentTestRule.renderConversationCard(
    content: @Composable () -> Unit,
    invalidations: Flow<ChatChanges> = emptyFlow(),
    fontScale: Float? = null,
    stores: (CoroutineScope) -> ConversationActionCardStores,
) = setContent {
    val cards = viewModel {
        ConversationActionCards.forTesting(changes = invalidations, build = stores)
    }
    val body: @Composable () -> Unit = {
        OkouTheme(dark = false) {
            Column(Modifier.width(320.dp).verticalScroll(rememberScrollState())) { content() }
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
