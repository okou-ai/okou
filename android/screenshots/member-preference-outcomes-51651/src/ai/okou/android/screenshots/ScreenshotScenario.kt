package ai.okou.android.screenshots

import ai.okou.android.ChatListApiFixture
import ai.okou.android.DefaultModelApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.UserPreferencesLocale
import ai.okou.android.api.generated.UserPreferencesTheme
import ai.okou.android.auth.NativeAccount
import ai.okou.android.awaitChatList
import ai.okou.android.openChatListSettings
import ai.okou.android.testAuthenticationState
import ai.okou.android.testPreferences
import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.os.LocaleList
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.takeScreenshot
import androidx.test.core.graphics.writeToTestStorage
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as TestOkouApplication
    private val device = UiDevice.getInstance(instrumentation)

    @Test
    fun cloudBrowserReturnsToTheConfirmedValueWhenTheResponseIsLost() {
        val writes = AtomicInteger()
        settings(prepare = {
            app.preferenceWrite = { request, save ->
                check(request.cloudBrowserEnabledByDefault == true)
                writes.incrementAndGet()
                check(save().cloudBrowserEnabledByDefault)
                throw ApiFailure.Http(503, null, null, 10)
            }
        }) { context ->
            val row = By.pkg(app.packageName).checkable(true).checked(false).enabled(true)
                .hasDescendant(label(context, R.string.settings_cloud_browser))
            findScrolled(row).click()
            val failure = label(context, R.string.settings_preferences_save_rolled_back)
            await(failure)
            await(row)
            check(writes.get() == 1 && device.findObjects(failure).size == 1)
            capture("01-cloud-browser-rollback.png")
        }
    }

    @Test
    fun appearanceRemainsAppliedWhenTheResponseIsLost() {
        val writes = AtomicInteger()
        settings(prepare = {
            app.preferenceWrite = { request, _ ->
                check(request.colorTheme?.name == "BERRY_BLUSH")
                writes.incrementAndGet()
                throw ApiFailure.Http(503, null, null, 10)
            }
        }) { context ->
            openSetting(context, R.string.preference_color_theme)
            val berry = label(context, R.string.palette_berry_blush)
            val choice = By.pkg(app.packageName).checkable(true).checked(false)
                .hasDescendant(berry)
            await(choice).click()
            val failure = label(context, R.string.settings_appearance_sync_failed)
            await(failure)
            await(By.pkg(app.packageName).clickable(true).checkable(false)
                .hasDescendant(label(context, R.string.preference_color_theme))
                .hasDescendant(berry))
            check(writes.get() == 1 && device.findObjects(failure).size == 1)
            capture("02-appearance-kept-locally.png")
        }
    }

    @Test
    fun acknowledgedTimezoneRemainsSelectedWhileMorningBriefScheduleNeedsRepair() {
        val writes = AtomicInteger()
        settings(prepare = {
            app.preferenceWrite = { request, save ->
                check(request.timezone == "Asia/Tokyo")
                val confirmed = save()
                if (writes.incrementAndGet() == 1)
                    throw ApiFailure.Http(409, "CONFLICT", null, null)
                confirmed
            }
        }) { context ->
            openSetting(context, R.string.settings_timezone)
            val tokyo = By.pkg(app.packageName).textContains("东京")
            val option = By.pkg(app.packageName).checkable(true).checked(false).hasDescendant(tokyo)
            findScrolled(option).click()
            val failure = label(context, R.string.settings_timezone_schedule_update_failed)
            findScrolled(failure)
            await(By.pkg(app.packageName).clickable(true).checkable(false)
                .hasDescendant(label(context, R.string.settings_timezone)).hasDescendant(tokyo))
            check(writes.get() == 1)
            check(!device.hasObject(label(context, R.string.retry)))
            capture("03-timezone-schedule-repair.png")

            openSetting(context, R.string.settings_timezone)
            val selected = By.pkg(app.packageName).checkable(true).checked(true).hasDescendant(tokyo)
            await(selected).click()
            val completed = object : Condition<UiDevice, Boolean> {
                override fun apply(device: UiDevice) = writes.get() == 2
            }
            check(device.wait(completed, 5_000))
            check(device.wait(Until.gone(failure), 5_000))
            check(writes.get() == 2)
            check(!device.hasObject(label(context, R.string.retry)))
            await(tokyo)
            capture("04-timezone-repair-complete.png")
        }
    }

    private fun settings(
        prepare: (ChatListApiFixture) -> Unit,
        block: (Context) -> Unit,
    ) {
        val languageTag = "zh-Hans"
        val locale = UserPreferencesLocale.ZH_HANS
        val auth = app.authentication as TestAuthentication
        val initialSession = auth.state.value
        val initialAccount = auth.account.value
        val initialChat = app.chatService
        val initialWrite = app.preferenceWrite
        val initialRecovery = app.recoveryService
        val initialPreferences = app.initialPreferences
        val initialStored = app.snapshotApiPreferences()
        val localeManager = checkNotNull(app.getSystemService(LocaleManager::class.java))
        val initialLocales = localeManager.applicationLocales
        val locales = LocaleList.forLanguageTags(languageTag)
        val context =
            app.createConfigurationContext(Configuration(app.resources.configuration).apply { setLocales(locales) })
        ChatListApiFixture().use { api ->
            DefaultModelApiFixture(api)
            try {
                app.chatService = api.service
                app.recoveryService = api.service
                prepare(api)
                app.initialPreferences =
                    testPreferences().copy(
                        locale = locale,
                        theme = UserPreferencesTheme.LIGHT,
                        timezone = "Asia/Shanghai",
                        cloudBrowserEnabledByDefault = false,
                    )
                val user = "member-preference-${UUID.randomUUID()}"
                auth.account.value = NativeAccount(user, "account@example.com")
                auth.state.value = testAuthenticationState(user = user)
                localeManager.applicationLocales = locales
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    try {
                        device.awaitChatList(context)
                        val configurationApplied = object : Condition<UiDevice, Boolean> {
                            override fun apply(unused: UiDevice): Boolean {
                                var applied = false
                                scenario.onActivity { activity ->
                                    val config = activity.resources.configuration
                                    applied = config.locales[0].language == locales[0].language
                                    if (applied) {
                                        println(
                                            "Capture device: API ${android.os.Build.VERSION.SDK_INT}, density ${config.densityDpi}, font scale ${config.fontScale}, locale ${config.locales[0].toLanguageTag()}, UI mode ${config.uiMode}",
                                        )
                                    }
                                }
                                return applied
                            }
                        }
                        check(device.wait(configurationApplied, 12_000))
                        device.openChatListSettings(context)
                        block(context)
                    } catch (failure: Throwable) {
                        try {
                            takeScreenshot().writeToTestStorage("member-preference-diagnostic.png")
                        } catch (diagnosis: Throwable) {
                            failure.addSuppressed(diagnosis)
                        }
                        throw failure
                    }
                }
            } finally {
                app.preferenceWrite = initialWrite
                app.initialPreferences = initialPreferences
                app.restoreApiPreferences(initialStored)
                app.chatService = initialChat
                app.recoveryService = initialRecovery
                auth.state.value = initialSession
                auth.account.value = initialAccount
                localeManager.applicationLocales = initialLocales
            }
        }
    }

    private fun label(context: Context, resource: Int) = By.pkg(app.packageName).text(context.getString(resource))

    private fun openSetting(context: Context, resource: Int) {
        val setting = By.pkg(app.packageName).clickable(true).checkable(false).enabled(true)
            .hasDescendant(label(context, resource))
        findScrolled(setting).click()
    }

    private fun findScrolled(target: BySelector): UiObject2 {
        if (!device.hasObject(target)) {
            val scroll = await(By.pkg(app.packageName).scrollable(true))
            val visible = object : Condition<UiObject2, Boolean> {
                override fun apply(unused: UiObject2) = device.hasObject(target)
            }
            if (scroll.scrollUntil(Direction.DOWN, visible) != true) {
                scroll.scrollUntil(Direction.UP, visible)
            }
        }
        return await(target)
    }

    private fun await(selector: BySelector): UiObject2 =
        checkNotNull(device.wait(Until.findObject(selector), 12_000)) { "Expected $selector" }

    private fun capture(name: String) {
        device.waitForIdle()
        ScreenshotCapture.capture(name)
    }
}
