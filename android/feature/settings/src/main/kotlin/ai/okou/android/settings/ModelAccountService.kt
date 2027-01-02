package ai.okou.android.settings

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.ApiTransport
import ai.okou.android.api.generated.settings.CancelClaudeAccountAuthRequest
import ai.okou.android.api.generated.settings.CancelCodexAccountAuthRequest
import ai.okou.android.api.generated.settings.CancelGoogleAiAccountAuthRequest
import ai.okou.android.api.generated.settings.CancelGrokAccountAuthRequest
import ai.okou.android.api.generated.settings.CompleteClaudeAccountAuthRequest
import ai.okou.android.api.generated.settings.CompleteCodexAccountAuthRequest
import ai.okou.android.api.generated.settings.CompleteCodexAccountAuthResultStatus
import ai.okou.android.api.generated.settings.CompleteGoogleAiAccountAuthRequest
import ai.okou.android.api.generated.settings.CompleteGrokAccountAuthRequest
import ai.okou.android.api.generated.settings.CompleteGrokAccountAuthResultStatus
import ai.okou.android.api.generated.settings.SettingsApi
import ai.okou.android.api.generated.settings.StartClaudeAccountAuthRequest
import ai.okou.android.api.generated.settings.StartClaudeAccountAuthRequestMode
import ai.okou.android.api.generated.settings.StartClaudeAccountAuthRequestScope
import ai.okou.android.api.generated.settings.StartCodexAccountAuthRequest
import ai.okou.android.api.generated.settings.StartCodexAccountAuthRequestMode
import ai.okou.android.api.generated.settings.StartCodexAccountAuthRequestScope
import ai.okou.android.api.generated.settings.StartGoogleAiAccountAuthRequest
import ai.okou.android.api.generated.settings.StartGoogleAiAccountAuthRequestMode
import ai.okou.android.api.generated.settings.StartGrokAccountAuthRequest
import ai.okou.android.api.generated.settings.StartGrokAccountAuthRequestMode
import ai.okou.android.api.generated.settings.StartGrokAccountAuthRequestScope
import kotlinx.coroutines.delay
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Ephemeral device session. Never include the URL, token or code in logs or saved state. */
internal class ModelAccountSession(
    val provider: ModelAccountProvider,
    val token: String,
    url: String,
    expiresIn: Long,
    private val clock: () -> Long,
    val verificationCode: String? = null,
    val interval: Long? = null,
) {
    val browserUrl: HttpUrl =
        url.toHttpUrlOrNull()?.takeIf { it.isHttps } ?: throw ApiFailure.IncompatibleResponse()

    private val expiresAt = clock() + expiresIn * 1_000
    val remainingMillis: Long
        get() = expiresAt - clock()

    class Expired : Exception()

    fun checkActive() {
        if (remainingMillis <= 0) throw Expired()
    }

    suspend fun awaitExpiry(): Nothing {
        delay(remainingMillis)
        throw Expired()
    }
}

class ModelAccountService
internal constructor(
    private val transport: ApiTransport,
    private val api: ApiTransport.Service<SettingsApi>,
) {
    internal suspend fun start(
        provider: ModelAccountProvider,
        accountId: String?,
        clock: () -> Long,
    ): ModelAccountSession =
        when (provider) {
            ModelAccountProvider.ChatGPT ->
                transport
                    .write(api) {
                        startCodexAccountAuth(
                            it,
                            StartCodexAccountAuthRequest(
                                scope = StartCodexAccountAuthRequestScope.PERSONAL,
                                mode =
                                    if (accountId == null) StartCodexAccountAuthRequestMode.ADD
                                    else StartCodexAccountAuthRequestMode.RECONNECT,
                                modelProviderId = accountId,
                            ),
                        )
                    }
                    .run {
                        ModelAccountSession(
                            provider,
                            sessionToken,
                            browserUrl,
                            expiresIn,
                            clock,
                            verificationCode,
                            interval,
                        )
                    }
            ModelAccountProvider.Claude ->
                transport
                    .write(api) {
                        startClaudeAccountAuth(
                            it,
                            StartClaudeAccountAuthRequest(
                                scope = StartClaudeAccountAuthRequestScope.PERSONAL,
                                mode =
                                    if (accountId == null) StartClaudeAccountAuthRequestMode.ADD
                                    else StartClaudeAccountAuthRequestMode.RECONNECT,
                                modelProviderId = accountId,
                            ),
                        )
                    }
                    .run {
                        ModelAccountSession(provider, sessionToken, browserUrl, expiresIn, clock)
                    }
            ModelAccountProvider.GoogleAi ->
                transport
                    .write(api) {
                        startGoogleAiAccountAuth(
                            it,
                            StartGoogleAiAccountAuthRequest(
                                mode =
                                    if (accountId == null) StartGoogleAiAccountAuthRequestMode.ADD
                                    else StartGoogleAiAccountAuthRequestMode.RECONNECT,
                                modelProviderId = accountId,
                            ),
                        )
                    }
                    .run {
                        ModelAccountSession(provider, sessionToken, browserUrl, expiresIn, clock)
                    }
            ModelAccountProvider.Grok ->
                transport
                    .write(api) {
                        startGrokAccountAuth(
                            it,
                            StartGrokAccountAuthRequest(
                                scope = StartGrokAccountAuthRequestScope.PERSONAL,
                                mode =
                                    if (accountId == null) StartGrokAccountAuthRequestMode.ADD
                                    else StartGrokAccountAuthRequestMode.RECONNECT,
                                modelProviderId = accountId,
                            ),
                        )
                    }
                    .run {
                        ModelAccountSession(
                            provider,
                            sessionToken,
                            browserUrl,
                            expiresIn,
                            clock,
                            verificationCode,
                            interval,
                        )
                    }
        }

    /** Seconds until the next poll, or null once the account is connected. */
    internal suspend fun poll(session: ModelAccountSession, beforeWrite: () -> Unit): Long? =
        when (session.provider) {
            ModelAccountProvider.ChatGPT -> {
                val result =
                    transport.write(api) {
                        session.checkActive()
                        beforeWrite()
                        completeCodexAccountAuth(it, CompleteCodexAccountAuthRequest(session.token))
                    }
                // Superseded sessions also return "pending", but carry a terminal error.
                if (result.errorMessage != null) throw CodexAuthorizationEnded()
                if (result.status == CompleteCodexAccountAuthResultStatus.COMPLETE) null
                else session.interval
            }
            ModelAccountProvider.Grok -> {
                val result =
                    transport.write(api) {
                        session.checkActive()
                        beforeWrite()
                        completeGrokAccountAuth(it, CompleteGrokAccountAuthRequest(session.token))
                    }
                when (result.status) {
                    CompleteGrokAccountAuthResultStatus.COMPLETE -> null
                    CompleteGrokAccountAuthResultStatus.PENDING ->
                        result.interval ?: throw ApiFailure.IncompatibleResponse()
                }
            }
            ModelAccountProvider.Claude,
            ModelAccountProvider.GoogleAi -> error("Manual sign-in requires a code")
        }

    private class CodexAuthorizationEnded : Exception()

    internal suspend fun submit(
        session: ModelAccountSession,
        code: String,
        beforeWrite: () -> Unit,
    ) {
        when (session.provider) {
            ModelAccountProvider.Claude ->
                transport.write(api) {
                    session.checkActive()
                    beforeWrite()
                    completeClaudeAccountAuth(
                        it,
                        CompleteClaudeAccountAuthRequest(session.token, code),
                    )
                }
            ModelAccountProvider.GoogleAi ->
                transport.write(api) {
                    session.checkActive()
                    beforeWrite()
                    completeGoogleAiAccountAuth(
                        it,
                        CompleteGoogleAiAccountAuthRequest(session.token, code),
                    )
                }
            ModelAccountProvider.ChatGPT,
            ModelAccountProvider.Grok -> error("Device sign-in uses polling")
        }
    }

    internal suspend fun cancel(session: ModelAccountSession) {
        when (session.provider) {
            ModelAccountProvider.ChatGPT ->
                transport.write(api) {
                    cancelCodexAccountAuth(it, CancelCodexAccountAuthRequest(session.token))
                }
            ModelAccountProvider.Claude ->
                transport.write(api) {
                    cancelClaudeAccountAuth(it, CancelClaudeAccountAuthRequest(session.token))
                }
            ModelAccountProvider.GoogleAi ->
                transport.write(api) {
                    cancelGoogleAiAccountAuth(it, CancelGoogleAiAccountAuthRequest(session.token))
                }
            ModelAccountProvider.Grok ->
                transport.write(api) {
                    cancelGrokAccountAuth(it, CancelGrokAccountAuthRequest(session.token))
                }
        }
    }

    internal suspend fun disconnect(id: String, beforeWrite: () -> Unit) {
        transport.writeNoContent(api) {
            beforeWrite()
            disconnectModelAccount(it, id)
        }
    }
}
