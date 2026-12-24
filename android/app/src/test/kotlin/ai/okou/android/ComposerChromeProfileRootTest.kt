package ai.okou.android

import ai.okou.android.chat.ChatChanges
import ai.okou.android.chat.ComposerMentionTarget
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.editableContent
import ai.okou.android.remotedevices.ChromeProfile
import androidx.compose.ui.test.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

class ChromeComposerApplication : ComposerRootApplication() {
    internal lateinit var chrome: ChromeMentionFixture

    override fun onCreate() {
        super.onCreate()
        chrome = ChromeMentionFixture(fixture)
        chatService = chrome
        remoteDeviceDirectoryService = fixture.service.remoteDeviceDirectory
    }
}

@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp",
    application = ChromeComposerApplication::class,
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ComposerChromeProfileRootTest : ChatComposerRootTestFixture() {
    private val app
        get() = compose.activity.application as ChromeComposerApplication

    private val chrome
        get() = app.chrome

    private val path = "/api/chat-threads/$CHAT_PERSONAL/draft"
    private val target = ComposerTarget(CHAT_PERSONAL)
    private val computer = ComposerMentionTarget.Computer(MentionDeviceId, "Mac")

    private fun start(saved: List<ChromeProfile>) {
        app.sendGate.countDown()
        val profiles =
            if (saved.isEmpty()) "" else ""","chromeProfiles":${Json.encodeToJsonElement(saved)}"""
        app.fixture.drafts[path] =
            Json.parseToJsonElement(
                    """{"draftUserMessage":{"version":1,"parts":[
               {"type":"text","text":"@Mac","remoteDeviceId":"$MentionDeviceId"$profiles}
            ]},"draftAttachments":null}""",
                )
                .jsonObject
        openPersonalChat()
        awaitConversation {
            editor?.uiState?.value?.mentions(target)?.singleOrNull()?.target ==
                computer.copy(chromeProfiles = saved)
        }
        waitExists(hasTestTag("message_input") and isEnabled())
        assertTrue(chrome.hosts.isEmpty())
    }

    private fun openProfiles() {
        tag("chat-options-button").performClick()
        val action = hasText("Chrome profiles") and hasClickAction()
        waitExists(action)
        assertTrue(chrome.hosts.isEmpty())
        node(action).performScrollTo().performClick()
    }

    @Test
    fun applyingByIdKeepsAnUnavailableSavedProfileAndChangesOnlyTheBinding() {
        val saved = ChromeProfile(CHAT_EVENT, "Travel")
        start(listOf(saved))
        input().assertTextContains("Travel", substring = true)
        openProfiles()
        waitExists(hasText("445566"))
        node(hasText("Unavailable", substring = true) and isToggleable()).assertIsOn()
        node(hasText("112233") and isToggleable()).assertIsOff()
        node(hasText("445566") and isToggleable()).performClick()
        assertEquals(listOf(MentionDeviceId), chrome.hosts)
        text("Apply").performClick()
        val selected = listOf(saved, chrome.second)
        awaitConversation {
            app.fixture.drafts[path]?.editableContent()?.mentions?.singleOrNull()?.target ==
                computer.copy(chromeProfiles = selected)
        }
        input()
            .assertTextContains("Travel", substring = true)
            .assertTextContains("Work", substring = true)
        sendButton().performClick()
        awaitConversation { app.fixture.inputs.isNotEmpty() }
        assertEquals(
            Json.parseToJsonElement(
                """{"version":1,"parts":[{"type":"remote_device","deviceId":"$MentionDeviceId","nameSnapshot":"Mac","chromeProfiles":${Json.encodeToJsonElement(selected)}}]}""",
            ),
            app.fixture.inputs.values.single().getValue("userMessage"),
        )
        assertEquals(listOf(MentionDeviceId), chrome.hosts)
    }

    @Test
    fun disabledSwitchKeepsTheComputerUsableWithoutListingProfiles() {
        chrome.enabled = false
        start(emptyList())
        val source = checkNotNull(checkNotNull(editor).mentionSource?.chrome)
        compose.runOnIdle { source.switches.markDisabled("okouChromeExtension") }
        tag("chat-options-button").performClick()
        waitExists(hasTestTag("connector-sheet"))
        text("Chrome profiles").assertDoesNotExist()
        assertTrue(chrome.hosts.isEmpty())
        assertEquals(computer, checkNotNull(editor).uiState.value.mentions(target).single().target)
    }

    @Test
    fun malformedWelcomeCanBeRetriedWithoutLosingTheSavedProfile() {
        chrome.discover = { throw NoSuchElementException("Missing services") }
        start(listOf(chrome.work))
        openProfiles()
        waitExists(hasText(str(R.string.composer_chrome_unavailable)))
        assertEquals(
            computer.copy(chromeProfiles = listOf(chrome.work)),
            checkNotNull(editor).uiState.value.mentions(target).single().target,
        )
        chrome.discover = { listOf(chrome.work, chrome.second) }
        text("Try again").performClick()
        waitExists(hasText("112233"))
        node(hasText("112233") and isToggleable()).assertIsOn()
        assertTrue(app.fixture.inputs.isEmpty())
    }

    @Test
    fun revocationCancelsTheActiveReadAndRetainsTheSavedChoice() {
        val cancelled = CompletableDeferred<Unit>()
        chrome.discover = {
            try {
                awaitCancellation()
            } finally {
                cancelled.complete(Unit)
            }
        }
        start(listOf(chrome.work))
        openProfiles()
        awaitConversation { chrome.hosts.isNotEmpty() }
        chrome.allowed = false
        (app.realtimeService as TestRealtimeService).invalidate(ChatChanges(remoteDevices = true))
        awaitConversation { cancelled.isCompleted }
        waitExists(hasText("Try again"))
        text("Try again").performClick()
        waitExists(hasText(str(R.string.composer_chrome_unavailable)))
        assertEquals(listOf(MentionDeviceId), chrome.hosts)
        assertEquals(
            computer.copy(chromeProfiles = listOf(chrome.work)),
            checkNotNull(editor).uiState.value.mentions(target).single().target,
        )
        assertTrue(app.fixture.inputs.isEmpty())
    }

    @Test
    fun replacingTheComputerWhileDiscoveryIsPendingRetiresTheOldPicker() {
        val started = CompletableDeferred<Unit>()
        val pending = CompletableDeferred<Unit>()
        chrome.discover = {
            started.complete(Unit)
            pending.await()
            listOf(chrome.work)
        }
        start(emptyList())
        openProfiles()
        try {
            awaitConversation { started.isCompleted }
            val next = computer.copy(deviceId = CHAT_EVENT)
            val model = checkNotNull(editor)
            compose.runOnIdle {
                val content = model.uiState.value.inlineContent(target)
                model.edit(
                    target,
                    content.copy(mentions = listOf(content.mentions.single().copy(target = next))),
                )
            }
            pending.complete(Unit)
            waitExists(hasText(str(R.string.composer_chrome_changed)))
            text("Work").assertDoesNotExist()
            assertEquals(next, model.uiState.value.mentions(target).single().target)
        } finally {
            pending.complete(Unit)
        }
    }
}
