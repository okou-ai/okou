package ai.okou.android.settings

import ai.okou.android.FeedbackReceipt
import ai.okou.android.MemoryReadState
import ai.okou.android.MemorySnapshotClock
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.isAccessDeniedFailure
import ai.okou.android.api.isUnauthenticatedFailure
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.readWithBoundedRetry
import ai.okou.android.api.retryUnexecutedWrite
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

class SettingsRefreshFailure(val order: Long = nextPaneFeedbackOrder())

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
)

private fun conversationSwitches(enabled: Set<String>) =
    ConversationSwitches(
        debug = "_debug" in enabled,
        usageSubscriptionTokens = "usageSubscriptionTokens" in enabled,
        markdownHtmlPreview = "markdownHtmlPreview" in enabled,
        googleAi = "_geminiAntigravity" in enabled,
        chatForms = "chatForms" in enabled,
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
    val conversationSwitches: StateFlow<ConversationSwitches> =
        uiState
            .map { it.conversationOptions.value ?: ConversationSwitches() }
            .stateIn(viewModelScope, SharingStarted.Eagerly, ConversationSwitches())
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
                clock = monotonicTimeSource(monotonicMillis),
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
            clock = monotonicTimeSource(monotonicMillis),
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
                { error -> reportSessionFailure(error, fromBuiltInTools = true) },
                nowMillis = nowMillis,
                catalogClock = monotonicTimeSource(monotonicMillis),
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
            clock = monotonicTimeSource(monotonicMillis),
        )

    val modelUsage =
        ModelUsageSettings(
            viewModelScope,
            service,
            authorized,
            ::reportSessionFailure,
            ::markUsageSubscriptionTokensDisabled,
            clock = monotonicTimeSource(monotonicMillis),
        )

    val creditUsage: CreditUsageSettings =
        CreditUsageSettings(
            viewModelScope,
            service,
            authorized,
            ::reportSessionFailure,
            { creditBalance.revokeAdminAccess() },
            clock = monotonicTimeSource(monotonicMillis),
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
            clock = monotonicTimeSource(monotonicMillis),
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
    private var accountsRead: Job? = null
    private var accountsRefreshRequested = false
    private var conversationOptionsRead: Job? = null
    private var settingsDebugRefreshedForVisit = false
    private var conversationDebugRefreshedForVisit = false

    private data class PendingResetKey(val key: String, val baselineCredits: Long)

    private val refreshTokens = mutableMapOf<WorkspaceSettingsResource, Any>()
    private val pendingResetKeys = mutableMapOf<String, PendingResetKey>()
    private val switchingJobs = mutableMapOf<ModelAccountProvider, Job>()
    private val resettingJobs = mutableMapOf<String, Job>()

    init {
        viewModelScope.launch {
            realtimeInvalidations.collect { invalidation ->
                handleRealtimeInvalidation(invalidation)
            }
        }
        workspaceFeatureSwitches?.let { shared ->
            viewModelScope.launch {
                shared.snapshot
                    .map {
                        listOf(
                            it["_debug"],
                            it["usageSubscriptionTokens"],
                            it["markdownHtmlPreview"],
                            it["_geminiAntigravity"],
                            it["chatForms"],
                        )
                    }
                    .distinctUntilChanged()
                    .collect { (debug, usage, htmlPreview, googleAi, chatForms) ->
                        if (
                            !authorized() ||
                                !debugRestored ||
                                !debugObserved ||
                                visible == SettingsDestination.FeatureSwitches ||
                                conversationOptionsRead?.isActive == true
                        ) {
                            return@collect
                        }
                        if (
                            debug == null &&
                                usage == null &&
                                htmlPreview == null &&
                                googleAi == null &&
                                chatForms == null
                        )
                            return@collect
                        val current = mutable.value.conversationOptions
                        if (current.value == null && (debug == null || usage == null)) {
                            return@collect
                        }
                        val base = current.value ?: ConversationSwitches()
                        val next =
                            ConversationSwitches(
                                debug = debug ?: base.debug,
                                usageSubscriptionTokens = usage ?: base.usageSubscriptionTokens,
                                markdownHtmlPreview = htmlPreview ?: base.markdownHtmlPreview,
                                googleAi = googleAi ?: base.googleAi,
                                chatForms = chatForms ?: base.chatForms,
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
            accountsRefreshRequested = false
            accountsRead?.cancel()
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
                    read(
                        WorkspaceSettingsResource.ConversationSwitches,
                        ConversationSwitches.serializer(),
                        {
                            conversationSwitches(
                                workspaceFeatureSwitches?.read()
                                    ?: service.featureSwitches().enabled.toSet(),
                            )
                        },
                        { mutable.value.conversationOptions },
                        canContinue = ::canReadDebug,
                    ) { data ->
                        if (data.value?.usageSubscriptionTokens == false || data.initialFailure) {
                            modelUsage.clearUsage()
                        }
                        mutable.update { it.copy(conversationOptions = data) }
                    }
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
        if (!billing && !runModels) return
        if (billing) {
            creditBalance.refreshOnBillingInvalidation()
            creditUsage.refreshIfVisible()
        }
        builtInTools?.invalidateRealtime(
            billing = invalidation.billing,
            resync = invalidation.resync,
        )
        if (billing || runModels) {
            if (canRead() && visible == SettingsDestination.ModelAccounts) {
                refreshAccounts(forceRefresh = true)
            }
            defaultModel.invalidateRealtime()
            modelUsage.refreshIfVisible()
        }
    }

    private fun refresh() {
        if (!canRead()) return
        refreshAccounts()
    }

    private fun onAccountsChanged(removedId: String?) {
        // A read started on browser return can predate the authorization receipt.
        accountsRead?.cancel()
        accountsRead = null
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
        refreshAccounts()
        defaultModel.accountsChanged()
    }

    private fun refreshAccounts(forceRefresh: Boolean = false) {
        if (visible != SettingsDestination.ModelAccounts) return
        if (mutable.value.switching.isNotEmpty() || mutable.value.resetting.isNotEmpty()) {
            accountsRefreshRequested = true
            return
        }
        if (accountsRead?.isActive == true) {
            if (forceRefresh) accountsRefreshRequested = true
            return
        }
        accountsRefreshRequested = false
        val job =
            viewModelScope.launch(start = CoroutineStart.LAZY) {
                try {
                    clearAccountRefreshFailure()
                    read(
                        WorkspaceSettingsResource.Accounts,
                        accountsSerializer,
                        {
                            val subscriptions = service.recoverySubscriptions().subscriptions
                            val previousOrder =
                                mutable.value.accounts.value
                                    .orEmpty()
                                    .mapIndexed { index, item -> item.id to index }
                                    .toMap()
                            subscriptions
                                .filter { it.provider != null }
                                .sortedBy {
                                    previousOrder[it.id] ?: Int.MAX_VALUE
                                }
                        },
                        { mutable.value.accounts },
                        onConfirmed = ::reconcilePendingResetKeys,
                        onAccessDenied = { accountsRefreshRequested = false },
                    ) { data ->
                        mutable.update { it.copy(accounts = data) }
                        accountAccess.reconcileAccounts()
                    }
                } finally {
                    if (accountsRead === currentCoroutineContext()[Job]) {
                        accountsRead = null
                        if (
                            currentCoroutineContext().isActive &&
                                mutable.value.switching.isEmpty() &&
                                mutable.value.resetting.isEmpty()
                        ) {
                            val rerun =
                                accountsRefreshRequested &&
                                    canRead() &&
                                    visible == SettingsDestination.ModelAccounts
                            accountsRefreshRequested = false
                            if (rerun) refreshAccounts()
                        }
                    }
                }
            }
        accountsRead = job
        job.start()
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
        val refresh = accountsRead
        if (refresh?.isActive == true) {
            accountsRefreshRequested = true
            refresh.cancel()
        }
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
                    if (
                        currentCoroutineContext().isActive &&
                            authorized() &&
                            accountsRefreshRequested &&
                            mutable.value.switching.isEmpty() &&
                            mutable.value.resetting.isEmpty()
                    ) {
                        accountsRefreshRequested = false
                        refreshAccounts()
                    }
                }
            }
        switchingJobs[provider] = job
        job.start()
    }

    fun reset(accountId: String) {
        val state = mutable.value
        val account = state.accounts.value?.find { it.id == accountId } ?: return
        val provider = account.provider ?: return
        val baselineCredits = account.availableResetCredits() ?: return
        if (
            !authorized() ||
                accountAccess.prompt.value != null ||
                accountId in state.resetting ||
                state.switching[provider] == accountId
        )
            return

        val pending =
            pendingResetKeys.getOrPut(accountId) {
                PendingResetKey(UUID.randomUUID().toString(), baselineCredits)
            }
        mutable.update { latest -> latest.copy(resetting = latest.resetting + accountId) }
        val refresh = accountsRead
        if (refresh?.isActive == true) {
            accountsRefreshRequested = true
            refresh.cancel()
        }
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
                        SubscriptionResetOutcome.RESET,
                        SubscriptionResetOutcome.ALREADYREDEEMED -> {
                            updateAccountResetCredits(accountId) { current ->
                                val decremented = (pending.baselineCredits - 1L).coerceAtLeast(0L)
                                if (current != null) minOf(current, decremented) else decremented
                            }
                            saveCachedAccounts()
                        }
                        SubscriptionResetOutcome.NOTHINGTORESET -> {
                            reportActionFailure(SettingsNotice.ModelAccountResetNothingToReset)
                        }
                        SubscriptionResetOutcome.NOCREDIT -> {
                            updateAccountResetCredits(accountId) { 0L }
                            saveCachedAccounts()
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
                    }
                    reportActionFailure(SettingsNotice.ModelAccountResetFailed)
                } finally {
                    if (resettingJobs[accountId] === currentCoroutineContext()[Job]) {
                        resettingJobs.remove(accountId)
                    }
                    mutable.update { it.copy(resetting = it.resetting - accountId) }
                    if (shouldRefresh) accountsRefreshRequested = true
                    if (
                        currentCoroutineContext().isActive &&
                            authorized() &&
                            accountsRefreshRequested &&
                            mutable.value.switching.isEmpty() &&
                            mutable.value.resetting.isEmpty()
                    ) {
                        accountsRefreshRequested = false
                        refreshAccounts()
                    }
                }
            }
        resettingJobs[accountId] = job
        job.start()
    }

    private fun updateAccountResetCredits(accountId: String, next: (Long?) -> Long) {
        mutable.update { latest ->
            latest.copy(
                accounts =
                    latest.accounts.copy(
                        value =
                            latest.accounts.value?.map {
                                if (it.id == accountId) {
                                    val credits = next(it.subscriptionResetCredits)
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
    }

    private fun reconcilePendingResetKeys(
        accounts: List<ModelAccountSubscription>,
    ) {
        if (pendingResetKeys.isEmpty()) return
        val byId = accounts.associateBy { it.id }
        val inFlight = mutable.value.resetting
        pendingResetKeys.entries.removeAll { (id, pending) ->
            if (id in inFlight) return@removeAll false
            val freshCredits = byId[id]?.availableResetCredits()
            freshCredits == null || freshCredits < pending.baselineCredits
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

    private suspend fun <T : Any> read(
        resource: WorkspaceSettingsResource,
        serializer: KSerializer<T>,
        fetch: suspend () -> T,
        state: () -> SettingsRead<T>,
        canContinue: () -> Boolean = ::canRead,
        onConfirmed: (T) -> Unit = {},
        onAccessDenied: () -> Unit = {},
        publish: (SettingsRead<T>) -> Unit,
    ) {
        val token = Any()
        refreshTokens[resource] = token
        try {
            val before = state()
            publish(
                (if (before.initialFailure) SettingsRead() else before).copy(
                    refreshing = before.value != null && before.isStale(nowMillis()),
                    initialReadStartedAt =
                        if (before.value == null)
                            markContentReadStart(monotonicTimeSource(monotonicMillis))
                        else null,
                ),
            )
            try {
                val data = readWithBoundedRetry(canContinue) { fetch() }
                currentCoroutineContext().ensureActive()
                if (authorized()) {
                    val readAt = nowMillis()
                    onConfirmed(data)
                    publish(SettingsRead(data, readAt = readAt))
                    cache?.save(
                        identity,
                        resource.cacheKey,
                        serializer,
                        ConfirmedSetting(data, readAt),
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                reportSessionFailure(error)
                if (!authorized()) return
                val current = state()
                val accessDenied = error.isAccessDeniedFailure()
                if (accessDenied) {
                    onAccessDenied()
                    cache?.save(identity, resource.cacheKey, serializer, null)
                }
                val value = current.value.takeUnless { accessDenied }
                val refreshFailure =
                    if (
                        value != null &&
                            resource == WorkspaceSettingsResource.Accounts &&
                            visible == SettingsDestination.ModelAccounts
                    )
                        SettingsRefreshFailure()
                    else null
                publish(
                    SettingsRead(
                        value,
                        unavailable = true,
                        readAt = current.readAt.takeIf { value != null },
                        refreshFailure = refreshFailure,
                    ),
                )
            }
        } finally {
            if (refreshTokens[resource] === token) {
                refreshTokens.remove(resource)
                publish(state().copy(refreshing = false, initialReadStartedAt = null))
            }
        }
    }

    private fun reportSessionFailure(
        error: Exception,
        fromDefaultModel: Boolean = false,
        fromBuiltInTools: Boolean = false,
    ) {
        if (error.isUnauthenticatedFailure()) {
            if (!fromDefaultModel) defaultModel.evictCatalogOptions()
            if (!fromBuiltInTools) builtInTools?.evictCatalog()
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
        accountsRefreshRequested = false
        settingsDebugRefreshedForVisit = false
        conversationDebugRefreshedForVisit = false
        val retiringRestore = restore
        restore = null
        val retiringDebugRestore = debugRestore
        debugRestore = null
        val retiringAccounts = accountsRead
        accountsRead = null
        val retiringConversationSwitches = conversationOptionsRead
        conversationOptionsRead = null
        val retiringSwitches = switchingJobs.values.toList()
        switchingJobs.clear()
        val retiringResets = resettingJobs.values.toList()
        resettingJobs.clear()
        refreshTokens.clear()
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
        retiringAccounts?.cancel()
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

internal fun <T> MemoryReadState<T>.toSettingsRead(
    previous: SettingsRefreshFailure? = null,
): SettingsRead<T> =
    SettingsRead(
        value = value,
        unavailable = unavailable,
        refreshing = refreshing,
        refreshFailure =
            refreshFailureOrder?.let { order ->
                if (previous?.order == order) previous else SettingsRefreshFailure(order)
            },
        initialReadStartedAt = initialReadStartedAt,
    )

internal fun <T> SettingsRead<T>.startingRead(
    clock: TimeSource,
    stale: Boolean,
    keepFailure: Boolean = false,
): SettingsRead<T> =
    copy(
        unavailable = keepFailure && value != null && unavailable,
        refreshFailure = if (keepFailure) refreshFailure else null,
        refreshing = value != null && stale,
        initialReadStartedAt = if (value == null) markContentReadStart(clock) else null,
    )

internal fun <T> SettingsRead<T>.failedRead(
    denied: Boolean,
    notice: () -> SettingsRefreshFailure? = ::SettingsRefreshFailure,
): SettingsRead<T> =
    if (denied || value == null) SettingsRead(unavailable = true)
    else SettingsRead(value, unavailable = true, readAt = readAt, refreshFailure = notice())
