package ai.okou.android.settings

import ai.okou.android.FeedbackReceipt
import ai.okou.android.MemorySnapshotClock
import ai.okou.android.TimedLruSnapshots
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
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonIgnoreUnknownKeys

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
)

private fun conversationSwitches(enabled: Set<String>) =
    ConversationSwitches(
        debug = "_debug" in enabled,
        usageSubscriptionTokens = "usageSubscriptionTokens" in enabled,
        markdownHtmlPreview = "markdownHtmlPreview" in enabled,
    )

private val switchVisibleDestinations =
    setOf(
        SettingsDestination.Overview,
        SettingsDestination.Instructions,
        SettingsDestination.ModelUsage,
        SettingsDestination.DeveloperOptions,
        SettingsDestination.FeatureSwitches,
    )

private val creditBalanceDestinations =
    setOf(
        SettingsDestination.CreditBalance,
        SettingsDestination.MemberCreditBalances,
    )

private val adminMemberDestinations =
    setOf(
        SettingsDestination.CreditBalance,
        SettingsDestination.MemberCreditBalances,
        SettingsDestination.CreditUsage,
    )

private val accountsSerializer = ListSerializer(ModelAccountSubscription.serializer())

private enum class WorkspaceSettingsResource(val cacheKey: String) {
    Accounts("accounts"),
    UsagePack("usage-pack-v2"),
    WorkspaceCredits("workspace-credits-v2"),
    ConversationSwitches("conversation-switches"),
}

@OptIn(ExperimentalSerializationApi::class)
@JsonIgnoreUnknownKeys
@Serializable
data class WorkspaceCreditSummary(
    val credits: Double,
    val creditBreakdown: List<WorkspaceCreditBreakdownItem>,
    val tier: String = "",
    val autoRecharge: WorkspaceAutoRechargeSummary? = null,
    val creditGrants: List<WorkspaceCreditGrant> = emptyList(),
)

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
    FeatureSwitchRefreshFailed,
}

data class WorkspaceSettingsState(
    val accounts: SettingsRead<List<ModelAccountSubscription>> = SettingsRead(),
    val usagePack: SettingsRead<UsagePackCredits> = SettingsRead(),
    val workspaceCredits: SettingsRead<WorkspaceCreditSummary> = SettingsRead(),
    val orgMembers: SettingsRead<List<WorkspaceMemberProfile>> = SettingsRead(),
    val conversationOptions: SettingsRead<ConversationSwitches> = SettingsRead(),
    val creditRefreshFailure: SettingsRefreshFailure? = null,
    val showWorkspaceCredits: Boolean = false,
    val switching: Map<ModelAccountProvider, String> = emptyMap(),
    val resetting: Set<String> = emptySet(),
    val actionFailures: List<FeedbackReceipt<SettingsNotice>> = emptyList(),
) {
    val showMemberCreditBalances: Boolean
        get() =
            showWorkspaceCredits &&
                usagePack.value?.memberCredits != null &&
                (orgMembers.value?.size ?: 0) > 1
}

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
    private val readWorkspaceAdmin: suspend () -> Boolean,
    private val authorized: () -> Boolean,
    private val onSessionFailure: (Exception) -> Unit,
    private val cache: WorkspaceSettingsCache? = null,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val monotonicMillis: () -> Long = MemorySnapshotClock::nowMillis,
    onFeedSourcesChanged: () -> Unit = {},
    private val workspaceFeatureSwitches: WorkspaceFeatureSwitches? = null,
    realtimeInvalidations: Flow<WorkspaceSettingsRealtimeInvalidation> = emptyFlow(),
) : ViewModel() {
    private val mutable =
        MutableStateFlow(WorkspaceSettingsState(showWorkspaceCredits = initialWorkspaceAdmin))
    val uiState = mutable.asStateFlow()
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

    private val settingsDebugObserved: Boolean
        get() = visible in switchVisibleDestinations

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

    val creditUsage =
        CreditUsageSettings(
            viewModelScope,
            service,
            authorized,
            ::reportSessionFailure,
            ::handleAdminAccessRevoked,
            clock = monotonicTimeSource(monotonicMillis),
        )

    private val orgMembersClock = monotonicTimeSource(monotonicMillis)
    private val orgMembersSnapshots =
        TimedLruSnapshots<Unit, List<WorkspaceMemberProfile>>(
            capacity = 1,
            clock = orgMembersClock,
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
    private var usagePackRead: Job? = null
    private var usagePackRefreshRequested = false
    private var workspaceCreditsRead: Job? = null
    private var workspaceCreditsRefreshRequested = false
    private var orgMembersRead: Job? = null
    private var orgMembersRevision = 0L
    private var conversationOptionsRead: Job? = null
    private var settingsDebugRefreshedForVisit = false
    private var conversationDebugRefreshedForVisit = false
    private var creditFailureReported = false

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
                        Triple(
                            it["_debug"],
                            it["usageSubscriptionTokens"],
                            it["markdownHtmlPreview"],
                        )
                    }
                    .distinctUntilChanged()
                    .collect { (debug, usage, htmlPreview) ->
                        if (
                            !authorized() ||
                                !debugRestored ||
                                !debugObserved ||
                                visible == SettingsDestination.FeatureSwitches ||
                                conversationOptionsRead?.isActive == true
                        ) {
                            return@collect
                        }
                        if (debug == null && usage == null && htmlPreview == null) return@collect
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

    fun visible(destination: SettingsDestination?) {
        if (visible == destination) return
        visible = destination
        if (destination == null) {
            mutable.update { it.copy(actionFailures = emptyList()) }
        }
        if (destination != SettingsDestination.ModelAccounts) clearAccountRefreshFailure()
        if (destination != SettingsDestination.ModelAccounts) {
            accountsRefreshRequested = false
            accountsRead?.cancel()
        }
        creditFailureReported = false
        mutable.update { it.copy(creditRefreshFailure = null) }
        if (destination !in creditBalanceDestinations) {
            usagePackRefreshRequested = false
            workspaceCreditsRefreshRequested = false
            usagePackRead?.cancel()
            workspaceCreditsRead?.cancel()
        } else if (destination != SettingsDestination.CreditBalance) {
            workspaceCreditsRefreshRequested = false
            workspaceCreditsRead?.cancel()
        }
        if (destination !in adminMemberDestinations) {
            orgMembersRevision++
            orgMembersRead?.cancel()
            orgMembersRead = null
            mutable.update {
                if (destination != null) {
                    if (it.orgMembers == SettingsRead<List<WorkspaceMemberProfile>>()) it
                    else it.copy(orgMembers = SettingsRead())
                } else if (it.orgMembers.refreshing || it.orgMembers.initialReadStartedAt != null) {
                    it.copy(
                        orgMembers =
                            it.orgMembers.copy(refreshing = false, initialReadStartedAt = null),
                    )
                } else it
            }
        } else if (mutable.value.orgMembers.value == null && mutable.value.showWorkspaceCredits) {
            orgMembersSnapshots.getFresh(Unit)?.let { fresh ->
                mutable.update { it.copy(orgMembers = SettingsRead(fresh)) }
            }
        }
        if (
            !restored &&
                restore == null &&
                destination in
                    setOf(
                        SettingsDestination.ModelAccounts,
                        SettingsDestination.CreditBalance,
                        SettingsDestination.MemberCreditBalances,
                    )
        ) {
            val job =
                viewModelScope.launch(start = CoroutineStart.LAZY) {
                    try {
                        val accounts =
                            restore(WorkspaceSettingsResource.Accounts, accountsSerializer)
                        val restoredUsagePack =
                            restore(
                                WorkspaceSettingsResource.UsagePack,
                                UsagePackCredits.serializer(),
                            )
                        val credits =
                            if (mutable.value.showWorkspaceCredits)
                                restore(
                                    WorkspaceSettingsResource.WorkspaceCredits,
                                    WorkspaceCreditSummary.serializer(),
                                )
                            else SettingsRead()
                        if (!authorized()) return@launch
                        val showAdmin = mutable.value.showWorkspaceCredits
                        val usagePack =
                            if (!showAdmin && restoredUsagePack.value?.memberCredits != null) {
                                val sanitized = restoredUsagePack.value.copy(memberCredits = null)
                                restoredUsagePack.readAt?.let { readAt ->
                                    cache?.save(
                                        identity,
                                        WorkspaceSettingsResource.UsagePack.cacheKey,
                                        UsagePackCredits.serializer(),
                                        ConfirmedSetting(sanitized, readAt),
                                    )
                                }
                                restoredUsagePack.copy(value = sanitized)
                            } else restoredUsagePack
                        mutable.update {
                            it.copy(
                                accounts = accounts,
                                usagePack = usagePack,
                                workspaceCredits = if (showAdmin) credits else SettingsRead(),
                            )
                        }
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
        if (
            (destination == SettingsDestination.MemberCreditBalances ||
                destination == SettingsDestination.CreditUsage) && authorized()
        ) {
            refreshOrgMembers(skipAdminCheck = false)
        }
    }

    fun leaveSettings() {
        visible(null)
        orgMembersRevision++
        orgMembersRead?.cancel()
        orgMembersRead = null
        mutable.update {
            if (it.orgMembers == SettingsRead<List<WorkspaceMemberProfile>>()) it
            else it.copy(orgMembers = SettingsRead())
        }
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
            when {
                it.accounts.refreshFailure === failure ->
                    it.copy(accounts = it.accounts.copy(refreshFailure = null))
                it.creditRefreshFailure === failure -> it.copy(creditRefreshFailure = null)
                else -> it
            }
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
            if (canRead() && visible == SettingsDestination.CreditBalance) {
                refreshUsagePack(forceRefresh = true)
                refreshWorkspaceCredits(forceRefresh = true)
            }
            builtInTools?.refresh()
        }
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
        if (visible in creditBalanceDestinations) {
            refreshUsagePack()
        }
        if (visible == SettingsDestination.CreditBalance) {
            refreshWorkspaceCredits()
        }
    }

    private fun refreshUsagePack(forceRefresh: Boolean = false) {
        if (usagePackRead?.isActive == true) {
            if (forceRefresh) usagePackRefreshRequested = true
            return
        }
        usagePackRefreshRequested = false
        val job =
            viewModelScope.launch(start = CoroutineStart.LAZY) {
                try {
                    read(
                        WorkspaceSettingsResource.UsagePack,
                        UsagePackCredits.serializer(),
                        {
                            val pack = service.usagePackCredits()
                            if (!mutable.value.showWorkspaceCredits && pack.memberCredits != null) {
                                pack.copy(memberCredits = null)
                            } else pack
                        },
                        { mutable.value.usagePack },
                        missingContent = {
                            visible == SettingsDestination.MemberCreditBalances &&
                                it.memberCredits == null
                        },
                        onCachedFailure = {
                            if (
                                visible != SettingsDestination.MemberCreditBalances ||
                                    mutable.value.usagePack.value?.memberCredits != null
                            ) {
                                reportCreditRefreshFailure()
                            }
                        },
                        onAccessDenied = { usagePackRefreshRequested = false },
                    ) { data ->
                        mutable.update { current ->
                            val sanitized =
                                if (
                                    !current.showWorkspaceCredits &&
                                        data.value?.memberCredits != null
                                ) {
                                    data.copy(value = data.value.copy(memberCredits = null))
                                } else data
                            current.copy(usagePack = sanitized)
                        }
                    }
                } finally {
                    if (usagePackRead === currentCoroutineContext()[Job]) {
                        usagePackRead = null
                        val rerun =
                            currentCoroutineContext().isActive &&
                                usagePackRefreshRequested &&
                                canRead() &&
                                visible == SettingsDestination.CreditBalance
                        usagePackRefreshRequested = false
                        if (rerun) refreshUsagePack()
                    }
                }
            }
        usagePackRead = job
        job.start()
    }

    private fun refreshWorkspaceCredits(forceRefresh: Boolean = false) {
        if (workspaceCreditsRead?.isActive == true) {
            if (forceRefresh) workspaceCreditsRefreshRequested = true
            return
        }
        workspaceCreditsRefreshRequested = false
        val job =
            viewModelScope.launch(start = CoroutineStart.LAZY) {
                try {
                    read(
                        WorkspaceSettingsResource.WorkspaceCredits,
                        WorkspaceCreditSummary.serializer(),
                        {
                            val billing = service.recoveryBilling()
                            WorkspaceCreditSummary(
                                credits = billing.credits,
                                creditBreakdown = billing.creditBreakdown,
                                tier = billing.tier,
                                autoRecharge = billing.autoRecharge,
                                creditGrants = billing.creditGrants,
                            )
                        },
                        { mutable.value.workspaceCredits },
                        onCachedFailure = ::reportCreditRefreshFailure,
                        beforeFetch = {
                            val admin = confirmWorkspaceCreditAccess()
                            if (admin && visible == SettingsDestination.CreditBalance) {
                                refreshOrgMembers(skipAdminCheck = true)
                            }
                            admin
                        },
                        onAccessDenied = { workspaceCreditsRefreshRequested = false },
                    ) { data ->
                        mutable.update { it.copy(workspaceCredits = data) }
                    }
                } finally {
                    if (workspaceCreditsRead === currentCoroutineContext()[Job]) {
                        workspaceCreditsRead = null
                        val rerun =
                            currentCoroutineContext().isActive &&
                                workspaceCreditsRefreshRequested &&
                                canRead() &&
                                visible == SettingsDestination.CreditBalance
                        workspaceCreditsRefreshRequested = false
                        if (rerun) refreshWorkspaceCredits()
                    }
                }
            }
        workspaceCreditsRead = job
        job.start()
    }

    private fun refreshOrgMembers(skipAdminCheck: Boolean) {
        if (!authorized() || visible !in adminMemberDestinations) return
        if (orgMembersRead?.isActive == true) return
        val fresh = orgMembersSnapshots.getFresh(Unit)
        if (
            fresh != null &&
                mutable.value.orgMembers.value == null &&
                mutable.value.showWorkspaceCredits
        ) {
            mutable.update { it.copy(orgMembers = SettingsRead(fresh)) }
        }
        val token = ++orgMembersRevision
        val freshOnStart = fresh != null
        val job =
            viewModelScope.launch(start = CoroutineStart.LAZY) {
                try {
                    val before = mutable.value.orgMembers
                    if (mutable.value.showWorkspaceCredits) {
                        mutable.update {
                            it.copy(
                                orgMembers =
                                    (if (before.initialFailure) SettingsRead() else before).copy(
                                        refreshing = before.value != null && !freshOnStart,
                                        initialReadStartedAt =
                                            if (before.value == null) {
                                                markContentReadStart(orgMembersClock)
                                            } else null,
                                    ),
                            )
                        }
                    }
                    var checkAccess: (suspend () -> Boolean)? =
                        if (skipAdminCheck) null else ::confirmWorkspaceCreditAccess
                    val members =
                        readWithBoundedRetry({
                            authorized() &&
                                orgMembersRevision == token &&
                                visible in adminMemberDestinations
                        }) {
                            if (checkAccess?.invoke() == false) return@readWithBoundedRetry null
                            checkAccess = null
                            service.orgMembers()
                        } ?: return@launch
                    currentCoroutineContext().ensureActive()
                    if (!authorized() || orgMembersRevision != token) return@launch
                    orgMembersSnapshots.put(Unit, members)
                    mutable.update { it.copy(orgMembers = SettingsRead(members)) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (!authorized() || orgMembersRevision != token) return@launch
                    if (error.isAccessDeniedFailure()) {
                        handleAdminAccessRevoked()
                        return@launch
                    }
                    reportSessionFailure(error)
                    if (!authorized()) return@launch
                    val current = mutable.value.orgMembers
                    mutable.update {
                        it.copy(
                            orgMembers =
                                SettingsRead(
                                    value = current.value,
                                    unavailable = true,
                                    refreshing = false,
                                ),
                        )
                    }
                    if (
                        current.value != null && visible == SettingsDestination.MemberCreditBalances
                    ) {
                        reportCreditRefreshFailure()
                    }
                } finally {
                    if (orgMembersRead === currentCoroutineContext()[Job]) {
                        orgMembersRead = null
                        mutable.update {
                            if (
                                it.orgMembers.refreshing ||
                                    it.orgMembers.initialReadStartedAt != null
                            ) {
                                it.copy(
                                    orgMembers =
                                        it.orgMembers.copy(
                                            refreshing = false,
                                            initialReadStartedAt = null,
                                        ),
                                )
                            } else it
                        }
                    }
                }
            }
        orgMembersRead = job
        job.start()
    }

    private suspend fun confirmWorkspaceCreditAccess(): Boolean {
        val admin = readWorkspaceAdmin()
        currentCoroutineContext().ensureActive()
        if (!authorized()) return false
        val current = mutable.value
        if (admin != current.showWorkspaceCredits) {
            if (!admin) {
                handleAdminAccessRevoked()
            } else {
                mutable.update {
                    it.copy(
                        showWorkspaceCredits = true,
                        workspaceCredits =
                            SettingsRead(
                                initialReadStartedAt = it.workspaceCredits.initialReadStartedAt,
                            ),
                    )
                }
                creditUsage.setAdmin(true)
                if (
                    visible in creditBalanceDestinations &&
                        usagePackRead?.isActive != true &&
                        mutable.value.usagePack.value?.memberCredits == null
                ) {
                    refreshUsagePack()
                }
            }
        }
        return admin
    }

    private fun handleAdminAccessRevoked() {
        orgMembersRevision++
        val retiringCredits = workspaceCreditsRead
        workspaceCreditsRead = null
        val retiringMembers = orgMembersRead
        orgMembersRead = null
        orgMembersSnapshots.clear()
        cache?.save(
            identity,
            WorkspaceSettingsResource.WorkspaceCredits.cacheKey,
            WorkspaceCreditSummary.serializer(),
            null,
        )
        val currentPack = mutable.value.usagePack
        val sanitizedPack =
            currentPack.value?.takeIf { it.memberCredits != null }?.copy(memberCredits = null)
        if (sanitizedPack != null && currentPack.readAt != null) {
            cache?.save(
                identity,
                WorkspaceSettingsResource.UsagePack.cacheKey,
                UsagePackCredits.serializer(),
                ConfirmedSetting(sanitizedPack, currentPack.readAt),
            )
        }
        mutable.update { current ->
            current.copy(
                showWorkspaceCredits = false,
                workspaceCredits = SettingsRead(),
                orgMembers = SettingsRead(),
                usagePack =
                    if (sanitizedPack != null) current.usagePack.copy(value = sanitizedPack)
                    else current.usagePack,
            )
        }
        creditUsage.setAdmin(false)
        retiringCredits?.cancel()
        retiringMembers?.cancel()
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
        if (!authorized() || accountId in state.resetting || state.switching[provider] == accountId)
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
        missingContent: (T) -> Boolean = { false },
        onCachedFailure: () -> Unit = {},
        beforeFetch: (suspend () -> Boolean)? = null,
        onConfirmed: (T) -> Unit = {},
        onAccessDenied: () -> Unit = {},
        publish: (SettingsRead<T>) -> Unit,
    ) {
        val token = Any()
        refreshTokens[resource] = token
        try {
            val before = state()
            val missing = before.value == null || missingContent(before.value)
            publish(
                (if (before.initialFailure) SettingsRead() else before).copy(
                    unavailable = if (missing) false else before.unavailable,
                    refreshing = !missing && before.isStale(nowMillis()),
                    initialReadStartedAt =
                        if (missing) markContentReadStart(monotonicTimeSource(monotonicMillis))
                        else null,
                ),
            )
            var checkAccess = beforeFetch
            try {
                val data =
                    readWithBoundedRetry(canContinue) {
                        if (checkAccess?.invoke() == false) return@readWithBoundedRetry null
                        // A billing retry can reuse the role confirmed for this visible refresh.
                        checkAccess = null
                        fetch()
                    } ?: return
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
                if (value != null) onCachedFailure()
            }
        } finally {
            if (refreshTokens[resource] === token) {
                refreshTokens.remove(resource)
                publish(state().copy(refreshing = false, initialReadStartedAt = null))
            }
        }
    }

    private fun reportCreditRefreshFailure() {
        if (visible !in creditBalanceDestinations || creditFailureReported) return
        creditFailureReported = true
        mutable.update { it.copy(creditRefreshFailure = SettingsRefreshFailure()) }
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
            creditUsage.evictSnapshots()
            orgMembersSnapshots.clear()
        }
        if (error.isWorkspaceSessionFailure()) onSessionFailure(error)
        if (!authorized()) {
            synchronizeAfterSessionFailure()
        }
    }

    private fun synchronizeAfterSessionFailure() {
        if (authorized()) return
        accountsRefreshRequested = false
        usagePackRefreshRequested = false
        workspaceCreditsRefreshRequested = false
        settingsDebugRefreshedForVisit = false
        conversationDebugRefreshedForVisit = false
        orgMembersRevision++
        orgMembersSnapshots.clear()
        val retiringRestore = restore
        restore = null
        val retiringDebugRestore = debugRestore
        debugRestore = null
        val retiringAccounts = accountsRead
        accountsRead = null
        val retiringUsagePack = usagePackRead
        usagePackRead = null
        val retiringCredits = workspaceCreditsRead
        workspaceCreditsRead = null
        val retiringOrgMembers = orgMembersRead
        orgMembersRead = null
        val retiringConversationSwitches = conversationOptionsRead
        conversationOptionsRead = null
        val retiringSwitches = switchingJobs.values.toList()
        switchingJobs.clear()
        val retiringResets = resettingJobs.values.toList()
        resettingJobs.clear()
        refreshTokens.clear()
        mutable.update { current ->
            val accounts = current.accounts.withoutActiveRead()
            val usagePack = current.usagePack.withoutActiveRead()
            val workspaceCredits = current.workspaceCredits.withoutActiveRead()
            val orgMembers = SettingsRead<List<WorkspaceMemberProfile>>()
            val conversationOptions = current.conversationOptions.withoutActiveRead()
            if (
                accounts == current.accounts &&
                    usagePack == current.usagePack &&
                    workspaceCredits == current.workspaceCredits &&
                    orgMembers == current.orgMembers &&
                    conversationOptions == current.conversationOptions &&
                    current.switching.isEmpty() &&
                    current.resetting.isEmpty()
            ) {
                current
            } else {
                current.copy(
                    accounts = accounts,
                    usagePack = usagePack,
                    workspaceCredits = workspaceCredits,
                    orgMembers = orgMembers,
                    conversationOptions = conversationOptions,
                    switching = emptyMap(),
                    resetting = emptySet(),
                )
            }
        }
        retiringRestore?.cancel()
        retiringDebugRestore?.cancel()
        retiringAccounts?.cancel()
        retiringUsagePack?.cancel()
        retiringCredits?.cancel()
        retiringOrgMembers?.cancel()
        retiringConversationSwitches?.cancel()
        retiringSwitches.forEach(Job::cancel)
        retiringResets.forEach(Job::cancel)
        emailSubscription.synchronizeAfterSessionFailure()
        proactive?.synchronizeAfterSessionFailure()
        defaultModel.synchronizeAfterSessionFailure()
        builtInTools?.synchronizeAfterSessionFailure()
        featureSwitches.synchronizeAfterSessionFailure()
        modelUsage.synchronizeAfterSessionFailure()
        creditUsage.synchronizeAfterSessionFailure()
    }
}

private fun <T> SettingsRead<T>.withoutActiveRead(): SettingsRead<T> =
    if (refreshing || initialReadStartedAt != null) {
        copy(refreshing = false, initialReadStartedAt = null)
    } else this
