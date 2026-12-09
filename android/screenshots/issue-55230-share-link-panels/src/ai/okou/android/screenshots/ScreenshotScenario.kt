package ai.okou.android.screenshots

import ai.okou.android.ArtifactApiFixture
import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.ChatListApiFixture
import ai.okou.android.ConversationShareApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.SHARE_ANSWER
import ai.okou.android.ScreenshotCapture
import ai.okou.android.ScreenshotNavigation
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.chat.conversationShareUrl
import ai.okou.android.jsonResponse
import ai.okou.android.testAuthenticationState
import android.content.res.Configuration
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import kotlin.math.roundToInt
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test fun lightPhone() = capturePanels(dark = false, largeText = false)

    @Test fun darkPhone() = capturePanels(dark = true, largeText = false)

    @Test fun lightLargeText() = capturePanels(dark = false, largeText = true)

    @Test fun darkLargeText() = capturePanels(dark = true, largeText = true)

    private fun capturePanels(dark: Boolean, largeText: Boolean) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val device = UiDevice.getInstance(instrumentation)
        val nav = ScreenshotNavigation(instrumentation)
        val auth = app.authentication as TestAuthentication
        val previousAuth = auth.state.value
        val previousChats = app.chatService
        val previousComposer = app.composerService
        val previousSearch = app.searchService
        val previousPreferences = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val previousSize =
            device.executeShellCommand("wm size").substringAfter("Override size: ", "reset").trim()
        val previousScale = device.executeShellCommand("settings get system font_scale").trim()
        val previousNight =
            device
                .executeShellCommand("cmd uimode night")
                .substringAfter(":")
                .trim()
                .substringBefore(' ')
        val density = app.resources.displayMetrics.density
        val dpi = app.resources.configuration.densityDpi
        val scale = if (largeText) 2f else 1f
        val night = if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        val prefix = (if (dark) "dark" else "light") + (if (largeText) "-large-text" else "-phone")

        fun text(label: String) = By.pkg(app.packageName).text(label)
        fun desc(label: String) = By.pkg(app.packageName).desc(label)
        fun actionTarget(node: UiObject2) =
            generateSequence(node) { it.parent }.firstOrNull { it.isClickable && it.isEnabled }
        fun click(node: UiObject2, requireFullRow: Boolean = false) {
            val target = checkNotNull(actionTarget(node))
            check(!requireFullRow || target.visibleBounds.height() >= (48 * density).toInt()) {
                "Expected a full touch target for ${node.text ?: node.contentDescription}"
            }
            target.click()
        }
        fun tap(selector: BySelector) = click(nav.await(selector) { actionTarget(it) != null })
        fun capture(stage: String) = ScreenshotCapture.capture("$prefix-$stage.png")
        val scroll = By.pkg(app.packageName).scrollable(true)
        val workspaceHint = text("Members of Workspace A can open this link.")
        val publicHint = text("Anyone with this link can open it.")
        fun revealInPanel(selector: BySelector): UiObject2 {
            val visible = nav.reveal(scroll, selector)
            if (!largeText) return visible
            val viewport =
                generateSequence(visible.parent) { it.parent }.firstOrNull { it.isScrollable }
                    ?: return visible
            if (visible.visibleBounds.bottom < viewport.visibleBounds.bottom) return visible
            viewport.scroll(Direction.DOWN, 0.35f)
            return nav.await(selector)
        }
        fun chooseScope(hint: BySelector) = click(revealInPanel(hint), requireFullRow = true)

        ChatListApiFixture().use { fixture ->
            val artifacts = ArtifactApiFixture(fixture).apply { install() }
            val artifactResponse = fixture.commandResponse
            val sharing = ConversationShareApiFixture(fixture)
            val conversationResponse = fixture.commandResponse
            val sharedAddress = "https://app.okou.ai/f/release-checklist-preview"
            var artifactScope = "organization"
            fixture.commandResponse = { request ->
                if (
                    request.requestUrl?.encodedPath ==
                        "/api/artifacts/${artifacts.checklist.id}/visibility"
                ) {
                    if (request.method == "PATCH") {
                        artifactScope =
                            Json.parseToJsonElement(request.body.readUtf8())
                                .jsonObject
                                .getValue("visibility")
                                .jsonPrimitive
                                .content
                    }
                    jsonResponse(
                        """{"artifactId":"${artifacts.checklist.id}","kind":"file","visibility":"$artifactScope","ownerUrl":"https://app.okou.ai/artifacts/release-checklist-preview","shareUrl":"$sharedAddress","shortUrl":"$sharedAddress","organization":{"id":"org-a","name":"Workspace A"}}""",
                    )
                } else conversationResponse(request) ?: artifactResponse(request)
            }
            try {
                if (largeText) {
                    device.executeShellCommand(
                        "wm size ${(320 * density).roundToInt()}x${(720 * density).roundToInt()}",
                    )
                }
                device.executeShellCommand("settings put system font_scale $scale")
                device.executeShellCommand("cmd uimode night ${if (dark) "yes" else "no"}")
                check(
                    device.wait(
                        object : Condition<UiDevice, Boolean> {
                            override fun apply(device: UiDevice): Boolean {
                                val config = app.resources.configuration
                                return config.fontScale == scale &&
                                    (!largeText || config.screenWidthDp == 320) &&
                                    config.uiMode and Configuration.UI_MODE_NIGHT_MASK == night &&
                                    config.densityDpi == dpi
                            }
                        },
                        10_000,
                    ),
                ) {
                    "Expected $prefix Android display configuration"
                }

                app.chatService = fixture.service
                app.composerService = fixture.service
                app.searchService = fixture.service
                auth.state.value = testAuthenticationState()
                ActivityScenario.launch(MainActivity::class.java).use {
                    try {
                        tap(text(artifacts.sourceTitle))
                        nav.await(text(SHARE_ANSWER))
                        tap(desc("Chat actions"))
                        tap(text("Share conversation"))
                        nav.await(text("Selected: 0"))
                        tap(text("Select all"))
                        nav.await(text("Selected: 2"))
                        tap(text("Preview"))
                        nav.await(text("Only you can open this link."))
                        nav.await(text("Create link")) { it.isEnabled }
                        capture("conversation-preview")

                        chooseScope(workspaceHint)
                        revealInPanel(publicHint)
                        if (largeText) {
                            capture("conversation-options")
                            nav.scrollToEnd(scroll)
                            nav.await(text(SHARE_ANSWER))
                            capture("conversation-messages")
                        }
                        tap(text("Create link"))
                        nav.await(text("Link created"))
                        nav.await(text("Current access · Workspace members · Workspace A"))
                        val created = sharing.creates.single()
                        val link = conversationShareUrl(checkNotNull(created.id)).toString()
                        nav.await(text(link))
                        check(sharing.visibilityReads.isEmpty())
                        capture("conversation-link")

                        if (largeText) {
                            nav.scrollToEnd(scroll)
                            nav.await(text("Manage access"))
                            capture("conversation-link-actions")
                        }
                        tap(text("Manage access"))
                        revealInPanel(workspaceHint)
                        capture("conversation-access")
                        chooseScope(publicHint)
                        tap(text("Save"))
                        nav.await(text("Current access · Anyone with the link"))
                        nav.await(text(link))
                        tap(text("Done"))
                        nav.await(By.pkg(app.packageName).textContains("Keep this draft"))
                        device.pressBack()

                        tap(desc(app.getString(R.string.chat_search_workspace)))
                        val artifactsEntry = text(app.getString(R.string.chat_search_artifacts))
                        if (
                            largeText &&
                                device.findObjects(artifactsEntry).none {
                                    !it.visibleBounds.isEmpty
                                }
                        ) {
                            nav.await(
                                    By.pkg(app.packageName)
                                        .scrollable(true)
                                        .hasDescendant(text("All")),
                                )
                                .scroll(Direction.RIGHT, 0.45f)
                        }
                        tap(artifactsEntry)
                        tap(text(artifacts.checklist.title))
                        tap(desc("More actions"))
                        tap(text("Share link"))
                        nav.await(text("Current access · Workspace members · Workspace A"))
                        revealInPanel(text(sharedAddress))
                        capture("artifact-link")
                        tap(desc("Back"))

                        tap(desc("More actions"))
                        tap(text("Manage access"))
                        revealInPanel(workspaceHint)
                        capture("artifact-access")
                        chooseScope(publicHint)
                        tap(text("Save"))
                        if (largeText) {
                            // Reopen the confirmed-link view while the scope group retains its scroll.
                            tap(desc("Back"))
                            tap(desc("More actions"))
                            tap(text("Share link"))
                        }
                        nav.await(text("Current access · Anyone with the link"))
                    } catch (failure: Throwable) {
                        runCatching { capture("failure") }.onFailure(failure::addSuppressed)
                        runCatching {
                                TestStorage()
                                    .openOutputFile("$prefix-failure.xml")
                                    .use(device::dumpWindowHierarchy)
                            }
                            .onFailure(failure::addSuppressed)
                        throw failure
                    }
                }
            } finally {
                auth.state.value = previousAuth
                app.chatService = previousChats
                app.composerService = previousComposer
                app.searchService = previousSearch
                app.restoreApiPreferences(previousPreferences)
                cache.restore()
                device.executeShellCommand("wm size $previousSize")
                if (previousScale.toFloatOrNull() == null) {
                    device.executeShellCommand("settings delete system font_scale")
                } else {
                    device.executeShellCommand("settings put system font_scale $previousScale")
                }
                device.executeShellCommand("cmd uimode night $previousNight")
            }
        }
    }
}
