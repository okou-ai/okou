import {
  command,
  state,
  type Command,
  type Computed,
  type State,
} from "ccstate";
import type { Protocol } from "devtools-protocol";
import type { CdpClient } from "../cdp/client.ts";
import { CdpFault, isRecord } from "../cdp/errors.ts";
import { releaseRuntimeObjects } from "../cdp/runtime-objects.ts";
import {
  nativeWindowGeometry,
  positive,
  type DisplaySize,
  type NativeWindowGeometry,
  type Viewport,
} from "./geometry.ts";
import type {
  DisplayViewport,
  NativeCapture,
  NativeSnapshot,
} from "./viewport.ts";

export interface DisplayTarget {
  readonly targetId: string;
  readonly sessionId: string;
  readonly current: () => boolean;
  readonly geometry: DisplayViewport;
}

/** Native observation proof, not an accessor-backed lifetime closure. */
export interface DisplaySnapshot {
  readonly window: Protocol.Browser.GetWindowForTargetResponse;
  readonly native: NativeWindowGeometry;
  readonly remote: DisplaySize;
  readonly layout: Protocol.Page.GetLayoutMetricsResponse;
  readonly nativeSnapshot: NativeSnapshot;
}

export interface DisplayPreparation {
  readonly acquire$: Command<
    Promise<DisplaySnapshot | CdpFault | null>,
    [AbortSignal]
  >;
  readonly confirm$: Command<
    Promise<Protocol.Browser.GetWindowForTargetResponse | CdpFault>,
    [number, AbortSignal]
  >;
  readonly currentSnapshot$: Command<boolean, [DisplaySnapshot]>;
}

interface ObservedWindow {
  readonly windowId: number;
  readonly bounds: Viewport;
}

type Calibration =
  | { readonly kind: "unbound" }
  | { readonly kind: "observed"; readonly window: ObservedWindow }
  | {
      readonly kind: "captured";
      readonly window: ObservedWindow;
      readonly capture: NativeCapture;
    }
  | {
      readonly kind: "verified";
      readonly windowId: number;
      readonly geometry: NativeWindowGeometry;
    };

type CalibrationAttempt = Extract<
  Calibration,
  { kind: "captured" | "verified" }
>;

interface CalibratedWindow {
  readonly window: Protocol.Browser.GetWindowForTargetResponse;
  readonly geometry: NativeWindowGeometry;
}

class WindowStateFault extends CdpFault {
  constructor(
    readonly windowId: number,
    readonly windowState: Exclude<Protocol.Browser.WindowState, "normal">,
  ) {
    super(
      "display",
      "The browser window changed state during display synchronization.",
    );
  }
}

function observeWindow(
  window: Protocol.Browser.GetWindowForTargetResponse,
  windowId: number,
): ObservedWindow | CdpFault {
  if (!Number.isSafeInteger(window.windowId) || window.windowId !== windowId) {
    return new CdpFault("scope", "The page is outside this viewer's window.");
  }
  const windowState: unknown = window.bounds.windowState;
  if (
    windowState === "minimized" ||
    windowState === "maximized" ||
    windowState === "fullscreen"
  ) {
    return new WindowStateFault(window.windowId, windowState);
  }
  if (windowState !== undefined && windowState !== "normal") {
    return new CdpFault(
      "display",
      "The browser window state is unavailable for display synchronization.",
    );
  }
  const { width, height } = window.bounds;
  if (!positive(width) || !positive(height)) {
    return new CdpFault("display", "The browser window size is unavailable.");
  }
  return { windowId: window.windowId, bounds: { width, height } };
}

/** Native results always release runtime handles, including late replies. */
async function readMetrics(client: CdpClient, sessionId: string) {
  const release = (result: unknown) => {
    return releaseRuntimeObjects(client, sessionId, result);
  };
  const remote = await client.exchange(
    "Runtime.evaluate",
    {
      expression:
        "({width:innerWidth,height:innerHeight,dpr:devicePixelRatio})",
      returnByValue: true,
    },
    sessionId,
    { late: release, phase: "display-metrics" },
  );
  if (!(remote instanceof CdpFault)) {
    release(remote);
  }
  return remote;
}

interface PreparationContext {
  readonly client: CdpClient;
  readonly target: DisplayTarget;
  readonly windowId: number;
  readonly refreshNative$: Command<
    Promise<NativeCapture | CdpFault | null>,
    [AbortSignal]
  >;
  readonly calibration$: State<Calibration>;
  readonly current$: Command<boolean, []>;
}

function createCalibrationConfirmation(context: PreparationContext) {
  const { calibration$, current$, target, windowId, client } = context;
  /** The only installation point for a proved native frame/window association. */
  const confirmCalibration$ = command(
    (
      { get, set },
      attempt: CalibrationAttempt,
      window: Protocol.Browser.GetWindowForTargetResponse,
      snapshot: NativeSnapshot,
      signal: AbortSignal,
    ): CalibratedWindow | CdpFault | null => {
      if (signal.aborted || !set(current$) || attempt !== get(calibration$)) {
        return null;
      }
      const observed = observeWindow(window, windowId);
      if (observed instanceof CdpFault) {
        return observed;
      }
      if (
        attempt.kind === "captured"
          ? observed.windowId !== attempt.window.windowId ||
            observed.bounds.width !== attempt.window.bounds.width ||
            observed.bounds.height !== attempt.window.bounds.height
          : observed.windowId !== attempt.windowId
      ) {
        set(calibration$, { kind: "observed", window: observed });
        return null;
      }
      if (!set(target.geometry.nativeCurrent$, snapshot)) {
        return null;
      }
      if (attempt.kind === "verified") {
        return { window, geometry: attempt.geometry };
      }
      const frame = snapshot.frame;
      if (!frame) {
        return null;
      }
      if (frame.capture !== attempt.capture) {
        set(calibration$, { kind: "observed", window: observed });
        return null;
      }
      const verified = {
        kind: "verified",
        windowId: observed.windowId,
        geometry: nativeWindowGeometry(frame.device, window.bounds),
      } as const;
      set(calibration$, verified);
      return { window, geometry: verified.geometry };
    },
  );

  const readCalibration$ = command(
    async (
      { set },
      attempt: CalibrationAttempt,
      snapshot: NativeSnapshot,
      signal: AbortSignal,
    ): Promise<CalibratedWindow | CdpFault | null> => {
      const window = await client.exchange("Browser.getWindowForTarget", {
        targetId: target.targetId,
      });
      signal.throwIfAborted();
      return window instanceof CdpFault
        ? window
        : set(confirmCalibration$, attempt, window, snapshot, signal);
    },
  );
  return { readCalibration$ };
}

function remoteDisplaySize(
  metrics: Protocol.Runtime.EvaluateResponse | CdpFault,
): DisplaySize | CdpFault {
  if (metrics instanceof CdpFault) {
    return metrics;
  }
  const value: unknown = metrics.result.value;
  if (
    metrics.exceptionDetails ||
    !isRecord(value) ||
    !positive(value.width) ||
    !positive(value.height) ||
    !positive(value.dpr)
  ) {
    return new CdpFault("display", "The page display metrics are unavailable.");
  }
  return { width: value.width, height: value.height, dpr: value.dpr };
}

function isCalibrationAttempt(
  calibration: Calibration,
): calibration is CalibrationAttempt {
  return calibration.kind === "captured" || calibration.kind === "verified";
}

function createSnapshotAcquisition(
  context: PreparationContext &
    ReturnType<typeof createCalibrationConfirmation>,
) {
  const {
    calibration$,
    current$,
    target,
    refreshNative$,
    readCalibration$,
    client,
    windowId,
  } = context;
  const observeCalibration$ = command(
    async ({ get, set }, signal: AbortSignal): Promise<boolean | CdpFault> => {
      if (signal.aborted || !set(current$)) {
        return false;
      }
      const calibration = get(calibration$);
      if (calibration.kind === "verified") {
        return true;
      }
      const window = await client.exchange("Browser.getWindowForTarget", {
        targetId: target.targetId,
      });
      signal.throwIfAborted();
      if (!set(current$)) {
        return false;
      }
      if (window instanceof CdpFault) {
        return window;
      }
      // An unfinished calibration may outlive a native state change. Re-read
      // before capture so a minimized window cannot strand a later attempt.
      const observed = observeWindow(window, windowId);
      if (observed instanceof CdpFault) {
        return observed;
      }
      if (calibration.kind === "unbound") {
        await set(target.geometry.waitForNativeFrame$, signal);
        if (signal.aborted || !set(current$)) {
          return false;
        }
      }
      set(calibration$, { kind: "observed", window: observed });
      return true;
    },
  );
  const acquireSnapshot$ = command(
    async (
      { get, set },
      signal: AbortSignal,
    ): Promise<DisplaySnapshot | CdpFault | null> => {
      const calibration = await set(observeCalibration$, signal);
      signal.throwIfAborted();
      if (calibration instanceof CdpFault) {
        return calibration;
      }
      if (!calibration) {
        return null;
      }
      const observed = get(calibration$);
      if (observed.kind === "observed") {
        const capture = await set(refreshNative$, signal);
        signal.throwIfAborted();
        if (capture instanceof CdpFault) {
          return capture;
        }
        if (
          !capture ||
          signal.aborted ||
          !set(current$) ||
          observed !== get(calibration$)
        ) {
          return null;
        }
        set(calibration$, {
          kind: "captured",
          window: observed.window,
          capture,
        });
      }
      if (get(calibration$).kind === "captured") {
        await set(target.geometry.waitForNativeFrame$, signal);
      }
      if (signal.aborted || !set(current$)) {
        return null;
      }
      const attempt = get(calibration$);
      if (!isCalibrationAttempt(attempt)) {
        return null;
      }
      const nativeSnapshot = get(target.geometry.nativeSnapshot$);
      const [native, metrics, layout] = await Promise.all([
        set(readCalibration$, attempt, nativeSnapshot, signal),
        readMetrics(client, target.sessionId),
        client.exchange("Page.getLayoutMetrics", undefined, target.sessionId),
      ]);
      signal.throwIfAborted();
      if (native instanceof CdpFault) {
        return native;
      }
      if (
        !native ||
        !set(current$) ||
        !set(target.geometry.nativeCurrent$, nativeSnapshot)
      ) {
        return null;
      }
      if (layout instanceof CdpFault) {
        return layout;
      }
      const remote = remoteDisplaySize(metrics);
      if (remote instanceof CdpFault) {
        return remote;
      }
      return Object.freeze({
        window: native.window,
        native: native.geometry,
        remote: Object.freeze(remote),
        layout,
        nativeSnapshot,
      });
    },
  );
  return { acquireSnapshot$ };
}

/** Restore only during acquisition; a second failure belongs to normal recovery. */
function createSnapshotRecovery(
  context: PreparationContext & ReturnType<typeof createSnapshotAcquisition>,
) {
  const { acquireSnapshot$, calibration$, current$, client, target } = context;
  const acquirePrepared$ = command(
    async (
      { set },
      signal: AbortSignal,
    ): Promise<DisplaySnapshot | CdpFault | null> => {
      const error = await set(acquireSnapshot$, signal);
      signal.throwIfAborted();
      if (!(error instanceof WindowStateFault)) {
        return error;
      }
      if (!set(current$)) {
        return null;
      }
      set(calibration$, { kind: "unbound" });
      set(target.geometry.uncertain$);
      const restored = await client.exchange(
        "Browser.setWindowBounds",
        { windowId: error.windowId, bounds: { windowState: "normal" } },
        undefined,
        undefined,
        signal,
      );
      signal.throwIfAborted();
      if (!set(current$)) {
        return null;
      }
      if (restored instanceof CdpFault) {
        return restored;
      }
      const window = await client.exchange(
        "Browser.getWindowForTarget",
        { targetId: target.targetId },
        undefined,
        undefined,
        signal,
      );
      signal.throwIfAborted();
      if (!set(current$)) {
        return null;
      }
      if (window instanceof CdpFault) {
        return window;
      }
      const observed = observeWindow(window, error.windowId);
      if (observed instanceof CdpFault) {
        return observed;
      }
      const cleared = await client.exchange(
        "Emulation.clearDeviceMetricsOverride",
        undefined,
        target.sessionId,
        undefined,
        signal,
      );
      signal.throwIfAborted();
      if (!set(current$)) {
        return null;
      }
      if (cleared instanceof CdpFault) {
        return cleared;
      }
      set(calibration$, { kind: "observed", window: observed });
      // Reuse the fresh native capture fence; never reuse pre-restoration geometry.
      return set(acquireSnapshot$, signal);
    },
  );
  return { acquirePrepared$ };
}

function createPreparationCommands(
  context: PreparationContext & ReturnType<typeof createSnapshotRecovery>,
) {
  const { calibration$, current$, acquirePrepared$, client, target, windowId } =
    context;
  const acquire$ = command(
    async (
      { get, set },
      signal: AbortSignal,
    ): Promise<DisplaySnapshot | CdpFault | null> => {
      // A capture that never reached its proof must not be reused by the
      // next transaction. Verified geometry outlives this acquisition.
      let acquired = false;
      using _capture = {
        [Symbol.dispose]: () => {
          const calibration = get(calibration$);
          if (!acquired && set(current$) && calibration.kind === "captured") {
            set(calibration$, { kind: "observed", window: calibration.window });
          }
        },
      };
      const snapshot = await set(acquirePrepared$, signal);
      signal.throwIfAborted();
      acquired = !(snapshot instanceof CdpFault);
      return snapshot;
    },
  );

  const confirm$ = command(
    async (
      { set },
      expectedWindowId: number,
      signal: AbortSignal,
    ): Promise<Protocol.Browser.GetWindowForTargetResponse | CdpFault> => {
      const window = await client.exchange("Browser.getWindowForTarget", {
        targetId: target.targetId,
      });
      signal.throwIfAborted();
      if (window instanceof CdpFault) {
        return window;
      }
      if (set(current$)) {
        const observed = observeWindow(window, windowId);
        if (observed instanceof CdpFault) {
          return observed;
        }
        if (window.windowId !== expectedWindowId) {
          return new CdpFault(
            "scope",
            "The page moved during display synchronization.",
          );
        }
      }
      return window;
    },
  );
  return { acquire$, confirm$ };
}

/** Selected-owner acquisition; verified calibration outlives one preparation. */
export function createDisplayPreparation(
  ...[client, target, windowId, current, refreshNative$, ownsTarget$]: [
    client: CdpClient,
    target: DisplayTarget,
    windowId: number,
    current: () => boolean,
    refreshNative$: Command<
      Promise<NativeCapture | CdpFault | null>,
      [AbortSignal]
    >,
    ownsTarget$: Computed<boolean>,
  ]
): DisplayPreparation {
  // The native lifetime may change outside ccstate. Check it alongside
  // reactive selection ownership on every command invocation.
  const current$ = command(({ get }) => {
    return current() && get(ownsTarget$);
  });
  const currentSnapshot$ = command(({ set }, snapshot: DisplaySnapshot) => {
    return (
      set(current$) &&
      set(target.geometry.nativeCurrent$, snapshot.nativeSnapshot)
    );
  });
  const context: PreparationContext = {
    client,
    target,
    windowId,
    refreshNative$,
    calibration$: state({ kind: "unbound" }),
    current$,
  };
  const confirmation = createCalibrationConfirmation(context);
  const acquisition = createSnapshotAcquisition({
    ...context,
    ...confirmation,
  });
  const recovery = createSnapshotRecovery({ ...context, ...acquisition });
  const commands = createPreparationCommands({ ...context, ...recovery });
  return { ...commands, currentSnapshot$ };
}
