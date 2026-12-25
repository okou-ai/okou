package ai.okou.android.connectors

import ai.okou.android.*
import android.content.Intent
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.remember
import androidx.compose.ui.test.*
import androidx.compose.ui.text.font.FontWeight
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@Config(qualifiers = "en-rUS-w412dp-h892dp")
internal class ConnectorSetupInstructionsTest : ActivityComposeFixture() {
    private val guideUrl = "https://docs.example.org/setup?view=app#ids"
    private val manual =
        ConnectorAuthMethod(
            "token",
            "API token",
            description = "1. Read the [guide]($guideUrl).\n2. Choose **Generate token**.",
            grantKind = ConnectorAuthGrantKind.Manual,
            manualFields =
                listOf(
                    ConnectorManualField(
                        "token",
                        "Access Token",
                        required = true,
                        inputType = ConnectorManualFieldInputType.Password,
                    ),
                    ConnectorManualField("id", "Account ID", required = true, placeholder = "1234"),
                ),
        )

    @Test
    @OptIn(ExperimentalTestApi::class)
    fun togglingSetupAndOpeningTheGuideKeepsRequiredFieldValues() =
        withMethods(manual) {
            val token = desc("Access Token").assertIsDisplayed()
            val account = desc("Account ID").assertIsDisplayed()
            unmergedText("Required").assertIsDisplayed()
            unmergedText("Required · 1234").assertIsDisplayed()
            val submit = text("Connect account").assertIsNotEnabled()
            val toggle = text("Setup instructions")
            val guide = text("1. Read the guide.\n2. Choose Generate token.")
            guide.assertDoesNotExist()
            token.performTextReplacement("test-only")
            submit.assertIsNotEnabled()
            account.performTextReplacement("   ")
            submit.assertIsNotEnabled()
            account.performTextReplacement("1234")
            submit.assertIsEnabled()
            toggle.scrollAndClick()
            guide.scrollAndAssertDisplayed()
            val content = guide.textLayoutResult().layoutInput.text
            assertTrue(content.spanStyles.any { it.item.fontWeight == FontWeight.Bold })
            guide.performFirstLinkClick()
            val intent = checkNotNull(shadowOf(compose.activity).nextStartedActivity)
            assertEquals(Intent.ACTION_VIEW, intent.action)
            assertEquals(guideUrl, intent.dataString)
            assertTrue(intent.hasExtra(CustomTabsIntent.EXTRA_SESSION))
            toggle.scrollAndClick()
            guide.assertDoesNotExist()
            account.assertTextContains("1234")
            submit.assertIsEnabled()
        }

    @Test
    fun switchingMethodsClosesHelpAndKeepsNonWebLinksInert() =
        withMethods(
            manual,
            ConnectorAuthMethod(
                "oauth",
                "Browser",
                description =
                    "[App](custom://setup) [File](file:///test) [Private](https://user@docs.example.org)",
                grantKind = ConnectorAuthGrantKind.AuthCode,
            ),
        ) {
            val toggle = text("Setup instructions")
            toggle.scrollAndClick()
            text("Choose Generate token.", substring = true).assertExists()
            text("Browser").scrollAndClick()
            toggle.assertDoesNotExist()
            val help = text("App File Private").scrollAndAssertDisplayed()
            val content = help.textLayoutResult().layoutInput.text
            assertTrue(content.getLinkAnnotations(0, content.length).isEmpty())
            text("API token").scrollAndClick()
            toggle.assertExists()
            text("Choose Generate token.", substring = true).assertDoesNotExist()
        }

    @Test
    fun optionalFieldDoesNotBlockConnectionOrShowAnEmptyGuide() =
        withMethods(
            manual.copy(
                description = "  ",
                manualFields = listOf(ConnectorManualField("region", "Region", required = false)),
            ),
        ) {
            desc("Region").assertIsDisplayed()
            assertDisplayedWithout(unmergedText("Optional"), text("Setup instructions"))
            text("Connect account").assertIsEnabled()
        }

    private fun withMethods(vararg methods: ConnectorAuthMethod, verify: () -> Unit) {
        val connectorEntry = ConnectorEntry("sample", "Sample", "Sample service", null, null, null)
        val detail =
            ConnectorServiceDetail(connectorEntry, methods.toList(), hasPermissions = false)
        compose.withConnectorHost(
            content = { model ->
                ConnectorAuthorizationSheet(
                    model,
                    "Sample",
                    ConnectorRead(data = detail),
                    account = null,
                    addingAccount = false,
                    canModify = true,
                    action = null,
                    cancel = {},
                    readFeedback = remember { SnackbarHostState() },
                )
            },
        ) { _, _ ->
            verify()
        }
    }
}
