package ai.okou.android.remotedevices

import ai.okou.android.api.OkouJson
import ai.okou.android.chat.isStrictUuid
import java.nio.ByteBuffer
import java.util.Locale
import kotlin.time.Instant
import kotlinx.serialization.Serializable

/** Only these two fields belong to a message. The rest of the summary is session-local. */
@Serializable
data class ChromeProfile(val profileId: String, val name: String) {
    val valid: Boolean
        get() = isStrictUuid(profileId) && name.length in 1..80 && name.isComputerLabel()
}

data class ChromeProfileGrant(val host: String, val expiresAt: Instant?)

// The directory is a preflight only. The scoped ticket checks node.chrome.v2 and the live grant.
fun RemoteDeviceItem.chromeProfileGrant(now: Instant): ChromeProfileGrant? {
    if (!isLinkedComputer || sharedWithMe || !supportsTunnelV3) return null
    val allow = controlPolicy(now) as? RemoteDeviceControlPolicy.Allow ?: return null
    val host = connections.firstOrNull { it.supportsRemoteDesktop }?.id ?: return null
    return ChromeProfileGrant(host, allow.expiresAt)
}

// A computer name or profile snapshot must be valid Unicode and storable in JSONB.
private val invalidLabel = Regex("[\\x00\\p{Cs}]")

fun String.isComputerLabel(): Boolean = !invalidLabel.containsMatchIn(this)

@Serializable
private data class ProfileSummary(
    val profileId: String,
    val name: String,
    val version: String,
    val active: Long,
    val compatible: Boolean,
)

internal suspend fun ComputerStream.readChromeProfiles(): List<ChromeProfile> {
    openService("chrome-profiles")
    // The service pushes one array after "opened". It takes no command or browser action.
    val length = ByteBuffer.wrap(read(4)).int
    require(length in 1..1_048_576)
    val summaries =
        OkouJson.decodeFromString<List<ProfileSummary>>(
            read(length).decodeToString(throwOnInvalidSequence = true),
        )
    require(summaries.size <= 32)
    return summaries
        .mapNotNull {
            require(it.version.length <= 80 && it.active >= 0 && isStrictUuid(it.profileId))
            if (!it.compatible || it.name.isEmpty()) null
            else ChromeProfile(it.profileId, it.name).also { profile -> require(profile.valid) }
        }
        .distinctBy { it.profileId.lowercase(Locale.ROOT) }
}
