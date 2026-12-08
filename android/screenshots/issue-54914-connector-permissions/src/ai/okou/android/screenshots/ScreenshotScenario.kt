package ai.okou.android.screenshots

import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.ChatListApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.awaitChatList
import ai.okou.android.jsonResponse
import ai.okou.android.testAuthenticationState
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test
    fun reviewTwoConnectorsAndConfirmTheirPermissions() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val authentication = app.authentication as TestAuthentication
        val originalAuth = authentication.state.value
        val originalChats = app.chatService
        val originalConnectors = app.connectorService
        val originalPreferences = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val fixture = ChatListApiFixture()
        val items =
            """[{"connectorSlug":"github","permission":"repo:read"},{"connectorSlug":"slack","permission":"messages:read"}]"""
        val action =
            "/connectors/permissions/batch?items=${URLEncoder.encode(items, "UTF-8")}" +
                "&action=allow&expiresIn=24h&orgId=org-a&userId=user-a"
        fixture.historyReply =
            "I need permission to read the repository and its project channel.\n\n[Review permissions]($action)"
        val grants = ConcurrentHashMap(mapOf("slack" to "messages:read"))
        val writes = CopyOnWriteArrayList<String>()
        // The fake server's clock is behind the device. It returns only active grants.
        fun rules(slug: String): String {
            val permission = grants[slug]
            val values =
                if (permission == null) "[]"
                else
                    """[{"permission":"$permission","action":"allow","expiresAt":"2000-01-01T01:00:00Z"}]"""
            return """{"target":{"kind":"builtin","connectorSlug":"$slug"},"grants":$values}"""
        }
        fixture.commandResponse = { request ->
            val url = checkNotNull(request.requestUrl)
            when {
                url.encodedPath.startsWith("/api/connector-catalog/") &&
                    url.encodedPath.endsWith("/permissions") -> {
                    val slug = url.pathSegments[2]
                    val label = if (slug == "github") "GitHub" else "Slack"
                    val permission = if (slug == "github") "repo:read" else "messages:read"
                    val description =
                        if (slug == "github") "Read repository contents"
                        else "Read channel messages"
                    jsonResponse(
                        """{"permissions":{"connectorSlug":"$slug","label":"$label","icon":{"url":"https://example.test/icon.png","invertInDarkMode":false},"permissionCount":1,"permissions":[{"name":"$permission","description":"$description"}],"categories":null,"defaultPolicy":{"permissionDefault":"ask","unknownPolicy":"ask"}}}""",
                    )
                }
                url.encodedPath == "/api/connector-permissions" && request.method == "GET" ->
                    jsonResponse(rules(checkNotNull(url.queryParameter("connectorSlug"))))
                url.encodedPath == "/api/connector-permissions" && request.method == "PUT" -> {
                    val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
                    assertEquals("patch", body.getValue("mode").jsonPrimitive.content)
                    val slug =
                        body
                            .getValue("target")
                            .jsonObject
                            .getValue("connectorSlug")
                            .jsonPrimitive
                            .content
                    val edit = body.getValue("grants").jsonArray.single().jsonObject
                    assertEquals("24h", edit.getValue("expiresIn").jsonPrimitive.content)
                    writes += slug
                    grants[slug] = edit.getValue("permission").jsonPrimitive.content
                    jsonResponse(rules(slug))
                }
                else -> null
            }
        }
        app.chatService = fixture.service
        app.connectorService = fixture.service.connectors
        authentication.state.value = testAuthenticationState()
        val device = UiDevice.getInstance(instrumentation)
        val failures = mutableListOf<Throwable>()
        var activity: ActivityScenario<MainActivity>? = null
        try {
            activity = ActivityScenario.launch(MainActivity::class.java)
            fun text(value: String) =
                checkNotNull(
                    device.wait(Until.findObject(By.pkg(app.packageName).text(value)), 10_000),
                ) {
                    "Expected to see \"$value\" in the Android app"
                }
            device.awaitChatList(app)
            text("Personal chat").click()
            val review = text(app.getString(R.string.chat_connector_review))
            ScreenshotCapture.capture("connector-permission-request.png")
            review.click()
            text("GitHub")
            text("Slack")
            val allowed =
                By.pkg(app.packageName)
                    .text(app.getString(R.string.chat_connector_currently_allowed))
            text(app.getString(R.string.chat_connector_currently_allowed))
            grants.remove("slack")
            text(app.getString(R.string.chat_connector_allow)).click()
            check(device.wait(Until.gone(allowed), 10_000))
            assertEquals(emptyList<String>(), writes.toList())
            text(app.getString(R.string.chat_connector_duration_day))
            ScreenshotCapture.capture("connector-permission-review.png")
            text(app.getString(R.string.chat_connector_allow)).click()
            text(app.getString(R.string.chat_connector_saved))
            assertEquals(listOf("github", "slack"), writes.toList())
            assertEquals(mapOf("github" to "repo:read", "slack" to "messages:read"), grants.toMap())
            ScreenshotCapture.capture("connector-permission-saved.png")
        } catch (failure: Throwable) {
            failures += failure
        } finally {
            for (cleanup in
                listOf<() -> Unit>(
                    { activity?.close() },
                    fixture::close,
                    cache::restore,
                    { app.restoreApiPreferences(originalPreferences) },
                    { app.chatService = originalChats },
                    { app.connectorService = originalConnectors },
                    { authentication.state.value = originalAuth },
                )) {
                runCatching(cleanup).exceptionOrNull()?.let(failures::add)
            }
        }
        MultipleFailureException.assertEmpty(failures)
    }
}
