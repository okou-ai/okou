package ai.okou.android.settings

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.ApiTransport
import ai.okou.android.api.generated.CanonicalOptional
import ai.okou.android.api.generated.settings.SettingsApi
import ai.okou.android.api.generated.settings.dataRouterProtocolVersion
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.instructions.InstructionsDraft
import ai.okou.android.jsonResponse
import ai.okou.android.preferences.CachedMemberPreferences
import ai.okou.android.preferences.MemberColorTheme
import ai.okou.android.preferences.MemberLocale
import ai.okou.android.preferences.MemberPreferencesUpdate
import ai.okou.android.preferences.MemberTheme
import ai.okou.android.requireRequest
import ai.okou.android.withMockApiTransport
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsServiceTest {
    private val identity = WorkspaceIdentity("https://api.example/", "user-a", "session-a", "org-a")

    @Test
    fun canonicalWorkspaceSettingsServiceExercisesModelsToolsEmailSwitchesAndBillingRoutes() =
        runBlocking {
            withSettingsService { server, service, _ ->
                server.enqueueJson(
                    USER_MODELS_JSON,
                    DEFAULT_MODEL_PREF_JSON,
                    """{"disabledTools":["web-search"]}""",
                    """{"toolId":"web-search","disabled":false}""",
                    DEFAULT_MODEL_PREF_JSON,
                    """{"subscribed":true,"email":"a@okou.ai","deliveryStatus":"available"}""",
                    """{"subscribed":false}""",
                    """{"enabled":["_debug","usageSubscriptionTokens"]}""",
                    """{"items":[{"key":"_debug","enabled":true,"maintainer":"dev@okou.ai","description":"Debug mode","rolloutStage":"internal"}]}""",
                    """{"effectiveSwitches":{"_debug":false}}""",
                    """{"deleted":true}""",
                    USAGE_PACK_JSON,
                    BILLING_JSON,
                    BILLING_JSON,
                    """{"subscriptions":[$SUBSCRIPTION_JSON]}""",
                    SUBSCRIPTION_JSON,
                    USAGE_JSON,
                    CREDIT_USAGE_RECORD_JSON,
                    CREDIT_USAGE_MEMBERS_JSON,
                    """{"id":"acct-1","isActive":true}""",
                    """{"outcome":"reset"}""",
                )

                val catalog = service.userModels()
                assertEquals("gpt-5", catalog.preference.selectedModel)
                assertEquals(ModelProvider.CODEX, catalog.models.single().provider)
                assertEquals(ModelEffort.HIGH, catalog.models.single().defaultEffort)

                val savedModel =
                    service.updateDefaultModelPreference(
                        DefaultModelPreferenceUpdate(
                            selectedModel = "gpt-5",
                            serviceTier = ModelServiceTier.PRIORITY,
                            modelSettingsPatch = ModelSettingsPatch("gpt-5", ModelEffort.HIGH),
                        ),
                    )
                assertEquals(ModelServiceTier.PRIORITY, savedModel.serviceTier)

                val tools = service.builtInTools
                assertEquals(setOf("web-search"), tools.disabledTools())
                assertTrue(tools.setEnabled("web-search", true))
                assertEquals("gpt-image-2", tools.selectImageModel("gpt-image-2"))

                val email = service.emailSubscription()
                assertTrue(email.subscribed)
                assertEquals(EmailDeliveryStatus.AVAILABLE, email.deliveryStatus)
                assertFalse(service.updateEmailSubscription(false).subscribed)

                assertEquals(
                    listOf("_debug", "usageSubscriptionTokens"),
                    service.featureSwitches().enabled,
                )
                val lab = service.labFeatureSwitches()
                assertEquals(
                    FeatureSwitchRolloutStage.INTERNAL,
                    lab.items.single().rolloutStage,
                )
                assertEquals(
                    mapOf("_debug" to false),
                    service.updateFeatureSwitches(mapOf("_debug" to false)).effectiveSwitches,
                )
                service.resetFeatureSwitches()

                val pack = service.usagePackCredits()
                assertEquals(500L, pack.personal.totalCredits)
                assertEquals(1, pack.personal.creditGrants.size)
                assertEquals(
                    UsagePackGrantType.PURCHASED,
                    pack.personal.creditGrants.single().grantType,
                )
                assertEquals("member-1", pack.memberCredits?.single()?.memberId)

                val billing = service.recoveryBilling()
                assertEquals(42.5, billing.credits, 0.001)
                assertEquals("pro", billing.planKey)
                assertEquals("pro", billing.tier)
                assertFalse(billing.restrictedBuiltInModels)
                assertEquals(true, billing.autoRecharge?.enabled)
                assertEquals(1000.0, billing.autoRecharge?.threshold ?: 0.0, 0.001)
                assertEquals(1, billing.creditGrants.size)
                assertEquals(15L, billing.creditGrants.single().overdraftApplied)
                assertEquals(
                    WorkspaceBillingCategory.PLAN,
                    billing.creditBreakdown.single().category,
                )
                assertTrue(tools.paidImageModelsAvailable())

                val subs = service.recoverySubscriptions()
                assertEquals("acct-1", subs.subscriptions.single().id)
                assertEquals(
                    ModelAccountType.CODEX_OAUTH_TOKEN,
                    subs.subscriptions.single().type,
                )

                val personalSub = service.personalSubscription("acct-1")
                assertEquals("acct-1", personalSub.id)
                assertTrue(personalSub.subscriptionCredits is CanonicalOptional.Present)

                val usage = service.subscriptionTokenUsage(ModelUsageRange.Last7Days, "UTC")
                assertEquals(ModelUsageGranularity.DAY, usage.granularity)
                assertEquals(1000.0, usage.totals.totalTokens, 0.001)

                val record =
                    service.usageRecord(ModelUsageRange.Today, "UTC", page = 1, pageSize = 20)
                assertEquals(12.5, record.totalCredits, 0.001)
                assertEquals("thread-1", record.rows.single().threadId)
                assertEquals(
                    CreditUsageKind.MODEL,
                    record.rows.single().breakdown.single().kind,
                )

                val membersUsage = service.usageMembers(ModelUsageRange.BillingPeriod, "UTC")
                assertEquals("user-1", membersUsage.members.single().userId)
                assertEquals(12.5, membersUsage.members.single().creditsCharged, 0.001)

                val activated = service.activateModelAccount("acct-1")
                assertEquals("acct-1", activated.id)
                assertEquals(true, activated.isActive)

                val reset = service.resetSubscription("acct-1", "idem-1")
                assertEquals(SubscriptionResetOutcome.RESET, reset.outcome)

                val requests = List(server.requestCount) { server.requireRequest() }
                assertEquals(
                    listOf(
                        "GET /api/v2/models",
                        "PUT /api/user-model-preference",
                        "GET /api/paid-tools",
                        "PATCH /api/paid-tools/web-search",
                        "PATCH /api/user-model-preference",
                        "GET /api/preferences/email-subscription",
                        "PUT /api/preferences/email-subscription",
                        "GET /api/feature-switches/enabled",
                        "GET /api/feature-switches/lab",
                        "POST /api/feature-switches",
                        "DELETE /api/feature-switches",
                        "GET /api/billing/usage-pack-credits",
                        "GET /api/billing/status",
                        "GET /api/billing/status",
                        "GET /api/me/3rd-party-subscriptions",
                        "GET /api/me/subscriptions/acct-1",
                        "GET /api/usage/subscription-tokens?range=7d&tz=UTC",
                        "GET /api/usage/record?page=1&pageSize=20&scope=mine&range=today&tz=UTC",
                        "GET /api/usage/members?range=billingPeriod&tz=UTC",
                        "POST /api/me/model-provider-accounts/acct-1/activate",
                        "POST /api/me/model-provider-accounts/acct-1/subscription-reset",
                    ),
                    requests.map { "${it.method} ${it.path}" },
                )
            }
        }

    @Test
    fun proactivePreferencesInstructionsAndUserPreferencesRoutesWorkThroughSharedSettingsApi() =
        runBlocking {
            withSettingsService { server, service, transport ->
                // Proactive (6), feature switches root GET (1), instructions (3), user prefs (409 +
                // 2).
                server.enqueueJson(
                    """{"status":"enabled","enabled":true,"unavailableReason":null}""",
                    """{"status":"paused","enabled":false,"unavailableReason":null}""",
                    """{"suggestions":true,"whatsNew":true,"offers":false,"systemUpdates":true}""",
                    """{"enabled":true,"status":"enabled","unavailableReason":null}""",
                    """{"enabled":false,"status":"paused","unavailableReason":null}""",
                    """{"suggestions":true,"whatsNew":false,"offers":false,"systemUpdates":true}""",
                    """{"effectiveSwitches":{"beta":true}}""",
                    """{"orgId":"org-a","userId":"user-a","content":"Hello","updatedAt":"2026-12-18T00:00:00Z","version":"v1"}""",
                    """{"orgId":"org-a","userId":"user-a","content":"Updated","updatedAt":"2026-12-18T00:01:00Z","version":"v2"}""",
                    """{"orgId":"org-other","userId":"user-a","content":"Foreign","updatedAt":"2026-12-18T00:02:00Z","version":"v3"}""",
                )
                server.enqueue(
                    jsonResponse("""{"error":{"code":"UNINITIALIZED","message":"Init"}}""")
                        .setResponseCode(409),
                )
                server.enqueueJson(USER_PREFERENCES_JSON, USER_PREFERENCES_DARK_JSON)

                val proactive = service.proactivePreferences
                val brief =
                    proactive.read(
                        ProactiveSetting.MorningBrief,
                        authorized = { true },
                        sources = proactive::readFeedSources,
                    )
                assertEquals(ProactiveStatus.Enabled, brief?.status)
                assertEquals(
                    ProactiveStatus.Paused,
                    proactive.update(ProactiveSetting.MorningBrief, false).status,
                )
                val feedSources = proactive.readFeedSources()
                assertTrue(feedSources.suggestions)
                val suggestions =
                    proactive.read(
                        ProactiveSetting.Suggestions,
                        authorized = { true },
                        sources = { feedSources },
                    )
                assertEquals(true, suggestions?.cardsEnabled)
                assertEquals(
                    false,
                    proactive.update(ProactiveSetting.Suggestions, false).enabled,
                )
                assertEquals(
                    false,
                    proactive.update(ProactiveSetting.WhatsNew, false).enabled,
                )

                val rawApi = transport.createService<SettingsApi>()
                assertEquals(
                    mapOf("beta" to true),
                    transport.read(rawApi) { featureSwitches(it) }.effectiveSwitches,
                )

                val instructions = service.personalInstructions(identity)
                assertEquals("Hello", instructions.personalInstructions().content)
                assertEquals(
                    "v2",
                    instructions.updatePersonalInstructions("Updated", "v1").version,
                )
                val mismatch = runCatching {
                    instructions.personalInstructions()
                }
                    .exceptionOrNull()
                assertTrue(mismatch is ApiFailure.IncompatibleResponse)

                val prefs =
                    service.memberPreferences(
                        locale = MemberLocale.ZH_HANS,
                        timezone = "Asia/Shanghai",
                    )
                val initialized = prefs.preferences()
                assertEquals(MemberLocale.ZH_HANS, initialized.locale)
                assertEquals("Asia/Shanghai", initialized.timezone)
                val updated =
                    prefs.updatePreferences(MemberPreferencesUpdate(theme = MemberTheme.DARK))
                assertEquals(MemberTheme.DARK, updated.theme)

                val requests = List(server.requestCount) { server.requireRequest() }
                assertEquals(
                    listOf(
                        "GET /api/preferences/morning-brief",
                        "PUT /api/preferences/morning-brief",
                        "GET /api/feed/sources",
                        "GET /api/preferences/proactive-suggestions",
                        "PUT /api/preferences/proactive-suggestions/with-feed",
                        "PATCH /api/feed/sources",
                        "GET /api/feature-switches",
                        "GET /api/instructions",
                        "PUT /api/instructions",
                        "GET /api/instructions",
                        "GET /api/user-preferences",
                        "POST /api/user-preferences/initialize",
                        "POST /api/user-preferences",
                    ),
                    requests.map { "${it.method} ${it.path}" },
                )
            }
        }

    @Test
    fun persistedSettingsJsonFormatsDecodeLosslesslyIntoDomainModels() {
        // 1. CachedMemberPreferences
        val cachedPrefs =
            Json.decodeFromString<CachedMemberPreferences>(
                """{"theme":"dark","colorTheme":"golden-hour","locale":"zh-Hans","timezone":"Asia/Shanghai"}""",
            )
        assertEquals(MemberTheme.DARK, cachedPrefs.theme)
        assertEquals(MemberColorTheme.GOLDEN_HOUR, cachedPrefs.colorTheme)
        assertEquals(MemberLocale.ZH_HANS, cachedPrefs.locale)

        // 2. InstructionsDraft
        val instructionsDraft =
            Json.decodeFromString<InstructionsDraft>(
                """{"content":"Edited","base":{"orgId":"org-a","userId":"user-a","content":"Old","updatedAt":"2026-12-18T00:00:00Z","version":"v1"},"attempted":true}""",
            )
        assertEquals("v1", instructionsDraft.base.version)
        assertTrue(instructionsDraft.attempted)

        // 3. DefaultModelRecord
        val modelRecord =
            Json.decodeFromString<DefaultModelRecord>(
                """{"confirmed":{"selectedModel":"gpt-5","serviceTier":"priority","modelSettings":{"gpt-5":{"effort":"xhigh"}},"selectedImageModel":"gpt-image-2"},"lastRefreshMillis":1234,"confirmedLabel":"GPT-5"}""",
            )
        assertEquals("gpt-5", modelRecord.confirmed.selectedModel)
        assertEquals(ModelServiceTier.PRIORITY, modelRecord.confirmed.serviceTier)
        assertEquals(ModelEffort.XHIGH, modelRecord.confirmed.modelSettings["gpt-5"]?.effort)

        // 4. WorkspaceSettingsCache strict Json entries
        val email =
            Json.decodeFromString(
                ConfirmedSetting.serializer(EmailSubscription.serializer()),
                """{"value":{"subscribed":true,"email":"a@okou.ai","deliveryStatus":"no-email"},"readAt":10}""",
            )
        assertEquals(EmailDeliveryStatus.NO_EMAIL, email.value.deliveryStatus)

        val pack =
            Json.decodeFromString(
                ConfirmedSetting.serializer(UsagePackCredits.serializer()),
                """{"value":{"totalCredits":30,"purchasedCredits":20,"bonusCredits":10},"readAt":20}""",
            )
        assertEquals(30L, pack.value.totalCredits)

        val credits =
            Json.decodeFromString(
                ConfirmedSetting.serializer(WorkspaceCreditSummary.serializer()),
                """{"value":{"credits":15.5,"creditBreakdown":[{"category":"payAsYouGo","label":"Top up","credits":15.5,"tier":"pro"}]},"readAt":30}""",
            )
        assertEquals(
            WorkspaceBillingCategory.PAYASYOUGO,
            credits.value.creditBreakdown.single().category,
        )
        assertEquals("pro", credits.value.creditBreakdown.single().tier)

        val accounts =
            Json.decodeFromString(
                ConfirmedSetting.serializer(ListSerializer(ModelAccountSubscription.serializer())),
                """{"value":[$SUBSCRIPTION_JSON,$SUBSCRIPTION_NO_CREDITS_JSON],"readAt":40}""",
            )
        assertEquals(2, accounts.value.size)
        assertEquals(
            CanonicalOptional.Present(SubscriptionCredits(balance = 12.5, unlimited = false)),
            accounts.value[0].subscriptionCredits,
        )
        assertEquals(CanonicalOptional.Absent, accounts.value[1].subscriptionCredits)

        // 5. SubscriptionResetOutcome wire values
        assertEquals(
            SubscriptionResetOutcome.RESET,
            Json.decodeFromString<SubscriptionResetOutcome>("\"reset\""),
        )
        assertEquals(
            SubscriptionResetOutcome.NOTHINGTORESET,
            Json.decodeFromString<SubscriptionResetOutcome>("\"nothingToReset\""),
        )
        assertEquals(
            SubscriptionResetOutcome.NOCREDIT,
            Json.decodeFromString<SubscriptionResetOutcome>("\"noCredit\""),
        )
        assertEquals(
            SubscriptionResetOutcome.ALREADYREDEEMED,
            Json.decodeFromString<SubscriptionResetOutcome>("\"alreadyRedeemed\""),
        )
    }

    @Test
    fun imageToolTitleResolvesKnownAndUnknownIds() {
        assertEquals("GPT Image 2", imageToolTitle("gpt-image-2"))
        assertEquals("Seedream 5.5", imageToolTitle("bytedance-seed/seedream-5-5"))
        assertNull(imageToolTitle("unknown-image-model"))
    }

    @Test
    fun expandedImageModelRoundTripsThroughTheCanonicalResponses() = runTest {
        withMockApiTransport(tokens = { "workspace-token" }, version = "0.134.1") {
            server,
            transport ->
            val expanded = "bytedance-seed/seedream-5-5"
            val preference =
                """{"selectedModel":null,"serviceTier":null,"modelSettings":{},"updatedAt":null,"selectedImageModel":null,"selectedExpandedImageModel":"$expanded"}"""
            server.enqueueJson("""{"preference":$preference,"models":[]}""", preference)

            CanonicalBuiltInToolsService(transport, server.url("/")).use { service ->
                assertEquals(expanded, service.imageModel())
                assertEquals(expanded, service.selectImageModel(expanded))
            }
            val read = server.requireRequest()
            val write = server.requireRequest()
            assertEquals("/api/v2/models", read.path)
            assertEquals("PATCH", write.method)
            assertEquals("/api/user-model-preference", write.path)
            assertEquals("""{"selectedImageModel":"$expanded"}""", write.body.readUtf8())
        }
    }

    @Test
    fun readsAvailableFamiliesInRouterOrderThroughAnEmptyFinalCursor() = runTest {
        MockWebServer().use { server ->
            server.enqueue(discoveryPage(1, "page-2", "social", "web-search"))
            server.enqueue(discoveryPage(2, "", "finance", "image-generation"))
            server.enqueue(MockResponse().setResponseCode(400))

            DataToolCatalog(server.url("/mcp").toString()).use { catalog ->
                assertEquals(
                    listOf(
                        DataToolFamily(
                            "finance",
                            mapOf("en-US" to "Financial data"),
                            mapOf("en-US" to "Look up market data.", "zh-Hans" to "查询金融数据。"),
                        ),
                        DataToolFamily("social", mapOf("en-US" to "Social media")),
                    ),
                    catalog.read(),
                )
            }

            val first = server.requireRequest()
            val second = server.requireRequest()
            for (request in listOf(first, second)) {
                assertEquals("POST", request.method)
                assertEquals("/mcp", request.path)
                assertEquals("tools/list", request.getHeader("Mcp-Method"))
                assertEquals(dataRouterProtocolVersion, request.getHeader("MCP-Protocol-Version"))
                assertNull(request.getHeader("Authorization"))
            }
            val lastParams =
                Json.parseToJsonElement(second.body.readUtf8())
                    .jsonObject
                    .getValue("params")
                    .jsonObject
            assertEquals("page-2", lastParams.getValue("cursor").jsonPrimitive.content)
            assertEquals(2, server.requestCount)
        }
    }

    private fun discoveryPage(id: Int, cursor: String, vararg toolFamilies: String): MockResponse {
        val tools =
            toolFamilies.joinToString(",") { family ->
                """{"name":"$family-tool","inputSchema":{"type":"object"},"_meta":{"ai.okou/data":{"family":"$family"}}}"""
            }
        return jsonResponse(
            """
            {
              "jsonrpc": "2.0", "id": $id,
              "result": {
                "tools": [$tools], "nextCursor": "$cursor",
                "_meta": {"ai.okou/data": {"families": [
                  {"id":"finance","title":{"en-US":"Financial data"},"description":{"en-US":"Look up market data.","zh-Hans":"查询金融数据。"}},
                  {"id":"web-search","title":{"en-US":"Search the web"},"description":{}},
                  {"id":"unused","title":{"en-US":"Unavailable"},"description":{}},
                  {"id":"social","title":{"en-US":"Social media"},"description":{}},
                  {"id":"image-generation","title":{"en-US":"Image generation"},"description":{}}
                ]}}
              }
            }
            """
                .trimIndent(),
        )
    }

    private fun MockWebServer.enqueueJson(vararg bodies: String) = bodies.forEach {
        enqueue(jsonResponse(it))
    }

    private suspend fun withSettingsService(
        block: suspend (MockWebServer, CanonicalWorkspaceSettingsService, ApiTransport) -> Unit,
    ) {
        withMockApiTransport(tokens = { "workspace-token" }, version = "0.134.1") {
            server,
            transport ->
            CanonicalWorkspaceSettingsService(transport, server.url("/")).use { service ->
                block(server, service, transport)
            }
        }
    }

    companion object {
        private const val DEFAULT_MODEL_PREF_JSON =
            """{"selectedModel":"gpt-5","serviceTier":"priority","modelSettings":{"gpt-5":{"effort":"high"}},"selectedImageModel":"gpt-image-2"}"""

        private const val USER_MODELS_JSON =
            """{"preference":$DEFAULT_MODEL_PREF_JSON,"models":[{"id":"gpt-5","name":"GPT-5","provider":"codex","shortName":"GPT-5","availability":"available","efforts":["low","high"],"defaultEffort":"high","tiers":["priority"],"fastMultiplier":2.0}]}"""

        private const val USAGE_PACK_JSON =
            """{"totalCredits":500,"purchasedCredits":400,"bonusCredits":100,"creditGrants":[{"id":"g1","grantType":"purchased","amount":400,"remaining":400,"createdAt":"2026-12-01T00:00:00Z","expiresAt":"2027-01-01T00:00:00Z"}],"hasUsagePack":true,"memberCredits":[{"memberId":"member-1","totalCredits":500,"purchasedCredits":400,"bonusCredits":100,"creditGrants":[]}]}"""

        private const val BILLING_JSON =
            """{"orgId":"org-a","planKey":"pro","tier":"pro","status":"active","canBuyConcurrency":true,"concurrencyPurchaseReviewAvailable":false,"canBuyCredits":true,"showUsagePack":true,"autoRechargeAllowed":true,"restrictedBuiltInModels":false,"workflowWebhookAutomationAllowed":true,"credits":42.5,"onboardingPaymentPending":false,"subscriptionStatus":"active","currentPeriodEnd":null,"cancelAtPeriodEnd":false,"scheduledChange":null,"canRestorePlan":false,"hasSubscription":true,"autoRecharge":{"enabled":true,"threshold":1000,"amount":2000},"creditExpiry":{"expiringNextCycle":0,"nextExpiryDate":null},"creditBreakdown":[{"category":"plan","label":"Plan","credits":42.5,"tier":"pro"}],"creditGrants":[{"id":"wg-1","source":"subscription","label":"Pro plan","amount":100,"remaining":42.5,"overdraftApplied":15,"createdAt":"2026-12-01T00:00:00Z","expiresAt":"2027-01-01T00:00:00Z"}],"proPlanConcurrencyLimit":5,"concurrencyLimit":5,"concurrencySubscriptions":[]}"""

        private const val CREDIT_USAGE_RECORD_JSON =
            """{"period":{"start":"2026-12-18T00:00:00Z","end":"2026-12-18T23:59:59Z"},"rows":[{"threadId":"thread-1","title":"Forecast","credits":12.5,"tokens":4000,"breakdown":[{"kind":"model","credits":12.5,"providers":[{"provider":"gpt-5","displayName":"GPT-5","credits":12.5,"usageKinds":[{"kind":"model","credits":12.5}]}]}],"member":{"userId":"user-1","email":"a@okou.ai"},"lastActivityAt":"2026-12-18T08:00:00Z"}],"totalCredits":12.5,"pagination":{"page":1,"pageSize":20,"total":1}}"""

        private const val CREDIT_USAGE_MEMBERS_JSON =
            """{"period":{"start":"2026-12-01T00:00:00Z","end":"2026-12-31T23:59:59Z"},"members":[{"userId":"user-1","email":"a@okou.ai","inputTokens":2000,"outputTokens":1000,"cacheReadInputTokens":500,"cacheCreationInputTokens":100,"creditsCharged":12.5,"breakdown":[{"kind":"model","credits":12.5,"providers":[{"provider":"gpt-5","displayName":"GPT-5","credits":12.5,"usageKinds":[{"kind":"model","credits":12.5}]}]}]}]}"""

        private const val SUBSCRIPTION_JSON =
            """{"id":"acct-1","isActive":true,"type":"codex-oauth-token","framework":"codex","createdAt":"2026-12-01T00:00:00Z","updatedAt":"2026-12-18T00:00:00Z","accountEmail":"a@okou.ai","subscriptionCredits":{"balance":12.5,"unlimited":false},"subscriptionResetSupported":true,"subscriptionResetCredits":2,"needsReconnect":false,"lastRefreshErrorCode":null}"""

        private const val SUBSCRIPTION_NO_CREDITS_JSON =
            """{"id":"acct-2","isActive":false,"type":"claude-code-oauth-token","framework":"claude-code","createdAt":"2026-12-01T00:00:00Z","updatedAt":"2026-12-18T00:00:00Z","needsReconnect":false,"lastRefreshErrorCode":null}"""

        private const val USAGE_JSON =
            """{"period":{"start":"2026-12-11T00:00:00Z","end":"2026-12-18T00:00:00Z"},"granularity":"day","timezone":"UTC","totals":{"totalTokens":1000,"inputTokens":700,"outputTokens":300,"cacheReadTokens":100,"cacheWriteTokens":50,"requests":4},"models":[{"modelKey":"gpt-5","label":"GPT-5","totalTokens":1000,"inputTokens":700,"outputTokens":300,"cacheReadTokens":100,"cacheWriteTokens":50,"requests":4}],"buckets":[{"bucketStart":"2026-12-18T00:00:00Z","bucketKey":"2026-12-18","label":"Dec 18","totalTokens":1000,"requests":4,"byModel":[{"modelKey":"gpt-5","totalTokens":1000,"inputTokens":700,"outputTokens":300,"cacheReadTokens":100,"cacheWriteTokens":50,"requests":4}]}]}"""

        private const val USER_PREFERENCES_JSON =
            """{"timezone":"Asia/Shanghai","locale":"zh-Hans","supportedLocales":["en-US","zh-Hans"],"sendMode":"enter","cloudBrowserEnabledByDefault":true,"chatResourcesEnabledByDefault":false,"theme":"system","colorTheme":"default","presentationFormat":null,"forYouCoverId":null,"debugRunUntil":null,"captureNetworkBodiesRemaining":0,"memoryInitialized":true}"""

        private const val USER_PREFERENCES_DARK_JSON =
            """{"timezone":"Asia/Shanghai","locale":"zh-Hans","supportedLocales":["en-US","zh-Hans"],"sendMode":"enter","cloudBrowserEnabledByDefault":true,"chatResourcesEnabledByDefault":false,"theme":"dark","colorTheme":"default","presentationFormat":null,"forYouCoverId":null,"debugRunUntil":null,"captureNetworkBodiesRemaining":0,"memoryInitialized":true}"""
    }
}
