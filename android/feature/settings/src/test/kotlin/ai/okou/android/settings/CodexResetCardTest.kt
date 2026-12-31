package ai.okou.android.settings

import ai.okou.android.chat.ConversationNoteTone
import ai.okou.android.core.actioncards.R as CardsR
import ai.okou.android.feature.settings.R
import ai.okou.android.settings.CodexResetModel.Entry
import ai.okou.android.settings.CodexResetModel.Phase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CodexResetCardTest {
    private val account = resettableCodexSubscription("personal")
    private val ready = Entry(Phase.Ready, account)

    @Test
    fun ineligibleAccountsExplainWhyAndCannotSpendACredit() {
        fun checkBlocked(
            current: ModelAccountSubscription,
            label: Int,
            tone: ConversationNoteTone = ConversationNoteTone.Muted,
        ) {
            val entry = ready.copy(account = current)
            assertEquals(label, entry.cardNote?.labelRes)
            assertEquals(tone, entry.cardNote?.tone)
            assertNull(entry.cardAction)
            assertNull(entry.reviewableAccount)
            assertFalse(entry.canConfirm(account))
        }

        checkBlocked(
            account.copy(type = ModelAccountType.CLAUDE_CODE_OAUTH_TOKEN, needsReconnect = true),
            R.string.conversation_reset_unsupported,
        )
        checkBlocked(
            account.copy(needsReconnect = true, subscriptionResetSupported = false),
            R.string.conversation_reset_reconnect,
            ConversationNoteTone.Error,
        )
        checkBlocked(
            account.copy(subscriptionResetSupported = null),
            R.string.conversation_reset_unsupported,
        )
        checkBlocked(
            account.copy(subscriptionResetCredits = null),
            R.string.conversation_reset_credits_unknown,
        )
        checkBlocked(
            account.copy(subscriptionResetCredits = 0),
            R.string.conversation_reset_no_credit,
        )
    }

    @Test
    fun confirmationRequiresTheReviewedIdentityAndCurrentEligibility() {
        assertNull(ready.cardNote)
        assertEquals(ResetCardAction.Reset, ready.cardAction)
        assertEquals(account, ready.reviewableAccount)
        assertFalse(ready.busy)
        assertTrue(ready.canConfirm(account))
        assertTrue(
            ready.copy(account = account.copy(subscriptionResetCredits = 2)).canConfirm(account),
        )
        assertFalse(ready.canConfirm(account.copy(id = "other")))
        assertFalse(ready.canConfirm(account.copy(accountEmail = "other@example.test")))
    }

    @Test
    fun refreshAndReadFailureKeepTheActionVisibleOnlyForPreviouslyEligibleAccounts() {
        val initial = Entry()
        assertTrue(initial.busy)
        assertNull(initial.cardNote)
        assertNull(initial.cardAction)
        val refreshing = ready.copy(phase = Phase.Reading)
        assertTrue(refreshing.busy)
        assertEquals(ResetCardAction.Reset, refreshing.cardAction)
        assertFalse(refreshing.canConfirm(account))
        val exhausted = refreshing.copy(account = account.copy(subscriptionResetCredits = 0))
        assertEquals(R.string.conversation_reset_no_credit, exhausted.cardNote?.labelRes)
        assertNull(exhausted.cardAction)

        val failed = ready.copy(phase = Phase.ReadFailed)
        assertFalse(failed.busy)
        assertEquals(CardsR.string.conversation_action_check_failed, failed.cardNote?.labelRes)
        assertEquals(ResetCardAction.Reset, failed.cardAction)
        assertFalse(failed.canConfirm(account))
        assertNull(failed.copy(account = null).cardAction)
        val unavailable = Entry(Phase.Unavailable, removed = true)
        assertNull(unavailable.cardNote)
        assertNull(unavailable.cardAction)
        assertFalse(unavailable.canConfirm(account))
    }

    @Test
    fun uncertainResetOffersOnlyTheOriginalRequestAndRetainsItsPendingLabel() {
        val applying = ready.copy(phase = Phase.Applying)
        assertTrue(applying.busy)
        assertFalse(applying.canConfirm(account))
        assertEquals(R.string.conversation_reset_applying, applying.cardAction?.pendingLabel)
        val uncertain = ready.copy(phase = Phase.RetryApply)
        assertEquals(R.string.recovery_reset_unknown, uncertain.cardNote?.labelRes)
        assertEquals(ResetCardAction.Retry, uncertain.cardAction)
        assertFalse(uncertain.canConfirm(account))
        val checking = applying.copy(retryingApply = true)
        assertEquals(R.string.recovery_checking_reset, checking.cardAction?.pendingLabel)
        assertTrue(checking.busy)
        assertFalse(checking.canConfirm(account))
    }

    @Test
    fun completedOutcomeSurvivesLossOfAccountDetailsWithoutOfferingAnotherReset() {
        fun checkResult(
            outcome: SubscriptionResetOutcome,
            label: Int,
            tone: ConversationNoteTone = ConversationNoteTone.Muted,
        ) {
            val done = ready.copy(phase = Phase.ResetDone, outcome = outcome)
            assertEquals(label, done.cardNote?.labelRes)
            assertEquals(tone, done.cardNote?.tone)
            assertEquals(done.cardNote, done.copy(account = null, removed = true).cardNote)
            assertNull(done.cardAction)
            assertFalse(done.canConfirm(account))
        }

        checkResult(
            SubscriptionResetOutcome.RESET,
            R.string.conversation_reset_done,
            ConversationNoteTone.Success,
        )
        checkResult(
            SubscriptionResetOutcome.ALREADYREDEEMED,
            R.string.conversation_reset_already_redeemed,
        )
        checkResult(SubscriptionResetOutcome.NOTHINGTORESET, R.string.conversation_reset_nothing)
        checkResult(
            SubscriptionResetOutcome.NOCREDIT,
            R.string.recovery_no_credit,
            ConversationNoteTone.Error,
        )
    }
}
