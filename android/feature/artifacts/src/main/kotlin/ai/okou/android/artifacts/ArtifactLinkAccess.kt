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

class ArtifactLinkAccess
internal constructor(
    private val transport: ApiTransport,
    private val service: ApiTransport.Service<ArtifactsApi>,
) {
    private class PolicyLock {
        val mutex = Mutex()
        var users = 0
    }

    private val policyLocks = mutableMapOf<String, PolicyLock>()

    suspend fun read(
        source: ArtifactLinkSource,
        onArtifactId: (String) -> Unit = {},
    ): ArtifactLink =
        when (source) {
            is ArtifactLinkSource.File ->
                withPolicy("file:${source.id}") {
                    transport.read(service) { artifactVisibility(it, source.id) }.fileLink()
                }
            is ArtifactLinkSource.LegacyDeployment -> legacyDeploymentLink(source.id)
            is ArtifactLinkSource.SiteAlias -> currentSiteLink(source)
            is ArtifactLinkSource.Website -> websiteLink(source, onArtifactId)
        }

    suspend fun update(
        source: ArtifactLinkSource,
        confirmed: ArtifactLink,
        draft: ArtifactAccessDraft,
    ): ArtifactLink =
        when (source) {
            is ArtifactLinkSource.File ->
                withPolicy("file:${source.id}") {
                    writeAudience(confirmed, draft).fileLink()
                }
            is ArtifactLinkSource.SiteAlias,
            is ArtifactLinkSource.Website -> {
                val siteId = checkNotNull(confirmed.siteId)
                withPolicy("site:$siteId") {
                    val status = writeAudience(confirmed, draft)
                    status.siteLink(siteId, confirmed.address, confirmed.version)
                }
            }
            is ArtifactLinkSource.LegacyDeployment -> error("Legacy deployments are read-only")
        }

    private suspend fun writeAudience(
        confirmed: ArtifactLink,
        draft: ArtifactAccessDraft,
    ): ArtifactVisibility {
        val artifactId = checkNotNull(confirmed.artifactId)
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
        return retryArtifactOperation(canRetry = { safeToRetry }) {
            if (draft.audience == confirmed.audience) {
                // Older servers can ignore expectedVisibility, and it never checks the role.
                // Recheck both before each role-only attempt, including retries after backoff.
                val latest = transport.read(service) { artifactVisibility(it, artifactId) }
                if (
                    draft == confirmed.draftFor() ||
                        latest.visibility.name != confirmed.audience.name ||
                        latest.audienceRole?.toDomain() != confirmed.audienceRole
                )
                    return@retryArtifactOperation latest
            }
            try {
                transport.write(service) { updateArtifactVisibility(it, artifactId, update) }
            } catch (error: Exception) {
                safeToRetry = error.canRetryUnexecutedWrite()
                throw error
            }
        }
    }

    // Catalog and chat can operate on the same policy. Wait for that policy's
    // in-flight operation without blocking requests for other artifacts.
    private suspend fun <T> withPolicy(key: String, operation: suspend () -> T): T {
        val lock =
            synchronized(policyLocks) {
                policyLocks.getOrPut(key, ::PolicyLock).also { it.users++ }
            }
        try {
            return lock.mutex.withLock { operation() }
        } finally {
            synchronized(policyLocks) {
                lock.users--
                if (lock.users == 0) policyLocks.remove(key)
            }
        }
    }

    private suspend fun currentSiteLink(
        alias: ArtifactLinkSource.SiteAlias,
        hostname: String? = null,
    ): ArtifactLink = coroutineScope {
        val visibility = async {
            withPolicy("site:${alias.siteId}") {
                transport.read(service) { artifactVisibility(it, alias.artifactId) }
            }
        }
        val site = transport.read(service) { artifactSiteUrl(it, alias.publicSlug, hostname) }
        if (site.siteId != alias.siteId) throw ApiFailure.IncompatibleResponse()
        val address =
            parseHttpsUrl(site.effectiveUrl ?: site.url) ?: throw ApiFailure.IncompatibleResponse()
        visibility.await().siteLink(site.siteId, address, ArtifactLinkVersion.CurrentSite)
    }

    private suspend fun websiteLink(
        source: ArtifactLinkSource.Website,
        onArtifactId: (String) -> Unit,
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
        return withPolicy("site:${site.siteId}") {
            transport
                .read(service) { artifactVisibility(it, artifactId) }
                .siteLink(site.siteId, address, version)
        }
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

class ArtifactLinkEditor(
    private val source: ArtifactLinkSource,
    private val access: ArtifactLinkAccess,
    private val scope: CoroutineScope,
    private val beginLinkLookup: (ArtifactLinkSource) -> (String) -> Unit = { {} },
    private val onSessionFailure: (Exception) -> Unit,
) {
    private val mutable = MutableStateFlow(ArtifactLinkState())
    val state = mutable.asStateFlow()
    private var readJob: Job? = null
    private var generation = 0L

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
                    access.read(source) { id ->
                        if (generation == requestGeneration) confirm(id)
                    }
                }
                if (generation != requestGeneration) return@launch
                link.artifactId?.let(confirm)
                mutable.value = refreshedState(mutable.value, link, background)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (generation != requestGeneration) return@launch
                onSessionFailure(error)
                val latest = mutable.value
                mutable.value =
                    when {
                        error.linkUnavailable() -> ArtifactLinkState(ArtifactLinkPhase.Unavailable)
                        error is ApiFailure.IncompatibleResponse ->
                            ArtifactLinkState(ArtifactLinkPhase.ReadFailed)
                        background && latest.usable != null -> latest.copy(refreshing = false)
                        else ->
                            latest.copy(
                                phase = ArtifactLinkPhase.ReadFailed,
                                refreshing = false,
                            )
                    }
            } finally {
                if (generation == requestGeneration) readJob = null
            }
        }
    }

    fun cancelRead() {
        val active = readJob
        readJob = null
        generation++
        active?.cancel()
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
        if (!mutable.value.busy) mutable.value = ArtifactLinkState()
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
        generation++
        mutable.value = current.copy(phase = ArtifactLinkPhase.Saving, refreshing = false)
        scope.launch {
            try {
                val saved = access.update(source, confirmed, draft)
                val phase =
                    if (
                        saved.audience != draft.audience ||
                            (draft.role != null && saved.audienceRole != draft.role)
                    )
                        ArtifactLinkPhase.AccessChanged
                    else ArtifactLinkPhase.Ready
                mutable.value = ArtifactLinkState(phase, saved)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                onSessionFailure(error)
                mutable.value =
                    if (error.linkUnavailable()) ArtifactLinkState(ArtifactLinkPhase.Unavailable)
                    else
                        current.copy(
                            phase = ArtifactLinkPhase.SaveFailed,
                            refreshing = false,
                            accessUnconfirmed =
                                current.accessUnconfirmed || !error.writeDidNotExecute(),
                        )
            }
        }
    }

    private fun refreshedState(
        latest: ArtifactLinkState,
        link: ArtifactLink,
        background: Boolean,
    ): ArtifactLinkState {
        val previousConfirmed = latest.confirmed
        val localDraft = latest.draft
        val hadLocalEdit =
            background &&
                previousConfirmed != null &&
                localDraft != null &&
                localDraft != previousConfirmed.draftFor()
        if (!hadLocalEdit || !link.canManage) {
            return ArtifactLinkState(ArtifactLinkPhase.Ready, link)
        }
        val base = link.draftFor(localDraft.audience)
        val keepRole =
            link.audienceRole != null &&
                localDraft.role != null &&
                (localDraft.audience == ArtifactAudience.ORGANIZATION ||
                    (localDraft.audience == ArtifactAudience.PUBLIC &&
                        link.audience == ArtifactAudience.PUBLIC))
        val preservedDraft = if (keepRole) base.copy(role = localDraft.role) else base
        return ArtifactLinkState(ArtifactLinkPhase.Ready, link, draft = preservedDraft)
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
        val created = ArtifactLinkEditor(source, access, scope, beginLinkLookup, onSessionFailure)
        editors[source] = created
        trim(keep = source)
        return created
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

private fun Exception.linkUnavailable(): Boolean =
    this is ApiFailure.Http && status in setOf(403, 404, 410)
