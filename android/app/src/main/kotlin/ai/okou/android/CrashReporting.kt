package ai.okou.android

import io.sentry.Breadcrumb
import io.sentry.SentryEvent
import io.sentry.SentryLevel
import io.sentry.android.core.SentryAndroid

internal object CrashReporting {
    private const val MAX_BREADCRUMBS = 12
    private val httpFailure =
        Regex("""(?:API request|Signed transfer) failed with HTTP ([1-5][0-9]{2})""")
    private val apiFailures =
        setOf(
            "An authenticated workspace session is required",
            "API transport failed",
            "Incompatible API response",
            "An Android app update is required",
        )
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
            options.dataCollection.setUserInfo(false)
            options.isEnableAutoSessionTracking = false
            options.maxBreadcrumbs = MAX_BREADCRUMBS
            options.isEnableActivityLifecycleBreadcrumbs = true
            options.isEnableAppLifecycleBreadcrumbs = true
            options.isEnableAppComponentBreadcrumbs = true
            options.isEnableSystemEventBreadcrumbs = false
            options.isEnableNetworkEventBreadcrumbs = false
            options.isEnableAutoActivityLifecycleTracing = false
            options.isTombstoneEnabled = false
            options.isAttachScreenshot = false
            options.isAttachViewHierarchy = false
            options.isAttachAnrThreadDump = false
            options.isCollectAdditionalContext = false
            options.tracesSampleRate = 0.0
            options.beforeBreadcrumb = { breadcrumb, _ -> sanitizeBreadcrumb(breadcrumb) }
            options.beforeSend = { event, _ ->
                sanitize(event, application.mainLooper.isCurrentThread)
            }
        }
    }

    fun sanitize(event: SentryEvent, onMainThread: Boolean): SentryEvent {
        // Sentry Android also writes the installation ID into the device context.
        event.user = null
        event.contexts.device?.id = null
        event.request = null
        event.message = null
        // Nested and suppressed exceptions can include response snippets or signed URLs.
        val statuses = mutableSetOf<String>()
        event.exceptions?.forEach { exception ->
            val value = exception.value ?: return@forEach
            val status = httpFailure.matchEntire(value)?.groupValues?.get(1)
            if (status != null) statuses.add(status)
            else if (value !in apiFailures) exception.value = null
        }
        event.setTag("http.status_code", statuses.singleOrNull())

        event.contexts.trace?.setData("thread.name", null)
        event.threads?.forEach { thread -> thread.name = thread.isMain?.let(::threadRole) }
        // Only live uncaught exceptions run this callback on the failing thread.
        if (
            event.throwable != null &&
                event.unhandledException?.mechanism?.type == "UncaughtExceptionHandler"
        ) {
            event.setTag("crash.thread", threadRole(onMainThread))
        }

        // Android can also restore breadcrumbs from disk when reporting a previous ANR.
        event.breadcrumbs =
            event.breadcrumbs?.mapNotNull(::sanitizeBreadcrumb)?.takeLast(MAX_BREADCRUMBS)
        return event
    }

    private fun threadRole(main: Boolean) = if (main) "main" else "worker"

    // Rebuild each record so that screen names, warning descriptions and IDs never enter the scope.
    fun sanitizeBreadcrumb(source: Breadcrumb): Breadcrumb? {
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
