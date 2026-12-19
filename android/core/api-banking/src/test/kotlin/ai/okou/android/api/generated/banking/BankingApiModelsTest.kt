package ai.okou.android.api.generated.banking

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BankingApiModelsTest {
    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = true
        encodeDefaults = false
    }

    @Test
    fun bankingWorkspaceStatusDecodesFullAndNullablePayloads() {
        val full =
            json.decodeFromString<BankingWorkspaceStatus>(
                """
                {
                  "connection": {
                    "id": "conn-1",
                    "status": "repair_required",
                    "accounts": [
                      {
                        "id": "acct-1",
                        "name": "Business checking",
                        "institutionName": "Test Bank",
                        "type": "checking",
                        "last4": "4242",
                        "repairRequired": false
                      },
                      {
                        "id": "acct-2",
                        "name": null,
                        "institutionName": null,
                        "type": null,
                        "last4": null,
                        "repairRequired": true
                      }
                    ],
                    "repairInstitutions": [
                      {
                        "institutionLoginId": "login-1",
                        "institutionName": "Other Bank"
                      }
                    ]
                  },
                  "session": {
                    "id": "sess-1",
                    "mode": "fix",
                    "status": "superseded",
                    "institutionLoginId": "login-1"
                  },
                  "grant": {
                    "status": "active",
                    "accountIds": ["acct-1"],
                    "purpose": "Review cash flow",
                    "expiresAt": "2026-12-20T12:00:00Z"
                  }
                }
                """
                    .trimIndent(),
            )
        val connection = checkNotNull(full.connection)
        assertEquals("conn-1", connection.id)
        assertEquals(BankingWorkspaceStatusConnectionStatus.REPAIR_REQUIRED, connection.status)
        assertEquals(2, connection.accounts.size)
        assertFalse(connection.accounts[0].repairRequired)
        assertTrue(connection.accounts[1].repairRequired)
        assertNull(connection.accounts[1].name)
        assertEquals("login-1", connection.repairInstitutions.single().institutionLoginId)
        assertEquals(BankingWorkspaceStatusSessionMode.FIX, full.session?.mode)
        assertEquals(BankingWorkspaceStatusSessionStatus.SUPERSEDED, full.session?.status)
        assertEquals(BankingWorkspaceStatusGrantStatus.ACTIVE, full.grant?.status)
        assertEquals(listOf("acct-1"), full.grant?.accountIds)

        val empty =
            json.decodeFromString<BankingWorkspaceStatus>(
                """{"connection":null,"session":null,"grant":null}""",
            )
        assertNull(empty.connection)
        assertNull(empty.session)
        assertNull(empty.grant)
    }

    @Test
    fun connectSessionAndSaveGrantRequestsEncodeWireValues() {
        val connect =
            Json.parseToJsonElement(
                    json.encodeToString(
                        CreateBankingConnectSessionRequest(
                            mode = CreateBankingConnectSessionRequestMode.CONNECT,
                        ),
                    ),
                )
                .jsonObject
        assertEquals(setOf("mode"), connect.keys)
        assertEquals("connect", connect.getValue("mode").jsonPrimitive.content)

        val fix =
            Json.parseToJsonElement(
                    json.encodeToString(
                        CreateBankingConnectSessionRequest(
                            mode = CreateBankingConnectSessionRequestMode.FIX,
                            institutionLoginId = "login-9",
                        ),
                    ),
                )
                .jsonObject
        assertEquals("fix", fix.getValue("mode").jsonPrimitive.content)
        assertEquals("login-9", fix.getValue("institutionLoginId").jsonPrimitive.content)

        val session =
            json.decodeFromString<BankingConnectSession>(
                """{"sessionId":"sess-2","url":"https://connect.example.com/start"}""",
            )
        assertEquals("sess-2", session.sessionId)
        assertEquals("https://connect.example.com/start", session.url)

        val durations =
            listOf(
                SaveBankingGrantRequestDuration.VALUE_1H to "1h",
                SaveBankingGrantRequestDuration.VALUE_24H to "24h",
                SaveBankingGrantRequestDuration.VALUE_7D to "7d",
                SaveBankingGrantRequestDuration.VALUE_30D to "30d",
            )
        for ((duration, wire) in durations) {
            val encoded =
                Json.parseToJsonElement(
                        json.encodeToString(
                            SaveBankingGrantRequest(
                                accountIds = listOf("acct-1"),
                                duration = duration,
                                purpose = "Review cash flow",
                            ),
                        ),
                    )
                    .jsonObject
            assertEquals(wire, encoded.getValue("duration").jsonPrimitive.content)
            assertEquals(
                listOf("acct-1"),
                encoded.getValue("accountIds").jsonArray.map { it.jsonPrimitive.content },
            )
            assertEquals("Review cash flow", encoded.getValue("purpose").jsonPrimitive.content)
        }
    }

    @Test
    fun revokeBankingGrantRequestEncodesAsEmptyObject() {
        assertEquals("{}", json.encodeToString(RevokeBankingGrantRequest))
    }
}
