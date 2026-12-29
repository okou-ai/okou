package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.chat.ComposerMentionTarget as MentionTarget
import ai.okou.android.feature.composer.R
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.*
import androidx.compose.ui.test.hasText
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.flow.Flow
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-rUS-w400dp-h800dp")
internal class ComposerChromeProfileBoundaryUiTest : ActivityFileFixture() {
    private val chrome = FakeChromeProfiles()

    private val target = ComposerTarget()
    private val work = ComputerChromeProfile("11223300-0000-4000-8000-000000000001", "Work")
    private val personal = ComputerChromeProfile("44556600-0000-4000-8000-000000000002", "Personal")

    private fun str(id: Int) = compose.activity.getString(id)

    private fun withChromeDraft(
        draft: EditableComposerDraft,
        block: (ChatComposerModel) -> Unit,
    ) {
        withDraftComposer(draft, mentionSource = chrome.mentions()) {
            openComposerField(it, target)
            if (draft.hasFeedback) waitTag("composer_feedback_blocks")
            else waitMainIdle { it.uiState.value.mentions(target).size == draft.mentions.size }
            block(it)
        }
    }

    private fun openProfiles(label: String? = null) {
        tag("chat-options-button").performClick()
        val row = hasText(label ?: str(R.string.composer_chrome_profiles)) and hasClickAction()
        waitExists(row)
        assertTrue(chrome.observedDevices.isEmpty())
        node(row).scrollAndClick()
        waitMainIdle { chrome.activeObservations.size == 1 }
    }

    private fun showProfiles(
        profiles: List<ComputerChromeProfile>,
        isCurrent: () -> Boolean = { true },
    ) {
        onIdle {
            chrome.activeObservations.single().value =
                ComposerChromeProfileRead.Available(profiles, isCurrent)
        }
    }

    private fun ChatComposerModel.computer() =
        uiState.value.mentions(target).single().target as MentionTarget.Computer

    private fun computerDraft(
        saved: List<ComputerChromeProfile>,
        secondSaved: List<ComputerChromeProfile>? = null,
        deviceId: String = MentionDeviceId,
    ): EditableComposerDraft {
        val first = MentionTarget.Computer(deviceId, "Mac", saved)
        return if (secondSaved == null) {
            val mentions = listOf(ComposerInlineMention(0, 4, first))
            EditableComposerDraft(text = "@Mac", dirty = true, mentions = mentions)
        } else {
            val second = MentionTarget.Computer(deviceId, "Mac", secondSaved)
            EditableComposerDraft(
                text = "@Mac @Mac",
                dirty = true,
                mentions =
                    listOf(ComposerInlineMention(0, 4, first), ComposerInlineMention(5, 9, second)),
            )
        }
    }

    @Test
    fun switchOffHidesRowsWithoutDiscoveringAndPreservesPlainComputerMention() {
        chrome.enabledState.value = false
        val draft = computerDraft(emptyList())
        withChromeDraft(draft) { model ->
            assertEquals(0, chrome.ensureCalls)

            tag("chat-options-button").performClick()
            waitTag("connector-sheet")
            waitMainIdle { chrome.ensureCalls == 1 }
            text(str(R.string.composer_chrome_profiles)).assertDoesNotExist()
            assertTrue(chrome.observedDevices.isEmpty())
            val expected = MentionTarget.Computer(MentionDeviceId, "Mac")
            assertEquals(expected, model.uiState.value.mentions(target).single().target)
        }
    }

    private fun quotedDraft(): EditableComposerDraft {
        val mac = computerDraft(listOf(work))
        return EditableComposerDraft(
            dirty = true,
            textGaps =
                listOf(ComposerTextGap("body", mac.text, mac.mentions), ComposerTextGap("end")),
            feedbackBlocks = listOf(ComposerFeedbackBlock("q", "Excerpt", mac.text, mac.mentions)),
        )
    }

    private fun editOtherBlock(fromBody: Boolean) {
        val original = quotedDraft()
        withChromeDraft(original) { model ->
            val body = tag("composer_gap_body")
            val note = tag("composer_quote_note_q")
            (if (fromBody) body else note).performClick().assertIsFocused()
            openProfiles(if (fromBody) "2 · Mac" else "1 · Mac")
            showProfiles(listOf(work, personal))
            waitExists(hasText("445566"))
            node(hasText("112233") and isToggleable()).assertIsOn()
            node(hasText("445566") and isToggleable()).assertIsOff().performClick()
            text(str(R.string.composer_chrome_apply)).performClick()

            waitGone(hasTestTag("connector-sheet"))
            (if (fromBody) note else body).assertIsFocused()
            val updated = checkNotNull(model.uiState.value.draft(target))
            val changed = computerDraft(listOf(work, personal)).mentions
            val expectedBody = if (fromBody) original.textGaps.first().mentions else changed
            val expectedNote =
                if (fromBody) changed else original.feedbackBlocks.single().noteMentions
            assertEquals(
                original.textGaps.first().copy(mentions = expectedBody),
                updated.textGaps.first(),
            )
            assertEquals(
                original.feedbackBlocks.single().copy(noteMentions = expectedNote),
                updated.feedbackBlocks.single(),
            )
        }
    }

    @Test fun applyingFromBodyEditsAndFocusesOnlyTheNote() = editOtherBlock(fromBody = true)

    @Test fun applyingFromNoteEditsAndFocusesOnlyTheBody() = editOtherBlock(fromBody = false)

    @Test
    fun backReturnsToTheExactRowForIdenticalSpans() = compose.withKeyboardInput {
        withChromeDraft(quotedDraft()) {
            tag("chat-options-button").performClick()
            val first = hasText("1 · Mac") and hasClickAction()
            waitExists(first)
            node(first)
                .performScrollTo()
                .focus(assertSuccess = false)
                .assertIsFocused()
                .press(Key.Enter)
            waitMainIdle { chrome.observedDevices.isNotEmpty() }
            pressDialogBack()
            waitExists(first and isFocused())
            node(hasText("2 · Mac") and hasClickAction()).assertIsNotFocused()
        }
    }

    @Test
    fun reopenedDraftRejectsRemovalOfTheLastQuoteDuringDiscovery() {
        withChromeDraft(quotedDraft()) { model ->
            tag("composer_gap_body").assertIsNotFocused()
            tag("composer_quote_note_q").assertIsNotFocused()
            openProfiles("2 · Mac")
            onIdle { model.removeFeedback(target, "q") }
            waitExists(hasText(str(R.string.composer_chrome_changed)))
            waitMainIdle { chrome.cancelledCount == 1 }
            text("Try again").assertDoesNotExist()
            assertEquals(listOf(work), model.computer().chromeProfiles)
        }
    }

    @Test
    fun replacingANonFocusedBindingAtTheSameOffsetInvalidatesApply() {
        withChromeDraft(quotedDraft()) { model ->
            tag("composer_quote_note_q").performClick()
            openProfiles("1 · Mac")
            showProfiles(listOf(work, personal))
            waitExists(hasText("445566"))
            node(hasText("445566") and isToggleable()).performClick()
            text(str(R.string.composer_chrome_apply)).assertIsEnabled()

            val replacement = computerDraft(listOf(personal)).inlineContent
            onIdle { model.edit(target, replacement, "body") }
            waitExists(hasText(str(R.string.composer_chrome_changed)))
            text(str(R.string.composer_chrome_apply)).assertDoesNotExist()
            text("Try again").assertDoesNotExist()
            val draft = checkNotNull(model.uiState.value.draft(target))
            assertEquals(replacement, draft.textGaps.first().inlineContent)
            assertEquals(quotedDraft().feedbackBlocks, draft.feedbackBlocks)
        }
    }
}

internal class FakeChromeProfiles : ComposerChromeProfiles {
    val enabledState = MutableStateFlow(true)
    var ensureCalls = 0
    val observedDevices = mutableListOf<String>()
    val activeObservations = mutableListOf<MutableStateFlow<ComposerChromeProfileRead>>()
    var cancelledCount = 0

    override val enabled: Flow<Boolean> = enabledState

    override fun isEnabledNow(): Boolean = enabledState.value

    override suspend fun ensureEnabled() {
        ensureCalls++
    }

    override fun observeProfiles(
        deviceId: String,
        isRequestCurrent: () -> Boolean,
    ): Flow<ComposerChromeProfileRead> {
        observedDevices += deviceId
        val flow = MutableStateFlow<ComposerChromeProfileRead>(ComposerChromeProfileRead.Loading)
        activeObservations += flow
        return flow.onCompletion { cancelledCount++ }
    }

    fun mentions() =
        ComposerMentions(
            directory = emptyComposerMentionDirectory(),
            loadComputers = null,
            invalidations = emptyFlow(),
            authorized = { true },
            sessionFailure = { throw it },
            chromeProfiles = this,
        )
}
