package ai.okou.android

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.SignedTransferHttpException
import io.sentry.Breadcrumb
import io.sentry.SentryEvent
import io.sentry.SentryLevel
import io.sentry.android.core.SentryAndroid
import io.sentry.android.core.SentryAndroidOptions
import java.io.File

internal object CrashReporting {
    private const val MAX_BREADCRUMBS = 12
    private val lifecycleStates =
        mapOf(
            "app.lifecycle" to setOf("foreground", "background"),
            "ui.lifecycle" to
                setOf(
                    "created",
                    "started",
                    "resumed",
                    "paused",
                    "stopped",
                    "saveInstanceState",
                    "destroyed",
                ),
        )

    fun start(application: OkouApplication) {
        if (BuildConfig.SENTRY_DSN.isEmpty()) return

        SentryAndroid.init(application) { options ->
            options.dsn = BuildConfig.SENTRY_DSN
            val version = application.installedVersion
            options.release = "okou-android@${version.name}"
            options.dist = version.code.toString()
            options.environment = "production"
            configureDiagnostics(options, application.cacheDir) {
                application.mainLooper.isCurrentThread
            }
        }
    }

    fun configureDiagnostics(
        options: SentryAndroidOptions,
        cacheDir: File,
        isMainThread: () -> Boolean,
    ) {
        // Sentry resends cached envelopes without running beforeSend again.
        options.setCacheDirPath(cacheDir.resolve("sentry-redacted").absolutePath)
        options.dataCollection.setUserInfo(false)
        options.isEnableAutoSessionTracking = false
        options.isEnableScreenTracking = false
        // A zero sample rate still enables tracing and can inherit a parent sampling decision.
        options.tracesSampleRate = null
        options.isEnableAutoActivityLifecycleTracing = false
        options.isTombstoneEnabled = false
        options.isAttachScreenshot = false
        options.isAttachViewHierarchy = false
        options.isAttachAnrThreadDump = false
        options.isCollectAdditionalContext = false

        options.enableAllAutoBreadcrumbs(false)
        options.isEnableActivityLifecycleBreadcrumbs = true
        options.isEnableAppLifecycleBreadcrumbs = true
        options.isEnableAppComponentBreadcrumbs = true
        options.isEnableAnrWarningBreadcrumbs = true
        options.maxBreadcrumbs = MAX_BREADCRUMBS
        options.beforeBreadcrumb = { breadcrumb, _ -> sanitizeBreadcrumb(breadcrumb) }
        options.beforeSend = { event, _ -> sanitize(event, isMainThread()) }
    }

    private fun sanitize(event: SentryEvent, onMainThread: Boolean): SentryEvent {
        // Sentry Android also writes the installation ID into the device context.
        event.user = null
        event.contexts.device?.id = null
        event.request = null
        event.message = null
        // Nested and suppressed exceptions can include response snippets or signed URLs.
        event.exceptions?.forEach { it.value = null }
        val status = event.throwable?.httpStatus()
        if (status != null && status in 100..599)
            event.setTag("http.status_code", status.toString())

        event.contexts.trace?.setData("thread.name", null)
        event.threads?.forEach { thread -> thread.name = thread.isMain?.let(::threadRole) }
        // Only live uncaught exceptions run this callback on the failing thread.
        if (
            event.throwable != null &&
                event.unhandledException?.mechanism?.type == "UncaughtExceptionHandler"
        ) {
            event.setTag("crash.thread", threadRole(onMainThread))
        }

        // ANR reports can restore screen names and breadcrumbs from an earlier launch.
        event.contexts.app?.viewNames = null
        event.breadcrumbs =
            event.breadcrumbs?.mapNotNull(::sanitizeBreadcrumb)?.takeLast(MAX_BREADCRUMBS)
        return event
    }

    private fun Throwable.httpStatus(): Int? {
        var error: Throwable? = this
        val seen = mutableSetOf<Throwable>()
        while (error != null && seen.add(error)) {
            when (error) {
                is ApiFailure.Http -> return error.status
                is SignedTransferHttpException -> return error.status
            }
            error = error.cause
        }
        return null
    }

    private fun threadRole(main: Boolean) = if (main) "main" else "worker"

    // Rebuild each record so that screen names, warning descriptions and IDs never enter the scope.
    private fun sanitizeBreadcrumb(source: Breadcrumb): Breadcrumb? {
        val category = source.category ?: return null
        val states = lifecycleStates[category]
        if (states != null) {
            val state = source.getData("state") as? String ?: return null
            if (state !in states) return null
            return Breadcrumb(source.timestamp).apply {
                this.category = category
                type = "navigation"
                level = SentryLevel.INFO
                setData("state", state)
            }
        }
        return Breadcrumb(source.timestamp).apply {
            this.category = category
            type = "system"
            level = SentryLevel.WARNING
            when {
                category == "app.anr" -> message = "ANR warning"
                category == "device.event" && source.getData("action") == "LOW_MEMORY" -> {
                    message = "Low memory"
                    setData("action", "LOW_MEMORY")
                }
                else -> return null
            }
        }
    }
}
