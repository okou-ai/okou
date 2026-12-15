import { array, boolean, enum as zEnum, object, type output } from "zod";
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
  eq,
  gt,
  gte,
  isNotNull,
  ne,
  notExists,
  or,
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
import {
  nullableDriverValueDecoder,
  zodDriverValueDecoder,
} from "../../lib/db-structured-result";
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
const predecessorHomeEvidenceKindSchema = zEnum([
  "advertised",
  "expected",
  "location",
]);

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
  return sql`(
    ${arrayContains(runnerState.heldHomeStates, heldHomeStates)}
    AND ${arrayContains(runnerState.admittableProfiles, sql`jsonb_build_array(cast(${args.profile} as text))`)}
  )`;
}

function finalizingPredecessorCondition(args: {
  readonly runnerId: SQLWrapper;
  readonly heartbeatGeneration: SQLWrapper;
  readonly runnerGroup: string;
  readonly profile: SQLWrapper;
  readonly completedAfter: Date;
  readonly activeProducer: SQL;
}): SQL | undefined {
  // The recent-completion guard also covers a current Runner whose first
  // producer-bearing heartbeat has not reached the API yet. The process
  // generation and short completion deadline bound that advisory preference.
  // admittableProfiles is remaining capacity, so it may be empty while this
  // process is still finalizing. Direct dispatch checks profile eligibility
  // before using this advisory preference.
  return and(
    or(
      gt(predecessorMeta.completedAt, args.completedAfter),
      args.activeProducer,
    ),
    eq(predecessorMeta.runnerGroup, args.runnerGroup),
    isNotNull(predecessorMeta.runnerProfile),
    eq(predecessorMeta.runnerProfile, args.profile),
    isNotNull(predecessorMeta.runnerId),
    isNotNull(predecessorMeta.runnerHeartbeatGeneration),
    eq(args.runnerId, predecessorMeta.runnerId),
    eq(args.heartbeatGeneration, predecessorMeta.runnerHeartbeatGeneration),
  );
}

/** Predecessor placement survives the publishing process and is only advisory. */
function predecessorHostCondition(args: {
  readonly runnerGroup: string;
  readonly profile: SQLWrapper;
}): SQL {
  return (
    and(
      eq(predecessorMeta.runnerGroup, args.runnerGroup),
      eq(predecessorMeta.runnerProfile, args.profile),
      isNotNull(predecessorMeta.runnerHostname),
      ne(predecessorMeta.runnerHostname, ""),
      eq(runnerState.runnerHostname, predecessorMeta.runnerHostname),
      arrayContains(
        runnerState.admittableProfiles,
        sql`jsonb_build_array(cast(${args.profile} as text))`,
      ),
    ) ?? sql`false`
  );
}

function predecessorHomeEvidenceConditions(args: {
  readonly runnerGroup: string;
  readonly reuseKey: SQLWrapper;
  readonly profile: SQLWrapper;
  readonly freshAfter: Date;
  readonly completedAfter: Date;
}) {
  const hostLocation = predecessorHostCondition(args);
  const currentPredecessorProcess = and(
    eq(predecessorRunnerState.runnerId, predecessorMeta.runnerId),
    eq(
      predecessorRunnerState.heartbeatGeneration,
      predecessorMeta.runnerHeartbeatGeneration,
    ),
    eq(predecessorRunnerState.runnerGroup, args.runnerGroup),
    gt(predecessorRunnerState.lastSeenAt, args.freshAfter),
    gt(predecessorRunnerState.heartbeatGeneration, 0),
    eq(predecessorRunnerState.runnerHostname, predecessorMeta.runnerHostname),
  );
  const activeProducer =
    and(
      currentPredecessorProcess,
      activeProducerCondition({
        inventory: predecessorRunnerState.activeReuseProducers,
        reuseKey: args.reuseKey,
        profile: args.profile,
        sourceRunId: predecessorMeta.lastRunId,
      }),
    ) ?? sql`false`;
  return {
    hostLocation,
    activeProducer,
    // Draining also reclaims parked sandboxes after their producers leave ActiveRuns.
    draining: and(
      currentPredecessorProcess,
      eq(predecessorRunnerState.mode, "draining"),
    ),
    expectedPublication:
      and(
        hostLocation,
        or(
          gt(predecessorMeta.completedAt, args.completedAfter),
          activeProducer,
        ),
      ) ?? sql`false`,
  };
}

type PositiveRunnerPreference = Extract<
  RunnerPreference,
  { kind: "preference" }
>;

interface RunnerReuseCandidate {
  readonly runnerIdentity: PositiveRunnerPreference["runnerIdentity"];
  readonly hasAdvertisedPredecessorSandbox: boolean;
  readonly hasLocalFinalizingPredecessor: boolean;
  readonly predecessorHomeEvidence: output<
    typeof predecessorHomeEvidenceKindSchema
  > | null;
  readonly predecessorRunnerHasActiveProducer: boolean;
  readonly predecessorRunnerDraining: boolean;
  readonly candidateRunnerHasActiveProducer: boolean;
  readonly hasReusableSandbox: boolean;
  readonly hasHomeCache: boolean;
  readonly hasPredecessorHostLocation: boolean;
  readonly predecessorCompletedAt: Date | null;
  readonly predecessorRunId: string | null;
}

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

/** Only a TLS hint. A replacement process may serve the same ingress host. */
export function predecessorWarmHostnameSql(
  runnerGroup: string | undefined,
  at: Date,
) {
  if (!runnerGroup || !isOfficialRunnerGroup(runnerGroup)) {
    return sql`NULL`.mapWith(
      nullableDriverValueDecoder(runnerState.runnerHostname),
    );
  }
  const query = new QueryBuilder();
  const host = query
    .select({ hostname: runnerState.runnerHostname })
    .from(predecessorMeta)
    .innerJoin(
      runnerState,
      eq(runnerState.runnerHostname, predecessorMeta.runnerHostname),
    )
    .where(
      and(
        eq(predecessorMeta.chatThreadId, chatThreads.id),
        eq(predecessorMeta.lastRunId, chatThreads.frameworkSessionRunId),
        eq(predecessorMeta.runnerGroup, runnerGroup),
        eq(predecessorMeta.runnerProfile, DEFAULT_RUNNER_PROFILE),
        dispatchableRunnerCondition({
          runnerGroup,
          profile: DEFAULT_RUNNER_PROFILE,
          freshAfter: runnerReuseStateFreshAfter(at),
        }),
        gte(runnerState.totalVcpu, DEFAULT_RUNNER_PROFILE_VCPU),
        gte(runnerState.totalMemoryMb, DEFAULT_RUNNER_PROFILE_MEMORY_MB),
        notExists(
          query
            .select({ id: activeAgentRuns.runId })
            .from(activeAgentRuns)
            .where(eq(activeAgentRuns.chatThreadId, chatThreads.id)),
        ),
        notExists(
          query
            .select({ id: queuedChatThreads.chatThreadId })
            .from(queuedChatThreads)
            .where(eq(queuedChatThreads.chatThreadId, chatThreads.id)),
        ),
      ),
    )
    .limit(1);
  return sql`(${host})`.mapWith(
    nullableDriverValueDecoder(runnerState.runnerHostname),
  );
}

function runnerReuseCandidatePlan(args: {
  readonly chatThreadId: string;
  readonly runnerGroup: string;
  readonly profile: string;
  readonly reuseKey: string;
  readonly freshAfter: Date;
  readonly shouldLookUpExactSandbox: boolean;
  readonly shouldLookUpGenericReuse: boolean;
  readonly finalizingCompletedAfter: Date;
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
  const finalizingCondition =
    (args.shouldLookUpFinalizingProducer
      ? finalizingPredecessorCondition({
          runnerId: runnerState.runnerId,
          heartbeatGeneration: runnerState.heartbeatGeneration,
          runnerGroup: args.runnerGroup,
          profile: sql.param(args.profile),
          completedAfter: args.finalizingCompletedAfter,
          activeProducer: producerCondition,
        })
      : undefined) ?? sql`false`;
  const predecessorHome = predecessorHomeEvidenceConditions({
    runnerGroup: args.runnerGroup,
    reuseKey: sql.param(args.reuseKey),
    profile: sql.param(args.profile),
    freshAfter: args.freshAfter,
    completedAfter: args.finalizingCompletedAfter,
  });
  const expectedHome = args.shouldLookUpGenericReuse
    ? predecessorHome.expectedPublication
    : sql`false`;
  const locationHome = args.shouldLookUpGenericReuse
    ? predecessorHome.hostLocation
    : sql`false`;
  const homeEvidence = sql`CASE
    WHEN ${advertisedPredecessorHomeCondition} THEN 'advertised'
    WHEN ${expectedHome} THEN 'expected'
    WHEN ${locationHome} AND NOT (${homeCondition} OR ${reusableCondition}) THEN 'location'
    ELSE NULL
  END`;
  return {
    fields: {
      hasAdvertisedPredecessorSandbox: exactSandboxCondition,
      hasLocalFinalizingPredecessor: sql`coalesce(${finalizingCondition}, false)`,
      predecessorHomeEvidence: homeEvidence,
      predecessorRunnerHasActiveProducer: sql`coalesce(${predecessorHome.activeProducer}, false)`,
      predecessorRunnerDraining: sql`coalesce(${predecessorHome.draining}, false)`,
      candidateRunnerHasActiveProducer: producerCondition,
      hasReusableSandbox: reusableCondition,
      hasHomeCache: homeCondition,
      hasPredecessorHostLocation: sql`coalesce(${predecessorHome.hostLocation}, false)`,
    },
    joinCondition: and(
      eq(predecessorMeta.chatThreadId, sql`${args.chatThreadId}::uuid`),
      eq(predecessorMeta.lastRunId, predecessorRunId),
    ),
    where: dispatchableRunnerCondition(args),
  };
}

function predecessorCompletionBridgeActive(
  candidate: RunnerReuseCandidate,
  currentDate: Date,
): boolean {
  return (
    candidate.predecessorCompletedAt !== null &&
    candidate.predecessorCompletedAt.getTime() +
      RUNNER_FINALIZING_COMPLETION_BRIDGE_MS >
      currentDate.getTime()
  );
}

function runnerReuseLookupStages(
  args: {
    readonly admittedAt: Date | null;
  },
  currentDate: Date,
) {
  const currentTime = currentDate.getTime();
  const startedAt = args.admittedAt?.getTime();
  return {
    shouldLookUpGenericReuse:
      startedAt === undefined ||
      startedAt + RUNNER_REUSE_ROUTING_WINDOW_MS > currentTime,
    shouldLookUpFinalizingProducer:
      startedAt === undefined ||
      startedAt + RUNNER_FINALIZING_PREDECESSOR_PROTECTION_MS > currentTime,
    shouldLookUpExactSandbox:
      startedAt === undefined ||
      startedAt + RUNNER_EXACT_SANDBOX_ROUTING_WINDOW_MS > currentTime,
  };
}

function runnerReuseLookupExpired(
  stages: ReturnType<typeof runnerReuseLookupStages>,
): boolean {
  return (
    !stages.shouldLookUpGenericReuse &&
    !stages.shouldLookUpFinalizingProducer &&
    !stages.shouldLookUpExactSandbox
  );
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
    hasLocalFinalizingPredecessor: boolean(),
    predecessorHomeEvidence: predecessorHomeEvidenceKindSchema.nullable(),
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
  const plan = runnerReuseCandidatePlan({
    ...input,
    ...runnerReuseLookupStages({ admittedAt: createdAt }, currentDate),
    freshAfter: runnerReuseStateFreshAfter(currentDate),
    finalizingCompletedAfter: new Date(
      currentDate.getTime() - RUNNER_FINALIZING_COMPLETION_BRIDGE_MS,
    ),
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

export function observeDirectRunCandidates(rows: DirectRunCandidateRows) {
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
    const reuse = runnerReusePreferenceResult({
      candidate: {
        ...row,
        runnerIdentity,
        predecessorRunId: input.predecessorRunId,
      },
      admittedAt: input.createdAt,
      currentDate: evaluatedAt,
    });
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

function runnerReusePreferenceResult(args: {
  readonly candidate: RunnerReuseCandidate;
  readonly admittedAt: Date;
  readonly currentDate: Date;
}): RunnerPreference {
  const { candidate, admittedAt, currentDate } = args;
  const stages = runnerReuseLookupStages({ admittedAt }, currentDate);
  if (runnerReuseLookupExpired(stages)) {
    return { kind: "noPreference", reason: "expired" };
  }
  const reuseRoutingExpiresAt = new Date(
    admittedAt.getTime() + RUNNER_REUSE_ROUTING_WINDOW_MS,
  );
  const predecessorWaitUntil = new Date(
    admittedAt.getTime() + RUNNER_FINALIZING_PREDECESSOR_PROTECTION_MS,
  );
  const exactSandboxRoutingExpiresAt = new Date(
    admittedAt.getTime() + RUNNER_EXACT_SANDBOX_ROUTING_WINDOW_MS,
  );

  if (
    stages.shouldLookUpExactSandbox &&
    candidate.hasAdvertisedPredecessorSandbox
  ) {
    if (!candidate.predecessorRunId) {
      throw new Error("Exact sandbox preference is missing its predecessor");
    }
    return {
      kind: "preference",
      runnerIdentity: candidate.runnerIdentity,
      tier: "exactSandbox",
      predecessorRunId: candidate.predecessorRunId,
      expiresAt: exactSandboxRoutingExpiresAt.toISOString(),
    };
  }

  const completionBridgeActive = predecessorCompletionBridgeActive(
    candidate,
    currentDate,
  );
  if (
    stages.shouldLookUpFinalizingProducer &&
    candidate.hasLocalFinalizingPredecessor &&
    (candidate.candidateRunnerHasActiveProducer || completionBridgeActive)
  ) {
    if (!candidate.predecessorCompletedAt || !candidate.predecessorRunId) {
      throw new Error(
        "Finalizing predecessor is missing its identity or completion time",
      );
    }
    return {
      kind: "preference",
      runnerIdentity: candidate.runnerIdentity,
      tier: "finalizingPredecessor",
      predecessorRunId: candidate.predecessorRunId,
      expiresAt: (candidate.candidateRunnerHasActiveProducer
        ? predecessorWaitUntil
        : new Date(
            Math.min(
              candidate.predecessorCompletedAt.getTime() +
                RUNNER_FINALIZING_COMPLETION_BRIDGE_MS,
              predecessorWaitUntil.getTime(),
            ),
          )
      ).toISOString(),
    };
  }

  if (!stages.shouldLookUpGenericReuse) {
    return { kind: "noPreference", reason: "expired" };
  }
  const homeEvidence = currentPredecessorHomeEvidence(
    candidate,
    completionBridgeActive,
  );
  if (homeEvidence !== null) {
    return predecessorHomePreferenceResult(
      { ...candidate, predecessorHomeEvidence: homeEvidence },
      reuseRoutingExpiresAt,
      predecessorWaitUntil,
    );
  }

  if (!candidate.hasReusableSandbox && !candidate.hasHomeCache) {
    return { kind: "noPreference", reason: "noViableHolder" };
  }
  return {
    kind: "preference",
    runnerIdentity: candidate.runnerIdentity,
    tier: candidate.hasReusableSandbox ? "reusableSandbox" : "homeCache",
    expiresAt: reuseRoutingExpiresAt.toISOString(),
  };
}

function currentPredecessorHomeEvidence(
  candidate: RunnerReuseCandidate,
  completionBridgeActive: boolean,
): RunnerReuseCandidate["predecessorHomeEvidence"] {
  if (
    candidate.predecessorHomeEvidence !== "expected" ||
    candidate.predecessorRunnerHasActiveProducer ||
    completionBridgeActive
  ) {
    return candidate.predecessorHomeEvidence;
  }
  return candidate.hasPredecessorHostLocation &&
    !candidate.hasReusableSandbox &&
    !candidate.hasHomeCache
    ? "location"
    : null;
}

function predecessorHomePreferenceResult(
  candidate: RunnerReuseCandidate,
  routingExpiresAt: Date,
  predecessorWaitUntil: Date,
): RunnerPreference {
  if (
    !candidate.predecessorRunId ||
    candidate.predecessorHomeEvidence === null
  ) {
    throw new Error(
      "Predecessor Home preference is missing its identity or evidence",
    );
  }
  const evidence = candidate.predecessorHomeEvidence;
  const home: Extract<
    PositiveRunnerPreference,
    { tier: "predecessorHome" }
  >["home"] =
    evidence === "expected"
      ? {
          evidence,
          homeWaitUntil: predecessorHomeWaitUntil(
            candidate,
            predecessorWaitUntil,
          ).toISOString(),
        }
      : evidence === "location" && candidate.predecessorRunnerDraining
        ? { evidence, homeWaitUntil: routingExpiresAt.toISOString() }
        : { evidence };
  return {
    kind: "preference",
    runnerIdentity: candidate.runnerIdentity,
    tier: "predecessorHome",
    predecessorRunId: candidate.predecessorRunId,
    expiresAt: routingExpiresAt.toISOString(),
    home,
  };
}

function predecessorHomeWaitUntil(
  candidate: RunnerReuseCandidate,
  predecessorWaitUntil: Date,
): Date {
  if (candidate.predecessorRunnerHasActiveProducer) {
    return predecessorWaitUntil;
  }
  if (!candidate.predecessorCompletedAt) {
    throw new Error("Expected Home is missing its completion bridge");
  }
  return new Date(
    Math.min(
      candidate.predecessorCompletedAt.getTime() +
        RUNNER_FINALIZING_COMPLETION_BRIDGE_MS,
      predecessorWaitUntil.getTime(),
    ),
  );
}
