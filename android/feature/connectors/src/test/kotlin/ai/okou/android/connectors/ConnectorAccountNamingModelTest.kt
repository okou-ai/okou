package ai.okou.android.connectors

import ai.okou.android.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

internal class ConnectorAccountNamingModelTest : ConnectorModelTestFixture() {
    @Test
    fun reauthorizationAndDeduplicatedNamedAccountsSkipPostConnectNaming() {
        withModel(CONNECTOR_CALENDAR) { fixture, model ->
            model.startBrowserAuth(accountId = CONNECTOR_CALENDAR_SECONDARY, open = true)
            fixture.reauthorizeCalendar()
            model.checkAuthorization()
            assertFalse(model.awaitAuthorized().action?.addedAccount == true)
        }

        withModel("gmail") { fixture, model ->
            model.startBrowserAuth(open = true)
            fixture.authorizeGmail(displayName = "Existing mailbox")
            model.checkAuthorization()
            assertTrue(model.awaitAuthorized().action?.addedAccount == true)
            model.dismissAction()

            assertFalse(model.openPostConnectNaming(CONNECTOR_GMAIL_ACCOUNT))
            assertNull(model.renameEditor)
        }
    }

    @Test
    fun openPostConnectNamingRejectsMissingAccountOrUnavailableDetail() =
        withModel("gmail") { fixture, model ->
            assertFalse(model.openPostConnectNaming(CONNECTOR_GMAIL_ACCOUNT))
            assertNull(model.renameEditor)

            fixture.authorizeGmail()
            model.pauseAndResume()
            model.await {
                it.accounts.data?.any { saved -> saved.id == CONNECTOR_GMAIL_ACCOUNT } == true
            }
            fixture.unavailableCatalogSlugs = setOf("gmail")
            model.pauseAndResume()
            model.await { it.detail.failure == ConnectorReadFailure.Unavailable }

            assertFalse(model.openPostConnectNaming(CONNECTOR_GMAIL_ACCOUNT))
            assertNull(model.renameEditor)
        }
}

internal fun newGmailEditor() =
    ConnectorRenameEditor(
        target = ConnectorTarget.Builtin("gmail"),
        accountId = CONNECTOR_GMAIL_ACCOUNT,
        initialName = "",
        postConnect = true,
    )
