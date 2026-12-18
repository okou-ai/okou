package ai.okou.android.push

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class AndroidPushPayloadTest {
    @Test
    fun parsesValidCompletedAndFailedPayloadsAndIgnoresUnknownFields() {
        val completed =
            AndroidPushPayloadParser.parse(
                """{"version":1,"userId":"user_1","workspaceId":"org_1","threadId":"thread_1","runId":"run_1","status":"completed","notificationId":"run_1:completed","title":"Okou","body":"Task finished","extraField":true}""",
            )
        assertEquals(
            AndroidPushPayload(
                version = 1,
                userId = "user_1",
                workspaceId = "org_1",
                threadId = "thread_1",
                runId = "run_1",
                status = AndroidPushRunStatus.Completed,
                notificationId = "run_1:completed",
                title = "Okou",
                body = "Task finished",
            ),
            completed,
        )

        val failed =
            AndroidPushPayloadParser.parse(
                """{"version":1,"userId":"user_1","workspaceId":"org_1","threadId":"thread_1","runId":"run_2","status":"failed","notificationId":"run_2:failed","title":"Okou","body":"Task failed"}""",
            )
        assertNotNull(failed)
        assertEquals(AndroidPushRunStatus.Failed, failed?.status)
    }

    @Test
    fun rejectsMalformedUnknownVersionOrIncompletePayloads() {
        val invalid =
            listOf(
                null,
                "",
                "   ",
                "not json",
                "{}",
                """{"version":2,"userId":"u","workspaceId":"w","threadId":"t","runId":"r","status":"completed","notificationId":"r:completed","title":"Okou","body":"Done"}""",
                """{"version":1,"userId":"u","workspaceId":"w","threadId":"t","runId":"r","status":"cancelled","notificationId":"r:cancelled","title":"Okou","body":"Done"}""",
                """{"version":1,"userId":" ","workspaceId":"w","threadId":"t","runId":"r","status":"completed","notificationId":"r:completed","title":"Okou","body":"Done"}""",
                """{"version":1,"userId":"u","workspaceId":"","threadId":"t","runId":"r","status":"completed","notificationId":"r:completed","title":"Okou","body":"Done"}""",
                """{"version":1,"userId":"u","workspaceId":"w","threadId":"t","runId":"r","status":"completed","notificationId":"","title":"Okou","body":"Done"}""",
                """{"version":1,"userId":"u","workspaceId":"w","threadId":"t","runId":"r","status":"completed","notificationId":"r:completed","title":"Okou","body":" "}""",
            )
        for (raw in invalid) {
            assertNull("Expected null for $raw", AndroidPushPayloadParser.parse(raw))
        }
    }

    @Test
    fun resolvesFirebaseConfigOnlyForRegisteredReleaseAndDebugPackages() {
        val release = FirebasePushConfigs.forApplicationId("ai.okou.android")
        assertNotNull(release)
        assertEquals(
            PushApplicationId.AI_OKOU_ANDROID,
            release?.apiApplicationId,
        )
        assertEquals("1:662642595011:android:ebbda5d6953a70cad33e76", release?.firebaseAppId)
        assertEquals("vm0-ai-488909", release?.projectId)
        assertEquals("662642595011", release?.gcmSenderId)

        val debug = FirebasePushConfigs.forApplicationId("ai.okou.android.debug")
        assertNotNull(debug)
        assertEquals(
            PushApplicationId.AI_OKOU_ANDROID_DEBUG,
            debug?.apiApplicationId,
        )
        assertEquals("1:662642595011:android:927751588203112cd33e76", debug?.firebaseAppId)

        assertNull(FirebasePushConfigs.forApplicationId("ai.okou.android.other"))
    }

    @Test
    fun confirmedPushBindingPreservesLegacyPersistedApplicationIdWireFormat() {
        val json = Json { ignoreUnknownKeys = true }
        val legacyRelease =
            """{"apiOrigin":"https://api.okou.ai","userId":"u1","sessionId":"s1","applicationId":"ai.okou.android","fcmToken":"tok1","revision":2}"""
        val decodedRelease = json.decodeFromString<ConfirmedPushBinding>(legacyRelease)
        assertEquals(PushApplicationId.AI_OKOU_ANDROID, decodedRelease.applicationId)
        assertEquals(legacyRelease, json.encodeToString(decodedRelease))

        val legacyDebug = legacyRelease.replace("ai.okou.android", "ai.okou.android.debug")
        val decodedDebug = json.decodeFromString<ConfirmedPushBinding>(legacyDebug)
        assertEquals(PushApplicationId.AI_OKOU_ANDROID_DEBUG, decodedDebug.applicationId)
        assertEquals(legacyDebug, json.encodeToString(decodedDebug))
    }
}
