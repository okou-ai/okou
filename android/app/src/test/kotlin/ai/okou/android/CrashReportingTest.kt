package ai.okou.android

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.SignedTransferHttpException
import io.sentry.Breadcrumb
import io.sentry.Hint
import io.sentry.SentryEvent
import io.sentry.SpanContext
import io.sentry.android.core.SentryAndroidOptions
import io.sentry.protocol.App
import io.sentry.protocol.Device
import io.sentry.protocol.Mechanism
import io.sentry.protocol.Message
import io.sentry.protocol.Request
import io.sentry.protocol.SentryException
import io.sentry.protocol.SentryThread
import io.sentry.protocol.User
import java.io.File
import java.io.StringWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CrashReportingTest {
    private val cacheDir = File("cache")

    @Test
    fun offlineReportsUseAStableDirectorySeparateFromTheLegacyQueue() {
        val directory = checkNotNull(diagnostics().cacheDirPath)
        assertEquals(cacheDir.absoluteFile, File(directory).parentFile)
        assertNotEquals(cacheDir.resolve("sentry").absolutePath, directory)
        assertEquals(directory, diagnostics().cacheDirPath)
    }

    @Test
    fun automaticCollectionIsLimitedToLifecycleAndWarningBreadcrumbs() {
        val options = diagnostics()
        assertFalse(options.isTracingEnabled)
        assertFalse(options.isEnableAutoSessionTracking)
        assertFalse(options.isEnableScreenTracking)
        assertFalse(options.isEnableUserInteractionBreadcrumbs)
        assertFalse(options.isEnableNetworkEventBreadcrumbs)
        assertFalse(options.isEnableSystemEventBreadcrumbs)
        assertTrue(options.isEnableActivityLifecycleBreadcrumbs)
        assertTrue(options.isEnableAppLifecycleBreadcrumbs)
        assertTrue(options.isEnableAppComponentBreadcrumbs)
        assertTrue(options.isEnableAnrWarningBreadcrumbs)
        assertEquals(12, options.maxBreadcrumbs)
    }

    @Test
    fun crashReportKeepsDeviceModelWithoutExposingInstallationId() {
        val installationId = "test-installation-id"
        val event = SentryEvent()
        event.user = User().apply { id = installationId }
        event.contexts.setDevice(
            Device().apply {
                id = installationId
                model = "Pixel 9"
            },
        )

        val report = report(event)
        assertTrue(report.contains("Pixel 9"))
        assertFalse(report.contains(installationId))
    }

    @Test
    fun wrappedApiFailureKeepsStatusWithoutExceptionOrRequestText() {
        val failure = ApiFailure.Http(403, "private-code", "private-text", null)
        val wrapper = ApiFailure.IncompatibleResponse(failure)
        val event = SentryEvent(wrapper)
        event.request = Request().apply { url = "https://example.org/private-signature" }
        event.message = Message().apply { formatted = "private-message" }
        event.exceptions =
            listOf(
                SentryException().apply { value = failure.message },
                SentryException().apply { value = wrapper.message },
                SentryException().apply {
                    type = "JsonDecodingException"
                    value = "JSON input: private-chat"
                },
            )

        val report = report(event)
        assertEquals("403", event.getTag("http.status_code"))
        assertTrue(report.contains("JsonDecodingException"))
        assertFalse(report.contains(checkNotNull(failure.message)))
        assertFalse(report.contains(checkNotNull(wrapper.message)))
        assertFalse(report.contains("private-"))
    }

    @Test
    fun signedTransferKeepsItsStatus() {
        val event = SentryEvent(SignedTransferHttpException(503, null))
        report(event)
        assertEquals("503", event.getTag("http.status_code"))
    }

    @Test
    fun exceptionTextCannotSupplyAnHttpStatus() {
        val text = checkNotNull(ApiFailure.Http(503, null, null, null).message)
        val event = SentryEvent(IllegalStateException(text))
        event.exceptions = listOf(SentryException().apply { value = text })
        assertFalse(report(event).contains(text))
        assertNull(event.getTag("http.status_code"))
    }

    @Test
    fun liveCrashWithoutThreadListKeepsRoleAndRemovesTraceName() {
        val event = SentryEvent(IllegalStateException())
        event.contexts.setTrace(
            SpanContext("test").apply { setData("thread.name", "private-worker") },
        )
        event.exceptions =
            listOf(
                SentryException().apply {
                    mechanism =
                        Mechanism().apply {
                            isHandled = false
                            type = "UncaughtExceptionHandler"
                        }
                },
            )
        val report = report(event, onMainThread = false)
        assertFalse(report.contains("private-worker"))
        assertEquals("worker", event.getTag("crash.thread"))
    }

    @Test
    fun restoredThreadsKeepTheirOwnRolesWithoutGuessingUnknownOnes() {
        val event = SentryEvent()
        event.contexts.setTrace(
            SpanContext("test").apply { setData("thread.name", "private-trace") },
        )
        event.threads =
            listOf(true, false, null).map { main ->
                SentryThread().apply {
                    name = "private-thread"
                    isMain = main
                }
            }
        val report = report(event)
        assertFalse(report.contains("private-"))
        assertEquals(listOf("main", "worker", null), event.threads?.map { it.name })
        assertNull(event.getTag("crash.thread"))
    }

    @Test
    fun restoredHistoryKeepsOnlyTheLatestTwelveTransitions() {
        val event = SentryEvent()
        event.contexts.setApp(
            App().apply {
                appVersion = "1.2.3"
                viewNames = listOf("private-screen")
            },
        )
        event.breadcrumbs =
            (0L..12L).map { time ->
                Breadcrumb(time).apply {
                    category = "app.lifecycle"
                    setData("state", if (time % 2 == 0L) "foreground" else "background")
                }
            }

        val report = report(event)
        assertTrue(report.contains("1.2.3"))
        assertFalse(report.contains("private-screen"))
        assertEquals((1L..12L).toList(), event.breadcrumbs?.map { it.timestamp.time })
    }

    @Test
    fun scopeAndRestoredBreadcrumbsKeepOnlyStatesAndFixedWarnings() {
        val resumed =
            Breadcrumb("private-title").apply {
                category = "ui.lifecycle"
                setData("state", "resumed")
                setData("screen", "private-screen")
            }
        val beforeBreadcrumb = checkNotNull(diagnostics().beforeBreadcrumb)
        val captured = checkNotNull(beforeBreadcrumb.execute(resumed, Hint()))
        assertNull(captured.message)
        assertNull(captured.getData("screen"))
        assertNull(beforeBreadcrumb.execute(Breadcrumb.info("private-log"), Hint()))

        val event = SentryEvent()
        event.breadcrumbs =
            listOf(
                captured,
                Breadcrumb().apply {
                    category = "app.lifecycle"
                    setData("state", "background")
                },
                Breadcrumb().apply {
                    category = "app.lifecycle"
                    setData("state", "private-state")
                },
                Breadcrumb().apply {
                    category = "device.event"
                    setData("action", "LOW_MEMORY")
                },
                Breadcrumb().apply {
                    category = "app.anr"
                    setData("description", "private-description")
                    setData("anr_id", "private-id")
                },
                Breadcrumb.http("https://example.org/private-url", "GET"),
            )

        val report = report(event)
        assertFalse(report.contains("private-"))
        assertTrue(report.contains("resumed"))
        assertTrue(report.contains("background"))
        assertTrue(report.contains("Low memory"))
        assertTrue(report.contains("ANR warning"))
        assertEquals(4, event.breadcrumbs?.size)
    }

    private fun diagnostics(onMainThread: Boolean = true) =
        SentryAndroidOptions().apply {
            setCacheDirPath(cacheDir.resolve("sentry").absolutePath)
            CrashReporting.configureDiagnostics(this, cacheDir) { onMainThread }
        }

    private fun report(event: SentryEvent, onMainThread: Boolean = true): String {
        val options = diagnostics(onMainThread)
        val sanitized = checkNotNull(options.beforeSend?.execute(event, Hint()))
        val output = StringWriter()
        options.serializer.serialize(sanitized, output)
        return output.toString()
    }
}
