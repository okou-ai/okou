package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CONNECTOR_CALENDAR
import ai.okou.android.ComposerApiFixture
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.chat.ConnectorCardPhase as Phase
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectorPolicyApprovalStoreTest {
    @Test
    fun grantExpiringDuringAnotherWriteRequiresConfirmationBeforeFollowup() =
        checkBatchExpiry(duringWrite = true)

    @Test
    fun grantExpiringDuringReceiptCheckRequiresConfirmationBeforeFollowup() =
        checkBatchExpiry(duringWrite = false)

    private fun checkBatchExpiry(duringWrite: Boolean) =
        runTest(timeout = 5.seconds) {
            ConnectorApiFixture().use { fixture ->
                ComposerApiFixture().use { composer ->
                    val clock =
                        object : Clock {
                            @Volatile var instant = Clock.System.now()

                            override fun now() = instant
                        }
                    val calendar = Permission(CONNECTOR_CALENDAR, "读取日历与日程")
                    val gmail = Permission("gmail", "读取邮件")
                    val expiry = clock.now() + 60.seconds
                    fixture.authorizeGmail()
                    fixture.setFirewallGrant(calendar.slug, calendar.name, "allow", expiry)
                    if (duringWrite) {
                        fixture.firewallWriteStatusForSlug = {
                            clock.instant = expiry
                            null
                        }
                    } else {
                        composer.beforeInputStatusReturn = {
                            if (fixture.firewallWrites.isNotEmpty()) clock.instant = expiry
                        }
                    }

                    val id = "30000000-0000-4000-8000-000000000021"
                    val request =
                        ConnectorConversationRequest(
                            CHAT_PERSONAL,
                            "Check meetings and mail",
                            ConnectorConversationAction.Permissions(
                                listOf(calendar, gmail),
                                allow = true,
                                duration = PermissionDuration.Hour,
                                batch = true,
                            ),
                        )
                    lateinit var policy: ConnectorPolicyApprovalStore
                    val session =
                        ConnectorCardSession(
                            composer.service,
                            {},
                            { throw it },
                            backgroundScope,
                            { policy },
                        )
                    policy = ConnectorPolicyApprovalStore(fixture.service, session, clock = clock)
                    policy.activate(id, request)
                    val ready = policy.entries.first { it[id]?.phase == Phase.Ready }.getValue(id)
                    assertEquals(setOf(gmail), ready.permissionsNeedingChange)
                    policy.confirmPolicy(id, ready, PermissionDuration.Day)

                    val updated =
                        policy.entries
                            .first {
                                it[id]?.phase == Phase.Ready || it[id]?.followup?.isSettled == true
                            }
                            .getValue(id)
                    assertEquals(setOf(calendar), updated.permissionsNeedingChange)
                    assertEquals(FollowupState.Idle, updated.followup)
                    assertEquals(null, updated.selectedDuration)
                    assertEquals(1, fixture.firewallWrites.size)
                    assertTrue(composer.inputs.isEmpty())

                    policy.confirmPolicy(id, updated, PermissionDuration.Hour)
                    policy.entries.first { it[id]?.followup == FollowupState.Sent }
                    assertEquals(2, fixture.firewallWrites.size)
                    assertEquals(setOf(id), composer.inputs.keys)
                }
            }
        }
}
