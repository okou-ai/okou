package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.connectors.*
import android.view.WindowManager
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.lifecycle.viewmodel.compose.viewModel
import java.util.concurrent.CountDownLatch
import kotlin.time.Duration.Companion.minutes
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@Config(qualifiers = "en-rUS-w412dp-h892dp")
internal class ChatCardSheetDesignConformanceTest : ActivityComposeFixture() {

    private val onSheet = inTag("connector-sheet")
    private val inActions = inTag("connector-authorization-actions")
    private val anyProgress =
        SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)

    @Test
    @KeyboardInput
    fun builtinConnectorOAuthStartUsesInButtonPendingStateRetainsFocusAndReservesFooterSpace() {
        ConnectorApiFixture().use { fixture ->
            val target = ConnectorAccountTarget(ConnectorTarget.Builtin("sample"), null)
            val detail =
                ConnectorServiceDetail(
                    entry = ConnectorEntry("sample", "Sample", "Sample", null, null, null),
                    methods = listOf(oauthMethod()),
                    showGoogleWarning = true,
                    hasPermissions = false,
                )
            var detailRead by mutableStateOf(ConnectorRead(data = detail))
            var action by mutableStateOf<ConnectorAction?>(null)
            var canModify by mutableStateOf(true)
            compose.setContent {
                val model = viewModel {
                    ConnectorModel(fixture.service, { true }, sessionFailure = { throw it })
                }
                OkouTheme(dark = false) {
                    ConnectorAuthorizationSheet(
                        model = model,
                        service = "Sample",
                        detail = detailRead,
                        account = null,
                        addingAccount = false,
                        canModify = canModify,
                        action = action,
                        cancel = {},
                        readFeedback = remember { SnackbarHostState() },
                    )
                }
            }

            assertOAuthSubmittingFooter(
                startBusy = {
                    canModify = false
                    action = ConnectorAction(target, busy = true, startsAuthorization = true)
                },
                failWithNetwork = {
                    canModify = true
                    action = ConnectorAction(target, problem = ConnectorProblem.Network)
                },
                verifyNoContinueWhileBusy = true,
            )

            // A busy action without any loaded auth method must not render a Submitting button.
            compose.runOnIdle {
                detailRead = ConnectorRead()
                canModify = false
                action = ConnectorAction(target, busy = true)
            }
            node(hasText("Submitting…") and inActions).assertDoesNotExist()
            node(hasText("Cancel") and inActions).assertIsDisplayed()
        }
    }

    @Test
    fun connectorAccountAuthorizationHostKeepsSingleSheetAcrossLoadingReadyUnavailableAndFailure() {
        // Loading -> ready stays in the exact same Dialog without recreating SettingsSheet.
        val detailGate = CountDownLatch(1)
        ConnectorApiFixture().use { fixture ->
            fixture.detailReplyGate = detailGate
            fixture.expectedCalendarReconnectId = null
            releaseLatches(detailGate) {
                mountConnectorAuthorization(fixture, key = "host-loading")
                compose.runOnIdle {}
                compose.waitUntilAtLeastOneExists(hasTestTag("connector-sheet"), 5_000)
                // The fixture already has Calendar accounts, even while the catalog is loading.
                val adding = hasText("Add account") and onSheet
                compose.waitUntilAtLeastOneExists(adding, 5_000)
                node(adding).assertIsDisplayed()
                node(hasText("Cancel") and onSheet).assertDisplayedAndEnabled()
                val loadingDialog = checkNotNull(ShadowDialog.getLatestDialog())

                detailGate.countDown()
                val matcher = hasText("Add account · Google Calendar") and onSheet
                compose.waitUntilAtLeastOneExists(matcher, 10_000)
                compose.waitUntilAtLeastOneExists(
                    hasText("Check authorization") and onSheet,
                    10_000,
                )
                assertEquals(1, fixture.oauthStartRequests.get())
                assertSame(loadingDialog, ShadowDialog.getLatestDialog())
            }
        }

        fun assertUnavailableSheet(
            key: String,
            expectedNotice: String,
            connectionId: String? = null,
            configure: (ConnectorApiFixture) -> Unit = {},
        ) {
            compose.activityRule.scenario.recreate()
            ConnectorApiFixture().use { fixture ->
                configure(fixture)
                mountConnectorAuthorization(fixture, key = key, connectionId = connectionId)
                compose.waitUntilAtLeastOneExists(hasText(expectedNotice) and onSheet, 10_000)
                node(hasText("Cancel") and onSheet).assertDisplayedAndEnabled()
                node(hasText("Continue to provider") and onSheet).assertDoesNotExist()
            }
        }

        // Missing reauthorize target account stays in the same connector-sheet with unavailable
        // notice.
        assertUnavailableSheet(
            key = "host-missing",
            expectedNotice = "This account is no longer available.",
            connectionId = "missing-account-id",
        )
        // Detail read failure renders load-failed notice inside the same connector-sheet.
        assertUnavailableSheet(key = "host-failure", expectedNotice = "Couldn’t load connectors.") {
            it.denyCatalogDetail = true
        }
    }

    @Test
    fun builtinConnectorSheetSecuresSecretFieldsAndClearsSecretsOnDispose(): Unit =
        ConnectorApiFixture().use { fixture ->
            val oauth = oauthMethod()
            val manualPasswordMethod =
                ConnectorAuthMethod(
                    id = "manual",
                    label = "API Key",
                    grantKind = ConnectorAuthGrantKind.Manual,
                    manualFields =
                        listOf(
                            ConnectorManualField(
                                id = "api_key",
                                label = "API Key",
                                required = true,
                                inputType = ConnectorManualFieldInputType.Password,
                            ),
                        ),
                )
            val entry = ConnectorEntry("sample", "Sample", "Sample", null, null, null)
            var methods by mutableStateOf(listOf(oauth))
            var action by mutableStateOf<ConnectorAction?>(null)
            var visible by mutableStateOf(true)

            compose.setContent {
                val model = viewModel {
                    ConnectorModel(fixture.service, { true }, sessionFailure = { throw it })
                }
                OkouTheme(dark = false) {
                    if (visible)
                        ConnectorAuthorizationSheet(
                            model = model,
                            service = "Sample",
                            detail =
                                ConnectorRead(
                                    data =
                                        ConnectorServiceDetail(
                                            entry = entry,
                                            methods = methods,
                                            hasPermissions = false,
                                        ),
                                ),
                            account = null,
                            addingAccount = false,
                            canModify = true,
                            action = action,
                            cancel = {},
                            readFeedback = remember { SnackbarHostState() },
                        )
                }
            }

            // Non-secret OAuth method leaves FLAG_SECURE off.
            node(hasText("Continue to provider") and onSheet).assertIsDisplayed()
            assertFalse(latestDialogHasFlagSecure())

            // Manual PASSWORD field sets FLAG_SECURE and clears input on dispose/reopen.
            compose.runOnIdle { methods = listOf(manualPasswordMethod) }
            assertSecuredAndClearedOnDispose("Connect account", "manual-secret-value") {
                visible = it
            }

            // External authorization code sets FLAG_SECURE and clears code on dispose/reopen.
            val externalAction =
                ConnectorAction(
                    target = ConnectorAccountTarget(ConnectorTarget.Builtin("sample"), null),
                    authorization =
                        ConnectorAuthorization.External(
                            url = "https://provider.example/external".toHttpUrl(),
                            sessionId = "ext-session-1",
                            sessionToken = "ext-token-1",
                            expiresIn = 10.minutes,
                        ),
                )
            compose.runOnIdle {
                methods = listOf(oauth)
                action = externalAction
            }
            assertSecuredAndClearedOnDispose("Confirm code", "returned-secret-code") {
                visible = it
            }
        }

    private fun assertOAuthSubmittingFooter(
        startBusy: () -> Unit,
        failWithNetwork: () -> Unit,
        verifyNoContinueWhileBusy: Boolean = false,
    ) {
        val continueButton =
            node(hasText("Continue to provider") and hasClickAction() and inActions)
        continueButton.assertDisplayedAndEnabled()
        continueButton.focus()
        continueButton.assertIsFocused()
        val idleBounds = continueButton.bounds()

        compose.runOnIdle(startBusy)
        val submittingButton = node(hasText("Submitting…") and hasClickAction() and inActions)
        submittingButton.assertIsDisplayed().assertIsNotEnabled().assertIsFocused()
        assertEquals(idleBounds, submittingButton.bounds())
        compose.onAllNodes(hasText("Submitting…") and inActions).assertCountEquals(1)
        compose.onAllNodes(anyProgress and inActions).assertCountEquals(0)
        if (verifyNoContinueWhileBusy)
            node(hasText("Continue to provider") and inActions).assertDoesNotExist()

        compose.runOnIdle(failWithNetwork)
        val restored = node(hasText("Continue to provider") and inActions)
        if (verifyNoContinueWhileBusy) restored.assertIsEnabled()
        assertEquals(idleBounds, restored.bounds())
    }

    private fun assertSecuredAndClearedOnDispose(
        submitLabel: String,
        secretValue: String,
        setVisible: (Boolean) -> Unit,
    ) {
        val input = node(hasTestTag("connector-input") and hasSetTextAction())
        input.assertIsDisplayed()
        assertTrue(latestDialogHasFlagSecure())
        val submit = node(hasText(submitLabel) and hasClickAction() and inActions)
        submit.assertIsNotEnabled()
        input.replaceTextAndExpect(secretValue) { submit.assertIsEnabled() }

        updateAndSettle { setVisible(false) }
        compose.runOnIdle { setVisible(true) }
        node(hasText(submitLabel) and hasClickAction() and inActions).assertIsNotEnabled()
    }

    private fun oauthMethod() =
        ConnectorAuthMethod("oauth", label = "OAuth", grantKind = ConnectorAuthGrantKind.AuthCode)

    private fun mountConnectorAuthorization(
        fixture: ConnectorApiFixture,
        key: String,
        connectionId: String? = null,
    ): ConnectorModel {
        lateinit var model: ConnectorModel
        compose.setContent {
            model =
                viewModel(key = key) {
                    ConnectorModel(fixture.service, { true }, sessionFailure = { throw it }).apply {
                        setOpen(true, loadBrowse = false)
                        select(ConnectorTarget.Builtin(CONNECTOR_CALENDAR))
                    }
                }
            OkouTheme(dark = false) {
                ConnectorAccountAuthorizationHost(model, CONNECTOR_CALENDAR, connectionId, {})
            }
        }
        return model
    }

    private fun latestDialogHasFlagSecure(): Boolean {
        var secured = false
        compose.runOnIdle {
            val dialog = checkNotNull(ShadowDialog.getLatestDialog())
            secured =
                checkNotNull(dialog.window).attributes.flags and
                    WindowManager.LayoutParams.FLAG_SECURE != 0
        }
        return secured
    }
}
