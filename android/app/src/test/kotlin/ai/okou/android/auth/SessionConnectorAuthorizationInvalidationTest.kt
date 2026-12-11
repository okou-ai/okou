package ai.okou.android.auth

import ai.okou.android.CONNECTOR_CALENDAR
import ai.okou.android.CONNECTOR_CALENDAR_SECONDARY
import ai.okou.android.CONNECTOR_GMAIL_ACCOUNT
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.TestOkouApplication
import ai.okou.android.connectors.ConnectorAuthorization
import ai.okou.android.connectors.ConnectorResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class SessionConnectorAuthorizationInvalidationTest : SessionModelTestFixture() {
    @Test
    fun transcriptAndMailAuthorizationInvalidateTheSameWorkspaceConnectorOptions() {
        ConnectorApiFixture().use { fixture ->
            check(
                configure = {
                    it.connectors = fixture.service
                    it.enableMailDrafts()
                },
            ) { model, _ ->
                runCurrent()
                val ready = checkNotNull(model.uiState.value.ready)
                val directory = checkNotNull(ready.connectors)
                val transcript = checkNotNull(ready.connectorConversation).authorization
                val mail = checkNotNull(ready.mailDrafts?.authorization)
                val revision = directory.chatOptions.state.value.revision
                for ((index, authorization) in listOf(transcript, mail).withIndex()) {
                    val slug = if (index == 0) CONNECTOR_CALENDAR else "gmail"
                    val id =
                        if (index == 0) CONNECTOR_CALENDAR_SECONDARY else CONNECTOR_GMAIL_ACCOUNT
                    authorization.setOpen(true, loadBrowse = false)
                    authorization.select(slug)
                    authorization.uiState.first { it.accounts.data != null }
                    authorization.startAuthorization(id.takeIf { index == 0 }, "oauth", emptyMap())
                    authorization.uiState.first {
                        it.action?.busy == false &&
                            it.action.authorization is ConnectorAuthorization.Browser
                    }
                    authorization.openBrowser { true }
                    if (index == 0) fixture.reauthorizeCalendar() else fixture.authorizeGmail()
                    authorization.checkAuthorization()
                    val authorized =
                        authorization.uiState.first {
                            it.action?.result == ConnectorResult.Authorized
                        }
                    assertEquals(id, authorized.action?.target?.connectionId)
                    assertEquals(revision + index + 1, directory.chatOptions.state.value.revision)
                    authorization.setOpen(false)
                }
            }
        }
    }
}
