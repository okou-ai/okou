package ai.okou.android

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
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
internal class WorkflowGithubRuleRootTest : WorkflowRootTestFixture() {
    @Test
    fun githubRulesShowSavedConditionsAcrossAllEventTypes() {
        val rules = WorkflowGithubRuleFixtures
        app.fixture.additionalGithubRules =
            listOf(
                rules.closedPr,
                rules.deployment,
                rules.comment,
                rules.review,
                rules.job,
                rules.run,
            )
        openWorkflowDetail()
        compose.onNodeWithTag("workflow_tab_automations").performClick()

        assertConditions(
            "closed-pr",
            "Repository · example/release",
            "Action · Closed without merging",
            "Base branches · main, release/2026",
            "Authors · octocat",
            "Pull request numbers · 42",
            "Labels · ready-to-merge",
        )
        assertConditions(
            "deployment",
            "Repositories · example/release",
            "Environments · Preview",
            "Deployment states · Pending, Success",
            "Refs · refs/heads/main",
            "Production environment · Non-production only",
            "Creators · octocat",
            "GitHub Apps · vercel",
        )
        assertConditions(
            "comment",
            "Repositories · example/release",
            "Subject · Pull requests only",
            "Trusted authors · octocat",
            "Comment prefixes · “/verify, full”, /review",
        )
        assertConditions(
            "review",
            "Repositories · example/release",
            "Review states · Changes requested, Approved",
            "Base branches · main",
            "Head branches · feature/example",
            "Trusted authors · octocat",
        )
        assertConditions(
            "job",
            "Repositories · example/release",
            "GitHub workflows · Android",
            "Jobs · build",
            "Conclusions · Failure, Timed out",
            "Branches · main",
            "Runner labels · linux",
            "Runner groups · Default",
        )
        assertConditions(
            "run",
            "Repositories · example/release",
            "GitHub workflows · Android",
            "Conclusions · Failure, Cancelled",
            "Branches · main",
            "Triggering events · push, workflow_dispatch",
            "Actors · octocat",
        )
    }

    private fun assertConditions(id: String, vararg conditions: String) {
        val inDetail = hasAnyAncestor(hasTestTag("workflow_detail"))
        compose.onNode(hasScrollToIndexAction() and inDetail).performScrollToKey(id)
        val inRule = hasAnyAncestor(hasTestTag("workflow_rule_$id"))
        for (condition in conditions) {
            compose.onNode(hasText(condition) and inRule).performScrollTo().assertIsDisplayed()
        }
    }
}
