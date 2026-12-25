import { command } from "ccstate";
import { isPersonalSubscriptionProviderType } from "@okouai/api-contracts/contracts/model-providers";
import {
  runWebhookContract,
  webhookHeartbeatContract,
} from "@okouai/api-contracts/contracts/webhooks";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { and, eq } from "drizzle-orm";

import { badRequestMessage, conflict, notFound } from "../../lib/error";
import { logger } from "../../lib/log";
import { nowDate } from "../../lib/time";
import { authorization$, request$ } from "../context/hono";
import { bodyResultOf } from "../context/request";
import { writeDb$ } from "../external/db";
import type { RouteEntry } from "../route-entry";
import {
  RUN_TIME_BUDGET_STEER_AT_MS,
  steerRunNearTimeBudget$,
} from "../services/cron-steer-run-time-budget.service";
import { bestEffort, settle, tapError } from "../utils";
import { recordRunnerUsageBatch$ } from "../services/provider-usage-publication.service";
import {
  claimRunSubscriptionUsage$,
  heartbeatSubscriptionMemberColumns,
} from "../services/runner-subscription-usage.service";
import {
  getSandboxAuthForRun,
  unauthorizedRunMismatch,
} from "./agent-webhook-auth";
import { acceptDataRouterReceipt$ } from "../services/data-router-receipt.service";
import { readUsageEventBody } from "./webhooks-usage-body";
import { ingestXResourceUsage$ } from "../services/x-resource-usage.service";
import { XResourceUsageError } from "../services/x-resource-usage-values";

const L = logger("webhooks:agent");

const heartbeatBody$ = bodyResultOf(webhookHeartbeatContract.send);
const heartbeat$ = command(async ({ get, set }, signal: AbortSignal) => {
  const bodyResult = await get(heartbeatBody$);
  signal.throwIfAborted();
  if (!bodyResult.ok) {
    return bodyResult.response;
  }

  const body = bodyResult.data;
  const auth = getSandboxAuthForRun(body.runId, get(authorization$));
  if (!auth) {
    return unauthorizedRunMismatch;
  }

  const db = set(writeDb$);
  const heartbeatAt = nowDate();
  const heartbeatRunColumns = {
    status: activeAgentRuns.status,
    orgId: activeAgentRuns.orgId,
    modelProvider: activeAgentRuns.modelProvider,
    modelProviderId: activeAgentRuns.modelProviderId,
    modelProviderCredentialScope: activeAgentRuns.modelProviderCredentialScope,
    triggerSource: activeAgentRuns.triggerSource,
    chatThreadId: activeAgentRuns.chatThreadId,
    startedAt: activeAgentRuns.startedAt,
  };
  // The active row outlives the public status: a run cancelled while running
  // keeps it until the runner reports completion, and its sandbox keeps
  // heartbeating meanwhile. Row existence is the only gate.
  const heartbeatUpdate = db
    .update(activeAgentRuns)
    .set({ lastHeartbeatAt: heartbeatAt })
    .where(
      and(
        eq(activeAgentRuns.runId, body.runId),
        eq(activeAgentRuns.userId, auth.userId),
      ),
    );
  const usageHeartbeatRows = body.checkSubscriptionUsage
    ? await heartbeatUpdate.returning({
        ...heartbeatRunColumns,
        ...heartbeatSubscriptionMemberColumns(),
      })
    : null;
  const [run] =
    usageHeartbeatRows ??
    (await heartbeatUpdate.returning(heartbeatRunColumns));
  signal.throwIfAborted();

  if (!run || (run.status !== "pending" && run.status !== "running")) {
    return notFound("Agent run not found");
  }
  if (
    run.chatThreadId &&
    run.startedAt &&
    run.triggerSource &&
    heartbeatAt.getTime() - run.startedAt.getTime() >=
      RUN_TIME_BUDGET_STEER_AT_MS
  ) {
    // A healthy Run should receive its warning even when the fleet cron is late.
    // Eligibility and the deterministic event ID are rechecked by the append.
    await bestEffort(
      tapError(
        set(
          steerRunNearTimeBudget$,
          { runId: body.runId, chatThreadId: run.chatThreadId },
          signal,
        ),
        (error) => {
          L.warn("Run heartbeat budget warning failed", {
            runId: body.runId,
            error,
          });
        },
      ),
    );
  }

  const usageHeartbeatRun = usageHeartbeatRows?.[0];
  if (
    usageHeartbeatRun &&
    usageHeartbeatRun.status === "running" &&
    usageHeartbeatRun.orgId === auth.orgId &&
    usageHeartbeatRun.modelProviderCredentialScope === "member" &&
    usageHeartbeatRun.modelProviderId &&
    isPersonalSubscriptionProviderType(usageHeartbeatRun.modelProvider)
  ) {
    const claimed = await tapError(
      set(
        claimRunSubscriptionUsage$,
        {
          orgId: auth.orgId,
          userId: auth.userId,
          accountId: usageHeartbeatRun.modelProviderId,
          providerType: usageHeartbeatRun.modelProvider,
          codexMemberDigest: usageHeartbeatRun.codexMemberDigest,
          codexBindingIdentity: usageHeartbeatRun.codexBindingIdentity,
        },
        heartbeatAt.getTime(),
        signal,
      ),
      (error) => {
        L.warn("Run heartbeat subscription usage claim failed", {
          runId: body.runId,
          error,
        });
      },
    );
    signal.throwIfAborted();
    if (claimed) {
      return {
        status: 200 as const,
        body: { ok: true, fetchSubscriptionUsage: true },
      };
    }
  }
  return { status: 200 as const, body: { ok: true } };
});

const usageEvent$ = command(async ({ get, set }, signal: AbortSignal) => {
  const bodyResult = await readUsageEventBody(get(request$).raw, signal);
  signal.throwIfAborted();
  if (!bodyResult.ok) {
    return bodyResult.response;
  }

  const body = bodyResult.data;
  if ("dataRouterReceipt" in body) {
    if (
      body.runId !== undefined &&
      !getSandboxAuthForRun(body.runId, get(authorization$))
    ) {
      return unauthorizedRunMismatch;
    }
    const result = await set(
      acceptDataRouterReceipt$,
      body.dataRouterReceipt,
      body.runId,
      signal,
    );
    signal.throwIfAborted();
    if (result === "unauthorized") {
      return unauthorizedRunMismatch;
    }
    if (result === "conflict") {
      return conflict("Conflicting Data Router receipt");
    }
    return { status: 200 as const, body: { success: true } };
  }
  const auth = getSandboxAuthForRun(body.runId, get(authorization$));
  if (!auth) {
    return unauthorizedRunMismatch;
  }

  if (
    body.events.some((event) => {
      return "protocol" in event;
    })
  ) {
    const result = await settle(set(ingestXResourceUsage$, body, auth, signal));
    signal.throwIfAborted();
    if (!result.ok) {
      if (result.error instanceof XResourceUsageError) {
        switch (result.error.status) {
          case 400: {
            return badRequestMessage(result.error.message);
          }
          case 404: {
            return notFound(result.error.message);
          }
          case 409: {
            return conflict(result.error.message);
          }
        }
      }
      throw result.error;
    }
    return { status: 200 as const, body: { success: true } };
  }

  await set(
    recordRunnerUsageBatch$,
    { ...auth, runId: body.runId, events: body.events },
    signal,
  );
  signal.throwIfAborted();

  return {
    status: 200 as const,
    body: { success: true },
  };
});

export const webhooksAgentHealthUsageRoutes: readonly RouteEntry[] = [
  {
    route: webhookHeartbeatContract.send,
    handler: heartbeat$,
  },
  {
    route: runWebhookContract.usageEvent,
    handler: usageEvent$,
  },
];
