package ai.okou.android.screenshots

import ai.okou.android.ChatListApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.OkouTheme
import ai.okou.android.ScreenshotCapture
import ai.okou.android.ScreenshotNavigation
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.UserPreferencesLocale
import ai.okou.android.artifacts.ArtifactCatalogModel
import ai.okou.android.artifacts.ArtifactLinkControls
import ai.okou.android.artifacts.ArtifactLinkSource
import ai.okou.android.jsonResponse
import ai.okou.android.testPreferences
import android.app.LocaleManager
import android.os.LocaleList
import android.view.WindowInsets
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.takeScreenshot
import androidx.test.core.graphics.writeToTestStorage
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.UiDevice
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.MockResponse
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as TestOkouApplication
    private val device = UiDevice.getInstance(instrumentation)
    private val nav = ScreenshotNavigation(instrumentation)
    private val id = "10000000-1000-4000-8000-000000000003"

    private fun text(s: String) = By.pkg(app.packageName).text(s)

    private val scroll
        get() = By.pkg(app.packageName).scrollable(true)

    private fun capture(file: String) {
        device.waitForIdle()
        ScreenshotCapture.capture(file)
    }

    private fun panel(
        scope: String,
        role: String,
        dark: Boolean = false,
        site: Boolean = false,
        chinese: Boolean = false,
        inspect: () -> Unit,
    ) {
        ChatListApiFixture().use { api ->
            val address =
                if (site) "https://fixture.okou.app/" else "https://app.okou.ai/artifacts/launch.md"
            val kind = if (site) "hosted-site" else "file"
            val shared = if (scope == "private") "null" else "\"$address\""
            val restricted = AtomicBoolean()
            api.commandResponse = { request ->
                when (request.requestUrl?.encodedPath) {
                    "/api/org" ->
                        jsonResponse(
                            """{"id":"${api.identity.workspaceId}","name":"Launch team"}""",
                        )
                    "/api/host/sites/fixture/url" ->
                        jsonResponse(
                            """{"siteId":"$id","publicSlug":"fixture","url":"$address","isActive":true}""",
                        )
                    "/api/artifacts/$id/visibility" -> {
                        if (request.method == "PATCH") {
                            check(restricted.compareAndSet(false, true))
                            MockResponse().setResponseCode(429).setHeader("Retry-After", "0")
                        } else {
                            val current = if (restricted.get()) "private" else scope
                            val link = if (restricted.get()) "null" else shared
                            jsonResponse(
                                """{"artifactId":"$id","kind":"$kind","visibility":"$current","audienceRole":"$role","ownerUrl":"$address","shareUrl":$link,"shortUrl":$link,"organization":{"id":"${api.identity.workspaceId}","name":"Launch team"}}""",
                            )
                        }
                    }
                    else -> null
                }
            }
            val source =
                if (site) ArtifactLinkSource.Website(address.toHttpUrl(), id, artifactId = id)
                else ArtifactLinkSource.File(id)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                try {
                    var contentBottom = 0
                    scenario.onActivity { activity ->
                        val metrics = activity.windowManager.currentWindowMetrics
                        val insets = metrics.windowInsets.getInsets(WindowInsets.Type.systemBars())
                        contentBottom = metrics.bounds.bottom - insets.bottom
                        val model =
                            ViewModelProvider(
                                activity,
                                viewModelFactory {
                                    initializer {
                                        ArtifactCatalogModel(
                                            api.service.artifacts,
                                            sessionFailure = {},
                                        )
                                    }
                                },
                            )[ArtifactCatalogModel::class.java]
                        activity.setContent {
                            OkouTheme(dark = dark) {
                                Surface(Modifier.fillMaxSize()) {
                                    ArtifactLinkControls(
                                        id,
                                        source,
                                        if (site) "Product launch site"
                                        else if (chinese) "发布清单" else "Release checklist",
                                        model,
                                        {},
                                    ) { actions ->
                                        val link = checkNotNull(actions)
                                        LaunchedEffect(Unit) { link.refresh() }
                                        LaunchedEffect(link.state.usable) {
                                            if (link.state.usable != null) {
                                                if (site) link.share() else link.manage()
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    nav.await(
                        text(
                            if (site) "Share link" else if (chinese) "管理访问" else "Manage access",
                        ),
                    )
                    if (!site) {
                        // The heading appears before the sheet clears the navigation bar.
                        nav.await(text(if (chinese) "保存" else "Save")) {
                            it.visibleBounds.bottom <= contentBottom
                        }
                        device.waitForIdle()
                    }
                    inspect()
                } catch (e: Throwable) {
                    runCatching { takeScreenshot().writeToTestStorage("failure.png") }
                        .onFailure(e::addSuppressed)
                    runCatching {
                            TestStorage().openOutputFile("hierarchy.xml").use {
                                device.dumpWindowHierarchy(it)
                            }
                        }
                        .onFailure(e::addSuppressed)
                    throw e
                }
            }
        }
    }

    @Test
    fun audiences() {
        val size =
            Regex("Override size: (\\d+x\\d+)")
                .find(device.executeShellCommand("wm size"))
                ?.groupValues
                ?.get(1)
        val density =
            Regex("Override density: (\\d+)")
                .find(device.executeShellCommand("wm density"))
                ?.groupValues
                ?.get(1)
        val font = device.executeShellCommand("settings get system font_scale").trim()
        val locales = checkNotNull(app.getSystemService(LocaleManager::class.java))
        val previousLocales = locales.applicationLocales
        val previousPreferences = app.initialPreferences
        val saved = app.snapshotApiPreferences()
        val failures = mutableListOf<Throwable>()
        fun restore(action: () -> Unit) {
            runCatching(action).onFailure { failures.add(it) }
        }
        fun narrow(scale: Float) {
            device.executeShellCommand("wm size 800x2000")
            device.executeShellCommand("wm density 400")
            device.executeShellCommand("settings put system font_scale $scale")
            check(
                device.wait(
                    object : Condition<UiDevice, Boolean> {
                        override fun apply(value: UiDevice) =
                            app.resources.configuration.let {
                                it.fontScale == scale && it.screenWidthDp == 320
                            }
                    },
                    10000,
                ) == true,
            )
        }
        try {
            panel("private", "viewer") {
                nav.await(text("Current access · Invited people"))
                nav.await(text("Invited people"))
                capture("invited.png")
            }
            panel("organization", "editor") {
                nav.await(
                    text(
                        "Current access · Workspace members and invited people · Launch team · Workspace role · Editor",
                    ),
                )
                nav.reveal(scroll, text("Editor"))
                capture("workspace.png")
            }
            panel("public", "viewer", dark = true) {
                nav.await(text("Invited people"))
                capture("public-viewer.png")
                nav.reveal(scroll, text("Viewer"))
                val editor = nav.reveal(scroll, text("Editor"))
                val row =
                    generateSequence(editor) { it.parent }.first { it.isClickable && it.isEnabled }
                check(row.visibleBounds.height() >= 48 * app.resources.displayMetrics.density)
                row.click()
                nav.await(text("Save")) {
                    it.isEnabled && (it.isClickable || it.parent?.isEnabled == true)
                }
                capture("public.png")
                val save =
                    generateSequence(nav.await(text("Save"))) { it.parent }
                        .first { it.isClickable && it.isEnabled }
                check(save.visibleBounds.height() >= 48 * app.resources.displayMetrics.density)
                save.click()
                nav.await(text("Access changed. Review the current settings."))
                nav.await(text("Current access · Invited people"))
                capture("restricted-on-retry.png")
            }
            panel("public", "editor", dark = true, site = true) {
                nav.await(text("Current access · Anyone with the link · Link role · Editor"))
                nav.await(text("https://fixture.okou.app/"))
                capture("site-dark.png")
            }
            narrow(1f)
            panel("private", "viewer") {
                nav.await(text("Invited people"))
                capture("narrow.png")
            }
            narrow(2f)
            panel("organization", "viewer") {
                nav.await(text("Workspace members and invited people"))
                nav.await(text("Save"))
                capture("workspace-large.png")
                nav.scrollToEnd(scroll)
                nav.await(text("Editor"))
                nav.await(text("Save"))
                capture("roles-large.png")
            }
            narrow(1f)
            app.restoreApiPreferences(emptyMap())
            app.initialPreferences = testPreferences().copy(locale = UserPreferencesLocale.ZH_HANS)
            locales.applicationLocales = LocaleList.forLanguageTags("zh-Hans")
            check(
                device.wait(
                    object : Condition<UiDevice, Boolean> {
                        override fun apply(value: UiDevice) =
                            app.resources.configuration.locales[0].language == "zh"
                    },
                    10000,
                ) == true,
            )
            panel("public", "viewer", chinese = true) {
                val option = nav.await(text("受邀人员"))
                val row =
                    generateSequence(option) { it.parent }.first { it.isClickable && it.isEnabled }
                check(row.visibleBounds.height() >= 48 * app.resources.displayMetrics.density)
                row.click()
                nav.await(text("保存")) {
                    it.isEnabled && (it.isClickable || it.parent?.isEnabled == true)
                }
                nav.await(text("仅你和受邀人员可以打开此链接。受邀的编辑者将恢复编辑权限。"))
                capture("invited-zh.png")
            }
        } catch (e: Throwable) {
            failures.add(e)
        } finally {
            restore {
                device.executeShellCommand(
                    if (font.toFloatOrNull() == null) "settings delete system font_scale"
                    else "settings put system font_scale $font",
                )
            }
            restore { device.executeShellCommand("wm size ${size ?: "reset"}") }
            restore { device.executeShellCommand("wm density ${density ?: "reset"}") }
            restore { app.initialPreferences = previousPreferences }
            restore { app.restoreApiPreferences(saved) }
            restore { locales.applicationLocales = previousLocales }
        }
        MultipleFailureException.assertEmpty(failures)
    }
}
