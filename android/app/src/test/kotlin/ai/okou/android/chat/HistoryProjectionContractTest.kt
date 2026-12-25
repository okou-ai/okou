package ai.okou.android.chat

import ai.okou.android.*
import kotlinx.serialization.json.*
import org.junit.Assert.assertEquals
import org.junit.Test

class HistoryProjectionContractTest {
    @Test
    fun sameNameReferencesKeepTheirTargetsAndOrderedProfilesInBodyAndNote() {
        val id = "12345678-1234-4234-8234-123456789abc"
        val other = "22345678-1234-4234-8234-123456789abc"
        val template =
            """{"type":"presentation","selection":{"templateId":"slides","outputFormat":"pptx"}}"""
        val profiles =
            """[{"profileId":"$other","name":"Office"},{"profileId":"$id","name":"个人"}]"""
        val parts =
            """
            {"type":"chat_thread","threadId":"$id","titleSnapshot":"Weekly"},
            {"type":"project","projectId":"$id","nameSnapshot":"Weekly"},
            {"type":"remote_device","deviceId":"$id","nameSnapshot":"Weekly","chromeProfiles":$profiles},
            {"type":"artifact","artifactId":"$id","titleSnapshot":"Weekly"},
            {"type":"template","titleSnapshot":"Weekly","template":$template},
            {"type":"workspace_file","workspaceId":"$id","path":"src/Weekly","entryKind":"file"},
            {"type":"workspace_file","workspaceId":"$id","path":"src/Weekly","entryKind":"directory"},
            {"type":"workspace_skill","workspaceId":"$id","path":"skills/Weekly","scope":"personal","name":"Weekly"},
            {"type":"chat_thread","threadId":"$other","titleSnapshot":"Weekly"}
        """
                .trimIndent()
        val document =
            Json.parseToJsonElement(
                """{"version":1,"parts":[{"type":"chat_thread","threadId":"$id","titleSnapshot":"Origin","runId":"$other"},$parts,{"type":"feedback","quote":"Quote","note":[$parts]}]}""",
            )
        val blocks = projectUserMessageBlocks(document)
        val note = checkNotNull(blocks.last().feedback).note
        assertEquals(blocks.dropLast(1), note)
        assertEquals(
            listOf(
                HistoryInlineReference.Chat(id),
                HistoryInlineReference.Project(id),
                HistoryInlineReference.Computer(
                    id,
                    listOf(ComputerChromeProfile(other, "Office"), ComputerChromeProfile(id, "个人")),
                ),
                HistoryInlineReference.Artifact(id),
                HistoryInlineReference.Template(parseJsonObject(template)),
                HistoryInlineReference.WorkspaceFile(id, "src/Weekly", false),
                HistoryInlineReference.WorkspaceFile(id, "src/Weekly", true),
                HistoryInlineReference.Skill(id, "skills/Weekly", "personal"),
                HistoryInlineReference.Chat(other),
            ),
            note.map { it.inlineReference },
        )
        assertEquals(
            "WeeklyWeeklyWeekly · Office · 个人WeeklyWeekly@src/Weekly@src/Weekly/WeeklyWeekly",
            note.userSummaryText(),
        )
    }

    @Test
    fun invalidTargetsDoNotBorrowTrustFromTheirSnapshots() {
        val id = "12345678-1234-4234-8234-123456789abc"
        val document =
            Json.parseToJsonElement(
                """
            {"version":1,"parts":[
              {"type":"chat_thread","threadId":"invalid","titleSnapshot":"Weekly"},
              {"type":"project","nameSnapshot":"Weekly"},
              {"type":"remote_device","deviceId":"$id","nameSnapshot":"Weekly","chromeProfiles":[{"profileId":"bad","name":"Private"}]},
              {"type":"remote_device","deviceId":"$id","nameSnapshot":"Weekly","chromeProfiles":[]},
              {"type":"template","titleSnapshot":"Weekly","template":{"type":"document","selection":{}}}
            ]}
        """
                    .trimIndent(),
            )
        val blocks = projectUserMessageBlocks(document)
        assertEquals(List(5) { HistoryBlockKind.Unsupported }, blocks.map { it.kind })
        assertEquals("", blocks.userSummaryText())
    }

    @Test
    fun plainComputerReferenceDecodesWithoutChromeProfilesAndFormatsPlainLabel() {
        val id = "12345678-1234-4234-8234-123456789abc"
        val document =
            Json.parseToJsonElement(
                """{"version":1,"parts":[{"type":"remote_device","deviceId":"$id","nameSnapshot":"Mac"}]}""",
            )
        val blocks = projectUserMessageBlocks(document)
        assertEquals(
            listOf(HistoryInlineReference.Computer(id, emptyList())),
            blocks.map { it.inlineReference },
        )
        assertEquals("Mac", blocks.userSummaryText())
    }

    @Test
    fun chromeProfileNamesRespect80CodePointBoundaryInHistoryBodyAndNote() {
        val deviceId = "12345678-1234-4234-8234-123456789abc"
        val firstId = "22345678-1234-4234-8234-123456789abc"
        val secondId = "32345678-1234-4234-8234-123456789abc"
        val rocket = "\uD83D\uDE80"
        val mixed = "a".repeat(MaxComputerChromeProfileNameCodePoints - 1) + rocket
        val emoji = rocket.repeat(MaxComputerChromeProfileNameCodePoints)
        val profiles =
            listOf(ComputerChromeProfile(firstId, mixed), ComputerChromeProfile(secondId, emoji))
        val validPart =
            """{"type":"remote_device","deviceId":"$deviceId","nameSnapshot":"Mac","chromeProfiles":${Json.encodeToJsonElement(profiles)}}"""
        val validDoc =
            Json.parseToJsonElement(
                """{"version":1,"parts":[$validPart,{"type":"feedback","quote":"Quote","note":[$validPart]}]}""",
            )
        val validBlocks = projectUserMessageBlocks(validDoc)
        val bodyBlock = validBlocks.first()
        val noteBlock = checkNotNull(validBlocks.last().feedback).note.single()
        val expectedRef = HistoryInlineReference.Computer(deviceId, profiles)
        val expectedSummary = "Mac · $mixed · $emoji"
        assertEquals(HistoryBlockKind.Reference, bodyBlock.kind)
        assertEquals(HistoryBlockKind.Reference, noteBlock.kind)
        assertEquals(expectedRef, bodyBlock.inlineReference)
        assertEquals(expectedRef, noteBlock.inlineReference)
        assertEquals(expectedSummary, listOf(bodyBlock).userSummaryText())
        assertEquals(expectedSummary, listOf(noteBlock).userSummaryText())

        val invalidNames =
            listOf(
                """${"a".repeat(80)}\uD83D\uDE80""",
                "",
                """a\u0000b""",
                """${"a".repeat(79)}\uD800""",
            )
        val invalidParts =
            invalidNames.joinToString(",") { name ->
                """{"type":"remote_device","deviceId":"$deviceId","nameSnapshot":"Mac","chromeProfiles":[{"profileId":"$firstId","name":"$name"}]}"""
            }
        val invalidDoc =
            Json.parseToJsonElement(
                """{"version":1,"parts":[$invalidParts,{"type":"feedback","quote":"Quote","note":[$invalidParts]}]}""",
            )
        val invalidBlocks = projectUserMessageBlocks(invalidDoc)
        val invalidNote = checkNotNull(invalidBlocks.last().feedback).note
        val expectedUnsupported = List(invalidNames.size) { HistoryBlockKind.Unsupported }
        assertEquals(expectedUnsupported, invalidBlocks.dropLast(1).map { it.kind })
        assertEquals(expectedUnsupported, invalidNote.map { it.kind })
        assertEquals("", invalidBlocks.dropLast(1).userSummaryText())
        assertEquals("", invalidNote.userSummaryText())
    }

    @Test
    fun everyHistoryPrefixConformsToTheActualWebSemantics() {
        val fixture =
            parseJsonObject(
                checkNotNull(javaClass.getResource("/api-bindings/chat-history-semantics.json"))
                    .readText(),
            )

        val threadId = fixture.str("threadId")
        for (history in fixture.getValue("histories").jsonArray.map { it.jsonObject }) {
            val rows = history.getValue("rows").jsonArray.map { HistoryEvent.decode(it.jsonObject) }
            for (checkpoint in history.getValue("checkpoints").jsonArray.map { it.jsonObject }) {
                val length = checkpoint.getValue("length").jsonPrimitive.int
                val prefix = rows.take(length)
                val byId = prefix.associateBy { it.id }
                val actual = projectEvents(prefix, threadId)
                val expected = checkpoint.getValue("expected").jsonObject
                val label = "${history.str("name")} at prefix $length"
                assertEquals(
                    label,
                    expected.getValue("activeRunId").jsonPrimitive.contentOrNull,
                    actual.activeRunId,
                )
                val events =
                    actual.messages.map { message ->
                        val type = message.status ?: byId.getValue(message.id).type
                        JsonObject(
                            mapOf(
                                "id" to JsonPrimitive(message.id),
                                "type" to JsonPrimitive(type),
                                "queued" to JsonPrimitive(message.queued),
                            ),
                        )
                    }
                assertEquals(label, expected.getValue("events"), JsonArray(events))
                assertEquals(label, expected.str("execution"), actual.execution.name.lowercase())
                assertEquals(
                    label,
                    expected.getValue("workSteps").jsonPrimitive.int,
                    actual.workSteps,
                )
            }
        }
    }
}
