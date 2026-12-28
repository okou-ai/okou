import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { command } from "ccstate";
import { and, eq, like } from "drizzle-orm";

import { logger } from "../../lib/log";
import { monotonicNow } from "../../lib/time";
import { getDatasetName, ingestToAxiom } from "../external/axiom";
import { invalidateRunnerBrowsers } from "../external/runner-control";
import { db$ } from "../external/db";
import { publishBrowserInvalidationToRunnerGroup$ } from "../external/realtime";
import { joinAll, safeSync, settle } from "../utils";

const L = logger("RemoteRuntimeWakeup");
const BATCH_SIZE = 16;

type Recipient = {
  readonly runId: string;
  readonly runnerGroup: string | null;
};

export const publishBrowserInvalidationsForRuns$ = command(
  async (
    { set },
    recipients: readonly Recipient[],
    instanceId: string | null,
    signal: AbortSignal,
  ): Promise<void> => {
    signal.throwIfAborted();
    const targets = recipients.filter(
      (
        run,
      ): run is { readonly runId: string; readonly runnerGroup: string } => {
        return Boolean(run.runnerGroup);
      },
    );
    for (let offset = 0; offset < targets.length; offset += BATCH_SIZE) {
      await joinAll(
        targets.slice(offset, offset + BATCH_SIZE).map(async (run) => {
          const notification = { runId: run.runId, instanceId };
          const published = await settle(
            set(
              publishBrowserInvalidationToRunnerGroup$,
              run.runnerGroup,
              notification,
            ),
            signal,
          );
          if (!published.ok) {
            L.warn("Failed to publish Browser invalidation", {
              ...notification,
              error: published.error,
            });
          }
        }),
      );
      signal.throwIfAborted();
    }
  },
);

type BrowserInvalidationScope = {
  readonly orgId: string;
  readonly userId: string;
  readonly instanceId: string;
} & (
  | { readonly chatThreadId: string; readonly primaryWindowId: number }
  | { readonly chatThreadId?: never; readonly primaryWindowId?: never }
);

/** Notify the original owners before release and return residual failures. */
export const publishBrowserRunnerInvalidation$ = command(
  async (
    { get },
    scope: BrowserInvalidationScope,
    signal: AbortSignal,
  ): Promise<number> => {
    signal.throwIfAborted();
    const started = monotonicNow();
    const discovery = await settle(
      get(db$)
        .select({
          runId: activeAgentRuns.runId,
          hostname: activeAgentRuns.runnerHostname,
          runnerId: activeAgentRuns.runnerId,
          heartbeatGeneration: activeAgentRuns.runnerHeartbeatGeneration,
        })
        .from(activeAgentRuns)
        .where(
          and(
            eq(activeAgentRuns.orgId, scope.orgId),
            eq(activeAgentRuns.userId, scope.userId),
            eq(activeAgentRuns.status, "running"),
            like(activeAgentRuns.runnerGroup, "vm0/%"),
            scope.chatThreadId === undefined
              ? undefined
              : eq(activeAgentRuns.chatThreadId, scope.chatThreadId),
          ),
        ),
      signal,
    );
    const action = "runs/browser/invalidate";
    if (!discovery.ok) {
      L.warn("Failed to discover Browser invalidation recipients", {
        action,
        discoveryErrors: 1,
        durationMs: monotonicNow() - started,
      });
      return 1;
    }
    const result = await invalidateRunnerBrowsers(
      discovery.value,
      { instanceId: scope.instanceId, primaryWindowId: scope.primaryWindowId },
      signal,
    );
    const counts = { action, ...result, durationMs: monotonicNow() - started };
    safeSync(() => {
      return ingestToAxiom(getDatasetName("web-logs"), [
        { type: "runner_control_delivery", source: "api", ...counts },
      ]);
    });
    return result.unresolved;
  },
);
