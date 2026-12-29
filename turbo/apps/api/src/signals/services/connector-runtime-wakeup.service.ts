import { command } from "ccstate";
import {
  connectorRuntimeTargetKey,
  type ConnectorRuntimeTarget,
} from "@okouai/api-contracts/contracts/runners";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { and, eq, isNotNull, type SQL } from "drizzle-orm";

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

export interface ConnectorRuntimeWakeupBusinessArgs {
  readonly scope: ConnectorRuntimeWakeupScope;
  readonly targets: readonly ConnectorRuntimeTarget[];
}

function connectorRuntimeWakeupCondition(scope: ConnectorRuntimeWakeupScope) {
  const conditions: SQL[] = [
    eq(activeAgentRuns.orgId, scope.orgId),
    eq(activeAgentRuns.status, "running"),
    isNotNull(activeAgentRuns.runnerGroup),
  ];
  if (scope.userId !== undefined) {
    conditions.push(eq(activeAgentRuns.userId, scope.userId));
  }
  return and(...conditions);
}

/** Post-commit notification owns its read and never receives a database handle. */
export const publishConnectorRuntimeSyncWakeups$ = command(
  async (
    { set },
    args: ConnectorRuntimeWakeupBusinessArgs,
    signal: AbortSignal,
  ): Promise<void> => {
    // A committed mutation must attempt its wakeup before observing cancellation.
    await set(publishBestEffortConnectorRuntimeWakeups$, {
      ...args,
      dbMode: "read",
    });
    signal.throwIfAborted();
  },
);

/** Best-effort post-commit wakeup without abort propagation. */
export const publishBestEffortConnectorRuntimeWakeups$ = command(
  async (
    { get, set },
    args: ConnectorRuntimeWakeupBusinessArgs & {
      readonly dbMode?: "read" | "write";
    },
  ): Promise<void> => {
    const targets = uniqueConnectorRuntimeTargets(args.targets);
    if (targets.length === 0) {
      return;
    }
    const db = args.dbMode === "read" ? get(db$) : set(writeDb$);
    const read = await settle(
      db
        .select({
          runId: activeAgentRuns.runId,
          hostname: activeAgentRuns.runnerHostname,
          runnerId: activeAgentRuns.runnerId,
          heartbeatGeneration: activeAgentRuns.runnerHeartbeatGeneration,
        })
        .from(activeAgentRuns)
        .where(connectorRuntimeWakeupCondition(args.scope)),
    );
    if (!read.ok) {
      L.warn("Failed to discover connector runtime sync wakeups", {
        orgId: args.scope.orgId,
        scopedToUser: args.scope.userId !== undefined,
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
