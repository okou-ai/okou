package ai.okou.android.api.generated.banking

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BankingApiModelsTest {
    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = true
        encodeDefaults = false
    }

    @Test
    fun bankingWireModelsDecodeAndEncodeSmoke() {
        val empty =
            json.decodeFromString<BankingWorkspaceStatus>(
                """{"connection":null,"session":null,"grant":null}""",
            )
        assertNull(empty.connection)
        assertNull(empty.session)
        assertNull(empty.grant)

        assertEquals(
            """{"mode":"connect"}""",
            json.encodeToString(
                CreateBankingConnectSessionRequest(CreateBankingConnectSessionRequestMode.CONNECT),
            ),
        )
        assertEquals("{}", json.encodeToString(RevokeBankingGrantRequest))
    }
}
