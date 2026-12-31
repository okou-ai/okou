package ai.okou.android.chat

import ai.okou.android.KeyboardInput
import ai.okou.android.httpStatusResponse
import ai.okou.android.settings.CodexResetModel
import ai.okou.android.settings.CodexResetModel.Phase
import ai.okou.android.settings.SubscriptionResetOutcome
import ai.okou.android.toJsonResponse
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.waitUntilAtLeastOneExists
import androidx.compose.ui.test.waitUntilDoesNotExist
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableSharedFlow
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-rUS-w412dp-h892dp")
internal class CodexResetCardAccessLossTest : CodexResetCardFixture() {
    private val card = hasTestTag("conversation_codex_reset") and hasClickAction()
    private val confirm = hasText("Reset usage") and hasClickAction() and hasAnyAncestor(isDialog())

    @Test
    @KeyboardInput
    fun changingIdentityClosesConfirmationAndRestoringItRequiresFreshReview() =
        checkRetiredConfirmation(credits = 1, email = "different@example.test")

    @Test
    @KeyboardInput
    fun exhaustingCreditsClosesConfirmationAndRestoringThemRequiresFreshReview() =
        checkRetiredConfirmation(credits = 0, email = resetIdentity)

    private fun checkRetiredConfirmation(credits: Int, email: String) =
        withResetFixture { fixture ->
            val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
            val response = AtomicReference(subscriptionResponse(credits = 1))
            val writes = AtomicInteger()
            fixture.stubResetApi(onRead = { response.get() }) {
                writes.incrementAndGet()
                """{"outcome":"reset"}""".toJsonResponse()
            }
            renderResetCard(fixture, invalidations = changes)
            compose.waitUntilAtLeastOneExists(card, 10_000)
            node(card).focusAndClick()
            tapInReset("Reset usage")
            val confirmation = "This uses one reset credit for $resetIdentity."
            compose.waitForCardText(confirmation)

            fun refresh(count: Int, identity: String) {
                onIdle {
                    response.set(subscriptionResponse(credits = count, email = identity))
                    check(changes.tryEmit(Unit))
                }
                waitIdle("Subscription refreshed for $identity with $count credits") {
                    val entry = modelEntry()
                    val account = entry?.account
                    entry?.phase == Phase.Ready &&
                        account?.accountEmail == identity &&
                        account.subscriptionResetCredits == count.toLong()
                }
            }

            refresh(credits, email)
            compose.waitUntilDoesNotExist(isDialog(), 10_000)
            node(card).assertIsFocused()

            refresh(1, resetIdentity)
            node(isDialog()).assertDoesNotExist()
            assertEquals(0, writes.get())
            tapInReset("Reset usage")
            compose.waitForCardText(confirmation)
            compose.tapCardAction("Reset usage", fromDialog = true)
            compose.waitUntilAtLeastOneExists(
                hasText("Subscription usage window reset.", substring = true),
                10_000,
            )
            assertEquals(1, writes.get())
        }

    @Test
    @KeyboardInput
    fun positiveCreditChangeKeepsConfirmationAndCancelReturnsFocusToTheCard() =
        withResetFixture { fixture ->
            val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
            val response = AtomicReference(subscriptionResponse(credits = 1))
            fixture.stubResetApi(onRead = { response.get() })
            renderResetCard(fixture, invalidations = changes)
            compose.waitUntilAtLeastOneExists(card, 10_000)
            node(card).focusAndClick()
            tapInReset("Reset usage")
            compose.waitForCardText("This uses one reset credit for $resetIdentity.")
            node(confirm).assertIsEnabled()

            onIdle {
                response.set(subscriptionResponse(credits = 2))
                check(changes.tryEmit(Unit))
            }
            waitIdle("Updated reset credits") {
                modelEntry()?.account?.subscriptionResetCredits == 2L
            }
            node(confirm).assertIsEnabled()
            compose.tapCardAction("Cancel", fromDialog = true)
            node(card).assertIsFocused()
        }

    @Test
    @KeyboardInput
    fun cancellingAfterFailedRefreshReturnsFocusToTheAvailableCard() = withResetFixture { fixture ->
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        val response = AtomicReference(subscriptionResponse(credits = 1))
        fixture.stubResetApi(onRead = { response.get() })
        renderResetCard(fixture, invalidations = changes)
        tapInReset("Reset usage")
        compose.waitForCardText("This uses one reset credit for $resetIdentity.")

        onIdle {
            response.set(httpStatusResponse(503, retryAfter = "0"))
            check(changes.tryEmit(Unit))
        }
        compose.waitUntilAtLeastOneExists(
            hasText("Couldn’t check this request.", substring = true),
            10_000,
        )
        node(confirm).assertIsNotEnabled()
        node(card).assertIsNotFocused()
        compose.tapCardAction("Cancel", fromDialog = true)
        node(card).assertIsFocused()
    }

    @Test
    fun ordinary403ClosesDialogClearsModelAndCardAndRecoversOnResync() =
        withResetFixture { fixture ->
            val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
            val reads = AtomicInteger()
            val readResponse = AtomicReference(subscriptionResponse(credits = 1))
            fixture.stubResetApi(
                onRead = {
                    reads.incrementAndGet()
                    readResponse.get()
                },
            )
            renderResetCard(fixture, invalidations = changes)
            tapInReset("Reset usage")
            val confirmCopy = "This uses one reset credit for $resetIdentity."
            compose.waitForCardText(confirmCopy)

            onIdle {
                readResponse.set(httpStatusResponse(403))
                check(changes.tryEmit(Unit))
            }
            compose.waitUntilDoesNotExist(hasText(confirmCopy), 10_000)
            compose.waitForCardText("Action unavailable")
            assertMissingIdentity(resetIdentity)
            assertMissing("62% remaining")
            val denied = requireNotNull(modelEntry())
            assertEquals(Phase.Unavailable, denied.phase)
            assertNull(denied.account)
            assertFalse(denied.removed)
            assertEquals(2, reads.get())

            val restoredIdentity = "restored@example.test"
            onIdle {
                readResponse.set(
                    subscriptionResponse(
                        credits = 2,
                        email = restoredIdentity,
                        weeklyRemaining = 80,
                    ),
                )
                check(changes.tryEmit(Unit))
            }
            compose.waitUntilDoesNotExist(hasText("Action unavailable"), 10_000)
            compose.waitUntilAtLeastOneExists(hasText(restoredIdentity, substring = true), 10_000)
            openReset()
            compose.onApprovalText(restoredIdentity).assertIsDisplayed()
            compose.onApprovalText("80% remaining").assertIsDisplayed()
            compose.onApprovalText("2").assertIsDisplayed()
            node(hasText("Reset usage") and hasClickAction() and inApprovalSheet).assertIsEnabled()
            val restored = requireNotNull(modelEntry())
            assertEquals(Phase.Ready, restored.phase)
            assertEquals(restoredIdentity, restored.account?.accountEmail)
            assertFalse(restored.removed)
            assertEquals(3, reads.get())
        }

    @Test
    fun completedResetClearsAccountOn403RestoresOn200AndLocksOutOn404WhilePreservingOutcome() =
        withResetFixture { fixture ->
            val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
            val reads = AtomicInteger()
            val readResponse = AtomicReference(subscriptionResponse(credits = 1))
            fixture.stubResetApi(
                onRead = {
                    reads.incrementAndGet()
                    readResponse.get()
                },
            ) {
                readResponse.set(subscriptionResponse(credits = 0, weeklyRemaining = 100))
                """{"outcome":"reset"}""".toJsonResponse()
            }
            renderResetCard(fixture, invalidations = changes)
            tapInReset("Reset usage")
            compose.tapCardAction("Reset usage", fromDialog = true)
            openReset()
            compose.waitForCardText("Subscription usage window reset.")
            compose.waitForCardText("100% remaining")
            compose.onApprovalText(resetIdentity).assertIsDisplayed()

            onIdle {
                readResponse.set(httpStatusResponse(403))
                check(changes.tryEmit(Unit))
            }
            compose.waitUntilDoesNotExist(hasText(resetIdentity) and inApprovalSheet, 10_000)
            compose.onApprovalText("Subscription usage window reset.").assertIsDisplayed()
            assertMissingIdentity(resetIdentity)
            assertMissing("100% remaining")
            val denied = requireNotNull(modelEntry())
            assertEquals(Phase.ResetDone, denied.phase)
            assertEquals(SubscriptionResetOutcome.RESET, denied.outcome)
            assertNull(denied.account)
            assertFalse(denied.removed)

            val restoredIdentity = "restored@example.test"
            onIdle {
                readResponse.set(
                    subscriptionResponse(
                        credits = 2,
                        email = restoredIdentity,
                        weeklyRemaining = 95,
                    ),
                )
                check(changes.tryEmit(Unit))
            }
            compose.waitForCardText(restoredIdentity)
            compose.waitForCardText("95% remaining")
            compose.onApprovalText("Subscription usage window reset.").assertIsDisplayed()
            assertEquals(restoredIdentity, modelEntry()?.account?.accountEmail)

            onIdle {
                readResponse.set(httpStatusResponse(404))
                check(changes.tryEmit(Unit))
            }
            compose.waitUntilDoesNotExist(hasText(restoredIdentity) and inApprovalSheet, 10_000)
            compose.onApprovalText("Subscription usage window reset.").assertIsDisplayed()
            assertMissingIdentity(restoredIdentity)
            assertMissing("95% remaining")
            val removed = requireNotNull(modelEntry())
            assertEquals(Phase.ResetDone, removed.phase)
            assertEquals(SubscriptionResetOutcome.RESET, removed.outcome)
            assertNull(removed.account)
            assertTrue(removed.removed)
            val readsAfter404 = reads.get()

            onIdle {
                readResponse.set(
                    subscriptionResponse(
                        credits = 3,
                        email = "back@example.test",
                        weeklyRemaining = 90,
                    ),
                )
                check(changes.tryEmit(Unit))
            }
            compose.reenterForeground()
            onIdle {
                val settled = requireNotNull(modelEntry())
                assertEquals(Phase.ResetDone, settled.phase)
                assertEquals(SubscriptionResetOutcome.RESET, settled.outcome)
                assertNull(settled.account)
                assertTrue(settled.removed)
                assertEquals(readsAfter404, reads.get())
            }
            compose.onApprovalText("Subscription usage window reset.").assertIsDisplayed()
            assertMissingIdentity("back@example.test")
        }

    @Test
    fun transientReadFailureAndRejectedWriteKeepAuthorizedCardDetailsVisible() =
        withResetFixture { fixture ->
            val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
            val readResponse = AtomicReference(subscriptionResponse(credits = 1))
            fixture.stubResetApi(onRead = { readResponse.get() }) { httpStatusResponse(403) }
            renderResetCard(fixture, invalidations = changes)
            openReset()
            compose.waitForCardText(resetIdentity)
            compose.onApprovalText("62% remaining").assertIsDisplayed()

            onIdle {
                readResponse.set(httpStatusResponse(503, retryAfter = "0"))
                check(changes.tryEmit(Unit))
            }
            compose.waitForCardText("Couldn’t check this request.")
            compose.onApprovalText(resetIdentity).assertIsDisplayed()
            compose.onApprovalText("62% remaining").assertIsDisplayed()
            text("Action unavailable").assertDoesNotExist()
            val resetButton = hasText("Reset usage") and hasClickAction() and inApprovalSheet
            node(resetButton).assertIsNotEnabled()
            val afterTransient = requireNotNull(modelEntry())
            assertEquals(Phase.ReadFailed, afterTransient.phase)
            assertEquals(resetIdentity, afterTransient.account?.accountEmail)

            onIdle {
                readResponse.set(subscriptionResponse(credits = 1))
                check(changes.tryEmit(Unit))
            }
            compose.waitUntilAtLeastOneExists(resetButton and isEnabled(), 10_000)
            node(resetButton).performClick()
            compose.tapCardAction("Reset usage", fromDialog = true)
            openReset()
            compose.waitForCardText("Couldn’t check this request.")
            compose.onApprovalText(resetIdentity).assertIsDisplayed()
            compose.onApprovalText("62% remaining").assertIsDisplayed()
            text("Action unavailable").assertDoesNotExist()
            node(resetButton).assertIsNotEnabled()
            val afterRejectedWrite = requireNotNull(modelEntry())
            assertEquals(Phase.ReadFailed, afterRejectedWrite.phase)
            assertEquals(resetIdentity, afterRejectedWrite.account?.accountEmail)
        }

    private fun modelEntry(): CodexResetModel.Entry? =
        activeResetModel.get()?.currentEntry(resetRequest)

    private fun assertMissingIdentity(identity: String) {
        node(hasText(identity, substring = true)).assertDoesNotExist()
    }

    private fun tapInReset(label: String) {
        val sheet = hasTestTag(ConversationApprovalSheetTag)
        if (compose.onAllNodes(sheet).fetchSemanticsNodes().isEmpty()) openReset()
        val action = hasText(label) and hasClickAction() and isEnabled() and inApprovalSheet
        compose.waitUntilAtLeastOneExists(action, 10_000)
        node(action).performClick()
    }

    private fun subscriptionResponse(
        credits: Int,
        email: String = resetIdentity,
        weeklyRemaining: Int = 62,
    ): MockResponse =
        """{"id":"$resetAccountId","type":"codex-oauth-token","framework":"codex","accountEmail":"$email","createdAt":"2026-12-07T00:00:00Z","updatedAt":"2026-12-07T00:00:00Z","needsReconnect":false,"lastRefreshErrorCode":null,"subscriptionResetSupported":true,"subscriptionResetCredits":$credits,"subscriptionUsage":{"weekly":{"remainingPercent":$weeklyRemaining,"usedPercent":${100 - weeklyRemaining},"resetAt":null,"windowSeconds":604800},"fiveHour":{"remainingPercent":40,"usedPercent":60,"resetAt":null,"windowSeconds":18000}}}"""
            .toJsonResponse()
}
