package ai.okou.android.auth

import ai.okou.android.ChatListApiFixture
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.ResetSubscriptionResultOutcome
import ai.okou.android.api.generated.UserPreferencesColorTheme
import ai.okou.android.chat.ConversationWorkspaceRequest
import ai.okou.android.chat.WorkspaceConversationActionModel
import ai.okou.android.chat.WorkspaceConversationActionModel.Entry
import ai.okou.android.chat.WorkspaceConversationActionModel.Phase
import ai.okou.android.jsonResponse
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class CodexResetSessionTest : SessionModelTestFixture() {
    private val request =
        ConversationWorkspaceRequest.Reset(
            "22222222-2222-4222-8222-222222222222",
            "33333333-3333-4333-8333-333333333333",
        )
    private val subscriptionPath = "/api/me/subscriptions/${request.accountId}"
    private val resetPath =
        "/api/me/model-provider-accounts/${request.accountId}/subscription-reset"
    private val email = "codex@example.test"

    @Test
    fun reauthorizationDuringAccountVerificationRequiresAnotherConfirmation() {
        ChatListApiFixture().use { fixture ->
            val reads = AtomicInteger()
            val verificationStarted = CompletableDeferred<Unit>()
            val releaseVerification = CountDownLatch(1)
            val writes = CopyOnWriteArrayList<String>()
            val currentEmail = "renamed@example.test"
            fixture.commandResponse = { call ->
                when (call.path) {
                    subscriptionPath ->
                        when (reads.incrementAndGet()) {
                            1 -> subscription(1)
                            2 -> {
                                verificationStarted.complete(Unit)
                                check(releaseVerification.await(5, TimeUnit.SECONDS))
                                subscription(1)
                            }
                            else -> subscription(1, currentEmail)
                        }
                    resetPath -> {
                        writes += resetKey(call)
                        jsonResponse("""{"outcome":"reset"}""")
                    }
                    else -> null
                }
            }
            try {
                check(configure = { it.configureResetReauthorization(fixture) }) { model, _ ->
                    val original = readyWorkspace(model)
                    val actions = requireNotNull(original.workspaceActions)
                    actions.reset(request, requireNotNull(actions.readAccount().account))
                    verificationStarted.await()

                    val resumed = reauthorize(model, original)
                    releaseVerification.countDown()
                    val fresh = resumed.readAccount()
                    assertEquals(Phase.Ready, fresh.phase)
                    assertEquals(currentEmail, fresh.account?.accountEmail)
                    assertTrue(writes.isEmpty())
                    assertEquals(3, reads.get())

                    resumed.reset(request, requireNotNull(fresh.account))
                    assertEquals(ResetSubscriptionResultOutcome.RESET, resumed.resetReceipt())
                    assertEquals(listOf(request.idempotencyKey), writes.toList())
                }
            } finally {
                releaseVerification.countDown()
            }
        }
    }

    @Test
    fun reauthorizationDuringSubmissionRetainsTheOriginalKeyAfterTheLastCreditIsUsed() {
        ChatListApiFixture().use { fixture ->
            val submissionStarted = CompletableDeferred<Unit>()
            val releaseSubmission = CountDownLatch(1)
            val writes = CopyOnWriteArrayList<String>()
            fixture.commandResponse = { call ->
                when (call.path) {
                    subscriptionPath -> subscription(if (writes.isEmpty()) 1 else 0)
                    resetPath -> {
                        writes += resetKey(call)
                        if (writes.size == 1) {
                            submissionStarted.complete(Unit)
                            check(releaseSubmission.await(5, TimeUnit.SECONDS))
                        }
                        jsonResponse("""{"outcome":"alreadyRedeemed"}""")
                    }
                    else -> null
                }
            }
            try {
                check(configure = { it.configureResetReauthorization(fixture) }) { model, _ ->
                    val original = readyWorkspace(model)
                    val actions = requireNotNull(original.workspaceActions)
                    actions.reset(request, requireNotNull(actions.readAccount().account))
                    submissionStarted.await()

                    val resumed = reauthorize(model, original)
                    releaseSubmission.countDown()
                    assertEquals(Phase.RetryApply, resumed.readAccount().phase)
                    resumed.retryReset(request)

                    assertEquals(
                        ResetSubscriptionResultOutcome.ALREADYREDEEMED,
                        resumed.resetReceipt(),
                    )
                    assertEquals(List(2) { request.idempotencyKey }, writes.toList())
                }
            } finally {
                releaseSubmission.countDown()
            }
        }
    }

    private fun Resource.configureResetReauthorization(fixture: ChatListApiFixture) {
        conversationActions = fixture.service.conversationActions
        update = { throw ApiFailure.Http(401, null, null, null) }
    }

    private fun TestScope.readyWorkspace(model: SessionModel): ReadyWorkspace {
        runCurrent()
        return requireNotNull(model.uiState.value.ready)
    }

    private fun TestScope.reauthorize(
        model: SessionModel,
        original: ReadyWorkspace,
    ): WorkspaceConversationActionModel {
        original.preferences.selectColorTheme(UserPreferencesColorTheme.BLUE_HORIZON)
        runCurrent()
        assertEquals(SessionStage.Unavailable, model.uiState.value.stage)
        model.retry(model.uiState.value.generation)
        val ready = readyWorkspace(model)
        assertEquals(original.identity, ready.identity)
        return requireNotNull(ready.workspaceActions).also {
            assertNotSame(original.workspaceActions, it)
        }
    }

    private suspend fun WorkspaceConversationActionModel.readAccount(): Entry {
        activate(request)
        return state
            .first { snapshot ->
                snapshot[request]?.phase?.let { it != Phase.Reading } == true
            }
            .getValue(request)
    }

    private suspend fun WorkspaceConversationActionModel.resetReceipt() =
        state.first { it[request]?.phase == Phase.ResetDone }.getValue(request).outcome

    private fun resetKey(call: RecordedRequest): String =
        Json.parseToJsonElement(call.body.readUtf8())
            .jsonObject
            .getValue("idempotencyKey")
            .jsonPrimitive
            .content

    private fun subscription(credits: Int, accountEmail: String = email) =
        jsonResponse(
            """{"id":"${request.accountId}","type":"codex-oauth-token","framework":"codex","accountEmail":"$accountEmail","createdAt":"2026-12-07T00:00:00Z","updatedAt":"2026-12-08T00:00:00Z","needsReconnect":false,"lastRefreshErrorCode":null,"subscriptionResetSupported":true,"subscriptionResetCredits":$credits}""",
        )
}
