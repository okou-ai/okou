package ai.okou.android

import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w1180dp-h900dp",
    application = WorkflowRootApplication::class,
)
internal class WorkflowEventRuleRootTest : WorkflowRootTestFixture() {
    @Test
    fun chatRulesIdentifyTheWatchedChatAndFinishConditionsBeforeToggling() {
        val first = "12345678-1111-4111-8111-111111111111"
        val second = "12345678-1111-4111-8111-111111111112"
        openRules(
            event(
                "any",
                "chat-run-finished",
                """{"provider":"chat","event":"run_finished","chatThreadId":"$first"}""",
            ),
            event(
                "failed",
                "chat-run-finished",
                """{"provider":"chat","event":"run_finished","chatThreadId":"$second","runStatuses":["failed"]}""",
                enabled = false,
            ),
            event(
                "filtered",
                "chat-run-finished",
                """{"provider":"chat","event":"run_finished","chatThreadId":"$first","runStatuses":["completed","cancelled"],"outputPattern":"*release*"}""",
                managed = true,
            ),
        )

        reveal(
            "any",
            "Chat run finished",
            "Watched chat · $first",
            "Run outcome · Completed, Failed, Canceled",
            "Enabled",
        )
        inRule("any", "Pause").performScrollTo().assertIsDisplayed().assertIsEnabled()
        reveal("failed", "Watched chat · $second", "Run outcome · Failed", "Paused")
        inRule("failed", "Enable").performScrollTo().assertIsDisplayed().assertIsEnabled()
        reveal(
            "filtered",
            "Watched chat · $first",
            "Run outcome · Completed, Canceled",
            "Output pattern · *release*",
            "Enabled",
        )
        compose
            .onNode(hasClickAction() and hasAnyAncestor(hasTestTag("workflow_rule_filtered")))
            .assertDoesNotExist()
    }

    @Test
    fun formsAndNotionShowDistinctNamedAndUntitledSources() {
        val connector = "77777777-7777-4777-8777-777777777777"
        val page = "88888888-8888-4888-8888-888888888888"
        val database = "99999999-9999-4999-8999-999999999999"
        fun form(id: String, title: String) =
            event(
                "rule-$id",
                "google-forms-response-submitted",
                """{"provider":"google-forms","event":"response_submitted","connectorId":"$connector","form":{"id":"$id","title":"$title","url":"https://example.test/form/$id"}}""",
            )
        fun notion(id: String, type: String, source: String) =
            event(
                id,
                "notion-${type.replace('_', '-')}",
                """{"provider":"notion","event":"$type","connectorId":"$connector",$source}""",
            )
        openRules(
            form("survey", "Feedback"),
            form("form-a", "Intake"),
            form("form-b", "Intake"),
            notion(
                "child",
                "child_page_created",
                """"parentPage":{"id":"$page","title":"Projects","url":"https://example.test/parent"}""",
            ),
            notion(
                "item",
                "database_item_created",
                """"dataSource":{"id":"$database","title":null,"url":"https://example.test/db"}""",
            ),
            notion(
                "page",
                "page_content_updated",
                """"scope":{"type":"page","page":{"id":"$page","title":"  ","url":"https://example.test/page"}}""",
            ),
            notion(
                "updates",
                "page_content_updated",
                """"scope":{"type":"data_source","dataSource":{"id":"$database","title":"Releases","url":"https://example.test/db"}}""",
            ),
        )
        reveal("rule-survey", "Form response submitted", "Google Forms · Feedback")
        reveal("rule-form-a", "Google Forms · Intake · form-a")
        reveal("rule-form-b", "Google Forms · Intake · form-b")
        reveal("child", "Notion child page created", "Parent page · Projects")
        reveal("item", "Notion database item created", "Data source · $database")
        reveal("page", "Notion page updated", "Page · $page")
        reveal("updates", "Notion page updated", "Data source · Releases")
    }

    @Test
    fun notionTitlesDifferingOnlyByWhitespaceShowIdsOnlyForDistinctSources() {
        val first = "8bd4cf61-93ab-4b49-82f7-675f46fe3db1"
        val second = "8bd4cf61-93ab-4b49-82f7-675f46fe3db2"
        val shared = "8bd4cf61-93ab-4b49-82f7-675f46fe3db3"
        fun rule(id: String, source: String, title: String) =
            event(
                id,
                "notion-database-item-created",
                """{"provider":"notion","event":"database_item_created","connectorId":"77777777-7777-4777-8777-777777777777","dataSource":{"id":"$source","title":"$title","url":"https://example.test/$source"}}""",
            )
        val trailingSpace = "Releases "
        val leadingSpace = " Roadmap"
        openRules(
            rule("release-a", first, "Releases"),
            rule("release-b", second, trailingSpace),
            rule("roadmap-a", shared, "Roadmap"),
            rule("roadmap-b", shared, leadingSpace),
        )
        reveal("release-a", "Data source · Releases · $first")
        reveal("release-b", "Data source · $trailingSpace · $second")
        reveal("roadmap-a", "Data source · Roadmap")
        reveal("roadmap-b", "Data source · $leadingSpace")
    }

    @Test
    fun webhooksSharingADestinationShowTheirOwnRuleIds() {
        val first = "1623c299-f614-4177-9044-6f9deab58714"
        val second = "1623c299-f614-4177-9044-6f9deab58715"
        fun webhook(id: String) =
            """{"id":"$id","ownerUserId":"user-a","enabled":true,"chatThreadId":"$CHAT_PERSONAL","nextRunAt":null,"lastRunAt":null,"official":null,"kind":"event","eventType":"webhook-received","eventConfig":{"provider":"webhook","event":"received","auth":{"mode":"hmac-sha256"}},"schedule":null,"scheduleSummary":null,"secretLastFour":"abcd","lastReceivedAt":null}"""
        openRules(webhook(first), webhook(second))
        for (id in listOf(first, second)) {
            reveal(id, "Webhook received", "Rule ID · $id", "Enabled")
            inRule(id, "Pause").performScrollTo().assertIsDisplayed().assertIsEnabled()
        }
    }

    @Test
    fun githubRulesShowSavedConditionsAcrossAllEventTypes() {
        val rules = WorkflowGithubRuleFixtures
        openRules(
            rules.closedPr,
            rules.deployment,
            rules.comment,
            rules.review,
            rules.job,
            rules.run,
        )

        reveal(
            "closed-pr",
            "Repository · example/release",
            "Action · Closed without merging",
            "Base branches · main, release/2026",
            "Authors · octocat",
            "Pull request numbers · 42",
            "Labels · ready-to-merge",
        )
        reveal(
            "deployment",
            "Repositories · example/release",
            "Environments · Preview",
            "Deployment states · Pending, Success",
            "Refs · refs/heads/main",
            "Production environment · Non-production only",
            "Creators · octocat",
            "GitHub Apps · vercel",
        )
        reveal(
            "comment",
            "Repositories · example/release",
            "Subject · Pull requests only",
            "Trusted authors · octocat",
            "Comment prefixes · “/verify, full”, /review",
        )
        reveal(
            "review",
            "Repositories · example/release",
            "Review states · Changes requested, Approved",
            "Base branches · main",
            "Head branches · feature/example",
            "Trusted authors · octocat",
        )
        reveal(
            "job",
            "Repositories · example/release",
            "GitHub workflows · Android",
            "Jobs · build",
            "Conclusions · Failure, Timed out",
            "Branches · main",
            "Runner labels · linux",
            "Runner groups · Default",
        )
        reveal(
            "run",
            "Repositories · example/release",
            "GitHub workflows · Android",
            "Conclusions · Failure, Canceled",
            "Branches · main",
            "Triggering events · push, workflow_dispatch",
            "Actors · octocat",
        )
    }

    @Test
    fun gmailSubjectDisclosesItsRequiredErrorOnlyAfterEditedBlur() = withHardwareKeyboard {
        app.connectorFixture.authorizeGmail()
        app.fixture.gmailConnected.set(true)
        openAddAutomation()
        selectGmailTrigger()
        val subject = compose.onNodeWithContentDescription("Subject contains")
        val error = "Enter text to match in the subject."
        val help = compose.onNodeWithText(error, useUnmergedTree = true)
        val cancel = compose.onNodeWithText("Cancel")
        val save = compose.onNodeWithTag("workflow_save")
        save.assertIsNotEnabled()
        subject.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        cancel.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        help.assertDoesNotExist()

        subject.performSemanticsAction(SemanticsActions.RequestFocus)
        subject.performTextReplacement(" ")
        help.assertDoesNotExist()
        save.assertIsNotEnabled()
        cancel.performSemanticsAction(SemanticsActions.RequestFocus)
        help
            .assertIsDisplayed()
            .assert(
                SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite),
            )

        subject.performTextReplacement("Shipping status")
        help.assertDoesNotExist()
        save.assertIsEnabled()
    }

    @Test
    fun gmailRuleShowsAllSavedConditionsWhenConnectionNeedsAttention() {
        app.fixture.gmailEnabled.set(true)
        app.fixture.gmailConfig =
            app.fixture.gmailConfig.copy(
                threadId = "release-thread-64",
                match =
                    WorkflowGmailFixtureMatch(
                        from =
                            WorkflowGmailFixtureTextMatch(
                                contains = "release@example.test",
                            ),
                        subject =
                            WorkflowGmailFixtureTextMatch(
                                contains = "Release",
                                doesNotContain = "newsletter",
                            ),
                        body =
                            WorkflowGmailFixtureTextMatch(
                                doesNotContainAny = listOf("draft, only", "internal"),
                            ),
                        to =
                            WorkflowGmailFixtureTextMatch(
                                contains = "team@example.test",
                                containsAny = listOf("release@example.test", "ops@example.test"),
                            ),
                        cc =
                            WorkflowGmailFixtureTextMatch(
                                doesNotContain = "archive@example.test",
                            ),
                    ),
            )
        openAutomations()
        waitFor("Enabled · Needs connection")
        reveal(
            "gmail",
            "Gmail message received",
            "Thread ID is “release-thread-64”",
            "Sender contains release@example.test",
            "Recipient contains “team@example.test”",
            "Recipient contains any of “release@example.test”, “ops@example.test”",
            "Cc doesn’t contain “archive@example.test”",
            "Subject contains “Release”",
            "Subject doesn’t contain “newsletter”",
            "Body doesn’t contain any of “draft, only”, “internal”",
            "Connect Gmail to resume this rule.",
        )
        inRule("gmail", "View connections").assertIsEnabled()
        inRule("gmail", "Pause").assertIsEnabled()
    }

    private fun event(
        id: String,
        type: String,
        config: String,
        enabled: Boolean = true,
        managed: Boolean = false,
    ): String {
        val origin =
            if (managed)
                """{"blueprintKey":"release","appliedFingerprint":"${"a".repeat(64)}","reconciliationStatus":"current","intendedEnabled":true,"parameterBindings":[]}"""
            else "null"
        return """{"id":"$id","ownerUserId":"user-a","enabled":$enabled,"chatThreadId":"$CHAT_PERSONAL","nextRunAt":null,"lastRunAt":null,"official":$origin,"kind":"event","eventType":"$type","eventConfig":$config,"schedule":null,"scheduleSummary":null}"""
    }

    private fun openRules(vararg rules: String) {
        app.fixture.additionalRules = rules.toList()
        openAutomations()
    }

    private fun inRule(id: String, text: String) =
        compose.onNode(hasText(text) and hasAnyAncestor(hasTestTag("workflow_rule_$id")))

    private fun reveal(id: String, vararg labels: String) {
        scrollToRule(id)
        for (label in labels) inRule(id, label).performScrollTo().assertIsDisplayed()
    }
}
