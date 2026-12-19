package ai.okou.android.api.generated.browser

import ai.okou.android.api.generated.CanonicalTrue
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserApiModelsTest {
    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = true
        encodeDefaults = false
    }

    @Test
    fun browserUserActionResponseAndApplyRequestVariantsRoundTrip() {
        val response =
            json.decodeFromString<BrowserUserActionResponse>(
                """
                {
                  "requestToken": "tok-1",
                  "state": "pending",
                  "completedAt": null,
                  "threadId": "thread-1",
                  "callbackIds": {
                    "success": {
                      "clientEventId": "succ-client",
                      "chatThreadSortEventId": "succ-sort"
                    },
                    "cancellation": {
                      "clientEventId": "cancel-client",
                      "chatThreadSortEventId": "cancel-sort"
                    }
                  },
                  "callbackDelivered": false,
                  "kind": "input",
                  "title": "Sign in",
                  "reason": "Enter credentials",
                  "siteOrigin": "https://example.com",
                  "fields": [
                    {
                      "key": "email",
                      "label": "Email",
                      "fieldKind": "username",
                      "required": true,
                      "control": {
                        "tagName": "INPUT",
                        "inputType": "email",
                        "siteRequired": true
                      }
                    }
                  ]
                }
                """
                    .trimIndent(),
            )
        assertEquals("tok-1", response.requestToken)
        assertEquals(BrowserUserActionResponseState.PENDING, response.state)
        assertNull(response.completedAt)
        assertEquals(BrowserUserActionResponseKind.INPUT, response.kind)
        assertEquals(
            BrowserUserActionResponseFieldsItemFieldKind.USERNAME,
            response.fields.single().fieldKind,
        )
        assertEquals(
            BrowserUserActionResponseFieldsItemControlInputType.EMAIL,
            response.fields.single().control.inputType,
        )

        val applyRequest =
            BrowserUserActionApplyRequest(
                values =
                    listOf(
                        BrowserUserActionApplyRequestValuesItemVariant1(
                            key = "email",
                            value = "user@example.com",
                        ),
                        BrowserUserActionApplyRequestValuesItemVariant2(
                            key = "volume",
                            observedValue = "50",
                            observedMin = "0",
                            observedMax = "100",
                            observedStep = "5",
                            value = "75",
                        ),
                        BrowserUserActionApplyRequestValuesItemVariant3(
                            key = "accent",
                            observedColor = "#112233",
                            value = "#445566",
                        ),
                        BrowserUserActionApplyRequestValuesItemVariant4(
                            key = "country",
                            optionIndexes = listOf(1L, 2L),
                            optionSetFingerprint = "opt-fp",
                        ),
                        BrowserUserActionApplyRequestValuesItemVariant5(
                            key = "remember",
                            checked = true,
                            observedChecked = false,
                        ),
                        BrowserUserActionApplyRequestValuesItemVariant6(
                            key = "plan",
                            memberIndex = 1L,
                            observedSelectedIndex = 0L,
                            groupFingerprint = "radio-fp",
                        ),
                        BrowserUserActionApplyRequestValuesItemVariant7(
                            key = "upload",
                            observedFingerprint = "file-fp",
                            operation =
                                BrowserUserActionApplyRequestValuesItemVariant7Operation.REPLACE,
                            files =
                                listOf(
                                    BrowserUserActionApplyRequestValuesItemVariant7FilesItem(
                                        name = "id.pdf",
                                        type = "application/pdf",
                                        size = 1024L,
                                    ),
                                ),
                        ),
                    ),
            )
        val encoded = json.encodeToString(applyRequest)
        val decoded = json.decodeFromString<BrowserUserActionApplyRequest>(encoded)
        assertEquals(applyRequest, decoded)
    }

    @Test
    fun browserSessionAndAuthorizationWireModelsAndQueryDecode() {
        val active =
            json.decodeFromString<BrowserSessionResponse>(
                """
                {
                  "browser": {
                    "status": "active",
                    "name": "Checkout",
                    "screenshotUrl": "https://cdn.example.com/screen.png"
                  }
                }
                """
                    .trimIndent(),
            )
        val activeBrowser = active.browser as BrowserSessionResponseBrowserVariant1
        assertEquals(BrowserSessionResponseBrowserVariant1Status.ACTIVE, activeBrowser.status)
        assertEquals("Checkout", activeBrowser.name)
        assertEquals("https://cdn.example.com/screen.png", activeBrowser.screenshotUrl)

        val suspended =
            json.decodeFromString<BrowserSessionResponse>(
                """
                {
                  "browser": {
                    "status": "suspended",
                    "name": "Checkout",
                    "screenshotUrl": null
                  }
                }
                """
                    .trimIndent(),
            )
        val suspendedBrowser = suspended.browser as BrowserSessionResponseBrowserVariant2
        assertEquals(
            BrowserSessionResponseBrowserVariant2Status.SUSPENDED,
            suspendedBrowser.status,
        )
        assertNull(suspendedBrowser.screenshotUrl)

        assertEquals(emptyMap<String, String>(), BrowserSessionQuery().toQueryParameters())
        assertEquals(
            mapOf("viewer" to "native"),
            BrowserSessionQuery(viewer = BrowserSessionQueryViewer.NATIVE).toQueryParameters(),
        )

        val authRequest =
            json.decodeFromString<BrowserAuthorizationRequest>(
                """
                {
                  "id": "auth-1",
                  "chatThreadId": "thread-1",
                  "expiresAt": "2026-12-20T00:00:00Z",
                  "completedAt": null,
                  "cloudBrowserEnabled": true
                }
                """
                    .trimIndent(),
            )
        assertEquals("auth-1", authRequest.id)
        assertTrue(authRequest.cloudBrowserEnabled)

        val authResult =
            json.decodeFromString<BrowserAuthorizationResult>(
                """{"ok":true,"cloudBrowserEnabled":true}""",
            )
        assertEquals(CanonicalTrue, authResult.ok)
        assertEquals(CanonicalTrue, authResult.cloudBrowserEnabled)
    }
}
