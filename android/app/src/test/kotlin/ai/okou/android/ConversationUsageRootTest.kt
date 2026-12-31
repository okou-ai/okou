package ai.okou.android

import ai.okou.android.artifacts.*
import ai.okou.android.chat.*
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import java.util.UUID
import java.util.concurrent.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*
import org.robolectric.shadows.*

@Config(qualifiers = "en-rUS-w412dp-h780dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ConversationUsageRootTest : ArtifactCatalogRootTestFixture() {
    private fun openPersonalChat(waitFor: String? = "148") {
        app.responseGate.countDown()
        awaitAnyMatch(hasText("Personal chat")).performClick()
        if (waitFor != null) awaitText(waitFor)
    }

    private fun terminalEvent(seq: Long, type: String) =
        historyEventWire(HISTORY_LAST_EVENT, seq, type = type, payload = "null")

    private fun setSingleTurnHistory(
        prompt: String,
        terminalType: String = "run.completed",
        promptId: String = "51385000-0000-4000-8000-000000000011",
    ) {
        val promptEvent = promptEventWire(promptId, 1, prompt)
        app.fixture.setChatHistory(promptEvent, terminalEvent(2, terminalType))
    }

    @Test
    fun aStoppedTailWithUsageKeepsThePausedCardAboveReplyActions() {
        ConversationUsageApiFixture(app.fixture)
        setSingleTurnHistory("Stop this run", "run.cancelled")
        openPersonalChat()
        waitMainTag("conversation_reply_header")
        assertStoppedTurnClearance()
    }

    @Test
    @KeyboardInput
    @Config(qualifiers = "en-rUS-w412dp-h840dp")
    fun inlineArtifactLinksInTableAndDuplicateOccurrencesOpenInAppPreviewAndReturnFocus() =
        withQualifiers {
            val fixture = ArtifactApiFixture(app.fixture)
            fixture.install()
            val body =
                """
                /artifacts/artifacts2.md

                [Open summary again](/artifacts/artifacts2.md)

                | Artifact |
                | --- |
                | /artifacts/artifacts2.md |
                | https://pv-demo.okou.app/ |
                """
                    .trimIndent()
            val replyEvent = replyEventWire(UUID(0, 1L).toString(), 1L, body)
            app.fixture.setChatHistory(replyEvent, terminalEvent(2L, "run.completed"))
            app.responseGate.countDown()
            awaitAnyMatch(hasText(fixture.sourceTitle)).performClick()
            awaitText("Open summary again")
            val summaryFirstLine = fixture.summaryBody.lineSequence().first().substringAfter(". ")
            listOf("Open summary again", "/artifacts/artifacts2.md").forEach { label ->
                text(label).performFirstLinkClick()
                awaitText(summaryFirstLine, partial = true)
                val diagnostic = "Expected in-app preview for $label"
                assertNull(diagnostic, shadowOf(compose.activity).nextStartedActivity)
                clickBackAndExpect { awaitText(label) }
                unmergedNode(linkMatcher(label)).assertIsFocused()
            }
            val capabilityUrl = "https://pv-demo.okou.app/"
            text(capabilityUrl).performFirstLinkClick()
            awaitText("pv-demo.okou.app")
            recreate()
            awaitText("pv-demo.okou.app")
            // Simulate losing the in-memory visit that owns the capability URL.
            compose.runOnIdle { ready.chatArtifacts.showArtifactVisit(null) }
            recreate()
            awaitText(capabilityUrl)
            unmergedNode(linkMatcher(capabilityUrl)).assertIsFocused()
        }

    private fun linkMatcher(label: String) =
        SemanticsMatcher.keyIsDefined(SemanticsProperties.LinkTestMarker) and
            hasAnyAncestor(hasText(label))
}
