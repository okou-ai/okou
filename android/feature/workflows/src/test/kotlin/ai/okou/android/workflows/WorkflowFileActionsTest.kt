package ai.okou.android.workflows

import ai.okou.android.share.rejectedPickerUris
import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class WorkflowFileActionsTest {
    @Test
    fun rejectsPrivateDocumentsBeforeReadingAndImportsExternalText() {
        val context = RuntimeEnvironment.getApplication()
        for (uri in rejectedPickerUris(context)) {
            assertThrows(IllegalArgumentException::class.java) {
                readWorkflowDocument(context, uri)
            }
        }
        val external = Uri.parse("content://com.external.documents/notes")
        shadowOf(context.contentResolver).registerInputStream(external, "Notes".byteInputStream())
        assertEquals(WorkflowEdit.File("", "Notes"), readWorkflowDocument(context, external))
    }
}
