import { command } from "ccstate";
import {
  connectorRuntimeTargetKey,
  type ConnectorRuntimeTarget,
} from "@okouai/api-contracts/contracts/runners";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { and, eq, isNotNull, type SQL } from "drizzle-orm";

import { logger } from "../../lib/log";
import { db$, writeDb$ } from "../external/db";
import { publishConnectorRuntimeSyncBatch$ } from "../external/realtime";
import {
  connectorRuntimeWakeupBatches,
  type ConnectorRuntimeWakeup,
} from "./connector-runtime-wakeup-batches";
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

const publishConnectorRuntimeWakeupRows$ = command(
  async (
    { set },
    args: ConnectorRuntimeWakeupBusinessArgs & {
      readonly rows: readonly {
        readonly runId: string;
        readonly runnerGroup: string | null;
      }[];
    },
  ): Promise<void> => {
    const { rows, targets } = args;
    const wakeups: ConnectorRuntimeWakeup[] = [];
    const wakeupKeys = new Set<string>();
    for (const row of rows) {
      if (!row.runnerGroup) {
        continue;
      }
      for (const target of targets) {
        const targetKey = connectorRuntimeTargetKey(target);
        const wakeupKey = `${row.runId}:${targetKey}`;
        if (wakeupKeys.has(wakeupKey)) {
          continue;
        }
        wakeupKeys.add(wakeupKey);
        wakeups.push({
          runId: row.runId,
          runnerGroup: row.runnerGroup,
          target,
        });
      }
    }

    const batches = connectorRuntimeWakeupBatches(wakeups);
    const pending = batches.values();
    let failedBatchCount = 0;
    let failedWakeupCount = 0;
    let firstFailure:
      | { readonly wakeup: ConnectorRuntimeWakeup; readonly error: unknown }
      | undefined;
    async function publishBatches(): Promise<void> {
      for (const batch of pending) {
        const outcome = await settle(
          set(
            publishConnectorRuntimeSyncBatch$,
            batch.runnerGroup,
            batch.messages,
          ),
        );
        if (!outcome.ok) {
          failedBatchCount += 1;
          failedWakeupCount += batch.wakeups.length;
          const [wakeup] = batch.wakeups;
          if (wakeup) {
            firstFailure ??= { wakeup, error: outcome.error };
          }
        }
      }
    }
    // Bound request concurrency per mutation; this is not a cross-instance rate limiter.
    await Promise.all(
      Array.from({ length: Math.min(4, batches.length) }, publishBatches),
    );

    if (firstFailure) {
      L.warn("Failed to publish connector runtime sync wakeups", {
        orgId: args.scope.orgId,
        scopedToUser: args.scope.userId !== undefined,
        targetCount: targets.length,
        examinedRunCount: rows.length,
        batchCount: batches.length,
        failedBatchCount,
        failedWakeupCount,
        firstFailedRunId: firstFailure.wakeup.runId,
        firstFailedRunnerGroup: firstFailure.wakeup.runnerGroup,
        firstFailedTarget: firstFailure.wakeup.target,
        error: firstFailure.error,
      });
    }
    L.debug("Published connector runtime sync wakeups", {
      orgId: args.scope.orgId,
      scopedToUser: args.scope.userId !== undefined,
      targetCount: targets.length,
      examinedRunCount: rows.length,
      matchedWakeupCount: wakeups.length,
      publishedWakeupCount: wakeups.length - failedWakeupCount,
      failedWakeupCount,
      batchCount: batches.length,
      publishedBatchCount: batches.length - failedBatchCount,
      failedBatchCount,
    });
  },
);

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
          runnerGroup: activeAgentRuns.runnerGroup,
        })
        .from(activeAgentRuns)
        .where(connectorRuntimeWakeupCondition(args.scope)),
    );
    const result = read.ok
      ? await settle(
          set(publishConnectorRuntimeWakeupRows$, {
            scope: args.scope,
            targets,
            rows: read.value,
          }),
        )
      : read;
    if (!result.ok) {
      L.warn("Failed to discover connector runtime sync wakeups", {
        orgId: args.scope.orgId,
        scopedToUser: args.scope.userId !== undefined,
        targetCount: targets.length,
        error: result.error,
      });
    }
  },
);
