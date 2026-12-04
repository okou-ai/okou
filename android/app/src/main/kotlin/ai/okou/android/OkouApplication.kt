package ai.okou.android

import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.auth.Authentication
import ai.okou.android.auth.CanonicalWorkspaceSession
import ai.okou.android.auth.ClerkAuthentication
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.auth.WorkspaceSession
import ai.okou.android.auth.initialLocale
import ai.okou.android.chat.ChatCacheStore
import ai.okou.android.chat.ComposerJournalStore
import ai.okou.android.chat.ProjectExpansionStore
import ai.okou.android.chat.RunControlOwners
import ai.okou.android.chat.SearchRecentChatsStore
import ai.okou.android.instructions.PersonalInstructionsDraftStore
import ai.okou.android.preferences.MemberPreferencesCache
import ai.okou.android.settings.DefaultModelStore
import ai.okou.android.settings.WorkspaceSettingsCache
import ai.okou.android.updates.AndroidUpdateClient
import ai.okou.android.updates.AppUpdates
import ai.okou.android.updates.FileUpdateStore
import android.app.Application
import android.os.Build
import android.os.SystemClock
import androidx.core.app.LocaleManagerCompat
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import java.io.File
import kotlin.time.AbstractLongTimeSource
import kotlin.time.DurationUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import okhttp3.HttpUrl.Companion.toHttpUrl

open class OkouApplication : Application() {
    open val updates by lazy {
        val directory = File(filesDir, "updates")
        AppUpdates(
            AndroidUpdateClient(
                this,
                BuildConfig.API_ORIGIN.toHttpUrl(),
                BuildConfig.VERSION_NAME,
                directory,
            ),
            FileUpdateStore(directory),
            BuildConfig.VERSION_NAME,
            Build.VERSION.SDK_INT,
            clock =
                object : AbstractLongTimeSource(DurationUnit.MILLISECONDS) {
                    override fun read() = SystemClock.elapsedRealtime()
                },
        )
    }
    val chatCache by lazy { ChatCacheStore(this) }
    internal val projectExpansionStore by lazy {
        ProjectExpansionStore(
            PreferenceDataStoreFactory.create {
                noBackupFilesDir.resolve("project-expansion.preferences_pb")
            },
        )
    }
    internal val searchRecents by lazy {
        SearchRecentChatsStore(
            PreferenceDataStoreFactory.create {
                noBackupFilesDir.resolve("workspace-search-recents.preferences_pb")
            },
        )
    }
    val memberPreferencesCache by lazy {
        MemberPreferencesCache({ noBackupFilesDir.resolve("member-appearance") })
    }
    internal val defaultModelStore by lazy {
        val storageScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        DefaultModelStore(
            PreferenceDataStoreFactory.create(scope = storageScope) {
                noBackupFilesDir.resolve("default-model.preferences_pb")
            },
            storageScope,
        )
    }
    open val instructionsDrafts by lazy { PersonalInstructionsDraftStore(this) }
    internal val workspaceSettingsCache by lazy {
        val storageScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        WorkspaceSettingsCache.create(storageScope) {
            noBackupFilesDir.resolve("workspace-settings.preferences_pb")
        }
    }
    open val composerJournal by lazy { ComposerJournalStore(this) }
    val runControlOwners by lazy { RunControlOwners() }
    val authentication by lazy { createAuthentication() }

    open fun createAuthentication(): Authentication = ClerkAuthentication(this)

    protected open fun startCrashReporting() = CrashReporting.start(this)

    open fun createWorkspaceSession(
        identity: WorkspaceIdentity,
        tokens: WorkspaceTokenProvider,
    ): WorkspaceSession =
        CanonicalWorkspaceSession(
            identity,
            tokens,
            imageContext = { this },
            // Locale.getDefault() may be the previous member's app language, not the device
            // language.
            locale = initialLocale(checkNotNull(LocaleManagerCompat.getSystemLocales(this)[0])),
            onUpdateRequired = updates::requireUpdate,
        )

    override fun onCreate() {
        super.onCreate()
        startCrashReporting()
        authentication.initialize()
    }
}
