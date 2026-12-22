import { createHmac, timingSafeEqual } from "node:crypto";

import { command } from "ccstate";
import { webhookGithubContract } from "@okouai/api-contracts/contracts/webhooks";
import { githubPullRequestActionSchema } from "@okouai/api-contracts/contracts/workflows";

import { optionalEnv } from "../../lib/env";
import { logger } from "../../lib/log";
import type { RouteEntry } from "../route-entry";
import { request$ } from "../context/hono";
import { waitUntil } from "../context/wait-until";
import { now } from "../../lib/time";
import { safeJsonParse, safeSync, tapError } from "../utils";
import {
  gitHubDeploymentStatusEventSchema,
  gitHubInstallationEventSchema,
  gitHubIssueCommentEventSchema,
  gitHubPullRequestReviewEventSchema,
  gitHubPullRequestEventSchema,
  gitHubWebhookActionSchema,
  gitHubWorkflowJobEventSchema,
  gitHubWorkflowRunEventSchema,
  handleGithubInstallationEvent$,
} from "../services/webhooks-github.service";
import {
  dispatchGithubWebhookAutomations$,
  type GithubWebhookAutomationEvent,
} from "../services/github-webhook-automation-event.service";

const L = logger("WebhookGithubRoute");

type GithubAutomationWebhook = GithubWebhookAutomationEvent["webhookEvent"];

function isHandledGithubWebhookEvent(
  event: string,
): event is GithubAutomationWebhook | "installation" {
  switch (event) {
    case "pull_request":
    case "issue_comment":
    case "workflow_job":
    case "pull_request_review":
    case "deployment_status":
    case "workflow_run":
    case "installation": {
      return true;
    }
    default: {
      return false;
    }
  }
}

interface GithubWebhookHeaders {
  readonly signature: string;
  readonly event: string;
  readonly deliveryId: string;
}

function jsonError(message: string, status: 400 | 401 | 503): Response {
  return Response.json({ error: message }, { status });
}

function githubWebhookHeaders(headers: Headers): GithubWebhookHeaders | null {
  const signature = headers.get("x-hub-signature-256");
  const event = headers.get("x-github-event");
  const deliveryId = headers.get("x-github-delivery");
  return signature && event && deliveryId
    ? { signature, event, deliveryId }
    : null;
}

function verifyGitHubWebhookSignature(args: {
  readonly secret: string;
  readonly signature: string;
  readonly body: string;
}): boolean {
  const expected = `sha256=${createHmac("sha256", args.secret)
    .update(args.body)
    .digest("hex")}`;

  const result = safeSync(() => {
    return timingSafeEqual(Buffer.from(args.signature), Buffer.from(expected));
  });
  return "ok" in result ? result.ok : false;
}

// Unsupported actions can have an entirely different payload. Acknowledge
// them before validating the data required to start an automation.
function acceptsGithubAction(
  event: GithubAutomationWebhook,
  action: string,
): boolean {
  switch (event) {
    case "workflow_run":
    case "workflow_job": {
      return action === "completed";
    }
    case "issue_comment":
    case "deployment_status": {
      return action === "created";
    }
    case "pull_request_review": {
      return action === "submitted";
    }
    case "pull_request": {
      return githubPullRequestActionSchema.safeParse(action).success;
    }
  }
}

function parseGithubAutomationEvent(
  webhookEvent: GithubAutomationWebhook,
  payload: unknown,
): GithubWebhookAutomationEvent | "invalid" | "ignored" {
  const action = gitHubWebhookActionSchema.safeParse(payload);
  if (!action.success) {
    L.error(`Invalid ${webhookEvent} event payload`, { error: action.error });
    return "invalid";
  }
  if (!acceptsGithubAction(webhookEvent, action.data.action)) {
    if (webhookEvent !== "workflow_run" && webhookEvent !== "workflow_job") {
      L.debug(`Ignoring unhandled ${webhookEvent} action`, {
        action: action.data.action,
      });
    }
    return "ignored";
  }

  switch (webhookEvent) {
    case "workflow_run": {
      const parsed = gitHubWorkflowRunEventSchema.safeParse(payload);
      if (!parsed.success) {
        return "invalid";
      }
      if (parsed.data.workflow_run.conclusion === null) {
        return "ignored";
      }
      return {
        webhookEvent,
        eventType: "github-workflow-run-completed",
        payload: parsed.data,
      };
    }
    case "workflow_job": {
      const parsed = gitHubWorkflowJobEventSchema.safeParse(payload);
      if (!parsed.success) {
        L.error("Invalid workflow_job event payload", { error: parsed.error });
        return "invalid";
      }
      if (parsed.data.workflow_job.conclusion === null) {
        return "ignored";
      }
      return {
        webhookEvent,
        eventType: "github-workflow-job-completed",
        payload: parsed.data,
      };
    }
    case "pull_request": {
      const parsed = gitHubPullRequestEventSchema.safeParse(payload);
      if (!parsed.success) {
        L.error("Invalid pull_request event payload", { error: parsed.error });
        return "invalid";
      }
      return {
        webhookEvent,
        eventType: "github-pull-request",
        payload: parsed.data,
      };
    }
    case "pull_request_review": {
      const parsed = gitHubPullRequestReviewEventSchema.safeParse(payload);
      if (!parsed.success) {
        L.error("Invalid pull_request_review event payload", {
          error: parsed.error,
        });
        return "invalid";
      }
      return {
        webhookEvent,
        eventType: "github-pull-request-review-submitted",
        payload: parsed.data,
      };
    }
    case "deployment_status": {
      const parsed = gitHubDeploymentStatusEventSchema.safeParse(payload);
      if (!parsed.success) {
        L.error("Invalid deployment_status event payload", {
          error: parsed.error,
        });
        return "invalid";
      }
      return {
        webhookEvent,
        eventType: "github-deployment-status-created",
        payload: parsed.data,
      };
    }
    case "issue_comment": {
      const parsed = gitHubIssueCommentEventSchema.safeParse(payload);
      if (!parsed.success) {
        L.error("Invalid issue_comment event payload", { error: parsed.error });
        return "invalid";
      }
      return {
        webhookEvent,
        eventType: "github-issue-comment-created",
        payload: parsed.data,
      };
    }
  }
}

const postGithubInstallationWebhook$ = command(
  ({ set }, payload: unknown, signal: AbortSignal): Response => {
    const parsed = gitHubInstallationEventSchema.safeParse(payload);
    if (!parsed.success) {
      L.error("Invalid installation event payload", { error: parsed.error });
      return jsonError("Invalid payload structure", 400);
    }

    waitUntil(
      "handle_github_installation",
      tapError(
        set(handleGithubInstallationEvent$, parsed.data, signal),
        (error) => {
          L.error("Error handling installation event", { error });
        },
      ),
    );
    return new Response("OK", { status: 200 });
  },
);

const postGithubWebhook$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<Response> => {
    const apiStartTime = now();
    const webhookSecret = optionalEnv("GITHUB_APP_WEBHOOK_SECRET");

    if (!webhookSecret) {
      return jsonError("GitHub App integration is not configured", 503);
    }

    const request = get(request$);
    const headers = githubWebhookHeaders(request.raw.headers);
    if (!headers) {
      return jsonError("Missing GitHub webhook headers", 401);
    }

    const body = await request.text();
    signal.throwIfAborted();

    const signatureVerified = verifyGitHubWebhookSignature({
      secret: webhookSecret,
      signature: headers.signature,
      body,
    });

    if (!signatureVerified) {
      return jsonError("Invalid signature", 401);
    }

    if (headers.event === "ping") {
      return Response.json({ message: "pong" });
    }

    if (!isHandledGithubWebhookEvent(headers.event)) {
      L.debug("Ignoring unhandled GitHub event", { event: headers.event });
      return new Response("OK", { status: 200 });
    }

    const payload = safeJsonParse(body);
    if (
      typeof payload !== "object" ||
      payload === null ||
      Array.isArray(payload)
    ) {
      return jsonError("Invalid JSON payload", 400);
    }

    if (headers.event === "installation") {
      return await set(postGithubInstallationWebhook$, payload, signal);
    }
    const event = parseGithubAutomationEvent(headers.event, payload);
    if (event === "invalid") {
      return jsonError("Invalid payload structure", 400);
    }
    if (event !== "ignored") {
      waitUntil(
        "dispatch_github_automations",
        tapError(
          set(
            dispatchGithubWebhookAutomations$,
            {
              deliveryId: headers.deliveryId,
              event,
              apiStartTime,
              backgroundScheduledAt: now(),
            },
            signal,
          ),
          (error) => {
            L.error(`Error handling ${event.webhookEvent} event`, { error });
          },
        ),
      );
    }
    return new Response("OK", { status: 200 });
  },
);

export const webhooksGithubRoutes: readonly RouteEntry[] = [
  {
    route: webhookGithubContract.post,
    handler: postGithubWebhook$,
  },
];
