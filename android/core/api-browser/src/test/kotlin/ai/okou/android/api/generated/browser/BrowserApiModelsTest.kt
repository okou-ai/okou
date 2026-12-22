package ai.okou.android.api.generated.browser

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BrowserApiModelsTest {
    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = true
        encodeDefaults = false
    }

    @Test
    fun browserUserActionApplyRequestVariantsRoundTrip() {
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
    }
}
