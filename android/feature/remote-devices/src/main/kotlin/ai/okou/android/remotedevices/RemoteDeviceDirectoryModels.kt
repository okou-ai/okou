package ai.okou.android.remotedevices

import ai.okou.android.chat.RemoteDeviceAccessTarget
import ai.okou.android.chat.RemoteDevicePolicyAction
import ai.okou.android.chat.RemoteDevicePolicyService
import ai.okou.android.chat.RemoteDeviceResourcePolicy
import ai.okou.android.chat.RemoteDeviceServicePolicy
import kotlin.time.Instant

const val RemoteDeviceNameMaxLength = 120
const val RemoteDeviceSharingMaxMembers = 100

private val stableComputerVersionRegex = Regex("^\\d+\\.\\d+\\.\\d+$")

enum class RemoteDeviceSoftwareProduct {
    DESKTOP,
    NODE,
}

data class RemoteDeviceSoftwareInfo(
    val product: RemoteDeviceSoftwareProduct,
    val version: String,
    val supportsRemoteUpdate: Boolean,
)

data class RemoteDeviceConnectionInfo(
    val id: String,
    val displayName: String,
    val lastSeenAt: String?,
    val supportsTerminal: Boolean = false,
    val supportsRemoteDesktop: Boolean = false,
)

sealed interface RemoteDeviceSharingAudience {
    data object Private : RemoteDeviceSharingAudience

    data object Organization : RemoteDeviceSharingAudience

    data class Members(val userIds: List<String>) : RemoteDeviceSharingAudience
}

enum class RemoteDeviceDuration(val wireValue: String) {
    HOUR_1("1h"),
    HOURS_24("24h"),
    DAYS_7("7d"),
    DAYS_14("14d"),
    DAYS_30("30d"),
    ALWAYS("always");

    companion object {
        val defaultChoices: List<RemoteDeviceDuration> = listOf(HOUR_1, HOURS_24, DAYS_7, ALWAYS)

        fun availableFor(accessDurations: List<String>?): List<RemoteDeviceDuration> {
            val allowed = accessDurations ?: return defaultChoices
            return entries.filter { it.wireValue in allowed }
        }
    }
}

sealed interface RemoteDevicePolicyChoice {
    data object Ask : RemoteDevicePolicyChoice

    data class Allow(val duration: RemoteDeviceDuration) : RemoteDevicePolicyChoice

    data object Deny : RemoteDevicePolicyChoice

    data object StopNetwork : RemoteDevicePolicyChoice
}

sealed interface RemoteDeviceControlPolicy {
    data class Allow(val expiresAt: Instant?) : RemoteDeviceControlPolicy

    data object Partial : RemoteDeviceControlPolicy

    data object Ask : RemoteDeviceControlPolicy

    data object Deny : RemoteDeviceControlPolicy

    /** A successful write has no policy payload. A fresh directory item replaces this status. */
    enum class Saved : RemoteDeviceControlPolicy {
        Syncing,
        Unconfirmed,
    }
}

/**
 * Shared catalog identity. Only a live RemoteDeviceItem can supply presence, access or sessions.
 */
sealed interface ComputerCatalogItem {
    val id: String
    val displayName: String
    val isAndroidHost: Boolean
    val sharedWithMe: Boolean
    val product: RemoteDeviceSoftwareProduct?

    fun matchesSearch(keyword: String): Boolean =
        displayName.contains(keyword.trim(), ignoreCase = true)
}

data class SavedComputer(
    override val id: String,
    override val displayName: String,
    override val isAndroidHost: Boolean = false,
    override val product: RemoteDeviceSoftwareProduct? = null,
) : ComputerCatalogItem {
    override val sharedWithMe
        get() = false
}

data class RemoteDeviceItem(
    override val id: String,
    override val displayName: String,
    val connections: List<RemoteDeviceConnectionInfo> = emptyList(),
    val accessDurations: List<String>? = null,
    val sharing: RemoteDeviceSharingAudience? = null,
    override val sharedWithMe: Boolean = false,
    val managed: Boolean = false,
    val ownerAccess: Boolean = false,
    val unifiedAccess: Boolean = false,
    val batchAccess: Boolean = false,
    val serviceSessions: Boolean = false,
    val services: List<RemoteDeviceServicePolicy>? = null,
    val software: RemoteDeviceSoftwareInfo? = null,
    val resourcePolicy: RemoteDeviceResourcePolicy? = null,
    val supportsTunnelV3: Boolean = false,
    val supportsResources: Boolean = false,
    override val isAndroidHost: Boolean = false,
    val lastAccessedAt: Instant? = null,
    val savedPolicy: RemoteDeviceControlPolicy.Saved? = null,
) : ComputerCatalogItem {
    override val product
        get() = software?.product

    val canManage: Boolean
        get() = !sharedWithMe

    val isLinkedComputer: Boolean
        get() = connections.isNotEmpty()

    val canShare: Boolean
        get() = canManage && sharing != null

    val effectiveUnifiedAccess: Boolean
        get() = unifiedAccess && !batchAccess

    val primaryAccessTarget: RemoteDeviceAccessTarget
        get() =
            if (effectiveUnifiedAccess) RemoteDeviceAccessTarget.MAC
            else RemoteDeviceAccessTarget.CONTROL

    val availableDurations: List<RemoteDeviceDuration>
        get() = RemoteDeviceDuration.availableFor(accessDurations)

    val latestConnectionSeenAt: String?
        get() = latestRemoteDeviceTimestamp(connections.map { it.lastSeenAt })

    // A sync status replaces the label only. It must never enable an unsupported control.
    fun displayedPolicy(now: Instant): RemoteDeviceControlPolicy? =
        savedPolicy ?: controlPolicy(now)

    fun controlPolicy(now: Instant): RemoteDeviceControlPolicy? {
        val raw = services ?: return null
        val controlItems = buildList {
            for (policy in raw) {
                if (policy.service != RemoteDevicePolicyService.FORWARD) {
                    add(policy.action to parseRemoteDeviceInstant(policy.expiresAt))
                }
            }
            resourcePolicy?.let { add(it.action to parseRemoteDeviceInstant(it.expiresAt)) }
        }
        if (controlItems.isEmpty()) return null
        val effective = controlItems.map { (action, expiresAt) ->
            val currentAction =
                if (expiresAt != null && expiresAt <= now) RemoteDevicePolicyAction.ASK else action
            currentAction to expiresAt
        }
        val active = effective.filter { it.first == RemoteDevicePolicyAction.ALLOW }
        if (active.size != effective.size) {
            if (active.isNotEmpty()) return RemoteDeviceControlPolicy.Partial
            val denied = effective.any { it.first == RemoteDevicePolicyAction.DENY }
            return if (denied) RemoteDeviceControlPolicy.Deny else RemoteDeviceControlPolicy.Ask
        }
        val earliestExpiry = active.mapNotNull { it.second }.minOrNull()
        return RemoteDeviceControlPolicy.Allow(earliestExpiry)
    }

    fun isForwardAccessAllowed(now: Instant): Boolean {
        val raw = services ?: return false
        return raw.any { policy ->
            policy.service == RemoteDevicePolicyService.FORWARD &&
                policy.action == RemoteDevicePolicyAction.ALLOW &&
                (policy.expiresAt == null ||
                    (parseRemoteDeviceInstant(policy.expiresAt)?.let { it > now } == true))
        }
    }

    override fun matchesSearch(keyword: String): Boolean {
        val trimmed = keyword.trim()
        return super.matchesSearch(trimmed) ||
            connections.any { it.displayName.contains(trimmed, ignoreCase = true) }
    }

    /** The system the computer runs, in the words of iOS `ChatComputer.platform`. */
    fun platform(presence: RemoteDeviceHostPresence?): String? {
        if (software?.product == RemoteDeviceSoftwareProduct.DESKTOP) return "macOS"
        val version = presence?.osVersion?.takeIf(String::isNotBlank) ?: return null
        return if (version.contains("linux", ignoreCase = true)) "Linux" else version
    }

    fun timedExpiries(): List<Instant> = buildList {
        services?.forEach { policy ->
            if (policy.action == RemoteDevicePolicyAction.ALLOW) {
                parseRemoteDeviceInstant(policy.expiresAt)?.let(::add)
            }
        }
        if (resourcePolicy?.action == RemoteDevicePolicyAction.ALLOW) {
            parseRemoteDeviceInstant(resourcePolicy.expiresAt)?.let(::add)
        }
    }
}

data class RemoteDeviceReleasesInfo(
    val desktop: String? = null,
    val node: String? = null,
) {
    fun latestFor(product: RemoteDeviceSoftwareProduct): String? =
        when (product) {
            RemoteDeviceSoftwareProduct.DESKTOP -> desktop
            RemoteDeviceSoftwareProduct.NODE -> node
        }
}

enum class RemoteDeviceHostLiveState {
    Checking,
    Online,
    Offline,
    Unavailable,
}

data class RemoteDeviceHostPresence(
    val state: RemoteDeviceHostLiveState,
    val lastSeenAt: String? = null,
    val osVersion: String? = null,
)

data class WorkspaceMemberSummary(
    val userId: String,
    val email: String,
    val firstName: String?,
    val lastName: String?,
    val imageUrl: String,
    val isAdmin: Boolean,
) {
    val displayName: String
        get() =
            listOfNotNull(firstName?.trim(), lastName?.trim())
                .filter { it.isNotEmpty() }
                .joinToString(" ")
                .ifEmpty { email }
}

data class CloudComputersMemberUsage(
    val userId: String,
    val displayName: String,
    val active: Int,
)

data class CloudComputersUsage(
    val limit: Int,
    val active: Int,
    val available: Int,
    val memberUsage: List<CloudComputersMemberUsage> = emptyList(),
) {
    fun activeFor(userId: String?): Int {
        if (userId == null) return 0
        return memberUsage.firstOrNull { it.userId == userId }?.active ?: 0
    }

    fun othersActiveFor(userId: String?): Int = (active - activeFor(userId)).coerceAtLeast(0)
}

fun hasComputerUpdate(version: String, latest: String?): Boolean {
    if (latest == null) return false
    if (
        !stableComputerVersionRegex.matches(version) || !stableComputerVersionRegex.matches(latest)
    ) {
        return false
    }
    val installed = version.split('.').map { it.toLongOrNull() ?: return false }
    val available = latest.split('.').map { it.toLongOrNull() ?: return false }
    for (index in installed.indices) {
        val next = available.getOrNull(index) ?: return false
        if (next != installed[index]) {
            return next > installed[index]
        }
    }
    return false
}

fun isSharingAudienceExpanded(
    before: RemoteDeviceSharingAudience,
    after: RemoteDeviceSharingAudience,
): Boolean {
    if (before is RemoteDeviceSharingAudience.Organization) return false
    return when (after) {
        RemoteDeviceSharingAudience.Private -> false
        RemoteDeviceSharingAudience.Organization -> true
        is RemoteDeviceSharingAudience.Members -> {
            val previousIds =
                (before as? RemoteDeviceSharingAudience.Members)?.userIds.orEmpty().toSet()
            after.userIds.any { it !in previousIds }
        }
    }
}

fun parseRemoteDeviceInstant(value: String?): Instant? = value?.let {
    Instant.parseOrNull(it)
}

fun latestRemoteDeviceTimestamp(values: Iterable<String?>): String? =
    values
        .mapNotNull { raw -> parseRemoteDeviceInstant(raw)?.let { instant -> instant to raw } }
        .maxByOrNull { it.first }
        ?.second
