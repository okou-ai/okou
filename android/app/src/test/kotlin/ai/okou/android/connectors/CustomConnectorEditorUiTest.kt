package ai.okou.android.connectors

import ai.okou.android.BuildConfig
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.FixtureCustomConnector
import ai.okou.android.FixtureCustomField
import ai.okou.android.FixtureCustomHeaderInjection
import ai.okou.android.FixtureCustomOAuthConfig
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.VALID_CUSTOM_CONNECTOR_PNG_DATA_URL
import ai.okou.android.WorkspaceHubStandalone
import ai.okou.android.chat.WorkspaceSearchType
import android.net.Uri
import android.os.Looper
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.core.net.toUri
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.job
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

private const val EDITOR_ADVANCED_ID = "91111111-1111-4111-8111-111111111111"
private const val EDITOR_OTHER_ID = "91111111-1111-4111-8111-111111111112"
private const val EDITOR_OAUTH_ACCOUNT_ID = "92222222-2222-4222-8222-222222222221"

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h892dp", application = TestOkouApplication::class)
class CustomConnectorEditorUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun createHttpManualConnectorFromEmptyCustomScopeWithIconRecoveryAndInlinePrefixError() {
        val pickCount = AtomicInteger(0)
        withHub(
            onPickCustomIcon = { deliver ->
                val attempt = pickCount.incrementAndGet()
                deliver("content://fixture/icon-$attempt.png".toUri())
            },
            normalizeCustomIcon = { uri ->
                if (uri.toString().endsWith("icon-1.png")) {
                    CustomConnectorIconResult.Failure(CustomConnectorIconError.Type)
                } else {
                    CustomConnectorIconResult.Success(VALID_CUSTOM_CONNECTOR_PNG_DATA_URL)
                }
            },
        ) { fixture, _ ->
            // Switch to empty Custom scope and verify + New remains reachable.
            compose.waitUntilAtLeastOneExists(hasTestTag("connector-new-custom"), 10_000)
            compose.onNodeWithTag("connector_filter").performClick()
            compose.onNode(hasText("Custom") and hasAnyAncestor(isPopup())).performClick()
            compose.waitUntilAtLeastOneExists(hasText("No custom connectors yet"), 10_000)
            compose
                .onNodeWithTag("connector-new-custom")
                .assertIsDisplayed()
                .assertIsEnabled()
                .performClick()

            compose.waitUntilAtLeastOneExists(hasTestTag("custom-connector-editor"), 10_000)
            compose.onNodeWithText("New custom connector").assertIsDisplayed()

            // First icon pick fails validation; second succeeds and renders remove button.
            compose.onNodeWithTag("custom-connector-icon-pick").performClick()
            compose.waitUntilAtLeastOneExists(hasTestTag("custom-connector-icon-error"), 10_000)
            compose.onNodeWithText("Use a PNG, JPEG, or WebP image.").assertIsDisplayed()

            compose.onNodeWithTag("custom-connector-icon-pick").performClick()
            compose.waitUntilAtLeastOneExists(hasTestTag("custom-connector-icon-remove"), 10_000)
            compose.onNodeWithTag("custom-connector-icon-error").assertDoesNotExist()

            // Enter display name, invalid HTTP prefix, and API authentication with extra query
            // param.
            compose
                .onNode(hasTestTag("custom-connector-name") and hasSetTextAction())
                .performScrollTo()
                .performTextReplacement("Billing API")
            compose
                .onNode(hasTestTag("custom-connector-prefixes") and hasSetTextAction())
                .performScrollTo()
                .performTextReplacement("http://insecure.example.com/v1")
            compose.onNodeWithTag("custom-connector-auth-mode").performScrollTo().performClick()
            compose
                .onNode(hasText("API authentication") and hasAnyAncestor(isPopup()))
                .performClick()

            compose.onNodeWithTag("custom-connector-injection-add").performScrollTo().performClick()
            compose
                .onNodeWithTag("custom-connector-injection-target-1")
                .performScrollTo()
                .performClick()
            compose.onNode(hasText("Query parameter") and hasAnyAncestor(isPopup())).performClick()
            compose
                .onNode(hasTestTag("custom-connector-injection-name-1") and hasSetTextAction())
                .performScrollTo()
                .performTextReplacement("env")
            compose
                .onNode(hasTestTag("custom-connector-injection-value-1") and hasSetTextAction())
                .performScrollTo()
                .performTextReplacement("prod")

            val createButton =
                compose.onNode(
                    hasText("Create") and
                        hasClickAction() and
                        hasAnyAncestor(hasTestTag("custom-connector-editor")),
                )
            createButton.assertIsEnabled().performClick()

            // 400 Invalid prefix URL surfaces inline on the prefixes field, focuses it, and clears
            // on edit.
            compose.waitUntilAtLeastOneExists(
                hasText("Enter valid HTTPS URL prefixes, one per line."),
                10_000,
            )
            compose.waitForIdle()
            compose
                .onNode(hasTestTag("custom-connector-prefixes") and hasSetTextAction())
                .assertIsFocused()
            compose
                .onNode(hasTestTag("custom-connector-prefixes") and hasSetTextAction())
                .performScrollTo()
                .performTextReplacement("https://billing.example.com/v1")
            compose.waitUntilDoesNotExist(
                hasText("Enter valid HTTPS URL prefixes, one per line."),
                10_000,
            )

            createButton.assertIsEnabled().performClick()

            // Lands on the new custom connector's detail screen and appears in Custom list on Back.
            compose.waitUntilAtLeastOneExists(hasTestTag("connector-detail"), 10_000)
            compose.onNodeWithText("Billing API").assertIsDisplayed()
            compose.onNodeWithText("HTTP · billing.example.com/v1").assertIsDisplayed()

            assertEquals(2, fixture.customCreateWrites.size)
            val createdPayload = fixture.customCreateWrites.last()
            assertEquals(
                "Bearer {{secrets.secret}}",
                createdPayload["headerInjections"]
                    ?.jsonArray
                    ?.single()
                    ?.jsonObject
                    ?.get("valueTemplate")
                    ?.jsonPrimitive
                    ?.content,
            )
            assertEquals(
                "env",
                createdPayload["queryInjections"]
                    ?.jsonArray
                    ?.single()
                    ?.jsonObject
                    ?.get("name")
                    ?.jsonPrimitive
                    ?.content,
            )

            compose.onNodeWithContentDescription("Back").performClick()
            compose.waitUntilAtLeastOneExists(hasText("Billing API"), 10_000)
        }
    }

    @Test
    fun createMcpAutomaticAndEditToCustomOAuthWithBreakingDisconnectConfirmation() {
        withHub { fixture, _ ->
            compose.waitUntilAtLeastOneExists(hasTestTag("connector-new-custom"), 10_000)
            // Start with an active search keyword that matches Gmail; creating Docs MCP clears the
            // stale query so the created connector remains visible in the catalog.
            compose.onNodeWithTag("chat_search_query").performTextReplacement("Gmail")
            compose.waitUntilDoesNotExist(hasText("Slack"), 10_000)
            compose.onNodeWithTag("connector-new-custom").performClick()
            compose.waitUntilAtLeastOneExists(hasTestTag("custom-connector-editor"), 10_000)

            // Switch type to MCP -> Automatic authentication defaults automatically.
            compose.onNodeWithTag("custom-connector-kind").performClick()
            compose
                .onNode(hasText("MCP · Streamable HTTP") and hasAnyAncestor(isPopup()))
                .performClick()
            compose.onNodeWithText("Automatic").assertIsDisplayed()

            compose
                .onNode(hasTestTag("custom-connector-name") and hasSetTextAction())
                .performScrollTo()
                .performTextReplacement("Docs MCP")
            compose
                .onNode(hasTestTag("custom-connector-mcp-endpoint") and hasSetTextAction())
                .performScrollTo()
                .performTextReplacement("https://mcp.example.com/mcp")

            compose
                .onNode(
                    hasText("Create") and
                        hasClickAction() and
                        hasAnyAncestor(hasTestTag("custom-connector-editor")),
                )
                .assertIsEnabled()
                .performClick()

            compose.waitUntilAtLeastOneExists(hasTestTag("connector-detail"), 10_000)
            compose.onNodeWithText("MCP · mcp.example.com/mcp").assertIsDisplayed()

            // Edit via More -> Edit and switch to Custom OAuth app.
            compose.onNodeWithTag("connector-more-actions").performClick()
            compose.onNode(hasText("Edit") and hasAnyAncestor(isPopup())).performClick()
            compose.waitUntilAtLeastOneExists(hasTestTag("custom-connector-editor"), 10_000)
            compose.onNodeWithTag("custom-connector-kind").assertDoesNotExist()

            compose.onNodeWithTag("custom-connector-auth-mode").performScrollTo().performClick()
            compose.onNode(hasText("Custom OAuth app") and hasAnyAncestor(isPopup())).performClick()

            compose
                .onNode(hasTestTag("custom-connector-oauth-auth-url") and hasSetTextAction())
                .performScrollTo()
                .performTextReplacement("https://auth.example.com/authorize")
            compose
                .onNode(hasTestTag("custom-connector-oauth-token-url") and hasSetTextAction())
                .performScrollTo()
                .performTextReplacement("https://auth.example.com/token")
            compose
                .onNode(hasTestTag("custom-connector-oauth-client-id") and hasSetTextAction())
                .performScrollTo()
                .performTextReplacement("client-id-1")
            compose
                .onNode(hasTestTag("custom-connector-oauth-client-secret") and hasSetTextAction())
                .performScrollTo()
                .performTextReplacement("super-secret")
            compose
                .onNodeWithTag("custom-connector-oauth-secret-toggle")
                .performScrollTo()
                .performClick()
            compose
                .onNode(hasTestTag("custom-connector-oauth-scopes") and hasSetTextAction())
                .performScrollTo()
                .performTextReplacement("read")

            val expectedRedirect =
                "${BuildConfig.WEB_ORIGIN.trimEnd('/')}/connectors/custom/callback"
            compose
                .onNodeWithTag("custom-connector-oauth-redirect-url")
                .performScrollTo()
                .assertIsDisplayed()
            compose.onNodeWithText(expectedRedirect).assertIsDisplayed()
            compose
                .onNodeWithTag("custom-connector-oauth-redirect-copy")
                .performScrollTo()
                .performClick()

            compose
                .onNodeWithTag("custom-connector-oauth-options-toggle")
                .performScrollTo()
                .performClick()
            compose
                .onNode(hasTestTag("custom-connector-oauth-resource") and hasSetTextAction())
                .performScrollTo()
                .performTextReplacement("https://mcp.example.com")

            val saveButton =
                compose.onNode(
                    hasText("Save") and
                        hasClickAction() and
                        hasAnyAncestor(hasTestTag("custom-connector-editor")),
                )
            saveButton.assertIsEnabled().performClick()
            compose.waitUntilDoesNotExist(hasTestTag("custom-connector-editor"), 10_000)

            // Seed a connected OAuth account, then perform a breaking OAuth edit -> triggers
            // confirm dialog.
            val createdId = fixture.customUpdateWrites.single().first
            fixture.addCustomAccount(
                connectionId = EDITOR_OAUTH_ACCOUNT_ID,
                customConnectorId = createdId,
                name = "Docs OAuth Account",
                authMethod = "oauth",
            )
            compose.onNodeWithTag("connector-more-actions").performClick()
            compose.onNode(hasText("Edit") and hasAnyAncestor(isPopup())).performClick()
            compose.waitUntilAtLeastOneExists(hasTestTag("custom-connector-editor"), 10_000)

            compose
                .onNode(hasTestTag("custom-connector-oauth-scopes") and hasSetTextAction())
                .performScrollTo()
                .performTextReplacement("read write")
            saveButton.assertIsEnabled().performClick()

            val onDialog = hasAnyAncestor(isDialog())
            compose.waitUntilAtLeastOneExists(
                hasText("Disconnect existing OAuth connections?") and onDialog,
                10_000,
            )
            compose.onNode(hasText("Save and disconnect") and onDialog).performClick()
            compose.waitUntilDoesNotExist(hasTestTag("custom-connector-editor"), 10_000)
            assertEquals(2, fixture.customUpdateWrites.size)

            // Returning to the catalog shows the created connector (stale search query cleared).
            compose.onNodeWithContentDescription("Back").performClick()
            compose.waitUntilAtLeastOneExists(hasText("Docs MCP"), 10_000)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w900dp-h720dp")
    fun advancedManualDefinitionAndWideHubNavigationGuardDirtyEditsWithDiscardDialog() {
        withHub(
            listWidth = 360,
            configure = { fixture ->
                fixture.addCustomConnector(
                    FixtureCustomConnector(
                        id = EDITOR_ADVANCED_ID,
                        slug = "_advanced_api",
                        displayName = "Advanced API",
                        kind = "http",
                        prefixTemplates = listOf("https://advanced.example.com/v1"),
                        authMode = "manual",
                        accessMode = "editor",
                        accessOwner = false,
                        fields =
                            listOf(
                                FixtureCustomField("api_key", "API Key", kind = "secret"),
                                FixtureCustomField("tenant", "Tenant", kind = "variable"),
                            ),
                        headerInjections =
                            listOf(
                                FixtureCustomHeaderInjection(
                                    "X-Api-Key",
                                    "{{secrets.api_key}}",
                                ),
                            ),
                    ),
                )
                fixture.addCustomConnector(
                    FixtureCustomConnector(
                        id = EDITOR_OTHER_ID,
                        slug = "_other_api",
                        displayName = "Other API",
                        kind = "http",
                        prefixTemplates = listOf("https://other.example.com/v1"),
                        authMode = "none",
                        accessMode = "private",
                        accessOwner = true,
                        fields = emptyList(),
                    ),
                )
            },
        ) { _, _ ->
            val advancedTag = ConnectorTarget.Custom(EDITOR_ADVANCED_ID).rowKey
            val otherTag = ConnectorTarget.Custom(EDITOR_OTHER_ID).rowKey
            compose.waitUntilAtLeastOneExists(hasTestTag(advancedTag), 10_000)
            compose.onNodeWithTag(advancedTag).performClick()
            compose.waitUntilAtLeastOneExists(hasTestTag("connector-more-actions"), 10_000)
            compose.onNodeWithTag("connector-more-actions").performClick()
            compose.onNode(hasText("Edit") and hasAnyAncestor(isPopup())).performClick()

            compose.waitUntilAtLeastOneExists(hasTestTag("custom-connector-editor"), 10_000)
            compose
                .onNodeWithText("advanced credential fields", substring = true)
                .performScrollTo()
                .assertIsDisplayed()

            // Dirty the form, then attempt switching to another connector in the left pane.
            compose
                .onNode(hasTestTag("custom-connector-name") and hasSetTextAction())
                .performScrollTo()
                .performTextReplacement("Advanced API Edited")
            compose.onNodeWithTag(otherTag).performScrollTo().performClick()

            val onDialog = hasAnyAncestor(isDialog())
            compose.waitUntilAtLeastOneExists(
                hasText("Discard unsaved changes?") and onDialog,
                10_000,
            )
            compose.onNode(hasText("Keep editing") and onDialog).performClick()
            compose.onNodeWithTag("custom-connector-editor").assertIsDisplayed()

            // Attempt again and confirm Discard -> switches cleanly to Other API.
            compose.onNodeWithTag(otherTag).performScrollTo().performClick()
            compose.waitUntilAtLeastOneExists(
                hasText("Discard unsaved changes?") and onDialog,
                10_000,
            )
            compose.onNode(hasText("Discard") and onDialog).performClick()
            compose.waitUntilDoesNotExist(hasTestTag("custom-connector-editor"), 10_000)
            compose.waitUntilAtLeastOneExists(hasText("HTTP · other.example.com/v1"), 10_000)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h640dp")
    fun compactWidthAt200PercentFontScaleAndDarkThemeKeepsEditorActionsAndDirtyBackUsable() {
        withHub(dark = true, fontScale = 2f) { _, _ ->
            compose.waitUntilAtLeastOneExists(hasTestTag("connector-new-custom"), 10_000)
            compose.onNodeWithTag("connector-new-custom").performClick()
            compose.waitUntilAtLeastOneExists(hasTestTag("custom-connector-editor"), 10_000)

            val createButton =
                compose.onNode(
                    hasText("Create") and
                        hasClickAction() and
                        hasAnyAncestor(hasTestTag("custom-connector-editor")),
                )
            createButton.assertIsDisplayed().assertIsNotEnabled()

            compose.onNodeWithTag("custom-connector-kind").performScrollTo().performClick()
            compose
                .onNode(hasText("MCP · Streamable HTTP") and hasAnyAncestor(isPopup()))
                .performClick()
            compose
                .onNode(hasTestTag("custom-connector-name") and hasSetTextAction())
                .performScrollTo()
                .performTextReplacement("Compact MCP")
            compose
                .onNode(hasTestTag("custom-connector-mcp-endpoint") and hasSetTextAction())
                .performScrollTo()
                .performTextReplacement("https://compact.example.com/mcp")
            createButton.assertIsEnabled()

            // System Back while dirty opens discard confirmation; confirming returns to catalog.
            compose.activityRule.scenario.onActivity {
                it.onBackPressedDispatcher.onBackPressed()
            }
            val onDialog = hasAnyAncestor(isDialog())
            compose.waitUntilAtLeastOneExists(
                hasText("Discard unsaved changes?") and onDialog,
                10_000,
            )
            compose.onNode(hasText("Discard") and onDialog).performClick()
            compose.waitUntilDoesNotExist(hasTestTag("custom-connector-editor"), 10_000)
            compose.waitUntilAtLeastOneExists(hasTestTag("connector-new-custom"), 10_000)
        }
    }

    @Test
    fun confidentialOAuthEditorSetsFlagSecureAndRestoresOnPublicAndExit() {
        withHub { _, _ ->
            fun hasFlagSecure(): Boolean = compose.runOnIdle {
                (compose.activity.window.attributes.flags and
                    WindowManager.LayoutParams.FLAG_SECURE) != 0
            }

            compose.waitUntilAtLeastOneExists(hasTestTag("connector-new-custom"), 10_000)
            assertFalse(hasFlagSecure())

            compose.onNodeWithTag("connector-new-custom").performClick()
            compose.waitUntilAtLeastOneExists(hasTestTag("custom-connector-editor"), 10_000)
            assertFalse(hasFlagSecure())

            // Confidential OAuth sets FLAG_SECURE on the activity window.
            compose.onNodeWithTag("custom-connector-auth-mode").performScrollTo().performClick()
            compose.onNode(hasText("Custom OAuth app") and hasAnyAncestor(isPopup())).performClick()
            compose.waitUntilAtLeastOneExists(
                hasTestTag("custom-connector-oauth-client-secret"),
                10_000,
            )
            assertTrue(hasFlagSecure())

            // Switching to public client clears FLAG_SECURE.
            compose
                .onNodeWithTag("custom-connector-oauth-client-auth")
                .performScrollTo()
                .performClick()
            compose
                .onNode(hasText("None (public client)") and hasAnyAncestor(isPopup()))
                .performClick()
            compose.waitUntilDoesNotExist(
                hasTestTag("custom-connector-oauth-client-secret"),
                10_000,
            )
            assertFalse(hasFlagSecure())

            // Restoring confidential client auth re-enables FLAG_SECURE; exiting clears it.
            compose
                .onNodeWithTag("custom-connector-oauth-client-auth")
                .performScrollTo()
                .performClick()
            compose
                .onNode(hasText("Client secret in request body") and hasAnyAncestor(isPopup()))
                .performClick()
            compose.waitUntilAtLeastOneExists(
                hasTestTag("custom-connector-oauth-client-secret"),
                10_000,
            )
            assertTrue(hasFlagSecure())

            compose
                .onNode(
                    hasText("Cancel") and
                        hasClickAction() and
                        hasAnyAncestor(hasTestTag("custom-connector-editor")),
                )
                .performClick()
            val onDialog = hasAnyAncestor(isDialog())
            compose.waitUntilAtLeastOneExists(
                hasText("Discard unsaved changes?") and onDialog,
                10_000,
            )
            assertTrue(hasFlagSecure())
            compose.onNode(hasText("Discard") and onDialog).performClick()
            compose.waitUntilDoesNotExist(hasTestTag("custom-connector-editor"), 10_000)
            assertFalse(hasFlagSecure())
        }
    }

    @Test
    fun editorSurfacesBlurValidationMissingSecretOAuthReentryAndKeptSaveErrors() {
        withHub(
            configure = { fixture ->
                fixture.addCustomConnector(
                    FixtureCustomConnector(
                        id = EDITOR_OTHER_ID,
                        slug = "_oauth_edit",
                        displayName = "OAuth Edit",
                        kind = "http",
                        prefixTemplates = listOf("https://oauth.example.com/v1"),
                        authMode = "oauth",
                        providerAdapter = "standard",
                        accessMode = "private",
                        accessOwner = true,
                        oauthConfig =
                            FixtureCustomOAuthConfig(
                                clientId = "client-orig",
                                authorizationUrl = "https://auth.example.com/authorize",
                                tokenUrl = "https://auth.example.com/token",
                                scopes = listOf("read"),
                            ),
                    ),
                )
            },
        ) { fixture, _ ->
            compose.waitUntilAtLeastOneExists(hasTestTag("connector-new-custom"), 10_000)
            compose.onNodeWithTag("connector-new-custom").performClick()
            compose.waitUntilAtLeastOneExists(hasTestTag("custom-connector-editor"), 10_000)

            // Edited-then-cleared required field shows inline error on blur.
            compose
                .onNode(hasTestTag("custom-connector-name") and hasSetTextAction())
                .performScrollTo()
                .performTextReplacement("Temp")
            compose
                .onNode(hasTestTag("custom-connector-name") and hasSetTextAction())
                .performTextReplacement("")
            compose
                .onNode(hasTestTag("custom-connector-prefixes") and hasSetTextAction())
                .performScrollTo()
                .performClick()
            compose.waitUntilAtLeastOneExists(hasText("This field is required."), 10_000)

            // Removing {{secret}} surfaces inline error immediately and disables Create.
            compose
                .onNode(hasTestTag("custom-connector-name") and hasSetTextAction())
                .performScrollTo()
                .performTextReplacement("Manual API")
            compose
                .onNode(hasTestTag("custom-connector-prefixes") and hasSetTextAction())
                .performScrollTo()
                .performTextReplacement("https://manual.example.com/v1")
            compose.onNodeWithTag("custom-connector-auth-mode").performScrollTo().performClick()
            compose
                .onNode(hasText("API authentication") and hasAnyAncestor(isPopup()))
                .performClick()
            compose
                .onNode(hasTestTag("custom-connector-injection-value-0") and hasSetTextAction())
                .performScrollTo()
                .performTextReplacement("Bearer static-only")
            compose.waitUntilAtLeastOneExists(
                hasTestTag("custom-connector-injection-secret-error"),
                10_000,
            )
            compose
                .onNodeWithText("Include {{secret}} in at least one header or query parameter.")
                .performScrollTo()
                .assertIsDisplayed()
            val createButton =
                compose.onNode(
                    hasText("Create") and
                        hasClickAction() and
                        hasAnyAncestor(hasTestTag("custom-connector-editor")),
                )
            createButton.assertIsNotEnabled()

            // Restoring {{secret}} clears the error; failed create keeps draft.
            compose
                .onNode(hasTestTag("custom-connector-injection-value-0") and hasSetTextAction())
                .performScrollTo()
                .performTextReplacement("Bearer {{secret}}")
            compose.waitUntilDoesNotExist(
                hasTestTag("custom-connector-injection-secret-error"),
                10_000,
            )
            fixture.customCreateStatus = 500
            createButton.assertIsEnabled().performClick()
            compose.waitUntilAtLeastOneExists(
                hasText("Couldn’t create this custom connector. Your draft is kept."),
                10_000,
            )

            // Discard create draft and open OAuth edit to verify re-entry hint, toggle target, and
            // kept edit error copy.
            compose.onNodeWithContentDescription("Back").performClick()
            val onDialog = hasAnyAncestor(isDialog())
            compose.waitUntilAtLeastOneExists(
                hasText("Discard unsaved changes?") and onDialog,
                10_000,
            )
            compose.onNode(hasText("Discard") and onDialog).performClick()
            compose.waitUntilDoesNotExist(hasTestTag("custom-connector-editor"), 10_000)

            val oauthRowTag = ConnectorTarget.Custom(EDITOR_OTHER_ID).rowKey
            compose.waitUntilAtLeastOneExists(hasTestTag(oauthRowTag), 10_000)
            compose.onNodeWithTag(oauthRowTag).performClick()
            compose.waitUntilAtLeastOneExists(hasTestTag("connector-more-actions"), 10_000)
            compose.onNodeWithTag("connector-more-actions").performClick()
            compose.onNode(hasText("Edit") and hasAnyAncestor(isPopup())).performClick()
            compose.waitUntilAtLeastOneExists(hasTestTag("custom-connector-editor"), 10_000)

            compose
                .onNodeWithText("Leave blank to keep the saved client secret.")
                .performScrollTo()
                .assertIsDisplayed()
            compose
                .onNode(hasTestTag("custom-connector-oauth-client-id") and hasSetTextAction())
                .performScrollTo()
                .performTextReplacement("client-next")
            compose
                .onNodeWithText("Enter the client secret to save these OAuth changes.")
                .performScrollTo()
                .assertIsDisplayed()
            val saveButton =
                compose.onNode(
                    hasText("Save") and
                        hasClickAction() and
                        hasAnyAncestor(hasTestTag("custom-connector-editor")),
                )
            saveButton.assertIsNotEnabled()

            val optionsToggle = compose.onNodeWithTag("custom-connector-oauth-options-toggle")
            val toggleBounds =
                optionsToggle.performScrollTo().assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue(toggleBounds.width >= 48.dp)
            assertTrue(toggleBounds.height >= 48.dp)

            // Over-limit optional OAuth param error persists across collapsing/re-expanding.
            optionsToggle.performClick()
            compose
                .onNode(hasTestTag("custom-connector-oauth-resource") and hasSetTextAction())
                .performScrollTo()
                .performTextReplacement("x".repeat(2049))
            compose
                .onNode(hasTestTag("custom-connector-oauth-audience") and hasSetTextAction())
                .performScrollTo()
                .performClick()
            compose.waitUntilAtLeastOneExists(
                hasText("Must be 2048 characters or fewer."),
                10_000,
            )
            optionsToggle.performScrollTo().performClick()
            compose.waitUntilDoesNotExist(
                hasTestTag("custom-connector-oauth-resource"),
                10_000,
            )
            optionsToggle.performScrollTo().performClick()
            compose.waitUntilAtLeastOneExists(
                hasText("Must be 2048 characters or fewer."),
                10_000,
            )
            compose
                .onNode(hasTestTag("custom-connector-oauth-resource") and hasSetTextAction())
                .performScrollTo()
                .performTextReplacement("")
            compose.waitUntilDoesNotExist(
                hasText("Must be 2048 characters or fewer."),
                10_000,
            )

            compose
                .onNode(hasTestTag("custom-connector-oauth-client-secret") and hasSetTextAction())
                .performScrollTo()
                .performTextReplacement("new-secret")
            fixture.customUpdateStatus = 500
            saveButton.assertIsEnabled().performClick()
            compose.waitUntilAtLeastOneExists(
                hasText("Disconnect existing OAuth connections?") and onDialog,
                10_000,
            )
            compose.onNode(hasText("Save and disconnect") and onDialog).performClick()
            compose.waitUntilAtLeastOneExists(
                hasText("Couldn’t save. Your changes are kept."),
                10_000,
            )
        }
    }

    @Test
    fun automaticOAuthErrorDisplaysActionableCopyAndRemainsRetryableInSheet() {
        withHub(
            configure = { fixture ->
                fixture.addCustomConnector(
                    FixtureCustomConnector(
                        id = EDITOR_OTHER_ID,
                        slug = "_mcp_auto_ui",
                        displayName = "Auto MCP",
                        kind = "mcp",
                        endpoint = "https://mcp.example.com/mcp",
                        prefixTemplates = emptyList(),
                        authMode = "automatic",
                        fields = emptyList(),
                    ),
                )
            },
        ) { fixture, _ ->
            val rowTag = ConnectorTarget.Custom(EDITOR_OTHER_ID).rowKey
            compose.waitUntilAtLeastOneExists(hasTestTag(rowTag), 10_000)
            compose.onNodeWithTag(rowTag).performClick()
            compose.waitUntilAtLeastOneExists(hasTestTag("connector-detail"), 10_000)
            compose.waitUntilAtLeastOneExists(hasText("Connect account"), 10_000)
            compose.onNodeWithText("Connect account").performClick()
            compose.waitUntilAtLeastOneExists(hasTestTag("connector-sheet"), 10_000)

            val continueButton =
                compose.onNode(
                    hasText("Continue to provider") and
                        hasClickAction() and
                        hasAnyAncestor(hasTestTag("connector-authorization-actions")),
                )
            fixture.customOAuthStartError = 502 to "MCP_OAUTH_PROVIDER_UNAVAILABLE"
            continueButton.assertIsEnabled().performClick()
            compose.waitUntilAtLeastOneExists(
                hasText(
                    "The MCP OAuth provider is temporarily unavailable or rate-limited. Try again later.",
                ),
                10_000,
            )
            continueButton.assertIsEnabled()

            fixture.customOAuthStartError = 400 to "MCP_OAUTH_CLIENT_REGISTRATION_UNAVAILABLE"
            continueButton.performClick()
            compose.waitUntilAtLeastOneExists(
                hasText(
                    "This OAuth provider doesn’t support automatic client registration. Use Custom OAuth app if you have client credentials.",
                ),
                10_000,
            )
            continueButton.assertIsEnabled()
        }
    }

    private fun withHub(
        listWidth: Int? = null,
        dark: Boolean = false,
        fontScale: Float = 1f,
        configure: (ConnectorApiFixture) -> Unit = {},
        onPickCustomIcon: (((Uri?) -> Unit) -> Unit)? = null,
        normalizeCustomIcon: (suspend (Uri) -> CustomConnectorIconResult)? = null,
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
                    val baseDensity = LocalDensity.current
                    CompositionLocalProvider(
                        LocalDensity provides Density(baseDensity.density, fontScale = fontScale),
                    ) {
                        OkouTheme(dark = dark) {
                            WorkspaceHubStandalone(
                                initialType = WorkspaceSearchType.Connectors,
                                listWidth = listWidth,
                                connectors = model,
                                onPickCustomIcon = onPickCustomIcon,
                                normalizeCustomIcon = normalizeCustomIcon,
                            )
                        }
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
}
