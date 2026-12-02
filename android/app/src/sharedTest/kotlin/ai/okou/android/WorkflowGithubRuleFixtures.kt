package ai.okou.android

internal object WorkflowGithubRuleFixtures {
    val closedPr =
        githubRule(
            "closed-pr",
            "pull-request",
            """{"provider":"github","event":"pull_request","repository":"example/release","action":"closed","merged":false,"filters":{"baseBranches":["main","release/2026"],"authors":["octocat"],"pullRequestNumbers":["42"],"labels":["ready-to-merge"]}}""",
        )

    val deployment =
        githubRule(
            "deployment",
            "deployment-status-created",
            """{"provider":"github","event":"deployment_status_created","filters":{"repositories":["example/release"],"environments":["Preview"],"states":["pending","success"],"refs":["refs/heads/main"],"productionEnvironment":false,"creators":["octocat"],"apps":["vercel"]}}""",
        )

    val comment =
        githubRule(
            "comment",
            "issue-comment-created",
            """{"provider":"github","event":"issue_comment_created","filters":{"repositories":["example/release"],"subject":"pull_requests","trustedAuthors":["octocat"],"commentPrefixes":["/verify, full","/review"]}}""",
        )

    val review =
        githubRule(
            "review",
            "pull-request-review-submitted",
            """{"provider":"github","event":"pull_request_review_submitted","filters":{"repositories":["example/release"],"reviewStates":["changes_requested","approved"],"baseBranches":["main"],"headBranches":["feature/example"],"trustedAuthors":["octocat"]}}""",
        )

    val job =
        githubRule(
            "job",
            "workflow-job-completed",
            """{"provider":"github","event":"workflow_job_completed","filters":{"repositories":["example/release"],"workflows":["Android"],"jobs":["build"],"conclusions":["failure","timed_out"],"branches":["main"],"runnerLabels":["linux"],"runnerGroups":["Default"]}}""",
        )

    val run =
        githubRule(
            "run",
            "workflow-run-completed",
            """{"provider":"github","event":"workflow_run_completed","filters":{"repositories":["example/release"],"workflows":["Android"],"conclusions":["failure","cancelled"],"branches":["main"],"events":["push","workflow_dispatch"],"actors":["octocat"]}}""",
        )

    private fun githubRule(id: String, event: String, config: String): String =
        """{"id":"$id","ownerUserId":"user-a","enabled":true,"chatThreadId":null,"nextRunAt":null,"lastRunAt":null,"official":null,"kind":"event","eventType":"github-$event","eventConfig":$config,"schedule":null,"scheduleSummary":null}"""
}
