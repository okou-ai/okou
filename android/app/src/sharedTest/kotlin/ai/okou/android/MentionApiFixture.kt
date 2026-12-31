package ai.okou.android

import ai.okou.android.auth.WorkspaceSession
import ai.okou.android.chat.*
import ai.okou.android.settings.EnabledFeatureSwitches
import ai.okou.android.settings.WorkspaceSettingsService
import kotlinx.serialization.json.JsonPrimitive

internal const val MentionDeviceId = "ab825eac-e009-4291-bcc9-79653f4d0a79"
internal const val MentionPhoneDeviceId = "58163613-31e8-497d-a5e0-408bce1c1045"
internal const val MentionArtifactId = "eee10041-b45f-47fe-8ca1-ac72f3f67c90"
internal const val MentionDevicesPath = "/api/remote-devices/sync"

internal class ChromeMentionFixture(fixture: ComposerApiFixture) :
    WorkspaceSession by fixture.workspace {
    val work = ComputerChromeProfile("11223300-0000-4000-8000-000000000001", "Work")
    val second = ComputerChromeProfile("44556600-0000-4000-8000-000000000002", "Work")
    var allowed = true
    var enabled = true
    var switchReads = 0
    var discover: suspend () -> List<ComputerChromeProfile> = { listOf(work, second) }
    val hosts = mutableListOf<String>()

    init {
        // Choosing a Chrome profile rechecks the live grant independently of mentions.
        fixture.chats.interceptCommandPath("/api/remote-devices/directory", "GET") {
            """{"devices":[{"id":"$MentionDeviceId","displayName":"Mac","accessAllowed":$allowed,
                    "accessExpiresAt":null,"supportsTunnelV3":true,"serviceSessions":true,
                    "services":[{"service":"desktop","action":"${if (allowed) "allow" else "ask"}","expiresAt":null}],
                    "connections":[{"id":"$MentionDeviceId","kind":"desktop","displayName":"Mac",
                    "supportsRemoteDesktop":true,"lastSeenAt":null}]}]}"""
                .toJsonResponse()
        }
    }

    override val settings =
        object : WorkspaceSettingsService by fixture.workspace.settings {
            override suspend fun featureSwitches(): EnabledFeatureSwitches {
                switchReads++
                return EnabledFeatureSwitches(
                    if (enabled) listOf("okouChromeExtension") else emptyList(),
                )
            }
        }

    override val chromeProfileDiscovery = ChromeProfileDiscovery { host, checkOwner ->
        checkOwner()
        hosts += host
        discover()
    }
}

internal fun mentionDevices(title: String, id: String = MentionDeviceId, orgId: String = "org-a") =
    """{"userId":"user-a","orgId":"$orgId","reset":true,"throughSeq":1,"more":false,"deletes":[],
        "upserts":[
          {"id":"e4aa5c96-d748-480f-8ba1-de99778897ac","displayName":"Spare laptop",
           "hostKind":"desktop","appVersion":"2","osVersion":"macOS","supportedCapabilities":[]},
          {"id":"$MentionPhoneDeviceId","displayName":"Spare phone",
           "hostKind":"android","appVersion":"2","osVersion":"Android","supportedCapabilities":[]}],
        "live":{"owned":[
          {"id":"e4aa5c96-d748-480f-8ba1-de99778897ac","accessAllowed":true,"accessExpiresAt":null,"connections":[]},
          {"id":"$MentionPhoneDeviceId","accessAllowed":false,"accessExpiresAt":null,
           "connections":[{"id":"phone","kind":"android","lastSeenAt":null}]}],
        "shared":[
          {"id":"$id","displayName":${JsonPrimitive(title)},"accessAllowed":false,"sharedWithMe":true,
           "accessExpiresAt":null,"connections":[{"id":"host","kind":"desktop","displayName":"Host","lastSeenAt":null}]}]}}"""
        .toJsonResponse()
