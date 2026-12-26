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

internal sealed interface ArtifactLinkUpdate {
    data class Confirmed(val link: ArtifactLink) : ArtifactLinkUpdate

    data class Failed(val error: Exception, val accessUnconfirmed: Boolean) : ArtifactLinkUpdate
}

private fun ArtifactLink.matchesSite(other: ArtifactLink?): Boolean =
    siteId != null && other != null && siteId == other.siteId && artifactId == other.artifactId

class ArtifactLinkAccess
internal constructor(
    private val transport: ApiTransport,
    private val service: ApiTransport.Service<ArtifactsApi>,
) {
    private class ActivePolicy {
        private val mutex = Mutex()
        var users = 0
        private var latest: Result<ArtifactVisibility>? = null

        suspend fun observe(operation: suspend () -> ArtifactVisibility): ArtifactVisibility =
            mutex.withLock {
                try {
                    operation().also { latest = Result.success(it) }
                } catch (error: ApiFailure.Http) {
                    // An older address lookup must see a later denial of this policy.
                    if (error.targetUnavailable()) latest = Result.failure(error)
                    throw error
                }
            }

        fun observed(): ArtifactVisibility? = latest?.getOrThrow()

        fun invalidate() {
            latest = null
        }

        suspend fun current(read: suspend () -> ArtifactVisibility) = observe {
            observed() ?: read()
        }
    }

    private val activePolicies = mutableMapOf<ArtifactPolicyKey, ActivePolicy>()

    internal suspend fun read(
        source: ArtifactLinkSource,
        onSiteUpdate: (ArtifactPolicyKey, ArtifactLinkUpdate) -> Unit = { _, _ -> },
        onArtifactId: (String) -> Unit = {},
    ): ArtifactLink {
        suspend fun readSiteVisibility(key: ArtifactPolicyKey): ArtifactVisibility =
            try {
                transport.read(service) { artifactVisibility(it, key.artifactId) }
            } catch (error: ApiFailure.Http) {
                // A missing alias affects only its address. A denied policy affects every source.
                if (error.targetUnavailable())
                    onSiteUpdate(key, ArtifactLinkUpdate.Failed(error, accessUnconfirmed = false))
                throw error
            }

        return when (source) {
            is ArtifactLinkSource.File ->
                requestVisibility(ArtifactPolicyKey(source.id)) {
                        transport.read(service) { artifactVisibility(it, source.id) }
                    }
                    .fileLink()
            is ArtifactLinkSource.LegacyDeployment -> legacyDeploymentLink(source.id)
            is ArtifactLinkSource.SiteAlias -> currentSiteLink(source, ::readSiteVisibility)
            is ArtifactLinkSource.Website -> websiteLink(source, onArtifactId, ::readSiteVisibility)
        }
    }

    internal suspend fun update(
        key: ArtifactPolicyKey,
        confirmed: ArtifactLink,
        draft: ArtifactAccessDraft,
        isCurrent: () -> Boolean,
    ): ArtifactLinkUpdate {
        val siteId = key.siteId
        var accessUnconfirmed = false
        val saved =
            try {
                requestVisibility(key) { policy ->
                    // A denial can discard this draft even if another read restores access.
                    if (!isCurrent()) throw CancellationException()
                    policy.writeAudience(key.artifactId, confirmed, draft, isCurrent) {
                        accessUnconfirmed = true
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                return ArtifactLinkUpdate.Failed(error, accessUnconfirmed)
            }
        return try {
            val link =
                if (siteId != null) saved.siteLink(siteId, confirmed.address, confirmed.version)
                else saved.fileLink()
            ArtifactLinkUpdate.Confirmed(link)
        } catch (error: ApiFailure.IncompatibleResponse) {
            // A new policy without a usable file address cannot authorize the old link.
            ArtifactLinkUpdate.Failed(error, accessUnconfirmed = true)
        }
    }

    private suspend fun ActivePolicy.writeAudience(
        artifactId: String,
        confirmed: ArtifactLink,
        draft: ArtifactAccessDraft,
        isCurrent: () -> Boolean,
        onUnconfirmed: () -> Unit,
    ): ArtifactVisibility {
        fun ensureCurrent() {
            if (!isCurrent()) throw CancellationException()
        }

        val update =
            ArtifactVisibilityUpdate(
                ArtifactVisibilityUpdateVisibility.valueOf(draft.audience.name),
                audienceRole = draft.role?.toWireUpdate(),
                expectedVisibility =
                    confirmed.audienceRole?.let {
                        ArtifactVisibilityUpdateExpectedVisibility.valueOf(confirmed.audience.name)
                    },
            )
        // The preceding operation may have already changed the scope this PATCH requires.
        val expected = update.expectedVisibility
        val previous = observed()
        if (expected != null && previous != null && previous.visibility.name != expected.name)
            return previous

        var safeToRetry = true
        return retryArtifactOperation(canRetry = { safeToRetry && isCurrent() }) {
            if (draft.audience == confirmed.audience) {
                // Older servers can ignore expectedVisibility, and it never checks the role.
                // Recheck both before each role-only attempt, including retries after backoff.
                val latest =
                    transport.read(service) {
                        ensureCurrent()
                        artifactVisibility(it, artifactId)
                    }
                if (
                    draft == confirmed.draftFor() ||
                        latest.visibility.name != confirmed.audience.name ||
                        latest.audienceRole?.toDomain() != confirmed.audienceRole
                )
                    return@retryArtifactOperation latest
            }
            try {
                transport.write(service) {
                    // The draft can be discarded during a precheck, backoff or token lookup.
                    ensureCurrent()
                    updateArtifactVisibility(it, artifactId, update)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                safeToRetry = error.canRetryUnexecutedWrite()
                if (!error.writeDidNotExecute()) {
                    invalidate()
                    onUnconfirmed()
                }
                throw error
            }
        }
    }

    // Catalog and chat can operate on the same policy. Wait for that policy's
    // in-flight operation without blocking requests for other artifacts.
    private suspend fun requestVisibility(
        key: ArtifactPolicyKey,
        operation: suspend (ActivePolicy) -> ArtifactVisibility,
    ): ArtifactVisibility = withActivePolicy(key) { policy -> policy.observe { operation(policy) } }

    private suspend fun <T> withActivePolicy(
        key: ArtifactPolicyKey,
        operation: suspend (ActivePolicy) -> T,
    ): T {
        val policy =
            synchronized(activePolicies) {
                activePolicies.getOrPut(key, ::ActivePolicy).also { it.users++ }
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
        readSiteVisibility: suspend (ArtifactPolicyKey) -> ArtifactVisibility,
        hostname: String? = null,
    ): ArtifactLink {
        val key = ArtifactPolicyKey(alias.artifactId, alias.siteId)
        return withActivePolicy(key) { policy ->
            // Retain the policy while resolving the address, but leave the mutex free for saves.
            coroutineScope {
                suspend fun readVisibility() = readSiteVisibility(key)
                val visibility = async { policy.observe(::readVisibility) }
                val site =
                    transport.read(service) { artifactSiteUrl(it, alias.publicSlug, hostname) }
                if (site.siteId != alias.siteId) throw ApiFailure.IncompatibleResponse()
                val address =
                    parseHttpsUrl(site.effectiveUrl ?: site.url)
                        ?: throw ApiFailure.IncompatibleResponse()
                visibility.await()
                // A lost write response invalidates earlier observations. Share the next read.
                val status = policy.current(::readVisibility)
                status.siteLink(site.siteId, address, ArtifactLinkVersion.CurrentSite)
            }
        }
    }

    private suspend fun websiteLink(
        source: ArtifactLinkSource.Website,
        onArtifactId: (String) -> Unit,
        readSiteVisibility: suspend (ArtifactPolicyKey) -> ArtifactVisibility,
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
                readSiteVisibility,
                host,
            )
        }
        val site =
            try {
                transport.read(service) { artifactSiteUrl(it, label, host) }
            } catch (error: ApiFailure.Http) {
                if (error.status != 404) throw error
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
        onArtifactId(artifactId)
        val key = ArtifactPolicyKey(artifactId, site.siteId)
        return requestVisibility(key) { readSiteVisibility(key) }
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
    SaveFailed,
    AccessChanged,
}

data class ArtifactLinkState(
    val phase: ArtifactLinkPhase = ArtifactLinkPhase.Idle,
    val confirmed: ArtifactLink? = null,
    val draft: ArtifactAccessDraft? = confirmed?.draftFor(),
    val accessUnconfirmed: Boolean = false,
    val refreshing: Boolean = false,
) {
    val busy: Boolean
        get() = phase == ArtifactLinkPhase.Saving

    val usable: ArtifactLink?
        get() = confirmed.takeIf { hasAccessData && !accessUnconfirmed }

    private val hasAccessData: Boolean
        get() =
            phase == ArtifactLinkPhase.Ready ||
                phase == ArtifactLinkPhase.SaveFailed ||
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
    private val onSiteUpdate: (ArtifactLinkEditor, ArtifactPolicyKey, ArtifactLinkUpdate) -> Unit,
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
        val background = current.usable != null
        mutable.value =
            if (background) current.copy(refreshing = true)
            else current.copy(phase = ArtifactLinkPhase.Loading, refreshing = false)
        val requestGeneration = ++generation
        val confirm = beginLinkLookup(source)
        readJob = scope.launch {
            try {
                val link = retryArtifactOperation {
                    access.read(source, ::publishSiteUpdate) { id ->
                        if (generation == requestGeneration) confirm(id)
                    }
                }
                if (generation != requestGeneration) return@launch
                link.artifactId?.let(confirm)
                val latest = mutable.value
                val keepDraft =
                    if (link.siteId == null) background else link.matchesSite(latest.confirmed)
                val draft = if (keepDraft) latest.refreshedDraft(link) else link.draftFor()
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
                accessUnconfirmed -> ArtifactLinkPhase.SaveFailed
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
        if (
            current.draft == defaultDraft &&
                current.phase != ArtifactLinkPhase.SaveFailed &&
                current.phase != ArtifactLinkPhase.AccessChanged
        ) {
            return
        }
        val nextPhase =
            if (
                current.phase == ArtifactLinkPhase.SaveFailed ||
                    current.phase == ArtifactLinkPhase.AccessChanged
            )
                ArtifactLinkPhase.Ready
            else current.phase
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
            val key = ArtifactPolicyKey(checkNotNull(confirmed.artifactId), confirmed.siteId)
            val result =
                access.update(key, confirmed, draft) {
                    mutable.value.busy && generation == requestGeneration
                }
            // The site policy outlives the preview that initiated the write.
            publishSiteUpdate(key, result)
            if (result is ArtifactLinkUpdate.Failed) onSessionFailure(result.error)
            if (generation != requestGeneration) return@launch
            // A queued save may have received a newer baseline from another source.
            mutable.value =
                mutable.value.afterSave(
                    result,
                    draft,
                    changingAudience = draft.audience != confirmed.audience,
                )
        }
    }

    private fun ArtifactLinkState.afterSave(
        result: ArtifactLinkUpdate,
        requested: ArtifactAccessDraft,
        changingAudience: Boolean,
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
                    if (changingAudience && phase == ArtifactLinkPhase.AccessChanged)
                        refreshedDraft(saved)
                    else saved.draftFor()
                ArtifactLinkState(phase, saved, nextDraft)
            }
            is ArtifactLinkUpdate.Failed ->
                if (result.error.linkUnavailable()) ArtifactLinkState(ArtifactLinkPhase.Unavailable)
                else
                    copy(
                        phase = ArtifactLinkPhase.SaveFailed,
                        accessUnconfirmed = accessUnconfirmed || result.accessUnconfirmed,
                    )
        }

    private fun publishSiteUpdate(key: ArtifactPolicyKey, result: ArtifactLinkUpdate) {
        if (key.siteId != null) onSiteUpdate(this, key, result)
    }

    internal fun applySiteUpdate(key: ArtifactPolicyKey, result: ArtifactLinkUpdate) {
        val current = mutable.value
        val link = current.confirmed ?: return
        if (link.siteId != key.siteId || link.artifactId != key.artifactId) return
        when (result) {
            is ArtifactLinkUpdate.Failed -> {
                if (result.error.linkUnavailable())
                    mutable.value = ArtifactLinkState(ArtifactLinkPhase.Unavailable)
                else if (result.accessUnconfirmed)
                    mutable.value =
                        current.copy(
                            phase =
                                if (current.canEdit) ArtifactLinkPhase.SaveFailed
                                else current.phase,
                            accessUnconfirmed = true,
                        )
            }
            is ArtifactLinkUpdate.Confirmed -> {
                val updated = result.link.copy(address = link.address, version = link.version)
                mutable.value =
                    current.copy(
                        phase =
                            if (current.phase == ArtifactLinkPhase.SaveFailed)
                                ArtifactLinkPhase.Ready
                            else current.phase,
                        confirmed = updated,
                        draft = current.refreshedDraft(updated),
                        accessUnconfirmed = false,
                    )
            }
        }
    }

    private fun ArtifactLinkState.refreshedDraft(link: ArtifactLink): ArtifactAccessDraft {
        val localDraft = draft
        if (
            !link.canManage ||
                confirmed == null ||
                localDraft == null ||
                localDraft == confirmed.draftFor()
        )
            return link.draftFor()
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

    private fun siteUpdated(
        editor: ArtifactLinkEditor,
        key: ArtifactPolicyKey,
        result: ArtifactLinkUpdate,
    ) {
        editors.values.forEach {
            if (it !== editor) it.applySiteUpdate(key, result)
        }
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
