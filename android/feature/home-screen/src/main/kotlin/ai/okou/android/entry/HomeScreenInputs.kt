package ai.okou.android.entry

import ai.okou.android.api.generated.IndicatorsThreadsValue
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ConfirmedProject
import ai.okou.android.chat.OrderedDraftMarker
import kotlinx.coroutines.flow.Flow

sealed interface HomeScreenSource {
    data object Hold : HomeScreenSource

    data object Clear : HomeScreenSource

    data class Active(
        val identity: WorkspaceIdentity,
        val inputs: HomeScreenInputs? = null,
    ) : HomeScreenSource
}

/** Equal bindings keep the same subscription. An opening workspace supplies only its identity. */
interface HomeScreenInputs {
    fun confirmedChats(): Flow<HomeScreenChatSnapshot>

    fun draftFlags(): Flow<HomeScreenDraftFlags>
}

data class HomeScreenChatInput(
    val threads: List<ConfirmedChat>,
    val projects: List<ConfirmedProject>,
    val indicators: Map<String, IndicatorsThreadsValue>,
    val unreadChatIds: Set<String>,
)

data class HomeScreenConfirmation(
    val confirmedAt: Long,
    val draftListReadOrder: Long,
    val confirmationRevision: Long,
)

data class HomeScreenChatSnapshot(
    val input: HomeScreenChatInput,
    val confirmation: HomeScreenConfirmation,
)

data class HomeScreenDraftFlags(
    val saved: Map<String, OrderedDraftMarker>,
    val overrides: Map<String, Boolean>,
)
