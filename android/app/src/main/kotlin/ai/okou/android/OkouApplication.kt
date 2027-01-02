package ai.okou.android

import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.artifacts.ArtifactMediaCache
import ai.okou.android.artifacts.ArtifactMediaHost
import ai.okou.android.artifacts.GatedAnimatedImageDecoderFactory
import ai.okou.android.auth.Authentication
import ai.okou.android.auth.CanonicalWorkspaceSession
import ai.okou.android.auth.ClerkAuthentication
import ai.okou.android.auth.NativeAccountProfile
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.auth.WorkspaceSession
import ai.okou.android.auth.presentClerkReverification
import ai.okou.android.chat.ChatCacheStore
import ai.okou.android.chat.ComposerJournalStore
import ai.okou.android.chat.LocalResponseFeedbackService
import ai.okou.android.chat.PostHogResponseFeedback
import ai.okou.android.chat.ProjectExpansionStore
import ai.okou.android.chat.ResponseFeedbackService
import ai.okou.android.chat.RunControlOwners
import ai.okou.android.chat.SearchRecentChatsStore
import ai.okou.android.chat.TrustedPlatformUrls
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.entry.AndroidDynamicShortcutStore
import ai.okou.android.entry.AppEntryInbox
import ai.okou.android.entry.HomeScreenSync
import ai.okou.android.entry.OkouDynamicShortcutPublisher
import ai.okou.android.instructions.PersonalInstructionsDraftStore
import ai.okou.android.preferences.MemberPreferencesCache
import ai.okou.android.preferences.initialLocale
import ai.okou.android.push.AndroidNotificationReconciler
import ai.okou.android.push.AndroidNotificationTray
import ai.okou.android.push.AndroidPushPayload
import ai.okou.android.push.AndroidPushRegistrar
import ai.okou.android.push.AndroidPushStore
import ai.okou.android.push.CanonicalAndroidPushService
import ai.okou.android.push.FirebasePushConfigs
import ai.okou.android.push.FirebasePushTokenProvider
import ai.okou.android.push.NotificationTapInbox
import ai.okou.android.push.PushDiagnostics
import ai.okou.android.push.PushForegroundTracker
import ai.okou.android.push.PushMessagingHost
import ai.okou.android.push.PushNotificationRenderer
import ai.okou.android.push.SystemNotificationTrayStore
import ai.okou.android.remotedevices.AppHostVisibilityTracker
import ai.okou.android.settings.DefaultModelStore
import ai.okou.android.settings.WorkspaceSettingsCache
import ai.okou.android.share.IncomingShareInbox
import ai.okou.android.web.AuthenticatedWebPolicy
import ai.okou.android.web.AuthenticatedWebProfileStore
import ai.okou.android.web.AuthenticatedWebSessionTransfer
import ai.okou.android.web.ClerkAuthenticatedWebSessionTransfer
import ai.okou.android.web.canOpenInAppAuthWeb
import ai.okou.android.widget.DataStoreWidgetSnapshotStore
import ai.okou.android.widget.StatusChatsWidgetProvider
import ai.okou.android.widget.StatusChatsWidgetPublisher
import ai.okou.android.widget.WidgetSnapshotStore
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Process
import android.os.Trace
import android.provider.Settings
import android.text.format.DateFormat
import android.webkit.WebView
import androidx.compose.runtime.Composable
import androidx.core.app.LocaleManagerCompat
import androidx.core.content.ContextCompat
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.emptyPreferences
import androidx.media3.common.Player
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.decode.Decoder
import coil3.disk.DiskCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.serviceLoaderEnabled
import coil3.svg.SvgDecoder
import coil3.video.VideoFrameDecoder
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okio.Path.Companion.toOkioPath

open class OkouApplication :
    Application(), SingletonImageLoader.Factory, PushMessagingHost, ArtifactMediaHost {
    internal val installedVersion by lazy { readInstalledVersion(this) }

    protected open fun applicationDispatcher(): CoroutineDispatcher = Dispatchers.IO

    internal val applicationScope by lazy {
        CoroutineScope(SupervisorJob() + applicationDispatcher())
    }
    private val homeScreenSyncLazy = lazy {
        HomeScreenSync(
            scope = applicationScope,
            dynamicShortcuts = { dynamicShortcuts },
            widgetSnapshot = { widgetSnapshotPublisher },
        )
    }
    internal val homeScreenSync: HomeScreenSync
        get() = homeScreenSyncLazy.value

    internal fun shutdownHomeScreenSyncIfInitialized() {
        if (homeScreenSyncLazy.isInitialized()) homeScreenSyncLazy.value.close()
    }

    private val imageHttp by lazy { OkHttpClient.Builder().cookieJar(CookieJar.NO_COOKIES).build() }
    // The first image transfer clears working files left by a previous process.
    private val imageReadDirectory by lazy {
        cacheDir.resolve("image_reads").apply { deleteRecursively() }
    }
    // The first PDF transfer clears working files left by a previous process.
    private val pdfReadDirectory by lazy {
        cacheDir.resolve("pdf_reads").apply { deleteRecursively() }
    }
    // Process-scoped working directory avoids racing startup cleanup against active ZIP views.
    private val zipRunDirName = "run-${UUID.randomUUID()}"
    private val zipRunDirectory: File
        get() = File(cacheDir.resolve("zip_reads"), zipRunDirName)

    private val pdfDiskCacheLazy = lazy {
        DiskCache.Builder()
            .directory(pdfCacheDirectory().toOkioPath())
            .maxSizeBytes(128L * 1024 * 1024)
            .build()
    }
    override val pdfDiskCache: DiskCache
        get() = pdfDiskCacheLazy.value

    protected open fun pdfCacheDirectory(): File = cacheDir.resolve("pdf_cache")

    internal fun shutdownPdfDiskCacheIfInitialized() {
        if (pdfDiskCacheLazy.isInitialized()) pdfDiskCacheLazy.value.shutdown()
    }

    private val zipDiskCacheLazy = lazy {
        DiskCache.Builder()
            .directory(zipCacheDirectory().toOkioPath())
            .maxSizeBytes(128L * 1024 * 1024)
            .build()
    }
    override val zipDiskCache: DiskCache
        get() = zipDiskCacheLazy.value

    protected open fun zipCacheDirectory(): File = cacheDir.resolve("zip_cache")

    internal fun shutdownZipDiskCacheIfInitialized() {
        if (zipDiskCacheLazy.isInitialized()) zipDiskCacheLazy.value.shutdown()
    }

    protected open fun createAnimatedImageDecoderFactory(): Decoder.Factory =
        GatedAnimatedImageDecoderFactory()

    private val imageLoader by lazy {
        configureImageLoader(
                ImageLoader.Builder(this)
                    .serviceLoaderEnabled(false)
                    .components {
                        add(OkHttpNetworkFetcherFactory(callFactory = { imageHttp }))
                        add(createAnimatedImageDecoderFactory())
                        add(SvgDecoder.Factory())
                        add(VideoFrameDecoder.Factory())
                    }
                    .diskCache {
                        DiskCache.Builder()
                            .directory(cacheDir.resolve("image_cache").toOkioPath())
                            .maxSizeBytes(256L * 1024 * 1024)
                            .build()
                    },
            )
            .build()
    }
    private val mediaCacheLazy = lazy {
        ArtifactMediaCache(this, mediaCacheDirectory(), allowLoopbackCleartext = BuildConfig.DEBUG)
    }
    internal val mediaCache: ArtifactMediaCache
        get() = mediaCacheLazy.value

    protected open fun mediaCacheDirectory(): File = cacheDir.resolve("media_cache")

    override fun createMediaPlayer(context: Context, video: Boolean): Player =
        mediaCache.createPlayer(context, video)

    internal fun releaseMediaCacheIfInitialized() {
        if (mediaCacheLazy.isInitialized()) mediaCacheLazy.value.release()
    }

    protected open fun configureImageLoader(builder: ImageLoader.Builder): ImageLoader.Builder =
        builder

    override fun newImageLoader(context: Context): ImageLoader = imageLoader

    override fun createImageReadFile(): File {
        // Android can reclaim the directory between transfers in the same process.
        imageReadDirectory.mkdirs()
        return File.createTempFile("read-", ".image", imageReadDirectory)
    }

    override fun createPdfReadFile(): File {
        // Android can reclaim the directory between transfers in the same process.
        pdfReadDirectory.mkdirs()
        return File.createTempFile("read-", ".pdf", pdfReadDirectory)
    }

    override fun createZipReadFile(): File {
        // Android can reclaim the directory between transfers in the same process.
        zipRunDirectory.mkdirs()
        return File.createTempFile("read-", ".zip", zipRunDirectory)
    }

    override fun createZipExtractDir(layerId: Long): File = File(zipRunDirectory, "layer-$layerId")

    override fun deleteZipExtractDirs(dirs: List<File>) {
        if (dirs.isEmpty()) return
        applicationScope.launch { dirs.forEach { it.deleteRecursively() } }
    }

    internal val hostVisibility = AppHostVisibilityTracker()
    open val updates by lazy { createAppUpdates() }
    private val responseRatings by lazy { localPreferences("response-ratings") }
    // Read once on the first chat send or feedback upload, both off the main thread.
    private val firebaseTestLab by lazy {
        try {
            Settings.System.getString(contentResolver, "firebase.test.lab") == "true"
        } catch (_: RuntimeException) {
            // An unavailable settings provider must never block a send.
            false
        }
    }
    private val feedbackEvents by lazy {
        PostHogResponseFeedback(
            applicationScope,
            BuildConfig.POSTHOG_KEY,
            isTestLab = { firebaseTestLab },
        )
    }

    internal open fun createResponseFeedback(identity: WorkspaceIdentity): ResponseFeedbackService =
        LocalResponseFeedbackService(identity, { responseRatings }) { threadId, runId, feedback ->
            feedbackEvents.capture(identity, threadId, runId, feedback)
        }

    val chatCache by lazy { ChatCacheStore(this) }
    internal val projectExpansionStore by lazy {
        ProjectExpansionStore(localPreferences("project-expansion"))
    }
    internal val searchRecents by lazy {
        SearchRecentChatsStore(localPreferences("workspace-search-recents"))
    }
    val memberPreferencesCache by lazy {
        MemberPreferencesCache({ noBackupFilesDir.resolve("member-appearance") })
    }
    internal val defaultModelStore by lazy {
        DefaultModelStore(localPreferences("default-model"), applicationScope)
    }
    open val instructionsDrafts by lazy { PersonalInstructionsDraftStore(this) }
    internal val workspaceSettingsCache by lazy {
        WorkspaceSettingsCache.create(applicationScope) {
            noBackupFilesDir.resolve("workspace-settings.preferences_pb")
        }
    }
    internal open val authenticatedWebSupported: Boolean by lazy { canOpenInAppAuthWeb(this) }
    internal open val authenticatedWebPolicy: AuthenticatedWebPolicy by lazy {
        AuthenticatedWebPolicy.forApp(BuildConfig.WEB_ORIGIN, BuildConfig.CLERK_PUBLISHABLE_KEY)
    }
    internal open val authenticatedWebProfileStore by lazy {
        AuthenticatedWebProfileStore(authentication = authentication, scope = applicationScope)
    }
    internal open val authenticatedWebSessionTransfer: AuthenticatedWebSessionTransfer
        get() = ClerkAuthenticatedWebSessionTransfer

    internal open fun createAuthenticatedWebView(context: Context): WebView = WebView(context)

    open val composerJournal by lazy { ComposerJournalStore(this) }
    val incomingShares = IncomingShareInbox()
    val connectorAuthorizationReturns = ConnectorAuthorizationReturnInbox()
    val notificationTaps = NotificationTapInbox()
    val appEntries = AppEntryInbox()
    open val dynamicShortcuts: OkouDynamicShortcutPublisher by lazy {
        OkouDynamicShortcutPublisher(
            store = AndroidDynamicShortcutStore(this),
            untitledLabel = { ContextCompat.getString(this, UiR.string.composer_new) },
        )
    }
    open val widgetSnapshotStore: WidgetSnapshotStore by lazy {
        DataStoreWidgetSnapshotStore.create(applicationScope) {
            noBackupFilesDir.resolve("status-chats-widget.preferences_pb")
        }
    }
    open val widgetSnapshotPublisher: StatusChatsWidgetPublisher by lazy {
        StatusChatsWidgetPublisher(
            store = widgetSnapshotStore,
            untitledLabel = { ContextCompat.getString(this, UiR.string.composer_new) },
            onChanged = { snapshot -> StatusChatsWidgetProvider.refreshAll(this, snapshot) },
            authentication = authentication,
            is24HourFormat = { DateFormat.is24HourFormat(this) },
        )
    }

    override suspend fun onRunNotificationReceived(payload: AndroidPushPayload) {
        widgetSnapshotPublisher.onRunPushReceived(payload)
    }

    val runControlOwners by lazy { RunControlOwners() }
    override val authentication by lazy { createAuthentication() }

    internal open val accountProfile: @Composable (onDismiss: () -> Unit) -> Unit = { onDismiss ->
        NativeAccountProfile(onDismiss)
    }

    override val pushForeground = PushForegroundTracker()
    override val pushDiagnostics by lazy { PushDiagnostics(authentication, applicationScope) }
    private val pushService by lazy {
        CanonicalAndroidPushService(
            BuildConfig.API_ORIGIN,
            authentication,
            appVersion = installedVersion.name,
            onUpdateRequired = updates::requireUpdate,
            allowLoopbackCleartext = BuildConfig.DEBUG,
        )
    }
    override val pushRegistrar: AndroidPushRegistrar by lazy { createPushRegistrar() }
    override val notificationTray by lazy {
        AndroidNotificationTray(
            authentication,
            SystemNotificationTrayStore(this) { Intent(it, MainActivity::class.java) },
            pushForeground,
        )
    }
    open val notificationReconciler: AndroidNotificationReconciler by lazy {
        createNotificationReconciler()
    }

    internal fun localPreferences(name: String) =
        PreferenceDataStoreFactory.create(
            corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
            scope = applicationScope,
        ) {
            noBackupFilesDir.resolve("$name.preferences_pb")
        }

    open fun createAuthentication(): Authentication =
        ClerkAuthentication(
            this,
            BuildConfig.CLERK_PUBLISHABLE_KEY,
            applicationScope + Dispatchers.Main.immediate,
            ::presentClerkReverification,
        )

    protected open fun createPushRegistrar(): AndroidPushRegistrar {
        val store =
            AndroidPushStore.create(applicationScope) {
                noBackupFilesDir.resolve("android-push-registration.preferences_pb")
            }
        return AndroidPushRegistrar(
            authentication = authentication,
            updatesRequired = updates.required,
            store = store,
            service = pushService,
            tokenProvider = FirebasePushTokenProvider(this, BuildConfig.APPLICATION_ID),
            apiOrigin = BuildConfig.API_ORIGIN,
            applicationId =
                FirebasePushConfigs.forApplicationId(BuildConfig.APPLICATION_ID)?.apiApplicationId,
            notificationsEnabled = { PushNotificationRenderer.canPostNotifications(this) },
            ensureChannel = { PushNotificationRenderer.ensureChatRunsChannel(this) },
            scope = applicationScope,
            diagnostics = pushDiagnostics,
        )
    }

    protected open fun createNotificationReconciler(): AndroidNotificationReconciler =
        AndroidNotificationReconciler(
            authentication = authentication,
            updatesRequired = updates.required,
            service = pushService,
            tray = notificationTray,
            scope = applicationScope,
        )

    protected open fun startBrandTypefacePrewarm() {
        applicationScope.launch { prewarmBrandTypefaces(this@OkouApplication) }
    }

    protected open fun startCrashReporting() = CrashReporting.start(this)

    protected open fun startPushRegistration() {
        pushRegistrar.start()
        notificationReconciler.start()
    }

    open fun createWorkspaceSession(
        identity: WorkspaceIdentity,
        tokens: WorkspaceTokenProvider,
    ): WorkspaceSession =
        CanonicalWorkspaceSession(
            identity,
            tokens,
            imageContext = { this },
            appVersion = installedVersion.name,
            // Locale.getDefault() may be the previous member's app language, not the device
            // language.
            locale = initialLocale(checkNotNull(LocaleManagerCompat.getSystemLocales(this)[0])),
            onUpdateRequired = updates::requireUpdate,
            hostVisibility = hostVisibility,
            responseFeedback = createResponseFeedback(identity),
            isTestLab = { firebaseTestLab },
        )

    protected open fun isIsolatedProcess(): Boolean = Process.isIsolated()

    override fun onCreate() {
        super.onCreate()
        TrustedPlatformUrls.configureDefaults(BuildConfig.WEB_ORIGIN, BuildConfig.API_ORIGIN)
        if (isIsolatedProcess()) return
        applicationScope.launch {
            cacheDir.resolve("chat-thumbnails-v1").deleteRecursively()
            cacheDir.resolve("artifact-image-reads").deleteRecursively()
            cacheDir.resolve("coil3_disk_cache").deleteRecursively()
            cacheDir.resolve("zip_reads").listFiles()?.forEach { child ->
                if (child.name != zipRunDirName) child.deleteRecursively()
            }
            chatCache.removeLegacyReadingAnchors()
        }
        startBrandTypefacePrewarm()
        traceStartup("Okou.startCrashReporting") { startCrashReporting() }
        // Creating the lazy adapter already loads Clerk and subscribes to its flows.
        val auth = traceStartup("Okou.createAuthentication") { authentication }
        traceStartup("Okou.initializeAuthentication") { auth.initialize() }
        traceStartup("Okou.startPushRegistration") { startPushRegistration() }
    }
}

private inline fun <T> traceStartup(name: String, block: () -> T): T {
    Trace.beginSection(name)
    try {
        return block()
    } finally {
        Trace.endSection()
    }
}
