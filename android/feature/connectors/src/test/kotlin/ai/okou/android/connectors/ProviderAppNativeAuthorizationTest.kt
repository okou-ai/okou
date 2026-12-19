package ai.okou.android.connectors

import ai.okou.android.CONNECTOR_AUTHORIZATION_URL
import ai.okou.android.CONNECTOR_DROPBOX_ACCOUNT
import ai.okou.android.CONNECTOR_DROPBOX_AUTH_CODE
import ai.okou.android.CONNECTOR_DROPBOX_CLIENT_ID
import ai.okou.android.CONNECTOR_DROPBOX_CODE_CHALLENGE
import ai.okou.android.CONNECTOR_DROPBOX_SCOPE
import ai.okou.android.CONNECTOR_DROPBOX_STATE
import ai.okou.android.CONNECTOR_FALLBACK_OAUTH_ATTEMPT
import ai.okou.android.CONNECTOR_OAUTH_ATTEMPT
import ai.okou.android.CONNECTOR_STRAVA_ACCOUNT
import ai.okou.android.CONNECTOR_STRAVA_MOBILE_URL
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.OkouTheme
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import androidx.core.net.toUri
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.job
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

// Official Dropbox production certificate (O=Dropbox, CN=Tom Meyer) from
// DbxOfficialAppConnector.DROPBOX_APP_SIGNATURES[0].
private const val DROPBOX_PRODUCTION_CERT_HEX =
    "308202223082018b02044bd207bd300d06092a864886f70d01010405003058310b3" +
        "009060355040613025553310b300906035504081302434131163014060355040713" +
        "0d53616e204672616e636973636f3110300e060355040a130744726f70626f78311" +
        "2301006035504031309546f6d204d65796572301e170d3130303432333230343930" +
        "315a170d3430303431353230343930315a3058310b3009060355040613025553310" +
        "b3009060355040813024341311630140603550407130d53616e204672616e636973" +
        "636f3110300e060355040a130744726f70626f783112301006035504031309546f6" +
        "d204d6579657230819f300d06092a864886f70d010101050003818d003081890281" +
        "8100ac1595d0ab278a9577f0ca5a14144f96eccde75f5616f36172c562fab0e98c4" +
        "8ad7d64f1091c6cc11ce084a4313d522f899378d312e112a748827545146a779def" +
        "a7c31d8c00c2ed73135802f6952f59798579859e0214d4e9c0554b53b26032a4d2d" +
        "fc2f62540d776df2ea70e2a6152945fb53fef5bac5344251595b729d48102030100" +
        "01300d06092a864886f70d01010405000381810055c425d94d036153203dc0bbeb3" +
        "516f94563b102fff39c3d4ed91278db24fc4424a244c2e59f03bbfea59404512b8b" +
        "f74662f2a32e37eafa2ac904c31f99cfc21c9ff375c977c432d3b6ec22776f28767" +
        "d0f292144884538c3d5669b568e4254e4ed75d9054f75229ac9d4ccd0b7c3c74a34" +
        "f07b7657083b2aa76225c0c56ffc"

// Android Debug certificate from DbxOfficialAppConnector.DROPBOX_APP_SIGNATURES[1] —
// must NEVER be trusted in production.
private const val DROPBOX_DEBUG_CERT_HEX =
    "308201e53082014ea00302010202044e17e115300d06092a864886f70d010105050" +
        "03037310b30090603550406130255533110300e060355040a1307416e64726f6964" +
        "311630140603550403130d416e64726f6964204465627567301e170d31313037303" +
        "93035303331375a170d3431303730313035303331375a3037310b30090603550406" +
        "130255533110300e060355040a1307416e64726f6964311630140603550403130d4" +
        "16e64726f696420446562756730819f300d06092a864886f70d010101050003818d" +
        "003081890281810096759fe5abea6a0757039b92adc68d672efa84732c3f959408e" +
        "12efa264545c61f23141026a6d01eceeeaa13ec7087087e5894a3363da8bf5c69ed" +
        "93657a6890738a80998e4ca22dc94848f30e2d0e1890000ae2cddf543b20c0c3828" +
        "deca6c7944b5ecd21a9d18c988b2b3e54517dafbc34b48e801bb1321e0fa49e4d57" +
        "5d7f0203010001300d06092a864886f70d0101050500038181002b6d4b65bcfa6ec" +
        "7bac97ae6d878064d47b3f9f8da654995b8ef4c385bc4fbfbb7a987f60783ef0348" +
        "760c0708acd4b7e63f0235c35a4fbcd5ec41b3b4cb295feaa7d5c27fa562a02562b" +
        "7e1f4776b85147be3e295714986c4a9a07183f48ea09ae4d3ea31b88d0016c65b93" +
        "526b9c45f2967c3d28dee1aff5a5b29b9c2c8639"

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class ProviderAppNativeAuthorizerTest {
    private val callbackClassName = "ai.okou.android.ConnectorAuthorizationCallbackActivity"

    private fun configuredAuthorizer(
        dropboxAppKey: String? = CONNECTOR_DROPBOX_CLIENT_ID,
        callbackClass: String? = callbackClassName,
    ) = AndroidProviderAppNativeAuthorizer(dropboxAppKey, callbackClass)

    @Test
    fun stravaAvailabilityAndLaunchIntentRequireStravaPackageAndNonBrowserFlag() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = controller.get()
            val authorizer = configuredAuthorizer(dropboxAppKey = null, callbackClass = null)
            assertFalse(authorizer.isAvailable(activity, "strava"))

            registerStravaHandler(activity)
            assertTrue(authorizer.isAvailable(activity, "strava"))
            assertFalse(authorizer.isAvailable(activity, "tiktok"))

            val url = CONNECTOR_STRAVA_MOBILE_URL.toHttpUrl()
            assertTrue(authorizer.launchStrava(activity, url))
            val started = checkNotNull(shadowOf(activity).nextStartedActivity)
            assertEquals(Intent.ACTION_VIEW, started.action)
            assertEquals(STRAVA_PACKAGE_NAME, started.`package`)
            assertEquals(CONNECTOR_STRAVA_MOBILE_URL, started.dataString)
            assertTrue((started.flags and Intent.FLAG_ACTIVITY_REQUIRE_NON_BROWSER) != 0)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun stravaLaunchRejectsNonMobileOrUntrustedAuthorizationUrls() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = controller.get()
            val authorizer = configuredAuthorizer()
            registerStravaHandler(activity)
            val rejectedUrls =
                listOf(
                    "https://www.strava.com/oauth/authorize?response_type=code&state=s",
                    "https://evil.example/oauth/mobile/authorize?response_type=code&state=s",
                    "https://www.strava.com/oauth/mobile/authorize?response_type=token&state=s",
                    "https://www.strava.com/oauth/mobile/authorize?response_type=code",
                )
            for (raw in rejectedUrls) {
                assertFalse(
                    "Expected rejection for $raw",
                    authorizer.launchStrava(activity, raw.toHttpUrl()),
                )
            }
            assertNull(shadowOf(activity).nextStartedActivity)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun dropboxAvailableRequiresConfiguredSchemeProductionCertificateAndSingleActivity() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = controller.get()
            val configured = configuredAuthorizer()
            val unconfigured = configuredAuthorizer(dropboxAppKey = "")
            assertFalse(configured.isAvailable(activity, "dropbox"))

            installDropboxApp(activity, arrayOf(Signature(DROPBOX_PRODUCTION_CERT_HEX)))
            // Missing db-<key> manifest filter on callback activity must stay unavailable.
            assertFalse(configured.isAvailable(activity, "dropbox"))

            registerDropboxCallbackHandler(activity, CONNECTOR_DROPBOX_CLIENT_ID)
            assertTrue(configured.isAvailable(activity, "dropbox"))
            assertFalse(unconfigured.isAvailable(activity, "dropbox"))
            assertFalse(
                configuredAuthorizer(dropboxAppKey = "different-key")
                    .isAvailable(activity, "dropbox"),
            )
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun dropboxRejectsDebugSpoofedMultiSignerAndDuplicateActivityApps() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = controller.get()
            val authorizer = configuredAuthorizer()
            registerDropboxCallbackHandler(activity, CONNECTOR_DROPBOX_CLIENT_ID)

            // Reject Dropbox SDK's Android Debug certificate.
            installDropboxApp(activity, arrayOf(Signature(DROPBOX_DEBUG_CERT_HEX)))
            assertFalse(authorizer.isAvailable(activity, "dropbox"))

            // Reject arbitrary spoofed certificate.
            installDropboxApp(activity, arrayOf(Signature("1234")))
            assertFalse(authorizer.isAvailable(activity, "dropbox"))

            // Reject multi-signer APK even if one signer matches production.
            installDropboxApp(
                activity,
                arrayOf(Signature(DROPBOX_PRODUCTION_CERT_HEX), Signature("1234")),
            )
            assertFalse(authorizer.isAvailable(activity, "dropbox"))

            // Reject duplicate AUTHENTICATE_V2 activities.
            installDropboxApp(
                activity,
                arrayOf(Signature(DROPBOX_PRODUCTION_CERT_HEX)),
                extraActivityName = "com.dropbox.android.DuplicateConnectActivity",
            )
            assertFalse(authorizer.isAvailable(activity, "dropbox"))
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun dropboxLaunchIntentPopulatesOfficialAuthenticateV2PkceExtrasAndRejectsMismatchedKey() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = controller.get()
            val authorizer = configuredAuthorizer()
            registerDropboxCallbackHandler(activity, CONNECTOR_DROPBOX_CLIENT_ID)
            installDropboxApp(activity, arrayOf(Signature(DROPBOX_PRODUCTION_CERT_HEX)))
            val request =
                ConnectorAuthorization.DropboxNative(
                    methodId = "oauth",
                    attemptId = CONNECTOR_OAUTH_ATTEMPT,
                    clientId = CONNECTOR_DROPBOX_CLIENT_ID,
                    state = CONNECTOR_DROPBOX_STATE,
                    codeChallenge = CONNECTOR_DROPBOX_CODE_CHALLENGE,
                    scope = CONNECTOR_DROPBOX_SCOPE,
                )

            assertFalse(
                authorizer.launchDropbox(activity, request.copy(clientId = "other-env-key")),
            )
            assertNull(shadowOf(activity).nextStartedActivity)

            assertTrue(authorizer.launchDropbox(activity, request))
            val started = checkNotNull(shadowOf(activity).nextStartedActivity)
            assertEquals(DROPBOX_ACTION_AUTHENTICATE_V2, started.action)
            assertEquals(DROPBOX_PACKAGE_NAME, started.`package`)
            assertEquals(
                CONNECTOR_DROPBOX_CLIENT_ID,
                started.getStringExtra(DROPBOX_EXTRA_CONSUMER_KEY),
            )
            assertEquals("", started.getStringExtra(DROPBOX_EXTRA_CONSUMER_SIG))
            assertEquals(
                activity.packageName,
                started.getStringExtra(DROPBOX_EXTRA_CALLING_PACKAGE),
            )
            assertEquals(
                callbackClassName,
                started.getStringExtra(DROPBOX_EXTRA_CALLING_CLASS),
            )
            assertEquals(
                "oauth2code:$CONNECTOR_DROPBOX_CODE_CHALLENGE:S256:offline:$CONNECTOR_DROPBOX_SCOPE",
                started.getStringExtra(DROPBOX_EXTRA_AUTH_STATE),
            )
            assertEquals(
                "code_challenge=$CONNECTOR_DROPBOX_CODE_CHALLENGE&code_challenge_method=S256" +
                    "&token_access_type=offline&response_type=code&scope=$CONNECTOR_DROPBOX_SCOPE",
                started.getStringExtra(DROPBOX_EXTRA_AUTH_QUERY_PARAMS),
            )
            assertEquals(
                DROPBOX_SDK_JAVA_VERSION,
                started.getStringExtra(DROPBOX_EXTRA_DROPBOX_SDK_JAVA_VERSION),
            )
            assertEquals(
                activity.applicationInfo.targetSdkVersion,
                started.getIntExtra(DROPBOX_EXTRA_TARGET_SDK_VERSION, -1),
            )
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun dropboxReturnParserAcceptsPkceCodeAndRejectsImplicitTokensWrongSchemeAndInvalidIntents() {
        val expectedScheme = checkNotNull(dropboxCallbackScheme(CONNECTOR_DROPBOX_CLIENT_ID))
        val expectedState =
            buildDropboxPkceAuthState(CONNECTOR_DROPBOX_CODE_CHALLENGE, CONNECTOR_DROPBOX_SCOPE)
        val valid =
            Intent(Intent.ACTION_VIEW, "$expectedScheme://1/connect".toUri()).apply {
                putExtra(DROPBOX_EXTRA_ACCESS_TOKEN, DROPBOX_PKCE_CODE_MARKER)
                putExtra(DROPBOX_EXTRA_ACCESS_SECRET, "  $CONNECTOR_DROPBOX_AUTH_CODE  ")
                putExtra(DROPBOX_EXTRA_UID, "123456")
                putExtra(DROPBOX_EXTRA_AUTH_STATE, expectedState)
            }
        assertEquals(
            DropboxAuthorizationReturn(expectedState, CONNECTOR_DROPBOX_AUTH_CODE),
            extractDropboxAuthorizationReturn(valid, expectedScheme),
        )

        val rejected =
            listOf(
                // Wrong URI scheme must be rejected.
                Intent(valid).setData("https://app.okou.ai/native/connector-authorization".toUri()),
                Intent(valid).setData("db-other-key://1/connect".toUri()),
                // Legacy implicit access token must never be accepted.
                Intent(Intent.ACTION_VIEW, "$expectedScheme://1/connect".toUri()).apply {
                    putExtra(DROPBOX_EXTRA_ACCESS_TOKEN, "oauth2:")
                    putExtra(DROPBOX_EXTRA_ACCESS_SECRET, "legacy-access-token")
                    putExtra(DROPBOX_EXTRA_UID, "123456")
                    putExtra(DROPBOX_EXTRA_AUTH_STATE, expectedState)
                },
                // Launched from Recents history must be ignored.
                Intent(valid).addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY),
                // Missing UID.
                Intent(Intent.ACTION_VIEW, "$expectedScheme://1/connect".toUri()).apply {
                    putExtra(DROPBOX_EXTRA_ACCESS_TOKEN, DROPBOX_PKCE_CODE_MARKER)
                    putExtra(DROPBOX_EXTRA_ACCESS_SECRET, CONNECTOR_DROPBOX_AUTH_CODE)
                    putExtra(DROPBOX_EXTRA_AUTH_STATE, expectedState)
                },
                // Blank code.
                Intent(Intent.ACTION_VIEW, "$expectedScheme://1/connect".toUri()).apply {
                    putExtra(DROPBOX_EXTRA_ACCESS_TOKEN, DROPBOX_PKCE_CODE_MARKER)
                    putExtra(DROPBOX_EXTRA_ACCESS_SECRET, "   ")
                    putExtra(DROPBOX_EXTRA_UID, "123456")
                    putExtra(DROPBOX_EXTRA_AUTH_STATE, expectedState)
                },
                // Missing auth state.
                Intent(Intent.ACTION_VIEW, "$expectedScheme://1/connect".toUri()).apply {
                    putExtra(DROPBOX_EXTRA_ACCESS_TOKEN, DROPBOX_PKCE_CODE_MARKER)
                    putExtra(DROPBOX_EXTRA_ACCESS_SECRET, CONNECTOR_DROPBOX_AUTH_CODE)
                    putExtra(DROPBOX_EXTRA_UID, "123456")
                },
            )
        for (intent in rejected) {
            assertNull(extractDropboxAuthorizationReturn(intent, expectedScheme))
        }
    }

    @Test
    fun clearDropboxAuthorizationExtrasStripsAllDropboxExtras() {
        val intent =
            Intent().apply {
                putExtra(DROPBOX_EXTRA_ACCESS_TOKEN, DROPBOX_PKCE_CODE_MARKER)
                putExtra(DROPBOX_EXTRA_ACCESS_SECRET, CONNECTOR_DROPBOX_AUTH_CODE)
                putExtra(DROPBOX_EXTRA_UID, "123456")
                putExtra(DROPBOX_EXTRA_AUTH_STATE, "oauth2code:test")
                putExtra(DROPBOX_EXTRA_REFRESH_TOKEN, "refresh")
                putExtra(DROPBOX_EXTRA_EXPIRES_AT, 123L)
                putExtra(DROPBOX_EXTRA_SCOPE, "files.metadata.read")
                putExtra(DROPBOX_EXTRA_CONSUMER_KEY, CONNECTOR_DROPBOX_CLIENT_ID)
                putExtra("unrelated", "keep")
            }

        clearDropboxAuthorizationExtras(intent)

        assertFalse(intent.hasExtra(DROPBOX_EXTRA_ACCESS_TOKEN))
        assertFalse(intent.hasExtra(DROPBOX_EXTRA_ACCESS_SECRET))
        assertFalse(intent.hasExtra(DROPBOX_EXTRA_UID))
        assertFalse(intent.hasExtra(DROPBOX_EXTRA_AUTH_STATE))
        assertFalse(intent.hasExtra(DROPBOX_EXTRA_REFRESH_TOKEN))
        assertFalse(intent.hasExtra(DROPBOX_EXTRA_EXPIRES_AT))
        assertFalse(intent.hasExtra(DROPBOX_EXTRA_SCOPE))
        assertFalse(intent.hasExtra(DROPBOX_EXTRA_CONSUMER_KEY))
        assertEquals("keep", intent.getStringExtra("unrelated"))
    }

    private fun registerStravaHandler(context: Context) {
        val pm = shadowOf(context.packageManager)
        val component = ComponentName(STRAVA_PACKAGE_NAME, "$STRAVA_PACKAGE_NAME.OAuthActivity")
        pm.addOrUpdateActivity(
            ActivityInfo().apply {
                packageName = component.packageName
                name = component.className
                exported = true
                applicationInfo = ApplicationInfo().apply { packageName = STRAVA_PACKAGE_NAME }
            },
        )
        pm.addIntentFilterForActivity(
            component,
            IntentFilter(Intent.ACTION_VIEW).apply {
                addCategory(Intent.CATEGORY_DEFAULT)
                addCategory(Intent.CATEGORY_BROWSABLE)
                addDataScheme("https")
                addDataAuthority("www.strava.com", null)
                addDataPath("/oauth/mobile/authorize", android.os.PatternMatcher.PATTERN_LITERAL)
            },
        )
    }

    private fun registerDropboxCallbackHandler(context: Context, appKey: String) {
        val pm = shadowOf(context.packageManager)
        val component = ComponentName(context.packageName, callbackClassName)
        pm.addOrUpdateActivity(
            ActivityInfo().apply {
                packageName = component.packageName
                name = component.className
                exported = true
                applicationInfo = context.applicationInfo
            },
        )
        pm.addIntentFilterForActivity(
            component,
            IntentFilter(Intent.ACTION_VIEW).apply {
                addCategory(Intent.CATEGORY_DEFAULT)
                addCategory(Intent.CATEGORY_BROWSABLE)
                addDataScheme("db-$appKey")
            },
        )
    }

    private fun installDropboxApp(
        context: Context,
        signatures: Array<Signature>,
        extraActivityName: String? = null,
    ) {
        val pm = shadowOf(context.packageManager)
        pm.removePackage(DROPBOX_PACKAGE_NAME)
        val mainActivity =
            ActivityInfo().apply {
                packageName = DROPBOX_PACKAGE_NAME
                name = "$DROPBOX_PACKAGE_NAME.activity.ConnectActivity"
                exported = true
                applicationInfo = ApplicationInfo().apply { packageName = DROPBOX_PACKAGE_NAME }
            }
        val extraActivity = extraActivityName?.let { className ->
            ActivityInfo().apply {
                packageName = DROPBOX_PACKAGE_NAME
                name = className
                exported = true
                applicationInfo = ApplicationInfo().apply { packageName = DROPBOX_PACKAGE_NAME }
            }
        }
        val pkgInfo =
            PackageInfo().apply {
                packageName = DROPBOX_PACKAGE_NAME
                applicationInfo = ApplicationInfo().apply { packageName = DROPBOX_PACKAGE_NAME }
                signingInfo = SigningInfo().apply { shadowOf(this).setSignatures(signatures) }
            }
        pm.installPackage(pkgInfo)
        pm.addOrUpdateActivity(mainActivity)
        if (extraActivity != null) {
            pm.addOrUpdateActivity(extraActivity)
        }
        val filter =
            IntentFilter(DROPBOX_ACTION_AUTHENTICATE_V2).apply {
                addCategory(Intent.CATEGORY_DEFAULT)
            }
        pm.addIntentFilterForActivity(
            ComponentName(DROPBOX_PACKAGE_NAME, mainActivity.name),
            filter,
        )
        if (extraActivity != null) {
            pm.addIntentFilterForActivity(
                ComponentName(DROPBOX_PACKAGE_NAME, extraActivity.name),
                filter,
            )
        }
    }
}

internal class ProviderAppNativeModelTest : ConnectorModelTestFixture() {
    @Test
    fun stravaNativeLaunchAndAppLinkReturnConfirmAddAndReconnect() =
        withModel(
            "strava",
            configure = { it.enableAndroidProviderAppNative = true },
            includeProviderAppExamples = true,
        ) { fixture, model ->
            model.startAuthorization(null, "oauth", emptyMap())
            val pending = model.await {
                it.action?.busy == false &&
                    it.action.authorization is ConnectorAuthorization.StravaNative
            }
            val step = pending.action?.authorization as ConnectorAuthorization.StravaNative
            assertEquals("oauth", step.methodId)
            assertEquals(CONNECTOR_OAUTH_ATTEMPT, step.attemptId)
            assertEquals(CONNECTOR_STRAVA_MOBILE_URL, step.url.toString())
            assertEquals(listOf("strava" to "android"), fixture.oauthStartNativeAuthorizations)

            model.openStravaNative(step.attemptId) { url ->
                assertEquals(CONNECTOR_STRAVA_MOBILE_URL, url.toString())
                true
            }
            model.await { it.action?.browserOpened == true }

            fixture.authorizeStrava()
            assertTrue(model.onNativeAuthorizationReturn(step.attemptId))
            val authorized = model.awaitAuthorized()
            assertEquals(CONNECTOR_STRAVA_ACCOUNT, authorized.action?.target?.connectionId)
            assertEquals(
                ConnectorAccountStatus.Connected,
                authorized.account("strava", CONNECTOR_STRAVA_ACCOUNT).status,
            )

            // Reconnect the existing Strava account through the same native flow.
            model.dismissAction()
            fixture.seedStravaReconnectAccount()
            model.startAuthorization(CONNECTOR_STRAVA_ACCOUNT, "oauth", emptyMap())
            val reconnectStep =
                model
                    .await {
                        it.action?.busy == false &&
                            it.action.authorization is ConnectorAuthorization.StravaNative
                    }
                    .action
                    ?.authorization as ConnectorAuthorization.StravaNative
            model.openStravaNative(reconnectStep.attemptId) { true }
            model.await { it.action?.browserOpened == true }
            fixture.authorizeStrava()
            assertTrue(model.onNativeAuthorizationReturn(reconnectStep.attemptId))
            val reconnected = model.awaitAuthorized()
            assertEquals(CONNECTOR_STRAVA_ACCOUNT, reconnected.action?.target?.connectionId)
        }

    @Test
    fun stravaLaunchFailureFallsBackToFreshBrowserAttemptWithoutReverifyingAgain() {
        val reverifyCalls = AtomicInteger()
        withModel(
            "strava",
            configure = {
                it.enableAndroidProviderAppNative = true
                it.onReverify = { reverifyCalls.incrementAndGet() }
            },
            includeProviderAppExamples = true,
        ) { fixture, model ->
            model.startAuthorization(null, "oauth", emptyMap())
            val step =
                model
                    .await {
                        it.action?.busy == false &&
                            it.action.authorization is ConnectorAuthorization.StravaNative
                    }
                    .action
                    ?.authorization as ConnectorAuthorization.StravaNative
            assertEquals(1, reverifyCalls.get())

            model.openStravaNative(step.attemptId) { false }
            val fallback = model.await {
                it.action?.busy == false &&
                    it.action.authorization is ConnectorAuthorization.Browser &&
                    !it.action.browserOpened
            }
            val browserStep = fallback.action?.authorization as ConnectorAuthorization.Browser
            assertEquals(CONNECTOR_FALLBACK_OAUTH_ATTEMPT, browserStep.attemptId)
            assertEquals(CONNECTOR_AUTHORIZATION_URL, browserStep.url.toString())
            assertEquals(1, reverifyCalls.get())
            assertEquals(
                listOf("strava" to "android", "strava" to null),
                fixture.oauthStartNativeAuthorizations.toList(),
            )
        }
    }

    @Test
    fun dropboxNativeAuthorizationExchangesCodeAndConfirmsAddAndReconnect() =
        withModel(
            "dropbox",
            configure = { it.enableAndroidProviderAppNative = true },
            includeProviderAppExamples = true,
        ) { fixture, model ->
            model.startAuthorization(
                null,
                "oauth",
                emptyMap(),
                nativeAppClientId = CONNECTOR_DROPBOX_CLIENT_ID,
            )
            val step =
                model
                    .await {
                        it.action?.busy == false &&
                            it.action.authorization is ConnectorAuthorization.DropboxNative
                    }
                    .action
                    ?.authorization as ConnectorAuthorization.DropboxNative
            assertEquals(CONNECTOR_DROPBOX_CLIENT_ID, step.clientId)
            assertEquals(CONNECTOR_DROPBOX_STATE, step.state)
            assertEquals(CONNECTOR_DROPBOX_CODE_CHALLENGE, step.codeChallenge)
            assertEquals(CONNECTOR_DROPBOX_SCOPE, step.scope)

            model.launchDropboxNative(step.attemptId) { true }
            model.await { it.action?.nativeLaunched == true }

            // Simulate Dropbox covering MainActivity then delivering code via callback activity
            // before onResume.
            model.pause()
            assertTrue(
                model.completeDropboxNativeAuthorization(
                    step.expectedAuthState,
                    CONNECTOR_DROPBOX_AUTH_CODE,
                ),
            )
            model.resume()
            val authorized = model.awaitAuthorized()
            assertEquals(CONNECTOR_DROPBOX_ACCOUNT, authorized.action?.target?.connectionId)
            assertEquals(1, fixture.dropboxCallbackRequests.size)
            val callback = fixture.dropboxCallbackRequests.single()
            assertEquals("json", callback["responseMode"])
            assertEquals(CONNECTOR_DROPBOX_STATE, callback["state"])
            assertEquals(CONNECTOR_DROPBOX_AUTH_CODE, callback["code"])

            // Reconnect existing Dropbox account.
            model.dismissAction()
            fixture.seedDropboxReconnectAccount()
            model.startAuthorization(
                CONNECTOR_DROPBOX_ACCOUNT,
                "oauth",
                emptyMap(),
                nativeAppClientId = CONNECTOR_DROPBOX_CLIENT_ID,
            )
            val reconnectStep =
                model
                    .await {
                        it.action?.busy == false &&
                            it.action.authorization is ConnectorAuthorization.DropboxNative
                    }
                    .action
                    ?.authorization as ConnectorAuthorization.DropboxNative
            model.launchDropboxNative(reconnectStep.attemptId) { true }
            model.await { it.action?.nativeLaunched == true }
            assertTrue(
                model.completeDropboxNativeAuthorization(
                    reconnectStep.expectedAuthState,
                    CONNECTOR_DROPBOX_AUTH_CODE,
                ),
            )
            val reconnected = model.awaitAuthorized()
            assertEquals(CONNECTOR_DROPBOX_ACCOUNT, reconnected.action?.target?.connectionId)
            assertEquals(2, fixture.dropboxCallbackRequests.size)
        }

    @Test
    fun dropboxMismatchedAuthStateIsIgnoredWithoutCallingCallback() =
        withModel(
            "dropbox",
            configure = { it.enableAndroidProviderAppNative = true },
            includeProviderAppExamples = true,
        ) { fixture, model ->
            model.startAuthorization(
                null,
                "oauth",
                emptyMap(),
                nativeAppClientId = CONNECTOR_DROPBOX_CLIENT_ID,
            )
            val step =
                model
                    .await {
                        it.action?.busy == false &&
                            it.action.authorization is ConnectorAuthorization.DropboxNative
                    }
                    .action
                    ?.authorization as ConnectorAuthorization.DropboxNative
            model.launchDropboxNative(step.attemptId) { true }
            model.await { it.action?.nativeLaunched == true }

            assertFalse(
                model.completeDropboxNativeAuthorization(
                    "oauth2code:wrong-challenge:S256:offline",
                    CONNECTOR_DROPBOX_AUTH_CODE,
                ),
            )
            assertEquals(0, fixture.dropboxCallbackRequests.size)
            assertTrue(
                model.uiState.value.action?.authorization is ConnectorAuthorization.DropboxNative,
            )
        }

    @Test
    fun dropboxPauseThenResumeWithoutCodeCancelsCleanlyWithoutBrowser() =
        withModel(
            "dropbox",
            configure = { it.enableAndroidProviderAppNative = true },
            includeProviderAppExamples = true,
        ) { fixture, model ->
            model.startAuthorization(
                null,
                "oauth",
                emptyMap(),
                nativeAppClientId = CONNECTOR_DROPBOX_CLIENT_ID,
            )
            val step =
                model
                    .await {
                        it.action?.busy == false &&
                            it.action.authorization is ConnectorAuthorization.DropboxNative
                    }
                    .action
                    ?.authorization as ConnectorAuthorization.DropboxNative
            model.launchDropboxNative(step.attemptId) { true }
            model.await { it.action?.nativeLaunched == true }

            // User backed out of Dropbox without authorizing -> pause then resume resets to idle.
            model.pauseAndResume()
            val idle = model.await { it.action == null }
            assertTrue(idle.canChangeAccounts)
            assertEquals(0, fixture.dropboxCallbackRequests.size)
            assertEquals(0, fixture.oauthCompletionRequests.get())
            assertEquals(1, fixture.oauthStartRequests.get())
        }

    @Test
    fun dropboxStrayResumeBeforePauseKeepsAuthorizationPending() =
        withModel(
            "dropbox",
            configure = { it.enableAndroidProviderAppNative = true },
            includeProviderAppExamples = true,
        ) { fixture, model ->
            model.startAuthorization(
                null,
                "oauth",
                emptyMap(),
                nativeAppClientId = CONNECTOR_DROPBOX_CLIENT_ID,
            )
            val step =
                model
                    .await {
                        it.action?.busy == false &&
                            it.action.authorization is ConnectorAuthorization.DropboxNative
                    }
                    .action
                    ?.authorization as ConnectorAuthorization.DropboxNative
            model.launchDropboxNative(step.attemptId) { true }
            model.await { it.action?.nativeLaunched == true }

            // A duplicate resume before Dropbox pauses MainActivity must not cancel the launch.
            model.resume()
            assertTrue(
                model.uiState.value.action?.authorization is ConnectorAuthorization.DropboxNative,
            )
            assertTrue(model.uiState.value.action?.nativeLaunched == true)
            assertEquals(0, fixture.oauthCompletionRequests.get())
        }

    @Test
    fun dropboxLaunchFailureFallsBackToFreshBrowserAttemptWithoutReverifyingAgain() {
        val reverifyCalls = AtomicInteger()
        withModel(
            "dropbox",
            configure = {
                it.enableAndroidProviderAppNative = true
                it.onReverify = { reverifyCalls.incrementAndGet() }
            },
            includeProviderAppExamples = true,
        ) { fixture, model ->
            model.startAuthorization(
                null,
                "oauth",
                emptyMap(),
                nativeAppClientId = CONNECTOR_DROPBOX_CLIENT_ID,
            )
            val step =
                model
                    .await {
                        it.action?.busy == false &&
                            it.action.authorization is ConnectorAuthorization.DropboxNative
                    }
                    .action
                    ?.authorization as ConnectorAuthorization.DropboxNative
            assertEquals(1, reverifyCalls.get())

            model.launchDropboxNative(step.attemptId) { false }
            val fallback = model.await {
                it.action?.busy == false &&
                    it.action.authorization is ConnectorAuthorization.Browser &&
                    !it.action.browserOpened &&
                    !it.action.nativeLaunched
            }
            val browserStep = fallback.action?.authorization as ConnectorAuthorization.Browser
            assertEquals(CONNECTOR_FALLBACK_OAUTH_ATTEMPT, browserStep.attemptId)
            assertEquals(CONNECTOR_AUTHORIZATION_URL, browserStep.url.toString())
            assertEquals(1, reverifyCalls.get())
            assertEquals(
                listOf("dropbox" to "android", "dropbox" to null),
                fixture.oauthStartNativeAuthorizations.toList(),
            )
            assertEquals(0, fixture.dropboxCallbackRequests.size)
        }
    }

    @Test
    fun dropboxUncertainCallbackRecoversViaNativeCodeVerificationReceipt() =
        withModel(
            "dropbox",
            configure = {
                it.enableAndroidProviderAppNative = true
                it.loseFirstDropboxCallbackReply = true
            },
            includeProviderAppExamples = true,
        ) { fixture, model ->
            model.startAuthorization(
                null,
                "oauth",
                emptyMap(),
                nativeAppClientId = CONNECTOR_DROPBOX_CLIENT_ID,
            )
            val step =
                model
                    .await {
                        it.action?.busy == false &&
                            it.action.authorization is ConnectorAuthorization.DropboxNative
                    }
                    .action
                    ?.authorization as ConnectorAuthorization.DropboxNative
            model.launchDropboxNative(step.attemptId) { true }
            model.await { it.action?.nativeLaunched == true }

            assertTrue(
                model.completeDropboxNativeAuthorization(
                    step.expectedAuthState,
                    CONNECTOR_DROPBOX_AUTH_CODE,
                ),
            )
            val verifying = model.await {
                it.action?.busy == false &&
                    it.action.authorization is ConnectorAuthorization.NativeCodeVerification &&
                    it.action.problem == ConnectorProblem.VerificationPending
            }
            assertEquals(
                step.attemptId,
                (verifying.action?.authorization as ConnectorAuthorization.NativeCodeVerification)
                    .attemptId,
            )

            model.checkAuthorization()
            val authorized = model.awaitAuthorized()
            assertEquals(CONNECTOR_DROPBOX_ACCOUNT, authorized.action?.target?.connectionId)
            assertEquals(1, fixture.dropboxCallbackRequests.size)
            assertTrue(fixture.oauthCompletionRequests.get() >= 1)
        }

    @Test
    fun dropboxDefinitiveCallbackErrorClearsStepToRetryableFailedState() =
        withModel(
            "dropbox",
            configure = {
                it.enableAndroidProviderAppNative = true
                it.dropboxCallbackErrorMessage = "Dropbox authorization was rejected."
            },
            includeProviderAppExamples = true,
        ) { fixture, model ->
            model.startAuthorization(
                null,
                "oauth",
                emptyMap(),
                nativeAppClientId = CONNECTOR_DROPBOX_CLIENT_ID,
            )
            val step =
                model
                    .await {
                        it.action?.busy == false &&
                            it.action.authorization is ConnectorAuthorization.DropboxNative
                    }
                    .action
                    ?.authorization as ConnectorAuthorization.DropboxNative
            model.launchDropboxNative(step.attemptId) { true }
            model.await { it.action?.nativeLaunched == true }

            assertTrue(
                model.completeDropboxNativeAuthorization(
                    step.expectedAuthState,
                    CONNECTOR_DROPBOX_AUTH_CODE,
                ),
            )
            val failed = model.awaitProblem(ConnectorProblem.Failed)
            assertNull(failed.action?.authorization)
            assertFalse(requireNotNull(failed.action).nativeLaunched)
            assertTrue(failed.canChangeAccounts)
            assertEquals(0, fixture.oauthCompletionRequests.get())
        }

    @Test
    fun unavailableOrUnconfiguredDropboxStartsBrowserDirectlyWithoutNativeNegotiation() =
        withModel(
            "dropbox",
            configure = { it.enableAndroidProviderAppNative = true },
            includeProviderAppExamples = true,
        ) { fixture, model ->
            model.startAuthorization(null, "oauth", emptyMap(), allowNativeApp = false)
            val browserStep =
                model
                    .await {
                        it.action?.busy == false &&
                            it.action.authorization is ConnectorAuthorization.Browser
                    }
                    .action
                    ?.authorization as ConnectorAuthorization.Browser
            assertEquals(CONNECTOR_FALLBACK_OAUTH_ATTEMPT, browserStep.attemptId)
            assertEquals(CONNECTOR_AUTHORIZATION_URL, browserStep.url.toString())
            assertEquals(listOf("dropbox" to null), fixture.oauthStartNativeAuthorizations.toList())

            // Without a configured build-time Dropbox app key, Android omits native negotiation.
            model.dismissAction()
            model.startAuthorization(null, "oauth", emptyMap(), allowNativeApp = true)
            val unconfiguredStep =
                model
                    .await {
                        it.action?.busy == false &&
                            it.action.authorization is ConnectorAuthorization.Browser
                    }
                    .action
                    ?.authorization as ConnectorAuthorization.Browser
            assertEquals(CONNECTOR_FALLBACK_OAUTH_ATTEMPT, unconfiguredStep.attemptId)
            assertEquals(
                listOf("dropbox" to null, "dropbox" to null),
                fixture.oauthStartNativeAuthorizations.toList(),
            )
        }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h892dp")
internal class ProviderAppNativeSheetTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun stravaSheetAutoLaunchesProviderAppAndCompletesOnAppLinkReturn() {
        val launchedUrl = AtomicReference<HttpUrl?>()
        runSheetScenario(
            slug = "strava",
            authorizer =
                FakeProviderAppNativeAuthorizer(
                    availableSlugs = setOf("strava"),
                    onLaunchStrava = { url ->
                        launchedUrl.set(url)
                        true
                    },
                ),
        ) { fixture, model ->
            val inActions = hasAnyAncestor(hasTestTag("connector-authorization-actions"))
            compose
                .onNode(hasText("Continue to provider") and hasClickAction() and inActions)
                .assertIsEnabled()
                .performClick()

            awaitCondition("strava native launch") {
                val action = model.uiState.value.action
                action?.authorization is ConnectorAuthorization.StravaNative && action.browserOpened
            }
            assertEquals(CONNECTOR_STRAVA_MOBILE_URL, launchedUrl.get()?.toString())

            fixture.authorizeStrava()
            compose.runOnUiThread {
                assertTrue(model.onNativeAuthorizationReturn(CONNECTOR_OAUTH_ATTEMPT))
            }
            awaitCondition("strava authorization to complete") {
                model.uiState.value.action?.result == ConnectorResult.Authorized
            }
            assertEquals(CONNECTOR_STRAVA_ACCOUNT, model.uiState.value.action?.target?.connectionId)
        }
    }

    @Test
    fun stravaSheetFallsBackToBrowserWhenProviderAppLaunchFails() {
        val launchCalls = AtomicInteger()
        runSheetScenario(
            slug = "strava",
            authorizer =
                FakeProviderAppNativeAuthorizer(
                    availableSlugs = setOf("strava"),
                    onLaunchStrava = {
                        launchCalls.incrementAndGet()
                        false
                    },
                ),
        ) { fixture, model ->
            val inActions = hasAnyAncestor(hasTestTag("connector-authorization-actions"))
            compose
                .onNode(hasText("Continue to provider") and hasClickAction() and inActions)
                .assertIsEnabled()
                .performClick()

            awaitCondition("strava fallback to open browser step") {
                val action = model.uiState.value.action
                action?.authorization is ConnectorAuthorization.Browser &&
                    (action.browserOpened || action.problem == ConnectorProblem.BrowserUnavailable)
            }
            val browserStep =
                model.uiState.value.action?.authorization as ConnectorAuthorization.Browser
            assertEquals(CONNECTOR_FALLBACK_OAUTH_ATTEMPT, browserStep.attemptId)
            assertEquals(1, launchCalls.get())
            assertEquals(
                listOf("strava" to "android", "strava" to null),
                fixture.oauthStartNativeAuthorizations.toList(),
            )
        }
    }

    @Test
    fun dropboxSheetAutoLaunchesProviderAppAndCompletesOnMatchingReturn() {
        val launchedRequest = AtomicReference<ConnectorAuthorization.DropboxNative?>()
        runSheetScenario(
            slug = "dropbox",
            authorizer =
                FakeProviderAppNativeAuthorizer(
                    availableSlugs = setOf("dropbox"),
                    dropboxAppKey = CONNECTOR_DROPBOX_CLIENT_ID,
                    onLaunchDropbox = { request ->
                        launchedRequest.set(request)
                        true
                    },
                ),
        ) { fixture, model ->
            val inActions = hasAnyAncestor(hasTestTag("connector-authorization-actions"))
            compose
                .onNode(hasText("Continue to provider") and hasClickAction() and inActions)
                .assertIsEnabled()
                .performClick()

            awaitCondition("dropbox native launch") {
                val action = model.uiState.value.action
                action?.authorization is ConnectorAuthorization.DropboxNative &&
                    action.nativeLaunched
            }
            val step = checkNotNull(launchedRequest.get())
            assertEquals(CONNECTOR_DROPBOX_CLIENT_ID, step.clientId)

            compose.runOnUiThread {
                assertTrue(
                    model.completeDropboxNativeAuthorization(
                        step.expectedAuthState,
                        CONNECTOR_DROPBOX_AUTH_CODE,
                    ),
                )
            }
            awaitCondition("dropbox authorization to complete") {
                model.uiState.value.action?.result == ConnectorResult.Authorized
            }
            assertEquals(1, fixture.dropboxCallbackRequests.size)
            assertEquals(
                CONNECTOR_DROPBOX_ACCOUNT,
                model.uiState.value.action?.target?.connectionId,
            )
        }
    }

    @Test
    fun dropboxSheetFallsBackToBrowserWhenProviderAppLaunchFails() {
        val launchCalls = AtomicInteger()
        runSheetScenario(
            slug = "dropbox",
            authorizer =
                FakeProviderAppNativeAuthorizer(
                    availableSlugs = setOf("dropbox"),
                    dropboxAppKey = CONNECTOR_DROPBOX_CLIENT_ID,
                    onLaunchDropbox = {
                        launchCalls.incrementAndGet()
                        false
                    },
                ),
        ) { fixture, model ->
            val inActions = hasAnyAncestor(hasTestTag("connector-authorization-actions"))
            compose
                .onNode(hasText("Continue to provider") and hasClickAction() and inActions)
                .assertIsEnabled()
                .performClick()

            awaitCondition("dropbox fallback to open browser step") {
                val action = model.uiState.value.action
                action?.authorization is ConnectorAuthorization.Browser &&
                    (action.browserOpened || action.problem == ConnectorProblem.BrowserUnavailable)
            }
            val browserStep =
                model.uiState.value.action?.authorization as ConnectorAuthorization.Browser
            assertEquals(CONNECTOR_FALLBACK_OAUTH_ATTEMPT, browserStep.attemptId)
            assertEquals(1, launchCalls.get())
            assertEquals(
                listOf("dropbox" to "android", "dropbox" to null),
                fixture.oauthStartNativeAuthorizations.toList(),
            )
            assertEquals(0, fixture.dropboxCallbackRequests.size)
        }
    }

    @Test
    fun unsupportedConnectorSkipsProviderAppAvailabilityChecks() {
        val availabilityChecks = AtomicInteger()
        runSheetScenario(
            slug = "slack",
            authorizer =
                FakeProviderAppNativeAuthorizer(
                    onCheckAvailable = {
                        availabilityChecks.incrementAndGet()
                        true
                    },
                ),
        ) { fixture, model ->
            val inActions = hasAnyAncestor(hasTestTag("connector-authorization-actions"))
            compose
                .onNode(hasText("Continue to provider") and hasClickAction() and inActions)
                .assertIsEnabled()
                .performClick()

            awaitCondition("browser step to open directly for slack") {
                val action = model.uiState.value.action
                action?.authorization is ConnectorAuthorization.Browser &&
                    (action.browserOpened || action.problem == ConnectorProblem.BrowserUnavailable)
            }
            assertEquals(0, availabilityChecks.get())
            assertEquals(listOf("slack" to null), fixture.oauthStartNativeAuthorizations.toList())
        }
    }

    private fun awaitCondition(description: String, predicate: () -> Boolean) {
        compose.waitUntil(description, 10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.runOnIdle(predicate)
        }
    }

    private fun runSheetScenario(
        slug: String,
        authorizer: ProviderAppNativeAuthorizer,
        exercise: (ConnectorApiFixture, ConnectorModel) -> Unit,
    ) {
        ConnectorApiFixture(includeProviderAppExamples = true).use { fixture ->
            fixture.enableAndroidProviderAppNative = true
            val store = ViewModelStore()
            val model = compose.runOnUiThread {
                ViewModelProvider.create(
                        store,
                        viewModelFactory {
                            initializer {
                                ConnectorModel(fixture.service, { true }) {
                                    throw AssertionError("Unexpected session failure", it)
                                }
                            }
                        },
                    )[ConnectorModel::class]
            }
            val modelJob = model.viewModelScope.coroutineContext.job
            try {
                compose.setContent {
                    OkouTheme(dark = false) {
                        CompositionLocalProvider(
                            LocalProviderAppNativeAuthorizer provides authorizer,
                        ) {
                            val state by model.uiState.collectAsState()
                            ConnectorAuthorizationSheet(
                                model = model,
                                service = state.detail.data?.entry?.name,
                                detail = state.detail,
                                account = null,
                                addingAccount = false,
                                canModify = state.canChangeAccounts,
                                action = state.action,
                                cancel = model::dismissAction,
                                readFeedback = remember { SnackbarHostState() },
                            )
                        }
                    }
                }
                compose.runOnIdle {
                    model.setOpen(true)
                    model.select(ConnectorTarget.Builtin(slug))
                }
                awaitCondition("$slug detail and accounts to load") {
                    val state = model.uiState.value
                    state.detail.data != null && state.accounts.data != null
                }
                exercise(fixture, model)
            } finally {
                try {
                    compose.activityRule.scenario.close()
                } finally {
                    compose.runOnUiThread { store.clear() }
                    compose.waitUntil("connector model cancellation to complete", 10_000) {
                        shadowOf(Looper.getMainLooper()).idle()
                        modelJob.isCompleted
                    }
                }
            }
        }
    }
}

private class FakeProviderAppNativeAuthorizer(
    private val availableSlugs: Set<String> = emptySet(),
    override val dropboxAppKey: String? = null,
    private val onCheckAvailable: ((String) -> Boolean)? = null,
    private val onLaunchStrava: (HttpUrl) -> Boolean = { false },
    private val onLaunchDropbox: (ConnectorAuthorization.DropboxNative) -> Boolean = { false },
) : ProviderAppNativeAuthorizer {
    override fun isAvailable(context: Context, slug: String): Boolean =
        onCheckAvailable?.invoke(slug) ?: (slug in availableSlugs)

    override fun launchStrava(context: Context, url: HttpUrl): Boolean = onLaunchStrava(url)

    override fun launchDropbox(
        context: Context,
        request: ConnectorAuthorization.DropboxNative,
    ): Boolean = onLaunchDropbox(request)
}
