package ai.okou.android

import ai.okou.android.api.generated.AndroidUpdatesRelease
import ai.okou.android.auth.SessionModel
import ai.okou.android.auth.SessionRoot
import ai.okou.android.auth.SessionStage
import ai.okou.android.auth.WorkspaceSessionFactory
import ai.okou.android.entry.clearAppEntryExtras
import ai.okou.android.entry.extractAppEntryRequest
import ai.okou.android.feature.updates.R as UpdatesR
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
import ai.okou.android.updates.AppUpdates
import ai.okou.android.updates.UpdateHost
import ai.okou.android.updates.UpdateUiState
import ai.okou.android.updates.updateToolbarAction
import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.ViewTreeObserver
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.annotation.ChecksSdkIntAtLeast
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toDrawable
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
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

    private val updateInstall by
        viewModels<UpdateInstallModel> {
            viewModelFactory {
                initializer {
                    val app = application as OkouApplication
                    UpdateInstallModel(app.updates, app.updateInstaller)
                }
            }
        }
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
                val pending = updateInstall.automaticRelease
                val installProgress = updateInstall.progressLabel(updateState)
                LaunchedEffect(
                    attempt,
                    pending,
                    updateState.selectedRelease,
                    updateState.canInstall,
                    lifecycleState,
                ) {
                    if (lifecycle.currentState != Lifecycle.State.RESUMED) return@LaunchedEffect
                    when (attempt) {
                        UpdateInstallAttempt.Idle -> {
                            if (updateState.canInstall)
                                updateInstall.automaticRelease?.let(::installUpdate)
                        }
                        is UpdateInstallAttempt.Staged ->
                            updateInstall.commit(attempt, canInstallPackages())
                        is UpdateInstallAttempt.Installer -> confirmInstallation(attempt)
                        else -> Unit
                    }
                }
                ProvideSystemTimeFormatRevision {
                    UpdateHost(
                        updateState.copy(required = updateRequired),
                        { updates.check() },
                        { updateInstall.download(it, advanceRetry = true) },
                        ::installUpdate,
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
                                        ::installUpdate,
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
                                if (attempt is UpdateInstallAttempt.Explain) {
                                    updateInstall.dismissExplanation(attempt)
                                }
                            },
                        )
                    }
                }
                if (
                    attempt is UpdateInstallAttempt.Explain &&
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

    private fun authorizeUpdate(explanation: UpdateInstallAttempt.Explain) {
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

    private fun installUpdate(release: AndroidUpdatesRelease) {
        updateInstall.install(release, canInstallPackages())
    }

    private fun confirmInstallation(installer: UpdateInstallAttempt.Installer) {
        val intent = updateInstall.takeConfirmation(installer) ?: return
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            updateInstall.launchFailed(installer.release)
        } catch (_: SecurityException) {
            updateInstall.launchFailed(installer.release)
        }
    }
}

private class UpdateInstallModel(
    private val updates: AppUpdates,
    private val installer: UpdateInstaller,
) : ViewModel() {
    private var installation: Job? = null

    var attempt by mutableStateOf<UpdateInstallAttempt>(UpdateInstallAttempt.Idle)
        private set

    var automaticRelease by mutableStateOf<AndroidUpdatesRelease?>(null)
        private set

    init {
        viewModelScope.launch {
            updates.state.collect { state ->
                if (automaticRelease != state.selectedRelease) automaticRelease = null
                val localAttempt = attempt as? UpdateInstallAttempt.Selected ?: return@collect
                if (!state.canInstall || state.selectedRelease != localAttempt.release) {
                    cancelInstallation()
                }
            }
        }
    }

    @StringRes
    fun progressLabel(state: UpdateUiState): Int? {
        if (!state.canInstall) return null
        val current = attempt
        if (current is UpdateInstallAttempt.Installer && current.release == state.selectedRelease)
            return UpdatesR.string.updates_installing
        return UpdatesR.string.updates_waiting_to_install.takeIf {
            current != UpdateInstallAttempt.Idle || automaticRelease == state.selectedRelease
        }
    }

    fun download(release: AndroidUpdatesRelease, advanceRetry: Boolean = false) {
        if (updates.download(release, advanceRetry)) automaticRelease = release
    }

    fun install(release: AndroidUpdatesRelease, authorized: Boolean) {
        if (attempt != UpdateInstallAttempt.Idle || !canInstall(release)) return
        automaticRelease = null
        updates.clearInstallFailure(release)
        if (authorized) prepare(release) else attempt = UpdateInstallAttempt.Explain(release)
    }

    fun dismissExplanation(explanation: UpdateInstallAttempt.Explain) {
        if (attempt == explanation) attempt = UpdateInstallAttempt.Idle
    }

    fun beginAuthorization(
        explanation: UpdateInstallAttempt.Explain,
        authorized: Boolean,
    ): Boolean {
        if (attempt != explanation) return false
        val release = explanation.release
        if (!canInstall(release)) {
            dismissExplanation(explanation)
            return false
        }
        if (authorized) {
            prepare(release)
            return false
        }
        attempt = UpdateInstallAttempt.Authorizing(release)
        return true
    }

    fun authorizationReturned(authorized: Boolean) {
        val pending = attempt as? UpdateInstallAttempt.Authorizing ?: return
        attempt = UpdateInstallAttempt.Idle
        if (authorized) install(pending.release, authorized = true)
    }

    private fun prepare(release: AndroidUpdatesRelease) {
        attempt = UpdateInstallAttempt.Preparing(release)
        installation = viewModelScope.launch {
            try {
                val file = updates.installationFile(release) ?: return@launch
                val status =
                    installer.install(
                        file,
                        awaitForeground = {
                            val staged = UpdateInstallAttempt.Staged(release)
                            attempt = staged
                            staged.commit.await()
                        },
                        confirm = { attempt = UpdateInstallAttempt.Installer(release, it) },
                    )
                if (
                    status != PackageInstaller.STATUS_SUCCESS &&
                        status != PackageInstaller.STATUS_FAILURE_ABORTED
                ) {
                    updates.installFailed(release)
                }
            } catch (_: IOException) {
                if (isActive) updates.installFailed(release)
            } catch (_: SecurityException) {
                if (isActive) updates.installFailed(release)
            } finally {
                if (isActive) attempt = UpdateInstallAttempt.Idle
            }
        }
    }

    fun commit(staged: UpdateInstallAttempt.Staged, authorized: Boolean) {
        if (attempt !== staged) return
        val release = staged.release
        if (!canInstall(release)) return cancelInstallation()
        if (!authorized) {
            cancelInstallation()
            attempt = UpdateInstallAttempt.Explain(release)
            return
        }
        attempt = UpdateInstallAttempt.Installer(release)
        staged.commit.complete(Unit)
    }

    fun takeConfirmation(current: UpdateInstallAttempt.Installer): Intent? {
        if (attempt !== current || current.confirmation == null) return null
        if (!canInstall(current.release)) {
            cancelInstallation()
            return null
        }
        attempt = current.copy(confirmation = null)
        return current.confirmation
    }

    fun launchFailed(release: AndroidUpdatesRelease) {
        cancelInstallation()
        updates.installFailed(release)
    }

    private fun cancelInstallation() {
        installation?.cancel()
        attempt = UpdateInstallAttempt.Idle
    }

    private fun canInstall(release: AndroidUpdatesRelease): Boolean {
        val current = updates.state.value
        return current.canInstall && current.selectedRelease == release
    }
}

private sealed interface UpdateInstallAttempt {
    data object Idle : UpdateInstallAttempt

    sealed interface Selected : UpdateInstallAttempt {
        val release: AndroidUpdatesRelease
    }

    data class Explain(override val release: AndroidUpdatesRelease) : Selected

    data class Authorizing(val release: AndroidUpdatesRelease) : UpdateInstallAttempt

    class Preparing(override val release: AndroidUpdatesRelease) : Selected

    class Staged(override val release: AndroidUpdatesRelease) : Selected {
        val commit = CompletableDeferred<Unit>()
    }

    data class Installer(
        override val release: AndroidUpdatesRelease,
        val confirmation: Intent? = null,
    ) : Selected
}

private fun Activity.isDuplicateLauncherLaunch(): Boolean {
    val currentIntent = intent ?: return false
    return currentIntent.action == Intent.ACTION_MAIN &&
        currentIntent.hasCategory(Intent.CATEGORY_LAUNCHER) &&
        !isTaskRoot
}
