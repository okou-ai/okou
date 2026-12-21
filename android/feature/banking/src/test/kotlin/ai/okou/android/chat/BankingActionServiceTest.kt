package ai.okou.android.chat

import ai.okou.android.api.ApiTransport
import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.jsonResponse
import ai.okou.android.requireRequest
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BankingActionServiceTest {
    @Test
    fun declinedReverificationBlocksSaveBeforeHttp() {
        var reverifyCalls = 0
        withBankingService(
            reverify = {
                reverifyCalls++
                throw IllegalArgumentException("cancelled")
            },
        ) { server, service ->
            val result = runCatching {
                service.save(listOf(BANK_ACCOUNT), BankingGrantDuration.VALUE_7D, BANK_REASON)
            }
            assertEquals("cancelled", result.exceptionOrNull()?.message)
            assertEquals(1, reverifyCalls)
            assertEquals(0, server.requestCount)
        }
    }

    @Test
    fun statusDecodesConnectionSessionAndGrantSnapshot() {
        val snapshot =
            bankingStatusFixture(connected = true, granted = true, repair = true, pending = true)
        withBankingService(jsonResponse(snapshot.toWireJson())) { server, service ->
            val decoded = service.status()
            assertEquals(snapshot, decoded)
            server.assertAuthorizedRequest("GET", "/api/banking/access-requests/current")
        }
    }

    @Test
    fun connectPostsConnectAndFixPayloadsAndMapsSession() {
        withBankingService(
            jsonResponse(
                """{"sessionId":"$BANK_SESSION","url":"https://connect.finicity.com/one"}""",
            ),
            jsonResponse(
                """{"sessionId":"$BANK_SESSION","url":"https://connect.finicity.com/two"}""",
            ),
        ) { server, service ->
            val created = service.connect(BankingConnectMode.CONNECT)
            assertEquals(
                BankingConnectSessionResult(BANK_SESSION, "https://connect.finicity.com/one"),
                created,
            )
            val connectReq =
                server.assertAuthorizedRequest("POST", "/api/banking/workspace/connect-sessions")
            val connectBody = Json.parseToJsonElement(connectReq.body.readUtf8()).jsonObject
            assertEquals(setOf("mode"), connectBody.keys)
            assertEquals("connect", connectBody.getValue("mode").jsonPrimitive.content)

            val repaired = service.connect(BankingConnectMode.FIX, institutionLoginId = "login-7")
            assertEquals(
                BankingConnectSessionResult(BANK_SESSION, "https://connect.finicity.com/two"),
                repaired,
            )
            val fixReq =
                server.assertAuthorizedRequest("POST", "/api/banking/workspace/connect-sessions")
            val fixBody = Json.parseToJsonElement(fixReq.body.readUtf8()).jsonObject
            assertEquals("fix", fixBody.getValue("mode").jsonPrimitive.content)
            assertEquals("login-7", fixBody.getValue("institutionLoginId").jsonPrimitive.content)
        }
    }

    @Test
    fun saveRunsReverifyBeforePostingGrantForEveryDuration() {
        val cases =
            listOf(
                BankingGrantDuration.VALUE_1H to "1h",
                BankingGrantDuration.VALUE_24H to "24h",
                BankingGrantDuration.VALUE_7D to "7d",
                BankingGrantDuration.VALUE_30D to "30d",
            )
        val granted = bankingStatusFixture(granted = true)
        var reverifyCalls = 0
        withBankingService(
            *Array(cases.size) { jsonResponse(granted.toWireJson()) },
            reverify = { reverifyCalls++ },
        ) { server, service ->
            for ((index, pair) in cases.withIndex()) {
                val (duration, wire) = pair
                assertEquals(index, server.requestCount)
                val result = service.save(listOf(BANK_ACCOUNT), duration, BANK_REASON)
                assertEquals(granted, result)
                assertEquals(index + 1, reverifyCalls)
                val recorded =
                    server.assertAuthorizedRequest("POST", "/api/banking/workspace/grant")
                val body = Json.parseToJsonElement(recorded.body.readUtf8()).jsonObject
                assertEquals(
                    listOf(BANK_ACCOUNT),
                    body.getValue("accountIds").jsonArray.map { it.jsonPrimitive.content },
                )
                assertEquals(wire, body.getValue("duration").jsonPrimitive.content)
                assertEquals(BANK_REASON, body.getValue("purpose").jsonPrimitive.content)
            }
        }
    }

    @Test
    fun revokePostsEmptyObjectWithoutReverification() {
        var reverifyCalls = 0
        val revoked =
            bankingStatusFixture(granted = true).let { base ->
                base.copy(grant = base.grant!!.copy(status = BankingGrantStatus.REVOKED))
            }
        withBankingService(
            jsonResponse(revoked.toWireJson()),
            reverify = { reverifyCalls++ },
        ) { server, service ->
            val result = service.revoke()
            assertEquals(revoked, result)
            assertEquals(0, reverifyCalls)
            val recorded =
                server.assertAuthorizedRequest("POST", "/api/banking/workspace/grant/revoke")
            assertEquals("{}", recorded.body.readUtf8())
            assertFalse(result.grant?.status == BankingGrantStatus.ACTIVE)
            assertTrue(result.grant?.status == BankingGrantStatus.REVOKED)
            assertNull(result.session)
        }
    }

    private fun withBankingService(
        vararg responses: MockResponse,
        reverify: suspend () -> Unit = {},
        block: suspend (MockWebServer, CanonicalBankingActionService) -> Unit,
    ) = runTest {
        MockWebServer().use { server ->
            responses.forEach(server::enqueue)
            ApiTransport(
                    server.url("/"),
                    WorkspaceTokenProvider { "test-token" },
                    version = "0.1.0",
                    allowLoopbackCleartext = true,
                )
                .use { transport ->
                    block(server, CanonicalBankingActionService(transport, reverify))
                }
        }
    }

    private fun MockWebServer.assertAuthorizedRequest(method: String, path: String) =
        requireRequest().also { recorded ->
            assertEquals(method, recorded.method)
            assertEquals(path, recorded.path)
            assertEquals("Bearer test-token", recorded.getHeader("Authorization"))
        }
}
