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
import ai.okou.android.connectors.ConnectorTarget
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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
    fun transcriptAndMailInvalidateSharedDirectoryWhenAccountsArriveFirst() =
        verifySharedDirectoryInvalidation(accountsFirst = true)

    @Test
    fun transcriptAndMailInvalidateSharedDirectoryWhenDetailArrivesFirst() =
        verifySharedDirectoryInvalidation(accountsFirst = false)

    private fun verifySharedDirectoryInvalidation(accountsFirst: Boolean) {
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
                val mail = checkNotNull(ready.actionCards.mailReconnectAuthorization)
                assertSame(transcript, mail)
                assertNotSame(directory, transcript)
                for ((index, authorization) in listOf(transcript, mail).withIndex()) {
                    val slug = if (index == 0) CONNECTOR_CALENDAR else "gmail"
                    val target = ConnectorTarget.Builtin(slug)
                    val id =
                        if (index == 0) CONNECTOR_CALENDAR_SECONDARY else CONNECTOR_GMAIL_ACCOUNT
                    directory.setOpen(true, loadBrowse = false)
                    directory.select(target)
                    directory.uiState.first {
                        it.slug == slug && it.accounts.data != null && it.connected.data != null
                    }
                    directory.setOpen(false)
                    assertNotNull(directory.uiState.value.accounts.data)
                    if (index == 0) {
                        assertNotNull(directory.uiState.value.connected.data?.get(target))
                    }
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
                    assertNull(directory.uiState.value.accounts.data)
                    assertNull(directory.uiState.value.connected.data?.get(target))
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
            select(ConnectorTarget.Builtin(slug))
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
