package ai.okou.android.connectors

import ai.okou.android.*
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config

private const val CAL_READ = "读取日历与日程"
private const val CONNECT_PROMPT = "Connect an account to edit these permissions."

@Config(qualifiers = "en-rUS-w412dp-h892dp")
internal class ConnectorPermissionsScreenTest : ActivityComposeFixture() {
    private fun click(vararg labels: String) = labels.forEach { text(it).performClick() }

    private fun awaitClick(label: String) {
        compose.awaitNode(hasText(label)).performClick()
    }

    private fun assertOtherUntouched(model: ConnectorModel) = onIdle {
        assertTrue(OTHER_CONNECTOR_ENDPOINTS !in model.uiState.value.permissionDraft.edits)
    }

    @Test
    fun recreatingTheViewPreservesTheUnappliedDraft() {
        val restoration = StateRestorationTester(compose)
        withEditor(restoration = restoration) { fixture, _ ->
            compose.waitText("Calendar")
            desc("Change policies for Calendar").performClick()
            click("Allow for 1 hour")
            restoration.emulateSavedInstanceStateRestore()
            compose.awaitNode(hasText("Apply")).assertIsEnabled()
            assertTrue(fixture.firewallWrites.isEmpty())
        }
    }

    @Test
    fun unconnectedServiceShowsReadOnlyDefaultsWithoutEditControls() =
        withEditor(slug = "gmail", categorized = false) { fixture, _ ->
            compose.waitText(CONNECT_PROMPT)
            assertDisplayed("读取邮件", "Other endpoints")
            assertTrue(hasAny(hasText("Ask every time")))
            assertMissing("Apply", "Cancel", "Reset")
            assertTrue(fixture.firewallReads.isEmpty())
        }

    @Test
    fun transientAccountReadFailureShowsLoadFailureWithoutRetryButton() = checkAccountFailure {
        it.failChatOverview = true
    }

    @Test
    fun deniedAccountReadsShowPermissionFailureInsteadOfConnectPrompt() =
        withEditor(categorized = false, configure = { it.denyAccountReads = true }) { _, _ ->
            compose.awaitNode(hasText("Couldn’t load permissions.")).assert(politeLiveRegion)
            assertMissing(CONNECT_PROMPT, "Apply")
            assertDisplayed(CAL_READ)
            assertMissing("Reset")
        }

    @Test
    fun uncategorizedAllPermissionsExcludesOtherEndpointsAndEmptySearchCanClear() =
        withEditor(categorized = false) { _, model ->
            awaitClick("All permissions")
            click("Allow for 1 hour")
            text("Apply").assertIsEnabled()
            assertOtherUntouched(model)
            desc("Search permissions").performTextReplacement("no-matching-rule")
            awaitClick("Clear search")
            compose.waitText("All permissions")
        }

    @Test
    fun overviewDenialWithTransientAccountFailureShowsLoadFailureInsteadOfPermissionDenial() =
        checkAccountFailure {
            it.rejectOverviewStatus = 403
        }

    private fun checkAccountFailure(overview: (ConnectorApiFixture) -> Unit) =
        withEditor(
            categorized = false,
            configure = {
                it.failAccountReads = true
                it.accountRetryAfterSeconds = 0
                overview(it)
            },
        ) { _, _ ->
            compose.waitText("Couldn’t load")
            desc("Search permissions").assertIsDisplayed().assertIsNotEnabled()
            assertMissing("Couldn’t load permissions.", CONNECT_PROMPT, "Retry", "Apply")
            desc("Back").assertIsEnabled()
        }

    private fun withEditor(
        slug: String = CONNECTOR_CALENDAR,
        categorized: Boolean = true,
        dark: Boolean = false,
        restoration: StateRestorationTester? = null,
        animationScale: Float = 1f,
        configure: (ConnectorApiFixture) -> Unit = {},
        verify: (ConnectorApiFixture, ConnectorModel) -> Unit,
    ) {
        val scale = mutableFloatStateOf(animationScale)
        compose.withConnectorHost(
            dark = dark,
            configure = { fixture ->
                if (categorized) {
                    val json =
                        """{"categories":{"$CAL_READ":"Calendar"},"displayOrder":["Calendar"]}"""
                    fixture.firewallPermissionCategories = parseJsonObject(json)
                }
                configure(fixture)
            },
            restoration = restoration,
            content = { model ->
                CompositionLocalProvider(LocalPlatformAnimationScale provides scale) {
                    DirectConnectorDetailScreen(model, slug) {}
                }
            },
        ) { fixture, model ->
            compose.awaitNode(hasText("Permissions")).scrollAndClick()
            verify(fixture, model)
        }
    }
}
