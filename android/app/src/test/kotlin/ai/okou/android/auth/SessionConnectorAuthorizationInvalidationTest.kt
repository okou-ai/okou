package ai.okou.android.auth

import ai.okou.android.CONNECTOR_AUTHORIZATION_URL
import ai.okou.android.CONNECTOR_CALENDAR
import ai.okou.android.CONNECTOR_CALENDAR_SECONDARY
import ai.okou.android.CONNECTOR_GMAIL_ACCOUNT
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.TestOkouApplication
import ai.okou.android.connectors.ConnectorAuthorization
import ai.okou.android.connectors.ConnectorModel
import ai.okou.android.connectors.ConnectorResult
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class SessionConnectorAuthorizationInvalidationTest : SessionModelTestFixture() {
    @Test
    fun transcriptAndMailInvalidateSharedOptionsWhenAccountsArriveFirst() =
        verifySharedOptionsInvalidation(accountsFirst = true)

    @Test
    fun transcriptAndMailInvalidateSharedOptionsWhenDetailArrivesFirst() =
        verifySharedOptionsInvalidation(accountsFirst = false)

    private fun verifySharedOptionsInvalidation(accountsFirst: Boolean) {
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
                val transcript =
                    checkNotNull(ready.actionCards?.connectors?.authorization).authorization
                val mail = checkNotNull(ready.actionCards?.mailDrafts?.authorization)
                assertSame(transcript, mail)
                assertNotSame(directory, transcript)
                val revision = directory.chatOptions.state.value.revision
                for ((index, authorization) in listOf(transcript, mail).withIndex()) {
                    val slug = if (index == 0) CONNECTOR_CALENDAR else "gmail"
                    val id =
                        if (index == 0) CONNECTOR_CALENDAR_SECONDARY else CONNECTOR_GMAIL_ACCOUNT
                    authorization.setOpen(true, loadBrowse = false)
                    authorization.selectAndAwaitBothReads(slug, fixture, accountsFirst)
                    authorization.startAuthorization(id.takeIf { index == 0 }, "oauth", emptyMap())
                    val started = authorization.uiState.first { it.action?.busy != true }
                    assertTrue(
                        "Expected browser authorization for $slug",
                        started.action?.authorization is ConnectorAuthorization.Browser,
                    )
                    authorization.openBrowser { url ->
                        assertEquals(CONNECTOR_AUTHORIZATION_URL, url.toString())
                        true
                    }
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

    private suspend fun ConnectorModel.selectAndAwaitBothReads(
        slug: String,
        fixture: ConnectorApiFixture,
        accountsFirst: Boolean,
    ) {
        val releaseSecondReply = CountDownLatch(1)
        try {
            if (accountsFirst) fixture.detailReplyGate = releaseSecondReply
            else fixture.accountsReplyGate = releaseSecondReply
            select(slug)
            if (accountsFirst) {
                assertNull(uiState.first { it.accounts.data != null }.detail.data)
            } else {
                assertNull(uiState.first { it.detail.data != null }.accounts.data)
            }
        } finally {
            releaseSecondReply.countDown()
        }
        uiState.first { it.detail.data != null && it.accounts.data != null }
    }
}
