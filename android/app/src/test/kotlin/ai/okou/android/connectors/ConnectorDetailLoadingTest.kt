package ai.okou.android.connectors

import ai.okou.android.*
import ai.okou.android.feature.connectors.R as ConnectorsR
import androidx.compose.ui.test.*
import java.util.concurrent.CountDownLatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ConnectorDetailLoadingTest : ActivityComposeFixture() {
    @Test
    @Config(qualifiers = "en-rUS-w320dp-h892dp", fontScale = 1.5f)
    fun permissionsStayInPlaceWhenConnectAppears() =
        assertPermissionsPositionAfterAccounts("gmail", "Connect")

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h892dp", fontScale = 2f)
    fun permissionsStayInPlaceWhenAddAccountAppears() =
        assertPermissionsPositionAfterAccounts(CONNECTOR_CALENDAR, "Add account")

    @Test
    @Config(qualifiers = "fr-rFR-w320dp-h892dp", fontScale = 2f)
    fun permissionsStayInPlaceWhenAddAccountWraps() =
        assertPermissionsPositionAfterAccounts(
            CONNECTOR_CALENDAR,
            "Ajouter un compte",
            expectWrap = true,
        )

    private fun assertPermissionsPositionAfterAccounts(
        slug: String,
        action: String,
        expectWrap: Boolean = false,
    ) {
        val release = CountDownLatch(1)
        releaseLatches(release) {
            compose.withConnectorHost(
                configure = {
                    it.overviewReplyGate = release
                    it.accountsReplyGate = release
                },
                content = { DirectConnectorDetailScreen(it, slug) {} },
            ) { _, _ ->
                val activity = compose.activity
                val label = activity.getString(ConnectorsR.string.connector_permissions)
                val loading = activity.getString(ConnectorsR.string.connector_loading_accounts)
                val permissions = compose.awaitNode(hasText(label) and isEnabled())
                compose.awaitNode(hasContentDescription(loading))
                val before = permissions.displayedBounds()
                assertMissing(
                    activity.getString(ConnectorsR.string.connector_connect_button),
                    activity.getString(ConnectorsR.string.connector_add),
                )
                val button = release.signalAndAwait { compose.awaitNode(hasText(action)) }
                val bounds = button.assertTextEquals(action).displayedBounds()
                if (expectWrap) assertTrue(unmergedText(action).textLayoutResult().lineCount > 1)
                assertTrue(bounds.bottom < permissions.bounds().top)
                assertEquals(before, permissions.displayedBounds())
            }
        }
    }
}
