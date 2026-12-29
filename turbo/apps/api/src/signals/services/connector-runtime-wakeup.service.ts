import { command } from "ccstate";
import {
  connectorRuntimeTargetKey,
  type ConnectorRuntimeTarget,
} from "@okouai/api-contracts/contracts/runners";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { and, eq, isNotNull } from "drizzle-orm";

import { logger } from "../../lib/log";
import { db$, writeDb$ } from "../external/db";
import { sendRunnerControl } from "../external/runner-control";
import { settle } from "../utils";

const L = logger("ConnectorRuntimeWakeup");

interface ConnectorRuntimeWakeupScope {
  readonly orgId: string;
  readonly userId?: string;
}

function uniqueConnectorRuntimeTargets(
  targets: readonly ConnectorRuntimeTarget[],
): readonly ConnectorRuntimeTarget[] {
  const targetsByKey = new Map<string, ConnectorRuntimeTarget>();
  for (const target of targets) {
    targetsByKey.set(connectorRuntimeTargetKey(target), target);
  }
  return [...targetsByKey.values()];
}

export interface ConnectorRuntimeWakeupArgs {
  readonly scope: ConnectorRuntimeWakeupScope;
  readonly targets: readonly ConnectorRuntimeTarget[];
}

/** Post-commit notification owns its read and never receives a database handle. */
export const wakeConnectorRuntimes$ = command(
  async (
    { set },
    args: ConnectorRuntimeWakeupArgs,
    signal: AbortSignal,
  ): Promise<void> => {
    // A committed mutation must attempt its wakeup before observing cancellation.
    await set(wakeConnectorRuntimesBestEffort$, {
      ...args,
      dbMode: "read",
    });
    signal.throwIfAborted();
  },
);

/** Best-effort post-commit wakeup without abort propagation. */
export const wakeConnectorRuntimesBestEffort$ = command(
  async (
    { get, set },
    args: ConnectorRuntimeWakeupArgs & {
      readonly dbMode?: "read" | "write";
    },
  ): Promise<void> => {
    const targets = uniqueConnectorRuntimeTargets(args.targets);
    if (targets.length === 0) {
      return;
    }
    const db = args.dbMode === "read" ? get(db$) : set(writeDb$);
    const { orgId, userId } = args.scope;
    const read = await settle(
      db
        .select({
          runId: activeAgentRuns.runId,
          hostname: activeAgentRuns.runnerHostname,
          runnerId: activeAgentRuns.runnerId,
          heartbeatGeneration: activeAgentRuns.runnerHeartbeatGeneration,
        })
        .from(activeAgentRuns)
        .where(
          and(
            eq(activeAgentRuns.orgId, orgId),
            eq(activeAgentRuns.status, "running"),
            isNotNull(activeAgentRuns.runnerId),
            userId === undefined
              ? undefined
              : eq(activeAgentRuns.userId, userId),
          ),
        ),
    );
    if (!read.ok) {
      L.warn("Failed to discover connector runtime sync wakeups", {
        orgId,
        scopedToUser: userId !== undefined,
        targetCount: targets.length,
        error: read.error,
      });
      return;
    }
    // Every Run from this scoped read is authorized for exactly this target set.
    await sendRunnerControl(
      read.value,
      { path: "runs/connector-runtime/wake", targets },
      new AbortController().signal,
    );
  },
);
