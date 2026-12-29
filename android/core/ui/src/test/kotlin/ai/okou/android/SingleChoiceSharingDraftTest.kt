package ai.okou.android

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
}
