@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.generated.*
import ai.okou.android.chat.ComposerPrefillResult as PrefillResult
import java.util.Locale
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

internal class ComposerComputerPrefillTest : ChatComposerModelTestFixture() {
    private val homeTarget = ComposerTarget()
    private val workspaceDraft = ServerDraftTarget()
    private val lowerDeviceId = MentionDeviceId
    private val upperDeviceId = MentionDeviceId.uppercase(Locale.ROOT)
    private val savedProfiles = listOf(ComputerChromeProfile(CHAT_EVENT, "Work"))

    private fun projectedDraft(
        parts: List<JsonObject>,
        attachments: List<ChatAttachmentReference> = emptyList(),
    ): ComposerDraft = buildJsonObject {
        put(
            "draftUserMessage",
            buildJsonObject {
                put("version", JsonPrimitive(1))
                put("parts", JsonArray(parts + attachments.map { it.draftPart() }))
            },
        )
        put(
            "draftAttachments",
            if (attachments.isEmpty()) JsonNull
            else
                JsonArray(
                    attachments.map {
                        buildJsonObject {
                            put("id", JsonPrimitive(it.id))
                            put("url", JsonPrimitive(checkNotNull(it.url)))
                            put("filename", JsonPrimitive(it.filename))
                            put("contentType", JsonPrimitive(it.contentType))
                            put("size", JsonPrimitive(checkNotNull(it.size)))
                        }
                    },
                ),
        )
    }

    private fun computerSpan(
        deviceId: String,
        name: String = "Mac",
        profiles: List<ComputerChromeProfile> = emptyList(),
    ): JsonObject = buildJsonObject {
        put("type", JsonPrimitive("text"))
        put("text", JsonPrimitive("@$name"))
        put("remoteDeviceId", JsonPrimitive(deviceId))
        if (profiles.isNotEmpty()) {
            put("chromeProfiles", Json.encodeToJsonElement(profiles))
        }
    }

    private fun assertPrefillKeepsDraft(
        parts: List<JsonObject>,
        prefillId: String = lowerDeviceId,
        withAttachment: Boolean = true,
    ) = check { service, store, create ->
        val attachments =
            if (withAttachment) {
                service.enableAttachments()
                listOf(attachmentRef())
            } else emptyList()
        val original = projectedDraft(parts, attachments)
        service.drafts[workspaceDraft] = original
        val model = openModel(create, homeTarget)

        assertEquals(PrefillResult.Ready, model.prefillComputer(prefillId, "Mac", null))
        advanceUntilIdle()

        assertEquals(original, service.drafts[workspaceDraft])
        assertTrue(service.firstInputs.isEmpty())
        val stored = store.journal().drafts.getValue(workspaceDraft.key)
        assertFalse(stored.dirty)
        assertEquals(original.messageParts(), stored.messageParts())
        assertEquals(attachments, stored.attachments.mapNotNull { it.reference })

        settleAfter { model.send(homeTarget) }
        val sent = service.firstInputs.single()
        assertEquals(wireMessage(checkNotNull(original.messageParts())), sent.userMessage)
    }

    @Test
    fun lowercasePlainDraftMatchesUppercasePrefillWithoutEditing() =
        assertPrefillKeepsDraft(
            listOf(
                computerSpan(lowerDeviceId, "Mac", savedProfiles),
                textDraftPart(" status"),
            ),
            prefillId = upperDeviceId,
            withAttachment = false,
        )
}
