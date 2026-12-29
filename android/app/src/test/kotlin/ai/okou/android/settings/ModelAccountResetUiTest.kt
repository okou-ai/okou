package ai.okou.android.settings

import ai.okou.android.*
import ai.okou.android.designsystem.foundations.*
import ai.okou.android.settings.ModelAccountFramework as SubFramework
import ai.okou.android.settings.ModelAccountSubscription as SubItem
import ai.okou.android.settings.ModelAccountType as SubType
import ai.okou.android.updates.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.input.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

@Config(qualifiers = "en-rUS-w400dp-h800dp-mdpi")
internal class ModelAccountResetUiTest : ActivityFileFixture() {
    private val fixedNowMillis = 1_765_000_000_000L // 2025-12-06T05:46:40Z
    private val sampleSha = "0123456789abcdef0123456789abcdef01234567"

    @Test
    fun resetDialogRequiresFreshConfirmationAfterIdentityChangeOrRemoval() {
        val original = account()
        val renamed = original.copy(accountEmail = "new@example.test")
        val state = mutableStateOf(accountsState(original))
        val resets = mutableListOf<SubItem>()
        setModelAccounts(state = { state.value }, resetAccount = { resets += it })
        val reset = text("Reset usage")
        val warning = partialText("This can’t be undone.")

        reset.clickAndExpect { warning.assertIsDisplayed() }
        compose.runOnIdle { state.value = accountsState(renamed) }
        warning.assertDoesNotExist()
        compose.runOnIdle { state.value = accountsState(original) }
        warning.assertDoesNotExist()

        reset.clickAndExpect { warning.assertIsDisplayed() }
        compose.runOnIdle { state.value = accountsState() }
        warning.assertDoesNotExist()
        compose.runOnIdle { state.value = accountsState(renamed) }
        warning.assertDoesNotExist()
        assertTrue(resets.isEmpty())

        reset.clickAndExpect { partialText("new@example.test (2 remaining)").assertIsDisplayed() }
        compose.runOnIdle {
            state.value = accountsState(renamed.copy(subscriptionResetCredits = 1L))
        }
        partialText("new@example.test (1 remaining)").assertIsDisplayed()
        confirmResetDialog()
        warning.assertDoesNotExist()
        assertEquals(listOf(renamed), resets)
    }

    @Test
    fun accountWithoutVisibleIdentityOmitsFallbackNameWhileKeepingControls() {
        val state = accountsState(account(id = "codex-hidden", email = null))
        setModelAccounts({ state })
        assertMissing("Account 1", "codex-hidden")
        assertDisplayed(desc("Account 1"), text("Pro"))
        text("Reset usage").assertDisplayedAndClick()
        text(
                "Use 1 reset credit to reset current usage windows for ChatGPT (2 remaining). This can’t be undone.",
            )
            .assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h640dp", application = TestOkouApplication::class)
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun developerOptionsWrapWithoutClippingAt320dpAnd200PercentFontScale() {
        val granted = mutableStateOf(false)
        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale = 2f)) {
                OkouTheme {
                    Column(Modifier.width(320.dp).verticalScroll(rememberScrollState())) {
                        if (granted.value) {
                            DeveloperOptionsPage(remember { SnackbarHostState() }, sampleSha)
                        } else {
                            DeveloperOptionsPlaceholder(visible = true)
                        }
                    }
                }
            }
        }

        val pendingBounds =
            desc("Refreshing feature switches").assertHasNoClickAction().displayedBounds()
        assertMissing("Build commit", sampleSha)
        compose.runOnIdle { granted.value = true }
        assertEquals(pendingBounds, text("Build commit").displayedBounds())
        val shaLayout = unmergedText(sampleSha).assertIsDisplayed().textLayoutResult()
        assertEquals(sampleSha, shaLayout.layoutInput.text.text)
        val message =
            "Expected 40-char commit SHA to wrap across multiple lines at 320dp / 200% font scale " +
                "(lines=${shaLayout.lineCount})"
        assertTrue(message, shaLayout.lineCount > 1)
        val reason =
            "Commit SHA should wrap rather than clip or ellipsize at 320dp / 200% font scale " +
                "(lines=${shaLayout.lineCount}, size=${shaLayout.size}, " +
                "overflowW=${shaLayout.didOverflowWidth}, overflowH=${shaLayout.didOverflowHeight})"
        assertFalse(reason, shaLayout.hasVisualOverflow)
        text("1min").scrollAndAssertDisplayed()
        assertTrue(text("1min").bounds().bottom <= text("7d").bounds().top)
        for (label in listOf("1min", "5min", "1h", "24h", "7d")) {
            text(label).scrollAndAssertDisplayed().assertIsNotEnabled()
            val node = text(label, useUnmergedTree = true).assertIsDisplayed()
            val layout = node.textLayoutResult()
            assertEquals(label, 1, layout.lineCount)
            assertFalse(label, layout.didOverflowHeight || layout.isLineEllipsized(0))
            // String semantics can rebuild a wider paragraph. Check the visible line itself.
            val visible = node.fetchSemanticsNode().boundsInRoot
            val fits = layout.getLineLeft(0) >= -1f && layout.getLineRight(0) <= visible.width + 1f
            assertTrue(label, fits)
            assertEquals(label, layout.size.height.toFloat(), visible.height, 1f)
        }
    }

    private fun accountsState(vararg items: SubItem) =
        WorkspaceSettingsState(accounts = SettingsRead(items.toList()))

    @Composable
    private fun ColumnScope.TestModelAccounts(
        state: WorkspaceSettingsState,
        activateAccount: (String) -> Unit = {},
        resetAccount: (SubItem) -> Unit = {},
        nowMillis: () -> Long = { fixedNowMillis },
    ) =
        ModelAccounts(
            "Test workspace",
            state,
            800.dp,
            activateAccount,
            resetAccount = resetAccount,
            nowMillis = nowMillis,
        )

    private fun setModelAccounts(
        state: () -> WorkspaceSettingsState,
        dark: () -> Boolean = { false },
        nowMillis: () -> Long = { fixedNowMillis },
        activateAccount: (String) -> Unit = {},
        resetAccount: (SubItem) -> Unit = {},
        onColors: ((ColorScheme) -> Unit)? = null,
        interactive: () -> Boolean = { true },
        lifecycleOwner: LifecycleOwner? = null,
    ) = compose.setContent {
        CompositionLocalProvider(
            LocalDestinationInteractive provides interactive(),
            LocalLifecycleOwner provides (lifecycleOwner ?: LocalLifecycleOwner.current),
        ) {
            OkouTheme(dark = dark()) {
                onColors?.invoke(MaterialTheme.colorScheme)
                Column(Modifier.width(360.dp)) {
                    TestModelAccounts(state(), activateAccount, resetAccount, nowMillis)
                }
            }
        }
    }

    private fun confirmResetDialog() =
        node(hasText("Reset usage") and hasClickAction() and hasAnyAncestor(isDialog()))
            .performClick()

    private fun account(
        id: String = "codex-active",
        email: String? = "${id.removePrefix("codex-")}@example.test",
        type: SubType = SubType.CODEX_OAUTH_TOKEN,
        framework: SubFramework = SubFramework.CODEX,
        active: Boolean = true,
        planType: String? = "pro",
        needsReconnect: Boolean = false,
        resetSupported: Boolean? = true,
        resetCredits: Long? = 2L,
        resetExpiry: String? = null,
    ) =
        SubItem(
            id = id,
            isActive = active,
            type = type,
            framework = framework,
            createdAt = "2025-12-01T00:00:00Z",
            updatedAt = "2025-12-01T00:00:00Z",
            accountEmail = email,
            planType = planType,
            needsReconnect = needsReconnect,
            lastRefreshErrorCode = null,
            subscriptionResetSupported = resetSupported,
            subscriptionResetCredits = resetCredits,
            subscriptionResetCreditsNextExpiresAt = resetExpiry,
        )
}
