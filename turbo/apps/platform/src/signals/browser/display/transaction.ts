import {
  command,
  computed,
  state,
  type Command,
  type Computed,
  type State,
} from "ccstate";
import type { Protocol } from "devtools-protocol";
import { captureSentryLogError } from "../../../lib/sentry.ts";
import { ownsBrowserFailure } from "../reporting.ts";
import type { CdpClient } from "../cdp/client.ts";
import { CdpFault, requestDetails } from "../cdp/errors.ts";
import {
  constrainDisplay,
  fittedDensity,
  nativePresentation,
  projectDisplay,
  windowPresentation,
  type DisplaySize,
} from "./geometry.ts";
import type {
  DisplayDecision,
  DisplayOutcome,
  DisplayStage,
} from "./policy.ts";
import type {
  NativeCapture,
  PresentationReceipt,
  WriteRollback,
} from "./viewport.ts";
import {
  createDisplayPreparation,
  type DisplaySnapshot,
  type DisplayTarget,
} from "./preparation.ts";
import { captureBoundary } from "./capture-boundary.ts";

export interface DisplayEffects {
  readonly windowId: number;
  readonly capturePending$: Computed<boolean>;
  readonly refresh$: Command<
    Promise<void | CdpFault>,
    [Command<Promise<void>, [AbortSignal]>, AbortSignal]
  >;
}

export interface ExecutionPolicy {
  readonly decide$: Command<DisplayDecision | null, [number]>;
  readonly prepared$: Command<boolean, []>;
  readonly stage$: Command<
    boolean,
    [Exclude<DisplayStage, "preparing" | "prepared">]
  >;
}

export type DisplayResult =
  | Extract<DisplayOutcome, { readonly kind: "completed" }>
  | { readonly kind: "deferred" }
  | { readonly kind: "retired" }
  | { readonly kind: "failed"; readonly error: CdpFault };

export interface DisplayCompletion {
  readonly outcome: Extract<DisplayOutcome, { readonly kind: "completed" }>;
  readonly windowId: number;
  readonly size: DisplaySize;
  readonly decision: DisplayDecision;
  readonly presentation: PresentationReceipt;
}

export interface DisplayTransaction {
  readonly execute$: Command<
    Promise<DisplayResult>,
    [ExecutionPolicy, AbortSignal]
  >;
  readonly completed$: Computed<DisplayCompletion | null>;
}

type Mutation =
  | { readonly kind: "none" | "applied" }
  | { readonly kind: "pending"; readonly rollback: WriteRollback };

function projection(
  windowId: number,
  decision: DisplayDecision,
  remote: DisplaySize,
  layout: Protocol.Page.GetLayoutMetricsResponse,
) {
  const size = constrainDisplay(
    decision.kind === "fit"
      ? decision.size
      : {
          width: (remote.width * remote.dpr) / decision.dpr,
          height: (remote.height * remote.dpr) / decision.dpr,
          dpr: decision.dpr,
        },
  );
  return { size, projected: projectDisplay(windowId, size, layout) };
}

interface AppliedReceipt {
  readonly windowId: number;
  readonly prepared: ReturnType<typeof projection>;
  readonly decision: DisplayDecision;
  readonly presentation: PresentationReceipt;
}

interface TransactionContext {
  readonly client: CdpClient;
  readonly target: DisplayTarget;
  readonly host: DisplayEffects;
  readonly ownsTarget$: Computed<boolean>;
  readonly applied$: State<AppliedReceipt | null>;
  readonly completion$: State<DisplayCompletion | null>;
  readonly mutation$: State<Mutation>;
  readonly executing$: State<boolean>;
  readonly captureFence$: State<NativeCapture | CdpFault | null>;
  readonly current$: Command<boolean, [AbortSignal]>;
}

function createCapturePreparation(context: TransactionContext) {
  const { current$, client, target, captureFence$ } = context;
  const prepareFence$ = command(
    async (
      { set },
      kind: "native" | "presentation",
      signal: AbortSignal,
    ): Promise<void> => {
      if (!set(current$, signal)) {
        return;
      }
      const boundary = await captureBoundary(
        client,
        target.sessionId,
        target.current,
        signal,
      );
      signal.throwIfAborted();
      if (boundary instanceof CdpFault) {
        if (set(current$, signal)) {
          // Keep the old stream usable, but never certify an unobserved fence.
          set(captureFence$, boundary);
          if (!ownsBrowserFailure(boundary)) {
            captureSentryLogError("Browser", [
              "Capture boundary failed",
              boundary,
            ]);
          }
        }
        return;
      }
      if (boundary === null || !set(current$, signal)) {
        return;
      }
      if (kind === "native") {
        set(captureFence$, set(target.geometry.fenceNative$, boundary));
      } else {
        set(target.geometry.fence$, boundary);
      }
    },
  );
  // The original capture lane invokes exactly one preparation between stop
  // and start. Its signal covers the clock read as well as both native calls.
  const prepareNative$ = command(({ set }, signal: AbortSignal) => {
    return set(prepareFence$, "native", signal);
  });
  const preparePresentation$ = command(({ set }, signal: AbortSignal) => {
    return set(prepareFence$, "presentation", signal);
  });
  return { prepareNative$, preparePresentation$ };
}

function createCaptureRefresh(
  context: TransactionContext & ReturnType<typeof createCapturePreparation>,
) {
  const {
    host,
    prepareNative$,
    preparePresentation$,
    current$,
    captureFence$,
    target,
  } = context;
  const fenceCapture$ = command(
    async (
      { get, set },
      kind: "native" | "presentation",
      signal: AbortSignal,
    ): Promise<NativeCapture | CdpFault | null> => {
      if (!set(current$, signal)) {
        return null;
      }
      set(captureFence$, null);
      if (kind === "native") {
        set(target.geometry.fenceNative$, Infinity);
      }
      const refusal = await set(
        host.refresh$,
        kind === "native" ? prepareNative$ : preparePresentation$,
        signal,
      );
      signal.throwIfAborted();
      return set(current$, signal) ? (refusal ?? get(captureFence$)) : null;
    },
  );
  const refreshNative$ = command(
    (
      { set },
      signal: AbortSignal,
    ): Promise<NativeCapture | CdpFault | null> => {
      return set(fenceCapture$, "native", signal);
    },
  );
  return { fenceCapture$, refreshNative$ };
}

type CaptureContext = TransactionContext &
  ReturnType<typeof createCaptureRefresh>;

function createTransactionCompletion(context: CaptureContext) {
  const { current$, target, applied$, completion$, fenceCapture$ } = context;
  const complete$ = command(
    (
      { set },
      receipt: AppliedReceipt,
      proof: "painted" | "reused",
      signal: AbortSignal,
    ): DisplayResult => {
      if (!set(current$, signal)) {
        return { kind: "retired" };
      }
      // Awaiting a frame is not sufficient: the exact projection must still be
      // the one painted when publishing the completion receipt.
      if (
        !set(
          target.geometry.matches$,
          receipt.presentation.expected,
          receipt.prepared.projected.input,
        )
      ) {
        return {
          kind: "failed",
          error: new CdpFault(
            "display",
            "The synchronized image is no longer current.",
          ),
        };
      }
      const outcome = {
        kind: "completed",
        proof,
        windowId: receipt.windowId,
        dpr: receipt.prepared.size.dpr,
      } as const;
      set(applied$, receipt);
      set(completion$, {
        outcome,
        windowId: receipt.windowId,
        size: receipt.prepared.size,
        decision: receipt.decision,
        presentation: receipt.presentation,
      });
      return outcome;
    },
  );

  const present$ = command(
    async (
      { set },
      receipt: AppliedReceipt,
      freshCapture: boolean,
      signal: AbortSignal,
    ): Promise<DisplayResult> => {
      if (freshCapture) {
        const fence = await set(fenceCapture$, "presentation", signal);
        signal.throwIfAborted();
        if (fence instanceof CdpFault) {
          return { kind: "failed", error: fence };
        }
      }
      if (!set(current$, signal)) {
        return { kind: "retired" };
      }
      const outcome = await set(
        target.geometry.waitForPresentation$,
        !freshCapture,
        signal,
      );
      if (!set(current$, signal)) {
        return { kind: "retired" };
      }
      if (
        outcome === "inconsistent" &&
        !set(
          target.geometry.matches$,
          receipt.presentation.expected,
          receipt.prepared.projected.input,
        )
      ) {
        // A clipped static image can be the last stream frame. Refresh once on
        // evidence, retiring queued decodes before the stream is restarted.
        set(target.geometry.apply$, receipt.presentation, true);
        const fence = await set(fenceCapture$, "presentation", signal);
        signal.throwIfAborted();
        if (fence instanceof CdpFault) {
          return { kind: "failed", error: fence };
        }
        if (!set(current$, signal)) {
          return { kind: "retired" };
        }
        await set(target.geometry.waitForPresentation$, false, signal);
      }
      return set(complete$, receipt, "painted", signal);
    },
  );
  return { complete$, present$ };
}

type ProjectionContext = CaptureContext &
  ReturnType<typeof createTransactionCompletion> & {
    readonly preparation: ReturnType<typeof createDisplayPreparation>;
  };

interface ProjectionRequest {
  readonly policy: ExecutionPolicy;
  readonly snapshot: DisplaySnapshot;
  readonly prepared: ReturnType<typeof projection>;
  readonly decision: DisplayDecision;
}

function createProjectionReceipt(context: ProjectionContext) {
  const { current$, target, preparation, mutation$, client } = context;
  return command(
    async (
      { set },
      snapshot: DisplaySnapshot,
      projected: ReturnType<typeof projectDisplay>,
      resize: boolean,
      signal: AbortSignal,
    ) => {
      const { window } = snapshot;
      const metrics = await client.exchange(
        "Emulation.setDeviceMetricsOverride",
        projected.metrics,
        target.sessionId,
      );
      signal.throwIfAborted();
      if (!set(current$, signal)) {
        return null;
      }
      if (metrics instanceof CdpFault) {
        return metrics;
      }
      set(mutation$, { kind: "applied" });
      let acknowledged = await set(
        preparation.confirm$,
        window.windowId,
        signal,
      );
      if (!set(current$, signal)) {
        return null;
      }
      if (acknowledged instanceof CdpFault) {
        return acknowledged;
      }
      if (resize) {
        const resized = await client.exchange(
          "Browser.setContentsSize",
          projected.contents,
        );
        signal.throwIfAborted();
        if (!set(current$, signal)) {
          return null;
        }
        if (resized instanceof CdpFault) {
          return resized;
        }
        acknowledged = await set(preparation.confirm$, window.windowId, signal);
        if (acknowledged instanceof CdpFault) {
          return acknowledged;
        }
        if (!set(current$, signal)) {
          return null;
        }
      }
      return windowPresentation(
        snapshot.native,
        acknowledged.bounds,
        projected.presentation.nativeDpr,
      );
    },
  );
}

function createProjectionWrite(context: ProjectionContext) {
  const { current$, target, preparation, mutation$, host, present$ } = context;
  const write$ = createProjectionReceipt(context);
  const interrupted$ = command(
    ({ set }, signal: AbortSignal): DisplayResult => {
      return { kind: set(current$, signal) ? "deferred" : "retired" };
    },
  );
  const applyProjection$ = command(
    async (
      { get, set },
      request: ProjectionRequest,
      signal: AbortSignal,
    ): Promise<DisplayResult> => {
      const { policy, snapshot, decision } = request;
      let prepared = request.prepared;
      const { window, layout } = snapshot;
      const { projected, size } = prepared;
      if (!set(current$, signal) || !set(policy.prepared$)) {
        return set(interrupted$, signal);
      }
      const needsCaptureFence = set(
        target.geometry.captureFence$,
        layout,
        projected.input,
        projected.contents,
      );
      if (!set(preparation.currentSnapshot$, snapshot)) {
        return set(interrupted$, signal);
      }
      const rollback = set(target.geometry.beginWrite$, projected.presentation);
      if (!set(policy.stage$, "writing")) {
        set(target.geometry.rejectWrite$, rollback);
        return set(interrupted$, signal);
      }
      if (!set(current$, signal)) {
        return { kind: "retired" };
      }
      set(mutation$, { kind: "pending", rollback });
      const resize = decision.kind === "fit" || size.constrained;
      let presentation = await set(write$, snapshot, projected, resize, signal);
      if (presentation instanceof CdpFault) {
        return { kind: "failed", error: presentation };
      }
      if (!presentation || !set(current$, signal)) {
        return { kind: "retired" };
      }
      // The desktop can cap either dimension without rejecting setContentsSize.
      // Keep the CSS viewport and fit both axes with one density correction.
      const dpr = fittedDensity(size, projected.contents, presentation);
      const corrected = resize && dpr < size.dpr;
      if (corrected) {
        const fitted = { ...size, dpr };
        const adjusted = projectDisplay(window.windowId, fitted, layout);
        presentation = await set(write$, snapshot, adjusted, true, signal);
        if (presentation instanceof CdpFault) {
          return { kind: "failed", error: presentation };
        }
        if (!presentation || !set(current$, signal)) {
          return { kind: "retired" };
        }
        if (fittedDensity(fitted, adjusted.contents, presentation) < dpr) {
          return {
            kind: "failed",
            error: new CdpFault(
              "display",
              "The browser window cannot fit the page.",
            ),
          };
        }
        prepared = { size: fitted, projected: adjusted };
      }
      const freshCapture =
        corrected ||
        needsCaptureFence(presentation) ||
        get(host.capturePending$);
      const receipt: AppliedReceipt = {
        windowId: window.windowId,
        prepared,
        decision,
        presentation: {
          transform: prepared.projected.input,
          expected: presentation,
        },
      };
      set(target.geometry.apply$, receipt.presentation, freshCapture);
      if (!set(policy.stage$, "presenting")) {
        return {
          kind: "failed",
          error: new CdpFault(
            "display",
            "The display projection was superseded.",
          ),
        };
      }
      return set(present$, receipt, freshCapture, signal);
    },
  );
  return { applyProjection$ };
}

function createTransactionPerform(
  context: ProjectionContext & ReturnType<typeof createProjectionWrite>,
) {
  const {
    preparation,
    current$,
    target,
    applied$,
    complete$,
    applyProjection$,
  } = context;
  const perform$ = command(
    async (
      { get, set },
      policy: ExecutionPolicy,
      signal: AbortSignal,
    ): Promise<DisplayResult> => {
      const snapshot = await set(preparation.acquire$, signal);
      if (snapshot instanceof CdpFault) {
        return { kind: "failed", error: snapshot };
      }
      if (!snapshot || !set(current$, signal)) {
        return { kind: set(current$, signal) ? "deferred" : "retired" };
      }
      const decision = set(preparation.currentSnapshot$, snapshot)
        ? set(policy.decide$, snapshot.window.windowId)
        : null;
      if (!decision) {
        return { kind: set(current$, signal) ? "deferred" : "retired" };
      }
      // Lock the original decision, not just its constrained projection. Manual
      // completion must distinguish exact local sizes sharing a projection.
      const locked: DisplayDecision =
        decision.kind === "fit"
          ? { kind: "fit", size: { ...decision.size } }
          : { ...decision };
      const prepared = projection(
        snapshot.window.windowId,
        locked,
        snapshot.remote,
        snapshot.layout,
      );
      const existing = windowPresentation(
        snapshot.native,
        snapshot.window.bounds,
        prepared.projected.presentation.nativeDpr,
      );
      const applied = get(applied$);
      if (
        applied?.prepared.projected.key === prepared.projected.key &&
        set(target.geometry.matches$, existing, prepared.projected.input)
      ) {
        if (!set(policy.prepared$)) {
          return { kind: set(current$, signal) ? "deferred" : "retired" };
        }
        return set(
          complete$,
          {
            windowId: snapshot.window.windowId,
            prepared,
            decision: locked,
            presentation: {
              transform: prepared.projected.input,
              expected: existing,
            },
          },
          "reused",
          signal,
        );
      }
      return set(
        applyProjection$,
        { policy, snapshot, prepared, decision: locked },
        signal,
      );
    },
  );
  return { perform$ };
}

function createTransactionRestore(context: CaptureContext) {
  const { current$, client, target, fenceCapture$ } = context;
  const restore$ = command(
    async ({ set }, signal: AbortSignal): Promise<boolean> => {
      if (!set(current$, signal)) {
        return false;
      }
      const cleared = await client.exchange(
        "Emulation.clearDeviceMetricsOverride",
        undefined,
        target.sessionId,
      );
      signal.throwIfAborted();
      if (!set(current$, signal)) {
        return false;
      }
      if (cleared instanceof CdpFault) {
        return false;
      }
      const layout = await client.exchange(
        "Page.getLayoutMetrics",
        undefined,
        target.sessionId,
      );
      signal.throwIfAborted();
      if (!set(current$, signal)) {
        return false;
      }
      if (layout instanceof CdpFault) {
        return false;
      }
      set(
        target.geometry.apply$,
        { transform: null, expected: nativePresentation(layout) },
        true,
      );
      const fence = await set(fenceCapture$, "presentation", signal);
      if (fence instanceof CdpFault) {
        return false;
      }
      if (!set(current$, signal)) {
        return false;
      }
      await set(target.geometry.waitForPresentation$, false, signal);
      return set(current$, signal);
    },
  );
  return { restore$ };
}

function createTransactionRecovery(
  context: TransactionContext & ReturnType<typeof createTransactionRestore>,
) {
  const { current$, mutation$, target, applied$, completion$, restore$ } =
    context;
  const recover$ = command(
    async (
      { get, set },
      policy: ExecutionPolicy,
      error: unknown,
      signal: AbortSignal,
    ): Promise<DisplayResult> => {
      if (!set(current$, signal)) {
        return { kind: "retired" };
      }
      const mutation = get(mutation$);
      const uncertain =
        mutation.kind === "pending" &&
        !(error instanceof CdpFault && error.code !== undefined);
      if (mutation.kind === "pending" && !uncertain) {
        set(target.geometry.rejectWrite$, mutation.rollback);
      }
      let restored = true;
      if (mutation.kind === "applied" || uncertain) {
        set(target.geometry.uncertain$);
        set(applied$, null);
        set(completion$, null);
        set(policy.stage$, "recovering");
        restored = await set(restore$, signal);
        signal.throwIfAborted();
        if (!set(current$, signal)) {
          return { kind: "retired" };
        }
        if (!restored) {
          set(target.geometry.uncertain$);
        }
      }
      return {
        kind: "failed",
        error: !restored
          ? new CdpFault(
              "display",
              "Display recovery could not be confirmed. Try synchronizing again.",
              undefined,
              requestDetails(error),
            )
          : error instanceof CdpFault &&
              ["scope", "display"].includes(error.kind)
            ? error
            : new CdpFault(
                error instanceof CdpFault && error.code === -32_601
                  ? "unsupported-capability"
                  : "display",
                "The browser display could not be synchronized. Check window support and try again.",
                undefined,
                requestDetails(error),
              ),
      };
    },
  );
  return { recover$ };
}

function createTransactionExecution(
  context: TransactionContext &
    ReturnType<typeof createTransactionPerform> &
    ReturnType<typeof createTransactionRecovery>,
) {
  const {
    executing$,
    mutation$,
    perform$,
    ownsTarget$,
    target,
    applied$,
    completion$,
    recover$,
  } = context;
  const execute$ = command(
    async (
      { get, set },
      policy: ExecutionPolicy,
      signal: AbortSignal,
    ): Promise<DisplayResult> => {
      signal.throwIfAborted();
      if (get(executing$)) {
        throw new CdpFault(
          "display",
          "A display transaction is already executing.",
        );
      }
      set(executing$, true);
      set(mutation$, { kind: "none" });
      using _transaction = {
        [Symbol.dispose]: () => {
          // Never issue unowned recovery on cancellation. Invalidate only
          // outstanding native writes that still belong to this selection.
          if (
            signal.aborted &&
            get(ownsTarget$) &&
            target.current() &&
            get(mutation$).kind !== "none"
          ) {
            set(target.geometry.uncertain$);
            set(applied$, null);
            set(completion$, null);
          }
          set(executing$, false);
        },
      };
      const outcome = await set(perform$, policy, signal);
      signal.throwIfAborted();
      if (outcome.kind === "failed") {
        // Recovery still owns this transaction until its geometry is proven.
        return await set(recover$, policy, outcome.error, signal);
      }
      return outcome;
    },
  );
  return { execute$ };
}

/** A selected session's native effects and painted proof, never window policy. */
export function createDisplayTransaction(
  client: CdpClient,
  target: DisplayTarget,
  host: DisplayEffects,
  ownsTarget$: Computed<boolean>,
): DisplayTransaction {
  const completion$ = state<DisplayCompletion | null>(null);
  const executing$ = state(false);
  const completed$ = computed((get) => {
    return get(completion$);
  });
  const current$ = command(({ get }, signal: AbortSignal) => {
    return (
      !signal.aborted && get(executing$) && get(ownsTarget$) && target.current()
    );
  });
  const context: TransactionContext = {
    client,
    target,
    host,
    ownsTarget$,
    applied$: state(null),
    completion$,
    mutation$: state({ kind: "none" }),
    executing$,
    captureFence$: state(null),
    current$,
  };
  const capture = createCaptureRefresh({
    ...context,
    ...createCapturePreparation(context),
  });
  const captureContext = { ...context, ...capture };
  const preparation = createDisplayPreparation(
    client,
    target,
    host.windowId,
    target.current,
    capture.refreshNative$,
    ownsTarget$,
  );
  const projectionContext = {
    ...captureContext,
    ...createTransactionCompletion(captureContext),
    preparation,
  };
  const perform = createTransactionPerform({
    ...projectionContext,
    ...createProjectionWrite(projectionContext),
  });
  const recovery = createTransactionRecovery({
    ...context,
    ...createTransactionRestore(captureContext),
  });
  const execution = createTransactionExecution({
    ...context,
    ...perform,
    ...recovery,
  });
  return { execute$: execution.execute$, completed$ };
}
