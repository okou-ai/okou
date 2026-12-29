package ai.okou.android

import ai.okou.android.chat.*
import ai.okou.android.feature.composer.R as ComposerR
import androidx.compose.ui.test.*
import java.util.Locale
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

class ChromeComposerApplication : ComposerRootApplication() {
    internal lateinit var chrome: ChromeMentionFixture

    override fun onCreate() {
        super.onCreate()
        chrome = ChromeMentionFixture(fixture)
        chatService = chrome
        remoteDeviceDirectoryService = fixture.workspace.remoteDeviceDirectory
    }
}

@Config(application = ChromeComposerApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ComposerChromeProfileRootTest : ChatComposerRootTestFixture() {
    private val app
        get() = compose.activity.application as ChromeComposerApplication

    private val chrome
        get() = app.chrome

    private val path = "/api/chat-threads/$CHAT_PERSONAL/draft"
    private val target = ComposerTarget(CHAT_PERSONAL)
    private val computer = ComposerMentionTarget.Computer(MentionDeviceId, "Mac")

    private fun start(saved: List<ComputerChromeProfile>, deviceId: String = MentionDeviceId) {
        app.sendGate.countDown()
        val profiles =
            if (saved.isEmpty()) "" else ""","chromeProfiles":${Json.encodeToJsonElement(saved)}"""
        app.fixture.drafts[path] =
            parseJsonObject(
                """{"draftUserMessage":{"version":1,"parts":[
               {"type":"text","text":"@Mac","remoteDeviceId":"$deviceId"$profiles}
            ]},"draftAttachments":null}""",
            )

        openPersonalChat()
        awaitConversation {
            editor?.uiState?.value?.mentions(target)?.singleOrNull()?.target ==
                computer.copy(deviceId = deviceId, chromeProfiles = saved)
        }
        waitExists(hasTestTag("message_input") and isEnabled())
        assertTrue(chrome.hosts.isEmpty())
    }

    private fun openProfiles() {
        tag("chat-options-button").performClick()
        val action = hasText("Chrome profiles") and hasClickAction()
        waitExists(action)
        assertTrue(chrome.hosts.isEmpty())
        node(action).scrollAndClick()
    }

    @Test
    fun disabledSwitchKeepsTheComputerUsableWithoutListingProfiles() {
        chrome.enabled = false
        start(emptyList())
        tag("chat-options-button").clickAndExpect { waitExists(hasTestTag("connector-sheet")) }
        awaitConversation { chrome.switchReads > 0 }
        text("Chrome profiles").assertDoesNotExist()
        assertTrue(chrome.hosts.isEmpty())
        assertEquals(computer, checkNotNull(editor).uiState.value.mentions(target).single().target)
    }

    @Test
    fun malformedWelcomeCanBeRetriedWithoutLosingTheSavedProfile() {
        chrome.discover = { throw NoSuchElementException("Missing services") }
        start(listOf(chrome.work))
        openProfiles()
        waitExists(hasText(str(ComposerR.string.composer_chrome_unavailable)))
        val expected = computer.copy(chromeProfiles = listOf(chrome.work))
        assertEquals(expected, checkNotNull(editor).uiState.value.mentions(target).single().target)
        chrome.discover = { listOf(chrome.work, chrome.second) }
        text("Try again").clickAndExpect { waitExists(hasText("112233")) }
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
        awaitLabel("Try again").performClick()
        waitExists(hasText(str(ComposerR.string.composer_chrome_unavailable)))
        assertEquals(listOf(MentionDeviceId), chrome.hosts)
        val expected = computer.copy(chromeProfiles = listOf(chrome.work))
        assertEquals(expected, checkNotNull(editor).uiState.value.mentions(target).single().target)
        assertTrue(app.fixture.inputs.isEmpty())
    }

    @Test
    fun mixedCaseDeniedDeviceStaysUnavailableWithoutDiscovery() {
        val upperDeviceId = MentionDeviceId.uppercase(Locale.ROOT)
        chrome.allowed = false

        start(listOf(chrome.work), deviceId = upperDeviceId)
        openProfiles()
        waitExists(hasText(str(ComposerR.string.composer_chrome_unavailable)))
        assertTrue(chrome.hosts.isEmpty())
        val expected = computer.copy(deviceId = upperDeviceId, chromeProfiles = listOf(chrome.work))
        assertEquals(expected, checkNotNull(editor).uiState.value.mentions(target).single().target)
        assertTrue(app.fixture.inputs.isEmpty())
    }
}
