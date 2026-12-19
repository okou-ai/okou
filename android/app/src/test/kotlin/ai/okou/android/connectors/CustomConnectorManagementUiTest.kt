package ai.okou.android.connectors

import ai.okou.android.ConnectorApiFixture
import ai.okou.android.FixtureCustomConnector
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.WorkspaceHubStandalone
import ai.okou.android.chat.WorkspaceSearchType
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.job
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

private const val MGMT_OWNER_HTTP_ID = "88888888-8888-4888-8888-888888888881"
private const val MGMT_OWNER_MCP_ID = "88888888-8888-4888-8888-888888888882"
private const val MGMT_VIEWER_ID = "88888888-8888-4888-8888-888888888883"
private const val MGMT_EDITOR_ID = "88888888-8888-4888-8888-888888888884"
private const val MGMT_OWNER_ACCOUNT_ID = "99999999-9999-4999-8999-999999999991"

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h892dp", application = TestOkouApplication::class)
class CustomConnectorManagementUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun ownersSeeEditShareDeleteEditorsSeeEditOnlyAndViewersSeeNoMoreMenu() =
        withHub(
            initialType = WorkspaceSearchType.Connectors,
            configure = ::seedOwnershipFixture,
        ) { _, _ ->
            val viewerTag = ConnectorTarget.Custom(MGMT_VIEWER_ID).rowKey
            val editorTag = ConnectorTarget.Custom(MGMT_EDITOR_ID).rowKey
            val ownerTag = ConnectorTarget.Custom(MGMT_OWNER_HTTP_ID).rowKey

            compose.waitUntilAtLeastOneExists(hasTestTag(viewerTag), 10_000)

            // Non-owner viewer does not see More menu.
            compose.onNodeWithTag(viewerTag).performScrollTo().performClick()
            compose.waitUntilAtLeastOneExists(hasText("Workspace · Can view"), 10_000)
            compose.onNodeWithTag("connector-more-actions").assertDoesNotExist()
            compose.onNodeWithContentDescription("Back").performClick()

            // Non-owner editor sees More menu with Edit only (no Share or Delete).
            compose.waitUntilAtLeastOneExists(hasTestTag(editorTag), 10_000)
            compose.onNodeWithTag(editorTag).performScrollTo().performClick()
            compose.waitUntilAtLeastOneExists(hasText("Workspace · Can edit"), 10_000)
            compose.waitUntilAtLeastOneExists(hasTestTag("connector-more-actions"), 10_000)
            compose.onNodeWithTag("connector-more-actions").performClick()
            compose.onNode(hasText("Edit") and hasAnyAncestor(isPopup())).assertIsDisplayed()
            compose.onNode(hasText("Share") and hasAnyAncestor(isPopup())).assertDoesNotExist()
            compose.onNode(hasText("Delete") and hasAnyAncestor(isPopup())).assertDoesNotExist()
            compose.activityRule.scenario.onActivity {
                it.onBackPressedDispatcher.onBackPressed()
            }
            compose.waitForIdle()
            compose.onNodeWithContentDescription("Back").performClick()

            // Owner sees More menu with Edit, Share, and Delete actions.
            compose.waitUntilAtLeastOneExists(hasTestTag(ownerTag), 10_000)
            compose.onNodeWithTag(ownerTag).performScrollTo().performClick()
            compose.waitUntilAtLeastOneExists(hasTestTag("connector-more-actions"), 10_000)
            compose.onNodeWithTag("connector-more-actions").performClick()
            compose.onNode(hasText("Edit") and hasAnyAncestor(isPopup())).assertIsDisplayed()
            compose.onNode(hasText("Share") and hasAnyAncestor(isPopup())).assertIsDisplayed()
            compose.onNode(hasText("Delete") and hasAnyAncestor(isPopup())).assertIsDisplayed()
        }

    @Test
    fun shareSheetShowsRevokeWarningRetriesFailureUpdatesAccessAndRestoresFocus() = withKeyboard {
        withHub(
            initialType = WorkspaceSearchType.Connectors,
            configure = ::seedOwnerPairFixture,
        ) { fixture, model ->
            val ownerTag = ConnectorTarget.Custom(MGMT_OWNER_HTTP_ID).rowKey
            compose.waitUntilAtLeastOneExists(hasTestTag(ownerTag), 10_000)
            compose.onNodeWithTag(ownerTag).performClick()
            compose.waitUntilAtLeastOneExists(hasText("Workspace · Can view"), 10_000)

            compose.onNodeWithTag("connector-more-actions").performClick()
            compose.onNode(hasText("Share") and hasAnyAncestor(isPopup())).performClick()

            val onSheet = hasAnyAncestor(hasTestTag("connector-share-sheet"))
            compose.waitUntilAtLeastOneExists(hasText("Share Billing API"), 10_000)
            compose
                .onNode(
                    hasText(
                        "Share the connector settings. Everyone connects their own account.",
                    ) and onSheet,
                )
                .assertIsDisplayed()
            val saveButton = compose.onNode(hasText("Save") and hasClickAction() and onSheet)
            saveButton.assertIsNotEnabled()
            compose
                .onNode(
                    hasText("Other members will lose access. Their workflows may stop working.") and
                        onSheet,
                )
                .assertDoesNotExist()

            // Realtime updates before user selection sync radio state without enabling Save.
            fixture.updateCustomConnector(MGMT_OWNER_HTTP_ID) { it.copy(accessMode = "editor") }
            compose.runOnIdle {
                model.invalidateRealtime(
                    targets = setOf(ConnectorTarget.Custom(MGMT_OWNER_HTTP_ID)),
                    accountAccessChanged = false,
                    resync = false,
                )
            }
            compose.waitUntilAtLeastOneExists(
                hasText("Workspace · Can edit") and isSelected() and onSheet,
                10_000,
            )
            saveButton.assertIsNotEnabled()
            compose
                .onNode(
                    hasText("Other members will lose access. Their workflows may stop working.") and
                        onSheet,
                )
                .assertDoesNotExist()

            // Switching from shared to Only me displays the revoke notice and enables Save.
            compose.onNode(hasText("Only me") and onSheet).performClick()
            compose
                .onNode(
                    hasText("Other members will lose access. Their workflows may stop working.") and
                        onSheet,
                )
                .assertIsDisplayed()
            saveButton.assertIsEnabled()

            // Transient failure shows inline error and keeps draft selection for retry.
            fixture.customShareStatus = 503
            saveButton.performClick()
            compose.waitUntilAtLeastOneExists(
                hasText("Couldn’t save access. Try again.") and onSheet,
                10_000,
            )
            saveButton.assertIsEnabled()

            // Retrying succeeds, closes sheet, updates access label, and restores More focus.
            fixture.customShareStatus = null
            saveButton.performClick()
            compose.waitUntilDoesNotExist(hasTestTag("connector-share-sheet"), 10_000)
            compose.waitUntilAtLeastOneExists(hasText("Only me"), 10_000)
            assertEquals(
                listOf(MGMT_OWNER_HTTP_ID to "private", MGMT_OWNER_HTTP_ID to "private"),
                fixture.customShareWrites.toList(),
            )
            compose.onNodeWithTag("connector-more-actions").assertIsFocused()
        }
    }

    @Test
    fun phoneDeleteRemovesConnectorFromDirectoryAndAllSearchAndRestoresSurvivingRowFocus() =
        withKeyboard {
            withHub(
                initialType = WorkspaceSearchType.Connectors,
                configure = ::seedOwnerPairFixture,
            ) { fixture, _ ->
                val billingTag = ConnectorTarget.Custom(MGMT_OWNER_HTTP_ID).rowKey
                val docsTag = ConnectorTarget.Custom(MGMT_OWNER_MCP_ID).rowKey
                compose.waitUntilAtLeastOneExists(hasTestTag(billingTag), 10_000)

                // Restrict to Custom scope so Billing API and Docs MCP are adjacent rows.
                compose.onNodeWithTag("connector_filter").performClick()
                compose.onNode(hasText("Custom") and hasAnyAncestor(isPopup())).performClick()
                compose.waitUntilAtLeastOneExists(hasTestTag(docsTag), 10_000)

                val billingRow = compose.onNodeWithTag(billingTag).assertIsDisplayed()
                billingRow.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
                billingRow.performKeyInput { pressKey(Key.Enter) }
                compose.waitUntilAtLeastOneExists(hasTestTag("connector-more-actions"), 10_000)

                compose.onNodeWithTag("connector-more-actions").performClick()
                compose.onNode(hasText("Delete") and hasAnyAncestor(isPopup())).performClick()

                val inDialog = hasAnyAncestor(isDialog())
                compose.waitUntilAtLeastOneExists(
                    hasText("Delete Billing API?") and inDialog,
                    10_000,
                )
                val confirmDelete =
                    compose.onNode(hasText("Delete") and hasClickAction() and inDialog)

                // Failure keeps confirmation dialog open with inline error.
                fixture.customDeleteStatus = 503
                confirmDelete.performClick()
                compose.waitUntilAtLeastOneExists(
                    hasText("Couldn’t delete this custom connector. Try again.") and inDialog,
                    10_000,
                )

                // Confirmed deletion closes detail, removes Billing API, and focuses Docs MCP.
                fixture.customDeleteStatus = null
                confirmDelete.performClick()
                compose.waitUntilDoesNotExist(hasTestTag("connector-detail"), 10_000)
                compose.waitUntilDoesNotExist(hasTestTag(billingTag), 10_000)
                compose.onNodeWithTag(docsTag).assertIsDisplayed().assertIsFocused()
                assertEquals(
                    listOf(MGMT_OWNER_HTTP_ID, MGMT_OWNER_HTTP_ID),
                    fixture.customDeleteRequests.toList(),
                )

                // Deleted connector also disappears from All search.
                compose.onNodeWithTag("search_type_All").performClick()
                compose.onNodeWithTag("chat_search_query").performTextReplacement("Billing")
                compose.waitForIdle()
                compose.onNodeWithText("Billing API").assertDoesNotExist()
            }
        }

    @Test
    fun phoneDeleteLastCustomConnectorRestoresFallbackFocusInEmptyCustomScope() = withKeyboard {
        withHub(
            initialType = WorkspaceSearchType.Connectors,
            configure = { fixture ->
                fixture.addCustomConnector(
                    FixtureCustomConnector(
                        id = MGMT_OWNER_MCP_ID,
                        slug = "_docs_mcp",
                        displayName = "Docs MCP",
                        kind = "mcp",
                        endpoint = "https://mcp.internal/sse",
                        prefixTemplates = emptyList(),
                        authMode = "none",
                        accessMode = "private",
                        accessOwner = true,
                        fields = emptyList(),
                    ),
                )
            },
        ) { _, _ ->
            val docsTag = ConnectorTarget.Custom(MGMT_OWNER_MCP_ID).rowKey
            compose.waitUntilAtLeastOneExists(hasTestTag(docsTag), 10_000)
            compose.onNodeWithTag("connector_filter").performClick()
            compose.onNode(hasText("Custom") and hasAnyAncestor(isPopup())).performClick()

            val docsRow = compose.onNodeWithTag(docsTag).assertIsDisplayed()
            docsRow.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
            docsRow.performKeyInput { pressKey(Key.Enter) }
            compose.waitUntilAtLeastOneExists(hasTestTag("connector-more-actions"), 10_000)

            compose.onNodeWithTag("connector-more-actions").performClick()
            compose.onNode(hasText("Delete") and hasAnyAncestor(isPopup())).performClick()
            compose
                .onNode(hasText("Delete") and hasClickAction() and hasAnyAncestor(isDialog()))
                .performClick()

            compose.waitUntilAtLeastOneExists(hasText("No custom connectors yet"), 10_000)
            compose.onNodeWithTag("search_type_Connectors").assertIsFocused()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w960dp-h800dp")
    fun wideTwoPaneShowsHeaderMoreMenuDeletesClearsSelectionAndRestoresDirectoryFocus() =
        withKeyboard {
            withHub(
                initialType = WorkspaceSearchType.Connectors,
                listWidth = 360,
                configure = ::seedOwnerPairFixture,
            ) { _, _ ->
                val billingTag = ConnectorTarget.Custom(MGMT_OWNER_HTTP_ID).rowKey
                val docsTag = ConnectorTarget.Custom(MGMT_OWNER_MCP_ID).rowKey
                compose.waitUntilAtLeastOneExists(hasTestTag(billingTag), 10_000)
                compose.onNodeWithTag("connector_filter").performClick()
                compose.onNode(hasText("Custom") and hasAnyAncestor(isPopup())).performClick()
                compose.waitUntilAtLeastOneExists(hasTestTag(docsTag), 10_000)

                val billingRow = compose.onNodeWithTag(billingTag).assertIsDisplayed()
                billingRow.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
                billingRow.performKeyInput { pressKey(Key.Enter) }
                compose.waitUntilAtLeastOneExists(hasTestTag("connector-more-actions"), 10_000)

                compose.onNodeWithTag("connector-more-actions").performClick()
                compose.onNode(hasText("Delete") and hasAnyAncestor(isPopup())).performClick()
                compose
                    .onNode(hasText("Delete") and hasClickAction() and hasAnyAncestor(isDialog()))
                    .performClick()

                compose.waitUntilAtLeastOneExists(
                    hasText("Select a connector to see details"),
                    10_000,
                )
                compose.waitUntilDoesNotExist(hasTestTag(billingTag), 10_000)
                compose.onNodeWithTag(docsTag).assertIsDisplayed().assertIsFocused()
            }
        }

    private fun seedOwnershipFixture(fixture: ConnectorApiFixture) {
        fixture.addCustomConnector(
            FixtureCustomConnector(
                id = MGMT_OWNER_HTTP_ID,
                slug = "_billing",
                displayName = "Billing API",
                kind = "http",
                prefixTemplates = listOf("https://billing.internal/v1"),
                authMode = "none",
                accessMode = "private",
                accessOwner = true,
                fields = emptyList(),
            ),
        )
        fixture.addCustomConnector(
            FixtureCustomConnector(
                id = MGMT_VIEWER_ID,
                slug = "_viewer_api",
                displayName = "Viewer API",
                kind = "http",
                prefixTemplates = listOf("https://viewer.internal/v1"),
                authMode = "none",
                accessMode = "viewer",
                accessOwner = false,
                fields = emptyList(),
            ),
        )
        fixture.addCustomConnector(
            FixtureCustomConnector(
                id = MGMT_EDITOR_ID,
                slug = "_editor_api",
                displayName = "Editor API",
                kind = "http",
                prefixTemplates = listOf("https://editor.internal/v1"),
                authMode = "none",
                accessMode = "editor",
                accessOwner = false,
                fields = emptyList(),
            ),
        )
    }

    private fun seedOwnerPairFixture(fixture: ConnectorApiFixture) {
        fixture.addCustomConnector(
            FixtureCustomConnector(
                id = MGMT_OWNER_HTTP_ID,
                slug = "_billing",
                displayName = "Billing API",
                kind = "http",
                prefixTemplates = listOf("https://billing.internal/v1"),
                authMode = "manual",
                accessMode = "viewer",
                accessOwner = true,
            ),
        )
        fixture.addCustomAccount(
            connectionId = MGMT_OWNER_ACCOUNT_ID,
            customConnectorId = MGMT_OWNER_HTTP_ID,
            name = "Prod Billing",
            email = "billing@internal.example",
        )
        fixture.addCustomConnector(
            FixtureCustomConnector(
                id = MGMT_OWNER_MCP_ID,
                slug = "_docs_mcp",
                displayName = "Docs MCP",
                kind = "mcp",
                endpoint = "https://mcp.internal/sse",
                prefixTemplates = emptyList(),
                authMode = "none",
                accessMode = "private",
                accessOwner = true,
                fields = emptyList(),
            ),
        )
    }

    private fun withHub(
        initialType: WorkspaceSearchType,
        listWidth: Int? = null,
        configure: (ConnectorApiFixture) -> Unit = {},
        exercise: (ConnectorApiFixture, ConnectorModel) -> Unit,
    ) {
        ConnectorApiFixture().use { fixture ->
            configure(fixture)
            val store = ViewModelStore()
            val model = compose.runOnUiThread {
                ViewModelProvider.create(
                        store,
                        viewModelFactory {
                            initializer {
                                ConnectorModel(fixture.service, { true }) { error ->
                                    throw AssertionError("Unexpected session failure", error)
                                }
                            }
                        },
                    )[ConnectorModel::class]
            }
            val modelJob = model.viewModelScope.coroutineContext.job
            try {
                compose.setContent {
                    OkouTheme(dark = false) {
                        WorkspaceHubStandalone(
                            initialType = initialType,
                            listWidth = listWidth,
                            connectors = model,
                        )
                    }
                }
                exercise(fixture, model)
            } finally {
                compose.activityRule.scenario.close()
                compose.runOnUiThread { store.clear() }
                compose.waitUntil(10_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    modelJob.isCompleted
                }
            }
        }
    }

    private fun withKeyboard(exercise: () -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            exercise()
        } finally {
            instrumentation.resetInTouchMode()
        }
    }
}
