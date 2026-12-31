import {
  command,
  computed,
  state,
  type Command,
  type Computed,
  type State,
} from "ccstate";

import {
  createDeferredPromise,
  throwIfAbort,
  onRef,
  Reason,
  resetSignal,
  setLoop,
  waitForBrowserPaint,
  type DeferredPromise,
} from "../utils.ts";
import { detachBrowser } from "./reporting.ts";

import type {
  AddressSubmitNotice,
  BrowserConnection,
  BrowserSignals,
} from "./browser.ts";
import { ApiError } from "../../lib/api-error.ts";
import { isNetworkRequestError } from "../../lib/network-error.ts";
import { CdpFault } from "./cdp/errors.ts";
import { monotonicNow } from "../../lib/time.ts";
import { measureDisplay, observeDisplay } from "./display.ts";
import { constrainDisplay, type DisplaySize } from "./display/geometry.ts";
import { createToolbarFocus, type ToolbarNodes } from "./focus.ts";
import { addressBarDestination } from "./input/address.ts";
import { createNativeInput } from "./input/native.ts";
import {
  NavigationFault,
  type BrowserNavigationAction,
} from "./navigation/action.ts";
import { createTabStripLayout, type TabStripMotion } from "./tab-strip.ts";
import { createBrowserController } from "./viewer/controller.ts";
import { diagnostic } from "./viewer/diagnostic.ts";
import { createViewerSignals } from "./viewer/model.ts";
import { createCaptureQualitySignals } from "./capture-quality.ts";
import { createFrameRateSignals } from "./frame-rate.ts";
import {
  createViewerRecovery,
  reportedCrash,
  sameRecoveryBinding,
  type RecoveryReports,
  type RecoveryTarget,
  type RecoveryView,
} from "./recovery.ts";
import type {
  NavigationReceipt,
  ViewerCaptureOptions,
  ViewerTransport,
  WindowSizeSync,
} from "./viewer/types.ts";

interface Mounted<E extends HTMLElement> {
  readonly node: E;
}
interface BrowserNodes {
  readonly canvas: Mounted<HTMLCanvasElement>;
  readonly input: Mounted<HTMLInputElement>;
  readonly toolbar: Mounted<HTMLDivElement>;
  readonly tabs: Mounted<HTMLDivElement>;
  readonly address: Mounted<HTMLInputElement>;
  readonly surface: Mounted<HTMLDivElement>;
}
interface BrowserIdentity {
  readonly connection: BrowserConnection;
  readonly nodes: BrowserNodes;
  readonly generation: number;
}
interface PresentedFrame {
  readonly identity: BrowserIdentity;
  readonly targetId: string;
}
type Controller = ReturnType<typeof createBrowserController>;
interface NativeLease {
  readonly identity: BrowserIdentity;
  readonly controller: Controller;
  readonly resetRetirement$: ReturnType<typeof resetSignal>;
}
interface RecoveryAttempt {
  readonly mode: "reconnect" | "transport";
  readonly request: Promise<BrowserConnection | null>;
  readonly generation: number;
  readonly nodes: BrowserNodes;
  readonly completion: DeferredPromise<void>;
}
type ConnectionObservation = Command<
  Promise<void>,
  [Promise<BrowserConnection | null>, BrowserNodes | null, AbortSignal]
>;

function cancelled(): DOMException {
  return new DOMException("The browser operation was cancelled.", "AbortError");
}
function sameConnection(
  left: BrowserConnection | null,
  right: BrowserConnection,
): boolean {
  return (
    left?.cdpUrl === right.cdpUrl &&
    left.instanceId === right.instanceId &&
    left.windowId === right.windowId &&
    left.extension.id === right.extension.id &&
    left.extension.runtimeId === right.extension.runtimeId &&
    left.extension.version === right.extension.version
  );
}
function sameIdentity(
  left: BrowserIdentity,
  right: BrowserIdentity | null,
): boolean {
  if (
    !right ||
    left.generation !== right.generation ||
    !sameConnection(left.connection, right.connection)
  ) {
    return false;
  }
  const before = left.nodes;
  const after = right.nodes;
  return (
    before.canvas === after.canvas &&
    before.input === after.input &&
    before.toolbar === after.toolbar &&
    before.tabs === after.tabs &&
    before.address === after.address &&
    before.surface === after.surface
  );
}

/** Real ref owners publish DOM identity, never AbortSignals, into state. */
function createNodeRef<E extends HTMLElement>(
  released$: Command<void, [object]>,
  connectionChanged$: Command<void, []>,
) {
  const mountedState$ = state<Mounted<E> | null>(null);
  const mounted$ = computed((get) => {
    return get(mountedState$);
  });
  const mount$ = command(({ get, set }, node: E, signal: AbortSignal) => {
    const previous = get(mountedState$);
    if (previous) {
      set(released$, previous);
    }
    const mounted = { node };
    set(mountedState$, mounted);
    set(connectionChanged$);
    signal.addEventListener(
      "abort",
      () => {
        if (get(mountedState$) === mounted) {
          set(mountedState$, null);
        }
        set(released$, mounted);
        set(connectionChanged$);
      },
      { once: true },
    );
  });
  return { mounted$, mount$, ref$: onRef(mount$) };
}

function createFrameRateSource(
  installed$: State<NativeLease | null>,
  model: ReturnType<typeof createViewerSignals>,
  navigationScope$: Computed<object | null>,
  authority$: Computed<boolean>,
  paused$: Computed<boolean>,
) {
  return computed((get) => {
    const lease = get(installed$);
    const selection = get(navigationScope$);
    return {
      owner: lease?.identity ?? null,
      targetId: get(model.selectedTabId$),
      selection,
      capture: get(model.capture$),
      canvas: lease?.identity.nodes.canvas.node ?? null,
      active:
        lease !== null &&
        selection !== null &&
        get(authority$) &&
        !get(paused$) &&
        get(model.snapshot$).status === "streaming" &&
        !get(model.imageRecovery$),
    };
  });
}

interface RuntimeAtoms {
  readonly installed$: State<NativeLease | null>;
  readonly presentedFrame$: State<PresentedFrame | null>;
  readonly retiring$: State<ReadonlySet<NativeLease>>;
  readonly recoveryObserver$: State<(() => void) | null>;
  readonly recoveryReports$: State<RecoveryReports | null>;
  readonly toolbarNotification$: State<{ readonly changed: () => void } | null>;
  readonly confirmedRequest$: State<
    Promise<BrowserConnection | null> | undefined
  >;
  readonly liveConnection$: State<BrowserConnection | null>;
  readonly generation$: State<number>;
  readonly recovery$: State<RecoveryAttempt | null>;
  readonly documentHidden$: State<boolean>;
  readonly changeNotification$: State<DeferredPromise<void> | null>;
  readonly recoveryTarget$: State<RecoveryTarget | null>;
}

function createRecoveryIntent(
  model: ReturnType<typeof createViewerSignals>,
  recoveryTarget$: State<RecoveryTarget | null>,
) {
  const resetAutomatic$ = resetSignal();
  // Cancelling a pending operation retires the current fault. It does not
  // start a new acquisition when a tab action leaves the selection intact.
  const retiredFailure$ = state<object | null>(null);
  const cancelAutomatic$ = command(({ get, set }) => {
    set(
      retiredFailure$,
      get(model.imageRecovery$)?.owner ?? get(model.snapshot$).error,
    );
    set(resetAutomatic$);
    set(recoveryTarget$, null);
  });
  // A visibility retry or an endpoint refresh can rebuild the viewer without
  // a new tab selection, explicit reload or transport change.
  const acquisition$ = state<object>({});
  const beginAcquisition$ = command(({ set }) => {
    set(acquisition$, {});
    set(cancelAutomatic$);
  });
  const resumeAutomatic$ = command(({ get, set }) => {
    // Only a retryable failure needs to be reconsidered on resume.
    if (get(model.snapshot$).error?.transient) {
      set(retiredFailure$, null);
    }
  });
  return {
    resetAutomatic$,
    retiredFailure$: computed((get) => {
      return get(retiredFailure$);
    }),
    acquisition$: computed((get) => {
      return get(acquisition$);
    }),
    beginAcquisition$,
    cancelAutomatic$,
    resumeAutomatic$,
  };
}

function createRuntimeSignals(
  connection$: Computed<Promise<BrowserConnection | null>>,
  atoms: RuntimeAtoms,
) {
  const {
    installed$,
    recoveryObserver$,
    toolbarNotification$,
    confirmedRequest$,
    liveConnection$,
    documentHidden$,
    changeNotification$,
  } = atoms;
  const recoveryChanged$ = command(({ get }) => {
    get(recoveryObserver$)?.();
  });
  const remoteNavigation$ = computed((get) => {
    const lease = get(installed$);
    return lease ? get(lease.controller.navigation$) : null;
  });
  const remoteNavigationScope$ = computed((get) => {
    const lease = get(installed$);
    return lease ? get(lease.controller.navigationScope$) : null;
  });
  const creationReadySource$ = computed((get) => {
    const lease = get(installed$);
    return lease !== null && get(lease.controller.canCreate$);
  });
  const connectedSource$ = computed((get) => {
    const lease = get(installed$);
    return lease !== null && get(lease.controller.connected$);
  });
  const toolbarChanged$ = command(({ get }) => {
    get(toolbarNotification$)?.changed();
  });
  const model = createViewerSignals(
    remoteNavigation$,
    remoteNavigationScope$,
    creationReadySource$,
    connectedSource$,
    { changed$: recoveryChanged$, toolbarChanged$ },
  );
  const resetRecovery$ = resetSignal();
  const resetNativeOwner$ = resetSignal();
  const resetObservation$ = resetSignal();
  const connectionChanged$ = command(({ get, set }) => {
    set(resetObservation$);
    const notification = get(changeNotification$);
    if (notification && !notification.settled()) {
      notification.resolve();
    }
    set(recoveryChanged$);
  });
  // Pending parent authority is revoked synchronously, before React ref commit.
  const authority$ = computed((get) => {
    return (
      get(connection$) === get(confirmedRequest$) &&
      get(liveConnection$) !== null
    );
  });
  const pending$ = computed((get) => {
    return get(connection$) !== get(confirmedRequest$);
  });
  const paused$ = computed((get) => {
    return get(documentHidden$);
  });
  const frameRate = createFrameRateSignals(
    createFrameRateSource(
      installed$,
      model,
      remoteNavigationScope$,
      authority$,
      paused$,
    ),
  );
  return {
    connection$,
    model,
    resetRecovery$,
    recoveryChanged$,
    ...createRecoveryIntent(model, atoms.recoveryTarget$),
    resetNativeOwner$,
    resetObservation$,
    connectionChanged$,
    authority$,
    pending$,
    paused$,
    frameRate,
  };
}
type RuntimeState = RuntimeAtoms & ReturnType<typeof createRuntimeSignals>;

/** Observes accepted pixels, independently of live input or request lifecycle. */
function createFrameObservations(
  context: RuntimeState,
  identity: BrowserIdentity,
) {
  const presentedTarget$ = computed((get) => {
    const frame = get(context.presentedFrame$);
    return frame &&
      frame.identity.nodes.canvas === identity.nodes.canvas &&
      sameRecoveryBinding(frame.identity.connection, identity.connection)
      ? frame.targetId
      : null;
  });
  const framePresented$ = command(({ get, set }, targetId: string) => {
    if (get(context.installed$)?.identity !== identity) {
      return;
    }
    set(context.frameRate.recordPaint$, identity, targetId);
    // Frames of the same selected scope do not invalidate React on each paint.
    if (get(presentedTarget$) !== targetId) {
      set(context.presentedFrame$, { identity, targetId });
    }
  });
  const frameCleared$ = command(({ get, set }) => {
    if (get(context.installed$)?.identity === identity) {
      set(context.presentedFrame$, null);
    }
  });
  return { presentedTarget$, framePresented$, frameCleared$ };
}

function createMountedNodeGraph(
  released$: Command<void, [object]>,
  connectionChanged$: Command<void, []>,
) {
  const surface = createNodeRef<HTMLDivElement>(released$, connectionChanged$);
  const canvas = createNodeRef<HTMLCanvasElement>(
    released$,
    connectionChanged$,
  );
  const inputNode = createNodeRef<HTMLInputElement>(
    released$,
    connectionChanged$,
  );
  const toolbar = createNodeRef<HTMLDivElement>(released$, connectionChanged$);
  const tabs = createNodeRef<HTMLDivElement>(released$, connectionChanged$);
  const address = createNodeRef<HTMLInputElement>(
    released$,
    connectionChanged$,
  );
  const nodes$ = computed((get): BrowserNodes | null => {
    const canvasNode = get(canvas.mounted$);
    const proxy = get(inputNode.mounted$);
    const toolbarNode = get(toolbar.mounted$);
    const tabsNode = get(tabs.mounted$);
    const addressNode = get(address.mounted$);
    const surfaceNode = get(surface.mounted$);
    return canvasNode &&
      proxy &&
      toolbarNode &&
      tabsNode &&
      addressNode &&
      surfaceNode
      ? {
          canvas: canvasNode,
          input: proxy,
          toolbar: toolbarNode,
          tabs: tabsNode,
          address: addressNode,
          surface: surfaceNode,
        }
      : null;
  });
  const toolbarNodes$ = computed((get) => {
    const toolbarNode = get(toolbar.mounted$)?.node;
    const tabsNode = get(tabs.mounted$)?.node;
    const addressNode = get(address.mounted$)?.node;
    return toolbarNode && tabsNode && addressNode
      ? { toolbar: toolbarNode, tabs: tabsNode, address: addressNode }
      : null;
  });
  return {
    surface,
    canvas,
    inputNode,
    toolbar,
    tabs,
    address,
    nodes$,
    toolbarNodes$,
  };
}

/** DOM incarnation and immutable connection identity determine the child graph. */
function createControllerGraph(
  context: RuntimeState,
  identity$: Computed<BrowserIdentity | null>,
  nodes$: Computed<BrowserNodes | null>,
  native: ReturnType<typeof createNativeInput>,
) {
  const { model, installed$, authority$ } = context;
  const recoveryScope$ = computed((get) => {
    return {
      nodes: get(nodes$),
      binding: get(context.liveConnection$),
      acquisition: get(context.acquisition$),
      targetId: get(model.intent$).targetId,
    };
  });
  const reportedCrash$ = computed((get) => {
    return reportedCrash(get(context.recoveryReports$), get(recoveryScope$));
  });
  const controllerGraph$ = computed((get): NativeLease | null => {
    const identity = get(identity$);
    const installed = get(installed$);
    if (installed && sameIdentity(installed.identity, identity)) {
      return installed;
    }
    // An ended lease is not a reusable controller, even if its connection and
    // DOM identity are unchanged. The current native owner is canonical.
    const restoration = get(context.recoveryTarget$);
    return identity
      ? {
          identity,
          resetRetirement$: resetSignal(),
          controller: createBrowserController(
            model,
            identity.connection,
            identity.nodes.canvas.node,
            {
              authority$,
              nativeHost: native,
              reportedCrash$,
              selectionChanged$: context.beginAcquisition$,
              ...createFrameObservations(context, identity),
              preferredTargetId:
                restoration &&
                sameRecoveryBinding(restoration.binding, identity.connection)
                  ? restoration.targetId
                  : null,
            },
          ),
        }
      : null;
  });
  return { controllerGraph$, recoveryScope$ };
}

function createDOMFocus(
  context: RuntimeState,
  nodes$: Computed<ToolbarNodes | null>,
) {
  const authority$ = computed((get): object | null => {
    return get(context.authority$) ? get(context.installed$) : null;
  });
  const selection$ = computed((get) => {
    return get(context.model.intent$).selection;
  });
  return createToolbarFocus(nodes$, {
    authority$,
    selection$,
    tabs$: context.model.tabs$,
    selectedTabId$: context.model.selectedTabId$,
    tabLayout$: context.model.tabLayout$,
  });
}

function createToolbarRef(
  context: RuntimeState,
  toolbar: ReturnType<typeof createNodeRef<HTMLDivElement>>,
  focus: ReturnType<typeof createDOMFocus>,
) {
  return onRef(
    command(({ get, set }, node: HTMLDivElement, signal: AbortSignal) => {
      set(toolbar.mount$, node, signal);
      set(focus.listen$, node, signal);
      const notification = {
        changed: () => {
          set(focus.reconcile$);
        },
      };
      set(context.toolbarNotification$, notification);
      signal.addEventListener(
        "abort",
        () => {
          if (get(context.toolbarNotification$) === notification) {
            set(context.toolbarNotification$, null);
          }
        },
        { once: true },
      );
    }),
  );
}

function createDOMGraph(
  context: RuntimeState,
  onPageInput$?: Command<void, []>,
) {
  const {
    installed$,
    resetNativeOwner$,
    liveConnection$,
    generation$,
    authority$,
  } = context;
  const retireLease$ = command(({ get, set }, lease: NativeLease) => {
    if (get(installed$) === lease) {
      set(resetNativeOwner$);
    } else {
      set(lease.controller.dispose$);
    }
  });
  const released$ = command(({ get, set }, mounted: object) => {
    const frame = get(context.presentedFrame$);
    if (
      frame &&
      Object.values(frame.identity.nodes).some((node) => {
        return node === mounted;
      })
    ) {
      const canvas = frame.identity.nodes.canvas.node;
      canvas.getContext("2d")?.clearRect(0, 0, canvas.width, canvas.height);
      set(context.presentedFrame$, null);
    }
    const lease = get(installed$);
    if (!lease) {
      return;
    }
    const nodes = lease.identity.nodes;
    if (
      [
        nodes.surface,
        nodes.canvas,
        nodes.input,
        nodes.toolbar,
        nodes.tabs,
        nodes.address,
      ].some((owner) => {
        return owner === mounted;
      })
    ) {
      set(retireLease$, lease);
    }
  });
  const {
    surface,
    canvas,
    inputNode,
    toolbar,
    tabs,
    address,
    nodes$,
    toolbarNodes$,
  } = createMountedNodeGraph(released$, context.connectionChanged$);
  const clearFrame$ = command(({ get, set }) => {
    const node = get(canvas.mounted$)?.node;
    node?.getContext("2d")?.clearRect(0, 0, node.width, node.height);
    set(context.presentedFrame$, null);
  });
  const focus = createDOMFocus(context, toolbarNodes$);
  const toolbarRef$ = createToolbarRef(context, toolbar, focus);
  const identity$ = computed((get): BrowserIdentity | null => {
    const connection = get(liveConnection$);
    const nodes = get(nodes$);
    return connection && nodes
      ? { connection, nodes, generation: get(generation$) }
      : null;
  });
  const selectedInput$ = computed((get) => {
    const lease = get(installed$);
    return lease ? get(lease.controller.input$) : null;
  });
  const native = createNativeInput(
    selectedInput$,
    focus.release$,
    onPageInput$,
  );
  const controller = createControllerGraph(context, identity$, nodes$, native);
  const requireController$ = command(
    ({ get }, signal: AbortSignal): NativeLease => {
      signal.throwIfAborted();
      const lease = get(installed$);
      if (
        !get(authority$) ||
        !lease ||
        !sameIdentity(lease.identity, get(identity$))
      ) {
        throw cancelled();
      }
      return lease;
    },
  );
  return {
    retireLease$,
    clearFrame$,
    surface,
    canvas,
    inputNode,
    toolbar: { ...toolbar, ref$: toolbarRef$ },
    tabs,
    address,
    nodes$,
    focus,
    identity$,
    ...controller,
    selectedInput$,
    native,
    requireController$,
  };
}
type RuntimeGraph = ReturnType<typeof createDOMGraph>;

/** Native event boundaries pass their original owner explicitly to commands. */
function createNativeObservations(context: RuntimeState, graph: RuntimeGraph) {
  const { installed$, retiring$ } = context;
  const { native, focus } = graph;
  const finishRetirement$ = command(
    async ({ get, set }, lease: NativeLease, signal: AbortSignal) => {
      using _retirement = {
        [Symbol.dispose]: () => {
          const remaining = new Set(get(retiring$));
          remaining.delete(lease);
          set(retiring$, remaining);
          set(lease.resetRetirement$);
        },
      };
      await set(lease.controller.waitForClosed$, signal);
      signal.throwIfAborted();
    },
  );
  const releaseNative$ = command(({ get, set }, lease: NativeLease) => {
    set(lease.controller.dispose$);
    if (!get(retiring$).has(lease)) {
      set(retiring$, new Set(get(retiring$)).add(lease));
      const retirement = set(lease.resetRetirement$);
      detachBrowser(
        set(finishRetirement$, lease, retirement),
        Reason.DomCallback,
        "browser native retirement",
      );
    }
    if (get(installed$) !== lease) {
      return;
    }
    set(native.dispose$);
    set(focus.revoke$, lease);
    set(installed$, null);
  });
  const measure$ = command(
    ({ get, set }, lease: NativeLease, size: DisplaySize | null) => {
      if (get(installed$) === lease) {
        set(lease.controller.measure$, size);
      }
    },
  );
  return { releaseNative$, measure$ };
}

/** Native startup keeps its DOM owner even if a request observer is replaced. */
function createNativeMount(context: RuntimeState, graph: RuntimeGraph) {
  const { model, paused$ } = context;
  const { retireLease$, native } = graph;
  const observations = createNativeObservations(context, graph);
  const addressConnection$ = state<BrowserConnection | null>(null);
  return command(
    async (
      { get, set },
      lease: NativeLease,
      owner: AbortSignal,
    ): Promise<void> => {
      owner.throwIfAborted();
      const nodes = lease.identity.nodes;
      owner.addEventListener(
        "abort",
        () => {
          set(observations.releaseNative$, lease);
        },
        { once: true },
      );
      let started = false;
      using _lease = {
        [Symbol.dispose]: () => {
          // A replaced descriptor observer cannot release the DOM's native owner.
          if (!started) {
            set(retireLease$, lease);
          }
        },
      };
      const addressConnection = get(addressConnection$);
      if (
        addressConnection &&
        !sameRecoveryBinding(addressConnection, lease.identity.connection)
      ) {
        set(model.detachAddress$);
      }
      set(addressConnection$, lease.identity.connection);
      set(model.transition$, { type: "reset" });
      set(
        native.bind$,
        nodes.surface.node,
        nodes.canvas.node,
        nodes.input.node,
        owner,
      );
      // Native activation measures the mounted canvas after its first paint,
      // rather than asking a React layout effect to acknowledge the panel.
      await waitForBrowserPaint(owner);
      owner.throwIfAborted();
      observeDisplay(
        nodes.canvas.node,
        (size) => {
          set(observations.measure$, lease, size);
        },
        owner,
      );
      await set(lease.controller.pause$, get(paused$), owner);
      owner.throwIfAborted();
      await set(lease.controller.start$, owner);
      owner.throwIfAborted();
      started = true;
    },
  );
}

/** Required onRef owners cancel this stable reset; no signal enters state. */
function createNativeLifecycle(context: RuntimeState, graph: RuntimeGraph) {
  const { installed$, retiring$, authority$, resetNativeOwner$ } = context;
  const { controllerGraph$, identity$, retireLease$ } = graph;
  const mount$ = createNativeMount(context, graph);
  const install$ = command(
    async ({ get, set }, signal: AbortSignal): Promise<NativeLease> => {
      signal.throwIfAborted();
      if (!get(authority$)) {
        throw cancelled();
      }
      const resource = get(controllerGraph$);
      if (!resource) {
        throw cancelled();
      }
      const previous = get(installed$);
      if (previous && sameIdentity(previous.identity, resource.identity)) {
        return previous;
      }
      if (previous) {
        set(retireLease$, previous);
      }
      // A retiring incarnation of this resource must finish before reuse. A
      // confirmed distinct resource owns independent sockets and must not wait.
      for (const retiring of get(retiring$)) {
        if (
          sameConnection(
            retiring.identity.connection,
            resource.identity.connection,
          )
        ) {
          await set(retiring.controller.waitForClosed$, signal);
          signal.throwIfAborted();
        }
      }
      signal.throwIfAborted();
      if (
        !get(authority$) ||
        !sameIdentity(resource.identity, get(identity$))
      ) {
        throw cancelled();
      }
      const owner = set(resetNativeOwner$);
      const lease: NativeLease = resource;
      set(installed$, lease);
      // The mount retains its DOM/native owner if this request reader is replaced.
      let mounted = false;
      await using _mount = {
        async [Symbol.asyncDispose]() {
          if (!mounted && !signal.aborted) {
            await set(lease.controller.waitForClosed$, signal);
          }
        },
      };
      await set(mount$, lease, owner);
      signal.throwIfAborted();
      mounted = true;
      if (
        get(installed$) !== lease ||
        !get(authority$) ||
        !sameIdentity(lease.identity, get(identity$))
      ) {
        throw cancelled();
      }
      return lease;
    },
  );
  return { install$ };
}
type NativeLifecycle = ReturnType<typeof createNativeLifecycle>;

/** Revalidation revokes old admission before learning a replacement identity. */
function createConnectionResolution(context: RuntimeState) {
  const { installed$, confirmedRequest$ } = context;
  return command(
    async (
      { get, set },
      request: Promise<BrowserConnection | null>,
      signal: AbortSignal,
    ): Promise<BrowserConnection | null> => {
      signal.throwIfAborted();
      const previous = get(installed$);
      // Revoking old admission writes its input releases immediately. Original
      // cleanup stays controller-owned; a reused target waits for its own
      // retirement when it is attached again.
      if (previous && request !== get(confirmedRequest$)) {
        set(previous.controller.revokeAuthority$);
      }
      const connection = await request;
      signal.throwIfAborted();
      return connection;
    },
  );
}

/** Publish only confirmed descriptors; disposal precedes successor model setup. */
function createConnectionPublication(
  context: RuntimeState,
  graph: RuntimeGraph,
  lifecycle: NativeLifecycle,
) {
  const { installed$, liveConnection$, confirmedRequest$, model } = context;
  const { retireLease$, identity$ } = graph;
  return command(
    async (
      { get, set },
      request: Promise<BrowserConnection | null>,
      connection: BrowserConnection | null,
      nodes: BrowserNodes | null,
      signal: AbortSignal,
    ) => {
      signal.throwIfAborted();
      if (!connection) {
        set(graph.clearFrame$);
        const old = get(installed$);
        if (old) {
          set(retireLease$, old);
        }
        set(liveConnection$, null);
        set(confirmedRequest$, request);
        set(model.transition$, { type: "target-lost", error: null });
        return;
      }
      if (!sameConnection(get(liveConnection$), connection)) {
        const frame = get(context.presentedFrame$);
        if (
          frame &&
          !sameRecoveryBinding(frame.identity.connection, connection)
        ) {
          set(graph.clearFrame$);
        }
        const old = get(installed$);
        if (old) {
          set(retireLease$, old);
        }
        set(liveConnection$, connection);
      }
      set(confirmedRequest$, request);
      if (!nodes) {
        return;
      }
      const existing = get(installed$);
      if (existing && sameIdentity(existing.identity, get(identity$))) {
        // Keeping the same controller may leave the snapshot unchanged.
        // Reconsider failures that were waiting for descriptor confirmation.
        set(context.recoveryChanged$);
        await set(existing.controller.refreshAuthority$, signal);
      } else {
        await set(lifecycle.install$, signal);
      }
      signal.throwIfAborted();
      const lease = get(installed$);
      if (!lease || !sameIdentity(lease.identity, get(identity$))) {
        throw cancelled();
      }
      await set(lease.controller.waitForReady$, signal);
      signal.throwIfAborted();
    },
  );
}

/** Current request equality is the authority fence; no mirrored loading state. */
function createConnectionObservers(
  context: RuntimeState,
  graph: RuntimeGraph,
  lifecycle: NativeLifecycle,
  mountRecovery$: Command<void, [AbortSignal]>,
) {
  const resolve$ = createConnectionResolution(context);
  const publish$ = createConnectionPublication(context, graph, lifecycle);
  const observe$: ConnectionObservation = command(
    async (
      { get, set },
      request: Promise<BrowserConnection | null>,
      nodes: BrowserNodes | null,
      signal: AbortSignal,
    ) => {
      const connection = await set(resolve$, request, signal);
      signal.throwIfAborted();
      if (get(context.connection$) === request && get(graph.nodes$) === nodes) {
        await set(publish$, request, connection, nodes, signal);
        signal.throwIfAborted();
      }
    },
  );
  const attempt$ = createConnectionAttempt(context, graph, observe$);
  return {
    root$: createRootObservation(context, graph, attempt$, mountRecovery$),
  };
}

function createConnectionFailure(context: RuntimeState, graph: RuntimeGraph) {
  return command(
    (
      { get, set },
      request: Promise<BrowserConnection | null>,
      error: unknown,
      expired: boolean,
    ) => {
      const descriptor = expired || get(context.confirmedRequest$) !== request;
      if (descriptor) {
        const lease = get(context.installed$);
        if (lease) {
          set(graph.retireLease$, lease);
        }
        set(context.liveConnection$, null);
        set(context.confirmedRequest$, request);
      }
      const failure = diagnostic(error);
      // A mounted controller publishes failures against its selection.
      // A readiness waiter can outlive that selection and cannot fault a successor.
      if (descriptor || !get(context.installed$)) {
        if (!failure.transient) {
          set(graph.clearFrame$);
        }
        if (
          descriptor ||
          (!get(context.model.imageRecovery$) &&
            !get(context.model.snapshot$).error)
        ) {
          set(context.model.transition$, { type: "failed", error: failure });
        }
      }
      const recovery = get(context.recovery$);
      if (
        recovery &&
        recovery.request === request &&
        !recovery.completion.settled()
      ) {
        if (recovery.mode === "transport") {
          recovery.completion.reject(error);
        } else {
          // Reconnect waits for the descriptor and native observation, then
          // evaluates the authoritative model, including published HTTP failures.
          recovery.completion.resolve();
        }
      }
    },
  );
}

/** A receipt observes the root's work; Reconnect never becomes a bootstrap owner. */
function createConnectionAttempt(
  context: RuntimeState,
  graph: RuntimeGraph,
  observe$: ConnectionObservation,
): ConnectionObservation {
  const resetDeadline$ = resetSignal();
  const fail$ = createConnectionFailure(context, graph);
  return command(
    async (
      { get, set },
      request: Promise<BrowserConnection | null>,
      nodes: BrowserNodes | null,
      signal: AbortSignal,
    ) => {
      const recovery = get(context.recovery$);
      const generation = get(context.generation$);
      const notification = get(context.changeNotification$)!;
      const deadlineSignal = set(resetDeadline$);
      const expired = createDeferredPromise<CdpFault>(
        { rejection: "owner" },
        deadlineSignal,
      );
      const deadline = monotonicNow() + 60_000;
      using _deadline = {
        [Symbol.dispose]() {
          if (!expired.settled()) {
            expired.reject(cancelled());
          }
          // An immediately remounted root may already own a new deadline.
          if (!deadlineSignal.aborted) {
            set(resetDeadline$);
          }
        },
      };
      setLoop(
        () => {
          if (expired.settled()) {
            return true;
          }
          if (monotonicNow() >= deadline) {
            expired.resolve(
              new CdpFault(
                "connection",
                "The browser did not become ready in time. Reconnect the browser.",
              ),
            );
            return true;
          }
          return false;
        },
        1000,
        deadlineSignal,
        { testIntervalMs: 10 },
      );
      // Every new snapshot aborts its predecessor via resetObservation$.
      const current = () => {
        return (
          !signal.aborted &&
          get(context.connection$) === request &&
          get(graph.nodes$) === nodes &&
          get(context.generation$) === generation
        );
      };
      // A change notification retires this observer, never the mounted DOM
      // lease. The independent readiness timer still bounds a silent HTTP peer.
      const timeout = await Promise.race([
        (async () => {
          // One external boundary for the supplied descriptor and its native
          // connection. Only known API/network and CDP diagnostics are eligible.
          const [result] = await Promise.allSettled([
            set(observe$, request, nodes, signal),
          ]);
          if (result.status === "rejected") {
            throwIfAbort(result.reason);
            if (
              !(result.reason instanceof CdpFault) &&
              !(result.reason instanceof ApiError) &&
              !isNetworkRequestError(result.reason)
            ) {
              throw result.reason;
            }
            if (current()) {
              set(fail$, request, result.reason, false);
            }
            return;
          }
          if (
            current() &&
            recovery &&
            get(context.recovery$) === recovery &&
            !recovery.completion.settled()
          ) {
            recovery.completion.resolve();
          }
        })(),
        expired.promise,
        notification.promise,
      ]);
      if (signal.aborted) {
        return;
      }
      if (timeout && current()) {
        // Cancel parked work before publishing expiry, including a late HTTP reply.
        set(context.resetObservation$);
        set(fail$, request, timeout, true);
      }
    },
  );
}

/** Supersession ends receipts even when visibility suspends native work. */
function createRecoverySupersession(
  context: Pick<RuntimeState, "recovery$" | "generation$">,
) {
  return command(
    (
      { get },
      request: Promise<BrowserConnection | null>,
      nodes: BrowserNodes | null,
    ) => {
      const recovery = get(context.recovery$);
      if (
        recovery &&
        !recovery.completion.settled() &&
        (recovery.request !== request ||
          recovery.nodes !== nodes ||
          recovery.generation !== get(context.generation$))
      ) {
        // A descriptor refresh continues the same recovery episode. Its
        // progress reader waits for the fresh binding before spending a retry.
        if (
          recovery.mode === "reconnect" &&
          recovery.nodes === nodes &&
          recovery.generation === get(context.generation$)
        ) {
          recovery.completion.resolve();
        } else {
          recovery.completion.reject(cancelled());
        }
      }
    },
  );
}

/** The stable real DOM owner and page lifetime settle every parked receipt. */
function createRootObservation(
  context: RuntimeState,
  graph: RuntimeGraph,
  observeConnection$: ConnectionObservation,
  mountRecovery$: Command<void, [AbortSignal]>,
) {
  const { installed$, connection$ } = context;
  const { nodes$, retireLease$ } = graph;
  // Visibility belongs to the mounted surface, independently of native leases.
  const updatePause$ = command(
    async ({ get, set }, visible: boolean, signal: AbortSignal) => {
      signal.throwIfAborted();
      const previous = get(context.paused$);
      set(context.documentHidden$, !visible);
      const paused = get(context.paused$);
      if (paused === previous) {
        return;
      }
      if (paused) {
        set(context.cancelAutomatic$);
      } else {
        set(context.resumeAutomatic$);
      }
      // Suspend the request observation, not the native owner or the caller's
      // recovery receipt. Resume rejoins that same root's readiness work.
      set(context.connectionChanged$);
      const lease = get(context.installed$);
      if (lease) {
        await set(lease.controller.pause$, paused, signal);
        if (!paused) {
          await waitForBrowserPaint(signal);
          if (get(context.installed$) === lease && !get(context.paused$)) {
            set(
              lease.controller.measure$,
              measureDisplay(lease.identity.nodes.canvas.node),
            );
          }
        }
      }
    },
  );
  const supersedeRecovery$ = createRecoverySupersession(context);
  return onRef(
    command(async ({ get, set }, root: HTMLDivElement, signal: AbortSignal) => {
      signal.throwIfAborted();
      set(context.documentHidden$, document.hidden);
      document.addEventListener(
        "visibilitychange",
        () => {
          detachBrowser(
            set(updatePause$, !document.hidden, signal),
            Reason.DomCallback,
            "browser visibility",
          );
        },
        { signal },
      );
      signal.addEventListener(
        "abort",
        () => {
          const recovery = get(context.recovery$);
          if (
            recovery &&
            root.contains(recovery.nodes.surface.node) &&
            !recovery.completion.settled()
          ) {
            recovery.completion.reject(cancelled());
          }
          set(context.resetObservation$);
          set(context.changeNotification$, null);
          const lease = get(installed$);
          if (lease && root.contains(lease.identity.nodes.surface.node)) {
            set(retireLease$, lease);
          }
          // A reopened viewer starts watching before its native connection
          // mounts. It must not observe the previous viewer's last failure.
          set(context.model.transition$, { type: "reset" });
        },
        { once: true },
      );
      set(mountRecovery$, signal);
      // Only actual mount and semantic publishers wake reconciliation. Registration
      // precedes the snapshot so notifications cannot fall between read and wait.
      while (!signal.aborted) {
        const notification = createDeferredPromise<void>(signal);
        set(context.changeNotification$, notification);
        const observation = set(context.resetObservation$, signal);
        const nodes = get(nodes$);
        const mountedNodes =
          nodes &&
          Object.values(nodes).every((mounted) => {
            return root.contains(mounted.node);
          })
            ? nodes
            : null;
        const request = get(connection$);
        set(supersedeRecovery$, request, mountedNodes);
        if (!get(context.paused$)) {
          await set(observeConnection$, request, mountedNodes, observation);
          signal.throwIfAborted();
        }
        await notification.promise;
        signal.throwIfAborted();
        if (get(context.changeNotification$) === notification) {
          set(context.changeNotification$, null);
        }
      }
    }),
  );
}

function createTabActions(context: RuntimeState, graph: RuntimeGraph) {
  const { requireController$, focus } = graph;
  const confirmLease$ = command(
    ({ set }, lease: NativeLease, signal: AbortSignal) => {
      if (set(requireController$, signal) !== lease) {
        throw cancelled();
      }
    },
  );
  const selectTab$ = command(
    async ({ set }, targetId: string, signal: AbortSignal) => {
      const lease = set(requireController$, signal);
      set(context.cancelAutomatic$);
      const token = set(focus.beginSelect$, targetId, lease, signal);
      set(context.model.selectAddress$, targetId);
      let confirmed = false;
      using _handoff = {
        [Symbol.dispose]: () => {
          if (!confirmed) {
            set(focus.cancel$, token);
            set(focus.reconcile$);
          }
        },
      };
      await set(lease.controller.selectTab$, targetId, signal);
      signal.throwIfAborted();
      set(confirmLease$, lease, signal);
      confirmed = true;
      set(focus.selected$, token);
    },
  );
  const createTab$ = command(
    async ({ set }, signal: AbortSignal): Promise<string> => {
      const lease = set(requireController$, signal);
      set(context.cancelAutomatic$);
      const creation = set(lease.controller.createTab$, signal);
      set(focus.newAddress$);
      const targetId = await creation;
      signal.throwIfAborted();
      set(confirmLease$, lease, signal);
      return targetId;
    },
  );
  const closeTab$ = command(
    async ({ set }, targetId: string, signal: AbortSignal) => {
      const lease = set(requireController$, signal);
      // Selecting a successor cancels recovery. A close can leave the selection intact.
      const token = set(focus.beginClose$, targetId, lease, signal);
      let confirmed = false;
      using _handoff = {
        [Symbol.dispose]: () => {
          if (!confirmed) {
            set(focus.cancel$, token);
            set(focus.reconcile$);
          }
        },
      };
      await set(lease.controller.closeTab$, targetId, signal);
      signal.throwIfAborted();
      set(confirmLease$, lease, signal);
      confirmed = true;
      set(focus.closed$, token);
    },
  );
  return { selectTab$, createTab$, closeTab$ };
}

function createNavigationActions(context: RuntimeState, graph: RuntimeGraph) {
  const { model } = context;
  const { requireController$ } = graph;
  const noticeState$ = state<AddressSubmitNotice | null>(null);
  const addressSubmitNotice$ = computed((get) => {
    return get(noticeState$);
  });
  const notifyAddressSubmit$ = command(
    ({ set }, kind: AddressSubmitNotice["kind"] | null) => {
      set(noticeState$, kind ? { kind } : null);
    },
  );
  const editAddress$ = command(({ set }, value: string) => {
    set(notifyAddressSubmit$, null);
    set(model.editAddress$, value);
  });
  const canSubmitAddress$ = computed((get) => {
    const lease = get(context.installed$);
    return (
      get(context.authority$) &&
      lease !== null &&
      !get(lease.controller.creatingTab$) &&
      get(graph.selectedInput$) !== null &&
      get(model.controls$).streaming &&
      get(model.addressTargetMatches$)
    );
  });
  const execute$ = command(
    async (
      { get, set },
      lease: NativeLease,
      action: BrowserNavigationAction,
      signal: AbortSignal,
    ): Promise<NavigationReceipt> => {
      if (action !== "submit-address" && action !== "complete-address") {
        return await set(lease.controller.navigate$, action, signal);
      }
      const scope = get(lease.controller.navigationScope$);
      if (!scope) {
        throw cancelled();
      }
      const url = addressBarDestination(
        get(model.address$),
        action === "complete-address",
      );
      if (!url) {
        throw new NavigationFault(
          scope,
          new CdpFault("input", "Enter a valid page address."),
        );
      }
      const submission = set(model.prepareAddress$, scope);
      const receipt = await set(lease.controller.navigate$, { url }, signal);
      set(model.acceptAddress$, submission, receipt);
      return receipt;
    },
  );
  const navigate$ = command(
    async (
      { get, set },
      action: BrowserNavigationAction,
      signal: AbortSignal,
    ): Promise<NavigationReceipt> => {
      signal.throwIfAborted();
      if (action === "submit-address" || action === "complete-address") {
        if (!get(canSubmitAddress$)) {
          set(notifyAddressSubmit$, "preparing");
          return { kind: "unavailable" };
        }
        set(notifyAddressSubmit$, null);
      }
      const lease = set(requireController$, signal);
      const receipt = await set(execute$, lease, action, signal);
      signal.throwIfAborted();
      return receipt;
    },
  );
  return {
    navigate$,
    editAddress$,
    canSubmitAddress$,
    addressSubmitNotice$,
    notifyAddressSubmit$,
  };
}

function createImageRecoveryAttempt(
  context: RuntimeState,
  graph: RuntimeGraph,
) {
  return command(async ({ get, set }, signal: AbortSignal) => {
    const lease = set(graph.requireController$, signal);
    const notification = get(context.changeNotification$);
    if (!notification) {
      throw cancelled();
    }
    // Revalidation revokes the old presentation immediately. Continue waiting
    // on the model for its replacement, even while the old wire drains.
    await Promise.race([
      set(lease.controller.retryImage$, signal),
      notification.promise,
    ]);
    signal.throwIfAborted();
  });
}

function createConfigurationActions(
  context: RuntimeState,
  graph: RuntimeGraph,
  reloadConnection$: Command<void, []>,
) {
  const {
    model,
    connection$,
    generation$,
    installed$,
    authority$,
    recovery$,
    resetRecovery$,
  } = context;
  const { requireController$, nodes$, native } = graph;
  const waitForRecovery$ = command(
    async (
      { get, set },
      mode: RecoveryAttempt["mode"],
      signal: AbortSignal,
    ) => {
      signal.throwIfAborted();
      const nodes = get(nodes$);
      if (!nodes) {
        throw cancelled();
      }
      const operation = set(resetRecovery$, signal);
      const recovery: RecoveryAttempt = {
        mode,
        request: get(connection$),
        generation: get(generation$),
        nodes,
        completion: createDeferredPromise<void>(
          { rejection: "owner" },
          operation,
        ),
      };
      set(recovery$, recovery);
      using _recovery = {
        [Symbol.dispose]: () => {
          if (get(recovery$) === recovery) {
            set(recovery$, null);
          }
          if (!recovery.completion.settled()) {
            recovery.completion.reject(cancelled());
          }
        },
      };
      set(context.connectionChanged$);
      await recovery.completion.promise;
      signal.throwIfAborted();
      operation.throwIfAborted();
    },
  );
  const reconnect$ = command(async ({ get, set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    if (!get(nodes$)) {
      throw cancelled();
    }
    const lease = get(installed$);
    if (
      !get(authority$) ||
      !lease ||
      !get(lease.controller.canRetryDiscovery$)
    ) {
      set(generation$, (value) => {
        return value + 1;
      });
    }
    set(reloadConnection$);
    await set(waitForRecovery$, "reconnect", signal);
  });
  const retryImage$ = createImageRecoveryAttempt(context, graph);
  const changeCapture$ = command(
    async ({ set }, options: ViewerCaptureOptions, signal: AbortSignal) => {
      const lease = set(requireController$, signal);
      await set(lease.controller.changeCapture$, options, signal);
    },
  );
  const changeTransport$ = command(
    async ({ get, set }, transport: ViewerTransport, signal: AbortSignal) => {
      set(requireController$, signal);
      if (transport !== "shared" && transport !== "split") {
        throw new CdpFault("configuration", "The transport mode is invalid.");
      }
      if (transport === get(model.transport$)) {
        return;
      }
      set(context.beginAcquisition$);
      set(model.setTransport$, transport);
      set(generation$, (value) => {
        return value + 1;
      });
      await set(waitForRecovery$, "transport", signal);
    },
  );
  const changeWindowSizeSync$ = command(
    async ({ set }, mode: WindowSizeSync, signal: AbortSignal) => {
      const lease = set(requireController$, signal);
      return await set(lease.controller.changeWindowSizeSync$, mode, signal);
    },
  );
  const syncDisplay$ = command(async ({ set }, signal: AbortSignal) => {
    const lease = set(requireController$, signal);
    await set(lease.controller.syncDisplay$, signal);
  });
  const copyClipboard$ = command(({ set }, signal: AbortSignal) => {
    set(requireController$, signal);
    // Preserve synchronous clipboard acquisition in the original user gesture.
    return set(native.copyClipboard$, signal);
  });
  return {
    reconnect$,
    retryImage$,
    changeCapture$,
    changeTransport$,
    changeWindowSizeSync$,
    syncDisplay$,
    copyClipboard$,
  };
}

function createViewPredicates(
  controls$: BrowserSignals["controls$"],
  presentation$: BrowserSignals["presentation$"],
) {
  const tabsDisabled$ = computed((get) => {
    return get(controls$).tabsDisabled;
  });
  const canMutateTabs$ = computed((get) => {
    return get(controls$).canMutateTabs;
  });
  const canCreateTab$ = computed((get) => {
    return get(controls$).canCreate;
  });
  const canvasVisible$ = computed((get) => {
    const presentation = get(presentation$);
    return (
      presentation.status === "streaming" ||
      presentation.retainedFrame ||
      presentation.loadingPreview
    );
  });
  const contentVisible$ = computed((get) => {
    const presentation = get(presentation$);
    return (
      presentation.status === "streaming" ||
      presentation.loadingPreview ||
      presentation.blank
    );
  });
  const showBlankPage$ = computed((get) => {
    return get(presentation$).blank;
  });
  return {
    tabsDisabled$,
    canMutateTabs$,
    canCreateTab$,
    canvasVisible$,
    contentVisible$,
    showBlankPage$,
  };
}

function createPresentation(context: RuntimeState, graph: RuntimeGraph) {
  const { installed$, authority$, pending$, model } = context;
  const retainedFrame$ = computed((get) => {
    const frame = get(context.presentedFrame$);
    if (
      !frame ||
      get(context.paused$) ||
      frame.identity.nodes.canvas !== get(graph.canvas.mounted$)
    ) {
      return false;
    }
    const connection = get(context.liveConnection$);
    const restoration = get(context.recoveryTarget$);
    const targetId =
      get(model.snapshot$).selectedTargetId ?? restoration?.targetId;
    return (
      frame.targetId === targetId &&
      (connection
        ? sameRecoveryBinding(frame.identity.connection, connection)
        : restoration !== null &&
          sameRecoveryBinding(frame.identity.connection, restoration.binding))
    );
  });
  const display$ = computed((get) => {
    const lease = get(installed$);
    return lease
      ? get(lease.controller.display$)
      : { ready: false, pending: false };
  });
  const controls$ = computed((get) => {
    const controls = get(model.controls$);
    const lease = get(installed$);
    const authorized = get(authority$) && lease !== null;
    const creating = lease !== null && get(lease.controller.creatingTab$);
    const inputReady = get(graph.selectedInput$) !== null;
    return {
      ...controls,
      streaming: authorized && !creating && inputReady && controls.streaming,
      recovery: !get(context.paused$) && !get(pending$) && controls.recovery,
      showRecovery:
        !get(context.paused$) && !get(pending$) && controls.showRecovery,
      showEmptyCreate: authorized && controls.showEmptyCreate,
      canMutateTabs: authorized && controls.canMutateTabs,
      canCreate: authorized && controls.canCreate,
      tabsDisabled: !authorized || controls.tabsDisabled,
      canSyncDisplay:
        authorized && controls.canSyncDisplay && get(display$).ready,
      canReload:
        authorized && !get(pending$) && get(lease.controller.canReload$),
      showImageRetry: !get(pending$) && controls.showImageRetry,
      canRetryImage: authorized && controls.canRetryImage,
    };
  });
  const recovering$ = computed((get) => {
    return get(controls$).recovery;
  });
  const streaming$ = computed((get) => {
    return get(controls$).streaming;
  });
  const presentation$ = computed((get) => {
    if (get(context.paused$)) {
      return {
        status: "paused" as const,
        error: null,
        loadingPreview: false,
        retainedFrame: false,
        blank: false,
      };
    }
    if (get(pending$)) {
      return {
        status: "connecting" as const,
        error: null,
        loadingPreview: false,
        retainedFrame: get(retainedFrame$),
        blank: false,
      };
    }
    const presentation = get(model.presentation$);
    const lease = get(installed$);
    return {
      ...presentation,
      retainedFrame: get(retainedFrame$),
      blank:
        get(authority$) &&
        lease !== null &&
        !get(model.imageRecovery$) &&
        !get(model.controls$).recovery &&
        presentation.status !== "paused" &&
        (presentation.blank || get(lease.controller.creatingTab$)),
    };
  });
  const navigation$ = computed((get) => {
    const lease = get(installed$);
    return get(authority$) && lease ? get(lease.controller.navigation$) : null;
  });
  const history$ = computed(async (get) => {
    const lease = get(installed$);
    return get(authority$) && lease
      ? await get(lease.controller.history$)
      : null;
  });
  const navigationScope$ = computed((get) => {
    const lease = get(installed$);
    return get(authority$) && lease
      ? get(lease.controller.navigationScope$)
      : null;
  });
  const displayRecovery$ = computed((get) => {
    const lease = get(installed$);
    return get(authority$) && lease
      ? get(lease.controller.displayRecovery$)
      : null;
  });
  return {
    display$,
    controls$,
    recovering$,
    streaming$,
    presentation$,
    ...createViewPredicates(controls$, presentation$),
    navigation$,
    history$,
    navigationScope$,
    displayRecovery$,
  };
}

/** Application layout commands name their change; no observer infers it later. */
function createLayoutSync(
  context: RuntimeState,
  syncTabs$: Command<void, [motion?: TabStripMotion | null]>,
) {
  const { installed$ } = context;
  return command(({ get, set }, motion?: TabStripMotion | null) => {
    set(syncTabs$, motion);
    set(context.frameRate.syncPosition$);
    const lease = get(installed$);
    if (lease) {
      set(
        lease.controller.measure$,
        measureDisplay(lease.identity.nodes.canvas.node),
      );
    }
  });
}

function createRuntimeRecovery(
  context: RuntimeState,
  graph: RuntimeGraph,
  actions: ReturnType<typeof createConfigurationActions>,
) {
  const view$ = computed((get): RecoveryView => {
    const lease = get(context.installed$);
    const controls = get(context.model.controls$);
    const snapshot = get(context.model.snapshot$);
    const authorized = get(context.authority$) && lease !== null;
    return {
      ...get(graph.recoveryScope$),
      paused: get(context.paused$),
      pending: get(context.pending$),
      retiredFailure: get(context.retiredFailure$),
      authorized,
      connected: lease !== null && get(lease.controller.connected$),
      usable:
        authorized &&
        ((controls.streaming && get(graph.selectedInput$) !== null) ||
          (get(context.model.empty$) && get(lease.controller.canCreate$))),
      snapshot,
      image: get(context.model.imageRecovery$),
    };
  });
  return createViewerRecovery({
    view$,
    reset$: context.resetAutomatic$,
    observer$: context.recoveryObserver$,
    reported$: context.recoveryReports$,
    notify$: context.recoveryChanged$,
    restoration$: context.recoveryTarget$,
    reconnect$: actions.reconnect$,
    retryImage$: actions.retryImage$,
  });
}

/** Compose private graphs in the existing App Store; expose only the public API. */
export function createBrowserRuntime(
  connection$: Computed<Promise<BrowserConnection | null>>,
  reloadConnection$: Command<void, []>,
  onPageInput$?: Command<void, []>,
): BrowserSignals {
  const atoms: RuntimeAtoms = {
    installed$: state(null),
    presentedFrame$: state(null),
    retiring$: state(new Set()),
    recoveryObserver$: state(null),
    recoveryReports$: state(null),
    // Functions written directly to state are updaters, not stored callbacks.
    toolbarNotification$: state(null),
    confirmedRequest$: state(undefined),
    liveConnection$: state(null),
    generation$: state(0),
    recovery$: state(null),
    documentHidden$: state(document.hidden),
    changeNotification$: state(null),
    recoveryTarget$: state(null),
  };
  const context = { ...atoms, ...createRuntimeSignals(connection$, atoms) };
  const graph = createDOMGraph(context, onPageInput$);
  const lifecycle = createNativeLifecycle(context, graph);
  const tabStripNodes$ = computed((get) => {
    const toolbar = get(graph.toolbar.mounted$)?.node;
    const tabs = get(graph.tabs.mounted$)?.node;
    return toolbar && tabs ? { toolbar, tabs } : null;
  });
  const tabStrip = createTabStripLayout(
    tabStripNodes$,
    context.model.resizeTabs$,
  );
  const surface$ = onRef(
    command(({ set }, node: HTMLDivElement, signal: AbortSignal) => {
      set(graph.surface.mount$, node, signal);
      set(tabStrip.mount$, signal);
    }),
  );
  const tabActions = createTabActions(context, graph);
  const navigationActions = createNavigationActions(context, graph);
  const addressRef$ = onRef(
    command(({ set }, node: HTMLInputElement, signal: AbortSignal) => {
      // A remounted field must not replay feedback from an earlier interaction.
      set(navigationActions.notifyAddressSubmit$, null);
      set(graph.address.mount$, node, signal);
    }),
  );
  const configurationActions = createConfigurationActions(
    context,
    graph,
    reloadConnection$,
  );
  const recovery = createRuntimeRecovery(context, graph, configurationActions);
  const observers = createConnectionObservers(
    context,
    graph,
    lifecycle,
    recovery.mount$,
  );
  const presentation = createPresentation(context, graph);
  const { model } = context;
  const measureInitialDisplay$ = command(({ get }) => {
    if (get(model.windowSizeSync$) === "off") {
      return null;
    }
    const canvas = get(graph.canvas.mounted$);
    const size = canvas ? measureDisplay(canvas.node) : null;
    if (!size) {
      return null;
    }
    const { width, height, dpr } = constrainDisplay(size);
    return { width, height, dpr };
  });
  return {
    tabs$: model.tabs$,
    selectedTabId$: model.selectedTabId$,
    address$: model.address$,
    imageRecovery$: model.imageRecovery$,
    capture$: model.capture$,
    quality: createCaptureQualitySignals(
      model.capture$,
      configurationActions.changeCapture$,
    ),
    frameRate: context.frameRate,
    transport$: model.transport$,
    windowSizeSync$: model.windowSizeSync$,
    clipboardRecovery$: graph.native.recovery$,
    proxyType$: graph.native.proxyType$,
    tabLayout$: model.tabLayout$,
    rejectFavicon$: model.rejectFavicon$,
    resetAddress$: model.resetAddress$,
    beginAddressEdit$: model.beginAddressEdit$,
    blurAddress$: model.blurAddress$,
    dismissClipboardRecovery$: graph.native.dismissClipboard$,
    ...tabActions,
    ...navigationActions,
    ...configurationActions,
    reconnect$: recovery.reconnect$,
    retryImage$: recovery.retryImage$,
    recoveryOperation$: recovery.operation$,
    ...presentation,
    connectionChanged$: context.connectionChanged$,
    syncLayout$: createLayoutSync(context, tabStrip.sync$),
    measureInitialDisplay$,
    refs: {
      root$: observers.root$,
      canvas$: graph.canvas.ref$,
      input$: graph.inputNode.ref$,
      toolbar$: graph.toolbar.ref$,
      toolbarActions$: tabStrip.actionsRef$,
      tabs$: graph.tabs.ref$,
      address$: addressRef$,
      surface$,
    },
  };
}
