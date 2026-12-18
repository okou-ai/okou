package ai.okou.android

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

    @Test
    fun extractsNormalizedAttemptIdFromHttpsAppLinkAndCustomScheme() {
        val httpsIntent =
            Intent(
                Intent.ACTION_VIEW,
                "https://app.okou.ai/native/connector-authorization?attemptId=${validAttempt.uppercase()}&platform=android"
                    .toUri(),
            )
        assertEquals(validAttempt, extractConnectorAuthorizationAttemptId(httpsIntent))

        val stagingIntent =
            Intent(
                Intent.ACTION_VIEW,
                "https://staging-app.omby.ai/native/connector-authorization?attemptId=$validAttempt&platform=android"
                    .toUri(),
            )
        assertEquals(
            validAttempt,
            extractConnectorAuthorizationAttemptId(
                stagingIntent,
                allowedConnectorReturnHosts("https://staging-app.omby.ai"),
            ),
        )

        val schemeIntent =
            Intent(
                Intent.ACTION_VIEW,
                "ai.okou.android://connector-authorization/${validAttempt.uppercase()}".toUri(),
            )
        assertEquals(validAttempt, extractConnectorAuthorizationAttemptId(schemeIntent))
    }

    @Test
    fun rejectsMalformedWrongHostHistoryAndExtraParameterIntents() {
        val rejected =
            listOf(
                Intent(
                    Intent.ACTION_MAIN,
                    "ai.okou.android://connector-authorization/$validAttempt".toUri(),
                ),
                Intent(
                        Intent.ACTION_VIEW,
                        "ai.okou.android://connector-authorization/$validAttempt".toUri(),
                    )
                    .addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY),
                Intent(
                    Intent.ACTION_VIEW,
                    "https://evil.example/native/connector-authorization?attemptId=$validAttempt&platform=android"
                        .toUri(),
                ),
                Intent(
                    Intent.ACTION_VIEW,
                    "https://app.okou.ai/connectors/github/callback?attemptId=$validAttempt"
                        .toUri(),
                ),
                Intent(
                    Intent.ACTION_VIEW,
                    "https://app.okou.ai/native/connector-authorization?attemptId=$validAttempt"
                        .toUri(),
                ),
                Intent(
                    Intent.ACTION_VIEW,
                    "https://app.okou.ai/native/connector-authorization?attemptId=$validAttempt&platform=ios"
                        .toUri(),
                ),
                Intent(
                    Intent.ACTION_VIEW,
                    "https://app.okou.ai/native/connector-authorization?attemptId=$validAttempt&attemptId=$validAttempt"
                        .toUri(),
                ),
                Intent(
                    Intent.ACTION_VIEW,
                    "https://app.okou.ai/native/connector-authorization?attemptId=$validAttempt&code=secret"
                        .toUri(),
                ),
                Intent(
                    Intent.ACTION_VIEW,
                    "https://app.okou.ai:8443/native/connector-authorization?attemptId=$validAttempt&platform=android"
                        .toUri(),
                ),
                Intent(
                    Intent.ACTION_VIEW,
                    "https://user@app.okou.ai/native/connector-authorization?attemptId=$validAttempt&platform=android"
                        .toUri(),
                ),
                Intent(
                    Intent.ACTION_VIEW,
                    "https://app.okou.ai/native/connector-authorization?attemptId=$validAttempt&platform=android#frag"
                        .toUri(),
                ),
                Intent(
                    Intent.ACTION_VIEW,
                    "ai.okou.android://connector-authorization/$validAttempt?code=secret".toUri(),
                ),
                Intent(
                    Intent.ACTION_VIEW,
                    "ai.okou.android://connector-authorization/$validAttempt/extra".toUri(),
                ),
                Intent(
                    Intent.ACTION_VIEW,
                    "ai.okou.android://connector-authorization/not-a-uuid".toUri(),
                ),
                Intent(
                    Intent.ACTION_VIEW,
                    "ai.okou.ios://connector-authorization/$validAttempt".toUri(),
                ),
            )
        for (intent in rejected) {
            assertNull(
                "Expected rejection for $intent",
                extractConnectorAuthorizationAttemptId(intent),
            )
        }
    }

    @Test
    fun activitySubmitsAttemptForwardsToMainActivityToDismissCustomTabAndFinishes() {
        app.connectorAuthorizationReturns.clear()
        val callbackIntent =
            Intent(
                Intent.ACTION_VIEW,
                "https://app.okou.ai/native/connector-authorization?attemptId=$validAttempt&platform=android"
                    .toUri(),
            )
        val controller =
            Robolectric.buildActivity(
                ConnectorAuthorizationCallbackActivity::class.java,
                callbackIntent,
            )
        try {
            controller.create()
            val activity = controller.get()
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
        } finally {
            controller.destroy()
            app.connectorAuthorizationReturns.clear()
        }
    }

    @Test
    fun activityIgnoresMalformedOrHistoryIntentsWithoutForwarding() {
        app.connectorAuthorizationReturns.clear()
        val malformedIntent =
            Intent(
                Intent.ACTION_VIEW,
                "ai.okou.android://connector-authorization/not-a-uuid".toUri(),
            )
        val controller =
            Robolectric.buildActivity(
                ConnectorAuthorizationCallbackActivity::class.java,
                malformedIntent,
            )
        try {
            controller.create()
            val activity = controller.get()
            assertTrue(activity.isFinishing)
            assertNull(app.connectorAuthorizationReturns.pending.value)
            assertNull(shadowOf(activity).nextStartedActivity)
        } finally {
            controller.destroy()
        }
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
}
