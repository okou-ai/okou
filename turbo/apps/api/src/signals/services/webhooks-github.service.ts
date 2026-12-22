import {
  githubDeploymentStateSchema,
  githubPullRequestReviewStateSchema,
  githubWorkflowRunConclusionSchema,
} from "@okouai/api-contracts/contracts/workflows";
import { githubInstallations } from "@okouai/db/schema/github-installation";
import { githubUserLinks } from "@okouai/db/schema/github-user-link";
import { orgMembersCache } from "@okouai/db/schema/org-members-cache";
import { command } from "ccstate";
import { and, eq } from "drizzle-orm";
import {
  array,
  boolean,
  literal,
  number,
  object,
  string,
  type infer as zInfer,
} from "zod";

import { logger } from "../../lib/log";
import { db$, writeDb$ } from "../external/db";
import { publishMembersSignal$ } from "../external/realtime";

const L = logger("WebhookGithub");

const gitHubUserSchema = object({
  id: number(),
  login: string(),
  type: string(),
});

const gitHubLabelSchema = object({
  id: number(),
  name: string(),
});

const gitHubPullRequestMarkerSchema = object({}).passthrough();

const gitHubIssueSchema = object({
  number: number(),
  title: string(),
  body: string().nullable(),
  html_url: string().optional(),
  created_at: string().optional(),
  updated_at: string().optional(),
  labels: array(gitHubLabelSchema),
  user: gitHubUserSchema,
  pull_request: gitHubPullRequestMarkerSchema.optional(),
});

const gitHubCommentSchema = object({
  id: number(),
  body: string(),
  html_url: string().optional(),
  created_at: string().optional(),
  user: gitHubUserSchema,
  author_association: string().optional(),
});

const gitHubRepositorySchema = object({
  id: number().optional(),
  full_name: string(),
});

const gitHubInstallationRefSchema = object({
  id: number(),
});

export const gitHubIssueCommentEventSchema = object({
  action: string(),
  issue: gitHubIssueSchema,
  comment: gitHubCommentSchema,
  repository: gitHubRepositorySchema,
  installation: gitHubInstallationRefSchema,
  sender: gitHubUserSchema,
});

export const gitHubWebhookActionSchema = object({
  action: string(),
});

export const gitHubWorkflowJobEventSchema = object({
  action: literal("completed"),
  workflow_job: object({
    id: number(),
    run_id: number(),
    workflow_name: string().nullable(),
    head_branch: string().nullable(),
    head_sha: string(),
    run_url: string(),
    run_attempt: number(),
    name: string(),
    status: string(),
    conclusion: githubWorkflowRunConclusionSchema.nullable(),
    html_url: string(),
    labels: array(string()),
    runner_id: number().nullable().default(null),
    runner_name: string().nullable().default(null),
    runner_group_id: number().nullable().default(null),
    runner_group_name: string().nullable().default(null),
  }),
  repository: gitHubRepositorySchema,
  installation: gitHubInstallationRefSchema,
  sender: gitHubUserSchema,
});

export const gitHubPullRequestReviewEventSchema = object({
  action: literal("submitted"),
  review: object({
    id: number(),
    user: gitHubUserSchema,
    state: githubPullRequestReviewStateSchema,
    html_url: string(),
    commit_id: string(),
    submitted_at: string().nullable().default(null),
    author_association: string(),
  }),
  pull_request: object({
    number: number(),
    title: string(),
    html_url: string(),
    draft: boolean(),
    base: object({ ref: string() }),
    head: object({ ref: string() }),
  }),
  repository: gitHubRepositorySchema,
  installation: gitHubInstallationRefSchema,
  sender: gitHubUserSchema,
});

const gitHubAppReferenceSchema = object({
  id: number(),
  slug: string().nullable(),
  name: string().nullable(),
});

export const gitHubDeploymentStatusEventSchema = object({
  action: string(),
  deployment_status: object({
    id: number(),
    state: githubDeploymentStateSchema,
    environment: string().nullable().default(null),
    environment_url: string().nullable().default(null),
    log_url: string().nullable().default(null),
    creator: gitHubUserSchema.nullable().default(null),
  }),
  deployment: object({
    id: number(),
    ref: string(),
    sha: string(),
    task: string(),
    environment: string(),
    production_environment: boolean(),
    transient_environment: boolean(),
    creator: gitHubUserSchema.nullable().default(null),
    performed_via_github_app: gitHubAppReferenceSchema.nullable().default(null),
  }),
  repository: gitHubRepositorySchema,
  installation: gitHubInstallationRefSchema,
  sender: gitHubUserSchema,
});

export const gitHubPullRequestEventSchema = object({
  action: string(),
  pull_request: object({
    number: number(),
    title: string(),
    html_url: string(),
    draft: boolean(),
    merged: boolean().nullable().default(null),
    merged_at: string().nullable().default(null),
    merge_commit_sha: string().nullable().default(null),
    merged_by: gitHubUserSchema.nullable().default(null),
    user: gitHubUserSchema,
    base: object({ ref: string() }),
    head: object({ ref: string(), sha: string() }),
    labels: array(gitHubLabelSchema),
  }),
  label: gitHubLabelSchema.optional(),
  repository: gitHubRepositorySchema,
  installation: gitHubInstallationRefSchema,
  sender: gitHubUserSchema,
});

export const gitHubWorkflowRunEventSchema = object({
  action: string(),
  workflow_run: object({
    id: number(),
    workflow_id: number(),
    name: string().nullable(),
    path: string(),
    run_number: number(),
    run_attempt: number(),
    status: string(),
    conclusion: githubWorkflowRunConclusionSchema.nullable(),
    head_branch: string().nullable(),
    head_sha: string(),
    event: string(),
    html_url: string(),
    actor: gitHubUserSchema.nullable(),
    triggering_actor: gitHubUserSchema.nullable(),
    pull_requests: array(object({ number: number() })),
  }),
  repository: object({
    id: number(),
    full_name: string(),
  }),
  installation: gitHubInstallationRefSchema,
  sender: gitHubUserSchema,
});

export const gitHubInstallationEventSchema = object({
  action: string(),
  installation: object({
    id: number(),
    account: gitHubUserSchema,
  }),
  sender: object({
    id: number(),
    login: string(),
  }).optional(),
});

type GitHubInstallationEvent = zInfer<typeof gitHubInstallationEventSchema>;
export type GithubWorkflowJobEventPayload = zInfer<
  typeof gitHubWorkflowJobEventSchema
>;
export type GithubWorkflowRunEventPayload = zInfer<
  typeof gitHubWorkflowRunEventSchema
>;
export type GithubPullRequestEventPayload = zInfer<
  typeof gitHubPullRequestEventSchema
>;
export type GithubPullRequestReviewEventPayload = zInfer<
  typeof gitHubPullRequestReviewEventSchema
>;
export type GithubDeploymentStatusEventPayload = zInfer<
  typeof gitHubDeploymentStatusEventSchema
>;
export type GithubIssueCommentEventPayload = zInfer<
  typeof gitHubIssueCommentEventSchema
>;

const loadGithubChangedUserIds$ = command(
  async (
    { get },
    args: {
      readonly installationId: string;
      readonly orgId: string;
    },
    signal: AbortSignal,
  ): Promise<readonly string[]> => {
    const db = get(db$);
    const links = await db
      .select({ userId: githubUserLinks.userId })
      .from(githubUserLinks)
      .where(eq(githubUserLinks.installationId, args.installationId));
    signal.throwIfAborted();

    const admins = await db
      .select({ userId: orgMembersCache.userId })
      .from(orgMembersCache)
      .where(
        and(
          eq(orgMembersCache.orgId, args.orgId),
          eq(orgMembersCache.role, "admin"),
        ),
      );
    signal.throwIfAborted();

    return Array.from(
      new Set(
        [...links, ...admins].map((row) => {
          return row.userId;
        }),
      ),
    );
  },
);

const cleanupDeletedGithubInstallation$ = command(
  async (
    { get, set },
    args: {
      readonly ghInstallationId: string;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    const db = get(db$);
    const [installation] = await db
      .select({ id: githubInstallations.id, orgId: githubInstallations.orgId })
      .from(githubInstallations)
      .where(eq(githubInstallations.installationId, args.ghInstallationId))
      .limit(1);
    signal.throwIfAborted();

    if (!installation) {
      L.debug("No GitHub installation found for deleted event", {
        installationId: args.ghInstallationId,
      });
      return;
    }

    const userIds = await set(
      loadGithubChangedUserIds$,
      {
        installationId: installation.id,
        orgId: installation.orgId,
      },
      signal,
    );

    await set(writeDb$)
      .delete(githubInstallations)
      .where(eq(githubInstallations.id, installation.id));
    signal.throwIfAborted();

    if (userIds.length > 0) {
      await set(
        publishMembersSignal$,
        installation.orgId,
        userIds,
        "github:changed",
      );
      signal.throwIfAborted();
    }

    L.debug("Cleaned up deleted GitHub installation", {
      installationId: args.ghInstallationId,
      recordId: installation.id,
    });
  },
);

export const handleGithubInstallationEvent$ = command(
  async (
    { set },
    payload: GitHubInstallationEvent,
    signal: AbortSignal,
  ): Promise<void> => {
    set(writeDb$);
    const ghInstallationId = String(payload.installation.id);

    if (payload.action === "deleted") {
      await set(
        cleanupDeletedGithubInstallation$,
        {
          ghInstallationId,
        },
        signal,
      );
      return;
    }

    if (payload.action !== "created") {
      L.debug("Ignoring installation event", { action: payload.action });
      return;
    }

    L.debug("Ignoring GitHub installation created event", {
      installationId: ghInstallationId,
      targetId: String(payload.installation.account.id),
    });
  },
);
