import {
  githubDeploymentStatusCreatedEventConfigSchema,
  githubIssueCommentCreatedEventConfigSchema,
  githubPullRequestEventConfigSchema,
  githubPullRequestReviewSubmittedEventConfigSchema,
  githubWorkflowJobCompletedEventConfigSchema,
  githubWorkflowRunCompletedEventConfigSchema,
  type GithubAutomationEventConfig,
  type WorkflowAutomationEventType,
} from "@okouai/api-contracts/contracts/workflows";

export type GithubAutomationEventType = Extract<
  WorkflowAutomationEventType,
  | "github-deployment-status-created"
  | "github-issue-comment-created"
  | "github-pull-request"
  | "github-pull-request-review-submitted"
  | "github-workflow-run-completed"
  | "github-workflow-job-completed"
>;

export function parseGithubWebhookAutomationConfig(
  eventType: GithubAutomationEventType,
  eventConfig: unknown,
): GithubAutomationEventConfig | null {
  switch (eventType) {
    case "github-workflow-run-completed": {
      const parsed =
        githubWorkflowRunCompletedEventConfigSchema.safeParse(eventConfig);
      return parsed.success ? parsed.data : null;
    }
    case "github-workflow-job-completed": {
      const parsed =
        githubWorkflowJobCompletedEventConfigSchema.safeParse(eventConfig);
      return parsed.success ? parsed.data : null;
    }
    case "github-pull-request": {
      const parsed = githubPullRequestEventConfigSchema.safeParse(eventConfig);
      return parsed.success ? parsed.data : null;
    }
    case "github-pull-request-review-submitted": {
      const parsed =
        githubPullRequestReviewSubmittedEventConfigSchema.safeParse(
          eventConfig,
        );
      return parsed.success ? parsed.data : null;
    }
    case "github-deployment-status-created": {
      const parsed =
        githubDeploymentStatusCreatedEventConfigSchema.safeParse(eventConfig);
      return parsed.success ? parsed.data : null;
    }
    case "github-issue-comment-created": {
      const parsed =
        githubIssueCommentCreatedEventConfigSchema.safeParse(eventConfig);
      return parsed.success ? parsed.data : null;
    }
  }
}
