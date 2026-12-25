package ai.okou.android.settings

import ai.okou.android.OkouCategoricalPalette
import ai.okou.android.settings.CreditUsageDisplayLabel as UsageLabel
import ai.okou.android.settings.CreditUsageKind as Kind
import ai.okou.android.settings.UsagePackGrantType as GrantType
import java.util.Locale
import kotlin.time.Instant
import org.junit.Assert.*
import org.junit.Test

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
    fun earliestUsagePackExpiryPicksSoonestRemainingNonPerpetualGrant() {
        val now = Instant.parse("2026-12-20T00:00:00Z").toEpochMilliseconds()
        fun grant(id: String, amount: Long, remaining: Long, createdAt: String, expiresAt: String) =
            UsagePackCreditGrant(id, GrantType.PURCHASED, amount, remaining, createdAt, expiresAt)
        val grants =
            listOf(
                grant("g-zero", 100, 0, "2026-11-01T00:00:00Z", "2026-12-21T00:00:00Z"),
                grant("g-perpetual", 100, 100, "2026-11-01T00:00:00Z", "2130-01-01T00:00:00Z"),
                grant("g-later", 200, 150, "2026-12-01T00:00:00Z", "2027-02-01T00:00:00Z"),
                grant("g-sooner", 100, 50, "2026-11-15T00:00:00Z", "2027-01-10T00:00:00Z"),
            )
        val expected = Instant.parse("2027-01-10T00:00:00Z")
        assertEquals(expected, earliestUsagePackExpiry(grants, GrantType.PURCHASED, now))
        assertNull(earliestUsagePackExpiry(grants, GrantType.BONUS, now))
    }

    @Test
    fun mergeWorkspaceBreakdownDistinguishesTeamAndProTiersAndDropsZero() {
        fun item(
            category: WorkspaceBillingCategory,
            label: String,
            credits: Double,
            tier: String? = null,
        ) = WorkspaceCreditBreakdownItem(category, label, credits, tier)
        val merged =
            mergeWorkspaceBreakdownItems(
                listOf(
                    item(WorkspaceBillingCategory.PLAN, "Team", 2000.0, "team"),
                    item(WorkspaceBillingCategory.PLAN, "Pro", 350.0, "pro"),
                    item(WorkspaceBillingCategory.PLAN, "Team extra", 500.0, "team"),
                    item(WorkspaceBillingCategory.FREE, "Free", 0.0),
                    item(WorkspaceBillingCategory.PAYASYOUGO, "Top up", 400.0),
                ),
            )
        assertEquals(3, merged.size)
        assertEquals(WorkspaceBillingCategory.PLAN to "team", merged[0].category to merged[0].tier)
        assertEquals(2500.0, merged[0].credits, 0.001)
        assertEquals(WorkspaceBillingCategory.PLAN to "pro", merged[1].category to merged[1].tier)
        assertEquals(350.0, merged[1].credits, 0.001)
        assertEquals(WorkspaceBillingCategory.PAYASYOUGO, merged[2].category)
        assertEquals(400.0, merged[2].credits, 0.001)
    }

    @Test
    fun mergeMemberCreditBalancesIncludesZeroBalanceMembersAndDeduplicatesEmail() {
        val members =
            listOf(
                WorkspaceMemberProfile("u1", "alex@okou.ai", "Alex", "Chen"),
                WorkspaceMemberProfile("u2", "sam@okou.ai", null, null),
            )
        val merged =
            mergeMemberCreditBalances(
                members,
                listOf(
                    UsagePackMemberCredits(
                        memberId = "u1",
                        totalCredits = 860,
                        purchasedCredits = 800,
                        bonusCredits = 60,
                    ),
                ),
            )
        assertEquals(2, merged.size)
        assertEquals("Alex Chen", merged[0].displayName)
        assertEquals("alex@okou.ai", merged[0].secondaryEmail)
        assertEquals(860L, merged[0].totalCredits)
        assertEquals("sam@okou.ai", merged[1].displayName)
        assertNull(merged[1].secondaryEmail)
        assertEquals(0L, merged[1].totalCredits)
        assertEquals("A", memberMonogramInitial(merged[0].displayName, "alex@okou.ai"))
        assertEquals("S", memberMonogramInitial(merged[1].displayName, "sam@okou.ai"))
    }

    @Test
    fun memberMonogramInitialPreservesGraphemesAndFallsBackToEmailOrQuestionMark() {
        assertEquals("𠮷", memberMonogramInitial("𠮷田", "ada@okou.ai"))
        assertEquals("𐐀", memberMonogramInitial("𐐨 Studio", "ada@okou.ai"))
        assertEquals("E\u0301", memberMonogramInitial("e\u0301lan", "ada@okou.ai"))
        assertEquals("ß", memberMonogramInitial("ßeta", "ada@okou.ai"))
        assertEquals("A", memberMonogramInitial("  ada ", "zoe@okou.ai"))
        assertEquals("E\u0301", memberMonogramInitial("   ", "  e\u0301lan@okou.ai "))
        assertEquals("𠮷", memberMonogramInitial("", "  𠮷@okou.ai "))
        assertEquals("ß", memberMonogramInitial("   ", "ßeta@okou.ai"))
        assertEquals("?", memberMonogramInitial("   ", "   "))
        assertEquals("?", memberMonogramInitial("", ""))
    }

    @Test
    fun buildCreditUsageDisplaySegmentsMovesDataSearchFromOtherToConnectorOnce() {
        fun provider(id: String, credits: Double, kind: String, displayName: String? = null) =
            CreditUsageProviderBreakdown(
                id,
                displayName,
                credits,
                listOf(CreditUsageKindCount(kind, credits)),
            )
        val breakdown =
            listOf(
                CreditUsageKindBreakdown(
                    Kind.MODEL,
                    50.0,
                    listOf(
                        provider("auto", 30.0, "model"),
                        provider("claude-sonnet-4", 20.0, "model", "Claude Sonnet 4"),
                    ),
                ),
                CreditUsageKindBreakdown(
                    Kind.OTHER,
                    25.0,
                    listOf(
                        provider("exa", 15.0, "web-search"),
                        provider("custom-tool", 10.0, "other"),
                    ),
                ),
            )

        val segments = buildCreditUsageDisplaySegments(breakdown)
        assertEquals(listOf(Kind.MODEL, Kind.OTHER, Kind.CONNECTOR), segments.map { it.kind })
        assertEquals(50.0, segments[0].credits, 0.001)
        assertEquals(UsageLabel.Managed(CreditUsageManagedLabel.AppName), segments[0].rows[0].label)
        assertEquals(UsageLabel.Name("Claude Sonnet 4"), segments[0].rows[1].label)

        assertEquals(10.0, segments[1].credits, 0.001)
        assertEquals(UsageLabel.Name("Custom Tool"), segments[1].rows.single().label)

        assertEquals(15.0, segments[2].credits, 0.001)
        val expected = UsageLabel.Managed(CreditUsageManagedLabel.DataSearch)
        assertEquals(expected, segments[2].rows.single().label)
    }

    @Test
    fun buildCreditUsageBarSegmentsMatchesDisplaySegmentsAcrossTransfersAndEmptyCases() {
        fun provider(
            id: String,
            credits: Double,
            vararg usageKinds: Pair<String, Double>,
            displayName: String? = null,
        ) =
            CreditUsageProviderBreakdown(
                provider = id,
                displayName = displayName,
                credits = credits,
                usageKinds =
                    usageKinds.map { (kind, amount) -> CreditUsageKindCount(kind, amount) },
            )

        val cases =
            listOf(
                emptyList(),
                listOf(CreditUsageKindBreakdown(Kind.VIDEO, 0.0, emptyList())),
                listOf(
                    CreditUsageKindBreakdown(
                        Kind.OTHER,
                        8.0,
                        listOf(provider("legacy-tool", 8.0)),
                    ),
                ),
                listOf(
                    CreditUsageKindBreakdown(
                        Kind.OTHER,
                        15.0,
                        listOf(provider("exa", 15.0, "web-search" to 15.0)),
                    ),
                ),
                listOf(
                    CreditUsageKindBreakdown(
                        Kind.MODEL,
                        50.0,
                        listOf(
                            provider("auto", 30.0, "model" to 30.0),
                            provider(
                                "claude-sonnet-4",
                                20.0,
                                "model" to 20.0,
                                displayName = "Claude Sonnet 4",
                            ),
                        ),
                    ),
                    CreditUsageKindBreakdown(
                        Kind.IMAGE,
                        12.0,
                        listOf(provider("gpt-image-2", 12.0, "image" to 12.0)),
                    ),
                    CreditUsageKindBreakdown(
                        Kind.OTHER,
                        25.0,
                        listOf(
                            provider("exa", 15.0, "web-search/exa" to 15.0),
                            provider("custom-tool", 10.0, "other" to 10.0),
                        ),
                    ),
                    CreditUsageKindBreakdown(
                        Kind.CONNECTOR,
                        5.0,
                        listOf(provider("github", 5.0, "connector" to 5.0)),
                    ),
                ),
            )

        for (breakdown in cases) {
            val expected =
                buildCreditUsageDisplaySegments(breakdown).map {
                    CreditUsageBarSegment(it.kind, it.credits)
                }
            assertEquals(expected, buildCreditUsageBarSegments(breakdown))
        }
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
    fun imageAndVideoUsageAliasesResolveCatalogLabels() {
        val creditUsageDisplayEntries =
            listOf(
                CreditUsageDisplayEntry("image", "nano-banana-3", null, 10.0),
                CreditUsageDisplayEntry("image", "seedream-5.5", null, 20.0),
                CreditUsageDisplayEntry("image", "flux-3.1-image", null, 30.0),
                CreditUsageDisplayEntry("video", "dreamina-seedance-2-5-260628", null, 40.0),
            )
        val rows = buildCreditUsageDisplayRows(creditUsageDisplayEntries)
        val expected = listOf("Nano Banana 3", "Seedream 5.5", "FLUX 3.1 Image", "Seedance 2.5")
        assertEquals(expected, rows.map { (it.label as UsageLabel.Name).value })
    }

    @Test
    fun cacheMetricsMatchWebFormulasAndHandleZeroInput() {
        assertEquals(110_000.0, totalInputTokens(20_000.0, 80_000.0, 10_000.0), 0.001)
        assertEquals(90_000.0, cacheTokens(80_000.0, 10_000.0), 0.001)
        assertEquals(80_000.0 / 110_000.0, cacheHitRate(20_000.0, 80_000.0, 10_000.0)!!, 0.0001)
        assertNull(cacheHitRate(0.0, 0.0, 0.0))
        assertEquals("—", formatCacheHitRate(null, Locale.US))
        assertEquals("72.7%", formatCacheHitRate(80_000.0 / 110_000.0, Locale.US))
        assertEquals("0%", formatCacheHitRate(0.0, Locale.US))
    }

    @Test
    fun niceYAxisComputesCleanTicksCoveringMaxValue() {
        assertEquals(NiceYAxis(0.0, listOf(0.0)), computeNiceYAxis(0.0))

        val tiny = computeNiceYAxis(2.0)
        assertEquals(listOf(0.0, 1.0, 2.0, 3.0), tiny.ticks)
        assertEquals(3.0, tiny.max, 0.001)

        // Small counts stay on whole-integer steps instead of 2.5 (which would round to 0, 3, 5,
        // 8).
        val small = computeNiceYAxis(7.0)
        assertEquals(listOf(0.0, 5.0, 10.0, 15.0), small.ticks)
        assertEquals(15.0, small.max, 0.001)

        val medium = computeNiceYAxis(12_400.0)
        assertEquals(listOf(0.0, 5_000.0, 10_000.0, 15_000.0), medium.ticks)
        assertEquals(15_000.0, medium.max, 0.001)

        for (sample in
            listOf(1.0, 3.0, 6.0, 7.0, 8.0, 9.0, 15.0, 24.0, 70.0, 700.0, 12_400.0, 1_200_000.0)) {
            val axis = computeNiceYAxis(sample)
            assertEquals(4, axis.ticks.size)
            assertTrue("Expected max >= $sample, got ${axis.max}", axis.max >= sample)
            assertEquals(0.0, axis.ticks.first(), 0.001)
            assertEquals(axis.max, axis.ticks.last(), 0.001)
            val step = axis.ticks[1] - axis.ticks[0]
            assertEquals("Expected integer step for $sample", kotlin.math.floor(step), step, 0.0)
            for (i in 1 until axis.ticks.size) {
                assertEquals(step, axis.ticks[i] - axis.ticks[i - 1], 0.0)
            }
        }
    }

    @Test
    fun bucketBreakdownShowsTopFourModelsAndAggregatesOverflow() {
        val bucket =
            ModelUsageBucket(
                bucketStart = "2026-12-13T09:00:00.000Z",
                bucketKey = "b0",
                label = "09:00",
                totalTokens = 2100.0,
                requests = 10.0,
                byModel =
                    listOf(
                        bucketModel("m-zero", 0.0),
                        bucketModel("m-5", 150.0),
                        bucketModel("m-1", 800.0),
                        bucketModel("m-6", 50.0),
                        bucketModel("m-3", 400.0),
                        bucketModel("m-2", 500.0),
                        bucketModel("m-4", 200.0),
                    ),
            )
        val models =
            listOf(
                modelSummary("m-1", "Model One", 800.0),
                modelSummary("m-2", "Model Two", 500.0),
                modelSummary("m-3", "Model Three", 400.0),
                modelSummary("m-4", "Model Four", 200.0),
                modelSummary("m-5", "Model Five", 150.0),
                modelSummary("m-6", "Model Six", 50.0),
                modelSummary("m-zero", "Model Zero", 0.0),
            )
        val breakdown = buildBucketBreakdown(bucket, buildModelSeries(models, dark = false))

        assertEquals(listOf("m-1", "m-2", "m-3", "m-4"), breakdown.visible.map { it.modelKey })
        assertEquals("Model One", breakdown.visible[0].label)
        assertEquals("Model Three", breakdown.visible[2].label)
        assertEquals(12, OkouCategoricalPalette.light.size)
        assertEquals(12, OkouCategoricalPalette.dark.size)
        assertEquals(OkouCategoricalPalette.light[0], breakdown.visible[0].color)
        assertEquals(2, breakdown.overflowCount)
        assertEquals(200.0, breakdown.overflowTokens, 0.001)
    }

    @Test
    fun bucketCacheHitRateAggregatesAcrossModels() {
        val bucket =
            ModelUsageBucket(
                bucketStart = "2026-12-13T09:00:00.000Z",
                bucketKey = "b0",
                label = "09:00",
                totalTokens = 1000.0,
                requests = 2.0,
                byModel =
                    listOf(
                        ModelUsageBucketModel(
                            modelKey = "a",
                            totalTokens = 600.0,
                            inputTokens = 100.0,
                            outputTokens = 100.0,
                            cacheReadTokens = 300.0,
                            cacheWriteTokens = 100.0,
                            requests = 1.0,
                        ),
                        ModelUsageBucketModel(
                            modelKey = "b",
                            totalTokens = 400.0,
                            inputTokens = 200.0,
                            outputTokens = 100.0,
                            cacheReadTokens = 100.0,
                            cacheWriteTokens = 0.0,
                            requests = 1.0,
                        ),
                    ),
            )
        // totalInput = (100+300+100) + (200+100+0) = 800; cacheRead = 400 -> 50%
        assertEquals(0.5, bucket.cacheHitRate()!!, 0.0001)
    }

    @Test
    fun xAxisLabelLayoutNeverOverlapsUnderEdgeClampingInLtrOrRtl() {
        val widths = List(6) { 70f }
        for (rtl in listOf(false, true)) {
            val placed =
                layoutXAxisLabels(
                    labelWidthsPx = widths,
                    plotLeftPx = 20f,
                    plotRightPx = 260f,
                    minGapPx = 8f,
                    rtl = rtl,
                )
            assertTrue("Expected at least two labels (rtl=$rtl)", placed.size >= 2)
            val ordered = placed.sortedBy { it.leftPx }
            for (i in 0 until ordered.lastIndex) {
                val leftEnd = ordered[i].leftPx + widths[ordered[i].index]
                val nextStart = ordered[i + 1].leftPx
                val diagnostic = "Labels overlapped in rtl=$rtl: $leftEnd + 8 > $nextStart"
                assertTrue(diagnostic, leftEnd + 8f <= nextStart)
            }
        }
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

    @Test
    fun parseRejectsInvalidEmptyDuplicateMissingLicenseAndDanglingTextCatalogs() {
        fun entryJson(
            id: String,
            name: String = "A",
            licenses: String = """["k"]""",
            licenseNames: String = """["MIT"]""",
            notices: String = "[]",
        ) =
            """{"id":"$id","name":"$name","coordinates":[],"sources":["s"],"version":null,"authors":[],"copyright":[],"website":null,"licenseNames":$licenseNames,"licenses":$licenses,"notices":$notices}"""

        val valid =
            """{"entries":[{"id":"entry-1","name":"Example","coordinates":["example:lib:1.0"],"sources":[],"version":"1.0","authors":["Author"],"copyright":["Copyright 2026 Author"],"website":"https://example.com","licenseNames":["MIT"],"licenses":["lic-1"],"notices":["not-1"]}],"texts":{"lic-1":"MIT text","not-1":"Notice text"}}"""
        val parsed = parseOpenSourceLicenseCatalog(valid)
        assertEquals(parsed, parseOpenSourceLicenseCatalog(valid.byteInputStream()))
        assertEquals(1, parsed.entries.size)
        assertEquals("MIT text", parsed.texts["lic-1"])

        val invalidPayloads =
            listOf(
                "not json",
                """{"entries": [], "texts": {}}""",
                """{"entries":[${entryJson("dup", "A")},${entryJson("dup", "B")}],"texts":{"k":"text"}}""",
                """{"entries":[${entryJson("empty-lic", licenses = "[]", licenseNames = "[]")}],"texts":{}}""",
                """{"entries":[${entryJson("dangling-lic", licenses = """["missing"]""")}],"texts":{}}""",
                """{"entries":[${entryJson("dangling-notice", notices = """["missing"]""")}],"texts":{"k":"text"}}""",
            )
        for (payload in invalidPayloads) {
            assertThrows(IllegalArgumentException::class.java) {
                parseOpenSourceLicenseCatalog(payload)
            }
        }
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

    private fun modelSummary(key: String, label: String, total: Double) =
        ModelUsageModelSummary(
            modelKey = key,
            label = label,
            totalTokens = total,
            inputTokens = total,
            outputTokens = 0.0,
            cacheReadTokens = 0.0,
            cacheWriteTokens = 0.0,
            requests = if (total > 0.0) 1.0 else 0.0,
        )

    private fun bucketModel(key: String, total: Double) =
        ModelUsageBucketModel(
            modelKey = key,
            totalTokens = total,
            inputTokens = total,
            outputTokens = 0.0,
            cacheReadTokens = 0.0,
            cacheWriteTokens = 0.0,
            requests = if (total > 0.0) 1.0 else 0.0,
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
