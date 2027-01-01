package ai.okou.android

import ai.okou.android.chat.*
import ai.okou.android.feature.chatlist.R as ChatListR
import androidx.compose.ui.test.*
import java.util.concurrent.CountDownLatch
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

class MentionRootApplication : ComposerRootApplication() {
    override fun onCreate() {
        super.onCreate()
        remoteDeviceDirectoryService = fixture.workspace.remoteDeviceDirectory
        fixture.chats.interceptCommandPath(MentionDevicesPath, "GET") { mentionDevices("Weekly") }
        fixture.chats.interceptCommandPath("/api/artifacts/sync", "GET") {
            """{"userId":"user-a","orgId":"org-a","reset":true,"throughSeq":1,"more":false,"favorites":{"reset":true,"more":false,"throughSeq":0,"upserts":[],"deletes":[]},
              "deletes":[],"upserts":[{"threadId":"$CHAT_PERSONAL","artifact":{
              "id":"$MentionArtifactId","title":"Research report","kind":"file",
              "createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","thumbnail":null}}]}"""
                .toJsonResponse()
        }
    }
}

@Config(application = MentionRootApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ComposerResourceMentionRootTest : ChatComposerRootTestFixture() {
    private val app
        get() = compose.activity.application as MentionRootApplication

    private val fixture
        get() = app.fixture

    private val newChat = ComposerTarget()

    private fun open(
        existingChat: Boolean = false,
        feedback: Boolean = false,
    ): SemanticsNodeInteraction {
        app.contextGate.countDown()
        app.sendGate.signalAndAwait { waitExists(hasText("Research")) }
        if (existingChat) {
            text("Research").clickAndExpect { waitTag("chat_$CHAT_IN_PROJECT") }
            tag("chat_$CHAT_IN_PROJECT").performClick()
        } else text(str(ChatListR.string.chat_new_message)).performClick()
        captureOwners()
        awaitConversation { editor?.uiState?.value?.journal != null }
        if (!existingChat) destination(CHAT_PROJECT)
        if (!feedback) waitExists(hasTestTag("message_input") and isEnabled())
        return input()
    }

    private fun destination(id: String?) {
        onIdle { checkNotNull(editor).selectDestination(newChat, DraftSendDestination(id)) }
    }

    private fun sentParts(): List<JsonObject> {
        awaitConversation { fixture.inputs.isNotEmpty() }
        return fixture.inputs.values
            .single()
            .getValue("userMessage")
            .jsonObject
            .getValue("parts")
            .jsonArray
            .map { it.jsonObject }
    }

    @Test
    fun directoryRevocationDropsTheTargetWithoutLosingOtherChoicesOrFocus() {
        fixture.chats.interceptCommandPath(MentionDevicesPath, "GET") { mentionDevices("Research") }
        val input = open()
        input.performClick().performTextInput("@rese")
        val device = hasContentDescription("Research, Computer")
        val report = hasContentDescription("Research report, Artifact · Personal chat")
        waitExists(device)
        waitExists(report)
        node(hasContentDescription("Research, Project")).assertDoesNotExist()
        fixture.chats.interceptCommandPath(MentionDevicesPath, "GET") {
            """{"error":{"code":"FORBIDDEN","message":"No access"}}""".toJsonResponse(403)
        }
        (app.realtimeService as TestRealtimeService).invalidate(ChatChanges(remoteDevices = true))
        waitExists(hasText("Some references are unavailable"))
        node(device).assertDoesNotExist()
        input.assertIsFocused().assertTextContains("@rese")
        node(report).performClick()
        input.assertIsFocused().assertRawDraft("Research report ")
        sendButton().performClick()
        val reference = sentParts().first()
        assertEquals("artifact", reference.str("type"))
        assertEquals(MentionArtifactId, reference.str("artifactId"))
    }

    @Test
    fun resyncReplacesTheActiveComputerSuggestionAndRejectsItsOldTap() {
        val input = open()
        val session = onIdle { compose.activity.sessionModel() }
        awaitConversation { session.uiState.value.ready != null }
        val computers = checkNotNull(session.uiState.value.ready?.computers)
        onIdle { computers.setOpen(open = true, catalogOpen = false, folderPickerOnly = true) }
        awaitConversation { computers.uiState.value.directoryConfirmedAt != null }
        onIdle { computers.setOpen(false) }

        input.performClick().performTextInput("@wee")
        val previous = hasContentDescription("Weekly, Computer")
        val oldTap = awaitMatch(previous).clickAction()
        val response = LatchGate()
        fixture.chats.interceptCommandPath(MentionDevicesPath, "GET") {
            response.hold()
            mentionDevices("Weekly Mac", id = CHAT_PERSONAL)
        }
        releaseLatches(response.release) {
            // Deliver the tap after invalidation but before the next frame detaches the row.
            compose.runWithManualClock {
                (app.realtimeService as TestRealtimeService).invalidate(ChatChanges(resync = true))
                awaitConversation { response.started.count == 0L }
                onIdle { assertTrue(oldTap()) }
            }
            waitGone(previous)
            input.assertRawDraft("@wee")

            response.release.signalAndAwait { waitDesc("Weekly Mac, Computer") }
            node(previous).assertDoesNotExist()
            desc("Weekly Mac, Computer").performClick()
            awaitConversation {
                editor?.uiState?.value?.mentions(newChat)?.singleOrNull()?.target ==
                    ComposerMentionTarget.Computer(CHAT_PERSONAL, "Weekly Mac")
            }
        }
    }

    @Test
    fun aLateDirectoryResponseCannotSupplyAnotherWorkspace() {
        val response = LatchGate()
        val finished = CountDownLatch(1)
        fixture.chats.interceptCommandPath(MentionDevicesPath, "GET") {
            response.hold()
            finished.countDown()
            mentionDevices("Weekly A")
        }
        releaseLatches(response.release) {
            open().performClick().performTextInput("@wee")
            awaitConversation { response.started.count == 0L }
            fixture.chats.interceptCommandPath(MentionDevicesPath, "GET") {
                mentionDevices("Weekly B", id = CHAT_PERSONAL, orgId = "org-b")
            }
            val session = onIdle { compose.activity.sessionModel() }
            (app.authentication as TestAuthentication).state.value =
                testAuthenticationState(workspace = "org-b")
            awaitConversation { session.uiState.value.ready?.identity?.workspaceId == "org-b" }
            waitExists(hasText(str(ChatListR.string.chat_new_message)))
            text(str(ChatListR.string.chat_new_message)).performClick()
            captureOwners()
            waitExists(hasTestTag("message_input") and isEnabled())
            input().performClick().performTextReplacement("@wee")
            val current = hasContentDescription("Weekly B, Computer")
            waitExists(current)
            response.release.signalAndAwait { awaitConversation { finished.count == 0L } }
            desc("Weekly A, Computer").assertDoesNotExist()
            node(current).performClick()
            awaitConversation {
                editor?.uiState?.value?.mentions(newChat)?.singleOrNull()?.target ==
                    ComposerMentionTarget.Computer(CHAT_PERSONAL, "Weekly B")
            }
        }
    }
}
