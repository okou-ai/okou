package ai.okou.android.api

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class ImageUrlVersionTest {
    @Test
    fun scopeHashDistinguishesPartBoundaries() {
        assertEquals(64, scopeHash(listOf("a", "bc")).length)
        assertNotEquals(scopeHash(listOf("a", "bc")), scopeHash(listOf("ab", "c")))
    }

    @Test
    fun imageVersionIgnoresAwsSignatureQueryParams() {
        val base = "https://cdn.example.test/icons/calendar.svg?v=2".toHttpUrl()
        val first =
            base
                .newBuilder()
                .addQueryParameter("X-Amz-Algorithm", "AWS4-HMAC-SHA256")
                .addQueryParameter("X-Amz-Credential", "cred-1")
                .addQueryParameter("X-Amz-Date", "20261216T000000Z")
                .addQueryParameter("X-Amz-Expires", "300")
                .addQueryParameter("X-Amz-Security-Token", "token-1")
                .addQueryParameter("X-Amz-Signature", "sig-1")
                .addQueryParameter("X-Amz-SignedHeaders", "host")
                .build()
        val renewed =
            base
                .newBuilder()
                .addQueryParameter("X-Amz-Algorithm", "AWS4-HMAC-SHA256")
                .addQueryParameter("X-Amz-Credential", "cred-2")
                .addQueryParameter("X-Amz-Date", "20261216T010000Z")
                .addQueryParameter("X-Amz-Expires", "600")
                .addQueryParameter("X-Amz-Security-Token", "token-2")
                .addQueryParameter("X-Amz-Signature", "sig-2")
                .addQueryParameter("X-Amz-SignedHeaders", "host")
                .build()

        assertEquals(base, first.withoutImageSignature())
        assertEquals(imageVersion("connector", first), imageVersion("connector", renewed))
        assertNotEquals(
            imageVersion("connector", first),
            imageVersion("connector", base.newBuilder().setQueryParameter("v", "3").build()),
        )
        assertNotEquals(imageVersion("connector", first), imageVersion("other", first))
    }

    @Test
    fun withoutImageSignatureLeavesUnsignedUrlsUntouched() {
        val unsigned = "https://cdn.example.test/icons/calendar.svg?X-Amz-Expires=300".toHttpUrl()
        assertEquals(unsigned, unsigned.withoutImageSignature())
    }
}
