package ai.okou.android.chat

import ai.okou.android.api.generated.ChatArchive
import ai.okou.android.api.generated.ChatEvents
import ai.okou.android.api.generated.ChatSnapshot
import ai.okou.android.api.generated.ProjectArchive
import ai.okou.android.api.generated.ProjectEvents
import ai.okou.android.api.generated.ProjectSnapshot
import ai.okou.android.api.generated.SyncFrontierStream

interface ChatMetadataReader {
    suspend fun chatSnapshot(): ChatSnapshot

    suspend fun chatArchive(url: String): ChatArchive

    suspend fun chatEvents(since: Long?): ChatEvents

    suspend fun takeChatThreadsFrontier(): SyncFrontierStream? = null
}

interface ProjectMetadataReader {
    suspend fun projectSnapshot(): ProjectSnapshot

    suspend fun projectArchive(url: String): ProjectArchive

    suspend fun projectEvents(since: Long): ProjectEvents

    suspend fun takeProjectsFrontier(): SyncFrontierStream? = null
}
