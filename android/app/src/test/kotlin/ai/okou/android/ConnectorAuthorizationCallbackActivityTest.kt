package ai.okou.android

import ai.okou.android.connectors.DropboxAuthorizationReturn
import android.content.Intent
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS", application = TestOkouApplication::class)
class ConnectorAuthorizationCallbackActivityTest {
    private val app: TestOkouApplication
        get() = ApplicationProvider.getApplicationContext()

    private val validAttempt = "11111111-2222-4333-8444-555555555555"

    private fun viewIntent(uri: String) = Intent(Intent.ACTION_VIEW, uri.toUri())

    private fun withCallbackActivity(
        uri: String,
        verify: (ConnectorAuthorizationCallbackActivity) -> Unit,
    ) {
        app.connectorAuthorizationReturns.clear()
        val controller =
            Robolectric.buildActivity(
                ConnectorAuthorizationCallbackActivity::class.java,
                viewIntent(uri),
            )
        try {
            controller.create()
            verify(controller.get())
        } finally {
            controller.destroy()
            app.connectorAuthorizationReturns.clear()
        }
    }

    @Test
    fun extractsNormalizedAttemptIdFromHttpsAppLinkAndCustomScheme() {
        assertEquals(
            validAttempt,
            extractConnectorAuthorizationAttemptId(
                viewIntent(
                    "https://app.okou.ai/native/connector-authorization?attemptId=${validAttempt.uppercase()}&platform=android",
                ),
            ),
        )
        assertEquals(
            validAttempt,
            extractConnectorAuthorizationAttemptId(
                viewIntent(
                    "https://staging-app.omby.ai/native/connector-authorization?attemptId=$validAttempt&platform=android",
                ),
                allowedConnectorReturnHosts("https://staging-app.omby.ai"),
            ),
        )
        assertEquals(
            validAttempt,
            extractConnectorAuthorizationAttemptId(
                viewIntent("ai.okou.android://connector-authorization/${validAttempt.uppercase()}"),
            ),
        )
    }

    @Test
    fun rejectsMalformedWrongHostHistoryAndExtraParameterIntents() {
        val rejectedUris =
            listOf(
                "https://evil.example/native/connector-authorization?attemptId=$validAttempt&platform=android",
                "https://app.okou.ai/connectors/github/callback?attemptId=$validAttempt",
                "https://app.okou.ai/native/connector-authorization?attemptId=$validAttempt",
                "https://app.okou.ai/native/connector-authorization?attemptId=$validAttempt&platform=ios",
                "https://app.okou.ai/native/connector-authorization?attemptId=$validAttempt&attemptId=$validAttempt",
                "https://app.okou.ai/native/connector-authorization?attemptId=$validAttempt&code=secret",
                "https://app.okou.ai:8443/native/connector-authorization?attemptId=$validAttempt&platform=android",
                "https://user@app.okou.ai/native/connector-authorization?attemptId=$validAttempt&platform=android",
                "https://app.okou.ai/native/connector-authorization?attemptId=$validAttempt&platform=android#frag",
                "ai.okou.android://connector-authorization/$validAttempt?code=secret",
                "ai.okou.android://connector-authorization/$validAttempt/extra",
                "ai.okou.android://connector-authorization/not-a-uuid",
                "ai.okou.ios://connector-authorization/$validAttempt",
            )
        val rejected =
            listOf(
                Intent(
                    Intent.ACTION_MAIN,
                    "ai.okou.android://connector-authorization/$validAttempt".toUri(),
                ),
                viewIntent("ai.okou.android://connector-authorization/$validAttempt")
                    .addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY),
            ) + rejectedUris.map(::viewIntent)
        for (intent in rejected) {
            assertNull(
                "Expected rejection for $intent",
                extractConnectorAuthorizationAttemptId(intent),
            )
        }
    }

    @Test
    fun activitySubmitsAttemptForwardsToMainActivityToDismissCustomTabAndFinishes() =
        withCallbackActivity(
            "https://app.okou.ai/native/connector-authorization?attemptId=$validAttempt&platform=android",
        ) { activity ->
            assertTrue(activity.isFinishing)
            val submitted = checkNotNull(app.connectorAuthorizationReturns.pending.value)
            assertEquals(validAttempt, submitted.attemptId)
            val forwarded = checkNotNull(shadowOf(activity).nextStartedActivity)
            assertEquals(MainActivity::class.java.name, forwarded.component?.className)
            val expectedFlags =
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            assertEquals(expectedFlags, forwarded.flags and expectedFlags)
        }

    @Test
    fun activityIgnoresMalformedOrHistoryIntentsWithoutForwarding() =
        withCallbackActivity("ai.okou.android://connector-authorization/not-a-uuid") { activity ->
            assertTrue(activity.isFinishing)
            assertNull(app.connectorAuthorizationReturns.pending.value)
            assertNull(shadowOf(activity).nextStartedActivity)
        }

    @Test
    fun returnInboxAssignsDistinctEventIdsAndConsumesExactlyOnce() {
        val inbox = ConnectorAuthorizationReturnInbox()
        val first = inbox.submit(validAttempt)
        val second = inbox.submit(validAttempt)
        assertNotEquals(first.id, second.id)
        assertNull(inbox.consume(first.id))
        assertEquals(second, inbox.consume(second.id))
        assertNull(inbox.pending.value)
        assertFalse(inbox.consume(second.id) != null)
    }

    @Test
    fun dropboxCallbackSubmitsCodeStripsExtrasForwardsToMainAndRejectsUnconfiguredOrWrongScheme() {
        val attemptInbox = ConnectorAuthorizationReturnInbox()
        val dropboxInbox = DropboxAuthorizationReturnInbox()
        val forwarded = mutableListOf<Intent>()
        val dropboxKey = "fixtureDropboxKey"
        val authState = "oauth2code:challenge:S256:offline"

        val validIntent =
            Intent(Intent.ACTION_VIEW, "db-$dropboxKey://1/connect".toUri()).apply {
                putExtra("ACCESS_TOKEN", "oauth2code:")
                putExtra("ACCESS_SECRET", "dropbox-pkce-code")
                putExtra("UID", "123456")
                putExtra("AUTH_STATE", authState)
            }
        handleConnectorAuthorizationCallback(
            context = app,
            intent = validIntent,
            webOrigin = "https://app.okou.ai",
            dropboxAppKey = dropboxKey,
            attemptInbox = attemptInbox,
            dropboxInbox = dropboxInbox,
            startMain = forwarded::add,
        )
        assertEquals(
            DropboxAuthorizationReturn(authState, "dropbox-pkce-code"),
            dropboxInbox.take(),
        )
        assertNull(dropboxInbox.take())
        assertFalse(validIntent.hasExtra("ACCESS_TOKEN"))
        assertFalse(validIntent.hasExtra("ACCESS_SECRET"))
        assertEquals(1, forwarded.size)
        assertEquals(MainActivity::class.java.name, forwarded.single().component?.className)

        // Blank build-time Dropbox key must ignore Dropbox return intents and strip extras.
        val unconfiguredIntent =
            Intent(Intent.ACTION_VIEW, "db-$dropboxKey://1/connect".toUri()).apply {
                putExtra("ACCESS_TOKEN", "oauth2code:")
                putExtra("ACCESS_SECRET", "dropbox-pkce-code")
                putExtra("UID", "123456")
                putExtra("AUTH_STATE", authState)
            }
        handleConnectorAuthorizationCallback(
            context = app,
            intent = unconfiguredIntent,
            webOrigin = "https://app.okou.ai",
            dropboxAppKey = "",
            attemptInbox = attemptInbox,
            dropboxInbox = dropboxInbox,
            startMain = forwarded::add,
        )
        assertNull(dropboxInbox.take())
        assertFalse(unconfiguredIntent.hasExtra("ACCESS_SECRET"))
        assertEquals(1, forwarded.size)

        // Wrong scheme (https) must not be accepted as a Dropbox return.
        val wrongSchemeIntent =
            Intent(Intent.ACTION_VIEW, "https://app.okou.ai/native/connector-authorization".toUri())
                .apply {
                    putExtra("ACCESS_TOKEN", "oauth2code:")
                    putExtra("ACCESS_SECRET", "dropbox-pkce-code")
                    putExtra("UID", "123456")
                    putExtra("AUTH_STATE", authState)
                }
        handleConnectorAuthorizationCallback(
            context = app,
            intent = wrongSchemeIntent,
            webOrigin = "https://app.okou.ai",
            dropboxAppKey = dropboxKey,
            attemptInbox = attemptInbox,
            dropboxInbox = dropboxInbox,
            startMain = forwarded::add,
        )
        assertNull(dropboxInbox.take())
        assertFalse(wrongSchemeIntent.hasExtra("ACCESS_SECRET"))
        assertEquals(1, forwarded.size)
    }
}
