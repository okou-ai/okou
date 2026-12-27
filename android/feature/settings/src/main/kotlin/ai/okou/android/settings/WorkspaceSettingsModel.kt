package ai.okou.android.settings

import ai.okou.android.FeedbackReceipt
import ai.okou.android.MemorySnapshotClock
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.CoalescedRead
import ai.okou.android.api.isAccessDeniedFailure
import ai.okou.android.api.isUnauthenticatedFailure
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.readWithBoundedRetry
import ai.okou.android.api.retryUnexecutedWrite
import ai.okou.android.api.writeDidNotExecute
import ai.okou.android.auth.WorkspaceFeatureSwitches
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.contentReadCacheIsStale
import ai.okou.android.markContentReadStart
import ai.okou.android.monotonicTimeSource
import ai.okou.android.nextPaneFeedbackOrder
import ai.okou.android.state.SettingsDestination
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.util.UUID
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer

enum class ModelAccountProvider {
    ChatGPT,
    Claude,
    GoogleAi,
}

val ModelAccountSubscription.provider: ModelAccountProvider?
    get() =
        when (type) {
            ModelAccountType.CODEX_OAUTH_TOKEN -> ModelAccountProvider.ChatGPT
            ModelAccountType.CLAUDE_CODE_OAUTH_TOKEN -> ModelAccountProvider.Claude
            ModelAccountType.ANTIGRAVITY -> ModelAccountProvider.GoogleAi
            ModelAccountType.OPENROUTER_CODEX,
            ModelAccountType.BUILT_IN -> null
        }

class SettingsRefreshFailure {
    val order = nextPaneFeedbackOrder()
}

data class SettingsRead<T>(
    val value: T? = null,
    val unavailable: Boolean = false,
    val readAt: Long? = null,
    val refreshing: Boolean = false,
    val refreshFailure: SettingsRefreshFailure? = null,
    val initialReadStartedAt: TimeMark? = null,
) {
    val initialFailure: Boolean
        get() = value == null && unavailable
}

fun SettingsRead<*>.isStale(nowMillis: Long): Boolean {
    val confirmedAt = readAt ?: return false
    return contentReadCacheIsStale(confirmedAt, nowMillis)
}

@Serializable
data class ConversationSwitches(
    val debug: Boolean = false,
    val usageSubscriptionTokens: Boolean = false,
    val markdownHtmlPreview: Boolean = false,
    val googleAi: Boolean = false,
    val chatForms: Boolean = false,
    val chatMediaGallery: Boolean = false,
    val composerVoiceOnly: Boolean = false,
    val hideChatReplyAvatar: Boolean = false,
)

private val conversationSwitchKeys =
    setOf(
        "_debug",
        "usageSubscriptionTokens",
        "markdownHtmlPreview",
        "_geminiAntigravity",
        "chatForms",
        "chatMediaGallery",
        "composerVoiceOnly",
        "hideChatReplyAvatar",
    )

private fun conversationSwitches(enabled: Set<String>) =
    ConversationSwitches(
        debug = "_debug" in enabled,
        usageSubscriptionTokens = "usageSubscriptionTokens" in enabled,
        markdownHtmlPreview = "markdownHtmlPreview" in enabled,
        googleAi = "_geminiAntigravity" in enabled,
        chatForms = "chatForms" in enabled,
        chatMediaGallery = "chatMediaGallery" in enabled,
        composerVoiceOnly = "composerVoiceOnly" in enabled,
        hideChatReplyAvatar = "hideChatReplyAvatar" in enabled,
    )

private val switchVisibleDestinations =
    setOf(
        SettingsDestination.Overview,
        SettingsDestination.Instructions,
        SettingsDestination.ModelUsage,
        SettingsDestination.DeveloperOptions,
        SettingsDestination.FeatureSwitches,
    )

private val accountsSerializer = ListSerializer(ModelAccountSubscription.serializer())

private enum class WorkspaceSettingsResource(val cacheKey: String) {
    Accounts("accounts"),
    ConversationSwitches("conversation-switches"),
}

private enum class AccountsRefreshMode {
    Join,
    Refresh,
    Replace,
}

enum class SettingsNotice {
    ModelAccountSwitchFailed,
    ModelAccountResetFailed,
    ModelAccountResetNothingToReset,
    ModelAccountResetNoCredit,
    EmailSubscriptionFailed,
    ImageModelSaveFailed,
    ToolSaveFailed,
    ToolSaveUnconfirmed,
    MorningBriefSaveFailed,
    SuggestionsSaveFailed,
    WhatsNewSaveFailed,
    OffersSaveFailed,
    SystemUpdatesSaveFailed,
    FeatureSwitchSaveFailed,
}

data class WorkspaceSettingsState(
    val accounts: SettingsRead<List<ModelAccountSubscription>> = SettingsRead(),
    val conversationOptions: SettingsRead<ConversationSwitches> = SettingsRead(),
    val switching: Map<ModelAccountProvider, String> = emptyMap(),
    val resetting: Set<String> = emptySet(),
    val actionFailures: List<FeedbackReceipt<SettingsNotice>> = emptyList(),
)

data class WorkspaceSettingsRealtimeInvalidation(
    val billing: Boolean = false,
    val runModels: Boolean = false,
    val resync: Boolean = false,
    val defaultModel: Boolean = false,
    val defaultImageModel: Boolean = false,
    val creditUsage: Boolean = false,
)

/** Lives with the authorized workspace. Reading settings never participates in startup. */
class WorkspaceSettingsModel(
    private val service: WorkspaceSettingsService,
    private val identity: WorkspaceIdentity,
    defaultModelStore: DefaultModelStore,
    initialWorkspaceAdmin: Boolean,
    readWorkspaceAdmin: suspend () -> Boolean,
    private val authorized: () -> Boolean,
    private val onSessionFailure: (Exception) -> Unit,
    private val cache: WorkspaceSettingsCache? = null,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val monotonicMillis: () -> Long = MemorySnapshotClock::nowMillis,
    onFeedSourcesChanged: () -> Unit = {},
    private val workspaceFeatureSwitches: WorkspaceFeatureSwitches? = null,
    realtimeInvalidations: Flow<WorkspaceSettingsRealtimeInvalidation> = emptyFlow(),
) : ViewModel() {
    private val clock = monotonicTimeSource(monotonicMillis)
    private val mutable = MutableStateFlow(WorkspaceSettingsState())
    val uiState = mutable.asStateFlow()
    internal val accountAccess =
        ModelAccountAccess(
            viewModelScope,
            service.modelAccountService,
            { mutable.value },
            authorized,
            monotonicMillis,
            ::reportSessionFailure,
            ::onAccountsChanged,
        )
    // Do not flash a portrait before we restore the workspace's confirmed switches.
    private val pendingSwitches = ConversationSwitches(hideChatReplyAvatar = true)
    val conversationSwitches: StateFlow<ConversationSwitches> =
        uiState
            .map { it.conversationOptions.value ?: pendingSwitches }
            .stateIn(viewModelScope, SharingStarted.Eagerly, pendingSwitches)
    val emailSubscription =
        EmailSubscriptionSettings(
            viewModelScope,
            service,
            identity,
            cache,
            authorized,
            ::reportSessionFailure,
            nowMillis,
            ::reportActionFailure,
        )
    val proactive =
        service.proactivePreferences?.let {
            ProactiveSettingsModel(
                viewModelScope,
                it,
                identity,
                cache,
                authorized,
                ::reportSessionFailure,
                ::reportActionFailure,
                nowMillis = nowMillis,
                onFeedSourcesChanged = onFeedSourcesChanged,
                clock = clock,
            )
        }
    val defaultModel =
        DefaultModelSettings(
            viewModelScope,
            service,
            identity,
            defaultModelStore,
            authorized,
            nowMillis = nowMillis,
            clock = clock,
        ) {
            reportSessionFailure(it, fromDefaultModel = true)
        }
    val builtInTools =
        service.builtInTools?.let {
            BuiltInToolsSettings(
                viewModelScope,
                it,
                identity,
                cache,
                authorized,
                ::reportSessionFailure,
                nowMillis = nowMillis,
                catalogClock = clock,
                notice = ::reportActionFailure,
            )
        }

    private var visible: SettingsDestination? = null
    private var conversationVisible = false

    private var settingsDebugObserved = false

    private val debugObserved: Boolean
        get() = settingsDebugObserved || conversationVisible

    val featureSwitches =
        FeatureSwitchSettings(
            viewModelScope,
            service,
            authorized,
            ::reportSessionFailure,
            ::reportActionFailure,
            ::applyFeatureSwitchStates,
            clock = clock,
        )

    val modelUsage =
        ModelUsageSettings(
            viewModelScope,
            service,
            authorized,
            ::reportSessionFailure,
            ::markUsageSubscriptionTokensDisabled,
            clock = clock,
        )

    val creditUsage: CreditUsageSettings =
        CreditUsageSettings(
            viewModelScope,
            service,
            authorized,
            ::reportSessionFailure,
            { creditBalance.revokeAdminAccess() },
            clock = clock,
        )

    val creditBalance: CreditBalanceSettings =
        CreditBalanceSettings(
            scope = viewModelScope,
            service = service,
            identity = identity,
            initialWorkspaceAdmin = initialWorkspaceAdmin,
            readWorkspaceAdmin = readWorkspaceAdmin,
            authorized = authorized,
            onSessionFailure = ::reportSessionFailure,
            onAdminAccessChanged = creditUsage::setAdmin,
            cache = cache,
            nowMillis = nowMillis,
            clock = clock,
        )

    private fun markUsageSubscriptionTokensDisabled() {
        if (!authorized()) return
        conversationOptionsRead?.cancel()
        conversationOptionsRead = null
        debugRestore?.cancel()
        debugRestore = null
        debugRestored = true
        val current = mutable.value.conversationOptions.value ?: ConversationSwitches()
        val updated = current.copy(usageSubscriptionTokens = false)
        val confirmed = ConfirmedSetting(updated, nowMillis())
        mutable.update {
            it.copy(conversationOptions = SettingsRead(confirmed.value, readAt = confirmed.readAt))
        }
        cache?.save(
            identity,
            WorkspaceSettingsResource.ConversationSwitches.cacheKey,
            ConversationSwitches.serializer(),
            confirmed,
        )
        workspaceFeatureSwitches?.markDisabled("usageSubscriptionTokens")
    }

    private fun applyFeatureSwitchStates(effective: Map<String, Boolean>) {
        if (!authorized()) return
        conversationOptionsRead?.cancel()
        conversationOptionsRead = null
        debugRestore?.cancel()
        debugRestore = null
        debugRestored = true
        if (visible != null) settingsDebugRefreshedForVisit = true
        if (conversationVisible) conversationDebugRefreshedForVisit = true
        val confirmed =
            ConfirmedSetting(conversationSwitches(effective.filterValues { it }.keys), nowMillis())
        if (!confirmed.value.usageSubscriptionTokens) modelUsage.clearUsage()
        mutable.update {
            it.copy(conversationOptions = SettingsRead(confirmed.value, readAt = confirmed.readAt))
        }
        cache?.save(
            identity,
            WorkspaceSettingsResource.ConversationSwitches.cacheKey,
            ConversationSwitches.serializer(),
            confirmed,
        )
        workspaceFeatureSwitches?.applyEffective(effective)
    }

    private var restore: Job? = null
    private var restored = cache == null
    private var debugRestore: Job? = null
    private var debugRestored = cache == null
    private var accountsRefreshAfterWrite = false
    private var conversationOptionsRead: Job? = null
    private var conversationOptionsReadToken: Any? = null
    private var settingsDebugRefreshedForVisit = false
    private var conversationDebugRefreshedForVisit = false

    private class PendingResetKey(val key: String, var baselineCredits: Long) {
        var replenishedSinceAttempt = false
    }

    private val pendingResetKeys = mutableMapOf<String, PendingResetKey>()
    private val switchingJobs = mutableMapOf<ModelAccountProvider, Job>()
    private val resettingJobs = mutableMapOf<String, Job>()

    private val accountsRead: CoalescedRead<List<ModelAccountSubscription>> =
        CoalescedRead(
            scope = viewModelScope,
            canRead = ::canReadAccounts,
            onStart = {
                mutable.update { current ->
                    current.copy(
                        accounts =
                            current.accounts.startingRead(
                                clock = clock,
                                stale = current.accounts.isStale(nowMillis()),
                            ),
                    )
                }
            },
            read = { service.recoverySubscriptions().subscriptions },
            onSuccess = { subscriptions ->
                val previousOrder =
                    mutable.value.accounts.value
                        .orEmpty()
                        .mapIndexed { index, item -> item.id to index }
                        .toMap()
                val ordered =
                    subscriptions
                        .filter { it.provider != null }
                        .sortedBy { previousOrder[it.id] ?: Int.MAX_VALUE }
                val readAt = nowMillis()
                reconcilePendingResetKeys(ordered)
                mutable.update { it.copy(accounts = SettingsRead(ordered, readAt = readAt)) }
                accountAccess.reconcileAccounts()
                cache?.save(
                    identity,
                    WorkspaceSettingsResource.Accounts.cacheKey,
                    accountsSerializer,
                    ConfirmedSetting(ordered, readAt),
                )
            },
            onFailure = { _, denied ->
                if (denied) {
                    accountsRefreshAfterWrite = false
                    cache?.save(
                        identity,
                        WorkspaceSettingsResource.Accounts.cacheKey,
                        accountsSerializer,
                        null,
                    )
                }
                mutable.update { it.copy(accounts = it.accounts.failedRead(denied)) }
                accountAccess.reconcileAccounts()
            },
            onFinish = {
                mutable.update { it.copy(accounts = it.accounts.withoutActiveRead()) }
            },
            onSessionFailure = ::reportSessionFailure,
        )

    init {
        viewModelScope.launch {
            realtimeInvalidations.collect { invalidation ->
                handleRealtimeInvalidation(invalidation)
            }
        }
        workspaceFeatureSwitches?.let { shared ->
            viewModelScope.launch {
                shared.snapshot
                    .map { snapshot ->
                        conversationSwitchKeys.associateWith { snapshot[it] }
                    }
                    .distinctUntilChanged()
                    .collect { switches ->
                        val debug = switches["_debug"]
                        val usage = switches["usageSubscriptionTokens"]
                        if (
                            !authorized() ||
                                !debugRestored ||
                                !debugObserved ||
                                visible == SettingsDestination.FeatureSwitches ||
                                conversationOptionsRead?.isActive == true
                        ) {
                            return@collect
                        }
                        if (switches.values.all { it == null }) return@collect
                        val current = mutable.value.conversationOptions
                        if (current.value == null && (debug == null || usage == null)) {
                            return@collect
                        }
                        val base = current.value ?: ConversationSwitches()
                        val next =
                            ConversationSwitches(
                                debug = debug ?: base.debug,
                                usageSubscriptionTokens = usage ?: base.usageSubscriptionTokens,
                                markdownHtmlPreview =
                                    switches["markdownHtmlPreview"] ?: base.markdownHtmlPreview,
                                googleAi = switches["_geminiAntigravity"] ?: base.googleAi,
                                chatForms = switches["chatForms"] ?: base.chatForms,
                                chatMediaGallery =
                                    switches["chatMediaGallery"] ?: base.chatMediaGallery,
                                composerVoiceOnly =
                                    switches["composerVoiceOnly"] ?: base.composerVoiceOnly,
                                hideChatReplyAvatar =
                                    switches["hideChatReplyAvatar"] ?: base.hideChatReplyAvatar,
                            )
                        if (current.value == next && !current.unavailable && !current.refreshing) {
                            return@collect
                        }
                        val confirmed = ConfirmedSetting(next, nowMillis())
                        if (!confirmed.value.usageSubscriptionTokens) modelUsage.clearUsage()
                        mutable.update {
                            it.copy(
                                conversationOptions =
                                    SettingsRead(confirmed.value, readAt = confirmed.readAt),
                            )
                        }
                        cache?.save(
                            identity,
                            WorkspaceSettingsResource.ConversationSwitches.cacheKey,
                            ConversationSwitches.serializer(),
                            confirmed,
                        )
                    }
            }
        }
    }

    fun visible(destination: SettingsDestination?, fromSettings: Boolean = false) {
        val observeSwitches =
            destination in switchVisibleDestinations ||
                (destination == SettingsDestination.ModelAccounts && fromSettings)
        if (visible == destination && settingsDebugObserved == observeSwitches) return
        visible = destination
        settingsDebugObserved = observeSwitches
        if (destination == null) {
            mutable.update { it.copy(actionFailures = emptyList()) }
        }
        if (destination != null && destination != SettingsDestination.ModelAccounts)
            accountAccess.dismiss()
        if (destination != SettingsDestination.ModelAccounts) {
            clearAccountRefreshFailure()
            accountsRefreshAfterWrite = false
            accountsRead.cancel()
        }
        creditBalance.visible(destination)
        if (!restored && restore == null && destination == SettingsDestination.ModelAccounts) {
            val job =
                viewModelScope.launch(start = CoroutineStart.LAZY) {
                    try {
                        val accounts =
                            restore(WorkspaceSettingsResource.Accounts, accountsSerializer)
                        if (!authorized()) return@launch
                        mutable.update { it.copy(accounts = accounts) }
                        restored = true
                        refresh()
                    } finally {
                        if (restore === currentCoroutineContext()[Job]) restore = null
                    }
                }
            restore = job
            job.start()
        }
        synchronizeConversationSwitches()
        refresh()
    }

    fun leaveSettings() {
        visible(null)
        accountAccess.dismiss()
        creditBalance.leaveSettings()
    }

    fun showConversation(visible: Boolean) {
        if (conversationVisible == visible) return
        conversationVisible = visible
        synchronizeConversationSwitches()
    }

    private fun synchronizeConversationSwitches() {
        if (visible == null) {
            settingsDebugRefreshedForVisit = false
        }
        if (!conversationVisible) {
            conversationDebugRefreshedForVisit = false
        }
        if (!debugObserved || visible == SettingsDestination.FeatureSwitches) {
            conversationOptionsRead?.cancel()
            conversationOptionsRead = null
        }
        if (!debugRestored && debugRestore == null && debugObserved) {
            val job =
                viewModelScope.launch(start = CoroutineStart.LAZY) {
                    try {
                        val conversationOptions =
                            restore(
                                WorkspaceSettingsResource.ConversationSwitches,
                                ConversationSwitches.serializer(),
                            )
                        if (!authorized()) return@launch
                        mutable.update { it.copy(conversationOptions = conversationOptions) }
                        debugRestored = true
                        refreshConversationSwitches()
                    } finally {
                        if (debugRestore === currentCoroutineContext()[Job]) debugRestore = null
                    }
                }
            debugRestore = job
            job.start()
        }
        refreshConversationSwitches()
    }

    private fun reportActionFailure(notice: SettingsNotice) {
        if (visible == null) return
        val receipt = FeedbackReceipt(notice)
        mutable.update { it.copy(actionFailures = it.actionFailures + receipt) }
    }

    fun dismissActionFailure(receipt: FeedbackReceipt<SettingsNotice>) {
        mutable.update { it.copy(actionFailures = it.actionFailures - receipt) }
    }

    fun dismissRefreshFailure(failure: SettingsRefreshFailure) {
        mutable.update {
            if (it.accounts.refreshFailure === failure) {
                it.copy(accounts = it.accounts.copy(refreshFailure = null))
            } else it
        }
    }

    private suspend fun <T> restore(
        resource: WorkspaceSettingsResource,
        serializer: KSerializer<T>,
    ): SettingsRead<T> {
        val confirmed =
            cache?.load(identity, resource.cacheKey, serializer) ?: return SettingsRead()
        return SettingsRead(confirmed.value, readAt = confirmed.readAt)
    }

    private fun canRead() = restored && authorized()

    private fun canReadAccounts() =
        canRead() &&
            visible == SettingsDestination.ModelAccounts &&
            mutable.value.switching.isEmpty() &&
            mutable.value.resetting.isEmpty()

    private fun canReadDebug() = debugRestored && authorized()

    private fun refreshConversationSwitches() {
        if (!canReadDebug()) return
        if (visible == SettingsDestination.FeatureSwitches) return
        val settingsNeedsRefresh = settingsDebugObserved && !settingsDebugRefreshedForVisit
        val conversationNeedsRefresh = conversationVisible && !conversationDebugRefreshedForVisit
        if (!settingsNeedsRefresh && !conversationNeedsRefresh) return
        if (conversationOptionsRead?.isActive == true) return
        val job =
            viewModelScope.launch(start = CoroutineStart.LAZY) {
                try {
                    readConversationSwitches()
                    currentCoroutineContext().ensureActive()
                    if (authorized()) {
                        if (settingsDebugObserved) settingsDebugRefreshedForVisit = true
                        if (conversationVisible) conversationDebugRefreshedForVisit = true
                    }
                } finally {
                    if (conversationOptionsRead === currentCoroutineContext()[Job])
                        conversationOptionsRead = null
                }
            }
        conversationOptionsRead = job
        job.start()
    }

    private fun handleRealtimeInvalidation(invalidation: WorkspaceSettingsRealtimeInvalidation) {
        if (!authorized()) return
        val billing = invalidation.billing || invalidation.resync
        val runModels = invalidation.runModels || invalidation.resync
        if (billing || invalidation.creditUsage) {
            creditBalance.refreshOnCreditInvalidation(billing)
            creditUsage.refreshIfVisible()
        }
        if (billing) {
            if (invalidation.resync) builtInTools?.refresh() else builtInTools?.invalidateBilling()
        }
        if (invalidation.defaultImageModel && !invalidation.resync) {
            builtInTools?.invalidateImagePreference()
        }
        if (billing || runModels) {
            refreshAccounts(AccountsRefreshMode.Refresh)
            defaultModel.invalidateRealtime(
                preferenceChanged = invalidation.defaultModel || invalidation.resync,
            )
            modelUsage.refreshIfVisible()
        } else if (invalidation.defaultModel) defaultModel.invalidatePreference()
    }

    private fun refresh() {
        if (!canRead()) return
        refreshAccounts()
    }

    private fun onAccountsChanged(removedId: String?) {
        if (removedId != null) {
            pendingResetKeys.remove(removedId)
            mutable.update {
                it.copy(
                    accounts =
                        it.accounts.copy(
                            value =
                                it.accounts.value?.filterNot { account -> account.id == removedId },
                        ),
                )
            }
            saveCachedAccounts()
        }
        // A read started on browser return can predate the authorization receipt.
        refreshAccounts(AccountsRefreshMode.Replace)
        defaultModel.accountsChanged()
    }

    private fun refreshAccounts(mode: AccountsRefreshMode = AccountsRefreshMode.Join) {
        if (!canRead() || visible != SettingsDestination.ModelAccounts) {
            if (mode == AccountsRefreshMode.Replace) accountsRead.cancel()
            return
        }
        if (mutable.value.switching.isNotEmpty() || mutable.value.resetting.isNotEmpty()) {
            if (mode == AccountsRefreshMode.Replace) accountsRead.cancel()
            accountsRefreshAfterWrite = true
            return
        }
        accountsRefreshAfterWrite = false
        when (mode) {
            AccountsRefreshMode.Join -> accountsRead.join()
            AccountsRefreshMode.Refresh -> accountsRead.refresh()
            AccountsRefreshMode.Replace -> accountsRead.replace()
        }
    }

    private fun deferAccountsRefreshForWrite() {
        if (accountsRead.running) {
            accountsRefreshAfterWrite = true
            accountsRead.cancel()
        }
    }

    private fun resumeDeferredAccountsRefresh(active: Boolean) {
        if (
            active &&
                authorized() &&
                accountsRefreshAfterWrite &&
                mutable.value.switching.isEmpty() &&
                mutable.value.resetting.isEmpty()
        ) {
            accountsRefreshAfterWrite = false
            refreshAccounts()
        }
    }

    private fun clearAccountRefreshFailure() {
        mutable.update { it.copy(accounts = it.accounts.copy(refreshFailure = null)) }
    }

    fun activate(accountId: String) {
        val state = mutable.value
        val account = state.accounts.value?.find { it.id == accountId } ?: return
        val provider = account.provider ?: return
        if (
            !authorized() ||
                accountAccess.prompt.value != null ||
                account.isActive == true ||
                account.needsReconnect ||
                provider in state.switching
        )
            return

        mutable.update { latest ->
            latest.copy(switching = latest.switching + (provider to accountId))
        }
        deferAccountsRefreshForWrite()
        val job =
            viewModelScope.launch(start = CoroutineStart.LAZY) {
                try {
                    val reply =
                        retryUnexecutedWrite(canWrite = authorized) {
                            service.activateModelAccount(accountId)
                        }
                    currentCoroutineContext().ensureActive()
                    if (!authorized()) return@launch
                    if (reply.id != accountId || reply.isActive != true)
                        throw ApiFailure.IncompatibleResponse()
                    mutable.update { latest ->
                        latest.copy(
                            accounts =
                                latest.accounts.copy(
                                    value =
                                        latest.accounts.value?.map {
                                            if (it.provider == provider)
                                                it.copy(isActive = it.id == accountId)
                                            else it
                                        },
                                ),
                            switching = latest.switching - provider,
                        )
                    }
                    saveCachedAccounts()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    reportSessionFailure(error)
                    if (!authorized()) return@launch
                    mutable.update { it.copy(switching = it.switching - provider) }
                    reportActionFailure(SettingsNotice.ModelAccountSwitchFailed)
                } finally {
                    if (switchingJobs[provider] === currentCoroutineContext()[Job]) {
                        switchingJobs.remove(provider)
                    }
                    mutable.update {
                        if (provider in it.switching) it.copy(switching = it.switching - provider)
                        else it
                    }
                    resumeDeferredAccountsRefresh(currentCoroutineContext().isActive)
                }
            }
        switchingJobs[provider] = job
        job.start()
    }

    fun reset(reviewed: ModelAccountSubscription) {
        val state = mutable.value
        val account = state.accounts.value?.find { it.matchesReviewedAccount(reviewed) } ?: return
        val accountId = account.id
        val provider = account.provider ?: return
        val availableCredits = account.availableResetCredits() ?: return
        if (
            !authorized() ||
                accountAccess.prompt.value != null ||
                accountId in state.resetting ||
                state.switching[provider] == accountId
        )
            return

        val pending =
            pendingResetKeys.getOrPut(accountId) {
                PendingResetKey(UUID.randomUUID().toString(), availableCredits)
            }
        mutable.update { latest -> latest.copy(resetting = latest.resetting + accountId) }
        deferAccountsRefreshForWrite()
        val job =
            viewModelScope.launch(start = CoroutineStart.LAZY) {
                var shouldRefresh = false
                try {
                    val result =
                        retryUnexecutedWrite(canWrite = authorized) {
                            service.resetSubscription(accountId, pending.key)
                        }
                    currentCoroutineContext().ensureActive()
                    if (!authorized()) return@launch
                    pendingResetKeys.remove(accountId)
                    shouldRefresh = true
                    when (result.outcome) {
                        SubscriptionResetOutcome.RESET ->
                            updateAccountResetCredits(accountId, availableCredits - 1L)
                        SubscriptionResetOutcome.ALREADYREDEEMED -> {
                            if (!pending.replenishedSinceAttempt)
                                updateAccountResetCredits(accountId, availableCredits - 1L)
                        }
                        SubscriptionResetOutcome.NOTHINGTORESET -> {
                            reportActionFailure(SettingsNotice.ModelAccountResetNothingToReset)
                        }
                        SubscriptionResetOutcome.NOCREDIT -> {
                            updateAccountResetCredits(accountId, 0L)
                            reportActionFailure(SettingsNotice.ModelAccountResetNoCredit)
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    reportSessionFailure(error)
                    if (!authorized()) return@launch
                    if (error is ApiFailure.Http && error.status == 404) {
                        pendingResetKeys.remove(accountId)
                        shouldRefresh = true
                    } else if (!error.writeDidNotExecute()) {
                        // This retry may have spent one of the replenished credits.
                        pending.baselineCredits = availableCredits
                        pending.replenishedSinceAttempt = false
                    }
                    reportActionFailure(SettingsNotice.ModelAccountResetFailed)
                } finally {
                    if (resettingJobs[accountId] === currentCoroutineContext()[Job]) {
                        resettingJobs.remove(accountId)
                    }
                    mutable.update { it.copy(resetting = it.resetting - accountId) }
                    if (shouldRefresh) accountsRefreshAfterWrite = true
                    resumeDeferredAccountsRefresh(currentCoroutineContext().isActive)
                }
            }
        resettingJobs[accountId] = job
        job.start()
    }

    private fun updateAccountResetCredits(accountId: String, credits: Long) {
        mutable.update { latest ->
            latest.copy(
                accounts =
                    latest.accounts.copy(
                        value =
                            latest.accounts.value?.map {
                                if (it.id == accountId) {
                                    it.copy(
                                        subscriptionResetCredits = credits,
                                        subscriptionResetCreditsNextExpiresAt =
                                            if (credits == 0L) null
                                            else it.subscriptionResetCreditsNextExpiresAt,
                                    )
                                } else it
                            },
                    ),
            )
        }
        saveCachedAccounts()
    }

    private fun reconcilePendingResetKeys(
        accounts: List<ModelAccountSubscription>,
    ) {
        if (pendingResetKeys.isEmpty()) return
        val byId = accounts.associateBy { it.id }
        val inFlight = mutable.value.resetting
        pendingResetKeys.entries.removeAll { (id, pending) ->
            if (id in inFlight) return@removeAll false
            val freshCredits = byId[id]?.availableResetCredits() ?: return@removeAll true
            // A later read can return to the baseline without another reset attempt.
            if (freshCredits > pending.baselineCredits) pending.replenishedSinceAttempt = true
            freshCredits < pending.baselineCredits
        }
    }

    private fun saveCachedAccounts() {
        val accounts = mutable.value.accounts
        val values = accounts.value
        val readAt = accounts.readAt
        if (values != null && readAt != null) {
            cache?.save(
                identity,
                WorkspaceSettingsResource.Accounts.cacheKey,
                accountsSerializer,
                ConfirmedSetting(values, readAt),
            )
        }
    }

    private fun publishConversationOptions(data: SettingsRead<ConversationSwitches>) {
        if (data.value?.usageSubscriptionTokens == false || data.initialFailure) {
            modelUsage.clearUsage()
        }
        mutable.update { it.copy(conversationOptions = data) }
    }

    private suspend fun readConversationSwitches() {
        val token = Any()
        conversationOptionsReadToken = token
        try {
            val before = mutable.value.conversationOptions
            publishConversationOptions(
                (if (before.initialFailure) SettingsRead() else before).copy(
                    refreshing = before.value != null && before.isStale(nowMillis()),
                    initialReadStartedAt =
                        if (before.value == null) markContentReadStart(clock) else null,
                ),
            )
            try {
                val data =
                    readWithBoundedRetry(::canReadDebug) {
                        conversationSwitches(
                            workspaceFeatureSwitches?.read()
                                ?: service.featureSwitches().enabled.toSet(),
                        )
                    }
                currentCoroutineContext().ensureActive()
                if (authorized()) {
                    val readAt = nowMillis()
                    publishConversationOptions(SettingsRead(data, readAt = readAt))
                    cache?.save(
                        identity,
                        WorkspaceSettingsResource.ConversationSwitches.cacheKey,
                        ConversationSwitches.serializer(),
                        ConfirmedSetting(data, readAt),
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                reportSessionFailure(error)
                if (!authorized()) return
                val current = mutable.value.conversationOptions
                val accessDenied = error.isAccessDeniedFailure()
                if (accessDenied) {
                    cache?.save(
                        identity,
                        WorkspaceSettingsResource.ConversationSwitches.cacheKey,
                        ConversationSwitches.serializer(),
                        null,
                    )
                }
                val value = current.value.takeUnless { accessDenied }
                publishConversationOptions(
                    SettingsRead(
                        value,
                        unavailable = true,
                        readAt = current.readAt.takeIf { value != null },
                    ),
                )
            }
        } finally {
            if (conversationOptionsReadToken === token) {
                conversationOptionsReadToken = null
                publishConversationOptions(mutable.value.conversationOptions.withoutActiveRead())
            }
        }
    }

    private fun reportSessionFailure(
        error: Exception,
        fromDefaultModel: Boolean = false,
    ) {
        if (error.isUnauthenticatedFailure()) {
            if (!fromDefaultModel) defaultModel.evictCatalogOptions()
            builtInTools?.evictCatalog()
            modelUsage.evictSnapshots()
            creditBalance.evictSnapshots()
            creditUsage.evictSnapshots()
        }
        if (error.isWorkspaceSessionFailure()) onSessionFailure(error)
        if (!authorized()) {
            synchronizeAfterSessionFailure()
        }
    }

    private fun synchronizeAfterSessionFailure() {
        if (authorized()) return
        accountAccess.dismiss()
        accountsRefreshAfterWrite = false
        settingsDebugRefreshedForVisit = false
        conversationDebugRefreshedForVisit = false
        val retiringRestore = restore
        restore = null
        val retiringDebugRestore = debugRestore
        debugRestore = null
        accountsRead.cancel()
        val retiringConversationSwitches = conversationOptionsRead
        conversationOptionsRead = null
        conversationOptionsReadToken = null
        val retiringSwitches = switchingJobs.values.toList()
        switchingJobs.clear()
        val retiringResets = resettingJobs.values.toList()
        resettingJobs.clear()
        mutable.update { current ->
            val accounts = current.accounts.withoutActiveRead()
            val conversationOptions = current.conversationOptions.withoutActiveRead()
            if (
                accounts == current.accounts &&
                    conversationOptions == current.conversationOptions &&
                    current.switching.isEmpty() &&
                    current.resetting.isEmpty()
            ) {
                current
            } else {
                current.copy(
                    accounts = accounts,
                    conversationOptions = conversationOptions,
                    switching = emptyMap(),
                    resetting = emptySet(),
                )
            }
        }
        retiringRestore?.cancel()
        retiringDebugRestore?.cancel()
        retiringConversationSwitches?.cancel()
        retiringSwitches.forEach(Job::cancel)
        retiringResets.forEach(Job::cancel)
        emailSubscription.synchronizeAfterSessionFailure()
        proactive?.synchronizeAfterSessionFailure()
        defaultModel.synchronizeAfterSessionFailure()
        builtInTools?.synchronizeAfterSessionFailure()
        featureSwitches.synchronizeAfterSessionFailure()
        modelUsage.synchronizeAfterSessionFailure()
        creditBalance.synchronizeAfterSessionFailure()
        creditUsage.synchronizeAfterSessionFailure()
    }
}

internal fun <T> SettingsRead<T>.withoutActiveRead(): SettingsRead<T> =
    if (refreshing || initialReadStartedAt != null) {
        copy(refreshing = false, initialReadStartedAt = null)
    } else this

internal fun <T> SettingsRead<T>.startingRead(
    clock: TimeSource,
    stale: Boolean,
    keepFailure: Boolean = false,
): SettingsRead<T> =
    copy(
        unavailable = keepFailure && value != null && unavailable,
        refreshFailure = if (keepFailure) refreshFailure else null,
        refreshing = value != null && stale,
        initialReadStartedAt =
            if (value == null) initialReadStartedAt ?: markContentReadStart(clock) else null,
    )

internal fun <T> SettingsRead<T>.failedRead(
    denied: Boolean,
    notice: () -> SettingsRefreshFailure? = ::SettingsRefreshFailure,
): SettingsRead<T> =
    if (denied || value == null) SettingsRead(unavailable = true)
    else SettingsRead(value, unavailable = true, readAt = readAt, refreshFailure = notice())
