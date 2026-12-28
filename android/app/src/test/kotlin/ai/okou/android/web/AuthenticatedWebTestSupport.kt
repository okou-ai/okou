package ai.okou.android.web

import ai.okou.android.BuildConfig
import ai.okou.android.MainActivityComposeFixture
import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouThemeMode
import ai.okou.android.TestOkouApplication
import android.content.Intent
import androidx.browser.customtabs.CustomTabsIntent
import okhttp3.HttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.robolectric.Shadows.shadowOf

internal fun TestOkouApplication.extractTestLaunchRequest(launched: Intent?) =
    AuthenticatedWebActivity.extractLaunchRequest(
        intent = launched,
        policy = authenticatedWebPolicy,
        expectedLaunchToken = authenticatedWebProfileStore.launchToken.value,
        expectedApiOrigin = BuildConfig.API_ORIGIN,
    )

internal fun MainActivityComposeFixture.assertAuthenticatedWebLaunched(
    expectedUrl: HttpUrl,
    expectedTitle: String,
) {
    val launched = checkNotNull(shadowOf(compose.activity).nextStartedActivity)
    assertEquals(AuthenticatedWebActivity::class.java.name, launched.component?.className)
    val app = compose.activity.application as TestOkouApplication
    val request = app.extractTestLaunchRequest(launched)
    val expected =
        AuthenticatedWebLaunchRequest(
            url = expectedUrl,
            title = expectedTitle,
            sessionScope =
                AuthenticatedWebSessionScope(
                    apiOrigin = BuildConfig.API_ORIGIN,
                    userId = "user-a",
                    sessionId = "session-a",
                    workspaceId = "org-a",
                    launchToken = app.authenticatedWebProfileStore.launchToken.value,
                ),
            themeMode = OkouThemeMode.SYSTEM,
            colorPalette = OkouColorPalette.DEFAULT,
        )
    assertEquals(expected, request)
}

internal fun MainActivityComposeFixture.assertCustomTabLaunched(expectedUrl: String) {
    val launched = checkNotNull(shadowOf(compose.activity).nextStartedActivity)
    assertEquals(Intent.ACTION_VIEW, launched.action)
    assertEquals(expectedUrl, launched.dataString)
    assertTrue(launched.hasExtra(CustomTabsIntent.EXTRA_SESSION))
}
