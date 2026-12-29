package ai.okou.android

import ai.okou.android.artifacts.*
import ai.okou.android.chat.*
import ai.okou.android.connectors.*
import ai.okou.android.remotedevices.*
import ai.okou.android.state.*
import ai.okou.android.state.WorkspaceTarget as Target
import org.junit.Assert.*
import org.junit.Test

internal class WorkspaceBackStackTransitionsTest {
    @Test
    fun resolveDraftTargetActiveComposerKeyAndProvisionalChatDestination() {
        fun draft(
            expected: ComposerTarget?,
            dest: Target,
            wide: Boolean = true,
            hasComposer: Boolean = true,
        ) = assertEquals(expected, resolveDraftTarget(dest, wide, hasComposer))
        draft(ComposerTarget(projectId = "proj-1"), Target.NewChat("proj-1"), wide = false)
        draft(ComposerTarget(), Target.List)
        draft(null, Target.List, hasComposer = false)
        draft(null, Target.List, wide = false)
        draft(null, Target.Chat("c1"))
        assertEquals("thread:c1", resolveActiveComposerKey(Target.Chat("c1"), null))
        assertEquals(
            ComposerTarget(projectId = "p1").key,
            resolveActiveComposerKey(Target.NewChat("p1"), ComposerTarget(projectId = "p1")),
        )
        fun prov(expected: Target, pending: String?, hasPending: Boolean, key: String?) =
            assertEquals(
                expected,
                resolveProvisionalChatDestination("t1", pending, hasPending, key),
            )
        prov(Target.NewChat("p-pending"), "p-pending", true, "new:p2")
        prov(Target.NewChat(null), null, false, "new:")
        prov(Target.NewChat("p2"), null, false, "new:p2")
        prov(Target.Chat("t1"), null, false, null)
    }

    @Test
    fun computerSearchCatalogReportsLoadingFailedAndAccessLost() {
        val actual = RemoteDeviceDirectoryUiState(directoryRefreshing = true).searchCatalog("mac")
        assertEquals(SearchRead.Loading, actual)
        val actualValue =
            RemoteDeviceDirectoryUiState(directoryFailure = RemoteDeviceReadFailure.Transient)
                .searchCatalog("mac")
        assertEquals(SearchRead.Failed, actualValue)
        val observed =
            RemoteDeviceDirectoryUiState(directoryFailure = RemoteDeviceReadFailure.Unavailable)
                .searchCatalog("mac")
        assertEquals(SearchRead.AccessLost, observed)
    }
}
