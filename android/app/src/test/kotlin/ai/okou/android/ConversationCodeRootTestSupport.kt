package ai.okou.android

import ai.okou.android.chat.*
import androidx.compose.ui.test.*
import java.time.Instant
import org.junit.Assert.assertEquals

internal const val CODE_REPLY_ID = "51385000-0000-4000-8000-000000000002"

internal fun codeLines(range: IntRange = 1..16) =
    range.joinToString(separator = "\n", postfix = "\n") { "val item$it = $it" }

internal fun codePrompt() =
    promptEventWire(
        "51385000-0000-4000-8000-000000000001",
        1,
        "Show the release code.",
        createdAt = Instant.now().toString(),
    )

internal fun settledCodeReply(markdown: String) =
    listOf(
        codePrompt(),
        replyEventWire(CODE_REPLY_ID, 2, markdown),
        completedEventWire("51385000-0000-4000-8000-000000000003", 3),
    )

internal fun ArtifactCatalogRootTestFixture.startCodeChat(events: List<String>) {
    app.fixture.setHistoryEvents(CHAT_PERSONAL, events)
    app.responseGate.countDown()
    clickAfter("Personal chat")
}

internal fun ArtifactCatalogRootTestFixture.assertCodeClipboard(expected: String) {
    val actual = onIdle {
        compose.activity.clipboardManager().primaryClip?.getItemAt(0)?.text?.toString()
    }
    assertEquals(expected, actual)
}

internal fun ArtifactCatalogRootTestFixture.openFullCode() {
    text("View full code").clickAndExpect { awaitText("Full code") }
}
