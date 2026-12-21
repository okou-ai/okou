package ai.okou.android.connectors

import ai.okou.android.OkouCategoricalPalette
import ai.okou.android.OkouColorPalette
import ai.okou.android.VALID_CUSTOM_CONNECTOR_PNG_DATA_URL
import ai.okou.android.resolvePalette
import java.nio.ByteBuffer
import java.util.Base64
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class CustomConnectorIconTest {
    @Test
    fun validPngDataUrlDecodesToOriginalBytes() {
        val decoded = decodeCustomConnectorIconPng(VALID_CUSTOM_CONNECTOR_PNG_DATA_URL)
        assertNotNull(decoded)
        val expected =
            Base64.getDecoder()
                .decode(VALID_CUSTOM_CONNECTOR_PNG_DATA_URL.removePrefix("data:image/png;base64,"))
        assertArrayEquals(expected, decoded)
    }

    @Test
    fun rejectsNullEmptyAndNonPngDataUrls() {
        val invalid =
            listOf(
                null,
                "",
                "   ",
                "https://example.test/icon.png",
                "data:image/jpeg;base64,/9j/4AAQSkZJRgABAQEASABIAAD/2wBDAA==",
                "data:image/svg+xml;base64,PHN2Zy8+",
                "DATA:image/png;base64,iVBORw0KGgo=",
                "data:image/png;base64,",
            )
        for (candidate in invalid) {
            assertNull("Expected rejection for $candidate", decodeCustomConnectorIconPng(candidate))
        }
    }

    @Test
    fun rejectsMalformedBase64AndTruncatedPngHeaders() {
        assertNull(decodeCustomConnectorIconPng("data:image/png;base64,!!!not-base64!!!"))
        val shortHeader = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0)
        assertNull(decodeCustomConnectorIconPng(pngDataUrl(shortHeader)))
    }

    @Test
    fun rejectsInvalidSignatureOrIhdrChunkHeader() {
        val badSignature = minimalPngBytes(width = 16, height = 16)
        badSignature[0] = 0x00
        assertNull(decodeCustomConnectorIconPng(pngDataUrl(badSignature)))

        val badIhdrLength = minimalPngBytes(width = 16, height = 16, ihdrLength = 12)
        assertNull(decodeCustomConnectorIconPng(pngDataUrl(badIhdrLength)))

        val badChunkType = minimalPngBytes(width = 16, height = 16, chunkType = "tEXt")
        assertNull(decodeCustomConnectorIconPng(pngDataUrl(badChunkType)))
    }

    @Test
    fun rejectsZeroNegativeAndOversizedDimensions() {
        assertNull(
            decodeCustomConnectorIconPng(pngDataUrl(minimalPngBytes(width = 0, height = 16))),
        )
        assertNull(
            decodeCustomConnectorIconPng(pngDataUrl(minimalPngBytes(width = 16, height = 0))),
        )
        assertNull(
            decodeCustomConnectorIconPng(pngDataUrl(minimalPngBytes(width = -1, height = 16))),
        )
        assertNull(
            decodeCustomConnectorIconPng(pngDataUrl(minimalPngBytes(width = 2049, height = 16))),
        )
        assertNull(
            decodeCustomConnectorIconPng(pngDataUrl(minimalPngBytes(width = 16, height = 2049))),
        )
    }

    @Test
    fun acceptsBoundaryDimensionsAndRejectsPayloadsOverByteCap() {
        assertNotNull(
            decodeCustomConnectorIconPng(pngDataUrl(minimalPngBytes(width = 1, height = 1))),
        )
        assertNotNull(
            decodeCustomConnectorIconPng(pngDataUrl(minimalPngBytes(width = 2048, height = 2048))),
        )
        val exactLimit =
            minimalPngBytes(width = 64, height = 64, totalLength = MAX_CUSTOM_CONNECTOR_ICON_BYTES)
        assertNotNull(decodeCustomConnectorIconPng(pngDataUrl(exactLimit)))

        val oversized =
            minimalPngBytes(
                width = 64,
                height = 64,
                totalLength = MAX_CUSTOM_CONNECTOR_ICON_BYTES + 1,
            )
        assertNull(decodeCustomConnectorIconPng(pngDataUrl(oversized)))
    }

    @Test
    fun monogramColorIndexMatchesGoldenFnv1aVectorsAndDelegatesToCategoricalPalette() {
        val vectors =
            listOf(
                "" to 1,
                "44444444-4444-4444-8444-444444444444" to 3,
                "internal-crm" to 5,
                "_example" to 0,
                "飞书自定义连接器" to 1,
                "a" to 0,
            )
        for ((id, expectedBucket) in vectors) {
            val actual = customConnectorMonogramColorIndex(id)
            assertEquals("Color bucket mismatch for $id", expectedBucket, actual)
            for (dark in listOf(false, true)) {
                val scheme = resolvePalette(OkouColorPalette.DEFAULT, dark = dark)
                assertEquals(
                    CustomConnectorMonogramColors(
                        container = OkouCategoricalPalette.colorForIndex(actual, dark),
                        content = OkouCategoricalPalette.foregroundColor(dark, scheme),
                    ),
                    customConnectorMonogramColors(id, dark = dark, colorScheme = scheme),
                )
            }
        }
    }

    @Test
    fun monogramExtractsFirstUnicodeLetterOrFallsBackCleanly() {
        assertEquals("A", customConnectorMonogram("acme"))
        assertEquals("B", customConnectorMonogram("  _123 beta"))
        assertEquals("飞", customConnectorMonogram("飞书集成"))
        assertEquals("O", customConnectorMonogram("🚀 okou"))
        assertEquals("1", customConnectorMonogram("123-456"))
        assertEquals("?", customConnectorMonogram(""))
        assertEquals("?", customConnectorMonogram("   \t\n "))
    }

    private fun pngDataUrl(bytes: ByteArray): String =
        "data:image/png;base64," + Base64.getEncoder().encodeToString(bytes)

    private fun minimalPngBytes(
        width: Int,
        height: Int,
        ihdrLength: Int = 13,
        chunkType: String = "IHDR",
        totalLength: Int = 33,
    ): ByteArray {
        val bytes = ByteArray(totalLength)
        val buffer = ByteBuffer.wrap(bytes)
        buffer.put(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        buffer.putInt(ihdrLength)
        buffer.put(chunkType.toByteArray(Charsets.US_ASCII))
        buffer.putInt(width)
        buffer.putInt(height)
        return bytes
    }
}
