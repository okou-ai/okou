import {
  automationWorkflowJoinCondition,
  dispatchableWorkflowCondition,
} from "./workflow-visibility";
import type {
  GithubAutomationEventConfig,
  GithubDeploymentStatusCreatedEventConfig,
  GithubIssueCommentCreatedEventConfig,
  GithubPullRequestEventConfig,
  GithubPullRequestReviewSubmittedEventConfig,
  GithubWorkflowJobCompletedEventConfig,
  GithubWorkflowRunCompletedEventConfig,
} from "@okouai/api-contracts/contracts/workflows";
import { githubInstallations } from "@okouai/db/schema/github-installation";
import {
  workflowGithubProcessedEvents,
  workflows,
  workflowUserAutomationThreads,
} from "@okouai/db/schema/workflow";
import { workflowAutomations } from "@okouai/db/runtime/workflow-automation";
import { command } from "ccstate";
import { and, asc, eq, sql } from "drizzle-orm";
import { resolveImmutableDedupeInsert } from "../../lib/immutable-dedupe-insert";
import { logger } from "../../lib/log";
import { now, nowDate } from "../../lib/time";
import { writeDb$ } from "../external/db";
import { settle } from "../utils";
import {
  createAutomationEventSourceTiming,
  type AutomationEventRunTiming,
} from "./automation-event-source-timing.service";
import { workflowAutomationColumns } from "./autonomy-budget-schema.service";
import { workflowAutomationCanFire$ } from "./workflow-automation-access.service";
import type { WorkflowAutomationContext } from "./workflow-automation-context.service";
import type { AutomationRow } from "./workflow-automation-enqueue.service";
import { runWorkflowAutomationNow$ } from "./workflow-automation-run.service";
import { ensureWorkflowUserAutomationThread$ } from "./workflow-user-automation-thread.service";
import {
  type GithubAutomationEventType,
  parseGithubWebhookAutomationConfig,
} from "./github-webhook-automation-config";
import type {
  GithubDeploymentStatusEventPayload,
  GithubIssueCommentEventPayload,
  GithubPullRequestEventPayload,
  GithubPullRequestReviewEventPayload,
  GithubWorkflowJobEventPayload,
  GithubWorkflowRunEventPayload,
} from "./webhooks-github.service";

const log = logger("api:github-webhook-automation-event");
const workflowRunLog = logger("api:github-workflow-run-event");

export type GithubWebhookAutomationEvent =
  | {
      readonly eventType: "github-workflow-run-completed";
      readonly webhookEvent: "workflow_run";
      readonly payload: GithubWorkflowRunEventPayload;
    }
  | {
      readonly eventType: "github-workflow-job-completed";
      readonly webhookEvent: "workflow_job";
      readonly payload: GithubWorkflowJobEventPayload;
    }
  | {
      readonly eventType: "github-pull-request";
      readonly webhookEvent: "pull_request";
      readonly payload: GithubPullRequestEventPayload;
    }
  | {
      readonly eventType: "github-pull-request-review-submitted";
      readonly webhookEvent: "pull_request_review";
      readonly payload: GithubPullRequestReviewEventPayload;
    }
  | {
      readonly eventType: "github-deployment-status-created";
      readonly webhookEvent: "deployment_status";
      readonly payload: GithubDeploymentStatusEventPayload;
    }
  | {
      readonly eventType: "github-issue-comment-created";
      readonly webhookEvent: "issue_comment";
      readonly payload: GithubIssueCommentEventPayload;
    };

interface GithubWebhookAutomationCandidate {
  readonly automation: AutomationRow;
  readonly workflowName: string;
  readonly workflowDisplayName: string | null;
  readonly chatThreadId: string | null;
  readonly config: GithubAutomationEventConfig;
}

interface GithubWebhookAutomationRow {
  readonly automation: AutomationRow;
  readonly workflowName: string;
  readonly chatThreadId: string;
}

function normalized(value: string): string {
  return value.trim().toLowerCase();
}

function matchesNormalizedFilter(
  values: readonly string[] | undefined,
  actualValues: readonly (string | number | null | undefined)[],
): boolean {
  if (!values) {
    return true;
  }
  const normalizedActual = new Set(
    actualValues
      .filter((value): value is string | number => {
        return value !== null && value !== undefined;
      })
      .map((value) => {
        return normalized(String(value));
      }),
  );
  return values.some((value) => {
    return normalizedActual.has(normalized(value));
  });
}

function matchesExactFilter(
  values: readonly string[] | undefined,
  actualValue: string | null,
): boolean {
  return !values || (actualValue !== null && values.includes(actualValue));
}

function workflowRunMatchesConfig(
  config: GithubWorkflowRunCompletedEventConfig,
  payload: GithubWorkflowRunEventPayload,
): boolean {
  const { filters } = config;
  const run = payload.workflow_run;
  return (
    matchesNormalizedFilter(filters.repositories, [
      payload.repository.full_name,
      payload.repository.id,
    ]) &&
    matchesNormalizedFilter(filters.workflows, [
      run.workflow_id,
      run.name,
      run.path,
    ]) &&
    matchesExactFilter(filters.conclusions, run.conclusion) &&
    matchesExactFilter(filters.branches, run.head_branch) &&
    matchesExactFilter(filters.events, run.event) &&
    matchesNormalizedFilter(filters.actors, [run.actor?.login, run.actor?.id])
  );
}

function workflowJobMatchesConfig(
  config: GithubWorkflowJobCompletedEventConfig,
  payload: GithubWorkflowJobEventPayload,
): boolean {
  const { filters } = config;
  const job = payload.workflow_job;
  return (
    matchesNormalizedFilter(filters.repositories, [
      payload.repository.full_name,
      payload.repository.id,
    ]) &&
    matchesNormalizedFilter(filters.workflows, [job.workflow_name]) &&
    matchesNormalizedFilter(filters.jobs, [job.name, job.id]) &&
    matchesExactFilter(filters.conclusions, job.conclusion) &&
    matchesExactFilter(filters.branches, job.head_branch) &&
    matchesNormalizedFilter(filters.runnerLabels, job.labels) &&
    matchesNormalizedFilter(filters.runnerGroups, [
      job.runner_group_name,
      job.runner_group_id,
    ])
  );
}

function pullRequestMatchesConfig(
  config: GithubPullRequestEventConfig,
  payload: GithubPullRequestEventPayload,
): boolean {
  if (payload.action !== config.action) {
    return false;
  }
  if (
    config.merged !== undefined &&
    (payload.pull_request.merged ?? false) !== config.merged
  ) {
    return false;
  }
  const { filters } = config;
  const matchedLabels =
    config.action === "labeled" || config.action === "unlabeled"
      ? [payload.label?.name]
      : payload.pull_request.labels.map((label) => {
          return label.name;
        });
  return (
    matchesNormalizedFilter(
      [config.repository],
      [payload.repository.full_name, payload.repository.id],
    ) &&
    matchesExactFilter(filters.baseBranches, payload.pull_request.base.ref) &&
    matchesNormalizedFilter(filters.authors, [
      payload.pull_request.user.login,
      payload.pull_request.user.id,
    ]) &&
    matchesNormalizedFilter(filters.pullRequestNumbers, [
      payload.pull_request.number,
    ]) &&
    matchesNormalizedFilter(filters.labels, matchedLabels)
  );
}

function pullRequestReviewMatchesConfig(
  config: GithubPullRequestReviewSubmittedEventConfig,
  payload: GithubPullRequestReviewEventPayload,
): boolean {
  const { filters } = config;
  return (
    matchesNormalizedFilter(filters.repositories, [
      payload.repository.full_name,
      payload.repository.id,
    ]) &&
    (!filters.reviewStates ||
      filters.reviewStates.includes(payload.review.state)) &&
    matchesExactFilter(filters.baseBranches, payload.pull_request.base.ref) &&
    matchesExactFilter(filters.headBranches, payload.pull_request.head.ref) &&
    matchesNormalizedFilter(filters.trustedAuthors, [payload.review.user.login])
  );
}

function deploymentStatusMatchesConfig(
  config: GithubDeploymentStatusCreatedEventConfig,
  payload: GithubDeploymentStatusEventPayload,
): boolean {
  const { filters } = config;
  const status = payload.deployment_status;
  const deployment = payload.deployment;
  const app = deployment.performed_via_github_app;
  return (
    matchesNormalizedFilter(filters.repositories, [
      payload.repository.full_name,
      payload.repository.id,
    ]) &&
    matchesNormalizedFilter(filters.environments, [
      status.environment,
      deployment.environment,
    ]) &&
    (!filters.states || filters.states.includes(status.state)) &&
    matchesExactFilter(filters.refs, deployment.ref) &&
    (filters.productionEnvironment === undefined ||
      filters.productionEnvironment === deployment.production_environment) &&
    matchesNormalizedFilter(filters.creators, [
      status.creator?.login,
      status.creator?.id,
      deployment.creator?.login,
      deployment.creator?.id,
    ]) &&
    matchesNormalizedFilter(filters.apps, [app?.slug, app?.name, app?.id])
  );
}

function issueCommentMatchesConfig(
  config: GithubIssueCommentCreatedEventConfig,
  payload: GithubIssueCommentEventPayload,
): boolean {
  const { filters } = config;
  const isPullRequest = payload.issue.pull_request !== undefined;
  const subjectMatches =
    filters.subject === "both" ||
    (filters.subject === "pull_requests" && isPullRequest) ||
    (filters.subject === "issues" && !isPullRequest);
  const trimmedBody = payload.comment.body.trim();
  return (
    matchesNormalizedFilter(filters.repositories, [
      payload.repository.full_name,
      payload.repository.id,
    ]) &&
    subjectMatches &&
    matchesNormalizedFilter(filters.trustedAuthors, [
      payload.comment.user.login,
    ]) &&
    (!filters.commentPrefixes ||
      filters.commentPrefixes.some((prefix) => {
        return trimmedBody.startsWith(prefix);
      }))
  );
}

function eventMatchesAutomation(
  event: GithubWebhookAutomationEvent,
  config: GithubAutomationEventConfig,
): boolean {
  switch (event.eventType) {
    case "github-workflow-run-completed": {
      return (
        config.event === "workflow_run_completed" &&
        workflowRunMatchesConfig(config, event.payload)
      );
    }
    case "github-workflow-job-completed": {
      return (
        config.event === "workflow_job_completed" &&
        workflowJobMatchesConfig(config, event.payload)
      );
    }
    case "github-pull-request": {
      return (
        config.event === "pull_request" &&
        pullRequestMatchesConfig(config, event.payload)
      );
    }
    case "github-pull-request-review-submitted": {
      return (
        config.event === "pull_request_review_submitted" &&
        pullRequestReviewMatchesConfig(config, event.payload)
      );
    }
    case "github-deployment-status-created": {
      return (
        config.event === "deployment_status_created" &&
        deploymentStatusMatchesConfig(config, event.payload)
      );
    }
    case "github-issue-comment-created": {
      return (
        config.event === "issue_comment_created" &&
        issueCommentMatchesConfig(config, event.payload)
      );
    }
  }
}

const loadGithubWebhookAutomations$ = command(
  async (
    { set },
    args: {
      readonly installationId: string;
      readonly eventType: GithubAutomationEventType;
    },
    signal: AbortSignal,
  ): Promise<readonly GithubWebhookAutomationCandidate[] | null> => {
    const db = set(writeDb$);
    const installation = db
      .select({ orgId: githubInstallations.orgId })
      .from(githubInstallations)
      .where(
        and(
          eq(githubInstallations.installationId, args.installationId),
          eq(githubInstallations.status, "active"),
        ),
      )
      .limit(1)
      .as("installation");
    const columns = workflowAutomationColumns();
    const candidates = db
      .select({
        automation: {
          ...columns,
          observedUpdatedAt: columns.observedUpdatedAt.as(
            "observed_updated_at",
          ),
          observedXmin: columns.observedXmin.as("observed_xmin"),
        },
        workflowName: workflows.name,
        workflowDisplayName: workflows.displayName,
        chatThreadId: workflowUserAutomationThreads.chatThreadId,
      })
      .from(workflowAutomations)
      .innerJoin(
        workflows,
        and(automationWorkflowJoinCondition(), dispatchableWorkflowCondition()),
      )
      .leftJoin(
        workflowUserAutomationThreads,
        and(
          eq(workflowUserAutomationThreads.orgId, workflowAutomations.orgId),
          eq(
            workflowUserAutomationThreads.userId,
            workflowAutomations.ownerUserId,
          ),
          eq(
            workflowUserAutomationThreads.workflowId,
            workflowAutomations.workflowId,
          ),
        ),
      )
      .where(
        and(
          eq(workflowAutomations.orgId, installation.orgId),
          eq(workflowAutomations.enabled, true),
          eq(workflowAutomations.kind, "event"),
          eq(workflowAutomations.eventType, args.eventType),
        ),
      )
      .orderBy(asc(workflowAutomations.createdAt))
      .as("candidates");

    // Read the binding and enabled rules in one snapshot. The left join keeps
    // an active installation with no candidates distinct from an unbound one.
    const rows = await db
      .select({
        automation: candidates.automation,
        workflowName: candidates.workflowName,
        workflowDisplayName: candidates.workflowDisplayName,
        chatThreadId: candidates.chatThreadId,
      })
      .from(installation)
      .leftJoinLateral(candidates, sql`true`)
      .orderBy(asc(candidates.automation.createdAt));
    signal.throwIfAborted();
    if (rows.length === 0) {
      return null;
    }

    const automations: GithubWebhookAutomationCandidate[] = [];
    for (const row of rows) {
      if (!row.automation || row.workflowName === null) {
        continue;
      }
      const config = parseGithubWebhookAutomationConfig(
        args.eventType,
        row.automation.eventConfig,
      );
      if (!config) {
        continue;
      }
      automations.push({
        automation: row.automation,
        workflowName: row.workflowName,
        workflowDisplayName: row.workflowDisplayName,
        chatThreadId: row.chatThreadId,
        config,
      });
    }
    return automations;
  },
);

function eventSubject(event: GithubWebhookAutomationEvent): {
  readonly type: "issue" | "pull_request" | null;
  readonly number: number | null;
} {
  switch (event.eventType) {
    case "github-pull-request":
    case "github-pull-request-review-submitted": {
      return {
        type: "pull_request",
        number: event.payload.pull_request.number,
      };
    }
    case "github-issue-comment-created": {
      return {
        type:
          event.payload.issue.pull_request === undefined
            ? "issue"
            : "pull_request",
        number: event.payload.issue.number,
      };
    }
    case "github-deployment-status-created":
    case "github-workflow-run-completed":
    case "github-workflow-job-completed": {
      return { type: null, number: null };
    }
  }
}

function processedDeliveryValues(
  automation: GithubWebhookAutomationRow,
  args: {
    readonly deliveryId: string;
    readonly event: GithubWebhookAutomationEvent;
  },
) {
  const subject = eventSubject(args.event);
  return {
    automationId: automation.automation.id,
    githubDeliveryId: args.deliveryId,
    repo: args.event.payload.repository.full_name,
    subjectType: subject.type,
    subjectNumber: subject.number,
    action: args.event.payload.action,
    labelNameNormalized: null,
  };
}

function pullRequestPromptMetadata(
  payload: GithubPullRequestEventPayload,
): Readonly<Record<string, unknown>> {
  const pullRequest = payload.pull_request;
  return {
    pullRequest: {
      number: pullRequest.number,
      title: pullRequest.title,
      url: pullRequest.html_url,
      draft: pullRequest.draft,
      merged: pullRequest.merged ?? false,
      mergedAt: pullRequest.merged_at,
      mergeCommitSha: pullRequest.merge_commit_sha,
      mergedBy: pullRequest.merged_by,
      author: pullRequest.user,
      baseBranch: pullRequest.base.ref,
      headBranch: pullRequest.head.ref,
      headSha: pullRequest.head.sha,
      labels: pullRequest.labels.map((label) => {
        return label.name;
      }),
    },
    ...(payload.label ? { label: payload.label } : {}),
  };
}

function workflowRunPromptMetadata(
  payload: GithubWorkflowRunEventPayload,
): Readonly<Record<string, unknown>> {
  const run = payload.workflow_run;
  return {
    workflow: {
      id: run.workflow_id,
      name: run.name,
      path: run.path,
    },
    run: {
      id: run.id,
      number: run.run_number,
      attempt: run.run_attempt,
      status: run.status,
      conclusion: run.conclusion,
      url: run.html_url,
    },
    branch: run.head_branch,
    commitSha: run.head_sha,
    triggeringEvent: run.event,
    actor: run.actor,
    triggeringActor: run.triggering_actor,
    pullRequests: run.pull_requests.map((pullRequest) => {
      return { number: pullRequest.number };
    }),
  };
}

function eventPromptMetadata(
  event: GithubWebhookAutomationEvent,
): Readonly<Record<string, unknown>> {
  const repository = event.payload.repository;
  const common = {
    event: event.webhookEvent,
    action: event.payload.action,
    repository: { id: repository.id, fullName: repository.full_name },
  };
  switch (event.eventType) {
    case "github-pull-request": {
      return {
        ...common,
        ...pullRequestPromptMetadata(event.payload),
      };
    }
    case "github-workflow-run-completed": {
      return {
        ...common,
        ...workflowRunPromptMetadata(event.payload),
      };
    }
    case "github-workflow-job-completed": {
      const job = event.payload.workflow_job;
      return {
        ...common,
        job: {
          id: job.id,
          runId: job.run_id,
          workflowName: job.workflow_name,
          name: job.name,
          status: job.status,
          conclusion: job.conclusion,
          url: job.html_url,
          runUrl: job.run_url,
          runAttempt: job.run_attempt,
          branch: job.head_branch,
          commitSha: job.head_sha,
          runner: {
            id: job.runner_id,
            name: job.runner_name,
            groupId: job.runner_group_id,
            groupName: job.runner_group_name,
            labels: job.labels,
          },
        },
      };
    }
    case "github-pull-request-review-submitted": {
      const review = event.payload.review;
      const pullRequest = event.payload.pull_request;
      return {
        ...common,
        review: {
          id: review.id,
          state: review.state,
          url: review.html_url,
          commitId: review.commit_id,
          submittedAt: review.submitted_at,
          author: review.user,
          authorAssociation: review.author_association,
        },
        pullRequest: {
          number: pullRequest.number,
          title: pullRequest.title,
          url: pullRequest.html_url,
          draft: pullRequest.draft,
          baseBranch: pullRequest.base.ref,
          headBranch: pullRequest.head.ref,
        },
      };
    }
    case "github-deployment-status-created": {
      const status = event.payload.deployment_status;
      const deployment = event.payload.deployment;
      return {
        ...common,
        deploymentStatus: {
          id: status.id,
          state: status.state,
          environment: status.environment,
          environmentUrl: status.environment_url,
          logUrl: status.log_url,
          creator: status.creator,
        },
        deployment: {
          id: deployment.id,
          ref: deployment.ref,
          commitSha: deployment.sha,
          task: deployment.task,
          environment: deployment.environment,
          productionEnvironment: deployment.production_environment,
          transientEnvironment: deployment.transient_environment,
          creator: deployment.creator,
          app: deployment.performed_via_github_app,
        },
      };
    }
    case "github-issue-comment-created": {
      const subjectType =
        event.payload.issue.pull_request === undefined
          ? "issue"
          : "pull_request";
      return {
        ...common,
        comment: {
          id: event.payload.comment.id,
          url: event.payload.comment.html_url,
          author: event.payload.comment.user,
          authorAssociation: event.payload.comment.author_association,
          bodyIncluded: false,
        },
        subject: {
          type: subjectType,
          number: event.payload.issue.number,
          title: event.payload.issue.title,
          url: event.payload.issue.html_url,
        },
      };
    }
  }
}

function githubWebhookTriggerContext(args: {
  readonly automation: GithubWebhookAutomationRow;
  readonly deliveryId: string;
  readonly event: GithubWebhookAutomationEvent;
}): WorkflowAutomationContext {
  return {
    workflowName: args.automation.workflowName,
    eventType: args.event.eventType,
    event: {
      automationId: args.automation.automation.id,
      deliveryId: args.deliveryId,
      ...eventPromptMetadata(args.event),
    },
  };
}

const recordGithubWebhookReceipt$ = command(
  async (
    { set },
    automation: GithubWebhookAutomationRow,
    args: {
      readonly deliveryId: string;
      readonly event: GithubWebhookAutomationEvent;
    },
    runTiming: AutomationEventRunTiming,
    signal: AbortSignal,
  ): Promise<string | null> => {
    const db = set(writeDb$);
    const startedAt = performance.now();
    const receiptId = await (async () => {
      const row = resolveImmutableDedupeInsert(
        await settle(
          db
            .insert(workflowGithubProcessedEvents)
            .values({
              ...processedDeliveryValues(automation, args),
              createdAt: nowDate(),
            })
            .returning({ id: workflowGithubProcessedEvents.id }),
        ),
      );
      return row?.id ?? null;
    })().finally(() => {
      runTiming.recordDuration(
        "api_dispatch_pre_create_agent_automation_event_record_processed_event",
        performance.now() - startedAt,
        now(),
      );
    });
    signal.throwIfAborted();
    return receiptId;
  },
);

const resolveMatchedGithubWebhookAutomation$ = command(
  async (
    { set },
    candidate: GithubWebhookAutomationCandidate,
    signal: AbortSignal,
  ): Promise<GithubWebhookAutomationRow | null> => {
    const canFire = await set(
      workflowAutomationCanFire$,
      {
        automation: candidate.automation,
      },
      signal,
    );
    signal.throwIfAborted();
    if (!canFire) {
      return null;
    }
    const chatThreadId =
      candidate.chatThreadId ??
      (await set(
        ensureWorkflowUserAutomationThread$,
        {
          orgId: candidate.automation.orgId,
          userId: candidate.automation.ownerUserId,
          workflowId: candidate.automation.workflowId,
          workflowTitle:
            candidate.workflowDisplayName ?? candidate.workflowName,
          currentTime: nowDate(),
        },
        signal,
      ));
    signal.throwIfAborted();
    return {
      automation: candidate.automation,
      workflowName: candidate.workflowName,
      chatThreadId,
    };
  },
);

export const dispatchGithubWebhookAutomations$ = command(
  async (
    { set },
    args: {
      readonly deliveryId: string;
      readonly event: GithubWebhookAutomationEvent;
      readonly apiStartTime: number;
      readonly backgroundScheduledAt: number;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    const sourceTiming = createAutomationEventSourceTiming(args);

    const installationId = String(args.event.payload.installation.id);
    const automations = await sourceTiming.measure(
      "api_dispatch_pre_create_agent_automation_event_load_automations",
      () => {
        return set(
          loadGithubWebhookAutomations$,
          { installationId, eventType: args.event.eventType },
          signal,
        );
      },
    );
    signal.throwIfAborted();
    if (automations === null) {
      const source = {
        installationId,
        repository: args.event.payload.repository.full_name,
      };
      if (args.event.webhookEvent === "workflow_run") {
        workflowRunLog.debug(
          "Ignoring GitHub workflow run for unbound installation",
          {
            ...source,
            workflowRunId: args.event.payload.workflow_run.id,
          },
        );
      } else {
        log.debug("Ignoring GitHub webhook for unbound installation", {
          event: args.event.webhookEvent,
          ...source,
        });
      }
      return;
    }

    for (const candidate of automations) {
      const runTiming = sourceTiming.createRunTiming();
      const matches = await runTiming.measure(
        "api_dispatch_pre_create_agent_automation_event_match_automations",
        () => {
          return eventMatchesAutomation(args.event, candidate.config);
        },
      );
      signal.throwIfAborted();
      if (!matches) {
        continue;
      }
      const automation = await set(
        resolveMatchedGithubWebhookAutomation$,
        candidate,
        signal,
      );
      if (!automation) {
        continue;
      }
      const processedId = await set(
        recordGithubWebhookReceipt$,
        automation,
        args,
        runTiming,
        signal,
      );
      if (!processedId) {
        continue;
      }

      await set(
        runWorkflowAutomationNow$,
        {
          automation: automation.automation,
          chatThreadId: automation.chatThreadId,
          automationContext: githubWebhookTriggerContext({
            automation,
            deliveryId: args.deliveryId,
            event: args.event,
          }),
          apiStartTime: args.apiStartTime,
          triggerSource: "automation-event",
          timing: runTiming.collectorForRunStart(),
        },
        signal,
      );
      signal.throwIfAborted();
    }
  },
);
