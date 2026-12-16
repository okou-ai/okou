import {
  array,
  boolean,
  enum as zEnum,
  object,
  string,
  type output,
} from "zod";
import {
  RUNNER_FINALIZING_PREDECESSOR_PROTECTION_MS,
  type RunnerPreference,
} from "@okouai/api-contracts/contracts/runners";
import {
  DEFAULT_RUNNER_PROFILE,
  DEFAULT_RUNNER_PROFILE_MEMORY_MB,
  DEFAULT_RUNNER_PROFILE_VCPU,
  isCanonicalRunnerHostname,
} from "@okouai/api-contracts/contracts/runner-dispatch";
import { lastThreadRunMeta } from "@okouai/db/schema/last-thread-run-meta";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { queuedChatThreads } from "@okouai/db/schema/queued-chat-thread";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { runnerState } from "@okouai/db/runtime/runner-state";
import {
  and,
  arrayContains,
  asc,
  desc,
  eq,
  gt,
  gte,
  isNotNull,
  ne,
  notExists,
  sql,
  type SQL,
  type SQLWrapper,
} from "drizzle-orm";
import { alias, QueryBuilder } from "drizzle-orm/pg-core";
import { command } from "ccstate";
import {
  parseRawRows,
  pgTimestampWithoutTimezoneToDateSchema,
} from "../../lib/db-raw-rows";
import { zodDriverValueDecoder } from "../../lib/db-structured-result";
import { nowDate } from "../../lib/time";
import { rawSqlReadDb$ } from "../external/db";
import { contextJsonRows, contextProjectionSchema } from "./context-rowset";

const RUNNER_REUSE_ROUTING_WINDOW_MS = 2000;
const RUNNER_EXACT_SANDBOX_ROUTING_WINDOW_MS = Math.min(
  1000,
  RUNNER_REUSE_ROUTING_WINDOW_MS,
);
// A short bridge covers a terminal predecessor before active-producer inventory
// arrives. Only current producer proof earns the longer telemetry-close budget.
const RUNNER_FINALIZING_COMPLETION_BRIDGE_MS = 1500;
// Allow three 60-second routine reports; state changes still report immediately.
const RUNNER_REUSE_STATE_FRESH_MS = 180_000;

const predecessorMeta = alias(lastThreadRunMeta, "reuse_predecessor_meta");
const predecessorRunnerState = alias(runnerState, "predecessor_runner");

export function runnerReuseStateFreshAfter(currentDate: Date): Date {
  return new Date(currentDate.getTime() - RUNNER_REUSE_STATE_FRESH_MS);
}

function advertisedSandboxCondition(args: {
  readonly reuseKey: SQLWrapper;
  readonly profile: SQLWrapper;
  readonly sourceRunId?: SQLWrapper;
}): SQL {
  const reusableSandbox =
    args.sourceRunId !== undefined
      ? sql`jsonb_build_object(
        'profile', cast(${args.profile} as text),
        'sourceRunId', cast(${args.sourceRunId} as text)
      )`
      : sql`jsonb_build_object('profile', cast(${args.profile} as text))`;
  const heldSandboxStates = sql`jsonb_build_array(
    jsonb_build_object(
      'reuseKey', cast(${args.reuseKey} as text),
      'reusableSandbox', ${reusableSandbox}
    )
  )`;
  return arrayContains(runnerState.heldSandboxStates, heldSandboxStates);
}

function activeProducerCondition(args: {
  readonly inventory:
    | typeof runnerState.activeReuseProducers
    | typeof predecessorRunnerState.activeReuseProducers;
  readonly reuseKey: SQLWrapper;
  readonly profile: SQLWrapper;
  readonly sourceRunId: SQLWrapper;
}): SQL {
  return arrayContains(
    args.inventory,
    sql`jsonb_build_array(jsonb_build_object(
      'runId', cast(${args.sourceRunId} as text),
      'reuseKey', cast(${args.reuseKey} as text),
      'profile', cast(${args.profile} as text)
    ))`,
  );
}

function advertisedHomeCondition(args: {
  readonly reuseKey: SQLWrapper;
  readonly profile: SQLWrapper;
  readonly sourceRunId?: SQLWrapper;
}): SQL {
  const homeCache =
    args.sourceRunId === undefined
      ? sql`jsonb_build_object('profile', cast(${args.profile} as text), 'homeAffinityVersion', 1)`
      : sql`jsonb_build_object('profile', cast(${args.profile} as text), 'homeAffinityVersion', 1,
        'sourceRunId', cast(${args.sourceRunId} as text))`;
  const heldHomeStates = sql`jsonb_build_array(jsonb_build_object(
    'reuseKey', cast(${args.reuseKey} as text),
    'homeCaches', jsonb_build_array(${homeCache})
  ))`;
  return arrayContains(runnerState.heldHomeStates, heldHomeStates);
}

type PositiveRunnerPreference = Extract<
  RunnerPreference,
  { kind: "preference" }
>;

type PredecessorHome = Extract<
  PositiveRunnerPreference,
  { tier: "predecessorHome" }
>["home"];

function advertisedReuseConditions(
  args: {
    readonly profile: string;
    readonly reuseKey: string;
    readonly shouldLookUpExactSandbox: boolean;
    readonly shouldLookUpGenericReuse: boolean;
  },
  predecessorRunId: SQLWrapper,
) {
  const identity = {
    reuseKey: sql.param(args.reuseKey),
    profile: sql.param(args.profile),
  };
  return {
    reusableCondition: args.shouldLookUpGenericReuse
      ? advertisedSandboxCondition(identity)
      : sql`false`,
    homeCondition: args.shouldLookUpGenericReuse
      ? advertisedHomeCondition(identity)
      : sql`false`,
    exactSandboxCondition: args.shouldLookUpExactSandbox
      ? advertisedSandboxCondition({
          ...identity,
          sourceRunId: predecessorRunId,
        })
      : sql`false`,
    advertisedPredecessorHomeCondition: args.shouldLookUpGenericReuse
      ? advertisedHomeCondition({ ...identity, sourceRunId: predecessorRunId })
      : sql`false`,
  };
}

function dispatchableRunnerCondition(args: {
  readonly runnerGroup: string;
  readonly profile: string;
  readonly freshAfter: Date;
}) {
  return and(
    eq(runnerState.runnerGroup, args.runnerGroup),
    eq(runnerState.mode, "running"),
    eq(runnerState.ingressServiceActive, true),
    gt(runnerState.lastSeenAt, args.freshAfter),
    gt(runnerState.heartbeatGeneration, 0),
    arrayContains(runnerState.admittableProfiles, [args.profile]),
  );
}

export const warmRunnerHintSchema = object({
  hostname: string(),
  source: zEnum(["predecessor", "blank"]),
});
export type WarmRunnerHint = output<typeof warmRunnerHintSchema>;

const warmRunnerHintDecoder = zodDriverValueDecoder(
  warmRunnerHintSchema.nullable(),
);

function dispatchableDefaultProfileRunnerCondition(
  runnerGroup: string,
  at: Date,
) {
  return and(
    dispatchableRunnerCondition({
      runnerGroup,
      profile: DEFAULT_RUNNER_PROFILE,
      freshAfter: runnerReuseStateFreshAfter(at),
    }),
    isNotNull(runnerState.runnerHostname),
    ne(runnerState.runnerHostname, ""),
    gte(runnerState.totalVcpu, DEFAULT_RUNNER_PROFILE_VCPU),
    gte(runnerState.totalMemoryMb, DEFAULT_RUNNER_PROFILE_MEMORY_MB),
  );
}

function blankWarmRunnerHintSubquery(runnerGroup: string, at: Date) {
  const headroom = sql`greatest(
    0::double precision,
    least(
      (${runnerState.totalVcpu} - ${runnerState.allocatedVcpu})::double precision / ${DEFAULT_RUNNER_PROFILE_VCPU}::double precision,
      (${runnerState.totalMemoryMb} - ${runnerState.allocatedMemoryMb})::double precision / ${DEFAULT_RUNNER_PROFILE_MEMORY_MB}::double precision,
      CASE
        WHEN ${runnerState.maxConcurrent} = 0 THEN 'Infinity'::double precision
        ELSE (${runnerState.maxConcurrent} - ${runnerState.runningCount})::double precision
      END
    )
  )`;
  return new QueryBuilder()
    .select({
      hint: sql`jsonb_build_object(
        'hostname', ${runnerState.runnerHostname},
        'source', 'blank'
      )`,
    })
    .from(runnerState)
    .where(dispatchableDefaultProfileRunnerCondition(runnerGroup, at))
    .orderBy(desc(headroom), sql`random()`)
    .limit(1);
}

/**
 * Only a TLS hint. A replacement process may serve the same ingress host, and
 * a Blank hint picks one equal-headroom candidate uniformly at random.
 */
export function threadWarmRunnerHintSql(
  runnerGroup: string | undefined,
  at: Date,
  mode: "existing" | "new",
) {
  if (!runnerGroup || !isOfficialRunnerGroup(runnerGroup)) {
    return sql`NULL`.mapWith(warmRunnerHintDecoder);
  }
  const blankSubquery = blankWarmRunnerHintSubquery(runnerGroup, at);
  if (mode === "new") {
    return sql`(${blankSubquery})`.mapWith(warmRunnerHintDecoder);
  }
  const query = new QueryBuilder();
  const predecessorSubquery = query
    .select({
      hint: sql`jsonb_build_object(
        'hostname', ${runnerState.runnerHostname},
        'source', 'predecessor'
      )`,
    })
    .from(predecessorMeta)
    .innerJoin(
      runnerState,
      eq(runnerState.runnerHostname, predecessorMeta.runnerHostname),
    )
    .where(
      and(
        eq(predecessorMeta.chatThreadId, chatThreads.id),
        eq(predecessorMeta.runnerGroup, runnerGroup),
        eq(predecessorMeta.runnerProfile, DEFAULT_RUNNER_PROFILE),
        dispatchableDefaultProfileRunnerCondition(runnerGroup, at),
      ),
    )
    .limit(1);
  return sql`CASE
    WHEN ${isNotNull(chatThreads.id)}
      AND ${notExists(
        query
          .select({ id: activeAgentRuns.runId })
          .from(activeAgentRuns)
          .where(eq(activeAgentRuns.chatThreadId, chatThreads.id)),
      )}
      AND ${notExists(
        query
          .select({ id: queuedChatThreads.chatThreadId })
          .from(queuedChatThreads)
          .where(eq(queuedChatThreads.chatThreadId, chatThreads.id)),
      )}
    THEN COALESCE(
      (${predecessorSubquery}),
      CASE
        WHEN ${notExists(
          query
            .select({ chatThreadId: lastThreadRunMeta.chatThreadId })
            .from(lastThreadRunMeta)
            .where(eq(lastThreadRunMeta.chatThreadId, chatThreads.id)),
        )}
        THEN (${blankSubquery})
      END
    )
  END`.mapWith(warmRunnerHintDecoder);
}

function runnerReuseCandidatePlan(args: {
  readonly chatThreadId: string;
  readonly runnerGroup: string;
  readonly profile: string;
  readonly reuseKey: string;
  readonly freshAfter: Date;
  readonly shouldLookUpExactSandbox: boolean;
  readonly shouldLookUpGenericReuse: boolean;
  readonly shouldLookUpFinalizingProducer: boolean;
  readonly predecessorRunId: SQLWrapper;
}) {
  const predecessorRunId = sql`${args.predecessorRunId}::uuid`;
  const {
    reusableCondition,
    homeCondition,
    exactSandboxCondition,
    advertisedPredecessorHomeCondition,
  } = advertisedReuseConditions(args, predecessorRunId);
  const producerCondition = args.shouldLookUpFinalizingProducer
    ? activeProducerCondition({
        inventory: runnerState.activeReuseProducers,
        reuseKey: sql.param(args.reuseKey),
        profile: sql.param(args.profile),
        sourceRunId: predecessorMeta.lastRunId,
      })
    : sql`false`;
  // The snapshot records identity and inventory. Only the selector decides
  // whether a completion is recent enough to predict a pending publication.
  const sameProfile = and(
    eq(predecessorMeta.runnerGroup, args.runnerGroup),
    eq(predecessorMeta.runnerProfile, args.profile),
  );
  const sameProcess = and(
    sameProfile,
    eq(runnerState.runnerId, predecessorMeta.runnerId),
    eq(
      runnerState.heartbeatGeneration,
      predecessorMeta.runnerHeartbeatGeneration,
    ),
  );
  const sameHost = and(
    sameProfile,
    ne(predecessorMeta.runnerHostname, ""),
    eq(runnerState.runnerHostname, predecessorMeta.runnerHostname),
  );
  // A replacement can serve this host while the old process is draining.
  // Only its original, fresh generation can attest to work in progress.
  const predecessorOnHost = and(
    eq(
      predecessorRunnerState.heartbeatGeneration,
      predecessorMeta.runnerHeartbeatGeneration,
    ),
    eq(predecessorRunnerState.runnerGroup, args.runnerGroup),
    gt(predecessorRunnerState.lastSeenAt, args.freshAfter),
    gt(predecessorRunnerState.heartbeatGeneration, 0),
    eq(predecessorRunnerState.runnerHostname, predecessorMeta.runnerHostname),
  );
  const hostProducer = and(
    predecessorOnHost,
    activeProducerCondition({
      inventory: predecessorRunnerState.activeReuseProducers,
      reuseKey: sql.param(args.reuseKey),
      profile: sql.param(args.profile),
      sourceRunId: predecessorMeta.lastRunId,
    }),
  );
  const draining = and(
    predecessorOnHost,
    eq(predecessorRunnerState.mode, "draining"),
  );
  return {
    fields: {
      hasAdvertisedPredecessorSandbox: exactSandboxCondition,
      hasAdvertisedPredecessorHome: advertisedPredecessorHomeCondition,
      isPredecessorProcess: sql`coalesce(${sameProcess}, false)`,
      hasPredecessorHostLocation: sql`coalesce(${sameHost}, false)`,
      predecessorRunnerHasActiveProducer: sql`coalesce(${hostProducer}, false)`,
      predecessorRunnerDraining: sql`coalesce(${draining}, false)`,
      candidateRunnerHasActiveProducer: producerCondition,
      hasReusableSandbox: reusableCondition,
      hasHomeCache: homeCondition,
    },
    joinCondition: and(
      eq(predecessorMeta.chatThreadId, sql`${args.chatThreadId}::uuid`),
      eq(predecessorMeta.lastRunId, predecessorRunId),
    ),
    where: dispatchableRunnerCondition(args),
  };
}

// Compute the live deadlines once per selection, always from the original
// admission time. Before admission all inventories are worth fetching.
function runnerReuseWindows(admittedAt: Date | null, currentDate: Date) {
  const now = currentDate.getTime();
  const start = admittedAt?.getTime() ?? now;
  function activeUntil(duration: number) {
    const until = start + duration;
    return until > now ? until : undefined;
  }
  return {
    now,
    exact: activeUntil(RUNNER_EXACT_SANDBOX_ROUTING_WINDOW_MS),
    generic: activeUntil(RUNNER_REUSE_ROUTING_WINDOW_MS),
    finalizing: activeUntil(RUNNER_FINALIZING_PREDECESSOR_PROTECTION_MS),
  };
}

export interface DirectRunCandidateSnapshotInput {
  readonly chatThreadId: string;
  readonly runnerGroup: string;
  readonly profile: string;
  readonly reuseKey: string;
  readonly predecessorRunId: string | null;
}

export function runnerReuseKey(chatThreadId: string): string {
  return `thread:${chatThreadId}`;
}

export function isOfficialRunnerGroup(group: string): boolean {
  return group.split("/")[0] === "vm0";
}

const directRunCandidateColumns = Object.freeze({
  runnerId: runnerState.runnerId,
  heartbeatGeneration: runnerState.heartbeatGeneration,
  hostname: runnerState.runnerHostname,
  totalVcpu: runnerState.totalVcpu,
  allocatedVcpu: runnerState.allocatedVcpu,
  totalMemoryMb: runnerState.totalMemoryMb,
  allocatedMemoryMb: runnerState.allocatedMemoryMb,
  maxConcurrent: runnerState.maxConcurrent,
  runningCount: runnerState.runningCount,
});

const directRunCandidateRowSchema = contextProjectionSchema(
  directRunCandidateColumns,
).and(
  object({
    predecessorCompletedAt: pgTimestampWithoutTimezoneToDateSchema.nullable(),
    hasAdvertisedPredecessorSandbox: boolean(),
    hasAdvertisedPredecessorHome: boolean(),
    isPredecessorProcess: boolean(),
    predecessorRunnerHasActiveProducer: boolean(),
    predecessorRunnerDraining: boolean(),
    candidateRunnerHasActiveProducer: boolean(),
    hasReusableSandbox: boolean(),
    hasHomeCache: boolean(),
    hasPredecessorHostLocation: boolean(),
  }),
);

export const directRunCandidateRowsSchema = array(directRunCandidateRowSchema);
export type DirectRunCandidateRows = output<
  typeof directRunCandidateRowsSchema
>;

export function directRunCandidateRowsSql(
  input: Omit<DirectRunCandidateSnapshotInput, "predecessorRunId"> & {
    readonly predecessorRunId: SQLWrapper;
  },
  createdAt: Date | null,
) {
  if (input.profile !== DEFAULT_RUNNER_PROFILE) {
    throw new Error("Unsupported direct Run profile");
  }
  const currentDate = nowDate();
  const windows = runnerReuseWindows(createdAt, currentDate);
  const plan = runnerReuseCandidatePlan({
    ...input,
    shouldLookUpGenericReuse: windows.generic !== undefined,
    shouldLookUpFinalizingProducer: windows.finalizing !== undefined,
    shouldLookUpExactSandbox: windows.exact !== undefined,
    freshAfter: runnerReuseStateFreshAfter(currentDate),
  });
  const fields = Object.entries({
    ...directRunCandidateColumns,
    heartbeatGeneration: sql`${runnerState.heartbeatGeneration}::text`,
    predecessorCompletedAt: predecessorMeta.completedAt,
    ...plan.fields,
  }).flatMap(([name, value]) => {
    return [sql`${name}::text`, sql`${value}`];
  });
  return contextJsonRows(
    new QueryBuilder()
      .select({
        payload: sql`jsonb_build_object(${sql.join(fields, sql`, `)})`
          .mapWith(zodDriverValueDecoder(directRunCandidateRowSchema))
          .as("payload"),
      })
      .from(runnerState)
      .leftJoin(predecessorMeta, plan.joinCondition)
      .leftJoin(
        predecessorRunnerState,
        eq(predecessorRunnerState.runnerId, predecessorMeta.runnerId),
      )
      .where(plan.where)
      .orderBy(asc(runnerState.runnerId)),
  );
}

export function observeDirectRunCandidates(
  rows: DirectRunCandidateRows,
  preferredTieBreakHostname?: string,
) {
  // Freeze one random tie-break permutation per snapshot so early connection
  // warming and dispatch ranking agree on equal-headroom candidates.
  const tieBreak = rows.map((_, index) => {
    return index;
  });
  for (let i = tieBreak.length - 1; i > 0; i--) {
    const j = Math.floor(Math.random() * (i + 1));
    const a = tieBreak[i];
    const b = tieBreak[j];
    if (a !== undefined && b !== undefined) {
      tieBreak[i] = b;
      tieBreak[j] = a;
    }
  }
  if (
    preferredTieBreakHostname !== undefined &&
    isCanonicalRunnerHostname(preferredTieBreakHostname)
  ) {
    for (let i = 0; i < rows.length; i++) {
      if (rows[i]?.hostname === preferredTieBreakHostname) {
        tieBreak[i] = (tieBreak[i] ?? i) - rows.length;
      }
    }
  }
  return { rows, tieBreak, observedAt: nowDate() };
}

const directRunCandidatesResultSchema = object({
  candidates: directRunCandidateRowsSchema,
});

/** Read dispatchable processes and their reuse evidence in one snapshot. */
export const readDirectRunCandidateSnapshot$ = command(
  async (
    { get },
    input: DirectRunCandidateSnapshotInput,
    createdAt: Date | null,
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    const candidates = directRunCandidateRowsSql(
      { ...input, predecessorRunId: sql`${input.predecessorRunId}` },
      createdAt,
    );
    const [row] = parseRawRows(
      directRunCandidatesResultSchema,
      await get(rawSqlReadDb$).execute(sql`SELECT ${candidates} AS candidates`),
    );
    signal.throwIfAborted();
    if (!row) {
      throw new Error("Runner candidate query returned no row");
    }
    return observeDirectRunCandidates(row.candidates);
  },
);

export type DirectRunCandidate = PositiveRunnerPreference["runnerIdentity"] & {
  readonly hostname: string;
  readonly reuse: RunnerPreference;
};

// Rank the evidence still valid at selection time. A finalizing process can
// become a location-only hint while another process is considering an offer.
const reusePriority = {
  exactSandbox: 7,
  finalizingPredecessor: 6,
  advertised: 5,
  expected: 4,
  reusableSandbox: 3,
  homeCache: 2,
  location: 1,
} as const;

export function selectDirectRunCandidate(
  { rows, tieBreak }: ReturnType<typeof observeDirectRunCandidates>,
  input: { readonly predecessorRunId: string | null; readonly createdAt: Date },
  evaluatedAt: Date,
  attempted?: ReadonlySet<string>,
): DirectRunCandidate | undefined {
  const windows = runnerReuseWindows(input.createdAt, evaluatedAt);
  let best: DirectRunCandidate | undefined;
  let bestPriority = 0;
  let bestScore = -1;
  let bestTieBreak = Infinity;
  for (const [index, row] of rows.entries()) {
    if (
      attempted?.has(row.runnerId) ||
      row.hostname === null ||
      !isCanonicalRunnerHostname(row.hostname) ||
      row.totalVcpu < DEFAULT_RUNNER_PROFILE_VCPU ||
      row.totalMemoryMb < DEFAULT_RUNNER_PROFILE_MEMORY_MB
    ) {
      continue;
    }
    const runnerIdentity = {
      runnerId: row.runnerId,
      heartbeatGeneration: row.heartbeatGeneration,
    };
    const reuse = runnerReusePreferenceResult(
      row,
      runnerIdentity,
      input.predecessorRunId,
      windows,
    );
    // SQL orders equal preferences by runner ID. Only cold candidates use
    // capacity and the snapshot's random tie-break.
    if (reuse.kind === "preference") {
      const tier =
        reuse.tier === "predecessorHome" ? reuse.home.evidence : reuse.tier;
      const priority = reusePriority[tier];
      if (priority > bestPriority) {
        best = { ...runnerIdentity, hostname: row.hostname, reuse };
        if (priority === reusePriority.exactSandbox) {
          return best;
        }
        bestPriority = priority;
      }
      continue;
    }
    if (bestPriority > 0) {
      continue;
    }
    const score = Math.max(
      0,
      Math.min(
        (row.totalVcpu - row.allocatedVcpu) / DEFAULT_RUNNER_PROFILE_VCPU,
        (row.totalMemoryMb - row.allocatedMemoryMb) /
          DEFAULT_RUNNER_PROFILE_MEMORY_MB,
        row.maxConcurrent === 0
          ? Infinity
          : row.maxConcurrent - row.runningCount,
      ),
    );
    const tie = tieBreak[index] ?? index;
    if (score > bestScore || (score === bestScore && tie < bestTieBreak)) {
      best = { ...runnerIdentity, hostname: row.hostname, reuse };
      bestScore = score;
      bestTieBreak = tie;
    }
  }
  return best;
}

function runnerReusePreferenceResult(
  candidate: DirectRunCandidateRows[number],
  runnerIdentity: PositiveRunnerPreference["runnerIdentity"],
  predecessorRunId: string | null,
  windows: ReturnType<typeof runnerReuseWindows>,
): RunnerPreference {
  if (
    windows.exact !== undefined &&
    candidate.hasAdvertisedPredecessorSandbox
  ) {
    if (!predecessorRunId) {
      throw new Error("Exact sandbox preference is missing its predecessor");
    }
    return {
      kind: "preference",
      runnerIdentity,
      tier: "exactSandbox",
      predecessorRunId,
      expiresAt: new Date(windows.exact).toISOString(),
    };
  }

  const bridge = candidate.predecessorCompletedAt
    ? candidate.predecessorCompletedAt.getTime() +
      RUNNER_FINALIZING_COMPLETION_BRIDGE_MS
    : undefined;
  const bridgeUntil =
    bridge !== undefined &&
    bridge > windows.now &&
    windows.finalizing !== undefined
      ? Math.min(bridge, windows.finalizing)
      : undefined;
  const finalizingUntil = candidate.candidateRunnerHasActiveProducer
    ? windows.finalizing
    : bridgeUntil;
  if (candidate.isPredecessorProcess && finalizingUntil !== undefined) {
    if (!candidate.predecessorCompletedAt || !predecessorRunId) {
      throw new Error(
        "Finalizing predecessor is missing its identity or completion time",
      );
    }
    return {
      kind: "preference",
      runnerIdentity,
      tier: "finalizingPredecessor",
      predecessorRunId,
      expiresAt: new Date(finalizingUntil).toISOString(),
    };
  }

  if (windows.generic === undefined) {
    return { kind: "noPreference", reason: "expired" };
  }
  const home = predecessorHomePreference(
    candidate,
    windows.generic,
    candidate.predecessorRunnerHasActiveProducer
      ? windows.finalizing
      : bridgeUntil,
  );
  if (home) {
    if (!predecessorRunId) {
      throw new Error("Predecessor Home preference is missing its identity");
    }
    return {
      kind: "preference",
      runnerIdentity,
      tier: "predecessorHome",
      predecessorRunId,
      expiresAt: new Date(windows.generic).toISOString(),
      home,
    };
  }
  if (!candidate.hasReusableSandbox && !candidate.hasHomeCache) {
    return { kind: "noPreference", reason: "noViableHolder" };
  }
  return {
    kind: "preference",
    runnerIdentity,
    tier: candidate.hasReusableSandbox ? "reusableSandbox" : "homeCache",
    expiresAt: new Date(windows.generic).toISOString(),
  };
}

function predecessorHomePreference(
  candidate: DirectRunCandidateRows[number],
  routingUntil: number,
  publicationUntil: number | undefined,
): PredecessorHome | undefined {
  if (candidate.hasAdvertisedPredecessorHome) {
    return { evidence: "advertised" };
  }
  if (!candidate.hasPredecessorHostLocation) {
    return undefined;
  }
  if (publicationUntil !== undefined) {
    return {
      evidence: "expected",
      homeWaitUntil: new Date(publicationUntil).toISOString(),
    };
  }
  // Location alone ranks below an advertised generic Sandbox or Home.
  if (candidate.hasReusableSandbox || candidate.hasHomeCache) {
    return undefined;
  }
  // Draining also reclaims parked Sandboxes after their producers leave ActiveRuns.
  return candidate.predecessorRunnerDraining
    ? {
        evidence: "location",
        homeWaitUntil: new Date(routingUntil).toISOString(),
      }
    : { evidence: "location" };
}
