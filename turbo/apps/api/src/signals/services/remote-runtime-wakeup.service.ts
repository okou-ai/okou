import type { RemoteAccessProtocol } from "@okouai/api-contracts/contracts/chat-remote-access";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { command } from "ccstate";
import { and, eq, isNotNull } from "drizzle-orm";

import { logger } from "../../lib/log";
import { db$ } from "../external/db";
import {
  publishBrowserInvalidationToRunnerGroup,
  publishSshInvalidationToRunnerGroup,
  publishVncInvalidationToRunnerGroup,
} from "../external/realtime";
import { joinAll, settle } from "../utils";

const L = logger("RemoteRuntimeWakeup");
const BATCH_SIZE = 16;

type Recipient = {
  readonly runId: string;
  readonly runnerGroup: string | null;
};

type VncLifecycleScope = {
  readonly kind: "owner";
  readonly orgId: string;
  readonly userId: string;
};

async function publishInvalidations(
  recipients: readonly Recipient[],
  connectionIds: readonly (string | null)[],
  protocol: RemoteAccessProtocol,
): Promise<void> {
  for (let offset = 0; offset < recipients.length; offset += BATCH_SIZE) {
    await Promise.all(
      recipients.slice(offset, offset + BATCH_SIZE).map(async (run) => {
        if (run.runnerGroup === null) {
          return;
        }
        for (const connectionId of connectionIds) {
          const notification = { runId: run.runId, connectionId };
          const published = await settle(
            protocol === "ssh"
              ? publishSshInvalidationToRunnerGroup(
                  run.runnerGroup,
                  notification,
                )
              : publishVncInvalidationToRunnerGroup(
                  run.runnerGroup,
                  notification,
                ),
          );
          if (!published.ok) {
            L.warn("Failed to publish remote invalidation", {
              protocol,
              runId: run.runId,
              connectionId,
              error: published.error,
            });
          }
        }
      }),
    );
  }
}

export type RemoteInvalidationScope = {
  readonly orgId: string;
  readonly userId: string;
  readonly chatThreadId?: string;
} & (
  | { readonly connectionId: string | null; readonly connectionIds?: never }
  | { readonly connectionIds: readonly string[]; readonly connectionId?: never }
);

/** Best-effort post-commit eviction. Deleted hosts must not filter out Runs. */
export const publishRemoteRunnerInvalidation$ = command(
  async (
    { get },
    scope: RemoteInvalidationScope,
    protocol: RemoteAccessProtocol,
  ): Promise<void> => {
    const connectionIds = scope.connectionIds ?? [scope.connectionId];
    if (connectionIds.length === 0) {
      return;
    }
    const db = get(db$);
    const discovery = await settle(
      db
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
    );
    if (!discovery.ok) {
      L.warn("Failed to discover remote invalidation recipients", {
        ...scope,
        protocol,
        error: discovery.error,
      });
      return;
    }
    await publishInvalidations(discovery.value, connectionIds, protocol);
  },
);

/** Membership removal invalidates matching VNC Runs. */
export const publishVncLifecycleInvalidation$ = command(
  async (
    { get },
    scope: VncLifecycleScope,
    signal: AbortSignal,
  ): Promise<void> => {
    const db = get(db$);
    const discovery = await settle(
      db
        .select({
          runId: activeAgentRuns.runId,
          runnerGroup: activeAgentRuns.runnerGroup,
        })
        .from(activeAgentRuns)
        .where(
          and(
            eq(activeAgentRuns.status, "running"),
            isNotNull(activeAgentRuns.runnerGroup),
            eq(activeAgentRuns.orgId, scope.orgId),
            eq(activeAgentRuns.userId, scope.userId),
          ),
        ),
    );
    signal.throwIfAborted();
    if (!discovery.ok) {
      L.warn("Failed to discover VNC lifecycle invalidation recipients", {
        ...scope,
        error: discovery.error,
      });
      return;
    }
    await publishInvalidations(discovery.value, [null], "vnc");
    signal.throwIfAborted();
  },
);

/** Notify Runs returned by a committed revocation without rediscovering them. */
export async function publishBrowserInvalidationsForRuns(
  recipients: readonly Recipient[],
  instanceId: string | null,
  signal: AbortSignal,
): Promise<void> {
  signal.throwIfAborted();
  const targets = recipients.filter(
    (run): run is { readonly runId: string; readonly runnerGroup: string } => {
      return Boolean(run.runnerGroup);
    },
  );
  for (let offset = 0; offset < targets.length; offset += BATCH_SIZE) {
    await joinAll(
      targets.slice(offset, offset + BATCH_SIZE).map(async (run) => {
        const notification = { runId: run.runId, instanceId };
        const published = await settle(
          publishBrowserInvalidationToRunnerGroup(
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
}

interface BrowserInvalidationScope {
  readonly orgId: string;
  readonly userId: string;
  readonly chatThreadId?: string;
  readonly instanceId: string;
}

/** Discover live Runs after the exact Browser binding or instance is retired. */
export const publishBrowserRunnerInvalidation$ = command(
  async ({ get }, scope: BrowserInvalidationScope, signal: AbortSignal) => {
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
    await publishBrowserInvalidationsForRuns(
      discovery.value,
      scope.instanceId,
      signal,
    );
  },
);
