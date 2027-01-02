package ai.okou.android

import android.content.*
import android.content.pm.*
import android.view.ViewGroup
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS")
class MainActivityLaunchTest {
    private val app: TestOkouApplication
        get() = ApplicationProvider.getApplicationContext()

    private fun launcherIntent(): Intent =
        Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setComponent(ComponentName(app, MainActivity::class.java))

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
    fun manifestDeclaresSingleTopMainActivity() {
        val info =
            app.packageManager.getActivityInfo(ComponentName(app, MainActivity::class.java), 0)
        assertEquals(ActivityInfo.LAUNCH_SINGLE_TOP, info.launchMode)
        assertEquals(EXPECTED_RUNTIME_CONFIG_CHANGES, info.configChanges)
        assertEquals(0, info.configChanges and EXCLUDED_RUNTIME_CONFIG_CHANGES)
    }

    @Test
    fun manifestDeclaresCredentialAssetStatements() {
        val info =
            app.packageManager.getApplicationInfo(
                app.packageName,
                PackageManager.ApplicationInfoFlags.of(PackageManager.GET_META_DATA.toLong()),
            )
        val resourceId = checkNotNull(info.metaData).getInt("asset_statements")
        assertEquals(R.string.asset_statements, resourceId)

        val sites =
            Json.parseToJsonElement(app.getString(resourceId)).jsonArray.map { entry ->
                val statement = entry.jsonObject
                val relations =
                    statement.getValue("relation").jsonArray.map { it.jsonPrimitive.content }
                assertEquals(listOf("delegate_permission/common.get_login_creds"), relations)
                val target = statement.getValue("target").jsonObject
                assertEquals("web", target.str("namespace"))
                target.str("site")
            }
        assertEquals(listOf("https://okou.ai", "https://app.okou.ai"), sites)
    }

    private fun checkLaunch(intent: Intent, root: Boolean, checkActivity: (MainActivity) -> Unit) {
        val controller = Robolectric.buildActivity(MainActivity::class.java, intent)
        try {
            shadowOf(controller.get()).setIsTaskRoot(root)
            controller.create()
            checkActivity(controller.get())
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun nonRootLauncherLaunchFinishesBeforeInitializingSession() {
        val auth = app.authentication as TestAuthentication
        var refreshed = false
        auth.refreshAction = { refreshed = true }
        checkLaunch(launcherIntent(), root = false) { activity ->
            assertTrue(activity.isFinishing)
            assertEquals(0, auth.state.subscriptionCount.value)
            assertFalse(refreshed)
            assertEquals(0, activity.findViewById<ViewGroup>(android.R.id.content).childCount)
        }
    }

    private fun assertSessionStarted(intent: Intent, root: Boolean) {
        val auth = app.authentication as TestAuthentication
        checkLaunch(intent, root) { activity ->
            assertFalse("Expected launch to stay open for intent=$intent", activity.isFinishing)
            assertEquals(1, auth.state.subscriptionCount.value)
            assertTrue(activity.findViewById<ViewGroup>(android.R.id.content).childCount > 0)
        }
    }

    @Test
    fun rootLauncherLaunchStaysOpenAndInitializesSession() =
        assertSessionStarted(launcherIntent(), root = true)

    @Test
    fun nonRootNonLauncherLaunchesStayOpen() {
        assertSessionStarted(Intent(app, MainActivity::class.java), root = false)
        val intent =
            Intent(Intent.ACTION_MAIN).setComponent(ComponentName(app, MainActivity::class.java))
        assertSessionStarted(intent, root = false)
    }

    @Test
    fun singleTopNewIntentUpdatesIntentAndRetainsSessionModel() {
        val auth = app.authentication as TestAuthentication
        val controller =
            Robolectric.buildActivity(
                MainActivity::class.java,
                Intent(app, MainActivity::class.java),
            )
        try {
            controller.setup()
            val activity = controller.get()
            val initialSession = activity.sessionModel()
            controller.newIntent(launcherIntent())
            assertFalse(activity.isFinishing)
            assertEquals(Intent.ACTION_MAIN, activity.intent.action)
            assertTrue(activity.intent.hasCategory(Intent.CATEGORY_LAUNCHER))
            assertSame(initialSession, activity.sessionModel())
            assertEquals(1, auth.state.subscriptionCount.value)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun extractsNormalizedAttemptIdFromHttpsAppLinkAndCustomScheme() {
        val upper = validAttempt.uppercase()
        fun appLink(host: String, id: String) =
            viewIntent("$host/native/connector-authorization?attemptId=$id&platform=android")

        val prod = appLink("https://app.okou.ai", upper)
        assertEquals(validAttempt, extractConnectorAuthorizationReturn(prod)?.attemptId)
        assertEquals(
            validAttempt,
            extractConnectorAuthorizationReturn(
                    viewIntent("${prod.data}&utm_source=chatgpt.com"),
                )
                ?.attemptId,
        )
        val ticket = "a".repeat(43)
        val link = extractConnectorAuthorizationReturn(viewIntent("${prod.data}#ticket=$ticket"))
        assertEquals(validAttempt, link?.attemptId)
        assertEquals(ticket, link?.ticket)
        assertNull(
            extractConnectorAuthorizationReturn(
                viewIntent("${prod.data}#ticket=$ticket&ticket=$ticket"),
            ),
        )
        assertNull(
            extractConnectorAuthorizationReturn(
                viewIntent(
                    "ai.okou.android://connector-authorization/$validAttempt#ticket=$ticket",
                ),
            ),
        )
        val stage = "https://staging-app.omby.ai"
        val staging = appLink(stage, validAttempt)
        val hosts = allowedConnectorReturnHosts(stage)
        assertEquals(validAttempt, extractConnectorAuthorizationReturn(staging, hosts)?.attemptId)
        val custom = viewIntent("ai.okou.android://connector-authorization/$upper")
        assertEquals(validAttempt, extractConnectorAuthorizationReturn(custom)?.attemptId)
        assertEquals(
            validAttempt,
            extractConnectorAuthorizationReturn(
                    viewIntent(
                        "ai.okou.android://connector-authorization/$upper?utm_source=chatgpt.com",
                    ),
                )
                ?.attemptId,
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
                "ai.okou.android://connector-authorization/$validAttempt/extra",
                "ai.okou.android://connector-authorization/not-a-uuid",
                "ai.okou.android://connector-authorization/11111111-2222-0333-8444-555555555555",
                "https://app.okou.ai/native/connector-authorization?attemptId=11111111-2222-4333-7444-555555555555&platform=android",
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
            val diagnostic = "Expected rejection for $intent"
            assertNull(diagnostic, extractConnectorAuthorizationReturn(intent)?.attemptId)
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
}
