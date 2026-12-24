package ai.okou.android.chat

import ai.okou.android.ActivityFileFixture
import ai.okou.android.CHAT_EVENT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.MentionDeviceId
import ai.okou.android.R
import ai.okou.android.setOkouContent
import ai.okou.android.waitMainIdle
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.onCompletion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-rUS-w400dp-h800dp")
internal class ComposerChromeProfileBoundaryUiTest : ActivityFileFixture() {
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

    private fun isolatedMentions(chromeProfiles: ComposerChromeProfiles): ComposerMentions {
        val emptyDirectory =
            object : ComposerMentionDirectory {
                override fun catalog(destination: MentionDestination) =
                    MutableStateFlow(ComposerMentionCatalog())

                override fun currentCatalog(destination: MentionDestination) =
                    ComposerMentionCatalog()
            }
        return ComposerMentions(
            directory = emptyDirectory,
            loadComputers = null,
            loadArtifacts = null,
            invalidations = emptyFlow(),
            authorized = { true },
            sessionFailure = { throw it },
            chromeProfiles = chromeProfiles,
        )
    }

    private fun computerDraft(
        saved: List<ComputerChromeProfile>,
        secondSaved: List<ComputerChromeProfile>? = null,
    ): EditableComposerDraft {
        val first = ComposerMentionTarget.Computer(MentionDeviceId, "Mac", saved)
        return if (secondSaved == null) {
            EditableComposerDraft(
                text = "@Mac",
                dirty = true,
                mentions = listOf(ComposerInlineMention(0, 4, first)),
            )
        } else {
            val second = ComposerMentionTarget.Computer(MentionDeviceId, "Mac", secondSaved)
            EditableComposerDraft(
                text = "@Mac @Mac",
                dirty = true,
                mentions =
                    listOf(
                        ComposerInlineMention(0, 4, first),
                        ComposerInlineMention(5, 9, second),
                    ),
            )
        }
    }

    @Test
    fun switchOffHidesRowsWithoutDiscoveringAndPreservesPlainComputerMention() {
        val chrome = FakeChromeProfiles(initialEnabled = false)
        val draft = computerDraft(emptyList())
        withDraftComposer(
            compose.activity,
            temporary.root,
            draft = draft,
            mentionSource = isolatedMentions(chrome),
        ) { model ->
            compose.runOnUiThread { model.open(target) }
            compose.setOkouContent {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                    ChatComposerField(model, target)
                }
            }
            waitMainIdle { model.uiState.value.mentions(target).size == 1 }
            assertEquals(0, chrome.ensureCalls)

            tag("chat-options-button").performClick()
            waitExists(hasTestTag("connector-sheet"))
            waitMainIdle { chrome.ensureCalls == 1 }
            text(str(R.string.composer_chrome_profiles)).assertDoesNotExist()
            assertTrue(chrome.observedDevices.isEmpty())
            assertEquals(
                ComposerMentionTarget.Computer(MentionDeviceId, "Mac"),
                model.uiState.value.mentions(target).single().target,
            )
        }
    }

    @Test
    fun editingSecondOccurrencePreservesFirstMissingSavedProfileAndOrder() {
        val missing = ComputerChromeProfile(CHAT_EVENT, "Travel")
        val chrome = FakeChromeProfiles(initialEnabled = true)
        val draft = computerDraft(saved = listOf(work), secondSaved = listOf(missing))
        withDraftComposer(
            compose.activity,
            temporary.root,
            draft = draft,
            mentionSource = isolatedMentions(chrome),
        ) { model ->
            compose.runOnUiThread { model.open(target) }
            compose.setOkouContent {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                    ChatComposerField(model, target)
                }
            }
            waitMainIdle { model.uiState.value.mentions(target).size == 2 }

            tag("chat-options-button").performClick()
            val secondRow = hasText("2 · Mac") and hasClickAction()
            waitExists(secondRow)
            node(secondRow).performScrollTo().performClick()
            waitMainIdle { chrome.activeObservations.size == 1 }

            compose.runOnIdle {
                chrome.activeObservations
                    .single()
                    .value =
                    ComposerChromeProfileRead.Available(
                        profiles = listOf(work, personal),
                        isCurrent = { true },
                    )
            }
            waitExists(hasText("112233"))
            node(hasText("Unavailable", substring = true) and isToggleable()).assertIsOn()
            node(hasText("445566") and isToggleable()).assertIsOff().performClick()
            text(str(R.string.composer_chrome_apply)).performClick()

            waitMainIdle {
                val updated =
                    model.uiState.value.mentions(target).last().target
                        as ComposerMentionTarget.Computer
                updated.chromeProfiles == listOf(missing, personal)
            }
            val mentions =
                model.uiState.value.mentions(target).map {
                    it.target as ComposerMentionTarget.Computer
                }
            assertEquals(listOf(work), mentions.first().chromeProfiles)
            assertEquals(listOf(missing, personal), mentions.last().chromeProfiles)
            assertEquals(listOf(MentionDeviceId), chrome.observedDevices)
            assertEquals(1, chrome.cancelledCount)
        }
    }

    @Test
    fun staleAvailabilityBlocksApplyAndUnavailableRetriesFreshObservation() {
        val chrome = FakeChromeProfiles(initialEnabled = true)
        val stillValid = AtomicBoolean(true)
        withDraftComposer(
            compose.activity,
            temporary.root,
            draft = computerDraft(listOf(work)),
            mentionSource = isolatedMentions(chrome),
        ) { model ->
            compose.runOnUiThread { model.open(target) }
            compose.setOkouContent {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                    ChatComposerField(model, target)
                }
            }
            waitMainIdle { model.uiState.value.mentions(target).size == 1 }

            tag("chat-options-button").performClick()
            val row = hasText(str(R.string.composer_chrome_profiles)) and hasClickAction()
            waitExists(row)
            node(row).performScrollTo().performClick()
            waitMainIdle { chrome.activeObservations.size == 1 }

            compose.runOnIdle {
                chrome.activeObservations[0].value =
                    ComposerChromeProfileRead.Available(
                        profiles = listOf(work, personal),
                        isCurrent = stillValid::get,
                    )
            }
            waitExists(hasText("445566"))
            node(hasText("445566") and isToggleable()).performClick()

            // Grant expiry / authorization loss before recomposition rejects Apply.
            stillValid.set(false)
            text(str(R.string.composer_chrome_apply)).performClick()
            compose.waitForIdle()
            assertEquals(
                listOf(work),
                (model.uiState.value.mentions(target).single().target
                        as ComposerMentionTarget.Computer)
                    .chromeProfiles,
            )

            // Transitioning the active read to Unavailable shows retry without altering the draft.
            compose.runOnIdle {
                chrome.activeObservations[0].value = ComposerChromeProfileRead.Unavailable
            }
            waitExists(hasText(str(R.string.composer_chrome_unavailable)))
            text("Try again").performClick()
            waitMainIdle { chrome.activeObservations.size == 2 }
            assertEquals(1, chrome.cancelledCount)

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
                ComputerChromeProfile(
                    "11111111-1111-4111-8111-${index.toString().padStart(12, '0')}",
                    "Profile $index",
                )
            }
        val extra = ComputerChromeProfile(CHAT_PERSONAL, "Overflow")
        val chrome = FakeChromeProfiles(initialEnabled = true)
        withDraftComposer(
            compose.activity,
            temporary.root,
            draft = computerDraft(saved),
            mentionSource = isolatedMentions(chrome),
        ) { model ->
            compose.runOnUiThread { model.open(target) }
            compose.setOkouContent {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                    ChatComposerField(model, target)
                }
            }
            waitMainIdle { model.uiState.value.mentions(target).size == 1 }

            tag("chat-options-button").performClick()
            val row = hasText(str(R.string.composer_chrome_profiles)) and hasClickAction()
            waitExists(row)
            node(row).performScrollTo().performClick()
            waitMainIdle { chrome.activeObservations.size == 1 }

            compose.runOnIdle {
                chrome.activeObservations[0].value =
                    ComposerChromeProfileRead.Available(
                        profiles = saved + extra,
                        isCurrent = { true },
                    )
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
}
