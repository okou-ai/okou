import {
  command,
  computed,
  state,
  type Command,
  type Computed,
  type State,
} from "ccstate";
import { delay, timeout } from "signal-timers";

import {
  recordClientTelemetry,
  startClientTelemetryMeasurement,
} from "../../../lib/client-telemetry.ts";
import {
  claimBrowserFailure,
  ownsBrowserFailure,
  detachBrowser,
} from "../reporting.ts";
import {
  createDeferredPromise,
  throwIfAbort,
  Reason,
  resetSignal,
} from "../../utils.ts";
import {
  createCdpClient,
  readTermination,
  type CdpClient,
  type CdpEvent,
  type Termination,
} from "../cdp/client.ts";
import {
  CdpFault,
  isRecord,
  isRecoverableReadFailure,
  validateConfiguration,
} from "../cdp/errors.ts";

import { diagnostic, isImageFailure } from "./diagnostic.ts";
import type { ImageEvent } from "./image-recovery.ts";
import { i18n } from "../../../i18n/index.ts";
import {
  createTargetDirectory,
  pageTarget,
  type TargetDirectory,
} from "../cdp/targets.ts";
import { CreatedTabFault, createTabCreation } from "../cdp/tabs.ts";
import {
  changesMembership,
  connectNative,
  nativeFault,
} from "../cdp/native.ts";
import {
  BrowserBridgeError,
  type OkouBrowserClient,
  type NativeEvent,
} from "@okouai/browser-extension-client";
import { createInputSession } from "../input/session.ts";
import type { NativeInputHost } from "../input/port.ts";
import { NavigationFault } from "../navigation/action.ts";
import { createNavigationData } from "../navigation/data.ts";
import type { InputStop } from "../input/lifecycle.ts";
import {
  positive,
  type DisplaySize,
  type Viewport,
} from "../display/geometry.ts";
import {
  createDisplayViewport,
  type DisplayViewport,
} from "../display/viewport.ts";
import { createDisplaySync, type DisplayState } from "../display/sync.ts";
import { captureBoundary } from "../display/capture-boundary.ts";
import { createCanvasRenderer, type FrameSink } from "../render/canvas.ts";
import type { ViewerSignals } from "./model.ts";
import type { BrowserConnection } from "../browser.ts";
import type { ViewerIntent } from "./lifecycle.ts";
import type {
  CrashObservation,
  NavigationAction,
  NavigationReceipt,
  ViewerHistory,
  ViewerNavigation,
  ViewerCaptureOptions,
  ViewerError,
  ViewerTarget,
  WindowSizeSync,
} from "./types.ts";
import {
  captureSettings,
  capturePreferences,
  sameCaptureSettings,
  type CaptureSettings,
} from "./capture.ts";
import { createScreencast } from "./screencast.ts";
import { createFrameWindow } from "./frame-window.ts";
import {
  createPresentationScope,
  createSelectedPresentation,
} from "./presentation.ts";
import { createTargetDiscovery } from "./discovery.ts";
import { readFavicon } from "./favicon.ts";
import {
  createSelectionLifecycle,
  type AttachedSelection,
  type SelectionOwner,
  type SelectionOutcome,
} from "./selection.ts";
interface FaviconDocument {
  readonly wanted: boolean;
  readonly waiting: boolean;
  readonly ready: boolean;
  readonly request?: object;
}
interface RetirementReceipts {
  readonly input: PromiseSettledResult<void>;
  readonly capture: PromiseSettledResult<void>;
  readonly display?: PromiseSettledResult<void>;
}
interface Retirement {
  readonly owner: object;
  readonly session: SelectedSession;
  /** Original evidence; native capture closure is reconciled when consumed. */
  readonly receipts: RetirementReceipts | null;
}
interface PageCrash {
  readonly owner: SelectionOwner;
  readonly intent: object;
  readonly observation: CrashObservation;
}
interface CaptureChange {
  readonly settings: CaptureSettings;
  readonly first: number;
  readonly last: number;
}
function cancelled(): DOMException {
  return new DOMException("The browser operation was cancelled.", "AbortError");
}

/** Native draw ownership, not business state. Late old cleanup cannot clear a replacement. */
function createFrameLease(root: FrameSink) {
  let active = true;
  const sink: FrameSink = {
    push(data, painted, failed, accept) {
      if (!active) {
        return;
      }
      root.push(
        data,
        (raster) => {
          if (active) {
            painted(raster);
          }
        },
        (error) => {
          if (active) {
            failed(error);
          }
        },
        (raster) => {
          return active && (accept?.(raster) ?? true);
        },
      );
    },
    invalidate() {
      if (active) {
        root.invalidate();
      }
    },
    reset() {
      if (active) {
        root.reset();
      }
    },
    dispose() {
      if (active) {
        root.invalidate();
      }
      active = false;
    },
  };
  return {
    sink,
    current() {
      return active;
    },
    retire() {
      if (active) {
        root.invalidate();
      }
      active = false;
    },
  };
}

interface SessionAuthority {
  /** Lifetime of the exact resource owner, independent of membership refresh. */
  readonly alive$: Computed<boolean>;
  /** Permission for this selected target in the current discovery round. */
  readonly admitted$: Computed<boolean>;
}

type SessionProgressEvent =
  | "input-initialized"
  | "capture-pending"
  | "frame-painted"
  | "admission-changed";

/** Facts and their publication stay together for every completion order. */
function createSessionReadiness(
  owner: SelectionOwner,
  authority: SessionAuthority,
  changed$: Command<void, [SelectionOwner]>,
) {
  const progress$ = state<{
    readonly initialization: "pending" | "complete";
    readonly picture: "pending" | "painted";
    readonly established: boolean;
  }>({ initialization: "pending", picture: "pending", established: false });
  const established$ = computed((get) => {
    return get(progress$).established;
  });
  const initialized$ = computed((get) => {
    return get(progress$).initialization === "complete";
  });
  const painted$ = computed((get) => {
    return get(progress$).picture === "painted";
  });
  const usable$ = computed((get) => {
    return (
      get(authority.alive$) &&
      get(initialized$) &&
      get(authority.admitted$) &&
      get(painted$)
    );
  });
  const transition$ = command(({ get, set }, event: SessionProgressEvent) => {
    if (!get(authority.alive$)) {
      return;
    }
    const progress = get(progress$);
    const initialization =
      event === "input-initialized" ? "complete" : progress.initialization;
    const picture =
      event === "frame-painted"
        ? "painted"
        : event === "capture-pending"
          ? "pending"
          : progress.picture;
    const established =
      progress.established ||
      (initialization === "complete" &&
        picture === "painted" &&
        get(authority.admitted$));
    if (
      initialization !== progress.initialization ||
      picture !== progress.picture ||
      established !== progress.established
    ) {
      set(progress$, { initialization, picture, established });
    } else if (event !== "admission-changed") {
      return;
    }
    // Admission remains derived from native proof, never copied into progress.
    set(changed$, owner);
  });
  return { initialized$, painted$, established$, usable$, transition$ };
}

interface SelectedSessionHost {
  readonly waitForAdmission$: Command<
    Promise<void>,
    [SelectionOwner, AbortSignal]
  >;
  readonly sink: FrameSink;
  readonly intent$: Computed<ViewerIntent>;
  readonly directory: TargetDirectory;
  readonly nativeHost: NativeInputHost;
  readonly settings$: Computed<CaptureSettings>;
  readonly failed$: Command<
    Promise<void>,
    [SelectionOwner, unknown, AbortSignal]
  >;
  readonly started$: Command<
    void,
    [SelectionOwner, CaptureSettings, AbortSignal]
  >;
  readonly sessionChanged$: Command<void, [SelectionOwner]>;
}

/** Navigation and DOM readiness replace the document and invalidate its pending read. */
function createSessionFavicon(alive$: Computed<boolean>) {
  const document$ = state<FaviconDocument>({
    wanted: true,
    waiting: false,
    ready: false,
  });
  const beginRead$ = command(({ get, set }) => {
    const document = get(document$);
    if (!document.wanted) {
      return null;
    }
    const request = {};
    set(document$, {
      wanted: false,
      waiting: !document.ready,
      ready: document.ready,
      request,
    });
    return request;
  });
  const finishRead$ = command(({ get, set }, request: object) => {
    if (!get(alive$) || get(document$).request !== request) {
      return false;
    }
    set(document$, { wanted: false, waiting: false, ready: true });
    return true;
  });
  const navigated$ = command(({ set }, restored: boolean) => {
    set(document$, { wanted: restored, waiting: !restored, ready: restored });
  });
  const domReady$ = command(({ get, set }) => {
    const document = get(document$);
    if (document.ready) {
      return false;
    }
    set(document$, {
      ready: true,
      waiting: false,
      wanted: document.waiting || document.wanted,
    });
    return true;
  });
  return { beginRead$, finishRead$, navigated$, domReady$ };
}

/** Published attachment identity is stable even while initialization is pending. */
function createSelectedSession(
  attached: AttachedSelection,
  authority: SessionAuthority,
  host: SelectedSessionHost,
) {
  const { sink, directory, nativeHost, settings$, failed$, started$ } = host;
  const { alive$, admitted$ } = authority;
  const scope = createPresentationScope(attached, alive$, host.intent$);
  const active$ = computed((get) => {
    return (
      get(admitted$) && !get(host.intent$).paused && get(scope.presenting$)
    );
  });
  const readiness = createSessionReadiness(
    attached.owner,
    { alive$, admitted$: active$ },
    host.sessionChanged$,
  );
  const invalidatePicture$ = command(({ set }) => {
    set(readiness.transition$, "capture-pending");
  });
  const waitForAdmission$ = command(async ({ set }, signal: AbortSignal) => {
    await set(host.waitForAdmission$, attached.owner, signal);
  });
  const frameLease = createFrameLease(sink);
  const geometry = createDisplayViewport();
  const navigation = createNavigationData(
    attached.client,
    attached.sessionId,
    admitted$,
  );
  const input = createInputSession(
    attached,
    active$,
    geometry,
    nativeHost,
    navigation,
  );
  const failureState$ = state<unknown>(null);
  const failure$ = computed((get) => {
    return get(failureState$);
  });
  const recordFailure$ = command(({ set }, error: unknown) => {
    set(failureState$, error);
  });
  const beginImageRetry$ = command(({ set }) => {
    set(failureState$, null);
    set(readiness.transition$, "capture-pending");
  });
  const captureFailed$ = command(
    async ({ set }, error: unknown, signal: AbortSignal): Promise<void> => {
      signal.throwIfAborted();
      await set(failed$, attached.owner, error, attached.client.signal);
    },
  );
  const captureStarted$ = command(
    ({ set }, settings: CaptureSettings, signal: AbortSignal) => {
      signal.throwIfAborted();
      set(readiness.transition$, "capture-pending");
      set(scope.starting$, signal);
      set(geometry.setCapture$, {
        width: settings.maxWidth,
        height: settings.maxHeight,
      });
      set(started$, attached.owner, settings, signal);
    },
  );
  const stream = createScreencast(
    {
      client: attached.frames,
      sessionId: attached.frameSessionId,
      maxFramesInFlight$: attached.maxFramesInFlight$,
      sink: frameLease.sink,
      alive$,
      admitted$: active$,
      fenced$: geometry.fenced$,
      waitForAdmission$,
      painted$: readiness.painted$,
      failed$: captureFailed$,
      starting$: captureStarted$,
    },
    attached.settings,
  );
  const { refresh$, prepareRetry$ } = createSessionRefreshGraph({
    attached,
    alive$,
    waitForAdmission$,
    directory,
    geometry,
    frameCurrent: frameLease.current,
    settings$,
    stream,
    captureFailed$,
    scope$: scope.scope$,
  });
  const session = {
    attached,
    alive$,
    admitted$,
    geometry,
    input,
    navigation,
    stream,
    frameLease,
    readiness,
    failure$,
    recordFailure$,
    beginImageRetry$,
    favicon: createSessionFavicon(alive$),
    waitForAdmission$,
    prepareRetry$,
    refresh$,
  };
  return {
    ...session,
    presentation: createSelectedPresentation({
      ...session,
      scope,
      invalidatePicture$,
    }),
  };
}
type SelectedSession = ReturnType<typeof createSelectedSession>;

interface SessionRefreshNodes {
  readonly attached: AttachedSelection;
  readonly alive$: Computed<boolean>;
  readonly waitForAdmission$: Command<Promise<void>, [AbortSignal]>;
  readonly directory: TargetDirectory;
  readonly geometry: DisplayViewport;
  readonly frameCurrent: () => boolean;
  readonly settings$: Computed<CaptureSettings>;
  readonly stream: ReturnType<typeof createScreencast>;
  readonly captureFailed$: Command<Promise<void>, [unknown, AbortSignal]>;
  readonly scope$: Command<AbortSignal, [AbortSignal]>;
}
type RefreshIntent = {
  readonly prepare$: Command<Promise<void>, [AbortSignal]>;
};

function createSessionRestart(
  nodes: SessionRefreshNodes,
  refreshIntent$: State<RefreshIntent | null>,
) {
  const {
    attached,
    alive$,
    waitForAdmission$,
    settings$,
    stream,
    captureFailed$,
  } = nodes;
  return command(
    async ({ get, set }, signal: AbortSignal): Promise<void | CdpFault> => {
      signal.throwIfAborted();
      const intent = get(refreshIntent$);
      if (!intent || !get(alive$)) {
        throw cancelled();
      }
      const stopped = await set(stream.stop$, signal);
      signal.throwIfAborted();
      if (stopped) {
        if (get(alive$) && stopped.code !== undefined) {
          set(stream.resume$, signal);
        }
        return stopped;
      }
      if (!get(alive$)) {
        throw cancelled();
      }
      await set(waitForAdmission$, signal);
      signal.throwIfAborted();
      await set(intent.prepare$, signal);
      signal.throwIfAborted();
      if (!get(alive$)) {
        throw cancelled();
      }
      const refused = await set(stream.begin$, get(settings$), signal);
      signal.throwIfAborted();
      if (!refused) {
        return;
      }
      if (get(alive$)) {
        // A failed start can leave a native stream. Quiesce it on the
        // original wire, then try the last acknowledged settings once.
        const stopFault = await set(stream.stop$, attached.frames.signal);
        signal.throwIfAborted();
        if (get(alive$)) {
          const restoreFault =
            stopFault ?? (await set(stream.begin$, get(settings$), signal));
          signal.throwIfAborted();
          if (restoreFault && get(alive$)) {
            await set(captureFailed$, restoreFault, signal);
          }
        }
      }
      return refused;
    },
  );
}

function createSessionRefreshGraph(nodes: SessionRefreshNodes) {
  const { attached, alive$, stream, waitForAdmission$, directory, geometry } =
    nodes;
  const refreshIntent$ = state<RefreshIntent | null>(null);
  const restartExclusive$ = createSessionRestart(nodes, refreshIntent$);
  const refresh$ = command(
    async (
      { get, set },
      prepare$: Command<Promise<void>, [AbortSignal]>,
      signal: AbortSignal,
    ): Promise<void | CdpFault> => {
      const operation = set(nodes.scope$, signal);
      if (get(refreshIntent$)) {
        throw new CdpFault(
          "display",
          "Capture preparation is already in progress.",
        );
      }
      const intent = { prepare$ };
      set(refreshIntent$, intent);
      using _intent = {
        [Symbol.dispose]: () => {
          if (get(refreshIntent$) === intent) {
            set(refreshIntent$, null);
          }
        },
      };
      const refusal = await set(
        stream.exclusive$,
        restartExclusive$,
        operation,
      );
      signal.throwIfAborted();
      operation.throwIfAborted();
      if (!get(alive$)) {
        throw cancelled();
      }
      return refusal;
    },
  );
  const prepareRetry$ = command(
    async ({ get, set }, signal: AbortSignal): Promise<void | CdpFault> => {
      signal.throwIfAborted();
      await set(waitForAdmission$, signal);
      if (!get(alive$)) {
        throw cancelled();
      }
      const before = membershipRefusal(
        await set(directory.contains$, attached.owner.targetId, signal),
      );
      signal.throwIfAborted();
      if (before) {
        return before;
      }
      if (!get(alive$)) {
        throw cancelled();
      }
      const boundary = await captureBoundary(
        attached.client,
        attached.sessionId,
        nodes.frameCurrent,
        signal,
      );
      signal.throwIfAborted();
      if (boundary instanceof CdpFault) {
        return boundary;
      }
      if (boundary === null || !get(alive$)) {
        throw cancelled();
      }
      const after = membershipRefusal(
        await set(directory.contains$, attached.owner.targetId, signal),
      );
      signal.throwIfAborted();
      if (after) {
        return after;
      }
      if (!get(alive$)) {
        throw cancelled();
      }
      set(geometry.fence$, boundary);
      set(geometry.resumePresentation$);
    },
  );
  return { refresh$, prepareRetry$ };
}

interface ControllerLinks {
  readonly canRetryDiscovery$: Computed<boolean>;
  readonly retryDiscovery$: Command<Promise<void>, [AbortSignal]>;
  readonly imageEvent$: Command<void, [ImageEvent]>;
  readonly nativeEvent$: Command<void, [NativeEvent]>;
  readonly beginClosing$: Command<void, []>;
  readonly waitForClosed$: Command<Promise<void>, [AbortSignal]>;
  readonly discoveryChanged$: Command<void, [AbortSignal]>;
  readonly discovery$: Computed<ReturnType<
    typeof createTargetDiscovery
  > | null>;
  readonly captureFailed$: Command<
    Promise<void>,
    [SelectionOwner, unknown, AbortSignal]
  >;
  readonly selectedSession$: Computed<SelectedSession | null>;
  readonly displayRecovery$: Computed<ViewerError | null>;
  readonly displayGraph$: Computed<ReturnType<typeof createDisplaySync> | null>;
  readonly display$: Computed<DisplayState>;
  readonly input$: Computed<ReturnType<typeof createInputSession> | null>;
  readonly canCreate$: Computed<boolean>;
  readonly navigation$: Computed<ViewerNavigation | null>;
  readonly history$: Computed<Promise<ViewerHistory | null>>;
  readonly navigationScope$: Computed<object | null>;
  readonly cancelCapture$: Command<void, []>;
  readonly configureCapture$: Command<Promise<void>, [AbortSignal]>;
  readonly scheduleCapture$: Command<void, []>;
  readonly waitRetirement$: Command<
    Promise<CdpFault | void>,
    [string, AbortSignal]
  >;
  readonly reconcileRetirement$: Command<
    PromiseSettledResult<void> | null,
    [Retirement, RetirementReceipts?]
  >;
  readonly detachAttached$: Command<void, [AttachedSelection]>;
  readonly finishRetirement$: Command<
    Promise<void>,
    [SelectedSession, Retirement, InputStop, AbortSignal]
  >;
  readonly retireCurrent$: Command<void, [InputStop, boolean, boolean?]>;
  readonly sessionChanged$: Command<void, [SelectionOwner]>;
  readonly waitReady$: Command<Promise<void>, [SelectionOwner, AbortSignal]>;
  readonly waitForReady$: Command<Promise<void>, [AbortSignal]>;
  readonly waitSelection$: Command<
    Promise<SelectionOutcome>,
    [SelectionOwner, AbortSignal]
  >;
  readonly attach$: Command<
    Promise<CdpFault | void>,
    [SelectionOwner, AbortSignal]
  >;
  readonly waitForAdmission$: Command<
    Promise<void>,
    [SelectionOwner, AbortSignal]
  >;
  readonly selectTab$: Command<Promise<void>, [string, AbortSignal]>;
  readonly select$: Command<Promise<SelectionOutcome>, [string, AbortSignal]>;
  readonly revalidateSelection$: Command<void, [SelectionOwner]>;
  readonly refreshFavicon$: Command<
    Promise<void>,
    [SelectedSession, AbortSignal]
  >;
  readonly event$: Command<Promise<void>, [CdpEvent, CdpClient, AbortSignal]>;
  readonly disconnected$: Command<void, [CdpFault, CdpClient]>;
  readonly createFrames$: Command<CdpClient, []>;
  readonly sampleFrameLatency$: Command<void, []>;
  readonly ensureFrames$: Command<Promise<CdpClient>, [AbortSignal]>;
  readonly start$: Command<Promise<void>, [AbortSignal]>;
  readonly createTab$: Command<Promise<string>, [AbortSignal]>;
  readonly creatingTab$: Computed<boolean>;
  readonly closeTab$: Command<Promise<void>, [string, AbortSignal]>;
  readonly navigate$: Command<
    Promise<NavigationReceipt>,
    [NavigationAction, AbortSignal]
  >;
  readonly retryImage$: Command<Promise<void>, [AbortSignal]>;
  readonly changeCapture$: Command<
    Promise<void>,
    [ViewerCaptureOptions, AbortSignal]
  >;
  readonly changeWindowSizeSync$: Command<
    Promise<void>,
    [WindowSizeSync, AbortSignal]
  >;
  readonly measure$: Command<void, [DisplaySize | null]>;
  readonly syncDisplay$: Command<Promise<void>, [AbortSignal]>;
  readonly restoreSelection$: Command<Promise<void>, [AbortSignal]>;
  readonly reconcileSelection$: Command<
    Promise<SelectionOutcome>,
    [AbortSignal]
  >;
  readonly pause$: Command<Promise<void>, [boolean, AbortSignal]>;
  readonly revokeAuthority$: Command<void, []>;
  readonly refreshAuthority$: Command<Promise<void>, [AbortSignal]>;
  readonly rejectFavicon$: Command<void, [string, string]>;
  readonly dispose$: Command<void, []>;
}

function createControllerResources(canvas: HTMLCanvasElement) {
  const resetOwner$ = resetSignal();
  const resetSelection$ = resetSignal();
  const resetReloadReceipt$ = resetSignal();
  const resetCreate$ = resetSignal();
  const sink = createCanvasRenderer(canvas);
  const selection = createSelectionLifecycle();
  return {
    resetOwner$,
    resetSelection$,
    resetReloadReceipt$,
    resetCreate$,
    sink,
    selection,
    selectedOwner$: selection.owner$,
    attachedState$: selection.attachment$,
  };
}

/** Private inputs to the controller's command and computed builders. */
interface ControllerAtoms {
  readonly clientState$: State<CdpClient | null>;
  readonly nativeState$: State<OkouBrowserClient | null>;
  readonly closingState$: State<boolean>;
  readonly disconnectingState$: State<boolean>;
  readonly closedState$: State<PromiseSettledResult<void> | null>;
  readonly framesState$: State<CdpClient | null>;
  readonly connectedState$: State<boolean>;
  readonly disposedState$: State<boolean>;
  readonly bootstrapping$: State<boolean>;
  readonly chosenOnce$: State<boolean>;
  readonly crashedSelection$: State<PageCrash | null>;
  readonly pendingTermination$: State<string | null>;
  readonly retirements$: State<ReadonlyMap<string, Retirement>>;
  readonly displaySize$: State<DisplaySize | null>;
  readonly captureSize$: State<DisplaySize | null>;
  readonly captureStartedState$: State<CaptureSettings | null>;
  readonly captureUpdated$: State<number>;
  readonly targetRevision$: State<number>;
  readonly extensionRevision$: State<number>;
  readonly readinessFailure$: State<unknown>;
  readonly authorityRevoked$: State<boolean>;
  readonly closingTargets$: State<ReadonlyMap<string, ReadonlySet<string>>>;
  readonly creationOwner$: State<object | null>;
}

function createTabOpeningGraph(
  model: ViewerSignals,
  creation$: Computed<ReturnType<typeof createTabCreation> | null>,
) {
  const openings$ = state<ReadonlyMap<object, ReadonlySet<string>>>(new Map());
  const canKeepWindow$ = command(({ get }, targetId: string) => {
    return [...get(openings$).values()].every((existing) => {
      return existing.has(targetId);
    });
  });
  const open$ = command(async ({ get, set }, signal: AbortSignal) => {
    const opening = {};
    // Known identities predate this opening even before membership settles.
    // Close decisions still require their current authoritative scope proof.
    const existing = get(model.knownTargetIds$);
    set(openings$, new Map(get(openings$)).set(opening, existing));
    using _opening = {
      [Symbol.dispose]: () => {
        const openings = new Map(get(openings$));
        openings.delete(opening);
        set(openings$, openings);
      },
    };
    // New candidates cannot keep a window alive until preparation or cleanup ends.
    const targetId = await set(get(creation$)!.open$, signal);
    // A confirmed tab is a keeper for every concurrent native opening.
    set(
      openings$,
      new Map(
        [...get(openings$)].map(([owner, keepers]) => {
          return [owner, new Set(keepers).add(targetId)];
        }),
      ),
    );
    return targetId;
  });
  return { open$, canKeepWindow$ };
}

interface ControllerOwner {
  readonly authority$: Computed<boolean>;
  readonly reportedCrash$: Computed<CrashObservation | undefined>;
  readonly nativeHost: NativeInputHost;
  readonly preferredTargetId: string | null;
  readonly selectionChanged$: Command<void, []>;
  readonly presentedTarget$: Computed<string | null>;
  readonly framePresented$: Command<void, [string]>;
  readonly frameCleared$: Command<void, []>;
}

function createControllerSignals(
  model: ViewerSignals,
  connection: BrowserConnection,
  canvas: HTMLCanvasElement,
  owner: ControllerOwner,
  atoms: ControllerAtoms,
) {
  const { authority$ } = owner;
  const resources = createControllerResources(canvas);
  // A sent reload belongs to the selected tab across temporary loss of visibility
  // or authority. A new selection must release it before recovering another tab.
  const selectionChanged$ = command(({ set }) => {
    set(resources.resetReloadReceipt$);
    set(owner.selectionChanged$);
  });
  const {
    clientState$,
    connectedState$,
    disposedState$,
    captureSize$,
    captureStartedState$,
  } = atoms;
  const connected$ = computed((get) => {
    return get(connectedState$) && !get(disposedState$);
  });
  const available$ = computed((get) => {
    return (
      get(connected$) &&
      get(authority$) &&
      !get(atoms.authorityRevoked$) &&
      !get(model.intent$).paused
    );
  });
  const crashed$ = computed((get) => {
    const crash = get(atoms.crashedSelection$);
    return crash &&
      get(model.selectedTabId$) === crash.owner.targetId &&
      get(model.intent$).selection === crash.intent
      ? crash
      : null;
  });
  const settings$ = computed((get) => {
    return captureSettings(get(model.capture$), get(captureSize$));
  });
  const frameWindow$ = computed((get) => {
    const frames = get(atoms.framesState$);
    return frames ? createFrameWindow(frames) : null;
  });
  const capturePending$ = computed((get) => {
    const started = get(captureStartedState$);
    return !started || !sameCaptureSettings(started, get(settings$));
  });
  const wakeListeners$ = state<ReadonlySet<() => void>>(new Set());
  const wake$ = command(({ get, set }) => {
    const listeners = get(wakeListeners$);
    set(wakeListeners$, new Set());
    for (const listener of listeners) {
      listener();
    }
  });
  const waitEvent$ = command(
    async ({ get, set }, signal: AbortSignal): Promise<void> => {
      signal.throwIfAborted();
      const event = createDeferredPromise<void>(signal);
      const listener = () => {
        if (!event.settled()) {
          event.resolve();
        }
      };
      set(wakeListeners$, new Set(get(wakeListeners$)).add(listener));
      using _listener = {
        [Symbol.dispose]: () => {
          const listeners = new Set(get(wakeListeners$));
          listeners.delete(listener);
          set(wakeListeners$, listeners);
        },
      };
      await event.promise;
      signal.throwIfAborted();
    },
  );
  const assertAvailable$ = command(({ get }, signal: AbortSignal) => {
    signal.throwIfAborted();
    if (!get(available$)) {
      throw cancelled();
    }
  });
  const directory$ = computed((get) => {
    const client = get(clientState$);
    const native = get(atoms.nativeState$);
    return client && native
      ? createTargetDirectory(client, connection.windowId, native)
      : null;
  });
  const creation$ = computed((get) => {
    const client = get(clientState$);
    const directory = get(directory$);
    const native = get(atoms.nativeState$);
    return client && directory && native
      ? createTabCreation(client, directory, {
          native,
          windowId: connection.windowId,
          current$: available$,
        })
      : null;
  });
  return {
    model,
    connection,
    ...owner,
    selectionChanged$,
    ...resources,
    connected$,
    available$,
    crashed$,
    settings$,
    frameWindow$,
    capturePending$,
    wake$,
    waitEvent$,
    assertAvailable$,
    directory$,
    tabOpening: createTabOpeningGraph(model, creation$),
  };
}
type ControllerState = ControllerAtoms &
  ReturnType<typeof createControllerSignals>;
type ControllerContext<Keys extends keyof ControllerState> = Pick<
  ControllerState,
  Keys
>;
type ControllerDependencies<Keys extends keyof ControllerLinks> = Computed<
  Pick<ControllerLinks, Keys>
>;

function createDiscoveryFailure(
  context: ControllerContext<
    "connected$" | "connectedState$" | "model" | "readinessFailure$" | "wake$"
  >,
  links$: ControllerDependencies<"beginClosing$" | "retireCurrent$">,
) {
  const { model, readinessFailure$, connected$, wake$ } = context;
  return command(({ get, set }, error: unknown, signal: AbortSignal): void => {
    if (signal.aborted || !get(connected$)) {
      return;
    }
    if (error instanceof CdpFault) {
      // Startup/refresh publishes this exact failure to the viewer.
      claimBrowserFailure(error);
    }
    set(readinessFailure$, error);
    const recoverable = isRecoverableReadFailure(error);
    if (!recoverable) {
      set(context.connectedState$, false);
    }
    set(get(links$).retireCurrent$, "target-replaced", recoverable);
    set(model.transition$, {
      type: recoverable ? "failed" : "discovery-failed",
      error: diagnostic(error),
    });
    set(wake$);
    if (!recoverable) {
      set(get(links$).beginClosing$);
    }
  });
}

type DiscoveryContext = ControllerContext<
  | "attachedState$"
  | "available$"
  | "bootstrapping$"
  | "chosenOnce$"
  | "closingTargets$"
  | "connected$"
  | "connectedState$"
  | "crashed$"
  | "creationOwner$"
  | "directory$"
  | "model"
  | "nativeHost"
  | "preferredTargetId"
  | "readinessFailure$"
  | "selectionChanged$"
  | "selectedOwner$"
  | "wake$"
>;

function createDiscoveryRetry(
  context: ControllerContext<"connected$" | "readinessFailure$">,
  discovery$: ControllerLinks["discovery$"],
): Pick<ControllerLinks, "canRetryDiscovery$" | "retryDiscovery$"> {
  const canRetryDiscovery$ = computed((get) => {
    return (
      get(context.connected$) &&
      isRecoverableReadFailure(get(context.readinessFailure$))
    );
  });
  const retryDiscovery$ = command(async ({ get, set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    if (!get(canRetryDiscovery$)) {
      return;
    }
    await set(get(discovery$)!.refresh$, signal);
    signal.throwIfAborted();
    if (!get(context.connected$)) {
      throw cancelled();
    }
  });
  return { canRetryDiscovery$, retryDiscovery$ };
}

function createDiscoveryInvalidation(
  context: DiscoveryContext,
  links$: ControllerDependencies<"retireCurrent$" | "selectedSession$">,
) {
  return command(
    ({ get, set }, retainAttached: boolean, signal: AbortSignal) => {
      signal.throwIfAborted();
      if (!get(context.connected$)) {
        return;
      }
      // A tab opening or closing invalidates an unfinished attachment. A
      // crashed selection has already retired and Reload checks membership itself.
      const attaching =
        get(context.selectedOwner$) && !get(context.attachedState$);
      if (!retainAttached || attaching) {
        set(get(links$).retireCurrent$, "target-replaced", true, true);
      } else {
        // Retain resources, not authority: discovery gates input and frame admission
        // until the selected target has a fresh proof in this round.
        const selected = get(get(links$).selectedSession$);
        if (selected) {
          set(selected.input.revoke$);
          set(selected.readiness.transition$, "admission-changed");
        }
        set(context.wake$);
      }
    },
  );
}

function createInputSuspension(
  context: ControllerContext<
    | "attachedState$"
    | "selectedOwner$"
    | "readinessFailure$"
    | "model"
    | "wake$"
  >,
  links$: ControllerDependencies<"retireCurrent$">,
) {
  return command(
    async (
      { get, set },
      selected: SelectedSession,
      authority: (() => boolean) | null,
      signal: AbortSignal,
    ): Promise<void> => {
      const fault = await set(selected.input.suspendReceipt$, signal);
      signal.throwIfAborted();
      if (fault) {
        if (authority && !authority()) {
          throw cancelled();
        }
        // Failed original releases cannot admit input or poison another selection.
        if (
          get(context.attachedState$) !== selected.attached ||
          get(context.selectedOwner$) !== selected.attached.owner
        ) {
          return;
        }
        set(context.readinessFailure$, fault);
        set(get(links$).retireCurrent$, "target-replaced", false, true);
        set(context.model.transition$, {
          type: "failed",
          error: diagnostic(fault),
        });
        set(context.wake$);
        if (authority) {
          throw fault;
        }
      }
    },
  );
}

function createDiscoveryInputCleanup(
  context: DiscoveryContext,
  links$: ControllerDependencies<"retireCurrent$" | "selectedSession$">,
) {
  const suspend$ = createInputSuspension(context, links$);
  return command(async ({ get, set }, signal: AbortSignal): Promise<void> => {
    const selected = get(get(links$).selectedSession$);
    if (selected) {
      await set(suspend$, selected, null, signal);
      signal.throwIfAborted();
    }
  });
}

type DiscoveryDependencies = ControllerDependencies<
  | "beginClosing$"
  | "retireCurrent$"
  | "selectTab$"
  | "selectedSession$"
  | "scheduleCapture$"
>;

function createDiscoveryReadmission(links$: DiscoveryDependencies) {
  return command(({ get, set }) => {
    const retained = get(get(links$).selectedSession$);
    if (!retained) {
      return;
    }
    set(retained.readiness.transition$, "admission-changed");
    set(retained.stream.present$);
    if (get(retained.admitted$) && get(retained.readiness.initialized$)) {
      set(get(links$).scheduleCapture$);
    }
  });
}

function successorAfterClose(
  targets: readonly ViewerTarget[],
  preceding: ReadonlySet<string>,
) {
  return (
    targets.find((target) => {
      return !preceding.has(target.id);
    }) ?? targets.at(-1)
  );
}

function createDiscoveryGraph(
  context: DiscoveryContext,
  links$: DiscoveryDependencies,
): Pick<
  ControllerLinks,
  "discoveryChanged$" | "discovery$" | "canRetryDiscovery$" | "retryDiscovery$"
> {
  const {
    model,
    bootstrapping$,
    chosenOnce$,
    closingTargets$,
    connected$,
    available$,
    wake$,
    directory$,
    nativeHost,
  } = context;
  const canAttach$ = computed((get) => {
    if (!get(available$) || get(context.creationOwner$)) {
      return false;
    }
    if (!get(model.selectedTabId$)) {
      return !get(chosenOnce$) && !get(bootstrapping$);
    }
    return (
      !get(context.selectedOwner$) &&
      !get(model.imageRecovery$) &&
      !get(context.crashed$)
    );
  });
  const readmitted$ = createDiscoveryReadmission(links$);
  const discoveryFailed$ = createDiscoveryFailure(context, links$);
  const discoveryChanged$ = command(
    ({ get, set }, signal: AbortSignal): void => {
      if (signal.aborted || !get(connected$)) {
        return;
      }
      set(context.readinessFailure$, (error) => {
        return isRecoverableReadFailure(error) ? null : error;
      });
      const { inventory, selectedTargetId } = get(model.snapshot$);
      const { targets } = inventory;
      if (
        selectedTargetId &&
        !targets.some((target) => {
          return target.id === selectedTargetId;
        })
      ) {
        const preceding = get(closingTargets$).get(selectedTargetId);
        const next = preceding && successorAfterClose(targets, preceding);
        set(context.selectionChanged$);
        // An explicit close supersedes a pending new tab. Passive loss lets it finish.
        set(get(links$).retireCurrent$, "target-replaced", false, !preceding);
        // Remember the neighbor even when visibility or authority delays attachment.
        set(
          model.transition$,
          next
            ? {
                type: "select",
                targetId: next.id,
                paused: get(model.intent$).paused,
              }
            : { type: "target-lost", error: null },
        );
        set(chosenOnce$, false);
      }
      const selected = get(model.selectedTabId$);
      const targetId = selected ?? targets[0]?.id;
      if (targetId && get(canAttach$)) {
        detachBrowser(
          set(get(links$).selectTab$, targetId, signal),
          Reason.DomCallback,
          selected
            ? "browser revalidated selection"
            : "browser discovered selection",
        );
      } else if (!selected && !targets.length && !get(context.creationOwner$)) {
        set(model.transition$, { type: "target-lost", error: null });
      }
      set(readmitted$);
      set(nativeHost.synchronize$);
      set(wake$);
    },
  );
  const invalidated$ = createDiscoveryInvalidation(context, links$);
  const settleInput$ = createDiscoveryInputCleanup(context, links$);
  const discovery$ = computed((get) => {
    const directory = get(directory$);
    return directory
      ? createTargetDiscovery(
          directory,
          {
            inventoryState$: model.inventoryState$,
            snapshot$: model.snapshot$,
            intent$: model.intent$,
            inventory$: model.inventoryUpdate$,
          },
          {
            preferredTargetId: context.preferredTargetId,
            invalidated$,
            settleInput$,
            changed$: discoveryChanged$,
            failed$: discoveryFailed$,
          },
        )
      : null;
  });
  return {
    discoveryChanged$,
    discovery$,
    ...createDiscoveryRetry(context, discovery$),
  };
}

function createImageRecoveryGraph(
  context: ControllerContext<"model" | "wake$">,
  links$: ControllerDependencies<"displayGraph$">,
): Pick<ControllerLinks, "imageEvent$"> {
  const { model, wake$ } = context;
  const imageEvent$ = command(({ get, set }, event: ImageEvent) => {
    const decision = set(model.transition$, event);
    if (decision?.resumeDisplay) {
      const display = get(get(links$).displayGraph$);
      if (display) {
        set(display.setSuspended$, false);
      }
    }
    set(wake$);
  });
  return { imageEvent$ };
}

function createCaptureRecoveryGraph(
  context: ControllerContext<
    | "framesState$"
    | "model"
    | "nativeHost"
    | "readinessFailure$"
    | "retirements$"
    | "sink"
    | "wake$"
  >,
  links$: ControllerDependencies<
    | "displayGraph$"
    | "imageEvent$"
    | "reconcileRetirement$"
    | "retireCurrent$"
    | "selectedSession$"
  >,
): Pick<ControllerLinks, "captureFailed$"> {
  const { model, sink, retirements$, readinessFailure$, wake$, nativeHost } =
    context;
  const captureFailed$ = command(
    async (
      { get, set },
      owner: SelectionOwner,
      error: unknown,
      signal: AbortSignal,
    ): Promise<void> => {
      const selected = get(get(links$).selectedSession$);
      if (
        !selected ||
        selected.attached.owner !== owner ||
        selected.attached.frames !== get(context.framesState$) ||
        !get(selected.alive$)
      ) {
        return;
      }
      const fault = diagnostic(error);
      set(selected.recordFailure$, error);
      set(selected.presentation.cancel$);
      if (!isImageFailure(fault)) {
        set(readinessFailure$, error);
        set(get(links$).retireCurrent$, "target-replaced", false, true);
        set(model.transition$, { type: "failed", error: fault });
        set(wake$);
        return;
      }
      if (
        get(retirements$).size >= 512 &&
        !get(retirements$).has(owner.targetId)
      ) {
        selected.attached.client.close(
          new CdpFault("protocol", "Too many unconfirmed capture owners."),
        );
        return;
      }
      const recoveryOwner = {};
      const retirement: Retirement = {
        owner: recoveryOwner,
        session: selected,
        receipts: null,
      };
      set(
        retirements$,
        new Map(get(retirements$)).set(owner.targetId, retirement),
      );
      set(selected.stream.suspend$);
      set(selected.readiness.transition$, "capture-pending");
      const display = get(get(links$).displayGraph$);
      if (display) {
        set(display.setSuspended$, true);
      }
      set(selected.geometry.suspendPresentation$);
      sink.invalidate();
      // A retained transition preview is not a live image after decode failure.
      set(model.transition$, { type: "stopped", retainFrame: true });
      set(get(links$).imageEvent$, {
        type: "image-failed",
        owner: recoveryOwner,
        targetId: owner.targetId,
        error: fault,
      });
      set(nativeHost.synchronize$);
      const [input, capture, displayReceipt] = await Promise.allSettled([
        set(selected.input.suspend$, selected.attached.client.signal),
        set(selected.stream.quiesce$, selected.attached.frames.signal),
        ...(display
          ? [set(display.waitForIdle$, selected.attached.client.signal)]
          : []),
      ]);
      signal.throwIfAborted();
      set(get(links$).reconcileRetirement$, retirement, {
        input,
        capture,
        display: displayReceipt,
      });
      signal.throwIfAborted();
    },
  );
  return { captureFailed$ };
}

function createSelectedSessionsGraph(
  context: ControllerContext<
    | "attachedState$"
    | "authority$"
    | "authorityRevoked$"
    | "connected$"
    | "captureStartedState$"
    | "captureUpdated$"
    | "directory$"
    | "nativeHost"
    | "model"
    | "selectedOwner$"
    | "settings$"
    | "sink"
  >,
  links$: ControllerDependencies<
    | "captureFailed$"
    | "discovery$"
    | "scheduleCapture$"
    | "waitForAdmission$"
    | "sessionChanged$"
  >,
): Pick<ControllerLinks, "selectedSession$"> {
  const {
    sink,
    selectedOwner$,
    attachedState$,
    captureStartedState$,
    captureUpdated$,
    authority$,
    authorityRevoked$,
    connected$,
    settings$,
    directory$,
    nativeHost,
  } = context;
  const captureStarted$ = command(
    (
      { get, set },
      owner: SelectionOwner,
      settings: CaptureSettings,
      signal: AbortSignal,
    ): void => {
      signal.throwIfAborted();
      if (get(selectedOwner$) !== owner) {
        return;
      }
      set(captureUpdated$, performance.now());
      set(captureStartedState$, settings);
      set(get(links$).scheduleCapture$);
    },
  );
  const selectedSession$: Computed<SelectedSession | null> = computed((get) => {
    const attached = get(attachedState$);
    const directory = get(directory$);
    if (!attached || !directory) {
      return null;
    }
    const alive$ = computed((get) => {
      return get(connected$) && get(selectedOwner$) === attached.owner;
    });
    const admitted$ = computed((get) => {
      const discovery = get(get(links$).discovery$);
      return (
        get(alive$) &&
        get(authority$) &&
        !get(authorityRevoked$) &&
        !!discovery &&
        get(discovery.admitted$) &&
        get(discovery.selectedTargetId$) === attached.owner.targetId
      );
    });
    return createSelectedSession(
      attached,
      { alive$, admitted$ },
      {
        waitForAdmission$: get(links$).waitForAdmission$,
        sink,
        intent$: context.model.intent$,
        directory,
        nativeHost,
        settings$,
        failed$: get(links$).captureFailed$,
        started$: captureStarted$,
        sessionChanged$: get(links$).sessionChanged$,
      },
    );
  });
  return { selectedSession$ };
}

function createDisplayGraph(
  context: ControllerContext<
    | "available$"
    | "capturePending$"
    | "clientState$"
    | "connected$"
    | "connection"
    | "model"
  >,
  links$: ControllerDependencies<
    "discovery$" | "scheduleCapture$" | "selectedSession$"
  >,
): Pick<
  ControllerLinks,
  "displayRecovery$" | "displayGraph$" | "display$" | "input$" | "canCreate$"
> {
  const {
    model,
    connection,
    clientState$,
    connected$,
    available$,
    capturePending$,
  } = context;
  const refreshCapture$ = command(
    async (
      { get, set },
      prepare$: Command<Promise<void>, [AbortSignal]>,
      signal: AbortSignal,
    ): Promise<void | CdpFault> => {
      const selected = get(get(links$).selectedSession$);
      if (!selected || !get(selected.alive$)) {
        throw cancelled();
      }
      const refusal = await set(selected.refresh$, prepare$, signal);
      signal.throwIfAborted();
      if (refusal) {
        return refusal;
      }
      set(get(links$).scheduleCapture$);
    },
  );
  const displaySettled$ = command(({ get, set }) => {
    if (get(connected$)) {
      set(get(links$).scheduleCapture$);
    }
  });
  const displayGraph$ = computed((get) => {
    const client = get(clientState$);
    return client
      ? createDisplaySync(client, {
          windowId: connection.windowId,
          capturePending$,
          refresh$: refreshCapture$,
          settled$: displaySettled$,
        })
      : null;
  });
  const displayRecovery$ = computed((get): ViewerError | null => {
    const display = get(displayGraph$);
    const recovery = display && get(connected$) ? get(display.recovery$) : null;
    return recovery ? diagnostic(recovery.result.error) : null;
  });
  const display$ = computed((get): DisplayState => {
    const display = get(displayGraph$);
    return display ? get(display.state$) : { ready: false, pending: false };
  });
  const input$ = computed((get) => {
    const selected = get(get(links$).selectedSession$);
    const image = get(model.imageRecovery$);
    return selected &&
      get(selected.readiness.usable$) &&
      get(selected.input.available$) &&
      (!image || image.phase === "presented")
      ? selected.input
      : null;
  });
  const canCreate$ = computed((get) => {
    if (!get(available$)) {
      return false;
    }
    if (get(input$) !== null) {
      return true;
    }
    const discovery = get(get(links$).discovery$);
    const snapshot = get(model.snapshot$);
    return (
      !!discovery &&
      get(discovery.admitted$) &&
      get(model.empty$) &&
      snapshot.selectedTargetId === null
    );
  });
  return {
    displayRecovery$,
    displayGraph$,
    display$,
    input$,
    canCreate$,
  };
}

type CaptureContext = ControllerContext<
  | "assertAvailable$"
  | "available$"
  | "capturePending$"
  | "captureStartedState$"
  | "captureUpdated$"
  | "displaySize$"
  | "settings$"
>;

type CaptureLinks = ControllerDependencies<
  "display$" | "selectedSession$" | "waitReady$"
>;

function createCaptureGraph(
  context: CaptureContext,
  links$: CaptureLinks,
): Pick<
  ControllerLinks,
  "cancelCapture$" | "configureCapture$" | "scheduleCapture$"
> {
  const {
    displaySize$,
    captureStartedState$,
    captureUpdated$,
    settings$,
    capturePending$,
    assertAvailable$,
  } = context;
  const captureChange$ = state<CaptureChange | null>(null);
  const captureScheduled$ = state(false);
  const resetCaptureDeadline$ = resetSignal();
  const cancelCapture$ = command(({ set }) => {
    set(resetCaptureDeadline$);
    set(captureScheduled$, false);
    set(captureChange$, null);
  });
  const configureCapture$ = command(
    async ({ get, set }, signal: AbortSignal): Promise<void> => {
      set(assertAvailable$, signal);
      set(cancelCapture$);
      const selected = get(get(links$).selectedSession$);
      if (!selected || !get(selected.alive$)) {
        throw cancelled();
      }
      const operation = set(selected.presentation.scope$, signal);
      await set(selected.waitForAdmission$, operation);
      signal.throwIfAborted();
      set(assertAvailable$, operation);
      if (!get(capturePending$)) {
        return;
      }
      const requested = get(settings$);
      set(selected.readiness.transition$, "capture-pending");
      await set(selected.presentation.configure$, requested, operation);
      signal.throwIfAborted();
      operation.throwIfAborted();
      if (
        !get(selected.alive$) ||
        !sameCaptureSettings(requested, get(settings$))
      ) {
        throw cancelled();
      }
      await set(get(links$).waitReady$, selected.attached.owner, operation);
      signal.throwIfAborted();
      operation.throwIfAborted();
      if (!sameCaptureSettings(requested, get(settings$))) {
        throw cancelled();
      }
    },
  );
  const scheduleCapture$: Command<void, []> = command(({ get, set }) => {
    const selected = get(get(links$).selectedSession$);
    if (
      !get(context.available$) ||
      !selected ||
      !get(selected.admitted$) ||
      get(get(links$).display$).pending
    ) {
      return;
    }
    const settings = get(settings$);
    const started = get(captureStartedState$);
    if (started && sameCaptureSettings(started, settings)) {
      set(cancelCapture$);
      return;
    }
    const preferenceChanged =
      !!started &&
      (started.format !== settings.format ||
        started.quality !== settings.quality);
    const size = get(displaySize$);
    if (
      !preferenceChanged &&
      (!size || ![size.width, size.height, size.dpr].every(positive))
    ) {
      return;
    }
    const now = performance.now();
    const previous = get(captureChange$);
    if (
      previous &&
      sameCaptureSettings(previous.settings, settings) &&
      get(captureScheduled$)
    ) {
      return;
    }
    const change = { settings, first: previous?.first ?? now, last: now };
    set(captureChange$, change);
    const deadline = Math.max(
      get(captureUpdated$) + 150,
      Math.min(change.last + 200, change.first + 1000),
    );
    // Each schedule replaces the previous deadline; only the latest can fire.
    timeout(
      () => {
        set(captureScheduled$, false);
        if (!get(selected.admitted$)) {
          return;
        }
        if (performance.now() - get(captureUpdated$) < 150) {
          set(scheduleCapture$);
        } else {
          detachBrowser(
            set(configureCapture$, selected.attached.frames.signal),
            Reason.DomCallback,
            "browser capture resize",
          );
        }
      },
      Math.max(0, Math.ceil(deadline - now)),
      { signal: set(resetCaptureDeadline$, selected.attached.frames.signal) },
    );
    set(captureScheduled$, true);
  });
  return { cancelCapture$, configureCapture$, scheduleCapture$ };
}

type RetirementReceiptsContext = ControllerContext<
  | "closingState$"
  | "disposedState$"
  | "model"
  | "retirements$"
  | "waitEvent$"
  | "wake$"
>;

const detachAttached$ = command((_, attached: AttachedSelection) => {
  if (attached.frames !== attached.client) {
    attached.frames.notify("Target.detachFromTarget", {
      sessionId: attached.frameSessionId,
    });
  }
  attached.client.notify("Target.detachFromTarget", {
    sessionId: attached.sessionId,
  });
});

function createRetirementReceiptsGraph(
  context: RetirementReceiptsContext,
  links$: ControllerDependencies<"imageEvent$">,
) {
  const {
    model,
    disposedState$,
    closingState$,
    retirements$,
    wake$,
    waitEvent$,
  } = context;
  const reconcileRetirement$ = command(
    (
      { get, set },
      retirement: Retirement,
      receipts?: RetirementReceipts,
    ): PromiseSettledResult<void> | null => {
      const targetId = retirement.session.attached.owner.targetId;
      if (get(retirements$).get(targetId) !== retirement) {
        return null;
      }
      const evidence = receipts ?? retirement.receipts;
      if (!evidence) {
        return null;
      }
      const { input, capture, display } = evidence;
      // A native end supersedes only this capture's error, never other effects.
      const result: PromiseSettledResult<void> =
        input.status === "rejected"
          ? input
          : capture.status === "rejected" &&
              !get(retirement.session.stream.stopped$)
            ? capture
            : display?.status === "rejected"
              ? display
              : { status: "fulfilled", value: undefined };
      if (result.status === "rejected" && !receipts) {
        return result;
      }
      const remaining = new Map(get(retirements$));
      if (result.status === "fulfilled") {
        remaining.delete(targetId);
      } else if (receipts) {
        remaining.set(targetId, { ...retirement, receipts });
      }
      set(retirements$, remaining);
      const image = get(model.imageRecovery$);
      if (!get(disposedState$) && image?.owner === retirement.owner) {
        set(get(links$).imageEvent$, {
          type: "image-settled",
          owner: image.owner,
          ready: result.status === "fulfilled",
        });
      } else {
        set(wake$);
      }
      return result;
    },
  );
  const waitRetirement$ = command(
    async (
      { get, set },
      targetId: string,
      signal: AbortSignal,
    ): Promise<void | CdpFault> => {
      while (true) {
        signal.throwIfAborted();
        const fence = get(retirements$).get(targetId);
        if (!fence) {
          return;
        }
        const result = set(reconcileRetirement$, fence);
        if (result?.status === "rejected") {
          if (result.reason instanceof CdpFault) {
            return result.reason;
          }
          throw result.reason;
        }
        if (result?.status === "fulfilled") {
          return;
        }
        await set(waitEvent$, signal);
      }
    },
  );
  const finishRetirement$ = command(
    async (
      { get, set },
      selected: SelectedSession,
      retirement: Retirement,
      reason: InputStop,
      signal: AbortSignal,
    ): Promise<void> => {
      const [input, capture] = await Promise.allSettled([
        set(
          selected.input.retire$,
          reason === "disconnected" ? "disposed" : reason,
          selected.attached.client.signal,
        ),
        set(selected.stream.dispose$, selected.attached.frames.signal),
      ]);
      // Local owner cancellation cannot erase an already-settled original
      // input failure while independent capture cleanup is still unwinding.
      if (signal.aborted) {
        if (input.status === "rejected") {
          throw input.reason;
        }
        signal.throwIfAborted();
      }
      // Once closing begins, the transport close owns session detachment.
      if (!get(closingState$)) {
        set(detachAttached$, selected.attached);
      }
      set(reconcileRetirement$, retirement, { input, capture });
      // The fence retains uncertainty; the existing detached owner reports the
      // original input failure only after detachment and waiter publication.
      if (input.status === "rejected") {
        throw input.reason;
      }
      signal.throwIfAborted();
    },
  );
  return {
    reconcileRetirement$,
    waitRetirement$,
    detachAttached$,
    finishRetirement$,
  };
}

function createRetirementsGraph(
  context: ControllerContext<
    | "captureStartedState$"
    | "closingState$"
    | "creationOwner$"
    | "disposedState$"
    | "frameCleared$"
    | "model"
    | "nativeHost"
    | "resetCreate$"
    | "resetSelection$"
    | "retirements$"
    | "selection"
    | "sink"
    | "waitEvent$"
    | "wake$"
  >,
  links$: ControllerDependencies<
    "cancelCapture$" | "displayGraph$" | "imageEvent$" | "selectedSession$"
  >,
): Pick<
  ControllerLinks,
  | "reconcileRetirement$"
  | "waitRetirement$"
  | "detachAttached$"
  | "finishRetirement$"
  | "retireCurrent$"
> {
  const {
    model,
    resetSelection$,
    resetCreate$,
    sink,
    disposedState$,
    selection,
    retirements$,
    captureStartedState$,
    creationOwner$,
    wake$,
    nativeHost,
  } = context;
  const receipts = createRetirementReceiptsGraph(context, links$);
  const retireCurrent$: Command<void, [InputStop, boolean, boolean?]> = command(
    (
      { get, set },
      reason: InputStop,
      retainFrame: boolean,
      preserveCreation = false,
    ) => {
      const selected = get(get(links$).selectedSession$);
      if (selected) {
        set(selected.presentation.cancel$);
        const image = get(model.imageRecovery$);
        const fence: Retirement = {
          owner: image?.owner ?? {},
          session: selected,
          receipts: null,
        };
        const previous = get(retirements$).get(
          selected.attached.owner.targetId,
        );
        if (!previous?.receipts) {
          set(
            retirements$,
            new Map(get(retirements$)).set(
              selected.attached.owner.targetId,
              fence,
            ),
          );
        }
        if (image && !get(disposedState$)) {
          set(get(links$).imageEvent$, {
            type: "image-failed",
            owner: image.owner,
            targetId: image.targetId,
            error: image.error,
          });
        }
        selected.frameLease.retire();
        set(selected.input.revoke$);
        set(selected.stream.suspend$);
        set(selected.geometry.cancelPresentation$);
        detachBrowser(
          set(
            receipts.finishRetirement$,
            selected,
            fence,
            reason,
            selected.attached.client.signal,
          ),
          Reason.DomCallback,
          "browser original session retirement",
        );
      }
      set(resetSelection$);
      if (!preserveCreation) {
        set(resetCreate$);
        set(creationOwner$, null);
      }
      set(selection.clear$);
      set(captureStartedState$, null);
      set(get(links$).cancelCapture$);
      const display = get(get(links$).displayGraph$);
      if (display) {
        set(display.setTarget$, null);
        set(display.setSuspended$, false);
      }
      if (retainFrame) {
        sink.invalidate();
      } else {
        sink.reset();
        set(context.frameCleared$);
      }
      set(model.transition$, { type: "stopped", retainFrame });
      set(nativeHost.synchronize$);
      set(wake$);
    },
  );
  return { ...receipts, retireCurrent$ };
}

/** Resource owners publish failures; readiness readers never initiate recovery. */
function createReadinessWait(
  context: ControllerContext<
    "available$" | "readinessFailure$" | "selectedOwner$" | "waitEvent$"
  >,
  links$: ControllerDependencies<"selectedSession$">,
): ControllerLinks["waitReady$"] {
  const { selectedOwner$, readinessFailure$, available$, waitEvent$ } = context;
  return command(
    async (
      { get, set },
      owner: SelectionOwner,
      signal: AbortSignal,
    ): Promise<void> => {
      while (true) {
        signal.throwIfAborted();
        if (!get(available$) || get(selectedOwner$) !== owner) {
          throw cancelled();
        }
        const selected = get(get(links$).selectedSession$);
        if (selected?.attached.owner === owner) {
          const failure = get(selected.failure$);
          if (failure) {
            throw failure;
          }
          if (get(selected.readiness.usable$)) {
            return;
          }
        }
        const failure = get(readinessFailure$);
        if (failure) {
          throw failure;
        }
        await set(waitEvent$, signal);
      }
    },
  );
}

function createReadinessGraph(
  context: ControllerContext<
    | "available$"
    | "bootstrapping$"
    | "crashed$"
    | "disposedState$"
    | "model"
    | "nativeHost"
    | "readinessFailure$"
    | "selectedOwner$"
    | "waitEvent$"
    | "wake$"
  >,
  links$: ControllerDependencies<
    | "canCreate$"
    | "displayGraph$"
    | "imageEvent$"
    | "refreshFavicon$"
    | "selectedSession$"
  >,
): Pick<
  ControllerLinks,
  "sessionChanged$" | "waitReady$" | "waitForReady$" | "waitSelection$"
> {
  const { model, wake$, nativeHost } = context;
  const sessionChanged$ = command(({ get, set }, owner: SelectionOwner) => {
    const selected = get(get(links$).selectedSession$);
    if (
      !selected ||
      selected.attached.owner !== owner ||
      !get(selected.alive$)
    ) {
      return;
    }
    if (get(selected.readiness.usable$)) {
      const image = get(model.imageRecovery$);
      if (image) {
        set(get(links$).imageEvent$, {
          type: "image-painted",
          owner: image.owner,
        });
      } else if (get(model.snapshot$).status === "connecting") {
        const display = get(get(links$).displayGraph$);
        if (display) {
          set(display.setSuspended$, false);
        }
        set(model.transition$, { type: "streaming" });
      }
    }
    // Native focus sees the completed image-recovery transition, not its prior phase.
    set(nativeHost.synchronize$);
    set(wake$);
    set(model.readinessChanged$);
    if (!get(selected.readiness.usable$)) {
      return;
    }
    detachBrowser(
      set(
        get(links$).refreshFavicon$,
        selected,
        selected.attached.client.signal,
      ),
      Reason.DomCallback,
      "browser favicon observation",
    );
  });
  const waitReady$ = createReadinessWait(context, links$);
  // Request observers need usable content, not a completed/no-op restoration.
  const waitForReady$ = command(async ({ get, set }, signal: AbortSignal) => {
    while (true) {
      signal.throwIfAborted();
      const failure = get(context.readinessFailure$);
      if (get(context.disposedState$)) {
        throw failure ?? cancelled();
      }
      if (failure) {
        throw failure;
      }
      if (get(context.crashed$)) {
        throw new CdpFault(
          "target-crashed",
          i18n.t(($) => {
            return $.browserViewer.unavailable;
          }),
        );
      }
      if (!get(context.bootstrapping$) && get(context.available$)) {
        const owner = get(context.selectedOwner$);
        if (owner) {
          await set(waitReady$, owner, signal);
          return;
        }
        // Empty inventory is usable only after authoritative discovery proof.
        if (get(get(links$).canCreate$)) {
          return;
        }
      }
      await set(context.waitEvent$, signal);
    }
  });
  const waitSelection$: ControllerLinks["waitSelection$"] = command(
    async (
      { get, set },
      owner: SelectionOwner,
      signal: AbortSignal,
    ): Promise<SelectionOutcome> => {
      while (true) {
        signal.throwIfAborted();
        const result = get(owner.completion$);
        if (result?.status === "fulfilled") {
          return result.value;
        }
        if (result?.status === "rejected") {
          throw result.reason;
        }
        await set(context.waitEvent$, signal);
      }
    },
  );
  return { sessionChanged$, waitReady$, waitForReady$, waitSelection$ };
}

function detachLateAttachment(source: CdpClient, value: unknown) {
  if (isRecord(value) && typeof value.sessionId === "string") {
    source.notify("Target.detachFromTarget", { sessionId: value.sessionId });
  }
}

function attachmentSessionId(value: unknown, message: string): string {
  if (
    !isRecord(value) ||
    typeof value.sessionId !== "string" ||
    !value.sessionId
  ) {
    throw new CdpFault("protocol", message);
  }
  return value.sessionId;
}

/** Both domains are required. A refused domain revokes the sibling request
 * before a silent peer can replace the original rejection with its timeout. */
function createDomainAdmission() {
  const resetDomains$ = resetSignal();
  return command(
    async (
      { set },
      client: CdpClient,
      sessionId: string,
      signal: AbortSignal,
    ) => {
      const domains = set(resetDomains$, signal);
      const enable = async (
        method: "Inspector.enable" | "Page.enable",
      ): Promise<CdpFault | undefined> => {
        const reply = await client.exchange(
          method,
          undefined,
          sessionId,
          undefined,
          domains,
        );
        signal.throwIfAborted();
        if (reply instanceof CdpFault) {
          set(resetDomains$);
          return reply;
        }
        return undefined;
      };
      const results = await Promise.allSettled([
        enable("Inspector.enable"),
        enable("Page.enable"),
      ]);
      signal.throwIfAborted();
      let refusal: CdpFault | undefined;
      for (const result of results) {
        if (result.status === "fulfilled") {
          refusal ??= result.value;
        } else if (!domains.aborted || result.reason !== domains.reason) {
          throw result.reason;
        }
      }
      if (!refusal) {
        domains.throwIfAborted();
      }
      return refusal;
    },
  );
}

/** No attachment may proceed on an inconclusive membership check. */
function membershipRefusal(member: boolean | CdpFault) {
  if (member instanceof CdpFault) {
    return member;
  }
  if (!member) {
    return new CdpFault("scope", "This target is outside the selected window.");
  }
  return undefined;
}

function createAttachmentAdmission(
  context: ControllerContext<
    | "available$"
    | "clientState$"
    | "directory$"
    | "selectedOwner$"
    | "waitEvent$"
  >,
  links$: ControllerDependencies<"discovery$" | "waitRetirement$">,
) {
  const { selectedOwner$, available$, waitEvent$, clientState$, directory$ } =
    context;
  const assertCurrent$ = command(
    ({ get }, owner: SelectionOwner, signal: AbortSignal) => {
      signal.throwIfAborted();
      if (!get(available$) || get(selectedOwner$) !== owner) {
        throw cancelled();
      }
    },
  );
  const waitForAdmission$ = command(
    async ({ get, set }, owner: SelectionOwner, signal: AbortSignal) => {
      const discovery = get(get(links$).discovery$)!;
      // Admission for the previous selection cannot start this target's capture.
      while (get(discovery.selectedTargetId$) !== owner.targetId) {
        set(assertCurrent$, owner, signal);
        await set(waitEvent$, signal);
      }
      set(assertCurrent$, owner, signal);
    },
  );
  const activate$ = command(
    async ({ get, set }, owner: SelectionOwner, signal: AbortSignal) => {
      const client = get(clientState$)!;
      const directory = get(directory$)!;
      await set(waitForAdmission$, owner, signal);
      const retired = await set(
        get(links$).waitRetirement$,
        owner.targetId,
        signal,
      );
      set(assertCurrent$, owner, signal);
      if (retired) {
        return retired;
      }
      const before = membershipRefusal(
        await set(directory.contains$, owner.targetId, signal),
      );
      signal.throwIfAborted();
      set(assertCurrent$, owner, signal);
      if (before) {
        return before;
      }
      const reply = await client.exchange(
        "Target.activateTarget",
        { targetId: owner.targetId },
        undefined,
        undefined,
        signal,
      );
      set(assertCurrent$, owner, signal);
      if (reply instanceof CdpFault) {
        return reply;
      }
      const after = await set(directory.contains$, owner.targetId, signal);
      signal.throwIfAborted();
      set(assertCurrent$, owner, signal);
      return membershipRefusal(after);
    },
  );
  return { assertCurrent$, activate$, waitForAdmission$ };
}

function createAttachmentInitialization(
  context: ControllerContext<"wake$">,
  links$: ControllerDependencies<"displayGraph$" | "selectedSession$">,
  assertCurrent$: Command<void, [SelectionOwner, AbortSignal]>,
) {
  const { wake$ } = context;
  const initialize$ = command(
    async (
      { get, set },
      attached: AttachedSelection,
      signal: AbortSignal,
    ): Promise<void | CdpFault> => {
      const { owner, client, frames, sessionId } = attached;
      const selected = get(get(links$).selectedSession$)!;
      const presentation = set(selected.presentation.scope$, frames.signal);
      const [inputResult, captureResult] = await Promise.allSettled([
        set(selected.input.start$, client.signal),
        set(selected.stream.start$, presentation),
      ]);
      signal.throwIfAborted();
      set(assertCurrent$, owner, signal);
      if (inputResult.status === "rejected") {
        if (inputResult.reason instanceof CdpFault) {
          return inputResult.reason;
        }
        throw inputResult.reason;
      }
      set(selected.readiness.transition$, "input-initialized");
      // A bad first frame records its fault before retiring its own presentation.
      // Only that presentation's cancellation can refer to the recorded fault.
      frames.signal.throwIfAborted();
      const failure = get(selected.failure$);
      if (
        failure instanceof CdpFault &&
        presentation.aborted &&
        (captureResult.status === "fulfilled" ||
          captureResult.reason === presentation.reason)
      ) {
        return failure;
      }
      if (captureResult.status === "rejected") {
        if (captureResult.reason instanceof CdpFault) {
          return captureResult.reason;
        }
        throw captureResult.reason;
      }
      presentation.throwIfAborted();
      const display = get(get(links$).displayGraph$);
      if (display) {
        set(display.setTarget$, {
          targetId: owner.targetId,
          sessionId,
          geometry: selected.geometry,
          current: selected.frameLease.current,
        });
      }
      set(wake$);
    },
  );
  return { initialize$ };
}

type AttachmentContext = ControllerContext<
  | "available$"
  | "clientState$"
  | "directory$"
  | "frameWindow$"
  | "nativeHost"
  | "selectedOwner$"
  | "selection"
  | "settings$"
  | "waitEvent$"
  | "wake$"
>;

async function attachSession(
  client: CdpClient,
  owner: SelectionOwner,
  signal: AbortSignal,
) {
  const reply = await client.exchange(
    "Target.attachToTarget",
    { targetId: owner.targetId, flatten: true },
    undefined,
    {
      late: (value) => {
        detachLateAttachment(client, value);
      },
    },
    signal,
  );
  // Deliver an acknowledged session ID before checking cancellation. The
  // unpublished attachment is responsible for detaching this exact session.
  return reply instanceof CdpFault
    ? reply
    : attachmentSessionId(
        reply,
        "The browser returned an invalid target session.",
      );
}

function createAttachmentGraph(
  context: AttachmentContext,
  links$: ControllerDependencies<
    | "discovery$"
    | "displayGraph$"
    | "ensureFrames$"
    | "selectedSession$"
    | "waitRetirement$"
  >,
  admission: ReturnType<typeof createAttachmentAdmission>,
): Pick<ControllerLinks, "attach$"> {
  const { clientState$, selection, settings$, directory$, nativeHost } =
    context;
  const { assertCurrent$, activate$ } = admission;
  const { initialize$ } = createAttachmentInitialization(
    context,
    links$,
    assertCurrent$,
  );
  const enableDomains$ = createDomainAdmission();
  const attach$ = command(
    async (
      { get, set },
      owner: SelectionOwner,
      signal: AbortSignal,
    ): Promise<void | CdpFault> => {
      const client = get(clientState$)!;
      const frames = await set(get(links$).ensureFrames$, signal);
      set(assertCurrent$, owner, signal);
      const frameWindow = get(context.frameWindow$)!;
      const directory = get(directory$)!;
      const refusal = await set(activate$, owner, signal);
      signal.throwIfAborted();
      if (refusal) {
        return refusal;
      }
      let sessionId: string | null = null;
      let frameSessionId: string | null = null;
      let published = false;
      using _unpublished = {
        [Symbol.dispose]: () => {
          set(selection.release$, owner);
          if (published) {
            return;
          }
          if (frameSessionId && frames !== client) {
            frames.notify("Target.detachFromTarget", {
              sessionId: frameSessionId,
            });
          }
          if (sessionId) {
            client.notify("Target.detachFromTarget", { sessionId });
          }
        },
      };
      const attached = await attachSession(client, owner, signal);
      if (attached instanceof CdpFault) {
        return attached;
      }
      sessionId = attached;
      set(assertCurrent$, owner, signal);
      if (!set(selection.receive$, owner, { client, sessionId })) {
        throw cancelled();
      }
      if (frames === client) {
        frameSessionId = sessionId;
      } else {
        const beforeFrames = membershipRefusal(
          await set(directory.contains$, owner.targetId, signal),
        );
        if (beforeFrames) {
          return beforeFrames;
        }
        signal.throwIfAborted();
        set(assertCurrent$, owner, signal);
        const frameAttached = await attachSession(frames, owner, signal);
        if (frameAttached instanceof CdpFault) {
          return frameAttached;
        }
        frameSessionId = frameAttached;
        set(assertCurrent$, owner, signal);
        if (
          !set(selection.receive$, owner, {
            client: frames,
            sessionId: frameSessionId,
          })
        ) {
          throw cancelled();
        }
      }
      const membership = membershipRefusal(
        await set(directory.contains$, owner.targetId, signal),
      );
      signal.throwIfAborted();
      set(assertCurrent$, owner, signal);
      if (membership) {
        return membership;
      }
      const unavailable = await set(enableDomains$, client, sessionId, signal);
      signal.throwIfAborted();
      set(assertCurrent$, owner, signal);
      if (unavailable) {
        return unavailable;
      }
      const attachment: AttachedSelection = {
        owner,
        client,
        frames,
        maxFramesInFlight$: frameWindow.maxFramesInFlight$,
        sessionId,
        frameSessionId,
        settings: get(settings$),
      };
      if (!set(selection.publish$, attachment)) {
        throw cancelled();
      }
      set(nativeHost.synchronize$);
      published = true;
      return set(initialize$, attachment, signal);
    },
  );
  return { attach$ };
}

function createSelectionRevalidation(
  context: ControllerContext<
    | "available$"
    | "clientState$"
    | "closingTargets$"
    | "directory$"
    | "model"
    | "selectedOwner$"
  >,
  links$: ControllerDependencies<"discovery$" | "retireCurrent$">,
) {
  const {
    model,
    selectedOwner$,
    available$,
    directory$,
    closingTargets$,
    clientState$,
  } = context;
  const revalidateSelection$ = command(
    ({ get, set }, owner: SelectionOwner) => {
      if (
        get(selectedOwner$) !== owner ||
        get(closingTargets$).has(owner.targetId)
      ) {
        return;
      }
      set(get(links$).retireCurrent$, "target-replaced", false, true);
      const discovery = get(get(links$).discovery$);
      if (discovery) {
        detachBrowser(
          set(discovery.refresh$, get(clientState$)!.signal),
          Reason.DomCallback,
          "browser selected target revalidation",
        );
      }
    },
  );
  const confirmLostSelection$ = command(
    async (
      { get, set },
      owner: SelectionOwner,
      signal: AbortSignal,
    ): Promise<boolean> => {
      const directory = get(directory$)!;
      const resolution = await set(directory.resolve$, owner.targetId, signal);
      signal.throwIfAborted();
      if (get(selectedOwner$) !== owner || !get(available$)) {
        return false;
      }
      if (resolution.kind !== "present") {
        return resolution.kind === "absent";
      }
      const member = await set(directory.contains$, owner.targetId, signal);
      signal.throwIfAborted();
      return (
        get(selectedOwner$) === owner && get(available$) && member === false
      );
    },
  );

  const confirmFailedSelection$ = command(
    async (
      { get, set },
      owner: SelectionOwner,
      error: unknown,
      signal: AbortSignal,
    ): Promise<void> => {
      signal.throwIfAborted();
      if (
        get(selectedOwner$) !== owner ||
        !get(available$) ||
        get(model.imageRecovery$) ||
        (error instanceof CdpFault && error.kind === "unsupported-capability")
      ) {
        return;
      }
      // An inconclusive native proof cannot retire a selection or replace its failure.
      const lost = await set(confirmLostSelection$, owner, signal);
      signal.throwIfAborted();
      if (lost) {
        set(revalidateSelection$, owner);
      }
    },
  );
  return { revalidateSelection$, confirmFailedSelection$ };
}

function createSelectionAttempt(
  context: ControllerContext<
    | "clientState$"
    | "disposedState$"
    | "model"
    | "readinessFailure$"
    | "resetSelection$"
    | "selectedOwner$"
    | "wake$"
  >,
  links$: ControllerDependencies<
    "attach$" | "retireCurrent$" | "selectedSession$" | "waitReady$"
  >,
  confirmFailedSelection$: Command<
    Promise<void>,
    [SelectionOwner, unknown, AbortSignal]
  >,
) {
  const {
    model,
    resetSelection$,
    clientState$,
    disposedState$,
    selectedOwner$,
    readinessFailure$,
    wake$,
  } = context;
  return command(
    async (
      { get, set },
      owner: SelectionOwner,
      signal: AbortSignal,
    ): Promise<SelectionOutcome> => {
      const client = get(clientState$)!;
      const operation = set(resetSelection$, client.signal, signal);
      const abort = () => {
        if (get(selectedOwner$) === owner) {
          set(get(links$).retireCurrent$, "target-replaced", false);
        }
      };
      signal.addEventListener("abort", abort, { once: true });
      if (signal.aborted) {
        abort();
      }
      // Retirement is independent of the old attachment's last native reply.
      // A live bootstrap follows the next selection immediately. Aborting the
      // caller or the wire still rejects both this action and its observers.
      const retired = createDeferredPromise<void>(signal);
      const retire = () => {
        if (!retired.settled()) {
          retired.resolve();
        }
      };
      operation.addEventListener("abort", retire, { once: true });
      using _attempt = {
        [Symbol.dispose]: () => {
          signal.removeEventListener("abort", abort);
          operation.removeEventListener("abort", retire);
          if (!retired.settled()) {
            retired.resolve();
          }
          if (!get(owner.completion$)) {
            set(owner.finish$, {
              status: "rejected",
              reason: signal.reason ?? client.signal.reason ?? cancelled(),
            });
            set(wake$);
          }
        },
      };
      const admit = async () => {
        const refusal = await set(get(links$).attach$, owner, operation);
        signal.throwIfAborted();
        operation.throwIfAborted();
        if (refusal) {
          await set(confirmFailedSelection$, owner, refusal, operation);
        } else {
          await set(get(links$).waitReady$, owner, operation);
        }
        signal.throwIfAborted();
        return refusal;
      };
      const refusal = await Promise.race([admit(), retired.promise]);
      signal.throwIfAborted();
      client.signal.throwIfAborted();
      if (operation.aborted || get(selectedOwner$) !== owner) {
        set(owner.finish$, { status: "fulfilled", value: "superseded" });
        set(wake$);
        return "superseded";
      }
      if (!refusal) {
        set(owner.finish$, { status: "fulfilled", value: "completed" });
        set(wake$);
        return "completed";
      }
      set(owner.finish$, { status: "rejected", reason: refusal });
      set(wake$);
      if (!get(disposedState$)) {
        const selected = get(get(links$).selectedSession$);
        if (selected && get(model.imageRecovery$)) {
          set(selected.recordFailure$, refusal);
          set(wake$);
        } else {
          set(readinessFailure$, refusal);
          set(get(links$).retireCurrent$, "target-replaced", false);
          set(model.transition$, {
            type: "failed",
            error: diagnostic(refusal),
          });
        }
      }
      throw refusal;
    },
  );
}

function createSelectionGraph(
  context: ControllerContext<
    | "assertAvailable$"
    | "available$"
    | "chosenOnce$"
    | "clientState$"
    | "closingTargets$"
    | "crashedSelection$"
    | "directory$"
    | "disposedState$"
    | "extensionRevision$"
    | "model"
    | "presentedTarget$"
    | "readinessFailure$"
    | "resetSelection$"
    | "selectedOwner$"
    | "selection"
    | "selectionChanged$"
    | "wake$"
  >,
  links$: ControllerDependencies<
    | "attach$"
    | "canRetryDiscovery$"
    | "discovery$"
    | "retryDiscovery$"
    | "retireCurrent$"
    | "selectedSession$"
    | "waitReady$"
  >,
): Pick<ControllerLinks, "selectTab$" | "select$" | "revalidateSelection$"> {
  const {
    model,
    chosenOnce$,
    selection,
    extensionRevision$,
    readinessFailure$,
    assertAvailable$,
  } = context;
  const { revalidateSelection$, confirmFailedSelection$ } =
    createSelectionRevalidation(context, links$);
  const attempt$ = createSelectionAttempt(
    context,
    links$,
    confirmFailedSelection$,
  );
  const select$: ControllerLinks["select$"] = command(
    async (
      { get, set },
      targetId: string,
      signal: AbortSignal,
    ): Promise<SelectionOutcome> => {
      set(assertAvailable$, signal);
      if (get(get(links$).canRetryDiscovery$)) {
        await set(get(links$).retryDiscovery$, signal);
        set(assertAvailable$, signal);
      }
      const target = get(model.snapshot$).inventory.targets.find((target) => {
        return target.id === targetId;
      });
      if (!target) {
        throw new CdpFault(
          "target-unavailable",
          "The target is no longer available in this scope.",
        );
      }
      const previous = get(get(links$).selectedSession$);
      if (
        previous?.attached.owner.targetId === targetId &&
        get(previous.readiness.usable$) &&
        !get(model.imageRecovery$)
      ) {
        return "completed";
      }
      set(chosenOnce$, true);
      set(extensionRevision$, (value) => {
        return value + 1;
      });
      const preview =
        !target.blank && get(context.presentedTarget$) === targetId;
      set(get(links$).retireCurrent$, "target-replaced", preview);
      set(context.crashedSelection$, null);
      set(readinessFailure$, null);
      set(model.transition$, {
        type: "select",
        targetId,
        paused: false,
        preview,
      });
      const owner = set(selection.begin$, targetId);
      return await set(attempt$, owner, signal);
    },
  );
  const selectTab$: ControllerLinks["selectTab$"] = command(
    async (
      { get, set },
      targetId: string,
      signal: AbortSignal,
    ): Promise<void> => {
      set(assertAvailable$, signal);
      // Remote choices replace a recovery draft; same-target image retry keeps it.
      if (get(model.intent$).targetId !== targetId) {
        set(context.selectionChanged$);
      }
      const outcome = await set(select$, targetId, signal);
      signal.throwIfAborted();
      if (outcome === "superseded") {
        throw cancelled();
      }
    },
  );
  return { select$, selectTab$, revalidateSelection$ };
}

function createFaviconGraph(
  context: ControllerContext<"model">,
  links$: ControllerDependencies<"selectedSession$">,
): Pick<ControllerLinks, "refreshFavicon$"> {
  const { model } = context;
  const faviconPending$ = state<object | null>(null);
  const faviconAvailable$ = state(true);
  const refreshFavicon$ = command(
    async (
      { get, set },
      selected: SelectedSession,
      signal: AbortSignal,
    ): Promise<void> => {
      if (
        signal.aborted ||
        !get(selected.readiness.usable$) ||
        !get(faviconAvailable$) ||
        get(faviconPending$)
      ) {
        return;
      }
      const request = set(selected.favicon.beginRead$);
      if (!request) {
        return;
      }
      set(faviconPending$, request);
      using _request = {
        [Symbol.dispose]: () => {
          if (get(faviconPending$) === request) {
            set(faviconPending$, null);
          }
          const current = get(get(links$).selectedSession$);
          if (current) {
            detachBrowser(
              set(refreshFavicon$, current, current.attached.client.signal),
              Reason.DomCallback,
              "browser successor favicon",
            );
          }
        },
      };
      const icon = await readFavicon(
        selected.attached.client,
        selected.attached.sessionId,
      );
      signal.throwIfAborted();
      if (icon instanceof CdpFault && icon.code === -32_601) {
        set(faviconAvailable$, false);
      }
      const url = icon instanceof CdpFault ? null : icon;
      if (url !== undefined && set(selected.favicon.finishRead$, request)) {
        set(model.setFavicon$, {
          targetId: selected.attached.owner.targetId,
          url,
        });
      }
    },
  );
  return { refreshFavicon$ };
}

function createSessionEvent(
  context: ControllerContext<"model">,
  links$: ControllerDependencies<"refreshFavicon$">,
) {
  const { model } = context;
  return command(({ get, set }, event: CdpEvent, selected: SelectedSession) => {
    set(selected.geometry.event$, event.method);
    set(selected.input.event$, event);
    set(model.reconcileAddress$, selected.navigation.scope);
    const inputError = get(selected.input.error$);
    if (inputError) {
      set(model.update$, { error: diagnostic(inputError) });
    }
    const params = event.params;
    if (
      event.method === "Page.frameStartedNavigating" &&
      typeof params.frameId === "string"
    ) {
      set(selected.stream.navigationStarted$, params.frameId);
    } else if (
      event.method === "Page.frameNavigated" &&
      isRecord(params.frame) &&
      typeof params.frame.id === "string"
    ) {
      set(selected.stream.navigationFinished$, params.frame.id);
      if (!params.frame.parentId) {
        const restored = params.type === "BackForwardCacheRestore";
        set(selected.favicon.navigated$, restored);
        set(model.setFavicon$, {
          targetId: selected.attached.owner.targetId,
          url: null,
        });
        if (restored) {
          detachBrowser(
            set(
              get(links$).refreshFavicon$,
              selected,
              selected.attached.client.signal,
            ),
            Reason.DomCallback,
            "browser restored favicon",
          );
        }
      }
    } else if (
      [
        "Page.frameStoppedLoading",
        "Page.frameDetached",
        "Page.navigatedWithinDocument",
      ].includes(event.method) &&
      typeof params.frameId === "string"
    ) {
      set(selected.stream.navigationFinished$, params.frameId);
    }
    if (
      event.method === "Page.domContentEventFired" &&
      set(selected.favicon.domReady$)
    ) {
      detachBrowser(
        set(
          get(links$).refreshFavicon$,
          selected,
          selected.attached.client.signal,
        ),
        Reason.DomCallback,
        "browser document favicon",
      );
    }
  });
}

function createScreencastEvent(
  context: ControllerContext<"framesState$" | "framePresented$" | "model">,
  links$: ControllerDependencies<"selectedSession$">,
) {
  const { framesState$ } = context;
  return command(({ get, set }, event: CdpEvent, source: CdpClient) => {
    const selected = get(get(links$).selectedSession$);
    const id = event.sessionId;
    const params = event.params;
    if (
      id &&
      source === get(framesState$) &&
      Number.isSafeInteger(params.sessionId)
    ) {
      source.notify(
        "Page.screencastFrameAck",
        { sessionId: params.sessionId as number },
        id,
      );
    }
    if (
      !selected ||
      source !== selected.attached.frames ||
      id !== selected.attached.frameSessionId
    ) {
      return;
    }
    if (
      get(context.model.intent$).paused ||
      !get(selected.presentation.presenting$) ||
      !get(selected.stream.acceptingFrames$) ||
      typeof params.data !== "string"
    ) {
      set(selected.stream.recordDrop$, "not-accepting");
      return;
    }
    const admitted = set(selected.geometry.frame$, params.metadata);
    if (!admitted.accepted) {
      set(selected.stream.recordDrop$, admitted.reason);
      return;
    }
    const { receipt } = admitted;
    set(
      selected.stream.push$,
      params.data,
      (raster: Viewport) => {
        if (!get(selected.admitted$)) {
          return;
        }
        set(selected.geometry.paintFrame$, receipt, raster);
        set(context.framePresented$, selected.attached.owner.targetId);
        set(selected.readiness.transition$, "frame-painted");
      },
      (raster: Viewport) => {
        return (
          get(selected.admitted$) &&
          set(selected.geometry.acceptFrame$, receipt, raster)
        );
      },
    );
  });
}

function createDetachedEvent(
  context: ControllerContext<"closingTargets$" | "selection">,
  links$: ControllerDependencies<"revalidateSelection$">,
) {
  const { closingTargets$, selection } = context;
  return command(
    (
      { get, set },
      event: CdpEvent,
      source: CdpClient,
      selected: SelectedSession | null,
    ) => {
      const owner = get(selection.owner$);
      if (!owner || get(closingTargets$).has(owner.targetId)) {
        return;
      }
      const matches = get(selection.sessions$).some((session) => {
        return (
          session.client === source &&
          session.sessionId === event.params.sessionId
        );
      });
      if (matches) {
        if (selected && source === selected.attached.frames) {
          set(selected.stream.detached$);
        }
        // Received sessions belong to this selection even before input starts.
        set(get(links$).revalidateSelection$, owner);
      }
    },
  );
}

function createRetiredSessionEvents(
  context: ControllerContext<"connected$" | "model" | "retirements$">,
  links$: ControllerDependencies<"discovery$" | "reconcileRetirement$">,
) {
  const { model, retirements$, connected$ } = context;
  return command(
    (
      { get, set },
      event: CdpEvent,
      source: CdpClient,
      selected: SelectedSession | null,
    ) => {
      for (const retirement of get(retirements$).values()) {
        const original = retirement.session;
        if (
          original !== selected &&
          source === original.attached.client &&
          event.sessionId === original.attached.sessionId
        ) {
          set(original.input.event$, event);
        }
        if (
          event.method !== "Target.detachedFromTarget" ||
          source !== original.attached.frames ||
          event.params.sessionId !== original.attached.frameSessionId
        ) {
          continue;
        }
        set(original.stream.detached$);
        const result = set(get(links$).reconcileRetirement$, retirement);
        if (result?.status !== "fulfilled") {
          continue;
        }
        const targetId = original.attached.owner.targetId;
        if (
          selected ||
          !get(connected$) ||
          get(model.selectedTabId$) !== targetId
        ) {
          continue;
        }
        const discovery = get(get(links$).discovery$);
        if (discovery) {
          detachBrowser(
            set(discovery.refresh$, original.attached.client.signal),
            Reason.DomCallback,
            "browser confirmed capture retirement",
          );
        }
      }
    },
  );
}

function createProtocolEventDispatch(
  context: ControllerContext<
    | "clientState$"
    | "closingTargets$"
    | "connected$"
    | "connection"
    | "crashed$"
    | "crashedSelection$"
    | "disposedState$"
    | "framePresented$"
    | "framesState$"
    | "model"
    | "pendingTermination$"
    | "reportedCrash$"
    | "retirements$"
    | "selection"
    | "targetRevision$"
    | "wake$"
  >,
  links$: ControllerDependencies<
    | "discovery$"
    | "reconcileRetirement$"
    | "refreshFavicon$"
    | "retireCurrent$"
    | "revalidateSelection$"
    | "selectedSession$"
  >,
  followActiveTarget$: Command<Promise<void>, [string, AbortSignal]>,
) {
  const { clientState$, disposedState$, targetRevision$, wake$ } = context;
  const retiredEvent$ = createRetiredSessionEvents(context, links$);
  const detachedEvent$ = createDetachedEvent(context, links$);
  const sessionEvent$ = createSessionEvent(context, links$);
  const screencastEvent$ = createScreencastEvent(context, links$);
  const crashedEvent$ = createCrashedEvent(context, links$);
  return command(
    async (
      { get, set },
      event: CdpEvent,
      source: CdpClient,
      signal: AbortSignal,
    ): Promise<void> => {
      const selected = get(get(links$).selectedSession$);
      set(retiredEvent$, event, source, selected);
      if (get(disposedState$)) {
        return;
      }
      set(crashedEvent$, event, source);
      if (
        source === get(clientState$) &&
        selected &&
        event.sessionId === selected.attached.sessionId
      ) {
        set(sessionEvent$, event, selected);
      }
      if (event.method === "Page.screencastFrame") {
        set(screencastEvent$, event, source);
        return;
      }
      if (event.method === "Target.detachedFromTarget") {
        set(detachedEvent$, event, source, selected);
      }
      if (source !== get(clientState$)) {
        return;
      }
      if (
        event.method === "BrowserUse.activeTargetChanged" &&
        event.sessionId === undefined &&
        typeof event.params.targetId === "string"
      ) {
        await set(followActiveTarget$, event.params.targetId, signal);
        return;
      }
      if (
        event.sessionId === undefined &&
        [
          "Target.targetCreated",
          "Target.targetInfoChanged",
          "Target.targetDestroyed",
        ].includes(event.method)
      ) {
        set(targetRevision$, (value) => {
          return value + 1;
        });
        const discovery = get(get(links$).discovery$);
        if (discovery) {
          await set(discovery.event$, event, signal);
        }
        set(wake$);
      }
    },
  );
}

function crashError(crash: CrashObservation): ViewerError {
  return {
    kind: "target-crashed",
    message: i18n.t(($) => {
      return $.browserViewer.unavailable;
    }),
    crash,
  };
}

function createCrashedEvent(
  context: ControllerContext<
    | "clientState$"
    | "connection"
    | "crashed$"
    | "crashedSelection$"
    | "model"
    | "pendingTermination$"
    | "reportedCrash$"
    | "selection"
  >,
  links$: ControllerDependencies<"retireCurrent$" | "selectedSession$">,
) {
  const { model, selection, clientState$, connection, crashedSelection$ } =
    context;
  const { pendingTermination$ } = context;
  const reportTermination$ = command(
    ({ get, set }, termination: Termination | undefined) => {
      const id = get(pendingTermination$);
      if (!termination || !id) {
        return;
      }
      set(pendingTermination$, null);
      recordClientTelemetry(
        startClientTelemetryMeasurement(),
        {
          event_name: "browser.target.termination",
          crash_id: id,
          ...termination,
        },
        "error",
      );
    },
  );
  return command(({ get, set }, event: CdpEvent, source: CdpClient) => {
    if (
      event.method !== "Target.targetCrashed" &&
      event.method !== "Inspector.targetCrashed"
    ) {
      return;
    }
    const client = get(clientState$);
    const sessions = get(selection.sessions$);
    const control = sessions.find((receipt) => {
      return receipt.client === client;
    });
    const owner = get(selection.owner$);
    if (event.method === "Target.targetCrashed") {
      if (event.sessionId !== undefined || source !== client) {
        return;
      }
      // Inspector can arrive first and retire the session before this event.
      const crash = get(context.crashed$);
      if (crash && event.params.targetId === crash.owner.targetId) {
        set(reportTermination$, readTermination(event.params));
      } else if (owner && control && event.params.targetId === owner.targetId) {
        // Target IDs do not identify a session incarnation. Ask the current
        // Inspector to re-announce its own crash state; a healthy successor stays live.
        source.recheckCrash(control.sessionId, readTermination(event.params));
      }
      return;
    }
    if (
      !owner ||
      !sessions.some((receipt) => {
        return (
          receipt.client === source && receipt.sessionId === event.sessionId
        );
      })
    ) {
      return;
    }
    // Either current Inspector can confirm the recheck on the control connection.
    const termination = control?.client.takeTermination(control.sessionId);
    const selected = get(get(links$).selectedSession$);
    const previous = get(context.reportedCrash$);
    const observation: CrashObservation = previous ?? {
      id: crypto.randomUUID(),
      instanceId: connection.instanceId,
      primaryWindowId: connection.windowId,
      established: !!selected && get(selected.readiness.established$),
    };
    // A re-announcement on a different connection cannot supply the original exit.
    set(pendingTermination$, previous ? null : observation.id);
    set(crashedSelection$, {
      owner,
      intent: get(model.intent$).selection,
      observation,
    });
    // Crash is not detach evidence. Original input/capture receipts retain
    // their normal retirement fence, independently of this recovery observation.
    set(get(links$).retireCurrent$, "target-replaced", false, true);
    set(model.transition$, {
      type: "failed",
      error: crashError(observation),
    });
    set(reportTermination$, termination);
  });
}

function createActiveTargetFollowing(
  context: ControllerContext<
    | "available$"
    | "clientState$"
    | "directory$"
    | "extensionRevision$"
    | "model"
    | "targetRevision$"
  >,
  links$: ControllerDependencies<"selectTab$">,
) {
  const {
    model,
    clientState$,
    targetRevision$,
    extensionRevision$,
    available$,
    directory$,
  } = context;
  return command(
    async (
      { get, set },
      targetId: string,
      signal: AbortSignal,
    ): Promise<void> => {
      if (
        !get(available$) ||
        !get(model.snapshot$).inventory.targets.some((target) => {
          return target.id === targetId;
        })
      ) {
        return;
      }
      const request = get(extensionRevision$) + 1;
      set(extensionRevision$, request);
      if (get(model.selectedTabId$) === targetId) {
        return;
      }
      const intent = get(model.intent$);
      const revision = get(targetRevision$);
      const current = () => {
        return (
          get(available$) &&
          get(extensionRevision$) === request &&
          get(model.intent$) === intent &&
          get(targetRevision$) === revision
        );
      };
      const reply: unknown = await get(clientState$)!.request(
        "Target.getTargetInfo",
        { targetId },
        undefined,
        undefined,
        signal,
      );
      if (
        !current() ||
        !isRecord(reply) ||
        !isRecord(reply.targetInfo) ||
        reply.targetInfo.targetId !== targetId ||
        reply.targetInfo.type !== "page" ||
        reply.targetInfo.subtype === "prerender"
      ) {
        return;
      }
      await set(get(directory$)!.assertMember$, targetId, signal);
      signal.throwIfAborted();
      if (current()) {
        await set(get(links$).selectTab$, targetId, signal);
        signal.throwIfAborted();
      }
    },
  );
}

function createFramesDisconnectionHandling(
  context: ControllerContext<
    "framesState$" | "model" | "retirements$" | "selectedOwner$" | "wake$"
  >,
  links$: ControllerDependencies<
    | "imageEvent$"
    | "reconcileRetirement$"
    | "retireCurrent$"
    | "selectedSession$"
  >,
) {
  const { model, framesState$, retirements$, selectedOwner$, wake$ } = context;
  return command(({ get, set }, fault: CdpFault, source: CdpClient) => {
    set(framesState$, null);
    // Closing a CDP socket ends only its own sessions. It cannot acknowledge
    // an input/navigation effect sent on the surviving control connection.
    const selected = get(get(links$).selectedSession$);
    if (selected?.attached.frames === source) {
      set(selected.stream.detached$);
    }
    for (const retirement of get(retirements$).values()) {
      if (retirement.session.attached.frames === source) {
        set(retirement.session.stream.detached$);
        set(get(links$).reconcileRetirement$, retirement);
      }
    }
    const owner = get(selectedOwner$);
    // An already-settling/blocked image retains every original receipt.
    const image = get(model.imageRecovery$);
    if (!owner || (image && get(retirements$).has(owner.targetId))) {
      set(wake$);
      return;
    }
    const recoveryOwner = image?.owner ?? {};
    set(get(links$).imageEvent$, {
      type: "image-failed",
      owner: recoveryOwner,
      targetId: owner.targetId,
      error: diagnostic(
        new CdpFault("frame", fault.message, fault.code, fault.request, {
          cause: fault,
          connection: fault.connection,
        }),
      ),
    });
    set(get(links$).retireCurrent$, "target-replaced", true, true);
    // Admission can lose frames before a selected input/capture graph exists.
    if (!selected) {
      set(get(links$).imageEvent$, {
        type: "image-settled",
        owner: recoveryOwner,
        ready: true,
      });
    }
  });
}

function claimDisconnectionReport(fault: CdpFault): void {
  claimBrowserFailure(fault);
  if (fault.cause instanceof BrowserBridgeError) {
    claimBrowserFailure(fault.cause);
  }
}

function createDisconnectionHandling(
  context: ControllerContext<
    | "clientState$"
    | "closingState$"
    | "connectedState$"
    | "disconnectingState$"
    | "disposedState$"
    | "framesState$"
    | "model"
    | "readinessFailure$"
    | "retirements$"
    | "selectedOwner$"
    | "wake$"
  >,
  links$: ControllerDependencies<
    | "beginClosing$"
    | "discovery$"
    | "displayGraph$"
    | "imageEvent$"
    | "reconcileRetirement$"
    | "retireCurrent$"
    | "selectedSession$"
  >,
): ControllerLinks["disconnected$"] {
  const {
    model,
    clientState$,
    framesState$,
    connectedState$,
    disposedState$,
    closingState$,
    disconnectingState$,
    readinessFailure$,
    wake$,
  } = context;
  const framesDisconnected$ = createFramesDisconnectionHandling(
    context,
    links$,
  );
  return command(({ get, set }, fault: CdpFault, source: CdpClient) => {
    if (get(disposedState$) || get(closingState$) || get(disconnectingState$)) {
      return;
    }
    if (source !== get(clientState$) && source !== get(framesState$)) {
      return;
    }
    const established = get(connectedState$);
    // Recovery owns the final report, including rejected in-flight effects.
    claimDisconnectionReport(fault);
    if (source !== get(clientState$) && established) {
      set(framesDisconnected$, fault, source);
      return;
    }
    set(disconnectingState$, true);
    set(connectedState$, false);
    set(readinessFailure$, fault);
    set(
      get(links$).retireCurrent$,
      "disconnected",
      !!diagnostic(fault).transient,
    );
    const display = get(get(links$).displayGraph$);
    if (display) {
      set(display.close$);
    }
    const discovery = get(get(links$).discovery$);
    if (discovery) {
      set(discovery.close$);
    }
    set(model.transition$, {
      type: "disconnected",
      established,
      error: diagnostic(fault),
    });
    set(wake$);
    // A dead control cannot drain. Other losses retain control long enough to write releases.
    if (
      source === get(clientState$) &&
      fault.kind !== "extension" &&
      fault.kind !== "scope"
    ) {
      get(framesState$)?.close(fault);
    }
    set(get(links$).beginClosing$);
  });
}

function createEventsGraph(
  context: ControllerContext<
    | "available$"
    | "clientState$"
    | "closingState$"
    | "closingTargets$"
    | "connected$"
    | "connectedState$"
    | "connection"
    | "crashed$"
    | "crashedSelection$"
    | "directory$"
    | "disconnectingState$"
    | "disposedState$"
    | "extensionRevision$"
    | "framePresented$"
    | "framesState$"
    | "model"
    | "pendingTermination$"
    | "readinessFailure$"
    | "reportedCrash$"
    | "retirements$"
    | "selectedOwner$"
    | "selection"
    | "targetRevision$"
    | "wake$"
  >,
  links$: ControllerDependencies<
    | "beginClosing$"
    | "discovery$"
    | "displayGraph$"
    | "imageEvent$"
    | "reconcileRetirement$"
    | "refreshFavicon$"
    | "retireCurrent$"
    | "revalidateSelection$"
    | "selectTab$"
    | "selectedSession$"
  >,
): Pick<ControllerLinks, "event$" | "disconnected$" | "nativeEvent$"> {
  const followActiveTarget$ = createActiveTargetFollowing(context, links$);
  const event$ = createProtocolEventDispatch(
    context,
    links$,
    followActiveTarget$,
  );
  const disconnected$ = createDisconnectionHandling(context, links$);
  const nativeEvent$ = command(({ get, set }, event: NativeEvent) => {
    if (get(context.disposedState$) || get(context.closingState$)) {
      return;
    }
    const client = get(context.clientState$);
    const directory = get(context.directory$);
    if (!client || !directory) {
      return;
    }
    const windowId = context.connection.windowId;
    if (event.kind === "window-removed" && event.windowId === windowId) {
      set(
        disconnected$,
        new CdpFault(
          "scope",
          "The assigned browser window is unavailable.",
          undefined,
          undefined,
          {
            window: {
              source: "native-window-removed",
              instanceId: context.connection.instanceId,
              primaryWindowId: windowId,
            },
          },
        ),
        client,
      );
      return;
    }
    if (!changesMembership(event, windowId)) {
      return;
    }
    set(directory.invalidate$);
    const discovery = get(get(links$).discovery$);
    if (discovery) {
      detachBrowser(
        set(
          event.kind === "tab-created" || event.kind === "tab-removed"
            ? discovery.refreshMembers$
            : discovery.refresh$,
          client.signal,
        ),
        Reason.DomCallback,
        "browser native membership validation",
      );
    }
  });
  return { event$, disconnected$, nativeEvent$ };
}

function createFramesConnectionGraph(
  context: ControllerContext<
    | "assertAvailable$"
    | "clientState$"
    | "connection"
    | "framesState$"
    | "frameWindow$"
  >,
  links$: ControllerDependencies<"disconnected$" | "event$">,
): Pick<
  ControllerLinks,
  "createFrames$" | "ensureFrames$" | "sampleFrameLatency$"
> {
  const { connection, framesState$, clientState$, assertAvailable$ } = context;
  const sampleFrameLatency$ = command(({ get, set }) => {
    const window = get(context.frameWindow$)!;
    detachBrowser(
      set(window.measure$, window.client.signal),
      Reason.Daemon,
      "browser frame latency sampling",
    );
  });
  const createFrames$ = command(({ get, set }): CdpClient => {
    const lifetime = get(clientState$)!.signal;
    const frames = createCdpClient(
      connection.cdpUrl,
      { role: "frames" },
      lifetime,
    );
    set(framesState$, frames);
    frames.onEvent((event) => {
      detachBrowser(
        set(get(links$).event$, event, frames, lifetime),
        Reason.DomCallback,
        "browser video event",
      );
    });
    frames.onDisconnected((fault) => {
      set(get(links$).disconnected$, fault, frames);
    });
    set(sampleFrameLatency$);
    return frames;
  });
  const ensureFrames$ = command(
    async ({ get, set }, signal: AbortSignal): Promise<CdpClient> => {
      set(assertAvailable$, signal);
      const frames = get(framesState$) ?? set(createFrames$);
      // The controller owns the socket across selections.
      await frames.opened;
      signal.throwIfAborted();
      set(assertAvailable$, signal);
      if (get(framesState$) !== frames) {
        throw cancelled();
      }
      return frames;
    },
  );
  return { createFrames$, ensureFrames$, sampleFrameLatency$ };
}

/** Temporary admission loss parks startup; actual failure or owner end rejects. */
function createInitialDiscovery(
  context: ControllerContext<"available$" | "readinessFailure$" | "waitEvent$">,
  links$: ControllerDependencies<"discovery$">,
) {
  return command(
    async ({ get, set }, signal: AbortSignal, lifetime: AbortSignal) => {
      // Discovery publishes failures and readiness; remaining native work belongs
      // to the transport after the first proven batch is admitted.
      detachBrowser(
        set(get(get(links$).discovery$)!.start$, lifetime),
        Reason.Daemon,
        "browser initial target discovery",
      );
      while (true) {
        signal.throwIfAborted();
        const failure = get(context.readinessFailure$);
        if (failure) {
          throw failure;
        }
        const discovery = get(get(links$).discovery$);
        if (get(context.available$) && discovery && get(discovery.admitted$)) {
          return;
        }
        await set(context.waitEvent$, signal);
      }
    },
  );
}

function initialTarget(
  targets: readonly ViewerTarget[],
  preferred: string | null,
) {
  return (
    targets.find((target) => {
      return target.id === preferred;
    }) ?? targets[0]
  );
}

function createConnectionBootstrap(
  context: ControllerContext<
    | "authority$"
    | "available$"
    | "bootstrapping$"
    | "clientState$"
    | "closingState$"
    | "connectedState$"
    | "connection"
    | "displaySize$"
    | "framesState$"
    | "model"
    | "nativeState$"
    | "readinessFailure$"
    | "preferredTargetId"
    | "resetOwner$"
    | "waitEvent$"
  >,
  links$: ControllerDependencies<
    | "createFrames$"
    | "sampleFrameLatency$"
    | "disconnected$"
    | "discovery$"
    | "displayGraph$"
    | "event$"
    | "nativeEvent$"
    | "select$"
  >,
): Command<Promise<SelectionOutcome>, [AbortSignal]> {
  const {
    model,
    connection,
    authority$,
    resetOwner$,
    clientState$,
    nativeState$,
    closingState$,
    framesState$,
    connectedState$,
    bootstrapping$,
    displaySize$,
  } = context;
  const startDiscovery$ = createInitialDiscovery(context, links$);
  return command(async ({ get, set }, signal: AbortSignal) => {
    validateConfiguration(connection.cdpUrl, connection.windowId);
    const transport = get(model.transport$);
    if (transport !== "shared" && transport !== "split") {
      throw new CdpFault("configuration", "The transport mode is invalid.");
    }
    // Keep the wire independent of admission/DOM cancellation until releases are written.
    const lifetime = set(resetOwner$);
    const client = createCdpClient(
      connection.cdpUrl,
      { role: "control" },
      lifetime,
    );
    set(clientState$, client);
    set(framesState$, client);
    client.onEvent((event) => {
      detachBrowser(
        set(get(links$).event$, event, client, lifetime),
        Reason.DomCallback,
        "browser protocol event",
      );
    });
    client.onDisconnected((fault) => {
      set(get(links$).disconnected$, fault, client);
    });
    if (transport === "split") {
      set(get(links$).createFrames$);
    } else {
      set(get(links$).sampleFrameLatency$);
    }
    await Promise.all([client.opened, get(framesState$)!.opened]);
    signal.throwIfAborted();
    const native = await connectNative(
      client,
      connection.extension.runtimeId,
      signal,
    );
    if (get(closingState$) || signal.aborted) {
      await native.close();
      signal.throwIfAborted();
      throw cancelled();
    }
    set(nativeState$, native);
    native.onEvent((event) => {
      set(get(links$).nativeEvent$, event);
    });
    const unavailable = () => {
      set(get(links$).disconnected$, nativeFault(native.signal.reason), client);
    };
    native.signal.addEventListener("abort", unavailable, {
      once: true,
      signal: client.signal,
    });
    if (native.signal.aborted) {
      unavailable();
      throw nativeFault(native.signal.reason);
    }
    await client.request(
      "Target.setDiscoverTargets",
      { discover: true },
      undefined,
      undefined,
      signal,
    );
    set(connectedState$, true);
    const display = get(get(links$).displayGraph$)!;
    set(display.setMode$, get(model.windowSizeSync$));
    set(display.measure$, get(displaySize$));
    set(display.setSuspended$, !get(authority$) || get(model.intent$).paused);
    set(display.start$, client.signal);
    await set(startDiscovery$, signal, client.signal);
    set(bootstrapping$, false);
    const targets = get(model.snapshot$).inventory.targets;
    const first = initialTarget(targets, context.preferredTargetId);
    if (first) {
      return set(get(links$).select$, first.id, signal);
    }
    set(model.transition$, { type: "target-lost", error: null });
    return "completed" as const;
  });
}

function createConnectionGraph(
  context: ControllerContext<
    | "authority$"
    | "available$"
    | "bootstrapping$"
    | "clientState$"
    | "closingState$"
    | "connected$"
    | "connectedState$"
    | "connection"
    | "displaySize$"
    | "disposedState$"
    | "framesState$"
    | "model"
    | "nativeState$"
    | "readinessFailure$"
    | "preferredTargetId"
    | "resetOwner$"
    | "selectedOwner$"
    | "waitEvent$"
    | "wake$"
  >,
  links$: ControllerDependencies<
    | "createFrames$"
    | "sampleFrameLatency$"
    | "disconnected$"
    | "discovery$"
    | "displayGraph$"
    | "dispose$"
    | "event$"
    | "nativeEvent$"
    | "reconcileSelection$"
    | "select$"
    | "waitReady$"
  >,
): Pick<ControllerLinks, "start$"> {
  const {
    disposedState$,
    bootstrapping$,
    selectedOwner$,
    readinessFailure$,
    connected$,
    wake$,
  } = context;
  const startedState$ = state(false);
  const bootstrap$ = createConnectionBootstrap(context, links$);
  const start$ = command(
    async ({ get, set }, signal: AbortSignal): Promise<void> => {
      signal.throwIfAborted();
      if (get(startedState$)) {
        const owner = get(selectedOwner$);
        if (owner) {
          await set(get(links$).waitReady$, owner, signal);
        } else if (!get(connected$)) {
          throw get(readinessFailure$) ?? cancelled();
        }
        return;
      }
      set(startedState$, true);
      signal.addEventListener(
        "abort",
        () => {
          set(get(links$).dispose$);
        },
        { once: true },
      );
      let started = false;
      using _bootstrap = {
        [Symbol.dispose]: () => {
          set(bootstrapping$, false);
          set(wake$);
          if (!started) {
            set(get(links$).dispose$);
          }
        },
      };
      const establish = async () => {
        let selection = await set(bootstrap$, signal);
        signal.throwIfAborted();
        while (
          selection === "superseded" &&
          !get(disposedState$) &&
          get(connected$)
        ) {
          // A replacement selection can already own the opening connection.
          selection = await set(get(links$).reconcileSelection$, signal);
          signal.throwIfAborted();
        }
        if (selection === "superseded") {
          throw get(readinessFailure$) ?? cancelled();
        }
      };
      await establish();
      signal.throwIfAborted();
      started = true;
    },
  );
  return { start$ };
}

interface CreatedTabPublication {
  readonly client: CdpClient;
  readonly intent: ViewerIntent;
  readonly creation: object;
}

function createTabPublication(
  context: ControllerContext<
    "assertAvailable$" | "creationOwner$" | "model" | "targetRevision$"
  >,
  links$: ControllerDependencies<
    "discovery$" | "discoveryChanged$" | "selectTab$"
  >,
) {
  const { model, creationOwner$, targetRevision$, assertAvailable$ } = context;
  const assertCurrent$ = command(
    ({ get, set }, publication: CreatedTabPublication, signal: AbortSignal) => {
      set(assertAvailable$, signal);
      if (
        get(creationOwner$) !== publication.creation ||
        get(model.intent$).selection !== publication.intent.selection
      ) {
        throw cancelled();
      }
    },
  );
  return command(
    async (
      { get, set },
      createdId: string,
      publication: CreatedTabPublication,
      signal: AbortSignal,
    ): Promise<string> => {
      const { client, creation } = publication;
      set(assertCurrent$, publication, signal);
      const discovery = get(get(links$).discovery$)!;
      const observation = set(discovery.beginCreation$, createdId);
      const reply = await client.exchange(
        "Target.getTargetInfo",
        { targetId: createdId },
        undefined,
        undefined,
        signal,
      );
      set(assertCurrent$, publication, signal);
      if (reply instanceof CdpFault) {
        throw new CreatedTabFault(createdId, reply);
      }
      const created = pageTarget(reply.targetInfo);
      if (
        !created ||
        created.id !== createdId ||
        reply.targetInfo.url !== "about:blank"
      ) {
        throw new CreatedTabFault(
          createdId,
          new CdpFault(
            "tab",
            "The new tab is no longer available in this scope.",
          ),
        );
      }
      set(discovery.created$, created, observation, client.signal);
      await set(discovery.refresh$, client.signal);
      signal.throwIfAborted();
      set(assertCurrent$, publication, signal);
      let member = set(discovery.creationMembership$, observation);
      if (member === null) {
        // Only an inconclusive background lookup warrants a second read.
        await set(discovery.refreshTarget$, createdId, client.signal);
        signal.throwIfAborted();
        set(assertCurrent$, publication, signal);
        member = set(discovery.creationMembership$, observation);
      }
      set(creationOwner$, null);
      if (member !== true) {
        // Discovery deferred restoring the previous page while creation was pending.
        set(get(links$).discoveryChanged$, client.signal);
        if (member === "retired") {
          throw cancelled();
        }
        if (member === null) {
          throw new CreatedTabFault(
            createdId,
            new CdpFault(
              "scope",
              "Window membership could not be verified for the new tab.",
            ),
          );
        }
        throw new CreatedTabFault(
          createdId,
          new CdpFault(
            "target-unavailable",
            "The new tab is no longer available in this scope.",
          ),
        );
      }
      set(targetRevision$, (value) => {
        return value + 1;
      });
      set(model.adoptAddressCreation$, creation, createdId);
      await set(get(links$).selectTab$, createdId, signal);
      return createdId;
    },
  );
}

function createCreationResumption(
  context: ControllerContext<
    "available$" | "clientState$" | "creationOwner$" | "model"
  >,
  links$: ControllerDependencies<"discovery$" | "restoreSelection$">,
) {
  const { model, creationOwner$, clientState$, available$ } = context;
  return command(
    async (
      { get, set },
      creation: object,
      intent: ViewerIntent,
      signal: AbortSignal,
    ): Promise<void> => {
      signal.throwIfAborted();
      if (
        get(creationOwner$) !== creation ||
        get(model.intent$).selection !== intent.selection ||
        !get(available$)
      ) {
        return;
      }
      const discovery = get(get(links$).discovery$);
      const client = get(clientState$);
      if (!discovery || !client) {
        return;
      }
      // The validation itself stays on the original wire; this observer may cancel.
      await set(discovery.refresh$, client.signal);
      signal.throwIfAborted();
      if (
        get(creationOwner$) !== creation ||
        get(model.intent$).selection !== intent.selection ||
        !get(available$)
      ) {
        return;
      }
      set(creationOwner$, null);
      await set(get(links$).restoreSelection$, signal);
    },
  );
}

function createTabCreationGraph(
  context: ControllerContext<
    | "assertAvailable$"
    | "available$"
    | "clientState$"
    | "creationOwner$"
    | "model"
    | "resetCreate$"
    | "tabOpening"
    | "targetRevision$"
  >,
  links$: ControllerDependencies<
    | "canCreate$"
    | "discovery$"
    | "discoveryChanged$"
    | "restoreSelection$"
    | "selectTab$"
  >,
) {
  const {
    model,
    resetCreate$,
    clientState$,
    creationOwner$,
    assertAvailable$,
    tabOpening,
  } = context;
  const publish$ = createTabPublication(context, links$);
  const resume$ = createCreationResumption(context, links$);
  const creatingTab$ = computed((get) => {
    return get(creationOwner$) !== null;
  });
  const createTab$ = command(
    async ({ get, set }, signal: AbortSignal): Promise<string> => {
      set(assertAvailable$, signal);
      if (!get(get(links$).canCreate$)) {
        throw cancelled();
      }
      const intent = get(model.intent$);
      const client = get(clientState$)!;
      const operation = set(resetCreate$, client.signal, signal);
      const creation = {};
      set(creationOwner$, creation);
      set(model.beginAddressCreation$, creation);
      using _creation = {
        [Symbol.dispose]: () => {
          set(model.cancelAddressCreation$, creation);
          if (get(creationOwner$) === creation) {
            set(creationOwner$, null);
          }
        },
      };
      let opened = false;
      await using _nativeOpen = {
        async [Symbol.asyncDispose]() {
          if (!opened && !signal.aborted) {
            // Failed opens can leave the original selection awaiting restoration.
            await set(resume$, creation, intent, signal);
          }
        },
      };
      const createdId = await set(tabOpening.open$, operation);
      if (signal.aborted) {
        throw new CreatedTabFault(createdId, signal.reason);
      }
      opened = true;
      const published = await set(
        publish$,
        createdId,
        { client, intent, creation },
        signal,
      );
      if (signal.aborted) {
        throw new CreatedTabFault(createdId, signal.reason);
      }
      return published;
    },
  );
  return { createTab$, creatingTab$ };
}

type TabClosingContext = ControllerContext<
  | "assertAvailable$"
  | "clientState$"
  | "closingTargets$"
  | "connection"
  | "directory$"
  | "model"
  | "tabOpening"
  | "targetRevision$"
>;

function createTabClosingGraph(
  context: TabClosingContext,
  links$: ControllerDependencies<
    | "canRetryDiscovery$"
    | "discovery$"
    | "discoveryChanged$"
    | "retryDiscovery$"
  >,
) {
  const {
    model,
    clientState$,
    targetRevision$,
    closingTargets$,
    assertAvailable$,
    directory$,
    tabOpening,
  } = context;
  const closeTab$ = command(
    async (
      { get, set },
      targetId: string,
      signal: AbortSignal,
    ): Promise<void> => {
      set(assertAvailable$, signal);
      // Input can be ready before the inventory is complete. Revalidate a failed
      // read or join the current scan before counting survivors for a close.
      if (get(get(links$).canRetryDiscovery$)) {
        await set(get(links$).retryDiscovery$, signal);
      }
      const snapshot = await set(
        get(get(links$).discovery$)!.readComplete$,
        signal,
      );
      set(assertAvailable$, signal);
      const index = snapshot.inventory.targets.findIndex((target) => {
        return target.id === targetId;
      });
      if (index === -1) {
        throw new CdpFault(
          "target-unavailable",
          "The tab is no longer available in this scope.",
        );
      }
      const client = get(clientState$)!;
      const directory = get(directory$)!;
      const discovery = get(get(links$).discovery$)!;
      const preceding = new Set(
        snapshot.inventory.targets.slice(0, index).map((target) => {
          return target.id;
        }),
      );
      set(
        closingTargets$,
        new Map(get(closingTargets$)).set(targetId, preceding),
      );
      using _closing = {
        [Symbol.dispose]: () => {
          set(get(links$).discoveryChanged$, client.signal);
          const closing = new Map(get(closingTargets$));
          closing.delete(targetId);
          set(closingTargets$, closing);
        },
      };
      // Reserve the replacement before awaiting: other pending closes cannot
      // keep the assigned native window alive once their requests complete.
      const preserveWindow = snapshot.inventory.targets.every((target) => {
        return (
          get(closingTargets$).has(target.id) ||
          !set(tabOpening.canKeepWindow$, target.id)
        );
      });
      await set(directory.assertMember$, targetId, signal);
      if (preserveWindow) {
        await set(tabOpening.open$, signal);
        await set(discovery.refresh$, signal);
        await set(directory.assertMember$, targetId, signal);
      }
      signal.throwIfAborted();
      set(assertAvailable$, signal);
      const receipt = await client.request(
        "Target.closeTarget",
        { targetId },
        undefined,
        undefined,
        signal,
      );
      if (!receipt.success) {
        throw new CdpFault("tab", "The browser did not close the tab.");
      }
      // Like targetDestroyed, a confirmed close updates discovery even while paused.
      set(targetRevision$, (value) => {
        return value + 1;
      });
      set(discovery.removed$, targetId, client.signal);
      set(assertAvailable$, signal);
      if (
        get(model.snapshot$).inventory.targets.some((target) => {
          return target.id === targetId;
        })
      ) {
        throw new CdpFault(
          "tab",
          "The closed tab inventory could not be confirmed.",
        );
      }
    },
  );
  return { closeTab$ };
}

type NavigationContext = ControllerContext<
  | "assertAvailable$"
  | "available$"
  | "clientState$"
  | "connected$"
  | "crashed$"
  | "crashedSelection$"
  | "directory$"
  | "model"
  | "pendingTermination$"
  | "resetReloadReceipt$"
  | "resetSelection$"
  | "selectionChanged$"
>;

function createReloadRequest(
  context: NavigationContext,
  links$: ControllerDependencies<"waitRetirement$">,
) {
  const {
    crashed$,
    clientState$,
    directory$,
    assertAvailable$,
    resetSelection$,
  } = context;
  const { crashReload } = context.model;
  return command(
    async (
      { get, set },
      crash: PageCrash,
      receipt: AbortSignal,
    ): Promise<void> => {
      // Preparation can be cancelled until Page.reload is sent.
      const signal = set(resetSelection$, receipt);
      const targetId = crash.owner.targetId;
      const attempt = set(crashReload.begin$, crash.observation.id, targetId);
      let waiting: AbortSignal | null = signal;
      using _outcome = {
        [Symbol.dispose]: () => {
          if (waiting) {
            set(
              crashReload.finish$,
              attempt,
              waiting.aborted ? "aborted" : "error",
            );
          }
        },
      };
      const client = get(clientState$)!;
      const directory = get(directory$)!;
      const current = () => {
        signal.throwIfAborted();
        if (get(crashed$) !== crash) {
          throw cancelled();
        }
        set(assertAvailable$, signal);
      };
      // Never use a crash or a reload to erase unconfirmed original input effects.
      const refusal = await set(get(links$).waitRetirement$, targetId, signal);
      signal.throwIfAborted();
      if (refusal) {
        throw new NavigationFault(crash, refusal);
      }
      current();
      const confirmWindow = async () => {
        const member = await set(
          directory.contains$,
          { targetId, onChange: "recheck" },
          signal,
        );
        current();
        const fault = membershipRefusal(member);
        if (fault) {
          throw new NavigationFault(crash, fault);
        }
      };
      await confirmWindow();
      current();
      const attached = await client.exchange(
        "Target.attachToTarget",
        { targetId, flatten: true },
        undefined,
        {
          late: (value) => {
            detachLateAttachment(client, value);
          },
        },
        signal,
      );
      if (attached instanceof CdpFault) {
        current();
        throw new NavigationFault(crash, attached);
      }
      const sessionId = attachmentSessionId(
        attached,
        "The browser returned an invalid recovery session.",
      );
      using _attachment = {
        [Symbol.dispose]: () => {
          client.notify("Target.detachFromTarget", { sessionId });
        },
      };
      current();
      await confirmWindow();
      current();
      // This is the user's explicit Reload, issued once. Reattachment alone
      // cannot revive a retained crashed renderer, and must not replay navigation.
      waiting = receipt;
      // Once sent, a Target notification can already belong to the new renderer.
      set(context.pendingTermination$, null);
      const result = await client.exchange(
        "Page.reload",
        undefined,
        sessionId,
        undefined,
        receipt,
      );
      receipt.throwIfAborted();
      if (result instanceof CdpFault) {
        throw new NavigationFault(crash, result);
      }
      // The viewer now owns the outcome, including any deferred reattachment.
      waiting = null;
    },
  );
}

function createCrashedPageReload(
  context: NavigationContext,
  links$: ControllerDependencies<"selectTab$" | "waitRetirement$">,
) {
  const { assertAvailable$, crashed$, clientState$ } = context;
  const reload$ = createReloadRequest(context, links$);
  return command(
    async ({ get, set }, signal: AbortSignal): Promise<NavigationReceipt> => {
      set(assertAvailable$, signal);
      const crash = get(crashed$);
      if (!crash) {
        throw cancelled();
      }
      const receipt = set(
        context.resetReloadReceipt$,
        get(clientState$)!.signal,
        signal,
      );
      await set(reload$, crash, receipt);
      signal.throwIfAborted();
      receipt.throwIfAborted();
      if (!get(context.connected$) || get(crashed$) !== crash) {
        throw cancelled();
      }
      // Consume the acknowledgement once. If admission is suspended, the usual
      // resume or authority refresh will reattach without replaying Page.reload.
      set(context.selectionChanged$);
      set(context.crashedSelection$, null);
      if (get(context.available$)) {
        await set(get(links$).selectTab$, crash.owner.targetId, signal);
      }
      return { kind: "ack" };
    },
  );
}

function createNavigationGraph(
  context: NavigationContext,
  links$: ControllerDependencies<
    "input$" | "selectTab$" | "selectedSession$" | "waitRetirement$"
  >,
): Pick<
  ControllerLinks,
  "navigate$" | "navigation$" | "history$" | "navigationScope$"
> {
  const { assertAvailable$ } = context;
  const reloadCrashed$ = createCrashedPageReload(context, links$);
  const navigation$ = computed((get) => {
    const selected = get(get(links$).selectedSession$);
    return selected && get(selected.admitted$)
      ? get(selected.navigation.navigation$)
      : null;
  });
  const history$ = computed(async (get): Promise<ViewerHistory | null> => {
    const selected = get(get(links$).selectedSession$);
    return get(context.available$) && selected && get(selected.admitted$)
      ? await get(selected.navigation.history$)
      : null;
  });
  const navigationScope$ = computed((get) => {
    const crash = get(context.crashed$);
    if (crash) {
      return crash;
    }
    const selected = get(get(links$).selectedSession$);
    return selected && get(selected.admitted$)
      ? selected.navigation.scope
      : null;
  });
  const navigate$ = command(
    async (
      { get, set },
      navigation: NavigationAction,
      signal: AbortSignal,
    ): Promise<NavigationReceipt> => {
      set(assertAvailable$, signal);
      if (navigation === "reload" && get(context.crashed$)) {
        return await set(reloadCrashed$, signal);
      }
      const input = get(get(links$).input$);
      if (!input) {
        throw new NavigationFault(
          get(navigationScope$),
          new CdpFault("input", "Remote input is unavailable."),
        );
      }
      return await set(input.navigate$, navigation, signal);
    },
  );
  return { navigate$, navigation$, history$, navigationScope$ };
}

function createImageRetryStart(
  { model }: ControllerContext<"model">,
  links$: ControllerDependencies<"selectedSession$" | "imageEvent$">,
) {
  return computed((get) => {
    const selected = get(get(links$).selectedSession$);
    const image = get(model.imageRecovery$);
    if (!selected || !image) {
      return null;
    }
    return {
      selected,
      owner: image.owner,
      starting$: command(({ get, set }) => {
        set(get(links$).imageEvent$, {
          type: "image-starting",
          owner: image.owner,
        });
      }),
    };
  });
}

function createImageRetryGraph(
  context: ControllerContext<
    "assertAvailable$" | "framesState$" | "model" | "selectedOwner$"
  >,
  links$: ControllerDependencies<
    | "imageEvent$"
    | "retireCurrent$"
    | "select$"
    | "selectedSession$"
    | "waitRetirement$"
  >,
): Pick<ControllerLinks, "retryImage$"> {
  const { model, selectedOwner$, framesState$, assertAvailable$ } = context;
  const retryStartingGraph$ = createImageRetryStart(context, links$);
  const retryImage$ = command(
    async ({ get, set }, signal: AbortSignal): Promise<void> => {
      set(assertAvailable$, signal);
      const image = get(model.imageRecovery$);
      if (!image || (image.phase !== "ready" && image.phase !== "settling")) {
        throw new CdpFault("frame", "The live image is not ready to retry.");
      }
      const selected = get(get(links$).selectedSession$);
      if (
        !selected ||
        selected.attached.owner.targetId !== image.targetId ||
        selected.attached.frames !== get(framesState$)
      ) {
        const blocked = await set(
          get(links$).waitRetirement$,
          image.targetId,
          signal,
        );
        signal.throwIfAborted();
        if (blocked) {
          set(get(links$).imageEvent$, {
            type: "image-blocked",
            owner: image.owner,
            error: diagnostic(blocked),
          });
          return;
        }
        // A lost replacement wire supersedes this attachment and publishes
        // the next image state. Only the caller owns the recovery lifetime.
        await set(get(links$).select$, image.targetId, signal);
        signal.throwIfAborted();
        return;
      }
      const operation = set(selected.presentation.replace$, signal);
      const abort = () => {
        if (get(selectedOwner$) === selected.attached.owner) {
          // Image cancellation cannot supersede an independent tab creation.
          set(get(links$).retireCurrent$, "target-replaced", false, true);
        }
      };
      signal.addEventListener("abort", abort, { once: true });
      using _abort = {
        [Symbol.dispose]: () => {
          signal.removeEventListener("abort", abort);
        },
      };
      const blocked = await set(
        get(links$).waitRetirement$,
        image.targetId,
        operation,
      );
      signal.throwIfAborted();
      if (blocked) {
        set(get(links$).imageEvent$, {
          type: "image-blocked",
          owner: image.owner,
          error: diagnostic(blocked),
        });
        return;
      }
      set(assertAvailable$, operation);
      const settled = get(model.imageRecovery$);
      if (settled?.owner !== image.owner || settled.phase !== "ready") {
        throw cancelled();
      }
      set(selected.beginImageRetry$);
      set(get(links$).imageEvent$, {
        type: "image-retrying",
        owner: image.owner,
      });
      const retry = get(retryStartingGraph$);
      if (
        !retry ||
        retry.selected !== selected ||
        retry.owner !== image.owner
      ) {
        throw cancelled();
      }
      const refusal = await set(
        selected.presentation.retry$,
        retry.starting$,
        operation,
      );
      signal.throwIfAborted();
      // The stream publishes a refused native start before retiring its
      // presentation. A preparation refusal still belongs to this image.
      if (refusal && get(selected.failure$) === refusal) {
        return;
      }
      operation.throwIfAborted();
      if (refusal) {
        set(get(links$).imageEvent$, {
          type: "image-blocked",
          owner: image.owner,
          error: diagnostic(refusal),
        });
        return;
      }
      if (!get(selected.alive$)) {
        throw cancelled();
      }
      set(get(links$).imageEvent$, {
        type: "image-released",
        owner: image.owner,
      });
      // Recovery progress is owned by image admission and the first-frame
      // observer. A start acknowledgement alone is not proof of readiness.
      signal.throwIfAborted();
    },
  );
  return { retryImage$ };
}

function createDisplaySettingsGraph(
  context: ControllerContext<
    | "assertAvailable$"
    | "captureSize$"
    | "displaySize$"
    | "disposedState$"
    | "model"
  >,
  links$: ControllerDependencies<
    | "cancelCapture$"
    | "configureCapture$"
    | "displayGraph$"
    | "scheduleCapture$"
    | "selectedSession$"
  >,
) {
  const {
    model,
    disposedState$,
    displaySize$,
    captureSize$,
    assertAvailable$,
  } = context;
  const changeCapture$ = command(
    async (
      { get, set },
      options: ViewerCaptureOptions,
      signal: AbortSignal,
    ): Promise<void> => {
      set(assertAvailable$, signal);
      set(model.setCapture$, capturePreferences(options));
      if (get(get(links$).selectedSession$)) {
        await set(get(links$).configureCapture$, signal);
      }
    },
  );
  const changeWindowSizeSync$ = command(
    async (
      { get, set },
      mode: WindowSizeSync,
      signal: AbortSignal,
    ): Promise<void> => {
      set(assertAvailable$, signal);
      set(model.setWindowSizeSync$, mode);
      const display = get(get(links$).displayGraph$);
      if (!display) {
        throw cancelled();
      }
      await set(display.changeMode$, mode, signal);
      set(assertAvailable$, signal);
      if (get(model.windowSizeSync$) !== mode) {
        throw cancelled();
      }
    },
  );
  const measure$ = command(({ get, set }, size: DisplaySize | null) => {
    if (get(disposedState$)) {
      return;
    }
    set(displaySize$, size);
    const display = get(get(links$).displayGraph$);
    if (display) {
      set(display.measure$, size);
    }
    if (size && [size.width, size.height, size.dpr].every(positive)) {
      set(captureSize$, size);
      set(get(links$).scheduleCapture$);
    } else {
      set(get(links$).cancelCapture$);
    }
  });
  const syncDisplay$ = command(
    async ({ get, set }, signal: AbortSignal): Promise<void> => {
      set(assertAvailable$, signal);
      const display = get(get(links$).displayGraph$);
      if (!display) {
        throw cancelled();
      }
      await set(display.syncDisplay$, signal);
      set(assertAvailable$, signal);
    },
  );
  return { changeCapture$, changeWindowSizeSync$, measure$, syncDisplay$ };
}

type SelectionSettingsContext = ControllerContext<
  | "authority$"
  | "authorityRevoked$"
  | "available$"
  | "bootstrapping$"
  | "chosenOnce$"
  | "clientState$"
  | "crashed$"
  | "disposedState$"
  | "model"
  | "nativeHost"
  | "readinessFailure$"
  | "selectedOwner$"
>;
type SelectionSettingsLinks = ControllerDependencies<
  | "cancelCapture$"
  | "captureFailed$"
  | "discovery$"
  | "displayGraph$"
  | "retireCurrent$"
  | "select$"
  | "selectedSession$"
  | "waitSelection$"
>;

function createSelectionSettingsGraph(
  context: SelectionSettingsContext,
  links$: SelectionSettingsLinks,
) {
  const { model, chosenOnce$, selectedOwner$, available$, readinessFailure$ } =
    context;
  const restore$: ControllerLinks["reconcileSelection$"] = command(
    async ({ get, set }, signal: AbortSignal): Promise<SelectionOutcome> => {
      if (!get(available$)) {
        return "completed";
      }
      const crash = get(context.crashed$);
      if (crash) {
        set(model.transition$, {
          type: "failed",
          error: crashError(crash.observation),
        });
        return "completed";
      }
      const targetId = get(model.selectedTabId$);
      if (
        targetId &&
        get(model.snapshot$).inventory.targets.some((target) => {
          return target.id === targetId;
        })
      ) {
        return set(get(links$).select$, targetId, signal);
      }
      const discovery = get(get(links$).discovery$);
      if (discovery) {
        await set(discovery.refresh$, get(context.clientState$)!.signal);
        signal.throwIfAborted();
      }
      const owner = get(selectedOwner$);
      if (owner) {
        return set(get(links$).waitSelection$, owner, signal);
      }
      const first = get(model.snapshot$).inventory.targets[0];
      if (first && !get(chosenOnce$)) {
        return set(get(links$).select$, first.id, signal);
      }
      return "completed";
    },
  );
  const reconcileSelection$: ControllerLinks["reconcileSelection$"] = command(
    async ({ get, set }, signal: AbortSignal): Promise<SelectionOutcome> => {
      signal.throwIfAborted();
      if (get(context.crashed$)) {
        return "completed";
      }
      const failure = get(readinessFailure$);
      if (failure) {
        throw failure;
      }
      const owner = get(selectedOwner$);
      return await (owner
        ? set(get(links$).waitSelection$, owner, signal)
        : set(restore$, signal));
    },
  );
  const restoreSelection$: ControllerLinks["restoreSelection$"] = command(
    async ({ set }, signal: AbortSignal): Promise<void> => {
      const outcome = await set(restore$, signal);
      signal.throwIfAborted();
      if (outcome === "superseded") {
        throw cancelled();
      }
    },
  );
  return {
    reconcileSelection$,
    restoreSelection$,
    pause$: createVisibilitySettingsGraph(context, links$, restoreSelection$),
  };
}

function createVisibilitySettingsGraph(
  context: SelectionSettingsContext,
  links$: SelectionSettingsLinks,
  restoreSelection$: ControllerLinks["restoreSelection$"],
) {
  const { model, authority$, authorityRevoked$, disposedState$ } = context;
  const authorized$ = computed((get) => {
    return get(authority$) && !get(authorityRevoked$);
  });
  const retainable$ = computed((get): SelectedSession | null => {
    const selected = get(get(links$).selectedSession$);
    return selected &&
      get(authorized$) &&
      get(selected.alive$) &&
      !get(model.imageRecovery$) &&
      get(selected.readiness.established$)
      ? selected
      : null;
  });
  const resumeDiscovery$ = command(({ get, set }) => {
    const client = get(context.clientState$);
    const discovery = get(get(links$).discovery$);
    if (client && discovery) {
      // Presentation rejoins selected proof without waiting for the full scan.
      detachBrowser(
        set(discovery.resume$, client.signal),
        Reason.DomCallback,
        "browser resumed target discovery",
      );
    }
  });
  return command(
    async (
      { get, set },
      paused: boolean,
      signal: AbortSignal,
    ): Promise<void> => {
      signal.throwIfAborted();
      if (get(disposedState$)) {
        throw cancelled();
      }
      if (get(model.intent$).paused === paused) {
        return;
      }
      const retained = get(retainable$);
      if (!retained) {
        set(get(links$).retireCurrent$, "paused", false);
      }
      set(model.transition$, {
        type: "pause",
        paused,
        preview: !!retained,
      });
      set(context.nativeHost.synchronize$);
      if (!paused) {
        set(resumeDiscovery$);
      }
      set(get(links$).cancelCapture$);
      const display = get(get(links$).displayGraph$);
      if (display) {
        set(display.setSuspended$, !!retained || paused || !get(authorized$));
      }
      if (retained) {
        let failure: CdpFault | undefined;
        if (paused) {
          const receipt = await set(
            retained.presentation.pause$,
            display?.waitForIdle$ ?? null,
          );
          signal.throwIfAborted();
          if (receipt.status === "rejected") {
            throwIfAbort(receipt.reason);
            if (!(receipt.reason instanceof CdpFault)) {
              throw receipt.reason;
            }
            failure = receipt.reason;
          }
        } else {
          failure = await set(retained.presentation.resume$, signal);
          signal.throwIfAborted();
        }
        if (failure && get(retained.alive$) && !get(retained.failure$)) {
          await set(
            get(links$).captureFailed$,
            retained.attached.owner,
            failure,
            retained.attached.client.signal,
          );
        }
      } else if (!paused && !get(context.bootstrapping$)) {
        await set(restoreSelection$, signal);
      }
      signal.throwIfAborted();
    },
  );
}

type AuthoritySettingsContext = ControllerContext<
  | "attachedState$"
  | "authority$"
  | "authorityRevoked$"
  | "bootstrapping$"
  | "creationOwner$"
  | "disposedState$"
  | "model"
  | "nativeHost"
  | "readinessFailure$"
  | "resetCreate$"
  | "selectedOwner$"
  | "wake$"
>;

type AuthoritySettingsLinks = ControllerDependencies<
  | "cancelCapture$"
  | "displayGraph$"
  | "restoreSelection$"
  | "retireCurrent$"
  | "scheduleCapture$"
  | "selectedSession$"
>;

function createAuthoritySettingsGraph(
  context: AuthoritySettingsContext,
  links$: AuthoritySettingsLinks,
) {
  const {
    model,
    authority$,
    disposedState$,
    authorityRevoked$,
    creationOwner$,
    resetCreate$,
    nativeHost,
    wake$,
  } = context;
  const retainableSession$ = computed((get): SelectedSession | null => {
    const selected = get(get(links$).selectedSession$);
    return selected &&
      get(selected.alive$) &&
      !get(model.imageRecovery$) &&
      !get(model.intent$).paused &&
      get(selected.readiness.established$) &&
      get(selected.readiness.painted$) &&
      get(selected.presentation.presenting$) &&
      get(selected.stream.acceptingFrames$)
      ? selected
      : null;
  });
  // Retain established live resources across descriptor revalidation; gate
  // admission and release held input synchronously without restarting capture.
  const revokeAuthority$ = command(({ get, set }) => {
    if (get(disposedState$)) {
      return;
    }
    set(authorityRevoked$, true);
    const retained = get(retainableSession$);
    if (retained) {
      set(resetCreate$);
      set(creationOwner$, null);
      set(retained.input.revoke$);
      set(retained.readiness.transition$, "admission-changed");
      set(get(links$).cancelCapture$);
      set(nativeHost.synchronize$);
    } else {
      set(get(links$).retireCurrent$, "target-replaced", true);
    }
    const display = get(get(links$).displayGraph$);
    if (display) {
      set(display.setSuspended$, true, Boolean(retained));
    }
    set(wake$);
  });
  const suspend$ = createInputSuspension(context, links$);
  const refreshAuthority$ = command(
    async ({ get, set }, signal: AbortSignal): Promise<void> => {
      signal.throwIfAborted();
      if (!get(authority$)) {
        set(revokeAuthority$);
        throw cancelled();
      }
      if (get(disposedState$)) {
        throw cancelled();
      }
      if (!get(authorityRevoked$)) {
        return;
      }
      const retained = get(retainableSession$);
      if (retained) {
        const authorized = () => {
          return get(authority$) && !get(disposedState$);
        };
        await set(suspend$, retained, authorized, signal);
        signal.throwIfAborted();
        if (!authorized()) {
          throw cancelled();
        }
      }
      set(authorityRevoked$, false);
      const display = get(get(links$).displayGraph$);
      if (display) {
        set(
          display.setSuspended$,
          get(model.intent$).paused || get(model.imageRecovery$) !== null,
        );
      }
      const current = get(retainableSession$);
      if (current) {
        set(current.readiness.transition$, "admission-changed");
        set(current.stream.present$);
        if (get(current.admitted$) && get(current.readiness.initialized$)) {
          set(get(links$).scheduleCapture$);
        }
        set(nativeHost.synchronize$);
        set(wake$);
        return;
      }
      set(wake$);
      // Bootstrap owns its initial selection; the runtime separately joins
      // actual readiness after either installation or authority restoration.
      if (!get(context.bootstrapping$)) {
        await set(get(links$).restoreSelection$, signal);
      }
    },
  );
  return { revokeAuthority$, refreshAuthority$ };
}

function createDisposalInputDrain(
  context: ControllerContext<
    | "disposedState$"
    | "disconnectingState$"
    | "readinessFailure$"
    | "retirements$"
  >,
) {
  const resetDrain$ = resetSignal();
  const joinRetirements$ = command(({ get, set }, mode: "drain" | "settle") => {
    return Promise.allSettled(
      [...get(context.retirements$).values()]
        .filter((retirement) => {
          return !retirement.receipts;
        })
        .map(({ session }) => {
          return set(
            mode === "drain" ? session.input.drain$ : session.input.settle$,
            session.attached.client.signal,
          );
        }),
    );
  });
  const settleInput$ = command(({ set }) => {
    return set(joinRetirements$, "settle");
  });
  const drainInput$ = command(
    async ({ get, set }, signal: AbortSignal): Promise<void> => {
      if (
        !get(context.disposedState$) ||
        get(context.disconnectingState$) ||
        get(context.readinessFailure$)
      ) {
        return;
      }
      if (!get(context.retirements$).size) {
        return;
      }
      const deadlineSignal = set(resetDrain$, signal);
      using _deadline = {
        [Symbol.dispose]() {
          set(resetDrain$);
        },
      };
      // Give original stateful input and cleanup a chance to settle before closing transport.
      await Promise.race([
        set(joinRetirements$, "drain"),
        delay(1000, { signal: deadlineSignal }),
      ]);
      signal.throwIfAborted();
    },
  );
  return { drainInput$, settleInput$ };
}

type DisposalContext = ControllerContext<
  | "clientState$"
  | "closedState$"
  | "closingState$"
  | "connectedState$"
  | "disconnectingState$"
  | "disposedState$"
  | "framesState$"
  | "model"
  | "nativeState$"
  | "readinessFailure$"
  | "resetOwner$"
  | "retirements$"
  | "sink"
  | "waitEvent$"
  | "wake$"
>;

function createTransportCleanup(
  { clientState$, framesState$, nativeState$ }: DisposalContext,
  input: ReturnType<typeof createDisposalInputDrain>,
) {
  const closeExtension$ = command(
    async ({ get }, fault: CdpFault | undefined, signal: AbortSignal) => {
      const native = get(nativeState$);
      let reason: BrowserBridgeError | undefined;
      if (native && !native.signal.aborted && ownsBrowserFailure(fault)) {
        // Installed native clients completed bootstrap. Give their pending
        // calls the original resource report owner, not a fresh close error.
        reason = new BrowserBridgeError("unavailable", {
          stage: "ready",
          reason: "closed",
        });
        claimBrowserFailure(reason);
      }
      await native?.close(reason);
      signal.throwIfAborted();
    },
  );
  const closeSockets$ = command(
    async ({ get, set }, fault: CdpFault | undefined, signal: AbortSignal) => {
      {
        using _control = {
          [Symbol.dispose]: () => {
            get(clientState$)?.close(fault);
          },
        };
        get(framesState$)?.close(fault);
      }
      // The sockets have rejected pending requests. Join local continuations
      // before owner cancellation can replace the original input diagnosis.
      const receipts = await set(input.settleInput$);
      signal.throwIfAborted();
      for (const receipt of receipts) {
        if (receipt.status === "rejected") {
          throw receipt.reason;
        }
      }
    },
  );
  return { closeExtension$, closeSockets$ };
}

function createDisposalGraph(
  context: DisposalContext,
  links$: ControllerDependencies<
    "detachAttached$" | "discovery$" | "displayGraph$" | "retireCurrent$"
  >,
): Pick<ControllerLinks, "dispose$" | "beginClosing$" | "waitForClosed$"> {
  const {
    model,
    resetOwner$,
    sink,
    connectedState$,
    disposedState$,
    disconnectingState$,
    readinessFailure$,
    closingState$,
    closedState$,
    retirements$,
    wake$,
    waitEvent$,
  } = context;
  const resetClosing$ = resetSignal();
  const input = createDisposalInputDrain(context);
  const { closeExtension$, closeSockets$ } = createTransportCleanup(
    context,
    input,
  );
  const closeTransport$ = command(
    async ({ get, set }, signal: AbortSignal): Promise<void> => {
      // Normal disposal gives original input receipts a bounded chance to
      // settle before detachment. Failed resources still close immediately.
      await set(input.drainInput$, signal);
      signal.throwIfAborted();
      for (const retirement of get(retirements$).values()) {
        if (!retirement.receipts) {
          set(get(links$).detachAttached$, retirement.session.attached);
        }
      }
      // Revoke native observers before terminating the original sockets.
      // Bootstrap and bridge cleanup may both be waiting on this failing
      // peer; closing the wire rejects those waits and releases its CDP
      // sessions without closing any remote tab or window.
      const failure = get(readinessFailure$);
      const fault =
        get(disconnectingState$) && failure instanceof CdpFault
          ? failure
          : undefined;
      const [extension, sockets] = await Promise.allSettled([
        set(closeExtension$, fault, signal),
        set(closeSockets$, fault, signal),
      ]);
      signal.throwIfAborted();
      // The ended sockets have rejected their pending receipts. Let native
      // cleanup settle before aborting their owner, preserving those failures.
      set(resetOwner$);
      // Publish only after local retirement, never after a peer acknowledgement.
      set(closedState$, extension.status === "rejected" ? extension : sockets);
      set(wake$);
      set(resetClosing$);
    },
  );
  const beginClosing$ = command(({ get, set }) => {
    if (get(closingState$)) {
      return;
    }
    set(closingState$, true);
    const signal = set(resetClosing$);
    detachBrowser(
      set(closeTransport$, signal),
      Reason.DomCallback,
      "browser original transport retirement",
    );
  });
  const dispose$: Command<void, []> = command(({ get, set }) => {
    if (get(disposedState$)) {
      return;
    }
    set(disposedState$, true);
    set(get(links$).retireCurrent$, "disposed", true);
    const display = get(get(links$).displayGraph$);
    if (display) {
      set(display.close$);
    }
    const discovery = get(get(links$).discovery$);
    if (discovery) {
      set(discovery.close$);
    }
    set(connectedState$, false);
    set(model.transition$, { type: "closed" });
    sink.dispose();
    set(wake$);
    set(beginClosing$);
  });
  const waitForClosed$ = command(
    async ({ get, set }, signal: AbortSignal): Promise<void> => {
      while (true) {
        signal.throwIfAborted();
        const result = get(closedState$);
        if (result?.status === "fulfilled") {
          return;
        }
        if (result?.status === "rejected") {
          throw result.reason;
        }
        await set(waitEvent$, signal);
      }
    },
  );
  return { dispose$, beginClosing$, waitForClosed$ };
}

/** Compose static domain graphs, never a Store or accessor facade. */
export function createBrowserController(
  model: ViewerSignals,
  connection: BrowserConnection,
  canvas: HTMLCanvasElement,
  owner: ControllerOwner,
) {
  const atoms: ControllerAtoms = {
    clientState$: state(null),
    nativeState$: state(null),
    closingState$: state(false),
    disconnectingState$: state(false),
    closedState$: state(null),
    framesState$: state(null),
    connectedState$: state(false),
    disposedState$: state(false),
    bootstrapping$: state(true),
    chosenOnce$: state(false),
    crashedSelection$: state(null),
    pendingTermination$: state(null),
    retirements$: state(new Map()),
    displaySize$: state(null),
    captureSize$: state(null),
    captureStartedState$: state(null),
    captureUpdated$: state(-Infinity),
    targetRevision$: state(0),
    extensionRevision$: state(0),
    readinessFailure$: state(null),
    authorityRevoked$: state(false),
    // Keep the original left neighbors until either destruction or the close
    // reply removes the tab from discovery.
    closingTargets$: state(new Map()),
    creationOwner$: state(null),
  };
  return createControllerGraph({
    ...atoms,
    ...createControllerSignals(model, connection, canvas, owner, atoms),
  });
}

function createControllerGraph(context: ControllerState) {
  const { model } = context;
  const links$: Computed<ControllerLinks> = computed(() => {
    return graph;
  });
  const discovery = createDiscoveryGraph(context, links$);
  const imageRecovery = createImageRecoveryGraph(context, links$);
  const captureRecovery = createCaptureRecoveryGraph(context, links$);
  const admission = createAttachmentAdmission(context, links$);
  const selectedSessions = createSelectedSessionsGraph(context, links$);
  const display = createDisplayGraph(context, links$);
  const capture = createCaptureGraph(context, links$);
  const retirements = createRetirementsGraph(context, links$);
  const readiness = createReadinessGraph(context, links$);
  const attachment = createAttachmentGraph(context, links$, admission);
  const selection = createSelectionGraph(context, links$);
  const favicon = createFaviconGraph(context, links$);
  const events = createEventsGraph(context, links$);
  const framesConnection = createFramesConnectionGraph(context, links$);
  const connectionActions = createConnectionGraph(context, links$);
  const navigation = createNavigationGraph(context, links$);
  const imageRetry = createImageRetryGraph(context, links$);
  const displaySettings = createDisplaySettingsGraph(context, links$);
  const selectionSettings = createSelectionSettingsGraph(context, links$);
  const authoritySettings = createAuthoritySettingsGraph(context, links$);
  const rejectFavicon$ = command(
    ({ set }, targetId: string, iconUrl: string) => {
      set(context.model.rejectFavicon$, targetId, iconUrl);
    },
  );
  const disposal = createDisposalGraph(context, links$);
  const graph: ControllerLinks = {
    waitForAdmission$: admission.waitForAdmission$,
    ...discovery,
    ...imageRecovery,
    ...captureRecovery,
    ...selectedSessions,
    ...display,
    ...capture,
    ...retirements,
    ...readiness,
    ...attachment,
    ...selection,
    ...favicon,
    ...events,
    ...framesConnection,
    ...connectionActions,
    ...createTabCreationGraph(context, links$),
    ...createTabClosingGraph(context, links$),
    ...navigation,
    ...imageRetry,
    ...displaySettings,
    ...selectionSettings,
    ...authoritySettings,
    rejectFavicon$,
    ...disposal,
  };
  return {
    connected$: context.connected$,
    canReload$: computed((get) => {
      const crash = get(context.crashed$);
      // Reload can wait for pending cleanup. Only a failed cleanup leaves
      // receipts in the map and prevents reattaching on this connection.
      return (
        crash !== null &&
        get(model.controls$).canReload &&
        !get(context.retirements$).get(crash.owner.targetId)?.receipts
      );
    }),
    canRetryDiscovery$: graph.canRetryDiscovery$,
    start$: graph.start$,
    waitForReady$: graph.waitForReady$,
    dispose$: graph.dispose$,
    waitForClosed$: graph.waitForClosed$,
    selectTab$: graph.selectTab$,
    createTab$: graph.createTab$,
    creatingTab$: graph.creatingTab$,
    closeTab$: graph.closeTab$,
    navigate$: graph.navigate$,
    retryImage$: graph.retryImage$,
    changeCapture$: graph.changeCapture$,
    changeWindowSizeSync$: graph.changeWindowSizeSync$,
    syncDisplay$: graph.syncDisplay$,
    measure$: graph.measure$,
    pause$: graph.pause$,
    revokeAuthority$: graph.revokeAuthority$,
    refreshAuthority$: graph.refreshAuthority$,
    rejectFavicon$: graph.rejectFavicon$,
    input$: graph.input$,
    canCreate$: graph.canCreate$,
    navigation$: graph.navigation$,
    history$: graph.history$,
    navigationScope$: graph.navigationScope$,
    display$: graph.display$,
    displayRecovery$: graph.displayRecovery$,
  };
}
