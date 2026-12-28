import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { command } from "ccstate";
import { and, eq, like } from "drizzle-orm";

import { logger } from "../../lib/log";
import { monotonicNow } from "../../lib/time";
import { getDatasetName, ingestToAxiom } from "../external/axiom";
import {
  sendRunnerControl,
  type RunnerControlRun,
} from "../external/runner-control";
import { db$ } from "../external/db";
import { joinAll, safeSync, settle } from "../utils";

const L = logger("RemoteRuntimeWakeup");

/** Both effects use the same committed rows. Neither waits on the other. */
export const notifyRevokedRuns$ = command(
  async (
    _ctx,
    runs: readonly (RunnerControlRun & {
      readonly runnerGroup: string | null;
    })[],
    signal: AbortSignal,
  ): Promise<void> => {
    const recipients = runs.filter((run) => {
      return Boolean(run.runnerGroup);
    });
    await joinAll([
      sendRunnerControl(
        recipients,
        { path: "runs/browser/invalidate", instanceId: null },
        signal,
      ),
      sendRunnerControl(
        recipients,
        { path: "runs/cancel", mode: "hard" },
        signal,
      ),
    ]);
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
    const result = await sendRunnerControl(
      discovery.value,
      {
        path: action,
        instanceId: scope.instanceId,
        primaryWindowId: scope.primaryWindowId,
      },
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
