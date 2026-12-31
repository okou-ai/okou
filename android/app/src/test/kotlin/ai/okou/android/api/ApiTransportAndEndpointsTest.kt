package ai.okou.android.api

import ai.okou.android.*
import ai.okou.android.api.generated.ApiHeaders
import ai.okou.android.auth.CanonicalWorkspaceSession
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ApiTransportAndEndpointsTest {
    @Test
    fun canonicalConditionalRequestsKeepOwnerVersionHeadersAndIntentionalEmptyContent(): Unit =
        runBlocking {
            InstructionsApiFixture().use { fixture ->
                val instructions = fixture.service.personalInstructions
                val initial = instructions.personalInstructions()
                val content = "**你好** 👋\nPersonal instructions"
                val saved = instructions.updatePersonalInstructions(content, initial.version)
                assertEquals(content, saved.content)
                val sent = fixture.requests.single { it.method == "PUT" }
                assertEquals("/api/instructions", sent.path)
                assertEquals("Bearer fixture-token", sent.getHeader("Authorization"))
                assertEquals("Android", sent.getHeader(ApiHeaders.TYPE_HEADER))
                assertEquals(TEST_APP_VERSION, sent.getHeader(ApiHeaders.VERSION_HEADER))
                val body = parseJsonObject(sent.body.clone().readUtf8())
                assertEquals(setOf("content", "ifVersion"), body.keys)
                assertEquals(content, body.str("content"))
                assertEquals(initial.version, body.str("ifVersion"))
                val actual = instructions.updatePersonalInstructions("", saved.version).content
                assertEquals("", actual)
                val conflict =
                    expectFailure<ApiFailure.Http> {
                        instructions.updatePersonalInstructions(
                            "stale overwrite",
                            initial.version,
                        )
                    }
                assertEquals(409, conflict.status)
                assertEquals("", fixture.saved.content)
                fixture.responseOwner = "another-user"
                expectFailure<ApiFailure.IncompatibleResponse> {
                    instructions.personalInstructions()
                }
                fixture.responseOwner = null
                val other =
                    CanonicalWorkspaceSession(
                        fixture.identity.copy(workspaceId = "another-org"),
                        WorkspaceTokenProvider { "fixture-token" },
                        ::testImageContext,
                        appVersion = TEST_APP_VERSION,
                    )
                try {
                    expectFailure<ApiFailure.IncompatibleResponse> {
                        other.personalInstructions.personalInstructions()
                    }
                } finally {
                    other.close()
                }
            }
        }
}
