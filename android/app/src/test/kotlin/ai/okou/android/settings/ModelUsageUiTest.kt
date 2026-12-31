package ai.okou.android.settings

import ai.okou.android.*
import ai.okou.android.auth.*
import androidx.compose.ui.test.*
import java.util.concurrent.atomic.AtomicInteger
import org.junit.*
import org.junit.Assert.*
import org.robolectric.annotation.Config

open class ModelUsageApplication : TestOkouApplication() {
    internal val transport = ChatListApiFixture()
    internal val fixture =
        transport.installSettings().apply {
            enabledFeatureSwitches = listOf("usageSubscriptionTokens")
        }
    internal val orgMembersCompleted = AtomicInteger()
    internal lateinit var testAuth: TestAuthentication

    override fun createAuthentication(): Authentication =
        TestAuthentication().also { auth ->
            auth.available =
                listOf(
                    WorkspaceMembership("org-a", "Workspace A", "org:admin"),
                    WorkspaceMembership("org-b", "Workspace B", "org:member"),
                )
            testAuth = auth
        }

    override fun onCreate() {
        val settings = transport.service.settings
        chatService = transport.service
        settingsService =
            object : WorkspaceSettingsService by settings {
                override suspend fun orgMembers(): List<WorkspaceMemberProfile> =
                    settings.orgMembers().also { orgMembersCompleted.incrementAndGet() }
            }
        recoveryService = settings
        initialPreferences = testPreferences().copy(timezone = "Asia/Tokyo")
        super.onCreate()
    }
}

@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = ModelUsageApplication::class)
internal class ModelUsageUiTest : MainActivityFixture() {
    private val app
        get() = compose.activity.application as ModelUsageApplication

    @After fun close(): Unit = app.transport.use { compose.closeAndDrainReadyJobs() }

    private fun awaitText(
        label: String,
        substring: Boolean = false,
        timeoutMillis: Long = 10_000,
    ) = waitExists(hasText(label, substring = substring), timeoutMillis)

    private fun recreate() = compose.activityRule.scenario.recreate()

    private fun back() = desc("Back").performClick()

    private fun openSettings() {
        waitDesc("Settings")
        compose.openChatListSettings()
    }

    @Test
    fun singleMemberWorkspaceHidesMemberBalancesAndCreditUsageOpenChatNavigatesOrFailsClosed() {
        app.fixture.orgMembersResponse = {
            """{"members":[{"userId":"user-1","email":"alex@okou.ai","firstName":"Alex","lastName":"Chen","imageUrl":"","role":"admin","joinedAt":"2026-01-01T00:00:00Z"}]}"""
        }
        waitTag("chat_$CHAT_PERSONAL")
        compose.openChatListSettings()
        awaitLabel("Credit balance").clickAndExpect { awaitText("860", substring = true) }
        awaitText("2,400", substring = true)
        compose.waitUntil(10_000) { app.orgMembersCompleted.get() >= 1 }
        compose.expectAfterIdle { assertMissing("Member balances") }
        back()
        awaitText("Credit usage")

        // Verify fail-closed feedback when Open chat targets a missing thread.
        app.fixture.creditUsageRecordResponse = { _, _, page, pageSize ->
            """{"period":null,"rows":[{"threadId":"missing-thread-id","title":"Deleted sprint","credits":42.0,"tokens":1000,"breakdown":[{"kind":"model","credits":42.0,"providers":[{"provider":"gpt-5","displayName":"GPT-5","credits":42.0,"usageKinds":[{"kind":"model","credits":42.0}]}]}],"member":null,"lastActivityAt":"2026-12-13T10:00:00Z"},{"threadId":"$CHAT_PERSONAL","title":"Quarterly forecast","credits":120.5,"tokens":45000,"breakdown":[{"kind":"model","credits":120.5,"providers":[{"provider":"claude-sonnet-4","displayName":"Claude Sonnet 4","credits":120.5,"usageKinds":[{"kind":"model","credits":120.5}]}]}],"member":null,"lastActivityAt":"2026-12-13T09:00:00Z"}],"totalCredits":162.5,"pagination":{"page":$page,"pageSize":$pageSize,"total":2}}"""
        }
        text("Credit usage").clickAndExpect { awaitText("Deleted sprint", substring = true) }
        partialText("Deleted sprint").scrollAndClick()
        awaitLabel("Open chat").performClick()
        awaitText("This conversation was deleted or is unavailable.")

        // Verify accessible thread closes Settings into the conversation.
        partialText("Quarterly forecast").scrollAndClick()
        awaitLabel("Open chat").clickAndExpect { awaitText("Personal chat") }
    }

    @Test
    fun adminRevocationExitsMemberBalancesBackToCreditBalance() {
        openSettings()
        awaitLabel("Credit balance").clickAndExpect { awaitText("860", substring = true) }
        awaitText("2,400", substring = true)
        awaitLabel("Member balances").scrollAndClick()
        awaitText("Alex Chen", substring = true)

        // Revoke admin access and trigger foreground refresh via activity recreation.
        app.testAuth.available = listOf(WorkspaceMembership("org-a", "Workspace A", "org:member"))
        app.fixture.orgMembersStatus = 403
        recreate()
        awaitText("Personal usage pack")
        assertMissing("Workspace balance", "Member balances")
    }
}
