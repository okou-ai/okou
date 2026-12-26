@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.generated.*
import ai.okou.android.api.generated.SendRequestVariant4DestinationVariant2 as ProjectDest
import ai.okou.android.chat.ComposerInlineMention as Mention
import ai.okou.android.chat.ComposerPrefillResult as PrefillResult
import java.util.Locale
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

internal class ComposerComputerPrefillTest : ChatComposerModelTestFixture() {
    private val homeTarget = ComposerTarget()
    private val projectTarget = ComposerTarget(projectId = CHAT_PROJECT)
    private val workspaceDraft = ServerDraftTarget()
    private val lowerDeviceId = MentionDeviceId
    private val upperDeviceId = MentionDeviceId.uppercase(Locale.ROOT)
    private val otherDeviceId = CHAT_PERSONAL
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

    private fun feedbackPart(
        quote: String,
        note: List<JsonObject> = emptyList(),
    ): JsonObject = buildJsonObject {
        put("type", JsonPrimitive("feedback"))
        put("quote", JsonPrimitive(quote))
        put("note", JsonArray(note))
    }

    private fun remoteDevicePart(
        deviceId: String,
        name: String = "Mac",
        profiles: List<ComputerChromeProfile> = emptyList(),
    ): JsonObject = ComposerMentionTarget.Computer(deviceId, name, profiles).messagePart()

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
    fun plainDraftMatchesDifferentUuidCasingAndPreservesProfilesAndAttachments() =
        check { service, store, create ->
            val file = attachmentRef()
            service.enableAttachments()
            val original =
                projectedDraft(
                    listOf(
                        textDraftPart("Check "),
                        computerSpan(upperDeviceId, "Mac", savedProfiles),
                        textDraftPart(" now"),
                    ),
                    listOf(file),
                )
            service.drafts[workspaceDraft] = original
            val model = openModel(create, projectTarget)

            assertEquals(
                PrefillResult.Ready,
                model.prefillComputer(lowerDeviceId, "Mac", CHAT_PROJECT),
            )
            advanceUntilIdle()

            assertEquals(original, service.drafts[workspaceDraft])
            assertTrue(service.firstInputs.isEmpty())
            val stored = store.journal().drafts.getValue(workspaceDraft.key)
            assertFalse(stored.dirty)
            assertEquals("Check @Mac now", stored.text)
            val expectedMention =
                Mention(6, 10, ComposerMentionTarget.Computer(upperDeviceId, "Mac", savedProfiles))
            assertEquals(listOf(expectedMention), stored.mentions)
            assertEquals(listOf(file), stored.attachments.mapNotNull { it.reference })

            settleAfter { model.send(projectTarget) }
            val sent = service.firstInputs.single()
            assertEquals(CHAT_PROJECT, (sent.destination as ProjectDest).projectId)
            val expectedParts =
                listOf(
                    textDraftPart("Check "),
                    remoteDevicePart(upperDeviceId, "Mac", savedProfiles),
                    textDraftPart(" now"),
                    file.draftPart(),
                )
            assertEquals(wireMessage(expectedParts), sent.userMessage)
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

    @Test
    fun quotedDraftSkipsPrefillWhenDeviceExistsBeforeOrAfterQuoteInEitherUuidCase() {
        for (existingId in listOf(lowerDeviceId, upperDeviceId)) {
            val cases =
                listOf(
                    listOf(
                        computerSpan(existingId, "Mac", savedProfiles),
                        feedbackPart("Quoted text", listOf(textDraftPart("Check"))),
                        textDraftPart("After"),
                    ),
                    listOf(
                        textDraftPart("Before"),
                        feedbackPart("Quoted text", listOf(textDraftPart("Check"))),
                        computerSpan(existingId, "Mac", savedProfiles),
                    ),
                )
            for (parts in cases) {
                assertPrefillKeepsDraft(parts)
            }
        }
    }

    @Test
    fun quotedDraftSkipsPrefillWhenDeviceExistsInQuoteNoteOrMiddleGapInEitherUuidCase() {
        for (existingId in listOf(lowerDeviceId, upperDeviceId)) {
            val cases =
                listOf(
                    listOf(
                        textDraftPart("Before"),
                        feedbackPart(
                            "Quoted text",
                            listOf(
                                textDraftPart("Run on "),
                                computerSpan(existingId, "Mac", savedProfiles),
                            ),
                        ),
                        textDraftPart("After"),
                    ),
                    listOf(
                        textDraftPart("Before"),
                        feedbackPart("First quote"),
                        computerSpan(existingId, "Mac", savedProfiles),
                        feedbackPart("Second quote"),
                        textDraftPart("After"),
                    ),
                )
            for (parts in cases) {
                assertPrefillKeepsDraft(parts)
            }
        }
    }

    @Test
    fun prefillStillInsertsForUnboundLabelAndDifferentDeviceWithSameNameAroundQuotes() {
        val cases =
            listOf(
                listOf(
                    textDraftPart("Before"),
                    feedbackPart("Quoted text", listOf(textDraftPart("@Mac note"))),
                    textDraftPart("@Mac after"),
                ) to
                    listOf(
                        remoteDevicePart(lowerDeviceId, "Mac"),
                        textDraftPart(" Before"),
                        feedbackPart("Quoted text", listOf(textDraftPart("@Mac note"))),
                        textDraftPart("@Mac after"),
                    ),
                listOf(
                    textDraftPart("Before"),
                    feedbackPart(
                        "Quoted text",
                        listOf(computerSpan(otherDeviceId, "Mac", savedProfiles)),
                    ),
                    computerSpan(otherDeviceId, "Mac"),
                ) to
                    listOf(
                        remoteDevicePart(lowerDeviceId, "Mac"),
                        textDraftPart(" Before"),
                        feedbackPart(
                            "Quoted text",
                            listOf(remoteDevicePart(otherDeviceId, "Mac", savedProfiles)),
                        ),
                        remoteDevicePart(otherDeviceId, "Mac"),
                    ),
                listOf(
                    feedbackPart("Quoted text"),
                    computerSpan(otherDeviceId, "Mac", savedProfiles),
                ) to
                    listOf(
                        remoteDevicePart(lowerDeviceId, "Mac"),
                        feedbackPart("Quoted text"),
                        remoteDevicePart(otherDeviceId, "Mac", savedProfiles),
                    ),
                listOf(computerSpan(otherDeviceId, "Mac", savedProfiles)) to
                    listOf(
                        remoteDevicePart(lowerDeviceId, "Mac"),
                        textDraftPart(" "),
                        remoteDevicePart(otherDeviceId, "Mac", savedProfiles),
                    ),
            )
        for ((initialParts, expectedSendParts) in cases) {
            check { service, _, create ->
                val file = attachmentRef()
                service.enableAttachments()
                service.drafts[workspaceDraft] = projectedDraft(initialParts, listOf(file))
                val model = openModel(create, homeTarget)

                assertEquals(PrefillResult.Ready, model.prefillComputer(lowerDeviceId, "Mac", null))
                advanceUntilIdle()

                assertTrue(service.firstInputs.isEmpty())
                settleAfter { model.send(homeTarget) }
                val sent = service.firstInputs.single()
                assertEquals(wireMessage(expectedSendParts + file.draftPart()), sent.userMessage)
            }
        }
    }

    @Test
    fun prefillPreservesIntentionallyRepeatedMentionsWithoutAddingOrCollapsing() {
        val cases =
            listOf(
                listOf(
                    computerSpan(upperDeviceId, "Mac", savedProfiles),
                    textDraftPart(" and "),
                    computerSpan(lowerDeviceId, "Mac"),
                ),
                listOf(
                    computerSpan(upperDeviceId, "Mac", savedProfiles),
                    feedbackPart("Quoted text", listOf(computerSpan(lowerDeviceId, "Mac"))),
                ),
            )
        for (parts in cases) {
            assertPrefillKeepsDraft(parts, withAttachment = false)
        }
    }
}
