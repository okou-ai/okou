package ai.okou.android.chat

import ai.okou.android.*
import kotlinx.serialization.json.*
import org.junit.Assert.assertEquals
import org.junit.Test

class HistoryProjectionContractTest {
    private val id = "12345678-1234-4234-8234-123456789abc"

    @Test
    fun plainComputerReferenceDecodesWithoutChromeProfilesAndFormatsPlainLabel() {
        val jsonText =
            """{"version":1,"parts":[{"type":"remote_device","deviceId":"$id","nameSnapshot":"Mac"}]}"""
        val blocks = projectUserMessageBlocks(Json.parseToJsonElement(jsonText))
        assertEquals(
            listOf(HistoryInlineReference.Computer(id, emptyList())),
            blocks.map { it.inlineReference },
        )
        assertEquals("Mac", blocks.userSummaryText())
    }
}
