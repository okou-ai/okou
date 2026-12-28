package ai.okou.android.artifacts

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.ApiTransport
import ai.okou.android.api.canRetryUnexecutedWrite
import ai.okou.android.api.generated.artifacts.ArtifactVisibility
import ai.okou.android.api.generated.artifacts.ArtifactVisibilityAudienceRole
import ai.okou.android.api.generated.artifacts.ArtifactVisibilityUpdate
import ai.okou.android.api.generated.artifacts.ArtifactVisibilityUpdateAudienceRole
import ai.okou.android.api.generated.artifacts.ArtifactVisibilityUpdateExpectedVisibility
import ai.okou.android.api.generated.artifacts.ArtifactVisibilityUpdateVisibility
import ai.okou.android.api.generated.artifacts.ArtifactsApi
import ai.okou.android.api.parseHttpsUrl
import ai.okou.android.api.targetUnavailable
import ai.okou.android.api.writeDidNotExecute
import ai.okou.android.chat.isStrictUuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl

sealed interface ArtifactLinkSource {
    data class File(val id: String) : ArtifactLinkSource

    data class LegacyDeployment(val id: String) : ArtifactLinkSource

    data class SiteAlias(
        val publicSlug: String,
        val siteId: String,
        val artifactId: String,
    ) : ArtifactLinkSource

    data class Website(
        val address: HttpUrl,
        val siteId: String? = null,
        val version: Int? = null,
        val artifactId: String? = null,
    ) : ArtifactLinkSource
}

enum class ArtifactAudience {
    PRIVATE,
    ORGANIZATION,
    PUBLIC,
}

enum class ArtifactAudienceRole {
    VIEWER,
    EDITOR,
}

sealed interface ArtifactLinkVersion {
    data object CurrentSite : ArtifactLinkVersion

    data class Deployment(val number: Int?) : ArtifactLinkVersion
}

data class ArtifactLink(
    val address: HttpUrl,
    val audience: ArtifactAudience,
    val organization: String? = null,
    val version: ArtifactLinkVersion? = null,
    val canManage: Boolean = false,
    val siteId: String? = null,
    val artifactId: String? = null,
    val audienceRole: ArtifactAudienceRole? = null,
) {
    // A private response can signal role support, but has no audience-wide grant.
    fun draftFor(scope: ArtifactAudience = audience): ArtifactAccessDraft {
        val role =
            when {
                audienceRole == null || scope == ArtifactAudience.PRIVATE -> null
                scope == audience -> audienceRole
                scope == ArtifactAudience.PUBLIC -> ArtifactAudienceRole.VIEWER
                // The previous workspace role is hidden and may still grant editing.
                else -> null
            }
        return ArtifactAccessDraft(scope, role)
    }
}

data class ArtifactAccessDraft(
    val audience: ArtifactAudience,
    val role: ArtifactAudienceRole?,
)

internal data class ArtifactPolicyKey(val artifactId: String, val siteId: String? = null)

internal sealed interface SitePolicy {
    data class Confirmed(val visibility: ArtifactVisibility) : SitePolicy

    data class Unavailable(val error: ApiFailure.Http) : SitePolicy

    data object Unconfirmed : SitePolicy
}

private typealias SitePolicyListener = (ArtifactPolicyKey, SitePolicy) -> Unit

internal sealed interface ArtifactLinkUpdate {
    data class Confirmed(val link: ArtifactLink) : ArtifactLinkUpdate

    data class Failed(
        val error: Exception,
        val accessUnconfirmed: Boolean,
        val rechecked: ArtifactLink? = null,
    ) : ArtifactLinkUpdate
}

private val ArtifactLink.managedKey: ArtifactPolicyKey?
    get() = if (canManage && artifactId != null) ArtifactPolicyKey(artifactId, siteId) else null

class ArtifactLinkAccess
internal constructor(
    private val transport: ApiTransport,
    private val service: ApiTransport.Service<ArtifactsApi>,
) {
    private class ActivePolicy(val key: ArtifactPolicyKey) {
        private val mutex = Mutex()
        var users = 0
        private var latest: SitePolicy = SitePolicy.Unconfirmed

        // Pending addresses and cached previews must observe the same order of policy changes.
        private fun record(policy: SitePolicy, onSiteUpdate: SitePolicyListener) {
            latest = policy
            if (key.siteId != null) onSiteUpdate(key, policy)
        }

        suspend fun observe(
            onSiteUpdate: SitePolicyListener,
            reuseLatest: Boolean = false,
            failurePolicy: () -> SitePolicy? = { null },
            operation: suspend () -> ArtifactVisibility,
        ): ArtifactVisibility = mutex.withLock {
            if (reuseLatest) {
                when (val policy = latest) {
                    is SitePolicy.Confirmed -> return policy.visibility
                    is SitePolicy.Unavailable -> throw policy.error
                    SitePolicy.Unconfirmed -> Unit
                }
            }
            val visibility =
                try {
                    operation()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    val observed =
                        if (error is ApiFailure.Http && error.targetUnavailable())
                            SitePolicy.Unavailable(error)
                        else failurePolicy()
                    if (observed != null) record(observed, onSiteUpdate)
                    throw error
                }
            record(SitePolicy.Confirmed(visibility), onSiteUpdate)
            visibility
        }
    }

    private val activePolicies = mutableMapOf<ArtifactPolicyKey, ActivePolicy>()

    internal suspend fun read(
        source: ArtifactLinkSource,
        onSiteUpdate: SitePolicyListener = { _, _ -> },
        onOwnerLookup: (ArtifactPolicyKey?) -> Unit = {},
    ): ArtifactLink =
        when (source) {
            is ArtifactLinkSource.File ->
                withActivePolicy(ArtifactPolicyKey(source.id)) { it.readVisibility(onSiteUpdate) }
                    .fileLink()
            is ArtifactLinkSource.LegacyDeployment -> legacyDeploymentLink(source.id)
            is ArtifactLinkSource.SiteAlias -> currentSiteLink(source, onSiteUpdate)
            is ArtifactLinkSource.Website -> websiteLink(source, onOwnerLookup, onSiteUpdate)
        }

    private suspend fun ActivePolicy.readVisibility(
        onSiteUpdate: SitePolicyListener,
        reuseLatest: Boolean = false,
    ): ArtifactVisibility =
        observe(onSiteUpdate, reuseLatest) {
            transport.read(service) { artifactVisibility(it, key.artifactId) }
        }

    internal suspend fun update(
        confirmed: ArtifactLink,
        draft: ArtifactAccessDraft,
        onSiteUpdate: SitePolicyListener,
        isCurrent: () -> Boolean,
    ): ArtifactLinkUpdate {
        val key = checkNotNull(confirmed.managedKey)
        // Publish only the final observation, never a precheck between write attempts.
        var observation: SitePolicy? = null
        val saved =
            try {
                withActivePolicy(key) { policy ->
                    policy.observe(onSiteUpdate, failurePolicy = { observation }) {
                        policy.writeAudience(confirmed, draft, isCurrent) {
                            observation = it
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val policy = observation
                if (policy is SitePolicy.Confirmed && !error.linkUnavailable())
                    return policy.visibility.linkUpdate(confirmed, rejection = error)
                return ArtifactLinkUpdate.Failed(error, policy == SitePolicy.Unconfirmed)
            }
        return saved.linkUpdate(confirmed)
    }

    private fun ArtifactVisibility.linkUpdate(
        confirmed: ArtifactLink,
        rejection: Exception? = null,
    ): ArtifactLinkUpdate =
        try {
            val siteId = confirmed.siteId
            val link =
                if (siteId != null) siteLink(siteId, confirmed.address, confirmed.version)
                else fileLink()
            if (rejection == null) ArtifactLinkUpdate.Confirmed(link)
            else ArtifactLinkUpdate.Failed(rejection, accessUnconfirmed = false, rechecked = link)
        } catch (error: ApiFailure.IncompatibleResponse) {
            // A new policy without a usable file address cannot authorize the old link.
            ArtifactLinkUpdate.Failed(rejection ?: error, accessUnconfirmed = true)
        }

    private suspend fun ActivePolicy.writeAudience(
        confirmed: ArtifactLink,
        draft: ArtifactAccessDraft,
        isCurrent: () -> Boolean,
        onObservation: (SitePolicy) -> Unit,
    ): ArtifactVisibility {
        fun ensureCurrent() {
            if (!isCurrent()) throw CancellationException()
        }

        // A preceding policy change can settle this save before it acquires the lock.
        ensureCurrent()
        val update =
            ArtifactVisibilityUpdate(
                ArtifactVisibilityUpdateVisibility.valueOf(draft.audience.name),
                audienceRole = draft.role?.toWireUpdate(),
                expectedVisibility =
                    confirmed.audienceRole?.let {
                        ArtifactVisibilityUpdateExpectedVisibility.valueOf(confirmed.audience.name)
                    },
            )
        var safeToRetry = true
        return retryArtifactOperation(canRetry = { safeToRetry && isCurrent() }) {
            if (draft.audience == confirmed.audience) {
                // Older servers can ignore expectedVisibility, and it never checks the role.
                // Recheck both before each role-only attempt, including retries after backoff.
                val latest =
                    transport.read(service) {
                        ensureCurrent()
                        artifactVisibility(it, key.artifactId)
                    }
                if (
                    draft == confirmed.draftFor() ||
                        latest.visibility.name != confirmed.audience.name ||
                        latest.audienceRole?.toDomain() != confirmed.audienceRole
                )
                    return@retryArtifactOperation latest
                // A rejected PATCH leaves this read authoritative, even after a lost response.
                onObservation(SitePolicy.Confirmed(latest))
            }
            try {
                transport.write(service) {
                    // The draft can be discarded during a precheck, backoff or token lookup.
                    ensureCurrent()
                    updateArtifactVisibility(it, key.artifactId, update)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                safeToRetry = error.canRetryUnexecutedWrite()
                if (!error.writeDidNotExecute()) onObservation(SitePolicy.Unconfirmed)
                throw error
            }
        }
    }

    private suspend fun <T> withActivePolicy(
        key: ArtifactPolicyKey,
        operation: suspend (ActivePolicy) -> T,
    ): T {
        val policy =
            synchronized(activePolicies) {
                activePolicies.getOrPut(key) { ActivePolicy(key) }.also { it.users++ }
            }
        try {
            return operation(policy)
        } finally {
            synchronized(activePolicies) {
                policy.users--
                if (policy.users == 0) activePolicies.remove(key)
            }
        }
    }

    private suspend fun currentSiteLink(
        alias: ArtifactLinkSource.SiteAlias,
        onSiteUpdate: SitePolicyListener,
        hostname: String? = null,
    ): ArtifactLink {
        val key = ArtifactPolicyKey(alias.artifactId, alias.siteId)
        return withActivePolicy(key) { policy ->
            // Retain the policy while resolving the address, but leave the mutex free for saves.
            coroutineScope {
                val visibility = async { policy.readVisibility(onSiteUpdate) }
                val site =
                    transport.read(service) { artifactSiteUrl(it, alias.publicSlug, hostname) }
                if (site.siteId != alias.siteId) throw ApiFailure.IncompatibleResponse()
                val address =
                    parseHttpsUrl(site.effectiveUrl ?: site.url)
                        ?: throw ApiFailure.IncompatibleResponse()
                visibility.await()
                // A lost write response invalidates earlier observations. Share the next read.
                val status = policy.readVisibility(onSiteUpdate, reuseLatest = true)
                status.siteLink(site.siteId, address, ArtifactLinkVersion.CurrentSite)
            }
        }
    }

    private suspend fun websiteLink(
        source: ArtifactLinkSource.Website,
        onOwnerLookup: (ArtifactPolicyKey?) -> Unit,
        onSiteUpdate: SitePolicyListener,
    ): ArtifactLink {
        val host = source.address.host
        val label = host.substringBefore('.')
        val deployment =
            if (label.startsWith("dpl-")) {
                // The site URL API and host worker reserve only UUID versions 1–5 for deployments.
                label.removePrefix("dpl-").takeIf { isStrictUuid(it) && it[14] in '1'..'5' }
            } else null
        val version =
            if (deployment == null) ArtifactLinkVersion.CurrentSite
            else ArtifactLinkVersion.Deployment(source.version)
        val legacyHost = host.endsWith(".$PreviewSiteDomain") || host.endsWith(".$LegacySiteDomain")
        val knownSiteId = source.siteId
        val knownArtifactId = source.artifactId
        if (knownSiteId != null && knownArtifactId != null && deployment == null && !legacyHost) {
            return currentSiteLink(
                ArtifactLinkSource.SiteAlias(label, knownSiteId, knownArtifactId),
                onSiteUpdate,
                host,
            )
        }
        val site =
            try {
                transport.read(service) { artifactSiteUrl(it, label, host) }
            } catch (error: ApiFailure.Http) {
                if (error.status != 404) throw error
                // This address lost its owner link. The read-only lookup can fail or take time.
                onOwnerLookup(null)
                if (deployment != null && knownSiteId != null) {
                    return legacyDeploymentLink(deployment)
                }
                if (knownSiteId != null) throw error
                // A recipient can share the preview URL only when the server
                // confirmed the same public site address without an expiry.
                val preview = transport.read(service) { artifactSitePreview(it, label, host) }
                if (preview.expiresAt != null || parseHttpsUrl(preview.url) != source.address)
                    throw error
                return ArtifactLink(source.address, ArtifactAudience.PUBLIC, version = version)
            }
        if (knownSiteId != null && site.siteId != knownSiteId)
            throw ApiFailure.IncompatibleResponse()
        // An immutable deployment stays selected even when the site alias
        // points at a newer publication.
        val address =
            if (deployment != null) source.address
            else
                parseHttpsUrl(site.effectiveUrl ?: site.url)
                    ?: throw ApiFailure.IncompatibleResponse()
        val artifactId = knownArtifactId ?: site.artifactId
        if (legacyHost || artifactId == null) {
            // A read-only link can still identify its preview for revocation.
            return ArtifactLink(
                address,
                ArtifactAudience.PUBLIC,
                version = version,
                artifactId = artifactId,
            )
        }
        // The site lookup already identified the artifact even if the policy read fails.
        val key = ArtifactPolicyKey(artifactId, site.siteId)
        onOwnerLookup(key)
        return withActivePolicy(key) { it.readVisibility(onSiteUpdate) }
            .siteLink(site.siteId, address, version)
    }

    private suspend fun legacyDeploymentLink(id: String): ArtifactLink =
        transport.read(service) { artifactVisibility(it, id) }.legacyDeploymentLink()
}

private fun ArtifactVisibilityAudienceRole.toDomain(): ArtifactAudienceRole =
    when (this) {
        ArtifactVisibilityAudienceRole.VIEWER -> ArtifactAudienceRole.VIEWER
        ArtifactVisibilityAudienceRole.EDITOR -> ArtifactAudienceRole.EDITOR
    }

private fun ArtifactAudienceRole.toWireUpdate(): ArtifactVisibilityUpdateAudienceRole =
    when (this) {
        ArtifactAudienceRole.VIEWER -> ArtifactVisibilityUpdateAudienceRole.VIEWER
        ArtifactAudienceRole.EDITOR -> ArtifactVisibilityUpdateAudienceRole.EDITOR
    }

private fun ArtifactVisibility.fileLink(): ArtifactLink {
    val confirmed = ArtifactAudience.valueOf(visibility.name)
    val address =
        (if (confirmed == ArtifactAudience.PRIVATE) ownerUrl else shareUrl)?.let(::parseHttpsUrl)
            ?: throw ApiFailure.IncompatibleResponse()
    return ArtifactLink(
        address,
        confirmed,
        organization.name,
        version = null,
        canManage = true,
        artifactId = artifactId,
        audienceRole = audienceRole?.toDomain(),
    )
}

private fun ArtifactVisibility.legacyDeploymentLink(): ArtifactLink {
    val confirmed = ArtifactAudience.valueOf(visibility.name)
    val address =
        (if (confirmed == ArtifactAudience.PRIVATE) ownerUrl else shareUrl)?.let(::parseHttpsUrl)
            ?: throw ApiFailure.IncompatibleResponse()
    return ArtifactLink(
        address,
        confirmed,
        organization.name,
        ArtifactLinkVersion.Deployment(deploymentVersion?.toInt()),
        canManage = false,
        artifactId = artifactId,
    )
}

private fun ArtifactVisibility.siteLink(
    siteId: String,
    address: HttpUrl,
    version: ArtifactLinkVersion?,
): ArtifactLink =
    ArtifactLink(
        address,
        ArtifactAudience.valueOf(visibility.name),
        organization.name,
        version,
        canManage = true,
        siteId = siteId,
        artifactId = artifactId,
        audienceRole = audienceRole?.toDomain(),
    )

enum class ArtifactLinkPhase {
    Idle,
    Loading,
    Ready,
    Saving,
    Unavailable,
    ReadFailed,
    PrecheckFailed,
    SaveRejected,
    SaveUnconfirmed,
    AccessChanged,
}

data class ArtifactLinkState(
    val phase: ArtifactLinkPhase = ArtifactLinkPhase.Idle,
    val confirmed: ArtifactLink? = null,
    val draft: ArtifactAccessDraft? = confirmed?.draftFor(),
    val accessUnconfirmed: Boolean = false,
    val refreshing: Boolean = false,
) {
    internal fun statusIsError(actionFailed: Boolean): Boolean =
        when (phase) {
            ArtifactLinkPhase.SaveRejected -> true
            ArtifactLinkPhase.Unavailable,
            ArtifactLinkPhase.ReadFailed,
            ArtifactLinkPhase.PrecheckFailed,
            ArtifactLinkPhase.SaveUnconfirmed,
            ArtifactLinkPhase.AccessChanged -> false
            else -> actionFailed
        }

    val busy: Boolean
        get() = phase == ArtifactLinkPhase.Saving

    val usable: ArtifactLink?
        get() = confirmed.takeIf { hasAccessData && !accessUnconfirmed }

    internal val saveFailed: Boolean
        get() =
            phase == ArtifactLinkPhase.PrecheckFailed ||
                phase == ArtifactLinkPhase.SaveRejected ||
                phase == ArtifactLinkPhase.SaveUnconfirmed

    private val hasAccessData: Boolean
        get() =
            phase == ArtifactLinkPhase.Ready ||
                saveFailed ||
                phase == ArtifactLinkPhase.AccessChanged

    val canEdit: Boolean
        get() = hasAccessData && confirmed?.canManage == true

    val offersRoles: Boolean
        get() =
            confirmed?.audienceRole != null &&
                confirmed.canManage &&
                (draft?.audience == ArtifactAudience.ORGANIZATION ||
                    (draft?.audience == ArtifactAudience.PUBLIC &&
                        confirmed.audience == ArtifactAudience.PUBLIC))

    val canSave: Boolean
        get() =
            canEdit &&
                draft != null &&
                (accessUnconfirmed || draft != confirmed?.draftFor()) &&
                (!offersRoles || draft.role != null)
}

class ArtifactLinkEditor
internal constructor(
    private val source: ArtifactLinkSource,
    private val access: ArtifactLinkAccess,
    private val scope: CoroutineScope,
    private val beginLinkLookup: (ArtifactLinkSource) -> (String) -> Unit,
    private val onSiteUpdate: SitePolicyListener,
    private val onSessionFailure: (Exception) -> Unit,
) {
    private val mutable = MutableStateFlow(ArtifactLinkState())
    val state = mutable.asStateFlow()
    private var readJob: Job? = null
    // Updated by the editor owner and checked on the transport dispatcher before each request.
    @Volatile private var generation = 0L

    fun refresh() {
        val current = mutable.value
        if (current.busy || current.phase == ArtifactLinkPhase.Loading || current.refreshing) return
        mutable.value =
            if (current.usable != null) current.copy(refreshing = true)
            else current.copy(phase = ArtifactLinkPhase.Loading, refreshing = false)
        val requestGeneration = ++generation
        val confirm = beginLinkLookup(source)
        readJob = scope.launch {
            try {
                val link = retryArtifactOperation {
                    access.read(source, onSiteUpdate) { key ->
                        if (generation != requestGeneration) return@read
                        val cached = mutable.value.confirmed?.managedKey
                        if (cached != null && cached != key)
                            mutable.value = ArtifactLinkState(ArtifactLinkPhase.Loading)
                        if (key != null) confirm(key.artifactId)
                    }
                }
                if (generation != requestGeneration) return@launch
                link.artifactId?.let(confirm)
                val draft = mutable.value.refreshedDraft(link)
                mutable.value = ArtifactLinkState(ArtifactLinkPhase.Ready, link, draft)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (generation != requestGeneration) return@launch
                onSessionFailure(error)
                mutable.value = mutable.value.afterReadFailure(error)
            } finally {
                if (generation == requestGeneration) readJob = null
            }
        }
    }

    private fun ArtifactLinkState.afterReadFailure(error: Exception): ArtifactLinkState {
        if (error.linkUnavailable()) return ArtifactLinkState(ArtifactLinkPhase.Unavailable)
        if (error is ApiFailure.IncompatibleResponse || confirmed == null)
            return ArtifactLinkState(ArtifactLinkPhase.ReadFailed)

        // A save in another preview can confirm or invalidate access while this read is pending.
        val nextPhase =
            when {
                usable != null -> phase
                artifactProblem(error) != ArtifactProblem.Temporary -> ArtifactLinkPhase.ReadFailed
                accessUnconfirmed -> ArtifactLinkPhase.SaveUnconfirmed
                else -> ArtifactLinkPhase.Ready
            }
        return copy(phase = nextPhase, refreshing = false)
    }

    fun cancelRead() {
        val active = readJob ?: return
        readJob = null
        generation++
        active.cancel()
        val current = mutable.value
        if (current.phase == ArtifactLinkPhase.Loading) {
            mutable.value = current.copy(phase = ArtifactLinkPhase.Idle, refreshing = false)
        } else if (current.refreshing) {
            mutable.value = current.copy(refreshing = false)
        }
    }

    fun invalidate() {
        val active = readJob
        readJob = null
        generation++
        active?.cancel()
        mutable.value = ArtifactLinkState()
    }

    fun resetDraft() {
        val current = mutable.value
        val confirmed = current.confirmed ?: return
        if (current.busy || current.accessUnconfirmed) return
        val defaultDraft = confirmed.draftFor()
        val nextPhase =
            if (current.saveFailed || current.phase == ArtifactLinkPhase.AccessChanged)
                ArtifactLinkPhase.Ready
            else current.phase
        if (current.draft == defaultDraft && current.phase == nextPhase) return
        mutable.value = current.copy(phase = nextPhase, draft = defaultDraft)
    }

    fun select(audience: ArtifactAudience) {
        val current = mutable.value
        if (!current.canEdit || current.draft?.audience == audience) return
        mutable.value =
            current.copy(
                phase = ArtifactLinkPhase.Ready,
                draft = current.confirmed?.draftFor(audience),
            )
    }

    fun selectRole(role: ArtifactAudienceRole) {
        val current = mutable.value
        if (!current.canEdit || !current.offersRoles) return
        mutable.value =
            current.copy(phase = ArtifactLinkPhase.Ready, draft = current.draft?.copy(role = role))
    }

    fun save() {
        val current = mutable.value
        val confirmed = current.confirmed ?: return
        val draft = current.draft ?: return
        if (!current.canSave) return
        readJob?.cancel()
        readJob = null
        val requestGeneration = ++generation
        mutable.value = current.copy(phase = ArtifactLinkPhase.Saving, refreshing = false)
        scope.launch {
            fun isCurrent() = mutable.value.busy && generation == requestGeneration

            val result = access.update(confirmed, draft, onSiteUpdate, ::isCurrent)
            if (result is ArtifactLinkUpdate.Failed) onSessionFailure(result.error)
            if (isCurrent()) mutable.value = mutable.value.afterSave(result, draft)
        }
    }

    private fun ArtifactLinkState.afterSave(
        result: ArtifactLinkUpdate,
        requested: ArtifactAccessDraft,
    ): ArtifactLinkState =
        when (result) {
            is ArtifactLinkUpdate.Confirmed -> {
                val saved = result.link
                val phase =
                    if (
                        saved.audience != requested.audience ||
                            (requested.role != null && saved.audienceRole != requested.role)
                    )
                        ArtifactLinkPhase.AccessChanged
                    else ArtifactLinkPhase.Ready
                // Keep a pending scope edit for review. A role-only edit belongs to its old scope.
                val nextDraft =
                    if (
                        requested.audience != confirmed?.audience &&
                            phase == ArtifactLinkPhase.AccessChanged
                    )
                        refreshedDraft(saved)
                    else saved.draftFor()
                ArtifactLinkState(phase, saved, nextDraft)
            }
            is ArtifactLinkUpdate.Failed ->
                when {
                    result.error.linkUnavailable() ->
                        ArtifactLinkState(ArtifactLinkPhase.Unavailable)
                    result.accessUnconfirmed ->
                        copy(phase = ArtifactLinkPhase.SaveUnconfirmed, accessUnconfirmed = true)
                    result.rechecked != null ->
                        ArtifactLinkState(ArtifactLinkPhase.SaveRejected, result.rechecked, draft)
                    // Only role edits require a precheck. A rejected scope change has no fresh
                    // policy and cannot resolve a previous write's unknown outcome.
                    requested.audience == confirmed?.audience ->
                        copy(phase = ArtifactLinkPhase.PrecheckFailed)
                    else -> copy(phase = ArtifactLinkPhase.SaveRejected)
                }
        }

    internal fun applySiteUpdate(key: ArtifactPolicyKey, policy: SitePolicy) {
        val current = mutable.value
        val link = current.confirmed ?: return
        val siteId = link.siteId ?: return
        if (siteId != key.siteId || link.artifactId != key.artifactId) return
        mutable.value =
            when (policy) {
                is SitePolicy.Unavailable -> ArtifactLinkState(ArtifactLinkPhase.Unavailable)
                SitePolicy.Unconfirmed ->
                    current.copy(
                        phase =
                            if (current.canEdit) ArtifactLinkPhase.SaveUnconfirmed
                            else current.phase,
                        accessUnconfirmed = true,
                    )
                is SitePolicy.Confirmed ->
                    current.afterSiteConfirmation(
                        policy.visibility.siteLink(siteId, link.address, link.version),
                    )
            }
    }

    private fun ArtifactLinkState.afterSiteConfirmation(updated: ArtifactLink): ArtifactLinkState {
        val previous = checkNotNull(confirmed)
        // An unchanged read cannot dismiss a rejected edit in another preview.
        if (updated == previous && !accessUnconfirmed) return this
        if (busy) {
            // Finish on the first change to the save's preconditions. A later read can
            // restore the original audience or role, but must not revive the old request.
            val requested = checkNotNull(draft)
            val roleOnly = requested.audience == previous.audience
            if (
                updated.audience != previous.audience ||
                    (roleOnly && updated.audienceRole != previous.audienceRole)
            )
                return afterSave(ArtifactLinkUpdate.Confirmed(updated), requested)
        }
        return copy(
            phase = if (saveFailed) ArtifactLinkPhase.Ready else phase,
            confirmed = updated,
            draft = refreshedDraft(updated),
            accessUnconfirmed = false,
        )
    }

    private fun ArtifactLinkState.refreshedDraft(link: ArtifactLink): ArtifactAccessDraft {
        val localDraft = draft
        if (confirmed == null || localDraft == null || localDraft == confirmed.draftFor())
            return link.draftFor()
        val key = link.managedKey
        if (key == null || key != confirmed.managedKey) return link.draftFor()
        val base = link.draftFor(localDraft.audience)
        val keepRole =
            link.audienceRole != null &&
                localDraft.role != null &&
                (localDraft.audience == ArtifactAudience.ORGANIZATION ||
                    (localDraft.audience == ArtifactAudience.PUBLIC &&
                        link.audience == ArtifactAudience.PUBLIC))
        return if (keepRole) base.copy(role = localDraft.role) else base
    }
}

const val MaxCachedLinkEditors = 32

class ArtifactLinkCache(
    private val access: ArtifactLinkAccess,
    private val scope: CoroutineScope,
    private val onSessionFailure: (Exception) -> Unit,
    private val maxEntries: Int = MaxCachedLinkEditors,
    private val beginLinkLookup: (ArtifactLinkSource) -> (String) -> Unit = { {} },
) {
    private val editors =
        LinkedHashMap<ArtifactLinkSource, ArtifactLinkEditor>(maxEntries, 0.75f, true)

    fun editor(source: ArtifactLinkSource): ArtifactLinkEditor {
        editors[source]?.let {
            return it
        }
        val created =
            ArtifactLinkEditor(
                source,
                access,
                scope,
                beginLinkLookup,
                ::siteUpdated,
                onSessionFailure,
            )
        editors[source] = created
        trim(keep = source)
        return created
    }

    private fun siteUpdated(key: ArtifactPolicyKey, policy: SitePolicy) {
        // The reader can already have a usable link while its address is being refreshed.
        editors.values.forEach { it.applySiteUpdate(key, policy) }
    }

    fun evict(source: ArtifactLinkSource?) {
        if (source == null) return
        editors.remove(source)?.invalidate()
    }

    internal fun evictArtifacts(ids: Set<String>) {
        val sources = editors.filterValues { it.state.value.confirmed?.artifactId in ids }.keys
        sources.forEach(::evict)
    }

    fun clear() {
        editors.values.forEach(ArtifactLinkEditor::invalidate)
        editors.clear()
    }

    private fun trim(keep: ArtifactLinkSource) {
        if (editors.size <= maxEntries) return
        val iterator = editors.entries.iterator()
        while (editors.size > maxEntries && iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.key != keep && !entry.value.state.value.busy) {
                entry.value.cancelRead()
                iterator.remove()
            }
        }
    }
}

private fun Exception.linkUnavailable(): Boolean = this is ApiFailure && targetUnavailable()
