package ai.okou.android

import androidx.compose.runtime.mutableStateOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

private enum class TestSharingMode {
    Private,
    Viewer,
    Editor,
}

@Config(sdk = [35])
class SingleChoiceSharingDraftTest : CoreUiContentFixture() {
    @Test
    fun cleanReturnAndMatchingConfirmationFollowServerWhileDifferentDraftStays() {
        val draft = SingleChoiceSharingDraft(TestSharingMode.Private)

        // Sequence 1: Viewer -> select Private -> select Viewer -> receive Editor.
        draft.select(TestSharingMode.Private, TestSharingMode.Viewer)
        assertEquals(
            SingleChoiceSharingForm(
                selected = TestSharingMode.Private,
                changed = true,
                revoking = true,
                canSave = true,
            ),
            draft.form(TestSharingMode.Viewer, canSubmit = true),
        )
        draft.select(TestSharingMode.Viewer, TestSharingMode.Viewer)
        assertNull(draft.draft)
        draft.reconcile(TestSharingMode.Editor)
        assertEquals(
            SingleChoiceSharingForm(
                selected = TestSharingMode.Editor,
                changed = false,
                revoking = false,
                canSave = false,
            ),
            draft.form(TestSharingMode.Editor, canSubmit = true),
        )

        // Sequence 2: Viewer -> select Private -> receive Private -> receive Editor.
        draft.select(TestSharingMode.Private, TestSharingMode.Viewer)
        assertEquals(TestSharingMode.Private, draft.draft)
        draft.reconcile(TestSharingMode.Private)
        assertNull(draft.draft)
        assertEquals(
            SingleChoiceSharingForm(
                selected = TestSharingMode.Private,
                changed = false,
                revoking = false,
                canSave = false,
            ),
            draft.form(TestSharingMode.Private, canSubmit = true),
        )
        draft.reconcile(TestSharingMode.Editor)
        assertEquals(
            SingleChoiceSharingForm(
                selected = TestSharingMode.Editor,
                changed = false,
                revoking = false,
                canSave = false,
            ),
            draft.form(TestSharingMode.Editor, canSubmit = true),
        )

        // Sequence 3: Viewer -> select Private -> receive Editor directly.
        draft.select(TestSharingMode.Private, TestSharingMode.Viewer)
        draft.reconcile(TestSharingMode.Editor)
        assertEquals(TestSharingMode.Private, draft.draft)
        assertEquals(
            SingleChoiceSharingForm(
                selected = TestSharingMode.Private,
                changed = true,
                revoking = true,
                canSave = true,
            ),
            draft.form(TestSharingMode.Editor, canSubmit = true),
        )
        assertFalse(draft.form(TestSharingMode.Editor, canSubmit = false).canSave)
    }

    @Test
    fun nullConfirmationRetainsDraftDisablesEditingAndPreventsStaleSelection() {
        val draft = SingleChoiceSharingDraft(TestSharingMode.Private)

        assertEquals(
            SingleChoiceSharingForm<TestSharingMode>(
                selected = null,
                changed = false,
                revoking = false,
                canSave = false,
            ),
            draft.form(confirmed = null, canSubmit = true),
        )
        draft.select(TestSharingMode.Private, confirmed = null)
        assertNull(draft.draft)

        draft.select(TestSharingMode.Private, TestSharingMode.Viewer)
        draft.reconcile(confirmed = null)
        assertEquals(TestSharingMode.Private, draft.draft)
        assertEquals(
            SingleChoiceSharingForm(
                selected = TestSharingMode.Private,
                changed = false,
                revoking = true,
                canSave = false,
            ),
            draft.form(confirmed = null, canSubmit = true),
        )

        draft.reconcile(TestSharingMode.Editor)
        assertTrue(draft.form(TestSharingMode.Editor, canSubmit = true).canSave)

        draft.reconcile(TestSharingMode.Private)
        assertNull(draft.draft)
        assertFalse(draft.form(TestSharingMode.Private, canSubmit = true).canSave)
    }

    @Test
    fun rememberedDraftReconcilesSynchronouslyOnCommitAndResetsOnKeyChange() {
        val key = mutableStateOf("first")
        val confirmed = mutableStateOf<TestSharingMode?>(TestSharingMode.Viewer)
        var latestDraft: SingleChoiceSharingDraft<TestSharingMode>? = null
        var latestForm: SingleChoiceSharingForm<TestSharingMode>? = null
        compose.setOkouContent {
            val state =
                rememberSingleChoiceSharingDraft(
                    key = key.value,
                    privateChoice = TestSharingMode.Private,
                    confirmed = confirmed.value,
                )
            latestDraft = state
            latestForm =
                state.form(confirmed = confirmed.value, canSubmit = confirmed.value != null)
        }

        compose.updateAndSettle {
            checkNotNull(latestDraft).select(TestSharingMode.Private, confirmed.value)
        }
        assertEquals(
            SingleChoiceSharingForm(
                selected = TestSharingMode.Private,
                changed = true,
                revoking = true,
                canSave = true,
            ),
            latestForm,
        )

        // Matching remote confirmation clears the draft on commit so the next update follows it.
        compose.updateAndSettle { confirmed.value = TestSharingMode.Private }
        assertNull(checkNotNull(latestDraft).draft)
        assertEquals(
            SingleChoiceSharingForm(
                selected = TestSharingMode.Private,
                changed = false,
                revoking = false,
                canSave = false,
            ),
            latestForm,
        )

        compose.updateAndSettle { confirmed.value = TestSharingMode.Editor }
        assertEquals(
            SingleChoiceSharingForm(
                selected = TestSharingMode.Editor,
                changed = false,
                revoking = false,
                canSave = false,
            ),
            latestForm,
        )

        // A genuinely different choice survives readback until the key changes.
        compose.updateAndSettle {
            checkNotNull(latestDraft).select(TestSharingMode.Private, confirmed.value)
        }
        compose.updateAndSettle { confirmed.value = TestSharingMode.Viewer }
        assertEquals(TestSharingMode.Private, checkNotNull(latestForm).selected)
        assertTrue(checkNotNull(latestForm).revoking)
        assertTrue(checkNotNull(latestForm).canSave)

        compose.updateAndSettle { key.value = "second" }
        assertNull(checkNotNull(latestDraft).draft)
        assertEquals(TestSharingMode.Viewer, checkNotNull(latestForm).selected)
        assertFalse(checkNotNull(latestForm).canSave)
    }
}
