package ai.okou.android.connectors

import ai.okou.android.api.generated.connectors.CompleteConnectorOauthRequestVariant1
import ai.okou.android.api.generated.connectors.CompleteConnectorOauthRequestVariant1Kind
import ai.okou.android.api.generated.connectors.CompleteConnectorOauthRequestVariant2
import ai.okou.android.api.generated.connectors.CompleteConnectorOauthRequestVariant2Kind
import ai.okou.android.api.generated.connectors.ConnectorOAuthBindingRequestVariant2
import ai.okou.android.api.generated.connectors.ConnectorOAuthBindingRequestVariant2Mode
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** One in-memory proof per start. Never put it in UI state or a launch intent. */
internal class ConnectorOAuthProof {
    private val value =
        Base64.getUrlEncoder()
            .withoutPadding()
            .encodeToString(ByteArray(32).also { SecureRandom().nextBytes(it) })

    val binding =
        ConnectorOAuthBindingRequestVariant2(
            ConnectorOAuthBindingRequestVariant2Mode.NATIVE,
            MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).toHexString(),
        )

    fun browser(attemptId: String, ticket: String) =
        CompleteConnectorOauthRequestVariant1(
            CompleteConnectorOauthRequestVariant1Kind.RETURN,
            attemptId,
            ticket,
            value,
        )

    fun google(attemptId: String, state: String, code: String) =
        CompleteConnectorOauthRequestVariant2(
            CompleteConnectorOauthRequestVariant2Kind.SDK,
            attemptId,
            value,
            mapOf("state" to state, "code" to code),
        )
}
