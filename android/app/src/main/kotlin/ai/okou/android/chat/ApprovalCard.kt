package ai.okou.android.chat

import ai.okou.android.R
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.ApiTransport
import ai.okou.android.api.OkouJson
import ai.okou.android.api.generated.CanonicalApi
import ai.okou.android.api.generated.ChatActionDecision
import ai.okou.android.api.generated.ChatActionDecisionVariant1
import ai.okou.android.api.generated.ChatActionDecisionVariant1Choice
import ai.okou.android.api.generated.ChatActionDecisionVariant1Duration
import ai.okou.android.api.generated.ChatActionDecisionVariant2
import ai.okou.android.api.generated.ChatActionDecisionVariant2Choice
import ai.okou.android.api.generated.ChatActionView
import ai.okou.android.api.generated.ChatActionViewStatus
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement

class ApprovalService(private val transport: ApiTransport, private val verify: suspend () -> Unit) {
    private val api = transport.createService<CanonicalApi>()

    internal suspend fun read(id: String): ChatActionView =
        transport.read(api) { getChatAction(it, id) }

    internal suspend fun decide(
        view: ChatActionView,
        allow: Boolean,
        duration: String?,
    ): ChatActionView {
        val decision: ChatActionDecision =
            if (allow) {
                if (
                    view.request.actionType in
                        setOf("remote.access", "connector.account", "connector.permission")
                )
                    verify()
                ChatActionDecisionVariant1(
                    ChatActionDecisionVariant1Choice.APPROVE,
                    duration?.let {
                        OkouJson.decodeFromJsonElement<ChatActionDecisionVariant1Duration>(
                            JsonPrimitive(it),
                        )
                    },
                    reviewedPolicy =
                        if (view.request.actionType == "remote.access")
                            view.dialog.actions
                                .find { it.id == "approve" }
                                ?.durations
                                ?.joinToString(",")
                        else null,
                )
            } else ChatActionDecisionVariant2(ChatActionDecisionVariant2Choice.DENY)
        return OkouJson.decodeFromJsonElement(
            transport.write(api) { decideChatAction(it, view.actionId, decision) },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ApprovalCard(
    action: ExternalConversationActionBlock.Approval,
    service: ApprovalService,
    modifier: Modifier,
) {
    val scope = rememberCoroutineScope()
    val browser = LocalUriHandler.current
    var current by remember(service, action) { mutableStateOf<ChatActionView?>(null) }
    var error by remember(service, action) { mutableStateOf<Int?>(null) }
    var busy by remember(service, action) { mutableStateOf(false) }
    var open by remember(service, action) { mutableStateOf(false) }
    var selected by remember(service, action) { mutableStateOf<String?>(null) }
    fun update(next: ChatActionView) {
        check(
            next.actionId == action.id &&
                (action.threadId == null ||
                    next.threadId == null ||
                    next.threadId == action.threadId),
        )
        current = next
        selected = null
    }
    suspend fun refresh() {
        try {
            update(service.read(action.id))
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            current = null
            error = R.string.chat_approval_unavailable
        }
    }
    LaunchedEffect(action, service) { refresh() }
    val view = current
    val status =
        when (view?.status) {
            ChatActionViewStatus.APPROVED ->
                if (view.continued) R.string.chat_approval_queued
                else R.string.chat_approval_approved
            ChatActionViewStatus.DENIED -> R.string.chat_approval_denied
            ChatActionViewStatus.COMPLETED -> R.string.chat_approval_completed
            ChatActionViewStatus.CANCELLED -> R.string.chat_approval_cancelled
            ChatActionViewStatus.EXPIRED -> R.string.chat_approval_expired
            ChatActionViewStatus.PENDING -> null
            null -> R.string.chat_approval_loading
        }
    val description =
        (error ?: status)?.let { stringResource(it) } ?: view?.dialog?.description.orEmpty()
    Card(modifier = modifier.fillMaxWidth().clickable { open = true }) {
        Column(Modifier.padding(16.dp)) {
            Text(
                view?.dialog?.title ?: stringResource(R.string.chat_approval_title),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.titleMedium,
            )
            Text(description, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
    if (!open) return
    ModalBottomSheet(onDismissRequest = { if (!busy) open = false }) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp)) {
            Text(
                view?.dialog?.title ?: stringResource(R.string.chat_approval_title),
                style = MaterialTheme.typography.titleLarge,
            )
            Text(description)
            view?.dialog?.details?.forEach { Text(it, Modifier.padding(vertical = 6.dp)) }
            if (view != null && view.status == ChatActionViewStatus.PENDING) {
                val approve = view.dialog.actions.find { it.id == "approve" }
                val durations = approve?.durations.orEmpty()
                val duration = selected ?: durations.firstOrNull()
                fun decide(allow: Boolean) {
                    if (busy) return
                    busy = true
                    error = null
                    scope.launch {
                        try {
                            update(service.decide(view, allow, duration))
                            open = false
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (failure: Exception) {
                            error =
                                if ((failure as? ApiFailure.Http)?.status == 409)
                                    R.string.chat_approval_changed
                                else R.string.chat_approval_failed
                            refresh()
                        } finally {
                            busy = false
                        }
                    }
                }
                if (approve == null) {
                    Button(onClick = { browser.openUri(action.originalUrl) }) {
                        Text(stringResource(R.string.chat_approval_review))
                    }
                } else {
                    if (durations.size > 1)
                        durations.forEach { option ->
                            Row(
                                Modifier.fillMaxWidth().clickable(enabled = !busy) {
                                    selected = option
                                },
                            ) {
                                RadioButton(selected = option == duration, onClick = null)
                                Text(option, Modifier.padding(8.dp))
                            }
                        }
                    Row {
                        if (view.dialog.actions.any { it.id == "deny" })
                            TextButton(onClick = { decide(false) }, enabled = !busy) {
                                Text(stringResource(R.string.chat_approval_deny))
                            }
                        Button(onClick = { decide(true) }, enabled = !busy) {
                            Text(
                                stringResource(R.string.chat_approval_allow) +
                                    (duration?.let { " · $it" } ?: ""),
                            )
                        }
                    }
                }
            }
        }
    }
}
