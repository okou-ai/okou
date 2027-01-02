package ai.okou.android.auth

import ai.okou.android.artifacts.ArtifactCatalogChanges
import ai.okou.android.chat.ChatChanges
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch

internal class WorkspaceArtifactChanges : ViewModel() {
    private val shares = MutableSharedFlow<ChatChanges>()

    fun shareCreated(threadId: String) {
        viewModelScope.launch {
            shares.emit(ChatChanges(artifactThreads = setOf(threadId), artifactDirectory = true))
        }
    }

    fun forDirectory(remote: Flow<ChatChanges>): Flow<Unit> =
        merge(remote, shares).mapNotNull { if (it.resync || it.artifactDirectory) Unit else null }

    fun forChatCatalog(remote: Flow<ChatChanges>): Flow<ArtifactCatalogChanges> =
        merge(
            remote.filter {
                it.resync ||
                    it.list ||
                    it.messageThreads.isNotEmpty() ||
                    it.artifactThreads.isNotEmpty() ||
                    it.workflowThreads.isNotEmpty()
            },
            shares,
        )
}
