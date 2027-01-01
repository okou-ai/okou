package ai.okou.android.entry

import ai.okou.android.api.generated.IndicatorsThreadsValue
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ConfirmedProject
import ai.okou.android.testConfirmedChat
import ai.okou.android.widget.MAX_WIDGET_CHATS

val homeSurfaceIdentity = WorkspaceIdentity("https://api.okou.test", "user-a", "session-a", "org-a")

fun homeSurfaceChat(
    id: String,
    time: String,
    title: String? = id,
    pinnedAt: String? = null,
    projectId: String? = null,
    archived: Boolean = false,
    muted: Boolean = false,
    hidden: Boolean? = false,
) =
    testConfirmedChat(
        id,
        title,
        projectId,
        sortAt = "2026-12-17T${time}Z",
        pinnedAt = pinnedAt,
        archived = archived,
        muted = muted,
        hidden = hidden,
    )

fun homeSurfaceProject(id: String, archived: Boolean = false): ConfirmedProject =
    ConfirmedProject(
        id = id,
        name = "Project $id",
        createdAt = "2026-12-01T00:00:00Z",
        updatedAt = "2026-12-01T00:00:00Z",
        archived = archived,
    )

fun homeSurfaceProjection(
    threads: List<ConfirmedChat>,
    projects: List<ConfirmedProject> = emptyList(),
    indicators: Map<String, IndicatorsThreadsValue> = emptyMap(),
) =
    projectPriorityChats(
        threads = threads,
        projects = projects,
        indicators = indicators,
        unreadChatIds = indicators.filterValues { it == IndicatorsThreadsValue.UNREAD }.keys,
        limit = MAX_WIDGET_CHATS,
    )
