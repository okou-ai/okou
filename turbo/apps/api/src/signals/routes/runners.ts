import { publishCommittedChatThreadEvents$ } from "../services/chat-event-publication.service";
import { runnerRealtimeTokenContract } from "@okouai/api-contracts/contracts/realtime";
import {
  CONNECTOR_RUNTIME_SYNC_RUN_TERMINAL_ERROR_CODE,
  runnersBuiltinFirewallCatalogContract,
  runnersConnectorRuntimeSyncContract,
  runnersHeartbeatContract,
  runnersSteerContract,
  runnersSubscriptionUsageContract,
  STEERED_INPUT_ALREADY_CONSUMED_ERROR_CODE,
  STEERED_INPUT_RUN_NOT_RUNNING_ERROR_CODE,
  type HeldSandboxState,
  type HeldHomeState,
} from "@okouai/api-contracts/contracts/runners";
import {
  runStatusSchema,
  type RunStatus,
} from "@okouai/api-contracts/contracts/runs";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { runnerState } from "@okouai/db/runtime/runner-state";
import type {
  RunnerHeldSandboxState as PersistedRunnerHeldSandboxState,
  RunnerHeldHomeState as PersistedRunnerHeldHomeState,
} from "@okouai/db/jsonb-contracts/runner-state";
import { command } from "ccstate";
import { and, eq, lt, or, sql } from "drizzle-orm";
import { badRequestMessage, notFound } from "../../lib/error";
import { nowDate } from "../../lib/time";
import { authContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { isOfficialRunnerAuthorization } from "../auth/runner-auth";
import { authorization$, request$, setResHeader$ } from "../context/hono";
import { bodyResultOf, pathParamsOf } from "../context/request";
import { db$, writeDb$ } from "../external/db";
import { createRunnerGroupRealtimeToken } from "../external/realtime";
import type { RouteEntry } from "../route-entry";
import {
  declareSteeredInput$,
  loadNextSteerableInput$,
} from "../services/active-input-delivery.service";
import { notifyRunningChatRunOfPendingInput$ } from "../services/chat-thread-queue-drain.service";
import {
  connectorRunnerFirewallCatalog$,
  connectorRunnerFirewallCatalogETag$,
} from "../services/connector-runner-firewall-catalog.service";
import { resolveConnectorRuntimeTargets$ } from "../services/connector-runtime-sync.service";
import {
  claimRunnerSubscriptionUsage$,
  publishRunnerSubscriptionUsage$,
} from "../services/runner-subscription-usage.service";

const unauthorizedNotAuthenticated = Object.freeze({
  status: 401 as const,
  body: Object.freeze({
    error: Object.freeze({
      message: "Not authenticated",
      code: "UNAUTHORIZED",
    }),
  }),
});

const unauthorizedAuthenticationRequired = Object.freeze({
  status: 401 as const,
  body: Object.freeze({
    error: Object.freeze({
      message: "Authentication required",
      code: "UNAUTHORIZED",
    }),
  }),
});

function forbidden(message: string) {
  return {
    status: 403 as const,
    body: {
      error: { message, code: "FORBIDDEN" },
    },
  };
}

function isOfficialRunnerGroup(group: string): boolean {
  return group.split("/")[0] === "vm0";
}

function canonicalizeHeldSandboxStates(
  states: readonly HeldSandboxState[],
): PersistedRunnerHeldSandboxState[] {
  return states.map((state) => {
    return {
      reuseKey: state.reuseKey,
      lastCompletedAt: new Date(state.lastCompletedAt).toISOString(),
      reusableSandbox: {
        profile: state.reusableSandbox.profile,
        sourceRunId: state.reusableSandbox.sourceRunId,
      },
    };
  });
}

function canonicalizeHeldHomeStates(
  states: readonly HeldHomeState[],
): PersistedRunnerHeldHomeState[] {
  return states.map((state) => {
    const [first, ...remaining] = state.homeCaches;
    if (!first) {
      throw new Error("Held home state requires a home cache");
    }
    return {
      reuseKey: state.reuseKey,
      lastCompletedAt: new Date(state.lastCompletedAt).toISOString(),
      homeCaches: [
        {
          profile: first.profile,
          homeAffinityVersion: first.homeAffinityVersion,
          sourceRunId: first.sourceRunId,
        },
        ...remaining.map((cache) => {
          return {
            profile: cache.profile,
            homeAffinityVersion: cache.homeAffinityVersion,
            sourceRunId: cache.sourceRunId,
          };
        }),
      ],
    };
  });
}

const heartbeatBody$ = bodyResultOf(runnersHeartbeatContract.heartbeat);

const heartbeatInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  if (!isOfficialRunnerAuthorization(get(authorization$))) {
    return unauthorizedNotAuthenticated;
  }

  const body = await get(heartbeatBody$);
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }

  if (!isOfficialRunnerGroup(body.data.group)) {
    return badRequestMessage("Invalid runner group");
  }

  const heldSandboxStates = canonicalizeHeldSandboxStates(
    body.data.heldSandboxStates,
  );
  const heldHomeStates = canonicalizeHeldHomeStates(body.data.heldHomeStates);
  const admittableProfiles = body.data.admittableProfiles;
  // Every accepted writer replaces locality. An omitted hostname cannot
  // retain an earlier observation; stale messages retain the whole row.
  const runnerHostname = body.data.runnerHostname ?? null;
  const currentDate = nowDate();
  const { ingressServiceActive } = body.data;
  const snapshotOrder = {
    generation: body.data.snapshotGeneration,
    sequence: body.data.snapshotSequence,
  };
  const db = set(writeDb$);
  await db
    .insert(runnerState)
    .values({
      runnerId: body.data.runnerId,
      runnerHostname,
      ingressServiceActive,
      runnerGroup: body.data.group,
      heartbeatGeneration: snapshotOrder.generation,
      heartbeatSequence: snapshotOrder.sequence,
      totalVcpu: body.data.totalVcpu,
      totalMemoryMb: body.data.totalMemoryMb,
      maxConcurrent: body.data.maxConcurrent,
      allocatedVcpu: body.data.allocatedVcpu,
      allocatedMemoryMb: body.data.allocatedMemoryMb,
      runningCount: body.data.runningCount,
      admittableProfiles,
      heldSandboxStates,
      heldHomeStates,
      activeReuseProducers: body.data.activeReuseProducers,
      mode: body.data.mode,
      lastSeenAt: currentDate,
    })
    .onConflictDoUpdate({
      target: runnerState.runnerId,
      set: {
        runnerHostname,
        ingressServiceActive,
        runnerGroup: body.data.group,
        heartbeatGeneration: snapshotOrder.generation,
        heartbeatSequence: snapshotOrder.sequence,
        totalVcpu: body.data.totalVcpu,
        totalMemoryMb: body.data.totalMemoryMb,
        maxConcurrent: body.data.maxConcurrent,
        allocatedVcpu: body.data.allocatedVcpu,
        allocatedMemoryMb: body.data.allocatedMemoryMb,
        runningCount: body.data.runningCount,
        // A fresh heartbeat still advances the ordered scalar state below.
        // Reuse stored TOAST values for unchanged JSONB snapshots instead of
        // rewriting them on every heartbeat.
        admittableProfiles: sql`CASE WHEN ${runnerState.admittableProfiles} IS DISTINCT FROM excluded.admittable_profiles THEN excluded.admittable_profiles ELSE ${runnerState.admittableProfiles} END`,
        heldSandboxStates: sql`CASE WHEN ${runnerState.heldSandboxStates} IS DISTINCT FROM excluded.held_sandbox_states THEN excluded.held_sandbox_states ELSE ${runnerState.heldSandboxStates} END`,
        heldHomeStates: sql`CASE WHEN ${runnerState.heldHomeStates} IS DISTINCT FROM excluded.held_home_states THEN excluded.held_home_states ELSE ${runnerState.heldHomeStates} END`,
        activeReuseProducers: sql`CASE WHEN ${runnerState.activeReuseProducers} IS DISTINCT FROM excluded.active_reuse_producers THEN excluded.active_reuse_producers ELSE ${runnerState.activeReuseProducers} END`,
        mode: body.data.mode,
        lastSeenAt: currentDate,
      },
      setWhere: or(
        lt(runnerState.heartbeatGeneration, snapshotOrder.generation),
        and(
          eq(runnerState.heartbeatGeneration, snapshotOrder.generation),
          lt(runnerState.heartbeatSequence, snapshotOrder.sequence),
        ),
      ),
    });
  signal.throwIfAborted();

  return { status: 200 as const, body: { ok: true as const } };
});
const connectorRuntimeSyncBody$ = bodyResultOf(
  runnersConnectorRuntimeSyncContract.sync,
);
interface RunNetworkPolicyScope {
  readonly runId: string;
  readonly userId: string;
  readonly orgId: string;
  readonly status: RunStatus | null;
}

const getRunNetworkPolicyScope$ = command(
  async (
    { get },
    runId: string,
    signal: AbortSignal,
  ): Promise<RunNetworkPolicyScope | undefined> => {
    const db = get(db$);
    const [row] = await db
      .select({
        runId: activeAgentRuns.runId,
        userId: activeAgentRuns.userId,
        orgId: activeAgentRuns.orgId,
        status: activeAgentRuns.status,
      })
      .from(activeAgentRuns)
      .where(eq(activeAgentRuns.runId, runId))
      .limit(1);
    signal.throwIfAborted();
    return row
      ? {
          ...row,
          status: row.status ? runStatusSchema.parse(row.status) : null,
        }
      : undefined;
  },
);

function isTerminalRunStatus(status: RunStatus): boolean {
  return (
    status === "completed" ||
    status === "failed" ||
    status === "timeout" ||
    status === "cancelled"
  );
}

const runnerRealtimeTokenBody$ = bodyResultOf(
  runnerRealtimeTokenContract.create,
);

const connectorRuntimeSyncInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    if (!isOfficialRunnerAuthorization(get(authorization$))) {
      return unauthorizedAuthenticationRequired;
    }

    const body = await get(connectorRuntimeSyncBody$);
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }

    const runId = get(
      pathParamsOf(runnersConnectorRuntimeSyncContract.sync),
    ).runId;
    set(writeDb$);
    const run = await set(getRunNetworkPolicyScope$, runId, signal);
    if (!run) {
      return {
        status: 409 as const,
        body: {
          error: {
            code: CONNECTOR_RUNTIME_SYNC_RUN_TERMINAL_ERROR_CODE,
            message: "Run is terminal",
          },
        },
      };
    }

    if (run.status !== "running") {
      if (run.status === null || !isTerminalRunStatus(run.status)) {
        return notFound("Run not found");
      }
      return {
        status: 409 as const,
        body: {
          error: {
            code: CONNECTOR_RUNTIME_SYNC_RUN_TERMINAL_ERROR_CODE,
            message: "Run is terminal",
          },
        },
      };
    }

    const results = await set(resolveConnectorRuntimeTargets$, {
      scope: {
        orgId: run.orgId,
        userId: run.userId,
        runId: run.runId,
      },
      targets: body.data.targets,
    });
    signal.throwIfAborted();
    return {
      status: 200 as const,
      body: { results },
    };
  },
);

const runnerRealtimeTokenInner$ = command(
  async ({ get }, signal: AbortSignal) => {
    if (!isOfficialRunnerAuthorization(get(authorization$))) {
      return unauthorizedAuthenticationRequired;
    }

    const body = await get(runnerRealtimeTokenBody$);
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }

    const { group } = body.data;
    if (!isOfficialRunnerGroup(group)) {
      return forbidden("Official runners can only subscribe to vm0/* groups");
    }

    const tokenRequest = await createRunnerGroupRealtimeToken(group);
    signal.throwIfAborted();

    return { status: 200 as const, body: tokenRequest };
  },
);

function matchesCatalogETag(
  condition: string | undefined,
  etag: string | undefined,
): boolean {
  if (condition?.trim() === "*") {
    return true;
  }
  if (condition === undefined || etag === undefined) {
    return false;
  }
  // Entity tags may contain commas inside quotes. Compare the opaque tag
  // without the optional weak prefix.
  const opaqueTag = etag.slice(2);
  for (const match of condition.matchAll(
    /(?:^|,)\s*(?:W\/)?("[^"]*")\s*(?=,|$)/gu,
  )) {
    if (match[1] === opaqueTag) {
      return true;
    }
  }
  return false;
}

const builtinFirewallsGet$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    if (!isOfficialRunnerAuthorization(get(authorization$))) {
      return unauthorizedAuthenticationRequired;
    }

    const etag = await get(connectorRunnerFirewallCatalogETag$);
    signal.throwIfAborted();
    set(setResHeader$, "Cache-Control", "private, no-cache");
    if (etag !== undefined) {
      set(setResHeader$, "ETag", etag);
    }
    if (matchesCatalogETag(get(request$).header("If-None-Match"), etag)) {
      return { status: 304 as const, body: undefined };
    }

    const catalog = await get(connectorRunnerFirewallCatalog$);
    signal.throwIfAborted();
    return {
      status: 200 as const,
      body: {
        catalogDigest: catalog.catalogDigest,
        catalogVersion: catalog.catalogVersion,
        firewalls: catalog.firewalls,
      },
    };
  },
);

const steeredInputBody$ = bodyResultOf(runnersSteerContract.steered);

const nextSteerableInputInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(authContext$);
    const { runId } = get(pathParamsOf(runnersSteerContract.next));
    if (auth.tokenType !== "sandbox" || auth.runId !== runId) {
      return forbidden("Steering is not available");
    }
    set(writeDb$);
    const result = await set(
      loadNextSteerableInput$,
      { runId, userId: auth.userId, orgId: auth.orgId },
      signal,
    );
    if (result.outcome === "forbidden") {
      return forbidden("Steering is not available");
    }
    return { status: 200 as const, body: { input: result.input } };
  },
);

const declareSteeredInputInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(authContext$);
    const { runId, eventId } = get(pathParamsOf(runnersSteerContract.steered));
    if (auth.tokenType !== "sandbox" || auth.runId !== runId) {
      return forbidden("Steering is not available");
    }
    const body = await get(steeredInputBody$);
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    const result = await set(
      declareSteeredInput$,
      { runId, eventId, userId: auth.userId, orgId: auth.orgId },
      signal,
    );
    switch (result.outcome) {
      case "forbidden": {
        return forbidden("Steering is not available");
      }
      case "not_found": {
        return notFound("Steerable input not found");
      }
      case "conflict": {
        return {
          status: 409 as const,
          body: {
            error:
              result.reason === "run_not_running"
                ? {
                    code: STEERED_INPUT_RUN_NOT_RUNNING_ERROR_CODE,
                    message: "Run is not running",
                  }
                : {
                    code: STEERED_INPUT_ALREADY_CONSUMED_ERROR_CODE,
                    message: "Input was already consumed",
                  },
          },
        };
      }
      case "steered": {
        break;
      }
    }
    if (result.replacementsAppended) {
      await set(
        publishCommittedChatThreadEvents$,
        {
          userId: auth.userId,
          orgId: auth.orgId,
          threadId: result.chatThreadId,
        },
        signal,
      );
      signal.throwIfAborted();
      await set(
        notifyRunningChatRunOfPendingInput$,
        result.chatThreadId,
        signal,
      );
      signal.throwIfAborted();
    }
    return { status: 200 as const, body: { outcome: "steered" as const } };
  },
);

const subscriptionUsageClaimBody$ = bodyResultOf(
  runnersSubscriptionUsageContract.claim,
);
const subscriptionUsagePublishBody$ = bodyResultOf(
  runnersSubscriptionUsageContract.publish,
);

const subscriptionUsageClaimInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    if (!isOfficialRunnerAuthorization(get(authorization$))) {
      return unauthorizedAuthenticationRequired;
    }

    const body = await get(subscriptionUsageClaimBody$);
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }

    const { runId } = get(pathParamsOf(runnersSubscriptionUsageContract.claim));
    set(writeDb$);
    const result = await set(
      claimRunnerSubscriptionUsage$,
      { runId, body: body.data },
      signal,
    );
    signal.throwIfAborted();
    return { status: 200 as const, body: result };
  },
);

const subscriptionUsagePublishInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    if (!isOfficialRunnerAuthorization(get(authorization$))) {
      return unauthorizedAuthenticationRequired;
    }

    const body = await get(subscriptionUsagePublishBody$);
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }

    const { runId } = get(
      pathParamsOf(runnersSubscriptionUsageContract.publish),
    );
    set(writeDb$);
    const result = await set(
      publishRunnerSubscriptionUsage$,
      { runId, body: body.data },
      signal,
    );
    signal.throwIfAborted();
    return { status: 200 as const, body: result };
  },
);

export const runnersRoutes: readonly RouteEntry[] = [
  {
    route: runnersHeartbeatContract.heartbeat,
    handler: heartbeatInner$,
  },
  {
    route: runnersSteerContract.next,
    handler: authRoute(
      { accept: ["sandbox"], acceptAnySandboxCapability: true },
      nextSteerableInputInner$,
    ),
  },
  {
    route: runnersSteerContract.steered,
    handler: authRoute(
      { accept: ["sandbox"], acceptAnySandboxCapability: true },
      declareSteeredInputInner$,
    ),
  },
  {
    route: runnersConnectorRuntimeSyncContract.sync,
    handler: connectorRuntimeSyncInner$,
  },
  {
    route: runnersBuiltinFirewallCatalogContract.get,
    handler: builtinFirewallsGet$,
  },
  {
    route: runnerRealtimeTokenContract.create,
    handler: runnerRealtimeTokenInner$,
  },
  {
    route: runnersSubscriptionUsageContract.claim,
    handler: subscriptionUsageClaimInner$,
  },
  {
    route: runnersSubscriptionUsageContract.publish,
    handler: subscriptionUsagePublishInner$,
  },
];
