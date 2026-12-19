package ai.okou.android.connectors

import ai.okou.android.ConnectorApiFixture
import ai.okou.android.OkouTheme
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h892dp")
internal class CustomConnectorBasicAuthTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun basicAuthSecretKeysDetectsCaseInsensitiveBasicHeaderTemplatesOnly() {
        val connector =
            CustomConnectorDefinition(
                id = "custom-1",
                slug = "_billing",
                displayName = "Billing API",
                iconDataUrl = null,
                authMode = CustomConnectorAuthMode.Manual,
                fields = emptyList(),
                integrationManaged = false,
                managedStatus = null,
                kind = CustomConnectorKind.Http,
                headerInjections =
                    listOf(
                        CustomConnectorHeaderInjection(
                            "Authorization",
                            "Basic {{secrets.api_auth}}",
                        ),
                        CustomConnectorHeaderInjection("X-Alt", "  basic   {{ secrets.token_1 }} "),
                        CustomConnectorHeaderInjection("X-Bearer", "Bearer {{secrets.bearer_key}}"),
                        CustomConnectorHeaderInjection("X-Var", "Basic {{variables.user_pair}}"),
                        CustomConnectorHeaderInjection("X-Invalid", "Basic {{secrets.1invalid}}"),
                    ),
            )
        assertEquals(setOf("api_auth", "token_1"), basicAuthSecretKeys(connector))
    }

    @Test
    fun encodeBasicAuthCredentialsEncodesUtf8AndRejectsColonOrEmpty() {
        assertEquals("YWxpY2U6czNjcjpldA==", encodeBasicAuthCredentials("alice", "s3cr:et"))
        assertEquals("OnBhc3M=", encodeBasicAuthCredentials("", "pass"))
        assertEquals("YWxpY2U6", encodeBasicAuthCredentials("alice", ""))
        assertNull(encodeBasicAuthCredentials("alice:bob", "pass"))
        assertNull(encodeBasicAuthCredentials("", ""))
    }

    @Test
    fun basicAuthHelperSyncsBase64RejectsColonClearsOnDirectSecretEditAndClearsOnDispose() {
        ConnectorApiFixture().use { fixture ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            try {
                val authorization =
                    CustomConnectorAuthorization(
                        service = fixture.service,
                        scope = scope,
                        onSessionFailure = { throw it },
                    )
                val connector =
                    CustomConnectorDefinition(
                        id = "custom-basic",
                        slug = "_basic",
                        displayName = "Basic API",
                        iconDataUrl = null,
                        authMode = CustomConnectorAuthMode.Manual,
                        fields =
                            listOf(
                                CustomConnectorField(
                                    key = "basic_token",
                                    label = "Basic auth token",
                                    kind = CustomConnectorFieldKind.Secret,
                                    required = true,
                                    description = null,
                                ),
                            ),
                        integrationManaged = false,
                        managedStatus = null,
                        kind = CustomConnectorKind.Http,
                        headerInjections =
                            listOf(
                                CustomConnectorHeaderInjection(
                                    name = "Authorization",
                                    valueTemplate = "Basic {{secrets.basic_token}}",
                                ),
                            ),
                    )
                val state =
                    CustomConnectorAuthorizationState(
                        connector = connector,
                        connectionId = null,
                        accountLabel = null,
                        missingRequiredFields = listOf("basic_token"),
                        configuredFieldKeys = emptyList(),
                    )
                var visible by mutableStateOf(true)
                compose.setContent {
                    OkouTheme(dark = false) {
                        if (visible) {
                            CustomConnectorAuthorizationSheet(
                                authorization = authorization,
                                state = state,
                                cancel = {},
                            )
                        }
                    }
                }

                val inActions = hasAnyAncestor(hasTestTag("connector-authorization-actions"))
                val submit =
                    compose.onNode(hasText("Connect account") and hasClickAction() and inActions)
                val secretField =
                    compose.onNode(hasTestTag("connector-input") and hasSetTextAction())
                val toggle = compose.onNodeWithTag("connector-basic-auth-toggle-basic_token")

                submit.assertIsNotEnabled()
                val toggleBounds = toggle.assertIsDisplayed().getUnclippedBoundsInRoot()
                assertTrue(toggleBounds.width >= 48.dp)
                assertTrue(toggleBounds.height >= 48.dp)
                toggle.performClick()

                val usernameField =
                    compose.onNode(
                        hasTestTag("connector-basic-auth-username-basic_token") and
                            hasSetTextAction(),
                    )
                val passwordField =
                    compose.onNode(
                        hasTestTag("connector-basic-auth-password-basic_token") and
                            hasSetTextAction(),
                    )
                usernameField.performTextReplacement("alice")
                passwordField.performTextReplacement("secret")
                submit.assertIsEnabled()

                // Colon in username displays an inline error without shifting the password field.
                val passwordTopBeforeError = passwordField.getUnclippedBoundsInRoot().top
                usernameField.performTextReplacement("alice:bob")
                compose.onNodeWithText("Username can’t contain a colon (:).").assertIsDisplayed()
                assertEquals(passwordTopBeforeError, passwordField.getUnclippedBoundsInRoot().top)
                submit.assertIsNotEnabled()

                // Fixing the username re-enables submit; directly editing the secret clears helper.
                usernameField.performTextReplacement("alice")
                submit.assertIsEnabled()
                secretField.performTextReplacement("manual-override-token")
                usernameField.assertTextContains("")
                submit.assertIsEnabled()

                // Disposing and reopening clears temporary secret and helper drafts.
                compose.runOnIdle { visible = false }
                compose.waitForIdle()
                compose.runOnIdle { visible = true }
                submit.assertIsNotEnabled()
                toggle.performClick()
                usernameField.assertTextContains("")
            } finally {
                scope.cancel()
            }
        }
    }

    @Test
    fun basicAuthToggleAcceptsKeyboardFocus() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            ConnectorApiFixture().use { fixture ->
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
                try {
                    val authorization =
                        CustomConnectorAuthorization(
                            service = fixture.service,
                            scope = scope,
                            onSessionFailure = { throw it },
                        )
                    val connector =
                        CustomConnectorDefinition(
                            id = "custom-basic-focus",
                            slug = "_basic",
                            displayName = "Basic API",
                            iconDataUrl = null,
                            authMode = CustomConnectorAuthMode.Manual,
                            fields =
                                listOf(
                                    CustomConnectorField(
                                        key = "basic_token",
                                        label = "Basic auth token",
                                        kind = CustomConnectorFieldKind.Secret,
                                        required = true,
                                        description = null,
                                    ),
                                ),
                            integrationManaged = false,
                            managedStatus = null,
                            kind = CustomConnectorKind.Http,
                            headerInjections =
                                listOf(
                                    CustomConnectorHeaderInjection(
                                        name = "Authorization",
                                        valueTemplate = "Basic {{secrets.basic_token}}",
                                    ),
                                ),
                        )
                    val state =
                        CustomConnectorAuthorizationState(
                            connector = connector,
                            connectionId = null,
                            accountLabel = null,
                            missingRequiredFields = listOf("basic_token"),
                            configuredFieldKeys = emptyList(),
                        )
                    compose.setContent {
                        OkouTheme(dark = false) {
                            CustomConnectorAuthorizationSheet(
                                authorization = authorization,
                                state = state,
                                cancel = {},
                            )
                        }
                    }
                    val toggle = compose.onNodeWithTag("connector-basic-auth-toggle-basic_token")
                    toggle.performSemanticsAction(SemanticsActions.RequestFocus) {
                        assertTrue(it())
                    }
                    toggle.assertIsFocused()
                } finally {
                    scope.cancel()
                }
            }
        } finally {
            instrumentation.resetInTouchMode()
        }
    }
}
