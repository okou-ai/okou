package ai.okou.android

import ai.okou.android.api.generated.AndroidUpdatesRelease
import ai.okou.android.auth.SessionModel
import ai.okou.android.auth.SessionRoot
import ai.okou.android.auth.SessionStage
import ai.okou.android.auth.WorkspaceSessionFactory
import ai.okou.android.entry.clearAppEntryExtras
import ai.okou.android.entry.extractAppEntryRequest
import ai.okou.android.preferences.applyApplicationLocale
import ai.okou.android.preferences.resetApplicationLocale
import ai.okou.android.preferences.toUiColorPalette
import ai.okou.android.preferences.toUiThemeMode
import ai.okou.android.push.NotificationsSettings
import ai.okou.android.push.PushNotificationRenderer
import ai.okou.android.push.clearNotificationDestinationExtras
import ai.okou.android.push.extractNotificationDestination
import ai.okou.android.push.resolveNotificationSettingStatus
import ai.okou.android.settings.PushDiagnosticsSettings
import ai.okou.android.state.SavedStatePolicy
import ai.okou.android.state.rememberUpdateDetailsOpen
import ai.okou.android.updates.AppUpdateSettings
import ai.okou.android.updates.InstallAttempt
import ai.okou.android.updates.UpdateHost
import ai.okou.android.updates.updateToolbarAction
import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.ViewTreeObserver
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.annotation.ChecksSdkIntAtLeast
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toDrawable
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {
    private val updates
        get() = (application as OkouApplication).updates

    private val pushRegistrar
        get() = (application as OkouApplication).pushRegistrar

    private val incomingShares
        get() = (application as OkouApplication).incomingShares

    private val notificationTaps
        get() = (application as OkouApplication).notificationTaps

    private val appEntries
        get() = (application as OkouApplication).appEntries

    private var notificationsRevision by mutableIntStateOf(0)
    private var notificationActionJob: Job? = null

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { _ ->
            notificationsRevision++
            pushRegistrar.onPermissionResult()
        }

    private val updateInstall
        get() = updates.installation

    private val sourceSettings =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            updateInstall.authorizationReturned(canInstallPackages())
        }
    private val session: SessionModel by viewModels {
        viewModelFactory {
            initializer {
                val app = application as OkouApplication
                SessionModel(
                    app.authentication,
                    WorkspaceSessionFactory(app::createWorkspaceSession),
                    BuildConfig.API_ORIGIN,
                    app.chatCache,
                    app.instructionsDrafts,
                    app.composerJournal,
                    app.runControlOwners,
                    app.memberPreferencesCache,
                    app.projectExpansionStore,
                    app.defaultModelStore,
                    settingsCache = app.workspaceSettingsCache,
                    searchRecents = app.searchRecents,
                    updatesRequired = app.updates.required,
                    incomingShares = app.incomingShares,
                    connectorAuthorizationReturns = app.connectorAuthorizationReturns,
                    pushRegistrar = app.pushRegistrar,
                    pushForeground = app.pushForeground,
                    notificationTaps = app.notificationTaps,
                    notificationReconciler = app.notificationReconciler,
                    appEntries = app.appEntries,
                    homeScreenSync = app.homeScreenSync,
                    authenticatedWebProfileStore = app.authenticatedWebProfileStore,
                    defaultWorkspaceName = {
                        ContextCompat.getString(app, R.string.auth_default_workspace_name)
                    },
                )
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (isDuplicateLauncherLaunch()) {
            finish()
            return
        }
        enableEdgeToEdge()
        if (savedInstanceState == null) {
            openDesignSystemCatalogIfRequested(intent)
            ingestNotificationTap(intent)
            ingestAppEntry(intent)
        } else {
            clearNotificationDestinationExtras(intent)
            clearAppEntryExtras(intent)
        }
        val authentication = session
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                authentication.messageAccepted.collect {
                    maybePromptNotificationPermissionAfterSend()
                }
            }
        }
        if (savedInstanceState == null) keepColdStartWindow(authentication)
        setContent {
            val sessionState by authentication.uiState.collectAsStateWithLifecycle()
            val notificationSwitchFailureId by
                authentication.notificationSwitchFailureId.collectAsStateWithLifecycle()
            val account by authentication.account.collectAsStateWithLifecycle(initialValue = null)
            val updateState by updates.state.collectAsStateWithLifecycle()
            val pendingShare by incomingShares.pending.collectAsStateWithLifecycle()
            val lifecycleState by lifecycle.currentStateAsState()
            val updateRequired =
                updateState.required || sessionState.stage == SessionStage.UpdateRequired
            // Capture the rendered owner, rather than reading a newer State value on an old click.
            val presentedGeneration = sessionState.generation
            val preferences =
                key(presentedGeneration) {
                    // A new workspace must not inherit collectAsState's remembered value from its
                    // predecessor.
                    sessionState.ready?.preferences?.uiState?.collectAsStateWithLifecycle()?.value
                }
            val cachedPreferences = sessionState.cachedPreferences
            val locale = preferences?.locale ?: cachedPreferences?.locale
            val clearLocale =
                !updateState.preparing &&
                    when (sessionState.stage) {
                        SessionStage.SignIn,
                        SessionStage.ChooseWorkspace,
                        SessionStage.AccessRemoved -> true
                        else -> false
                    }
            LaunchedEffect(presentedGeneration, locale, updateRequired, clearLocale) {
                // Session restoration keeps the native locale until membership is resolved.
                if (updateRequired || !authentication.isPresentationCurrent(presentedGeneration))
                    return@LaunchedEffect
                when {
                    locale != null -> applyApplicationLocale(locale)
                    clearLocale -> resetApplicationLocale()
                }
            }
            val systemDark = isSystemInDarkTheme()
            val theme = preferences?.theme ?: cachedPreferences?.theme
            val dark = theme?.toUiThemeMode()?.resolveDark(systemDark) ?: systemDark
            LaunchedEffect(dark) {
                val style =
                    if (dark) SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                    else
                        SystemBarStyle.light(
                            android.graphics.Color.TRANSPARENT,
                            android.graphics.Color.BLACK,
                        )
                enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
            }
            OkouTheme(
                dark,
                (preferences?.colorTheme ?: cachedPreferences?.colorTheme)?.toUiColorPalette()
                    ?: OkouColorPalette.DEFAULT,
            ) {
                val windowBackground = MaterialTheme.colorScheme.background.toArgb()
                LaunchedEffect(windowBackground) {
                    // The native window can expose its backdrop at the system insets after
                    // recreation.
                    window.setBackgroundDrawable(windowBackground.toDrawable())
                }
                val updateDetails = rememberUpdateDetailsOpen()
                val attempt = updateInstall.attempt
                val installProgress = updateInstall.progressLabel(updateState)
                LaunchedEffect(
                    attempt,
                    updateState.selectedRelease,
                    updateState.canInstall,
                    lifecycleState,
                ) {
                    if (attempt != null && lifecycle.currentState == Lifecycle.State.RESUMED) {
                        val installer = (application as OkouApplication).updateInstaller
                        updateInstall.resume(attempt, installer, ::canInstallPackages)?.let {
                            confirmInstallation(attempt.release, it)
                        }
                    }
                }
                ProvideSystemTimeFormatRevision {
                    UpdateHost(
                        updateState.copy(required = updateRequired),
                        { updates.check() },
                        { updateInstall.download(it, advanceRetry = true) },
                        updateInstall::install,
                        installProgress,
                        detailsOpen = updateDetails,
                    ) { openUpdates ->
                        SessionRoot(
                            sessionState,
                            { authentication.retry(presentedGeneration) },
                            { id -> authentication.chooseWorkspace(id, presentedGeneration) },
                            { authentication.signOut(presentedGeneration) },
                            acceptInvitation = { id ->
                                authentication.acceptInvitation(id, presentedGeneration)
                            },
                            createWorkspace = {
                                authentication.createWorkspace(presentedGeneration)
                            },
                            refreshWorkspaceChooser = {
                                authentication.refreshWorkspaceChooser(presentedGeneration)
                            },
                            account = account,
                            appUpdates = {
                                AppUpdateSettings(
                                    updateState,
                                    openUpdates,
                                    updateDetails.value,
                                )
                            },
                            notifications = {
                                val pushState by pushRegistrar.state.collectAsStateWithLifecycle()
                                val pushAvailable by
                                    pushRegistrar.pushAvailable.collectAsStateWithLifecycle()
                                val notificationsEnabled =
                                    remember(notificationsRevision) {
                                        pushRegistrar.notificationsEnabledNow()
                                    }
                                NotificationsSettings(
                                    status =
                                        resolveNotificationSettingStatus(
                                            pushAvailable = pushAvailable,
                                            registrationState = pushState,
                                            notificationsEnabled = notificationsEnabled,
                                        ),
                                    onClick = ::openNotificationSettingsOrRequestPermission,
                                )
                            },
                            pushDiagnostics = {
                                PushDiagnosticsSettings(
                                    (application as OkouApplication).pushDiagnostics,
                                    notificationsRevision,
                                )
                            },
                            updateToolbarAction =
                                updateToolbarAction(
                                        updateState,
                                        { updateInstall.download(it) },
                                        updateInstall::install,
                                        installProgress,
                                        openUpdates,
                                    )
                                    ?.copy(detailsOpen = updateDetails.value),
                            incomingShare =
                                pendingShare.takeUnless {
                                    updateRequired || sessionState.signingOut
                                },
                            consumeIncomingShare = incomingShares::consume,
                            notificationTaps =
                                notificationTaps.takeUnless {
                                    updateRequired || sessionState.signingOut
                                },
                            appEntries =
                                appEntries.takeUnless {
                                    updateRequired || sessionState.signingOut
                                },
                            notificationSwitchFailureId =
                                notificationSwitchFailureId.takeUnless {
                                    updateRequired || sessionState.signingOut
                                },
                            dismissNotificationSwitchFailure =
                                authentication::dismissNotificationSwitchFailure,
                            dismissHostOverlays = {
                                updateDetails.value = false
                                if (attempt is InstallAttempt.Explain) {
                                    updateInstall.dismissExplanation(attempt)
                                }
                            },
                        )
                    }
                }
                if (
                    attempt is InstallAttempt.Explain &&
                        updateState.canInstall &&
                        updateState.selectedRelease == attempt.release
                ) {
                    OkouConfirmationDialog(
                        title = stringResource(R.string.updates_allow_install),
                        confirm = stringResource(R.string.updates_open_settings),
                        onDismiss = { updateInstall.dismissExplanation(attempt) },
                        onConfirm = { authorizeUpdate(attempt) },
                        dismissLabel = stringResource(R.string.updates_later),
                    ) {
                        Text(stringResource(R.string.updates_permission))
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (ingestNotificationTap(intent)) {
            (application as OkouApplication).notificationReconciler.requestReconcile(0L)
        }
        ingestAppEntry(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // ComponentActivity writes Jetpack providers after the ordinary lifecycle callback.
        // Checking here also covers API 28, without the API 29-only post-save callback.
        if (BuildConfig.DEBUG) SavedStatePolicy.verify(outState)
    }

    override fun onStart() {
        super.onStart()
        notificationsRevision++
        // A paused activity can remain visible in split-screen or desktop mode.
        updates.windowStarted()
    }

    override fun onResume() {
        super.onResume()
        notificationsRevision++
        session.foregroundChanged(true)
    }

    override fun onPause() {
        session.foregroundChanged(false)
        (application as OkouApplication).composerJournal.flush()
        super.onPause()
    }

    override fun onStop() {
        updates.windowStopped()
        (application as OkouApplication).composerJournal.flush()
        super.onStop()
    }

    private fun ingestNotificationTap(intent: Intent?): Boolean {
        val destination = extractNotificationDestination(intent)
        clearNotificationDestinationExtras(intent)
        if (destination != null) {
            appEntries.clear()
            incomingShares.clear()
            notificationTaps.submit(destination)
            return true
        }
        return false
    }

    private fun ingestAppEntry(intent: Intent?): Boolean {
        val request = extractAppEntryRequest(intent)
        clearAppEntryExtras(intent)
        if (request != null) {
            notificationTaps.clear()
            incomingShares.clear()
            appEntries.submit(request)
            return true
        }
        return false
    }

    private suspend fun maybePromptNotificationPermissionAfterSend() {
        if (
            pushRegistrar.permissionPrompted.value ||
                notificationActionJob?.isActive == true ||
                !needsNotificationPermission() ||
                pushRegistrar.hasPromptedPermission() ||
                !pushRegistrar.isPushAvailable()
        ) {
            return
        }
        pushRegistrar.requestPermission(userInitiated = false) {
            notificationActionJob?.isActive != true && launchNotificationPermissionIfStarted()
        }
    }

    @ChecksSdkIntAtLeast(api = Build.VERSION_CODES.TIRAMISU)
    private fun needsNotificationPermission() =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS,
            ) != PackageManager.PERMISSION_GRANTED

    private fun launchNotificationPermissionIfStarted(): Boolean {
        if (
            !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) ||
                !needsNotificationPermission()
        )
            return false
        notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        return true
    }

    private fun openNotificationSettingsOrRequestPermission() {
        if (notificationActionJob?.isActive == true) return
        notificationActionJob = lifecycleScope.launch {
            if (!pushRegistrar.isPushAvailable()) return@launch
            if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return@launch
            if (!needsNotificationPermission()) {
                launchSystemNotificationSettings()
                return@launch
            }
            pushRegistrar.requestPermission(userInitiated = true) { previouslyPrompted ->
                if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) false
                else if (
                    previouslyPrompted &&
                        !shouldShowRequestPermissionRationale(
                            Manifest.permission.POST_NOTIFICATIONS,
                        )
                ) {
                    launchSystemNotificationSettings()
                    false
                } else launchNotificationPermissionIfStarted()
            }
        }
    }

    private fun launchSystemNotificationSettings() {
        PushNotificationRenderer.ensureChatRunsChannel(this)
        val intent =
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            }
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            try {
                startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        "package:$packageName".toUri(),
                    ),
                )
            } catch (_: ActivityNotFoundException) {
                // No system settings activity available on this device.
            } catch (_: SecurityException) {
                // System settings activity rejected launch.
            }
        } catch (_: SecurityException) {
            // System settings activity rejected launch.
        }
    }

    private fun keepColdStartWindow(authentication: SessionModel) {
        val content = findViewById<android.view.View>(android.R.id.content)
        // Leave the launch window up briefly. A slow Clerk initialization must not hold drawing.
        val deadline = SystemClock.uptimeMillis() + 500
        content.viewTreeObserver.addOnPreDrawListener(
            object : ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    if (
                        authentication.uiState.value.stage == SessionStage.Restoring &&
                            SystemClock.uptimeMillis() < deadline
                    ) {
                        content.postInvalidateOnAnimation()
                        return false
                    }
                    content.viewTreeObserver.removeOnPreDrawListener(this)
                    return true
                }
            },
        )
    }

    private fun canInstallPackages() = packageManager.canRequestPackageInstalls()

    private fun authorizeUpdate(explanation: InstallAttempt.Explain) {
        if (!updateInstall.beginAuthorization(explanation, canInstallPackages())) return
        try {
            sourceSettings.launch(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, "package:$packageName".toUri()),
            )
        } catch (_: ActivityNotFoundException) {
            updateInstall.launchFailed(explanation.release)
        } catch (_: SecurityException) {
            updateInstall.launchFailed(explanation.release)
        }
    }

    private fun confirmInstallation(release: AndroidUpdatesRelease, intent: Intent) {
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            updateInstall.launchFailed(release)
        } catch (_: SecurityException) {
            updateInstall.launchFailed(release)
        }
    }
}

private fun Activity.isDuplicateLauncherLaunch(): Boolean {
    val currentIntent = intent ?: return false
    return currentIntent.action == Intent.ACTION_MAIN &&
        currentIntent.hasCategory(Intent.CATEGORY_LAUNCHER) &&
        !isTaskRoot
}

/**
 * Debug builds open the design system catalog for design review, as the iOS
 * `--mobile-design-system` launch argument does: `adb shell am start -n
 * ai.okou.android.debug/ai.okou.android.MainActivity --ez okou.design_system true`
 */
private fun ComponentActivity.openDesignSystemCatalogIfRequested(intent: Intent?) {
    if (!BuildConfig.DEBUG || intent?.getBooleanExtra(DESIGN_SYSTEM_EXTRA, false) != true) return
    intent.removeExtra(DESIGN_SYSTEM_EXTRA)
    startActivity(Intent().setClassName(this, DESIGN_SYSTEM_CATALOG))
}

private const val DESIGN_SYSTEM_EXTRA = "okou.design_system"
private const val DESIGN_SYSTEM_CATALOG =
    "ai.okou.android.designsystem.catalog.DesignSystemCatalogActivity"
