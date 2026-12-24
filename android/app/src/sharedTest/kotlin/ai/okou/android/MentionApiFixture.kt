package ai.okou.android

import kotlinx.serialization.json.JsonPrimitive

internal const val MentionDeviceId = "ab825eac-e009-4291-bcc9-79653f4d0a79"
internal const val MentionArtifactId = "eee10041-b45f-47fe-8ca1-ac72f3f67c90"
internal const val MentionCandidatesPath =
    "/api/chat-threads/$CHAT_IN_PROJECT/artifact-mention-candidates"
internal const val MentionDevicesPath = "/api/remote-devices/directory"

internal fun mentionDevices(title: String, id: String = MentionDeviceId) =
    jsonResponse(
        """{"devices":[
            {"id":"$id","displayName":${JsonPrimitive(title)},"accessAllowed":false,"sharedWithMe":true,
             "accessExpiresAt":null,"connections":[{"id":"host","kind":"desktop","displayName":"Host","lastSeenAt":null}]},
            {"id":"e4aa5c96-d748-480f-8ba1-de99778897ac","displayName":"Spare laptop",
             "accessAllowed":true,"accessExpiresAt":null,"connections":[]},
            {"id":"58163613-31e8-497d-a5e0-408bce1c1045","displayName":"Spare phone",
             "accessAllowed":false,"accessExpiresAt":null,
             "connections":[{"id":"phone","kind":"android","displayName":"Phone","lastSeenAt":null}]}
        ]}""",
    )

internal fun mentionArtifacts(
    title: String,
    id: String = MentionArtifactId,
    project: String = CHAT_PROJECT,
    more: Boolean = false,
) =
    jsonResponse(
        """{"projectId":"$project","artifacts":[
        {"id":"$id","title":${JsonPrimitive(title)},"kind":"file",
        "sourceChatThread":{"id":"$CHAT_IN_PROJECT","title":"Project chat"}}
    ],"nextCursor":${if (more) "\"next\"" else "null"}}""",
    )
