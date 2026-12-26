package ai.okou.android.entry

import ai.okou.android.api.generated.ConfirmedProject
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.testConfirmedChat

internal val homeSurfaceIdentity =
    WorkspaceIdentity("https://api.okou.test", "user-a", "session-a", "org-a")

internal fun homeSurfaceChat(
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

internal fun homeSurfaceProject(id: String, archived: Boolean = false): ConfirmedProject =
    ConfirmedProject(
        id = id,
        name = "Project $id",
        createdAt = "2026-12-01T00:00:00Z",
        updatedAt = "2026-12-01T00:00:00Z",
        archived = archived,
    )
