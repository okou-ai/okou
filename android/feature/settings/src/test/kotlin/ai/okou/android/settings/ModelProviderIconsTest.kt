package ai.okou.android.settings

import ai.okou.android.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.SemanticsMatcher as Matcher
import androidx.compose.ui.unit.*
import org.junit.*
import org.junit.Assert.*
import org.robolectric.annotation.Config

internal class ModelProviderIconsTest : SettingsLayoutFixture() {
    @Test
    @Config(qualifiers = "en-rUS-w320dp-h800dp-mdpi", fontScale = 2f)
    fun fullProviderExplainsLimitAndRestoresWholeConnectRowAfterDisconnect() {
        val template = claudeAccount("claude-active", planType = "max")
        val accounts =
            List(10) { index ->
                template.copy(
                    id = "claude-$index",
                    accountEmail = "user$index@example.test",
                    isActive = index == 0,
                )
            }
        val linked = mutableStateOf(accounts)
        val connections = mutableListOf<Pair<ModelAccountProvider, String?>>()
        compose.setContent {
            OkouTheme(dark = false) {
                Column(Modifier.width(288.dp).verticalScroll(rememberScrollState())) {
                    ModelAccounts(
                        workspace = "Test workspace",
                        state = WorkspaceSettingsState(accounts = SettingsRead(linked.value)),
                        viewportHeight = 800.dp,
                        activateAccount = {},
                        connectAccount = { provider, id -> connections.add(provider to id) },
                    )
                }
            }
        }
        desc("Connect account · ChatGPT").assertTextEquals("Connect account").assertIsEnabled()
        val claude = desc("Connect account · Claude")
        val reason = "You’ve reached the 10-account limit."
        claude
            .performScrollTo()
            .assertIsDisplayed()
            .assertIsNotEnabled()
            .assertTextEquals("Connect account", reason)
            .assert(Matcher.expectValue(SemanticsProperties.StateDescription, reason))
            .performTouchInput { click(center) }
        compose.runOnIdle {
            assertTrue(connections.isEmpty())
            linked.value = accounts.dropLast(1)
        }
        claude
            .performScrollTo()
            .assertIsEnabled()
            .assertTextEquals("Connect account")
            .assertWidthIsEqualTo(288.dp)
            .performTouchInput { click(Offset(width - 12.dp.toPx(), centerY)) }
        compose.runOnIdle { assertEquals(listOf(ModelAccountProvider.Claude to null), connections) }
    }

    private fun claudeAccount(
        id: String,
        planType: String? = null,
        usage: SubscriptionUsage? = null,
    ) =
        accountItem(
            id,
            ModelAccountType.CLAUDE_CODE_OAUTH_TOKEN,
            ModelAccountFramework.CLAUDE_CODE,
            "claude@example.test",
            planType,
            usage,
        )

    private fun accountItem(
        id: String,
        type: ModelAccountType,
        framework: ModelAccountFramework,
        email: String,
        planType: String? = null,
        subscriptionUsage: SubscriptionUsage? = null,
    ) =
        ModelAccountSubscription(
            id = id,
            isActive = true,
            type = type,
            framework = framework,
            createdAt = "2026-01-01T00:00:00Z",
            updatedAt = "2026-01-01T00:00:00Z",
            accountEmail = email,
            planType = planType,
            subscriptionUsage = subscriptionUsage,
            needsReconnect = false,
            lastRefreshErrorCode = null,
        )
}
