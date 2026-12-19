package ai.okou.android.chat

import ai.okou.android.OkouTheme
import androidx.activity.ComponentActivity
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
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.test.ext.junit.rules.ActivityScenarioRule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

internal fun ComposeTestRule.assertStatusColor(text: String, expected: Color) {
    onNodeWithText(text, useUnmergedTree = true).assertTextColor(expected)
}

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

internal fun ComposeContentTestRule.renderMarkdownActionCard(
    threadId: String,
    markdown: String,
    invalidations: Flow<ChatChanges> = emptyFlow(),
    fontScale: Float? = null,
    dark: Boolean = false,
    includeOverlayHost: Boolean = false,
    showCard: () -> Boolean = { true },
    stores: (CoroutineScope) -> ConversationActionCardStores,
) {
    setContent {
        val cards = viewModel {
            ConversationActionCards.forTesting(changes = invalidations, build = stores)
        }
        val body: @Composable () -> Unit = {
            OkouTheme(dark = dark) {
                if (includeOverlayHost) ConversationCardOverlayHost(cards)
                if (showCard()) {
                    Column(Modifier.width(320.dp).verticalScroll(rememberScrollState())) {
                        HistoryMarkdown(
                            source = markdown,
                            style = MaterialTheme.typography.bodyLarge,
                            artifacts = null,
                            messageId = "assistant-message",
                            artifactTurnKey = "assistant-message",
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
}
