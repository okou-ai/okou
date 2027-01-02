@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.settings

import ai.okou.android.OkouTheme
import ai.okou.android.errorResponse
import ai.okou.android.toJsonResponse
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Test

internal class LinkAccountSheetTest : SettingsLayoutFixture() {
    private val start = "/api/model-providers/claude-code/device-auth/sessions"

    private fun reply(request: RecordedRequest) =
        when (request.path) {
            start ->
                """{"sessionToken":"fixture","type":"claude-code","status":"pending","scope":"personal","browserUrl":"https://example.org/start","expiresIn":60}"""
                    .toJsonResponse()
            "$start/complete" -> errorResponse("INVALID_CODE", "Rejected", 400)
            "$start/cancel" -> """{"status":"cancelled"}""".toJsonResponse()
            else -> null
        }

    @Test
    fun rejectedClaudeSheetCannotSubmitRestartOrDismissItsReplacement() =
        runSettingsApiTest(::reply) { api ->
            val state = WorkspaceSettingsState(accounts = SettingsRead(emptyList()))
            val access =
                ModelAccountAccess(
                    this,
                    api.service.modelAccountService,
                    { state },
                    { true },
                    { testScheduler.currentTime },
                    { throw it },
                    { fail("No code was accepted") },
                )
            try {
                access.connect(ModelAccountProvider.Claude, null)
                var displayed by mutableStateOf(access.awaitLink(LinkPhase.Waiting))
                compose.setContent { OkouTheme { LinkAccountSheet(displayed, access) } }
                compose.onNode(hasSetTextAction()).performTextInput("first")
                text("Connect").performClick()
                val rejected = access.awaitLink(LinkPhase.InvalidCode)
                compose.runOnIdle { displayed = rejected }
                text("Check the pasted value and try again.").assertExists()
                text("Connect").assertIsEnabled()
                text("Restart sign-in").performClick()
                val fresh = access.awaitLink(LinkPhase.Waiting)

                // Leave the original sheet mounted while the owner advances to the next attempt.
                text("Connect").performClick()
                runCurrent()
                assertSame(fresh, access.prompt.value)
                access.submit(fresh, "second")
                val next = access.awaitLink(LinkPhase.InvalidCode)
                text("Restart sign-in").performClick()
                text("Cancel").performClick()
                assertSame(next, access.prompt.value)

                compose.runOnIdle { displayed = next }
                text("Connect").assertIsNotEnabled()
                text("Cancel").performClick()
                assertNull(access.prompt.value)
            } finally {
                access.dismiss()
            }
        }
}
