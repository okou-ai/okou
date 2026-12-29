import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { command } from "ccstate";
import { and, eq, like } from "drizzle-orm";

import { logger } from "../../lib/log";
import { monotonicNow } from "../../lib/time";
import { getDatasetName, ingestToAxiom } from "../external/axiom";
import { sendRunnerControl } from "../external/runner-control";
import { db$ } from "../external/db";
import { safeSync, settle } from "../utils";
import { runnerControlRunFields } from "./runner-control.service";

const L = logger("BrowserInvalidation");

type BrowserInvalidationScope = {
  readonly orgId: string;
  readonly userId: string;
  readonly instanceId: string;
} & (
  | { readonly chatThreadId: string; readonly primaryWindowId: number }
  | { readonly chatThreadId?: never; readonly primaryWindowId?: never }
);

/** Notify the original owners before release and return residual failures. */
export const invalidateRunnerBrowserBindings$ = command(
  async (
    { get },
    scope: BrowserInvalidationScope,
    signal: AbortSignal,
  ): Promise<number> => {
    signal.throwIfAborted();
    const started = monotonicNow();
    const discovery = await settle(
      get(db$)
        .select(runnerControlRunFields())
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
