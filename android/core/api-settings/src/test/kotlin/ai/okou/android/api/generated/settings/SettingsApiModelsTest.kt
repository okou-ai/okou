package ai.okou.android.api.generated.settings

import ai.okou.android.api.generated.CanonicalOptional
import ai.okou.android.api.generated.CanonicalTrue
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsApiModelsTest {
    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = true
        encodeDefaults = false
    }

    @Test
    fun subscriptionCreditsPreservesAbsentExplicitNullAndPresentBalance() {
        val base =
            """{"id":"sub-1","type":"codex-oauth-token","framework":"codex","isActive":true,"createdAt":"2026-12-18T00:00:00Z","updatedAt":"2026-12-18T00:00:00Z","needsReconnect":false,"lastRefreshErrorCode":null"""
        val absent = json.decodeFromString<RecoverySubscriptionsSubscriptionsItem>("$base}")
        assertEquals(CanonicalOptional.Absent, absent.subscriptionCredits)

        val explicitNull =
            json.decodeFromString<RecoverySubscriptionsSubscriptionsItem>(
                """$base,"subscriptionCredits":null}""",
            )
        assertEquals(CanonicalOptional.Present(null), explicitNull.subscriptionCredits)

        val present =
            json.decodeFromString<RecoverySubscriptionsSubscriptionsItem>(
                """$base,"subscriptionCredits":{"balance":125.5,"unlimited":false}}""",
            )
        assertEquals(
            CanonicalOptional.Present(
                RecoverySubscriptionsSubscriptionsItemSubscriptionCredits(125.5, false),
            ),
            present.subscriptionCredits,
        )
    }

    @Test
    fun subscriptionTokenUsageQueryEncodesAllRangesAndTimezone() {
        assertEquals(
            mapOf("range" to "today", "tz" to "Asia/Shanghai"),
            SubscriptionTokenUsageQuery(SubscriptionTokenUsageQueryRange.TODAY, "Asia/Shanghai")
                .toQueryParameters(),
        )
        assertEquals(
            mapOf("range" to "billingPeriod", "tz" to "UTC"),
            SubscriptionTokenUsageQuery(SubscriptionTokenUsageQueryRange.BILLINGPERIOD, "UTC")
                .toQueryParameters(),
        )
    }

    @Test
    fun settingsWireEnumsAndDeletedFeatureSwitchesRoundTrip() {
        val deleted = json.decodeFromString<DeletedFeatureSwitches>("""{"deleted":true}""")
        assertEquals(CanonicalTrue, deleted.deleted)

        val reset = json.decodeFromString<ResetSubscriptionResult>("""{"outcome":"noCredit"}""")
        assertEquals(ResetSubscriptionResultOutcome.NOCREDIT, reset.outcome)

        val email =
            json.decodeFromString<EmailSubscription>(
                """{"subscribed":true,"email":"test@example.com","deliveryStatus":"no-email"}""",
            )
        assertEquals(EmailSubscriptionDeliveryStatus.NO_EMAIL, email.deliveryStatus)

        val update =
            UpdatePreferencesRequest(
                locale = UpdatePreferencesRequestLocale.ZH_HANT,
                forYouCoverId = CanonicalOptional.Present(null),
            )
        assertEquals(
            """{"locale":"zh-Hant","forYouCoverId":null}""",
            json.encodeToString(UpdatePreferencesRequest.serializer(), update),
        )
    }

    @Test
    fun builtInToolCatalogRetainsDefaultModelAndPlanGating() {
        assertTrue(imageToolOptions.any { it.id == defaultImageToolModel })
        assertTrue(publicImageToolOptions.isNotEmpty())
        assertTrue(imageToolOptions.size >= publicImageToolOptions.size)
        assertFalse(imageToolPaidModelsAllowed(null))
        assertFalse(imageToolPaidModelsAllowed("limited-free-1"))
        assertTrue(imageToolPaidModelsAllowed("pro-monthly-1"))
        assertNull(imageToolOptions.firstOrNull { it.id == "non-existent" })
    }
}
