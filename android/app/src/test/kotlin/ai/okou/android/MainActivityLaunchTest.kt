package ai.okou.android

import ai.okou.android.auth.SessionModel
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.view.ViewGroup
import androidx.core.net.toUri
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS", application = TestOkouApplication::class)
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

        val statements = Json.parseToJsonElement(app.getString(resourceId)).jsonArray
        val sites = statements.map { entry ->
            val statement = entry.jsonObject
            val relations =
                statement.getValue("relation").jsonArray.map { it.jsonPrimitive.content }
            assertEquals(listOf("delegate_permission/common.get_login_creds"), relations)
            val target = statement.getValue("target").jsonObject
            assertEquals("web", target.getValue("namespace").jsonPrimitive.content)
            target.getValue("site").jsonPrimitive.content
        }
        assertEquals(listOf("https://okou.ai", "https://app.okou.ai"), sites)
    }

    @Test
    fun nonRootLauncherLaunchFinishesBeforeInitializingSession() {
        val auth = app.authentication as TestAuthentication
        var refreshed = false
        auth.refreshAction = { refreshed = true }
        val controller = Robolectric.buildActivity(MainActivity::class.java, launcherIntent())
        try {
            shadowOf(controller.get()).setIsTaskRoot(false)
            controller.create()
            val activity = controller.get()
            assertTrue(activity.isFinishing)
            assertEquals(0, auth.state.subscriptionCount.value)
            assertFalse(refreshed)
            assertEquals(0, activity.findViewById<ViewGroup>(android.R.id.content).childCount)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun rootLauncherLaunchStaysOpenAndInitializesSession() {
        val auth = app.authentication as TestAuthentication
        val controller = Robolectric.buildActivity(MainActivity::class.java, launcherIntent())
        try {
            shadowOf(controller.get()).setIsTaskRoot(true)
            controller.create()
            val activity = controller.get()
            assertFalse(activity.isFinishing)
            assertEquals(1, auth.state.subscriptionCount.value)
            assertTrue(activity.findViewById<ViewGroup>(android.R.id.content).childCount > 0)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun nonRootNonLauncherLaunchesStayOpen() {
        val auth = app.authentication as TestAuthentication
        val intents =
            listOf(
                Intent(app, MainActivity::class.java),
                Intent(Intent.ACTION_MAIN)
                    .setComponent(ComponentName(app, MainActivity::class.java)),
            )
        for (intent in intents) {
            val controller = Robolectric.buildActivity(MainActivity::class.java, intent)
            try {
                shadowOf(controller.get()).setIsTaskRoot(false)
                controller.create()
                val activity = controller.get()
                assertFalse("Expected launch to stay open for intent=$intent", activity.isFinishing)
                assertEquals(1, auth.state.subscriptionCount.value)
                assertTrue(activity.findViewById<ViewGroup>(android.R.id.content).childCount > 0)
            } finally {
                controller.destroy()
            }
        }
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
            val initialSession = ViewModelProvider(activity)[SessionModel::class.java]
            val relaunch = launcherIntent()
            controller.newIntent(relaunch)
            assertFalse(activity.isFinishing)
            assertEquals(Intent.ACTION_MAIN, activity.intent.action)
            assertTrue(activity.intent.hasCategory(Intent.CATEGORY_LAUNCHER))
            assertSame(initialSession, ViewModelProvider(activity)[SessionModel::class.java])
            assertEquals(1, auth.state.subscriptionCount.value)
        } finally {
            controller.pause().stop().destroy()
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
}
