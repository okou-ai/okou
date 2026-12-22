package ai.okou.android.settings

import ai.okou.android.OkouCategoricalPalette
import ai.okou.android.OkouColorPalette
import ai.okou.android.resolvePalette
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import java.util.Locale
import kotlin.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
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
        val grants =
            listOf(
                UsagePackCreditGrant(
                    id = "g-zero",
                    grantType = UsagePackGrantType.PURCHASED,
                    amount = 100,
                    remaining = 0,
                    createdAt = "2026-11-01T00:00:00Z",
                    expiresAt = "2026-12-21T00:00:00Z",
                ),
                UsagePackCreditGrant(
                    id = "g-perpetual",
                    grantType = UsagePackGrantType.PURCHASED,
                    amount = 100,
                    remaining = 100,
                    createdAt = "2026-11-01T00:00:00Z",
                    expiresAt = "2130-01-01T00:00:00Z",
                ),
                UsagePackCreditGrant(
                    id = "g-later",
                    grantType = UsagePackGrantType.PURCHASED,
                    amount = 200,
                    remaining = 150,
                    createdAt = "2026-12-01T00:00:00Z",
                    expiresAt = "2027-02-01T00:00:00Z",
                ),
                UsagePackCreditGrant(
                    id = "g-sooner",
                    grantType = UsagePackGrantType.PURCHASED,
                    amount = 100,
                    remaining = 50,
                    createdAt = "2026-11-15T00:00:00Z",
                    expiresAt = "2027-01-10T00:00:00Z",
                ),
            )
        assertEquals(
            Instant.parse("2027-01-10T00:00:00Z"),
            earliestUsagePackExpiry(grants, UsagePackGrantType.PURCHASED, now),
        )
        assertNull(earliestUsagePackExpiry(grants, UsagePackGrantType.BONUS, now))
    }

    @Test
    fun mergeWorkspaceBreakdownDistinguishesTeamAndProTiersAndDropsZero() {
        val merged =
            mergeWorkspaceBreakdownItems(
                listOf(
                    WorkspaceCreditBreakdownItem(
                        WorkspaceBillingCategory.PLAN,
                        "Team",
                        2000.0,
                        "team",
                    ),
                    WorkspaceCreditBreakdownItem(
                        WorkspaceBillingCategory.PLAN,
                        "Pro",
                        350.0,
                        "pro",
                    ),
                    WorkspaceCreditBreakdownItem(
                        WorkspaceBillingCategory.PLAN,
                        "Team extra",
                        500.0,
                        "team",
                    ),
                    WorkspaceCreditBreakdownItem(WorkspaceBillingCategory.FREE, "Free", 0.0, null),
                    WorkspaceCreditBreakdownItem(
                        WorkspaceBillingCategory.PAYASYOUGO,
                        "Top up",
                        400.0,
                        null,
                    ),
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
        val credits =
            listOf(
                UsagePackMemberCredits(
                    memberId = "u1",
                    totalCredits = 860,
                    purchasedCredits = 800,
                    bonusCredits = 60,
                ),
            )
        val merged = mergeMemberCreditBalances(members, credits)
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
    fun buildCreditUsageDisplaySegmentsMovesDataSearchFromOtherToConnectorOnce() {
        val breakdown =
            listOf(
                CreditUsageKindBreakdown(
                    kind = CreditUsageKind.MODEL,
                    credits = 50.0,
                    providers =
                        listOf(
                            CreditUsageProviderBreakdown(
                                provider = "auto",
                                displayName = null,
                                credits = 30.0,
                                usageKinds = listOf(CreditUsageKindCount("model", 30.0)),
                            ),
                            CreditUsageProviderBreakdown(
                                provider = "claude-sonnet-4",
                                displayName = "Claude Sonnet 4",
                                credits = 20.0,
                                usageKinds = listOf(CreditUsageKindCount("model", 20.0)),
                            ),
                        ),
                ),
                CreditUsageKindBreakdown(
                    kind = CreditUsageKind.OTHER,
                    credits = 25.0,
                    providers =
                        listOf(
                            CreditUsageProviderBreakdown(
                                provider = "exa",
                                credits = 15.0,
                                usageKinds = listOf(CreditUsageKindCount("web-search", 15.0)),
                            ),
                            CreditUsageProviderBreakdown(
                                provider = "custom-tool",
                                credits = 10.0,
                                usageKinds = listOf(CreditUsageKindCount("other", 10.0)),
                            ),
                        ),
                ),
            )

        val segments = buildCreditUsageDisplaySegments(breakdown)
        assertEquals(
            listOf(CreditUsageKind.MODEL, CreditUsageKind.OTHER, CreditUsageKind.CONNECTOR),
            segments.map { it.kind },
        )
        assertEquals(50.0, segments[0].credits, 0.001)
        assertEquals(
            CreditUsageDisplayLabel.Managed(CreditUsageManagedLabel.AppName),
            segments[0].rows[0].label,
        )
        assertEquals(CreditUsageDisplayLabel.Name("Claude Sonnet 4"), segments[0].rows[1].label)

        assertEquals(10.0, segments[1].credits, 0.001)
        assertEquals(CreditUsageDisplayLabel.Name("Custom Tool"), segments[1].rows.single().label)

        assertEquals(15.0, segments[2].credits, 0.001)
        assertEquals(
            CreditUsageDisplayLabel.Managed(CreditUsageManagedLabel.DataSearch),
            segments[2].rows.single().label,
        )
    }

    @Test
    fun imageAndVideoUsageAliasesResolveCatalogLabels() {
        val rows =
            buildCreditUsageDisplayRows(
                listOf(
                    CreditUsageDisplayEntry(
                        kind = "image",
                        provider = "nano-banana-3",
                        credits = 10.0,
                    ),
                    CreditUsageDisplayEntry(
                        kind = "image",
                        provider = "seedream-5.5",
                        credits = 20.0,
                    ),
                    CreditUsageDisplayEntry(
                        kind = "image",
                        provider = "flux-3.1-image",
                        credits = 30.0,
                    ),
                    CreditUsageDisplayEntry(
                        kind = "video",
                        provider = "dreamina-seedance-2-5-260628",
                        credits = 40.0,
                    ),
                ),
            )
        assertEquals(
            listOf("Nano Banana 3", "Seedream 5.5", "FLUX 3.1 Image", "Seedance 2.5"),
            rows.map { (it.label as CreditUsageDisplayLabel.Name).value },
        )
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
        val series = buildModelSeries(models, dark = false)
        val breakdown = buildBucketBreakdown(bucket, series)

        assertEquals(listOf("m-1", "m-2", "m-3", "m-4"), breakdown.visible.map { it.modelKey })
        assertEquals("Model One", breakdown.visible[0].label)
        assertEquals("Model Three", breakdown.visible[2].label)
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
                assertTrue(
                    "Labels overlapped in rtl=$rtl: $leftEnd + 8 > $nextStart",
                    leftEnd + 8f <= nextStart,
                )
            }
        }
    }

    @Test
    fun allSeriesColorsMeetNonTextContrastAcrossEveryThemePalette() {
        for (palette in OkouColorPalette.entries) {
            for (dark in listOf(false, true)) {
                val scheme = resolvePalette(palette, dark)
                val series = if (dark) OkouCategoricalPalette.dark else OkouCategoricalPalette.light
                assertEquals(12, series.size)
                for ((index, color) in series.withIndex()) {
                    val onCard = contrastRatio(color, scheme.surfaceContainerLow)
                    val onStrip = contrastRatio(color, scheme.surfaceContainer)
                    assertTrue(
                        "Series $index on $palette (dark=$dark) surfaceContainerLow contrast $onCard < 3.0",
                        onCard >= 3.0,
                    )
                    assertTrue(
                        "Series $index on $palette (dark=$dark) surfaceContainer contrast $onStrip < 3.0",
                        onStrip >= 3.0,
                    )
                }
            }
        }
    }

    @Test
    fun projectUrlAcceptsOnlyCredentialFreeHttpsUrls() {
        assertEquals(
            "https://example.com/project",
            licenseEntry(website = "https://example.com/project").projectUrl?.toString(),
        )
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

    private fun contrastRatio(foreground: Color, background: Color): Double {
        val l1 = foreground.luminance().toDouble()
        val l2 = background.luminance().toDouble()
        val lighter = maxOf(l1, l2)
        val darker = minOf(l1, l2)
        return (lighter + 0.05) / (darker + 0.05)
    }
}
