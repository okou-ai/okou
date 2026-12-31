package ai.okou.android.settings

import ai.okou.android.settings.CreditUsageKind as Kind
import java.util.Locale
import kotlin.time.Instant
import org.junit.Assert.*
import org.junit.Test

internal fun usageProvider(id: String, credits: Double, kind: String, displayName: String? = null) =
    CreditUsageProviderBreakdown(
        id,
        displayName,
        credits,
        listOf(CreditUsageKindCount(kind, credits)),
    )

class CreditUsagePresentationTest {
    @Test
    fun neverExpiresMatchesAutoRechargeAndHundredYearHorizon() {
        val now = Instant.parse("2026-12-20T00:00:00Z").toEpochMilliseconds()
        assertTrue(isCreditGrantNeverExpires("auto_recharge", "2027-01-01T00:00:00Z", now))
        assertTrue(isCreditGrantNeverExpires("top_up", "2128-01-01T00:00:00Z", now))
        assertFalse(isCreditGrantNeverExpires("subscription", "2027-01-01T00:00:00Z", now))
        assertFalse(isCreditGrantNeverExpires("subscription", "invalid-date", now))
    }

    @Test
    fun memberMonogramInitialPreservesGraphemesAndFallsBackToEmailOrQuestionMark() {
        assertEquals("𐐀", memberMonogramInitial("𐐨 Studio", "ada@okou.ai"))
        assertEquals("A", memberMonogramInitial("  ada ", "zoe@okou.ai"))
        assertEquals("E\u0301", memberMonogramInitial("   ", "  e\u0301lan@okou.ai "))
        assertEquals("?", memberMonogramInitial("   ", "   "))
        assertEquals("?", memberMonogramInitial("", ""))
    }

    @Test
    fun buildCreditUsageBarSegmentsSkipsNonOtherProviderTraversal() {
        fun countingProviders(kind: String, provider: String, credits: Double) =
            CountingUsageList(
                listOf(
                    CreditUsageProviderBreakdown(
                        provider = provider,
                        displayName = null,
                        credits = credits,
                        usageKinds = listOf(CreditUsageKindCount(kind, credits)),
                    ),
                ),
            )

        val modelProviders = countingProviders("model", "gpt-5", 5.0)
        val imageProviders = countingProviders("image", "gpt-image-2", 4.0)
        val videoProviders = countingProviders("video", "veo3.1", 3.0)
        val connectorProviders = countingProviders("connector", "github", 2.0)
        val otherProviders = countingProviders("web-search", "exa", 6.0)
        val breakdown =
            listOf(
                CreditUsageKindBreakdown(Kind.MODEL, 5.0, modelProviders),
                CreditUsageKindBreakdown(Kind.IMAGE, 4.0, imageProviders),
                CreditUsageKindBreakdown(Kind.VIDEO, 3.0, videoProviders),
                CreditUsageKindBreakdown(Kind.CONNECTOR, 2.0, connectorProviders),
                CreditUsageKindBreakdown(Kind.OTHER, 6.0, otherProviders),
            )

        val bars = buildCreditUsageBarSegments(breakdown)
        assertEquals(
            listOf(
                CreditUsageBarSegment(Kind.MODEL, 5.0),
                CreditUsageBarSegment(Kind.IMAGE, 4.0),
                CreditUsageBarSegment(Kind.VIDEO, 3.0),
                CreditUsageBarSegment(Kind.CONNECTOR, 8.0),
            ),
            bars,
        )
        assertEquals(0, modelProviders.iterations)
        assertEquals(0, imageProviders.iterations)
        assertEquals(0, videoProviders.iterations)
        assertEquals(0, connectorProviders.iterations)
        assertEquals(1, otherProviders.iterations)

        buildCreditUsageDisplaySegments(breakdown)
        assertEquals(1, modelProviders.iterations)
        assertEquals(1, imageProviders.iterations)
        assertEquals(1, videoProviders.iterations)
        assertEquals(1, connectorProviders.iterations)
        assertEquals(2, otherProviders.iterations)
    }

    @Test
    fun cacheMetricsMatchWebFormulasAndHandleZeroInput() {
        assertEquals(110_000.0, totalInputTokens(20_000.0, 80_000.0, 10_000.0), 0.001)
        assertEquals(90_000.0, cacheTokens(80_000.0, 10_000.0), 0.001)
        assertEquals(80_000.0 / 110_000.0, cacheHitRate(20_000.0, 80_000.0, 10_000.0)!!, 0.0001)
        assertNull(cacheHitRate(0.0, 0.0, 0.0))
        val formats = ModelUsageNumberFormats(Locale.US)
        assertEquals("—", formats.cacheHitRate(null))
        assertEquals("72.7%", formats.cacheHitRate(80_000.0 / 110_000.0))
        assertEquals("0%", formats.cacheHitRate(0.0))
    }

    @Test
    fun projectUrlAcceptsOnlyCredentialFreeHttpsUrls() {
        val actual = licenseEntry(website = "https://example.com/project").projectUrl?.toString()
        assertEquals("https://example.com/project", actual)
        listOf(
                null,
                "http://example.com/project",
                "https://user:pass@example.com/project",
                "https://user@example.com/project",
                "javascript:alert(1)",
                "not a url",
            )
            .forEach { assertNull(licenseEntry(website = it).projectUrl) }
    }

    @Test
    fun matchesSearchesEveryIndexedAttributionFieldCaseInsensitively() {
        val item =
            licenseEntry(
                name = "Mermaid Native",
                coordinates = listOf("build.raft.mermaid:mermaid-core-android:0.1.21"),
                sources = listOf("Geist.ttf"),
                authors = listOf("Botiverse"),
                copyright = listOf("Copyright © 1991-2026 Unicode, Inc."),
                licenseNames = listOf("Apache-2.0", "Unicode-3.0"),
            )
        listOf(
                "mermaid native",
                "MERMAID-CORE-ANDROID:0.1.21",
                "geist.ttf",
                "botiverse",
                "unicode, inc.",
                "unicode-3.0",
            )
            .forEach { assertTrue(item.matches(it)) }
        assertFalse(item.matches("unmatched-library"))
    }

    private fun licenseEntry(
        name: String = "Example",
        coordinates: List<String> = emptyList(),
        sources: List<String> = emptyList(),
        authors: List<String> = emptyList(),
        copyright: List<String> = emptyList(),
        website: String? = null,
        licenseNames: List<String> = listOf("MIT"),
    ) =
        OpenSourceLicenseEntry(
            id = "id",
            name = name,
            coordinates = coordinates,
            sources = sources,
            version = null,
            authors = authors,
            copyright = copyright,
            website = website,
            licenseNames = licenseNames,
            licenses = listOf("lic"),
            notices = emptyList(),
        )
}

internal class CountingUsageList<T>(private val delegate: List<T>) : List<T> by delegate {
    var iterations = 0
        private set

    override fun iterator(): Iterator<T> {
        iterations++
        return delegate.iterator()
    }

    override fun equals(other: Any?): Boolean {
        val target = if (other is CountingUsageList<*>) other.delegate else other
        return delegate == target
    }

    override fun hashCode(): Int = delegate.hashCode()
}
