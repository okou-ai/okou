import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { command } from "ccstate";
import { and, eq, isNotNull } from "drizzle-orm";

import { logger } from "../../lib/log";
import { db$ } from "../external/db";
import { publishBrowserInvalidationToRunnerGroup$ } from "../external/realtime";
import { joinAll, settle } from "../utils";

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

interface BrowserInvalidationScope {
  readonly orgId: string;
  readonly userId: string;
  readonly chatThreadId?: string;
  readonly instanceId: string;
}

/** Discover live Runs after the exact Browser binding or instance is retired. */
export const publishBrowserRunnerInvalidation$ = command(
  async (
    { get, set },
    scope: BrowserInvalidationScope,
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    const discovery = await settle(
      get(db$)
        .select({
          runId: activeAgentRuns.runId,
          runnerGroup: activeAgentRuns.runnerGroup,
        })
        .from(activeAgentRuns)
        .where(
          and(
            eq(activeAgentRuns.orgId, scope.orgId),
            eq(activeAgentRuns.userId, scope.userId),
            eq(activeAgentRuns.status, "running"),
            isNotNull(activeAgentRuns.runnerGroup),
            scope.chatThreadId === undefined
              ? undefined
              : eq(activeAgentRuns.chatThreadId, scope.chatThreadId),
          ),
        ),
      signal,
    );
    if (!discovery.ok) {
      L.warn("Failed to discover Browser invalidation recipients", {
        ...scope,
        error: discovery.error,
      });
      return;
    }
    await set(
      publishBrowserInvalidationsForRuns$,
      discovery.value,
      scope.instanceId,
      signal,
    );
  },
);
