package ai.okou.android.settings

import ai.okou.android.*
import ai.okou.android.designsystem.foundations.*
import ai.okou.android.settings.ModelAccountFramework as SubFramework
import ai.okou.android.settings.ModelAccountSubscription as SubItem
import ai.okou.android.settings.ModelAccountType as SubType
import ai.okou.android.state.SettingsDestination
import ai.okou.android.updates.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.*
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import androidx.compose.ui.unit.width
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

@Config(qualifiers = "en-rUS-w400dp-h800dp-mdpi")
internal class ModelAccountResetUiTest : ActivityFileFixture() {
    private val sampleSha = "0123456789abcdef0123456789abcdef01234567"
    private val changes =
        MutableSharedFlow<WorkspaceSettingsRealtimeInvalidation>(extraBufferCapacity = 1)
    private var accounts = emptyList<SubItem>()
    private val resets = mutableListOf<String>()
    private var pageKey by mutableIntStateOf(0)

    @Test
    @KeyboardInput
    fun restoredAccountCannotReviveTheOpenResetDialog() =
        withAccounts(account()) { model ->
            val original = accounts.single()
            val reset = text("Reset usage")
            val warning = partialText("This can’t be undone.")
            val confirm =
                node(hasText("Reset usage") and hasClickAction() and hasAnyAncestor(isDialog()))

            fun checkRecovery(intermediate: SubItem?, clickBeforeNextFrame: Boolean = false) {
                reset.focus(assertSuccess = false).assertIsFocused().press(Key.Enter)
                warning.assertIsDisplayed()
                val staleClick = confirm.clickAction()
                compose.runWithManualClock {
                    model.refresh(intermediate)
                    model.refresh(original)
                    if (clickBeforeNextFrame) compose.runOnUiThread { assertTrue(staleClick()) }
                }
                warning.assertDoesNotExist()
                reset.assertIsFocused()
                assertTrue(resets.isEmpty())
            }

            checkRecovery(original.copy(subscriptionResetCredits = 0L))
            checkRecovery(original.copy(accountEmail = "new@example.test"))
            checkRecovery(null, clickBeforeNextFrame = true)

            reset.press(Key.Enter)
            warning.assertIsDisplayed()
            compose.runOnIdle { pageKey++ }
            warning.assertIsDisplayed()
            model.refresh(original.copy(accountEmail = "new@example.test"))
            warning.assertDoesNotExist()
            reset.assertIsFocused()
            model.refresh(original)
            warning.assertDoesNotExist()
            reset.clickAndExpect {
                partialText("active@example.test (2 remaining)").assertIsDisplayed()
            }
            model.refresh(original.copy(subscriptionResetCredits = 1L))
            partialText("active@example.test (1 remaining)").assertIsDisplayed()
            confirm.performClick()
            warning.assertDoesNotExist()
            assertEquals(listOf(original.id), resets)
        }

    @Test
    fun accountWithoutVisibleIdentityOmitsFallbackNameWhileKeepingControls() =
        withAccounts(account(id = "codex-hidden", email = null)) {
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

    private fun WorkspaceSettingsModel.refresh(next: SubItem?) {
        compose.runOnUiThread {
            accounts = listOfNotNull(next)
            check(changes.tryEmit(WorkspaceSettingsRealtimeInvalidation(billing = true)))
        }
        waitMainIdle("Subscriptions refreshed") { uiState.value.accounts.value == accounts }
    }

    private fun withAccounts(initial: SubItem, test: (WorkspaceSettingsModel) -> Unit) =
        ChatListApiFixture().use { api ->
            accounts = listOf(initial)
            val service =
                object : TestWorkspaceSettingsService(api.service.settings) {
                    override suspend fun recoverySubscriptions() =
                        ModelAccountSubscriptions(accounts)

                    override suspend fun resetSubscription(
                        accountId: String,
                        idempotencyKey: String,
                    ): SubscriptionResetResult {
                        resets += accountId
                        return SubscriptionResetResult(SubscriptionResetOutcome.RESET)
                    }
                }
            val model = compose.runOnUiThread {
                val scope = compose.activity.lifecycleScope
                val prefs =
                    PreferenceDataStoreFactory.create(scope = scope) {
                        temporary.root.resolve("defaults.preferences_pb")
                    }
                WorkspaceSettingsModel(
                        service,
                        api.identity,
                        DefaultModelStore(prefs, scope),
                        initialWorkspaceAdmin = false,
                        readWorkspaceAdmin = { false },
                        authorized = { true },
                        onSessionFailure = { throw it },
                        realtimeInvalidations = changes,
                    )
                    .also { it.visible(SettingsDestination.ModelAccounts) }
            }
            try {
                compose.setContent {
                    OkouTheme {
                        Column(Modifier.width(360.dp)) {
                            key(pageKey) {
                                WorkspaceSettingsDataPage(
                                    SettingsDestination.ModelAccounts,
                                    "Test workspace",
                                    model,
                                    800.dp,
                                )
                            }
                        }
                    }
                }
                test(model)
            } finally {
                compose.runOnUiThread { model.viewModelScope.cancel() }
            }
        }

    private fun account(
        id: String = "codex-active",
        email: String? = "${id.removePrefix("codex-")}@example.test",
    ) =
        SubItem(
            id = id,
            isActive = true,
            type = SubType.CODEX_OAUTH_TOKEN,
            framework = SubFramework.CODEX,
            createdAt = "2025-12-01T00:00:00Z",
            updatedAt = "2025-12-01T00:00:00Z",
            accountEmail = email,
            planType = "pro",
            needsReconnect = false,
            lastRefreshErrorCode = null,
            subscriptionResetSupported = true,
            subscriptionResetCredits = 2L,
        )
}
