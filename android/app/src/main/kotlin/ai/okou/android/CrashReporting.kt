package ai.okou.android

import io.sentry.SentryEvent
import io.sentry.android.core.SentryAndroid

internal object CrashReporting {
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
            options.isEnableActivityLifecycleBreadcrumbs = false
            options.isEnableAppLifecycleBreadcrumbs = false
            options.isEnableAppComponentBreadcrumbs = false
            options.isEnableSystemEventBreadcrumbs = false
            options.isEnableNetworkEventBreadcrumbs = false
            options.isEnableAutoActivityLifecycleTracing = false
            options.isTombstoneEnabled = false
            options.isAttachScreenshot = false
            options.isAttachViewHierarchy = false
            options.isAttachAnrThreadDump = false
            options.isCollectAdditionalContext = false
            options.tracesSampleRate = 0.0
            options.beforeBreadcrumb = { _, _ -> null }
            options.beforeSend = { event, _ -> sanitize(event) }
        }
    }

    fun sanitize(event: SentryEvent): SentryEvent {
        // Sentry Android also writes the installation ID into the device context.
        event.user = null
        event.contexts.device?.id = null
        event.request = null
        event.message = null
        // Exception values and thread names can contain response snippets or signed URLs.
        event.exceptions?.forEach { it.value = null }
        event.threads?.forEach { it.name = null }
        return event
    }
}
