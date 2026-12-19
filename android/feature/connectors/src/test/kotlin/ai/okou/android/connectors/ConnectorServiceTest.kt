package ai.okou.android.connectors

import ai.okou.android.CONNECTOR_AUTHORIZATION_URL
import ai.okou.android.CONNECTOR_CALENDAR
import ai.okou.android.CONNECTOR_CALENDAR_PRIMARY
import ai.okou.android.CONNECTOR_CALENDAR_SECONDARY
import ai.okou.android.CONNECTOR_GMAIL_ACCOUNT
import ai.okou.android.CONNECTOR_GOOGLE_NATIVE_CODE
import ai.okou.android.CONNECTOR_GOOGLE_NATIVE_SERVER_CLIENT_ID
import ai.okou.android.CONNECTOR_GOOGLE_NATIVE_STATE
import ai.okou.android.CONNECTOR_OAUTH_ATTEMPT
import ai.okou.android.CONNECTOR_SLACK_ACCOUNT
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.FixtureConnectorIcon
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.ApiTransport
import ai.okou.android.requireRequest
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectorServiceTest {
    @Test
    fun memberPolicyPersistsAcrossServiceAccountsAndPolicies() = runBlocking {
        ConnectorApiFixture().use { fixture ->
            val service = fixture.service
            val saved =
                service.setAccountPolicy(
                    CONNECTOR_CALENDAR,
                    CONNECTOR_CALENDAR_SECONDARY,
                    ConnectorAccountPolicyChoice.AllowDay,
                )
            assertTrue(saved.enabled)
            assertTrue(saved.expiresAt != null)

            val accounts = service.accounts(CONNECTOR_CALENDAR)
            assertEquals(saved, accounts.first { it.id == CONNECTOR_CALENDAR_SECONDARY }.policy)
            assertEquals(
                saved,
                service
                    .accountPolicies(ConnectorTarget.Builtin(CONNECTOR_CALENDAR))[
                        CONNECTOR_CALENDAR_SECONDARY,
                    ],
            )
        }
    }

    @Test
    fun recommendationsAndCategoryBrowsesUseTheCanonicalDirectory() = runBlocking {
        ConnectorApiFixture().use { fixture ->
            val service = fixture.service
            val initial = service.discover(null, null)
            assertEquals(
                listOf(CONNECTOR_CALENDAR, "gmail", "slack"),
                recommendedConnectors(initial.entries).map { it.slug },
            )
            assertTrue("docs-files-knowledge" in initial.categories)
            assertEquals("google-drive", service.discover("Drive", null).entries.single().slug)
            assertEquals(
                listOf("google-drive"),
                service.discover(null, "docs-files-knowledge").entries.map { it.slug },
            )
            val inspection = service.inspect(service.connected())
            assertEquals(ConnectorAccountStatus.Reauthorize, inspection[CONNECTOR_SLACK_ACCOUNT])
        }
    }

    @Test
    fun discoveryOverviewAndDetailCarryTheCurrentCatalogArtwork() = runBlocking {
        ConnectorApiFixture().use { fixture ->
            val service = fixture.service
            fixture.omittedFromDefaultBrowse = setOf("slack")
            val artwork = FixtureConnectorIcon("slack-v1", invertInDarkMode = true, scale = 2.2)
            fixture.icons = mapOf("slack" to artwork)

            assertFalse(service.discover(null, null).entries.any { it.slug == "slack" })
            val connected =
                checkNotNull(
                    service.connected().getValue(ConnectorTarget.Builtin("slack")).entry.icon,
                )
            assertEquals("slack-v1.svg", connected.url.pathSegments.last())
            assertTrue(connected.invertInDarkMode)
            assertEquals(2.2f, connected.scale, 0f)
            assertEquals(connected, service.discover("slack", null).entries.single().icon)
            assertEquals(connected, service.detail("slack").entry.icon)

            fixture.icons = mapOf("slack" to artwork.copy(asset = "slack-v2", scale = null))
            val updated = checkNotNull(service.detail("slack").entry.icon)
            assertEquals("slack-v2.svg", updated.url.pathSegments.last())
            assertEquals(1f, updated.scale, 0f)
            assertEquals(
                updated,
                service.connected().getValue(ConnectorTarget.Builtin("slack")).entry.icon,
            )
        }
    }

    @Test
    fun accountWritesKeepTheExactConnectorAndDoNotChangeOtherAccounts() = runBlocking {
        ConnectorApiFixture().use { fixture ->
            val service = fixture.service
            val before = service.accounts(CONNECTOR_CALENDAR)
            assertEquals(
                ConnectorAccountStatus.UpdatePermissions,
                before.first { it.id == CONNECTOR_CALENDAR_SECONDARY }.status,
            )
            assertTrue(before.first { it.id == CONNECTOR_CALENDAR_PRIMARY }.policy?.enabled == true)
            assertFalse(
                service
                    .setAccountPolicy(
                        CONNECTOR_CALENDAR,
                        CONNECTOR_CALENDAR_PRIMARY,
                        ConnectorAccountPolicyChoice.Deny,
                    )
                    .enabled,
            )
            val calendarTarget = ConnectorTarget.Builtin(CONNECTOR_CALENDAR)
            assertEquals(
                "Renamed",
                service.rename(calendarTarget, CONNECTOR_CALENDAR_PRIMARY, "Renamed"),
            )
            val after = service.accounts(CONNECTOR_CALENDAR)
            assertEquals("Renamed", after.first { it.id == CONNECTOR_CALENDAR_PRIMARY }.displayName)
            assertEquals(before[1], after[1])
            assertEquals(2L, service.impact(calendarTarget, CONNECTOR_CALENDAR_PRIMARY))
            service.disconnect(calendarTarget, CONNECTOR_CALENDAR_PRIMARY)
            assertEquals(
                listOf(CONNECTOR_CALENDAR_SECONDARY),
                service.accounts(CONNECTOR_CALENDAR).map { it.id },
            )
            assertTrue(ConnectorTarget.Builtin("slack") in service.connected())
        }
    }

    @Test
    fun oauthReceiptIsBoundToTheAttemptAndConnector() = runBlocking {
        ConnectorApiFixture().use { fixture ->
            val service = fixture.service
            val method = service.detail("gmail").methods.single()
            val pending =
                service.start(
                    ConnectorAccountTarget(ConnectorTarget.Builtin("gmail"), null),
                    method,
                    emptyMap(),
                ) as ConnectorAuthorization.Browser
            assertEquals(CONNECTOR_AUTHORIZATION_URL, pending.url.toString())
            assertEquals(CONNECTOR_OAUTH_ATTEMPT, pending.attemptId)
            assertNull(service.oauthCompletion("gmail", pending.attemptId))
            fixture.authorizeGmail()
            assertNull(service.oauthCompletion(CONNECTOR_CALENDAR, pending.attemptId))
            val result = service.oauthCompletion("gmail", pending.attemptId)
            assertEquals(CONNECTOR_GMAIL_ACCOUNT, result)
            assertTrue(service.accountIsConnected("gmail", requireNotNull(result)))
        }
    }

    @Test
    fun googleNativeOauthStartNegotiatesPayloadAndCompletesViaCallback() = runBlocking {
        ConnectorApiFixture().use { fixture ->
            fixture.enableAndroidGoogleNative = true
            val service = fixture.service
            val method = service.detail("gmail").methods.single()
            val pending =
                service.start(
                    ConnectorAccountTarget(ConnectorTarget.Builtin("gmail"), null),
                    method,
                    emptyMap(),
                ) as ConnectorAuthorization.GoogleNative
            assertEquals("oauth", pending.methodId)
            assertEquals(CONNECTOR_OAUTH_ATTEMPT, pending.attemptId)
            assertEquals(CONNECTOR_GOOGLE_NATIVE_SERVER_CLIENT_ID, pending.serverClientId)
            assertEquals(CONNECTOR_GOOGLE_NATIVE_STATE, pending.state)
            assertTrue("https://www.googleapis.com/auth/gmail.modify" in pending.scopes)
            service.completeGoogleNative("gmail", pending.state, CONNECTOR_GOOGLE_NATIVE_CODE)
            assertEquals(
                CONNECTOR_GMAIL_ACCOUNT,
                service.oauthCompletion("gmail", pending.attemptId),
            )
            assertTrue(service.accountIsConnected("gmail", CONNECTOR_GMAIL_ACCOUNT))
        }
    }

    @Test
    fun externalLaunchAcceptsOnlyHttpsWithoutUserInfo() {
        listOf("myapp://secret", "http://provider.example/path", "https://user@provider.example")
            .forEach {
                assertThrows(ApiFailure.IncompatibleResponse::class.java) { authorizationUrl(it) }
            }
    }

    @Test
    fun declinedReverificationStopsSensitiveWritesWhileDenySkipsReverify() = runBlocking {
        var reverifyCalls = 0
        MockWebServer().use { server ->
            server.start()
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "application/json")
                    .setBody(
                        """{"connectionId":"$CONNECTOR_CALENDAR_PRIMARY","allowed":false,"enabled":false,"expiresAt":null}""",
                    ),
            )
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "application/json")
                    .setBody(
                        """{"target":{"kind":"builtin","connectorSlug":"$CONNECTOR_CALENDAR"},"grants":[{"permission":"calendar:write","action":"deny","expiresAt":null}]}""",
                    ),
            )
            ApiTransport(
                    server.url("/"),
                    { "workspace-token" },
                    version = "1.0.0",
                    allowLoopbackCleartext = true,
                )
                .use { transport ->
                    val service =
                        ConnectorService(transport) {
                            reverifyCalls++
                            throw IllegalArgumentException("cancelled")
                        }
                    val method =
                        ConnectorAuthMethod(
                            id = "oauth",
                            label = "OAuth",
                            grantKind = ConnectorAuthGrantKind.AuthCode,
                        )
                    val customId = "44444444-4444-4444-8444-444444444444"
                    val blockedResults =
                        listOf(
                            runCatching {
                                service.setAccountPolicy(
                                    CONNECTOR_CALENDAR,
                                    CONNECTOR_CALENDAR_PRIMARY,
                                    ConnectorAccountPolicyChoice.AllowAlways,
                                )
                            },
                            runCatching {
                                service.start(
                                    ConnectorAccountTarget(
                                        ConnectorTarget.Builtin(CONNECTOR_CALENDAR),
                                        null,
                                    ),
                                    method,
                                    emptyMap(),
                                )
                            },
                            runCatching { service.startCustomOAuth(customId, null) },
                            runCatching {
                                service.setCustomValues(
                                    customId,
                                    null,
                                    listOf(
                                        CustomConnectorFieldValue(
                                            key = "api_key",
                                            kind = CustomConnectorFieldKind.Secret,
                                            value = "secret-value",
                                        ),
                                    ),
                                )
                            },
                            runCatching {
                                service.conversation.approve(
                                    ConnectorMemberApprovalTarget(
                                        CONNECTOR_CALENDAR,
                                        custom = false,
                                        CONNECTOR_CALENDAR_PRIMARY,
                                    ),
                                )
                            },
                            runCatching {
                                service.firewall.save(
                                    CONNECTOR_CALENDAR,
                                    ConnectorFirewallSavePlan(
                                        replace = true,
                                        grants =
                                            mapOf("calendar:write" to ConnectorFirewallChoice.Deny),
                                    ),
                                )
                            },
                            runCatching {
                                service.firewall.save(
                                    CONNECTOR_CALENDAR,
                                    ConnectorFirewallSavePlan(
                                        replace = false,
                                        grants =
                                            mapOf(
                                                "calendar:write" to
                                                    ConnectorFirewallChoice.AllowHour,
                                            ),
                                    ),
                                )
                            },
                        )
                    for (result in blockedResults) {
                        assertEquals("cancelled", result.exceptionOrNull()?.message)
                    }
                    assertEquals(7, reverifyCalls)
                    assertEquals(0, server.requestCount)

                    val deniedPolicy =
                        service.setAccountPolicy(
                            CONNECTOR_CALENDAR,
                            CONNECTOR_CALENDAR_PRIMARY,
                            ConnectorAccountPolicyChoice.Deny,
                        )
                    assertFalse(deniedPolicy.enabled)
                    val deniedGrants =
                        service.firewall.save(
                            CONNECTOR_CALENDAR,
                            ConnectorFirewallSavePlan(
                                replace = false,
                                grants = mapOf("calendar:write" to ConnectorFirewallChoice.Deny),
                            ),
                        )
                    assertEquals(
                        ConnectorFirewallPolicy.Deny,
                        deniedGrants["calendar:write"]?.policy,
                    )
                    assertEquals(7, reverifyCalls)
                    assertEquals(
                        "/api/connector-account-access/$CONNECTOR_CALENDAR_PRIMARY/policy",
                        server.requireRequest().requestUrl?.encodedPath,
                    )
                    assertEquals(
                        "/api/connector-permissions",
                        server.requireRequest().requestUrl?.encodedPath,
                    )
                }
        }
    }
}
