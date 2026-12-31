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
    private val ready = Entry().refreshed(account)
    private val review = requireNotNull(ready.readyReview)

    @Test
    fun ineligibleAccountsExplainWhyAndCannotSpendACredit() {
        fun checkBlocked(
            current: ModelAccountSubscription,
            label: Int,
            tone: ConversationNoteTone = ConversationNoteTone.Muted,
        ) {
            val entry = ready.refreshed(current)
            assertEquals(label, entry.cardNote?.labelRes)
            assertEquals(tone, entry.cardNote?.tone)
            assertTrue(entry.cardEnabled)
            assertNull(entry.cardAction)
            assertNull(entry.review)
            assertFalse(entry.canConfirm(review))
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
        assertEquals(account.visibleName, review.visibleName)
        assertTrue(ready.cardEnabled)
        assertTrue(ready.canConfirm(review))
        assertTrue(
            ready.refreshed(account.copy(subscriptionResetCredits = 2)).canConfirm(review),
        )
        assertFalse(ready.refreshed(account.copy(id = "other")).canConfirm(review))
        val renamed = ready.refreshed(account.copy(accountEmail = "other@example.test"))
        assertFalse(renamed.canConfirm(review))
        assertEquals("other@example.test", renamed.readyReview?.visibleName)
    }

    @Test
    fun refreshAndReadFailureKeepTheActionVisibleOnlyForPreviouslyEligibleAccounts() {
        val initial = Entry()
        assertTrue(initial.cardLoading)
        assertFalse(initial.cardEnabled)
        assertNull(initial.cardNote)
        assertNull(initial.cardAction)
        val refreshing = ready.copy(phase = Phase.Reading)
        assertFalse(refreshing.cardLoading)
        assertTrue(refreshing.cardEnabled)
        assertEquals(ResetCardAction.Reset, refreshing.cardAction)
        assertEquals(review, refreshing.review)
        assertFalse(refreshing.canConfirm(review))
        val exhausted =
            ready.refreshed(account.copy(subscriptionResetCredits = 0)).copy(phase = Phase.Reading)
        assertEquals(R.string.conversation_reset_no_credit, exhausted.cardNote?.labelRes)
        assertNull(exhausted.cardAction)

        val failed = ready.copy(phase = Phase.ReadFailed)
        assertTrue(failed.cardEnabled)
        assertEquals(CardsR.string.conversation_action_check_failed, failed.cardNote?.labelRes)
        assertEquals(ResetCardAction.Reset, failed.cardAction)
        assertEquals(review, failed.review)
        assertFalse(failed.canConfirm(review))
        assertNull(failed.copy(account = null).cardAction)
        val unavailable = Entry(Phase.Unavailable, removed = true)
        assertFalse(unavailable.cardEnabled)
        assertNull(unavailable.cardNote)
        assertNull(unavailable.cardAction)
        assertFalse(unavailable.canConfirm(review))
    }

    @Test
    fun uncertainResetOffersOnlyTheOriginalRequestAndRetainsItsPendingLabel() {
        val applying = ready.copy(phase = Phase.Applying)
        assertTrue(applying.cardEnabled)
        assertFalse(applying.canConfirm(review))
        assertEquals(R.string.conversation_reset_applying, applying.cardAction?.pendingLabel)
        val uncertain = ready.copy(phase = Phase.RetryApply)
        assertTrue(uncertain.cardEnabled)
        assertEquals(R.string.recovery_reset_unknown, uncertain.cardNote?.labelRes)
        assertEquals(ResetCardAction.Retry, uncertain.cardAction)
        assertFalse(uncertain.canConfirm(review))
        val checking = applying.copy(retryingApply = true)
        assertEquals(R.string.recovery_checking_reset, checking.cardAction?.pendingLabel)
        assertTrue(checking.cardEnabled)
        assertFalse(checking.canConfirm(review))
    }

    @Test
    fun completedOutcomeSurvivesLossOfAccountDetailsWithoutOfferingAnotherReset() {
        fun checkResult(
            outcome: SubscriptionResetOutcome,
            label: Int,
            tone: ConversationNoteTone = ConversationNoteTone.Muted,
        ) {
            val done = ready.copy(phase = Phase.ResetDone, outcome = outcome)
            assertTrue(done.cardEnabled)
            assertEquals(label, done.cardNote?.labelRes)
            assertEquals(tone, done.cardNote?.tone)
            assertEquals(done.cardNote, done.copy(account = null, removed = true).cardNote)
            assertNull(done.cardAction)
            assertFalse(done.canConfirm(review))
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
