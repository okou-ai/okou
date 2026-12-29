import { setImmediate } from "node:timers/promises";
import {
  RUNNER_DISPATCH_MAX_BODY_BYTES,
  type runnerDispatchEnvelopeSchema,
} from "@okouai/api-contracts/contracts/runner-dispatch";
import { OFFICIAL_RUNNER_TOKEN_PREFIX } from "@okouai/api-contracts/contracts/runner-primitives";
import type {
  ExecutionContext,
  RunnerPreference,
} from "@okouai/api-contracts/contracts/runners";
import { command, type Command } from "ccstate";
import { delay } from "signal-timers";
import type { output } from "zod";
import { env } from "../../lib/env";
import { API_INVOCATION_MAX_DURATION_SECONDS } from "../../lib/invocation-budget";
import { monotonicNow, now, nowDate } from "../../lib/time";
import { bindNodeAssignment } from "../auth/tokens";
import { apiStartTime$ } from "../context/hono";
import { requestIO } from "../context/request-io";
import {
  gzipRunnerDispatchBody,
  postRunnerDispatch,
  runnerDispatchEncoding,
  type RunnerDispatchPreparationTiming,
} from "../external/runner-ingress";
import { failUnacceptedRun$ } from "./agent-run-terminal-transition.service";
import {
  completeDirectRunPreparation,
  prepareDirectRunContext$,
  type AdmittedRunLaunch,
  type CompletedDirectRunPreparation,
  type DirectRunInput,
  type DirectRunCachePublication,
  type ExecutionBundleUrlsRead,
  type PreparedDirectRunContext,
} from "./direct-run-preparation.service";
import type { ExecutionRuntimeResources } from "./execution-runtime-context";
import {
  selectDirectRunOwner$,
  readDirectRunState$,
  type DirectRunTarget,
} from "./direct-run-ownership.service";
import {
  selectDirectRunCandidate,
  readDirectRunCandidateSnapshot$,
  observeDirectRunCandidates,
  type DirectRunCandidate,
  type DirectRunCandidateRows,
  type DirectRunCandidateSnapshotInput,
} from "./runner-reuse-preference";
import { joinAll, settleIncludingAbort } from "../utils";
import { recordRunContextSnapshot } from "./run-context-snapshot.service";

type PlacementPreference = Extract<RunnerPreference, { kind: "preference" }>;

const MAX_HOME_DEFERRAL_MS = 1000;
const MAX_HOME_HANDOFF_MS = 3000;
const FINAL_HOME_DELIVERY_MARGIN_MS = 1000;
type UnacceptedRunResult =
  typeof failUnacceptedRun$ extends Command<Promise<infer Result>, infer _Args>
    ? Result
    : never;

export interface DirectRunDispatchResult {
  readonly kind: "accepted" | "uncertain" | "stopped" | "failed";
  readonly terminal: UnacceptedRunResult;
  readonly failure: Error | undefined;
}

type DirectRunDispatchPreparation =
  | {
      readonly kind: "prepared";
      readonly delivery: PreparedRunDelivery;
      readonly cachePublication: DirectRunCachePublication;
    }
  | { readonly kind: "failed"; readonly result: DirectRunDispatchResult };

async function timedPreparation<T>(operation: () => Promise<T>) {
  const startedAt = monotonicNow();
  const value = await operation();
  return { value, startedAt, readyAt: monotonicNow() };
}

const prepareDirectRunCandidates$ = command(
  async (
    { set },
    input: DirectRunCandidateSnapshotInput,
    createdAt: Date | null,
    signal: AbortSignal,
  ) => {
    const snapshot = await timedPreparation(() => {
      return set(readDirectRunCandidateSnapshot$, input, createdAt, signal);
    });
    signal.throwIfAborted();
    return rankDirectRunCandidateSnapshot(
      snapshot,
      input.predecessorRunId,
      createdAt,
    );
  },
);

function rankDirectRunCandidateSnapshot(
  snapshot: {
    readonly value: ReturnType<typeof observeDirectRunCandidates>;
    readonly startedAt: number;
    readonly readyAt: number;
  },
  predecessorRunId: string | null,
  createdAt: Date | null,
) {
  const { observedAt } = snapshot.value;
  const first = selectDirectRunCandidate(
    snapshot.value,
    { predecessorRunId, createdAt: createdAt ?? observedAt },
    observedAt,
  );
  return {
    ...snapshot,
    hasCandidate: first !== undefined,
    initialCandidate: first,
  };
}

export function rankCapturedDirectRunCandidates(
  rows: DirectRunCandidateRows,
  predecessorRunId: string | null,
) {
  const startedAt = monotonicNow();
  const value = observeDirectRunCandidates(rows);
  return rankDirectRunCandidateSnapshot(
    { value, startedAt, readyAt: monotonicNow() },
    predecessorRunId,
    null,
  );
}

export type DirectRunCandidateSnapshotRead = ReturnType<
  (typeof prepareDirectRunCandidates$)["write"]
>;

interface DirectRunPreparationResources {
  readonly bundleUrls: ExecutionBundleUrlsRead;
  readonly resources: ExecutionRuntimeResources;
  readonly candidateSnapshot?: DirectRunCandidateSnapshotRead;
  readonly earlyOffer?: { readonly optimisticIsFirstRun: boolean };
}

interface PreEncodedWireOffer {
  readonly body: string | Uint8Array<ArrayBuffer>;
  readonly bodyBytes: number;
  readonly gzipEncodeMs?: number;
}

interface PreEncodedFirstOffer {
  readonly target: DirectRunTarget;
  readonly window: DeliveryWindow;
  readonly body: SerializedDispatch;
  readonly wire: Promise<PreEncodedWireOffer>;
  readonly getSettledWire: () => PreEncodedWireOffer | undefined;
}

interface PreparedPreCommitOffer {
  readonly target: DirectRunTarget;
  readonly isFirstRun: boolean;
  readonly threadHidden: boolean;
  readonly preparedBeforeMs: number;
  readonly window: DeliveryWindow;
  readonly completion: CompletedDirectRunPreparation;
  readonly offer: PreEncodedFirstOffer | undefined;
}

interface EarlyPreCommitOffer {
  readonly prepared: Promise<PreparedPreCommitOffer | null>;
}

function isSameTarget(a: DirectRunTarget, b: DirectRunTarget): boolean {
  return (
    a.runnerId === b.runnerId && a.heartbeatGeneration === b.heartbeatGeneration
  );
}

function networkPolicyGrantsUnchanged(
  networkPolicyInputs: PreparedDirectRunContext["prepared"]["networkPolicyInputs"],
  preparedBeforeMs: number,
  checkedAtMs: number,
): boolean {
  if (!networkPolicyInputs) {
    return true;
  }
  const low = Math.min(preparedBeforeMs, checkedAtMs);
  const high = Math.max(preparedBeforeMs, checkedAtMs);
  return networkPolicyInputs.grants.every(({ expiresAt }) => {
    if (expiresAt === null) {
      return true;
    }
    const expiresAtMs = expiresAt.getTime();
    return expiresAtMs <= low || expiresAtMs > high;
  });
}

function startPreCommitOffer(
  args: {
    readonly input: DirectRunInput;
    readonly snapshot: Awaited<DirectRunCandidateSnapshotRead>;
    readonly context: PreparedDirectRunContext;
    readonly optimisticIsFirstRun: boolean;
    readonly apiStartTime: number;
  },
  signal: AbortSignal,
): EarlyPreCommitOffer | undefined {
  const first = args.snapshot.initialCandidate;
  const firstPreference =
    first?.reuse.kind === "preference" ? first.reuse : undefined;
  if (!first || hasPreferredHomeWait(firstPreference)) {
    return undefined;
  }
  const target: DirectRunTarget = {
    runnerId: first.runnerId,
    heartbeatGeneration: first.heartbeatGeneration,
    hostname: first.hostname,
  };
  const prepared = (async (): Promise<PreparedPreCommitOffer | null> => {
    const outcome = await settleIncludingAbort(async () => {
      // Yield once so commitThreadLaunch$ flushes its SQL query before
      // synchronous context assembly and JSON serialization run on the event loop.
      await setImmediate();
      if (signal.aborted) {
        return null;
      }
      const window = createDeliveryWindow(args.apiStartTime);
      if (remainingDelivery(window) <= 0) {
        return null;
      }
      const threadHidden = false;
      const preparedBeforeMs = now();
      const completion = await completeDirectRunPreparation(
        {
          ...args.input,
          run: {
            ...args.input.run,
            isFirstRun: args.optimisticIsFirstRun,
            threadHidden,
          },
        },
        args.context,
      );
      signal.throwIfAborted();
      const body = serializeDispatch({
        runnerId: target.runnerId,
        heartbeatGeneration: target.heartbeatGeneration,
        profile: args.input.profile,
        notAfter: window.notAfter,
        completedPredecessorRunId: args.input.predecessorRunId ?? undefined,
        executionContext: completion.executionContext,
      });
      if (
        body.bodyBytes > RUNNER_DISPATCH_MAX_BODY_BYTES ||
        remainingDelivery(window) <= 0
      ) {
        return {
          target,
          isFirstRun: args.optimisticIsFirstRun,
          threadHidden,
          preparedBeforeMs,
          window,
          completion,
          offer: undefined,
        };
      }
      if (runnerDispatchEncoding(body.bodyBytes) === "identity") {
        const settled: PreEncodedWireOffer = {
          body: body.body,
          bodyBytes: body.bodyBytes,
        };
        return {
          target,
          isFirstRun: args.optimisticIsFirstRun,
          threadHidden,
          preparedBeforeMs,
          window,
          completion,
          offer: {
            target,
            window,
            body,
            wire: Promise.resolve(settled),
            getSettledWire: () => {
              return settled;
            },
          },
        };
      }
      let settled: PreEncodedWireOffer | undefined;
      const wire = (async () => {
        const encoded = await encodeWireBody(body, window);
        settled = encoded;
        return encoded;
      })();
      requestIO().prefetch(wire);
      return {
        target,
        isFirstRun: args.optimisticIsFirstRun,
        threadHidden,
        preparedBeforeMs,
        window,
        completion,
        offer: {
          target,
          window,
          body,
          wire,
          getSettledWire: () => {
            return settled;
          },
        },
      };
    });
    return outcome.ok ? outcome.value : null;
  })();
  requestIO().prefetch(prepared);
  return { prepared };
}

/** Begin preparation without a durable Run or any delivery side effects. */
export const prepareDirectRunInputs$ = command(
  (
    { get, set },
    input: DirectRunInput,
    createdAt: Date | null,
    {
      bundleUrls,
      resources,
      candidateSnapshot,
      earlyOffer,
    }: DirectRunPreparationResources,
    signal: AbortSignal,
  ) => {
    const apiStartTime = earlyOffer ? get(apiStartTime$) : undefined;
    return settleIncludingAbort(async () => {
      const [snapshot, context] = await joinAll([
        candidateSnapshot ??
          set(prepareDirectRunCandidates$, input, createdAt, signal),
        timedPreparation(() => {
          return set(
            prepareDirectRunContext$,
            input,
            bundleUrls,
            resources,
            signal,
          );
        }),
      ]);
      const preEncode =
        earlyOffer !== undefined && apiStartTime !== undefined
          ? startPreCommitOffer(
              {
                input,
                snapshot,
                context: context.value,
                optimisticIsFirstRun: earlyOffer.optimisticIsFirstRun,
                apiStartTime,
              },
              signal,
            )
          : undefined;
      return [snapshot, context, preEncode] as const;
    });
  },
);

export type DirectRunInputsRead = ReturnType<
  (typeof prepareDirectRunInputs$)["write"]
>;

/** Return prepared facts so the pick entry can own publication and delivery. */
export const prepareDirectRunDispatch$ = command(
  async (
    { set },
    input: AdmittedRunLaunch,
    preparationResources: DirectRunPreparationResources,
    early: DirectRunInputsRead | undefined,
    signal: AbortSignal,
  ): Promise<DirectRunDispatchPreparation> => {
    signal.throwIfAborted();
    const prepared = await settleIncludingAbort(async () => {
      const preparation = await (early ??
        set(
          prepareDirectRunInputs$,
          input,
          input.createdAt,
          preparationResources,
          signal,
        ));
      signal.throwIfAborted();
      if (!preparation.ok) {
        throw preparation.error;
      }
      const [snapshot, context, preEncode] = preparation.value;
      let placement = snapshot;
      // An empty early observation can miss a Runner becoming ready during commit.
      if (early && !snapshot.hasCandidate) {
        placement = await set(
          prepareDirectRunCandidates$,
          input,
          input.createdAt,
          signal,
        );
        signal.throwIfAborted();
      }
      const preEncoded = preEncode ? await preEncode.prepared : null;
      signal.throwIfAborted();
      const completionValid =
        preEncoded !== null &&
        preEncoded.isFirstRun === input.run.isFirstRun &&
        preEncoded.threadHidden === input.run.threadHidden &&
        networkPolicyGrantsUnchanged(
          context.value.prepared.networkPolicyInputs,
          preEncoded.preparedBeforeMs,
          now(),
        );
      const completion = completionValid
        ? preEncoded.completion
        : await completeDirectRunPreparation(input, context.value);
      signal.throwIfAborted();
      const preEncodedFirstOffer =
        completionValid &&
        preEncoded.offer !== undefined &&
        remainingDelivery(preEncoded.window) > 0
          ? preEncoded.offer
          : undefined;
      return {
        input,
        ...completion,
        candidateSnapshot: placement.value,
        preEncodedFirstOffer,
        preEncodeAttempted: preEncode !== undefined,
        preparationTiming: {
          candidateStartedAt: placement.startedAt,
          candidateReadyAt: placement.readyAt,
          contextStartedAt: context.startedAt,
          contextReadyAt: context.readyAt,
          early: early !== undefined,
          candidateRefreshed: placement !== snapshot,
        },
      };
    });
    signal.throwIfAborted();
    if (!prepared.ok) {
      const terminal = await set(
        failUnacceptedRun$,
        failureInput(input, input.initialOwner),
        signal,
      );
      return {
        kind: "failed",
        result: {
          kind: "failed",
          terminal,
          failure: new Error("Run execution preparation failed"),
        },
      };
    }
    const { cachePublication, ...delivery } = prepared.value;
    return { kind: "prepared", delivery, cachePublication };
  },
);

interface DeliveryWindow {
  readonly notAfter: number;
  readonly monotonicDeadline: number;
}
type DispatchEnvelope = output<typeof runnerDispatchEnvelopeSchema>;

interface SerializedDispatch {
  readonly body: string;
  readonly bodyBytes: number;
}

interface DispatchOffer extends SerializedDispatch {
  readonly busyRetry?: {
    readonly until: number;
    readonly retryAtExpiry: boolean;
    readonly handoffUntil?: number;
  };
}

interface WireDispatchOffer extends Omit<DispatchOffer, "body"> {
  readonly body: string | Uint8Array<ArrayBuffer>;
  readonly gzipEncodeMs?: number;
}

const mayHaveTakenCustody = {
  busy: false,
  homeBusy: false,
  "not-delivered": false,
  unknown: true,
} as const;

function createDeliveryWindow(apiStartTime: number): DeliveryWindow {
  // A queued input's latency marker can originate in an earlier invocation.
  const notAfter = Math.min(
    now() + 30_000,
    apiStartTime + API_INVOCATION_MAX_DURATION_SECONDS * 1000 - 10_000,
  );
  return {
    notAfter,
    monotonicDeadline: performance.now() + Math.max(0, notAfter - now()),
  };
}

function remainingDelivery(window: DeliveryWindow): number {
  return Math.min(
    window.notAfter - now(),
    window.monotonicDeadline - performance.now(),
  );
}

function serializeDispatch(envelope: DispatchEnvelope): SerializedDispatch {
  const { executionContext } = envelope;
  const { platformEnvironment } = executionContext;
  const token = platformEnvironment.OKOU_TOKEN;
  const body = JSON.stringify(
    platformEnvironment.OKOU_SANDBOX_NODE === "1" && token
      ? {
          ...envelope,
          executionContext: {
            ...executionContext,
            platformEnvironment: {
              ...platformEnvironment,
              OKOU_TOKEN: bindNodeAssignment(
                token,
                executionContext.runId,
                envelope,
              ),
            },
          },
        }
      : envelope,
  );
  return { body, bodyBytes: Buffer.byteLength(body, "utf8") };
}

function appendDispatchHint(
  dispatch: SerializedDispatch,
  hint: Pick<
    DispatchEnvelope,
    "completedPredecessorRunId" | "preferredHomeCheckout"
  >,
): SerializedDispatch {
  const suffix = "," + JSON.stringify(hint).slice(1);
  const bodyBytes = dispatch.bodyBytes - 1 + Buffer.byteLength(suffix, "utf8");
  return { body: dispatch.body.slice(0, -1) + suffix, bodyBytes };
}

function hasPreferredHomeWait(
  preference: PlacementPreference | undefined,
): preference is Extract<PlacementPreference, { tier: "predecessorHome" }> & {
  home: { homeWaitUntil: string };
} {
  return (
    preference?.tier === "predecessorHome" &&
    "homeWaitUntil" in preference.home &&
    preference.home.homeWaitUntil !== undefined
  );
}

function createDispatchOffer(
  ordinaryBody: SerializedDispatch,
  preference: PlacementPreference | undefined,
  window: DeliveryWindow,
  handoff?: HomeHandoff,
): DispatchOffer {
  if (!handoff) {
    return attachBusyRetry(ordinaryBody, preference);
  }
  const sentAt = now();
  const handoffUntil = Math.floor(
    Math.min(
      handoff.until,
      sentAt + remainingDelivery(window) - FINAL_HOME_DELIVERY_MARGIN_MS,
    ),
  );
  // Capacity retries belong only to the first owner. Keep their short deadline
  // on the wire until old Runner processes and rollback builds retire (#61127).
  const waitUntil = hasPreferredHomeWait(preference)
    ? Math.min(
        sentAt + MAX_HOME_DEFERRAL_MS,
        Date.parse(preference.expiresAt),
        Date.parse(preference.home.homeWaitUntil),
        handoffUntil,
      )
    : 0;
  const { predecessorRunId } = handoff;
  if (handoffUntil > sentAt) {
    const hinted = appendDispatchHint(handoff.base, {
      preferredHomeCheckout: { predecessorRunId, waitUntil, handoffUntil },
    });
    if (hinted.bodyBytes <= RUNNER_DISPATCH_MAX_BODY_BYTES) {
      return {
        ...hinted,
        busyRetry: {
          until: waitUntil,
          retryAtExpiry: waitUntil > sentAt,
          handoffUntil,
        },
      };
    }
  }
  // Timing is optional. Expiry or a tight body budget must keep the source.
  return attachBusyRetry(ordinaryBody, preference);
}

function isCurrentOwner(
  state: Awaited<ReturnType<(typeof readDirectRunState$)["write"]>>,
  target: DirectRunTarget,
): boolean {
  return (
    state?.status === "running" &&
    state.runnerId === target.runnerId &&
    state.heartbeatGeneration === target.heartbeatGeneration
  );
}
function failureInput(input: AdmittedRunLaunch, owner: DirectRunTarget | null) {
  return {
    runId: input.run.id,
    userId: input.run.userId,
    orgId: input.run.orgId,
    owner,
    failureReason: "unknown" as const,
  };
}

async function encodeWireBody(
  body: SerializedDispatch,
  window: DeliveryWindow,
): Promise<PreEncodedWireOffer> {
  if (
    runnerDispatchEncoding(body.bodyBytes) === "identity" ||
    remainingDelivery(window) <= 0
  ) {
    return body;
  }
  const gzip = await gzipRunnerDispatchBody(body.body, body.bodyBytes);
  return {
    bodyBytes: body.bodyBytes,
    body: gzip.bytes ?? body.body,
    gzipEncodeMs: gzip.elapsedMs,
  };
}

function attachBusyRetry<T extends PreEncodedWireOffer>(
  wire: T,
  preference: PlacementPreference | undefined,
): T & Pick<DispatchOffer, "busyRetry"> {
  if (!preference) {
    return wire;
  }
  return {
    ...wire,
    busyRetry: {
      until: Date.parse(preference.expiresAt),
      retryAtExpiry: false,
    },
  };
}

async function encodeDispatchOffer(
  offer: DispatchOffer,
  window: DeliveryWindow,
): Promise<WireDispatchOffer> {
  const wire = await encodeWireBody(offer, window);
  return offer.busyRetry ? { ...wire, busyRetry: offer.busyRetry } : wire;
}

function startFirstOfferEncoding(
  body: SerializedDispatch,
  preference: PlacementPreference | undefined,
  window: DeliveryWindow,
  firstOwner: boolean,
): Promise<WireDispatchOffer> | undefined {
  // Overlap ordinary first-owner gzip encoding with the DB write; start a timed Home wait after it.
  if (!firstOwner || hasPreferredHomeWait(preference)) {
    return undefined;
  }
  return encodeDispatchOffer(
    createDispatchOffer(body, preference, window),
    window,
  );
}

function busyRetryRemaining(
  observation: keyof typeof mayHaveTakenCustody,
  busyRetry: DispatchOffer["busyRetry"],
  attemptedAt: number,
) {
  if (!busyRetry || (observation !== "busy" && observation !== "homeBusy")) {
    return undefined;
  }
  const homeBusy = observation === "homeBusy";
  const until = homeBusy ? busyRetry.handoffUntil : busyRetry.until;
  if (until === undefined || attemptedAt >= until) {
    return undefined;
  }
  const remaining = until - now();
  // A busy response sent during deferral can arrive after it expires.
  return remaining > 0
    ? remaining
    : homeBusy || busyRetry.retryAtExpiry
      ? 0
      : undefined;
}

async function resolveWireOffer(args: {
  readonly body: SerializedDispatch;
  readonly preference: PlacementPreference | undefined;
  readonly handoff: HomeHandoff | undefined;
  readonly preparedFirstOffer: WireDispatchOffer | undefined;
  readonly window: DeliveryWindow;
  readonly preparationTiming: RunnerDispatchPreparationTiming | undefined;
}) {
  if (args.preparedFirstOffer !== undefined) {
    return {
      offer: args.preparedFirstOffer,
      preparationTiming: args.preparationTiming,
    };
  }
  const encodeStartedAt = monotonicNow();
  const offer = await encodeDispatchOffer(
    createDispatchOffer(args.body, args.preference, args.window, args.handoff),
    args.window,
  );
  return {
    offer,
    preparationTiming: args.preparationTiming && {
      ...args.preparationTiming,
      offerEncodeWaitMs: monotonicNow() - encodeStartedAt,
    },
  };
}

/** One process retains every ambiguous attempt until this original window ends. */
const offerToProcess$ = command(
  async (
    { set },
    args: {
      readonly target: DirectRunCandidate;
      readonly preference: PlacementPreference | undefined;
      readonly handoff: HomeHandoff | undefined;
      readonly runId: string;
      readonly body: SerializedDispatch;
      readonly preparedFirstOffer: WireDispatchOffer | undefined;
      readonly firstOwner: boolean;
      readonly token: string;
      readonly window: DeliveryWindow;
      readonly preparationTiming: RunnerDispatchPreparationTiming | undefined;
      readonly resolveFirstPostHandoff: (() => void) | undefined;
    },
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    let uncertain = false;
    let retry = 0;
    const resolved = await resolveWireOffer(args);
    signal.throwIfAborted();
    const { offer } = resolved;
    let preparationTiming = resolved.preparationTiming;
    let gzipEncodeMs = offer.gzipEncodeMs;
    // The first assignment is the final owner observation before its first POST.
    // The Runner reconciles any cancellation committed after that write.
    let checkOwner = !args.firstOwner;
    for (;;) {
      if (checkOwner) {
        const state = await set(readDirectRunState$, args.runId, signal);
        if (!isCurrentOwner(state, args.target)) {
          return uncertain ? ("uncertain" as const) : ("stopped" as const);
        }
      }
      checkOwner = true;
      const remaining = remainingDelivery(args.window);
      if (remaining <= 0) {
        return uncertain ? ("uncertain" as const) : ("not-accepted" as const);
      }
      const { busyRetry } = offer;
      const attemptedAt = now();
      const observation = await postRunnerDispatch(
        {
          target: args.target,
          runId: args.runId,
          body: offer.body,
          bodyBytes: offer.bodyBytes,
          gzipEncodeMs,
          serviceToken: args.token,
          timeoutMs: Math.min(15_000, remaining),
          firstRankedTarget: args.preparationTiming !== undefined,
          homeWaitUntil: busyRetry?.handoffUntil,
          preparationTiming,
          resolveFirstPostHandoff: args.resolveFirstPostHandoff,
        },
        signal,
      );
      gzipEncodeMs = undefined;
      preparationTiming = undefined;
      if (observation === "accepted") {
        return "accepted" as const;
      }
      if (observation === "rejected") {
        return "rejected" as const;
      }
      uncertain ||= mayHaveTakenCustody[observation];
      const busyRemaining = uncertain
        ? Infinity
        : busyRetryRemaining(observation, busyRetry, attemptedAt);
      if (busyRemaining === undefined) {
        return "not-accepted" as const;
      }
      if (busyRemaining === 0) {
        continue;
      }
      // Check a releasing Home promptly. Ambiguous requests stay on the
      // original delivery backoff, even if a later attempt returns busy.
      const backoff =
        !uncertain && observation === "homeBusy"
          ? 100
          : Math.min(2000, 100 * 2 ** Math.min(retry++, 5));
      const wait = Math.min(
        remainingDelivery(args.window),
        busyRemaining,
        backoff * (1 + Math.random()),
      );
      if (wait <= 0) {
        return uncertain ? ("uncertain" as const) : ("not-accepted" as const);
      }
      await delay(wait, { signal });
    }
  },
);

interface PreparedRunDelivery {
  readonly input: AdmittedRunLaunch;
  readonly executionContext: ExecutionContext;
  readonly candidateSnapshot: ReturnType<typeof observeDirectRunCandidates>;
  readonly preEncodedFirstOffer: PreEncodedFirstOffer | undefined;
  readonly preEncodeAttempted: boolean;
  readonly preparationTiming: Omit<
    RunnerDispatchPreparationTiming,
    "ownerWriteMs" | "ownerFolded" | "offerEncodeSource" | "offerEncodeWaitMs"
  >;
  readonly contextSnapshot: Omit<
    Parameters<typeof recordRunContextSnapshot>[0],
    "recordedAt"
  > | null;
}

function firstOwnerSnapshotScheduler({ contextSnapshot }: PreparedRunDelivery) {
  if (!contextSnapshot) {
    return null;
  }
  let pendingRecordedAt: Date | undefined = nowDate();
  const schedule = () => {
    const recordedAt = pendingRecordedAt;
    if (recordedAt === undefined) {
      return;
    }
    pendingRecordedAt = undefined;
    requestIO().telemetry(
      (async () => {
        // Let the transport advance before building the diagnostic payload.
        await setImmediate();
        recordRunContextSnapshot({ ...contextSnapshot, recordedAt });
      })(),
    );
  };
  return {
    schedule,
  };
}

function* dispatchCandidates({
  candidateSnapshot,
  input,
}: PreparedRunDelivery) {
  // Preferences can expire during preparation or a previous offer. Choose
  // each owner at dispatch time from the same snapshot and admission clock.
  const attempted = new Set<string>();
  while (attempted.size < candidateSnapshot.rows.length) {
    const target = selectDirectRunCandidate(
      candidateSnapshot,
      input,
      nowDate(),
      attempted,
    );
    if (!target) {
      return;
    }
    yield { target, firstAttempt: attempted.size === 0 };
    attempted.add(target.runnerId);
  }
}

function timedOfferEncoding(args: {
  readonly usePreEncoded: boolean;
  readonly preEncodedFirstOffer: PreEncodedFirstOffer | undefined;
  readonly body: SerializedDispatch;
  readonly preference: PlacementPreference | undefined;
  readonly window: DeliveryWindow;
  readonly firstAttempt: boolean;
}) {
  if (args.usePreEncoded && args.preEncodedFirstOffer !== undefined) {
    const { preEncodedFirstOffer, preference } = args;
    return timedPreparation(async () => {
      return attachBusyRetry(await preEncodedFirstOffer.wire, preference);
    });
  }
  const encoding = startFirstOfferEncoding(
    args.body,
    args.preference,
    args.window,
    args.firstAttempt,
  );
  return encoding === undefined
    ? undefined
    : timedPreparation(() => {
        return encoding;
      });
}

async function resolveFoldedFirstOffer(
  args: {
    readonly preference: PlacementPreference | undefined;
    readonly delivery: PreparedRunDelivery;
    readonly body: SerializedDispatch;
    readonly window: DeliveryWindow;
    readonly firstAttempt: boolean;
    readonly usePreEncoded: boolean;
  },
  signal: AbortSignal,
) {
  const { preference, delivery, body, window, firstAttempt, usePreEncoded } =
    args;
  const preEncoded = usePreEncoded ? delivery.preEncodedFirstOffer : undefined;
  const settledWire = preEncoded?.getSettledWire();
  if (settledWire !== undefined) {
    return {
      preparedFirstOffer: attachBusyRetry(settledWire, preference),
      offerEncodeWaitMs: 0,
    };
  }
  const encodeWaitStartedAt = monotonicNow();
  if (preEncoded !== undefined) {
    const preparedFirstOffer = attachBusyRetry(
      await preEncoded.wire,
      preference,
    );
    signal.throwIfAborted();
    return {
      preparedFirstOffer,
      offerEncodeWaitMs: monotonicNow() - encodeWaitStartedAt,
    };
  }
  const encoding = startFirstOfferEncoding(
    body,
    preference,
    window,
    firstAttempt,
  );
  if (encoding === undefined) {
    return {
      preparedFirstOffer: undefined,
      offerEncodeWaitMs: 0,
    };
  }
  const preparedFirstOffer = await encoding;
  signal.throwIfAborted();
  return {
    preparedFirstOffer,
    offerEncodeWaitMs: monotonicNow() - encodeWaitStartedAt,
  };
}

const prepareTargetOwnershipAndOffer$ = command(
  async (
    { set },
    args: {
      readonly target: DirectRunCandidate;
      readonly preference: PlacementPreference | undefined;
      readonly owner: DirectRunTarget | null;
      readonly delivery: PreparedRunDelivery;
      readonly body: SerializedDispatch;
      readonly window: DeliveryWindow;
      readonly firstAttempt: boolean;
      readonly usePreEncoded: boolean;
    },
    signal: AbortSignal,
  ) => {
    const {
      target,
      preference,
      owner,
      delivery,
      body,
      window,
      firstAttempt,
      usePreEncoded,
    } = args;
    const ownershipFolded = owner !== null && isSameTarget(owner, target);
    if (ownershipFolded) {
      const encoded = await resolveFoldedFirstOffer(
        {
          preference,
          delivery,
          body,
          window,
          firstAttempt,
          usePreEncoded,
        },
        signal,
      );
      signal.throwIfAborted();
      return {
        selected: true as const,
        owner: target,
        ownerFolded: true,
        ownerWriteMs: 0,
        ...encoded,
      };
    }
    const [encodedOffer, selected] = await joinAll([
      timedOfferEncoding({
        usePreEncoded,
        preEncodedFirstOffer: delivery.preEncodedFirstOffer,
        body,
        preference,
        window,
        firstAttempt,
      }),
      timedPreparation(() => {
        return set(
          selectDirectRunOwner$,
          {
            runId: delivery.input.run.id,
            userId: delivery.input.run.userId,
            orgId: delivery.input.run.orgId,
            target,
            previous: owner,
          },
          signal,
        );
      }),
    ]);
    signal.throwIfAborted();
    if (!selected.value) {
      return { selected: false as const };
    }
    return {
      selected: true as const,
      owner: target,
      ownerFolded: false,
      ownerWriteMs: selected.readyAt - selected.startedAt,
      preparedFirstOffer: encodedOffer?.value,
      offerEncodeWaitMs:
        encodedOffer === undefined
          ? 0
          : Math.max(0, encodedOffer.readyAt - selected.readyAt),
    };
  },
);

interface HomeHandoff {
  readonly base: SerializedDispatch;
  readonly predecessorRunId: string;
  readonly until: number;
}

function resolveTargetDispatchBody(args: {
  readonly delivery: PreparedRunDelivery;
  readonly target: DirectRunCandidate;
  readonly rejectedPredecessorHost: string | undefined;
  readonly window: DeliveryWindow;
  readonly firstAttempt: boolean;
  readonly preEncodedWindowValid: boolean;
}) {
  const { delivery, target, window, firstAttempt, preEncodedWindowValid } =
    args;
  const { preEncodedFirstOffer, input } = delivery;
  // Only the first owner gets a capacity retry budget. An explicit refusal
  // can expose a draining producer before its heartbeat reaches the API.
  const preference =
    firstAttempt && target.reuse.kind === "preference"
      ? target.reuse
      : undefined;
  const predecessor = input.predecessorRunId ?? undefined;
  const timed =
    hasPreferredHomeWait(preference) ||
    target.hostname === args.rejectedPredecessorHost;
  const usePreEncoded =
    firstAttempt &&
    preEncodedWindowValid &&
    preEncodedFirstOffer !== undefined &&
    isSameTarget(target, preEncodedFirstOffer.target) &&
    !timed;
  const base = usePreEncoded
    ? preEncodedFirstOffer.body
    : serializeDispatch({
        runnerId: target.runnerId,
        heartbeatGeneration: target.heartbeatGeneration,
        profile: delivery.input.profile,
        notAfter: window.notAfter,
        completedPredecessorRunId: timed ? undefined : predecessor,
        executionContext: delivery.executionContext,
      });
  // Check the source-only body against the wire limit before writing ownership.
  // An optional deadline can replace this suffix after the write.
  const handoff =
    timed && predecessor
      ? {
          base,
          predecessorRunId: predecessor,
          until: input.createdAt.getTime() + MAX_HOME_HANDOFF_MS,
        }
      : undefined;
  const body = handoff
    ? appendDispatchHint(base, {
        completedPredecessorRunId: handoff.predecessorRunId,
      })
    : base;
  const offerEncodeSource = usePreEncoded
    ? ("pre_commit" as const)
    : firstAttempt && delivery.preEncodeAttempted
      ? ("post_commit_rebuilt" as const)
      : ("post_commit" as const);
  return { body, usePreEncoded, offerEncodeSource, preference, handoff };
}

function resolveDeliveryWindow(
  preEncodedFirstOffer: PreEncodedFirstOffer | undefined,
  apiStartTime: number,
) {
  const preEncodedWindowValid =
    preEncodedFirstOffer !== undefined &&
    remainingDelivery(preEncodedFirstOffer.window) > 0;
  return {
    preEncodedWindowValid,
    window: preEncodedWindowValid
      ? preEncodedFirstOffer.window
      : createDeliveryWindow(apiStartTime),
  };
}

export const dispatchPreparedRun$ = command(
  async ({ get, set }, args: PreparedRunDelivery, signal: AbortSignal) => {
    signal.throwIfAborted();
    const input = args.input;
    let owner: DirectRunTarget | null = input.initialOwner;
    let uncertain = false;
    const outcome = await settleIncludingAbort(async () => {
      const { preEncodedWindowValid, window } = resolveDeliveryWindow(
        args.preEncodedFirstOffer,
        get(apiStartTime$),
      );
      const token = `${OFFICIAL_RUNNER_TOKEN_PREFIX}${env("OFFICIAL_RUNNER_SECRET")}`;
      let rejectedPredecessorHost: string | undefined;
      for (const { target, firstAttempt } of dispatchCandidates(args)) {
        if (remainingDelivery(window) <= 0) {
          break;
        }
        const { body, usePreEncoded, offerEncodeSource, preference, handoff } =
          resolveTargetDispatchBody({
            delivery: args,
            target,
            rejectedPredecessorHost,
            window,
            firstAttempt,
            preEncodedWindowValid,
          });
        if (
          body.bodyBytes > RUNNER_DISPATCH_MAX_BODY_BYTES ||
          remainingDelivery(window) <= 0
        ) {
          break;
        }
        const ready = await set(
          prepareTargetOwnershipAndOffer$,
          {
            target,
            preference,
            owner,
            delivery: args,
            body,
            window,
            firstAttempt,
            usePreEncoded,
          },
          signal,
        );
        if (!ready.selected) {
          break;
        }
        owner = ready.owner;
        const snapshot = firstAttempt
          ? firstOwnerSnapshotScheduler(args)
          : null;
        // An exception after entering this command cannot prove non-acceptance.
        uncertain = true;
        const offering = set(
          offerToProcess$,
          {
            target,
            preference,
            handoff,
            runId: input.run.id,
            body,
            preparedFirstOffer: ready.preparedFirstOffer,
            firstOwner: firstAttempt,
            token,
            window,
            preparationTiming: firstAttempt
              ? {
                  ...args.preparationTiming,
                  ownerWriteMs: ready.ownerWriteMs,
                  ownerFolded: ready.ownerFolded,
                  offerEncodeSource,
                  offerEncodeWaitMs: ready.offerEncodeWaitMs,
                }
              : undefined,
            resolveFirstPostHandoff: snapshot?.schedule,
          },
          signal,
        );
        // Preserve the first owner's diagnostic if its offer exits before POST.
        const delivery = await (snapshot
          ? offering.finally(snapshot.schedule)
          : offering);
        uncertain = delivery === "uncertain";
        rejectedPredecessorHost =
          delivery === "rejected" && target.isPredecessorProcess
            ? target.hostname
            : undefined;
        if (delivery === "accepted" || delivery === "uncertain") {
          return { kind: delivery, terminal: null, failure: undefined };
        }
        if (delivery === "stopped") {
          const terminal = await set(
            failUnacceptedRun$,
            failureInput(input, owner),
            signal,
          );
          return { kind: "stopped" as const, terminal, failure: undefined };
        }
      }
      const terminal = await set(
        failUnacceptedRun$,
        failureInput(input, owner),
        signal,
      );
      return { kind: "failed" as const, terminal, failure: undefined };
    });
    signal.throwIfAborted();
    if (outcome.ok) {
      return outcome.value;
    }
    if (uncertain) {
      throw new Error("Run delivery outcome is uncertain");
    }
    const terminal = await set(
      failUnacceptedRun$,
      failureInput(input, owner),
      signal,
    );
    return {
      kind: "failed" as const,
      terminal,
      failure: new Error("Run delivery failed"),
    };
  },
);
