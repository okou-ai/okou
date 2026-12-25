package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.chat.ComposerMentionTarget as MentionTarget
import ai.okou.android.feature.composer.R
import androidx.compose.ui.test.*
import androidx.compose.ui.test.hasText
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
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

    private class FakeChromeProfiles(initialEnabled: Boolean = true) : ComposerChromeProfiles {
        val enabledState = MutableStateFlow(initialEnabled)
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
            val flow =
                MutableStateFlow<ComposerChromeProfileRead>(ComposerChromeProfileRead.Loading)
            activeObservations += flow
            return flow.onCompletion { cancelledCount++ }
        }
    }

    private fun withChromeDraft(
        draft: EditableComposerDraft,
        chrome: FakeChromeProfiles,
        block: (ChatComposerModel) -> Unit,
    ) {
        val mentions =
            ComposerMentions(
                directory = emptyComposerMentionDirectory(),
                loadComputers = null,
                loadArtifacts = null,
                invalidations = emptyFlow(),
                authorized = { true },
                sessionFailure = { throw it },
                chromeProfiles = chrome,
            )
        withDraftComposer(draft, mentionSource = mentions) {
            openComposerField(it, target)
            waitMainIdle { it.uiState.value.mentions(target).size == draft.mentions.size }
            block(it)
        }
    }

    private fun openProfiles(chrome: FakeChromeProfiles, label: String? = null) {
        tag("chat-options-button").performClick()
        val row = hasText(label ?: str(R.string.composer_chrome_profiles)) and hasClickAction()
        waitExists(row)
        node(row).scrollAndClick()
        waitMainIdle { chrome.activeObservations.size == 1 }
    }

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
        val chrome = FakeChromeProfiles(initialEnabled = false)
        val draft = computerDraft(emptyList())
        withChromeDraft(draft, chrome) { model ->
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

    @Test
    fun editingSecondOccurrencePreservesFirstMissingSavedProfileAndOrder() {
        val missing = ComputerChromeProfile(CHAT_EVENT, "Travel")
        val draft = computerDraft(saved = listOf(work), secondSaved = listOf(missing))
        withChromeDraft(draft, chrome) { model ->
            openProfiles(chrome, "2 · Mac")

            compose.runOnIdle {
                chrome.activeObservations.single().value =
                    ComposerChromeProfileRead.Available(listOf(work, personal), { true })
            }
            waitExists(hasText("112233"))
            node(hasText("Unavailable", substring = true) and isToggleable()).assertIsOn()
            node(hasText("445566") and isToggleable()).assertIsOff().performClick()
            text(str(R.string.composer_chrome_apply)).performClick()

            waitMainIdle {
                val updated =
                    model.uiState.value.mentions(target).last().target as MentionTarget.Computer
                updated.chromeProfiles == listOf(missing, personal)
            }
            val mentions =
                model.uiState.value.mentions(target).map { it.target as MentionTarget.Computer }
            assertEquals(listOf(work), mentions.first().chromeProfiles)
            assertEquals(listOf(missing, personal), mentions.last().chromeProfiles)
            assertEquals(listOf(MentionDeviceId), chrome.observedDevices)
            waitMainIdle { chrome.cancelledCount == 1 }
        }
    }

    @Test
    fun staleAvailabilityBlocksApplyAndUnavailableRetriesFreshObservation() {
        val stillValid = AtomicBoolean(true)
        withChromeDraft(computerDraft(listOf(work)), chrome) { model ->
            openProfiles(chrome)

            compose.runOnIdle {
                chrome.activeObservations[0].value =
                    ComposerChromeProfileRead.Available(listOf(work, personal), stillValid::get)
            }
            waitExists(hasText("445566"))
            node(hasText("445566") and isToggleable()).performClick()

            // Grant expiry / authorization loss before recomposition rejects Apply.
            stillValid.set(false)
            text(str(R.string.composer_chrome_apply)).performClick()
            compose.waitForIdle()
            assertEquals(
                listOf(work),
                (model.uiState.value.mentions(target).single().target as MentionTarget.Computer)
                    .chromeProfiles,
            )

            // Transitioning the active read to Unavailable shows retry without altering the draft.
            onIdle { chrome.activeObservations[0].value = ComposerChromeProfileRead.Unavailable }
            waitExists(hasText(str(R.string.composer_chrome_unavailable)))
            text("Try again").performClick()
            waitMainIdle { chrome.activeObservations.size == 2 }
            waitMainIdle { chrome.cancelledCount == 1 }

            // Changing the draft cancels the retry observation and shows the changed notice.
            compose.runOnIdle { model.edit(target, "Plain replacement") }
            waitExists(hasText(str(R.string.composer_chrome_changed)))
            waitMainIdle { chrome.cancelledCount == 2 }
        }
    }

    @Test
    fun thirtyTwoProfileLimitDisablesUnselectedAdditionsWhileAllowingRemoval() {
        val saved =
            List(MaxComputerChromeProfiles) { index ->
                val profileId = "11111111-1111-4111-8111-${index.toString().padStart(12, '0')}"
                ComputerChromeProfile(profileId, "Profile $index")
            }
        val extra = ComputerChromeProfile(CHAT_PERSONAL, "Overflow")
        withChromeDraft(computerDraft(saved), chrome) {
            openProfiles(chrome)

            compose.runOnIdle {
                chrome.activeObservations[0].value =
                    ComposerChromeProfileRead.Available(saved + extra, isCurrent = { true })
            }
            val overflowRow = hasText("Overflow") and isToggleable()
            waitExists(overflowRow)
            node(overflowRow).performScrollTo().assertIsOff().assertIsNotEnabled()
            text(str(R.string.composer_chrome_apply)).assertIsDisplayed().assertIsNotEnabled()

            val firstRow = hasText("Profile 0") and isToggleable()
            node(firstRow).performScrollTo().assertIsOn().performClick()
            node(overflowRow).performScrollTo().assertIsEnabled()
            text(str(R.string.composer_chrome_apply)).assertIsEnabled()
        }
    }

    @Test
    fun mixedCaseSavedProfileIsAvailableDeselectsCleanlyAndPreservesSnapshotsAndSameName() {
        val upperDeviceId = MentionDeviceId.uppercase(Locale.ROOT)
        val missing = ComputerChromeProfile("DDEEFF00-3333-4444-8888-000000000003", "Travel")
        val savedWork = ComputerChromeProfile("AABBCCDD-1111-4444-A888-000000000001", "Work")
        val liveWork = ComputerChromeProfile("aabbccdd-1111-4444-a888-000000000001", "Work live")
        val sameName = ComputerChromeProfile("11223344-5555-4666-8777-000000000004", "Work")
        val sheet = hasAnyAncestor(hasTestTag("connector-sheet"))
        withChromeDraft(
            computerDraft(listOf(missing, savedWork), deviceId = upperDeviceId),
            chrome,
        ) { model ->
            openProfiles(chrome)
            assertEquals(listOf(upperDeviceId), chrome.observedDevices)

            compose.runOnIdle {
                chrome.activeObservations.single().value =
                    ComposerChromeProfileRead.Available(
                        profiles = listOf(liveWork, sameName),
                        isCurrent = { true },
                    )
            }
            waitExists(hasText("112233"))
            compose.onAllNodes(sheet and isToggleable()).assertCountEquals(3)
            compose
                .onAllNodes(sheet and hasText("Unavailable", substring = true) and isToggleable())
                .assertCountEquals(1)
            node(hasText("DDEEFF · Unavailable") and isToggleable()).assertIsOn()
            val savedWorkRow = node(hasText("AABBCC") and isToggleable())
            savedWorkRow.assertIsOn()
            text("Work live").assertDoesNotExist()
            val sameNameRow = node(hasText("112233") and isToggleable())
            sameNameRow.assertIsOff()
            val apply = text(str(R.string.composer_chrome_apply))
            apply.assertIsNotEnabled()

            // Tapping the merged row deselects and reselects without adding a second spelling.
            savedWorkRow.performClick()
            savedWorkRow.assertIsOff()
            apply.assertIsEnabled()
            savedWorkRow.performClick()
            savedWorkRow.assertIsOn()
            apply.assertIsNotEnabled()

            savedWorkRow.performClick()
            sameNameRow.performClick()
            apply.performClick()
            waitMainIdle {
                val updated =
                    model.uiState.value.mentions(target).single().target as MentionTarget.Computer
                updated.chromeProfiles == listOf(missing, sameName)
            }
            val updated =
                model.uiState.value.mentions(target).single().target as MentionTarget.Computer
            assertEquals(upperDeviceId, updated.deviceId)
            assertEquals(listOf(missing, sameName), updated.chromeProfiles)
        }
    }

    @Test
    fun duplicateSavedSpellingsCollapseAndCaseCollidingPrefixesExpandToFullUuid() {
        val upperA = ComputerChromeProfile("AABBCC00-1111-4444-A888-000000000001", "Work")
        val lowerA = ComputerChromeProfile("aabbcc00-1111-4444-a888-000000000001", "Work duplicate")
        val collidingB = ComputerChromeProfile("aabbcc11-2222-4444-B888-000000000002", "Work")
        val sheet = hasAnyAncestor(hasTestTag("connector-sheet"))
        withChromeDraft(computerDraft(listOf(upperA, lowerA)), chrome) { model ->
            openProfiles(chrome)

            compose.runOnIdle {
                chrome.activeObservations.single().value =
                    ComposerChromeProfileRead.Available(
                        profiles = listOf(lowerA, collidingB),
                        isCurrent = { true },
                    )
            }
            waitExists(hasText(collidingB.profileId))
            compose.onAllNodes(sheet and isToggleable()).assertCountEquals(2)
            compose
                .onAllNodes(sheet and hasText("Unavailable", substring = true))
                .assertCountEquals(0)
            node(hasText(upperA.profileId) and isToggleable()).assertIsOn()
            node(hasText(collidingB.profileId) and isToggleable()).assertIsOff()

            text(str(R.string.composer_chrome_apply)).assertIsEnabled().performClick()
            waitMainIdle {
                val updated =
                    model.uiState.value.mentions(target).single().target as MentionTarget.Computer
                updated.chromeProfiles == listOf(upperA)
            }
            val updated =
                model.uiState.value.mentions(target).single().target as MentionTarget.Computer
            assertEquals(listOf(upperA), updated.chromeProfiles)
        }
    }
}
