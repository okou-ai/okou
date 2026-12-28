import {
  command,
  computed,
  state,
  type Command,
  type Computed,
  type State,
} from "ccstate";
import type { Protocol } from "devtools-protocol";
import { detach, Reason, resetSignal } from "../../utils.ts";
import type { CdpClient, CdpEvent } from "../cdp/client.ts";
import { CdpFault, isRecord, requestDetails } from "../cdp/errors.ts";
import type { NavigationAction, NavigationReceipt } from "../viewer/types.ts";
import type { DisplayViewport } from "../display/viewport.ts";
import { NavigationFault } from "../navigation/action.ts";
import type { NavigationData } from "../navigation/data.ts";
import { NativeNavigationFault } from "../navigation/rejection.ts";
import type { EditingContext, NativeInputHost } from "./port.ts";
import type { InputGeometry, Point } from "../display/geometry.ts";
import { navigationAddress } from "./address.ts";
import { createInputEffects, type InputEffects } from "./effects.ts";
import {
  createInputLifecycle,
  type InputLifecycle,
  type InputOwner,
  type InputStop,
  type InputTransition,
} from "./lifecycle.ts";
import { createInputQueue, type InputJob } from "./queue.ts";
import { createSelectionReader, type SelectionResult } from "./selection.ts";

type Mouse = Protocol.Input.DispatchMouseEventRequest;
type Key = Protocol.Input.DispatchKeyEventRequest;
type PointerDetails = Pick<
  Mouse,
  "button" | "buttons" | "clickCount" | "modifiers" | "deltaX" | "deltaY"
>;
interface PointerJob {
  readonly type: Mouse["type"];
  readonly point: Point;
  readonly details: PointerDetails;
}

const caretPosition = `(() => {
  let doc = document, ox = 0, oy = 0;
  for (let depth = 0; depth < 8; depth++) {
    let e = doc.activeElement;
    while (e?.shadowRoot?.activeElement) e = e.shadowRoot.activeElement;
    if (!e) return null;
    if (['iframe','frame'].includes(e.localName)) {
      let inner;
      try { inner = e.contentDocument; } catch { return null; }
      if (!inner) return null;
      const rect = e.getBoundingClientRect();
      ox += rect.left + e.clientLeft; oy += rect.top + e.clientTop;
      doc = inner; continue;
    }
    if (e.disabled || e.readOnly || !(e.isContentEditable || e.localName === 'textarea' ||
        (e.localName === 'input' && ['text','search','email','url','tel','password','number'].includes(e.type)))) return null;
    const rect = e.getBoundingClientRect();
    let x = rect.left + 4, y = rect.top + Math.min(rect.height, 20);
    const selection = doc.getSelection();
    if (e.isContentEditable && selection?.rangeCount && e.contains(selection.anchorNode)) {
      const range = selection.getRangeAt(0).cloneRange(); range.collapse(false);
      const caret = range.getBoundingClientRect();
      if (caret.height) { x = caret.left; y = caret.bottom; }
    }
    const viewport = window.visualViewport;
    // Shadow hosts participate in inheritance; an empty lang stops it.
    let languageRoot = e, lang = '';
    while (languageRoot) {
      const source = languageRoot.closest('[lang]');
      if (source) { lang = source.getAttribute('lang'); break; }
      const root = languageRoot.getRootNode();
      languageRoot = root instanceof doc.defaultView.ShadowRoot ? root.host : null;
    }
    const type = e.localName === 'input' ? e.type : e.localName;
    const editing = {
      type,
      multiline: e.localName === 'textarea' || e.isContentEditable,
      inputMode: e.inputMode,
      enterKeyHint: e.enterKeyHint,
      autoCapitalize: e.autocapitalize || e.form?.autocapitalize || '',
      lang
    };
    return { x: x + ox, y: y + oy,
      width: viewport?.width ?? innerWidth, height: viewport?.height ?? innerHeight,
      offsetX: viewport?.offsetLeft ?? 0, offsetY: viewport?.offsetTop ?? 0, editing };
  }
  return null;
})()`;

interface SessionConnection {
  readonly client: CdpClient;
  readonly sessionId: string;
}

interface SessionContext extends SessionConnection {
  readonly admitted$: Computed<boolean>;
  readonly geometry: DisplayViewport;
  readonly nativeHost: NativeInputHost;
  readonly navigation: NavigationData;
  readonly lifecycle: InputLifecycle;
  readonly effects: InputEffects;
  readonly lifetime$: State<object | null>;
  readonly resetScope$: ReturnType<typeof resetSignal>;
  readonly retiring$: State<boolean>;
  readonly navigationGate$: State<object | null>;
  readonly internalError$: State<CdpFault | null>;
  readonly internalCaret$: State<Point | null>;
  readonly internalEditing$: State<EditingContext | null>;
  readonly internalTransition$: State<{
    id: number;
    reason: InputTransition;
  } | null>;
  readonly clipboardVersion$: State<number>;
  readonly frameId$: NavigationData["frameId$"];
  readonly contextId$: State<number | null>;
  readonly preeditSupported$: State<boolean>;
  readonly caretJob$: State<InputJob | null>;
  readonly caretReading$: State<boolean>;
  readonly caretVersion$: State<number>;
}

function createSessionSelectors(context: SessionContext) {
  const {
    admitted$,
    lifecycle,
    lifetime$,
    retiring$,
    navigationGate$,
    internalError$,
    internalCaret$,
    internalEditing$,
    internalTransition$,
    clipboardVersion$,
  } = context;
  const available$ = computed((get) => {
    return get(lifecycle.available$);
  });
  const accepting$ = computed((get) => {
    return (
      get(available$) &&
      !get(retiring$) &&
      !get(navigationGate$) &&
      get(admitted$) &&
      get(lifetime$) !== null
    );
  });
  const owner$ = computed((get) => {
    return get(accepting$) ? get(lifecycle.owner$) : null;
  });
  const error$ = computed((get) => {
    return get(internalError$);
  });
  const caret$ = computed((get) => {
    return get(internalCaret$);
  });
  const editing$ = computed((get) => {
    return get(internalEditing$);
  });
  const transition$ = computed((get) => {
    return get(internalTransition$);
  });
  const clipboardEpoch$ = computed((get) => {
    return get(clipboardVersion$);
  });

  return {
    available$,
    accepting$,
    owner$,
    error$,
    caret$,
    editing$,
    transition$,
    clipboardEpoch$,
  };
}
type SessionBase = SessionContext &
  ReturnType<typeof createSessionSelectors> & {
    readonly queue: ReturnType<typeof createInputQueue>;
    readonly selectionReader: ReturnType<typeof createSelectionReader>;
  };
type SessionObservations = SessionBase &
  ReturnType<typeof createSessionInvalidation> &
  ReturnType<typeof createCaretObservation>;
type SessionActions = SessionObservations &
  ReturnType<typeof createSessionTransitions>;

function createSessionInvalidation(graph: SessionBase) {
  const {
    caretJob$,
    caretVersion$,
    clipboardVersion$,
    effects,
    internalCaret$,
    internalEditing$,
    nativeHost,
  } = graph;
  const invalidateClipboard$ = command(({ set }) => {
    set(clipboardVersion$, (value) => {
      return value + 1;
    });
    set(nativeHost.synchronize$);
  });
  const invalidateCaret$ = command(({ set }, notify = true) => {
    set(caretVersion$, (value) => {
      return value + 1;
    });
    set(caretJob$, null);
    set(internalCaret$, null);
    set(internalEditing$, null);
    if (notify) {
      set(nativeHost.synchronize$);
    }
  });
  const cancelComposition$ = command(({ set }) => {
    set(effects.notify$, {
      method: "Input.imeSetComposition",
      params: { text: "", selectionStart: 0, selectionEnd: 0 },
    });
  });
  return { invalidateClipboard$, invalidateCaret$, cancelComposition$ };
}

function createCaretObservation(
  graph: SessionBase & ReturnType<typeof createSessionInvalidation>,
) {
  const {
    available$,
    caretJob$,
    caretReading$,
    caretVersion$,
    internalCaret$,
    internalEditing$,
    lifecycle,
    queue,
  } = graph;
  const readCaret$ = command(
    async (
      { set },
      job: InputJob,
      signal: AbortSignal,
    ): Promise<{ caret: Point; editing: EditingContext } | null> => {
      const result = await set(
        queue.caret$,
        job,
        {
          expression: caretPosition,
          returnByValue: true,
        },
        signal,
      );
      signal.throwIfAborted();
      if (result instanceof CdpFault) {
        // A rejected caret probe invalidates both keyboard hints.
        return null;
      }
      const value: unknown = result.result.value;
      if (
        result.exceptionDetails ||
        !isRecord(value) ||
        typeof value.x !== "number" ||
        typeof value.y !== "number" ||
        typeof value.width !== "number" ||
        value.width <= 0 ||
        typeof value.height !== "number" ||
        value.height <= 0 ||
        typeof value.offsetX !== "number" ||
        typeof value.offsetY !== "number" ||
        ![
          value.x,
          value.y,
          value.width,
          value.height,
          value.offsetX,
          value.offsetY,
        ].every(Number.isFinite)
      ) {
        return null;
      }
      const editing = value.editing;
      if (
        !isRecord(editing) ||
        typeof editing.type !== "string" ||
        typeof editing.multiline !== "boolean" ||
        typeof editing.inputMode !== "string" ||
        typeof editing.enterKeyHint !== "string" ||
        typeof editing.autoCapitalize !== "string" ||
        typeof editing.lang !== "string"
      ) {
        return null;
      }
      return {
        caret: {
          x: Math.max(0, Math.min(1, (value.x - value.offsetX) / value.width)),
          y: Math.max(0, Math.min(1, (value.y - value.offsetY) / value.height)),
        },
        editing: {
          type: editing.type,
          multiline: editing.multiline,
          inputMode: editing.inputMode,
          enterKeyHint: editing.enterKeyHint,
          autoCapitalize: editing.autoCapitalize,
          lang: editing.lang,
        },
      };
    },
  );
  const drainCaret$ = command(async ({ get, set }, signal: AbortSignal) => {
    if (get(caretReading$)) {
      return;
    }
    set(caretReading$, true);
    using _caret = {
      [Symbol.dispose]: () => {
        set(caretReading$, false);
      },
    };
    while (get(caretJob$) && get(available$)) {
      const job = get(caretJob$)!;
      const version = get(caretVersion$);
      set(caretJob$, null);
      const observation = await set(readCaret$, job, signal);
      signal.throwIfAborted();
      if (version === get(caretVersion$) && set(lifecycle.owns$, job.owner)) {
        set(internalCaret$, observation?.caret ?? null);
        set(internalEditing$, observation?.editing ?? null);
        set(graph.nativeHost.synchronize$);
      }
    }
  });
  const refreshCaret$ = command(({ get, set }, job: InputJob) => {
    set(caretVersion$, (value) => {
      return value + 1;
    });
    set(caretJob$, job);
    if (!get(caretReading$)) {
      detach(
        set(drainCaret$, graph.client.signal),
        Reason.DomCallback,
        "browser caret observation",
      );
    }
  });

  return { refreshCaret$ };
}

function createSessionTransitions(graph: SessionObservations) {
  const {
    cancelComposition$,
    clipboardVersion$,
    effects,
    geometry,
    nativeHost,
    internalError$,
    internalTransition$,
    invalidateCaret$,
    lifecycle,
    queue,
  } = graph;
  const transitionInput$: Command<InputOwner | null, [InputTransition]> =
    command(({ get, set }, reason: InputTransition) => {
      const cleanup = set(lifecycle.transition$, reason);
      if (!cleanup) {
        return null;
      }
      const successor = get(lifecycle.owner$);
      // A blur invalidates in-flight copies but retains the already recovered text.
      set(clipboardVersion$, (value) => {
        return value + 1;
      });
      if (reason !== "blur" && reason !== "failed") {
        set(geometry.invalidate$);
      }
      set(invalidateCaret$, false);
      set(queue.clear$);
      if (cleanup.composition) {
        set(cancelComposition$);
      }
      for (const key of cleanup.keys) {
        set(effects.notify$, {
          method: "Input.dispatchKeyEvent",
          params: { ...key, type: "keyUp", modifiers: 0 },
        });
      }
      for (const button of cleanup.buttons) {
        set(effects.notify$, {
          method: "Input.dispatchMouseEvent",
          params: {
            type: "mouseReleased",
            ...cleanup.point,
            button,
            buttons: 0,
          },
        });
      }
      set(internalTransition$, {
        id: (get(internalTransition$)?.id ?? 0) + 1,
        reason,
      });
      set(nativeHost.synchronize$);
      return set(lifecycle.owns$, successor) ? successor : null;
    });

  const failed$: Command<void, [unknown?]> = command(
    ({ set }, error?: unknown) => {
      set(transitionInput$, "failed");
      set(
        internalError$,
        error instanceof CdpFault && error.kind === "input"
          ? error
          : new CdpFault(
              "input",
              "Remote input could not be completed. Unsent input was discarded; it will not be replayed.",
              undefined,
              requestDetails(error),
            ),
      );
    },
  );
  return { transitionInput$, failed$ };
}

function createSessionCleanup(graph: SessionActions) {
  const {
    available$,
    effects,
    navigation,
    nativeHost,
    lifetime$,
    navigationGate$,
    queue,
    resetScope$,
    retiring$,
    transitionInput$,
  } = graph;
  const revoke$ = command(({ get, set }) => {
    if (!get(available$)) {
      return;
    }
    // Authority may already be false. Cleanup belongs to the original session,
    // not to the currently admitted input capability or the CDP connection.
    set(navigationGate$, null);
    set(transitionInput$, "blur");
  });
  const drainInput$ = command(
    async ({ set }, signal: AbortSignal): Promise<void> => {
      await set(queue.drain$);
      signal.throwIfAborted();
      await set(effects.drain$);
      signal.throwIfAborted();
    },
  );
  const settleInput$ = command(
    async ({ set }, signal: AbortSignal): Promise<void> => {
      await set(queue.settle$);
      signal.throwIfAborted();
      await set(effects.completion$, "suspension");
      signal.throwIfAborted();
    },
  );
  const suspendReceipt$ = command(
    async ({ get, set }, signal: AbortSignal): Promise<CdpFault | void> => {
      signal.throwIfAborted();
      if (!get(available$)) {
        return new CdpFault("input", "Input cleanup is unavailable.");
      }
      set(revoke$);
      await set(queue.settle$);
      signal.throwIfAborted();
      return set(effects.suspension$);
    },
  );
  const suspend$ = command(async ({ set }, signal: AbortSignal) => {
    const fault = await set(suspendReceipt$, signal);
    signal.throwIfAborted();
    if (fault) {
      throw fault;
    }
  });
  const dispose$ = command(({ get, set }, reason: InputStop = "disposed") => {
    if (!get(available$)) {
      return;
    }
    set(lifetime$, null);
    set(transitionInput$, reason);
    set(navigation.dispose$);
    set(navigationGate$, null);
    set(resetScope$);
    set(nativeHost.synchronize$);
  });
  const retireCleanup$ = command(
    async (
      { set },
      reason: Exclude<InputStop, "disconnected">,
      signal: AbortSignal,
    ): Promise<void> => {
      // Even a failed drain must revoke the original owner and join its releases.
      await using _retirement = {
        async [Symbol.asyncDispose]() {
          set(dispose$, reason);
          if (!signal.aborted) {
            await set(effects.completion$, "retirement");
            signal.throwIfAborted();
          }
        },
      };
      await set(queue.settle$);
      signal.throwIfAborted();
    },
  );
  const retire$ = command(
    async (
      { get, set },
      reason: Exclude<InputStop, "disconnected">,
      signal: AbortSignal,
    ): Promise<void> => {
      // Admission closes before callbacks/native blur can reenter this graph.
      if (!get(retiring$)) {
        set(retiring$, true);
        set(transitionInput$, "blur");
      }
      await set(retireCleanup$, reason, graph.client.signal);
      signal.throwIfAborted();
    },
  );

  return {
    revoke$,
    suspend$,
    suspendReceipt$,
    drain$: drainInput$,
    settle$: settleInput$,
    dispose$,
    retire$,
  };
}

function createSessionReadiness(
  graph: SessionActions & ReturnType<typeof createSessionCleanup>,
) {
  const {
    accepting$,
    available$,
    client,
    dispose$,
    geometry,
    navigation,
    nativeHost,
    lifecycle,
    lifetime$,
    queue,
    refreshCaret$,
    resetScope$,
    retiring$,
    sessionId,
    transitionInput$,
  } = graph;
  const start$ = command(
    async ({ get, set }, signal: AbortSignal): Promise<void> => {
      signal.throwIfAborted();
      if (!get(available$) || get(retiring$)) {
        throw new CdpFault("input", "Input is unavailable.");
      }
      if (get(lifetime$)) {
        throw new CdpFault("input", "Input is already initialized.");
      }
      const scope = set(resetScope$, signal);
      const lifetime = Object.freeze({});
      set(lifetime$, lifetime);
      set(nativeHost.synchronize$);
      scope.addEventListener(
        "abort",
        () => {
          set(dispose$, "disposed");
        },
        { once: true },
      );
      const revision = get(geometry.revision$);
      const [, metrics] = await Promise.all([
        set(navigation.start$, scope),
        client.request(
          "Page.getLayoutMetrics",
          undefined,
          sessionId,
          undefined,
          scope,
        ),
      ]);
      signal.throwIfAborted();
      scope.throwIfAborted();
      if (!get(available$)) {
        return;
      }
      set(geometry.read$, metrics, revision);
      await client.request(
        "Runtime.enable",
        undefined,
        sessionId,
        undefined,
        scope,
      );
      signal.throwIfAborted();
      scope.throwIfAborted();
    },
  );
  const focus$ = command(
    ({ get, set }, owner: InputOwner = get(lifecycle.owner$)) => {
      if (get(accepting$) && set(lifecycle.owns$, owner)) {
        set(refreshCaret$, set(queue.capture$, owner));
      }
    },
  );
  const blur$ = command(
    (
      { get, set },
      owner: InputOwner = get(lifecycle.owner$),
    ): InputOwner | null => {
      return get(accepting$) && set(lifecycle.owns$, owner)
        ? set(transitionInput$, "blur")
        : null;
    },
  );
  const checkOwner$ = command(({ get, set }, owner: InputOwner) => {
    if (!get(accepting$) || !set(lifecycle.owns$, owner)) {
      throw new DOMException("Input cancelled", "AbortError");
    }
  });
  const awaitOwnerCompletion$ = command(
    async ({ set }, owner: InputOwner, signal: AbortSignal): Promise<void> => {
      set(checkOwner$, owner);
      await set(queue.completion$, owner);
      signal.throwIfAborted();
      set(checkOwner$, owner);
    },
  );
  const completion$ = command(({ set }, owner: InputOwner): Promise<void> => {
    return set(awaitOwnerCompletion$, owner, graph.client.signal);
  });
  return { start$, focus$, blur$, completion$ };
}

function createSessionFrameObservation(graph: SessionActions) {
  const { contextId$, frameId$ } = graph;
  return command(({ get, set }, event: CdpEvent): boolean => {
    const { method, params } = event;
    if (
      method === "Runtime.executionContextCreated" &&
      isRecord(params.context)
    ) {
      const context = params.context;
      if (
        typeof context.id === "number" &&
        isRecord(context.auxData) &&
        context.auxData.isDefault === true &&
        context.auxData.frameId === get(frameId$)
      ) {
        set(contextId$, context.id);
      }
    }
    const mainNavigation =
      method === "Page.frameNavigated" &&
      isRecord(params.frame) &&
      !params.frame.parentId;
    return mainNavigation;
  });
}

function createSessionEvents(graph: SessionActions) {
  const observeFrame$ = createSessionFrameObservation(graph);
  const {
    available$,
    contextId$,
    frameId$,
    navigation,
    invalidateClipboard$,
    sessionId,
    transitionInput$,
  } = graph;
  const event$ = command(({ get, set }, event: CdpEvent) => {
    if (!get(available$) || event.sessionId !== sessionId) {
      return;
    }
    set(navigation.event$, event);
    const { method, params } = event;
    if (
      [
        "Page.frameNavigated",
        "Page.frameStartedNavigating",
        "Page.frameDetached",
        "Page.navigatedWithinDocument",
        "Runtime.executionContextDestroyed",
        "Runtime.executionContextsCleared",
      ].includes(method)
    ) {
      set(invalidateClipboard$);
    }
    const mainNavigation = set(observeFrame$, event);
    const mainFrameEvent = params.frameId === get(frameId$);
    const mainNavigating =
      mainFrameEvent && method === "Page.frameStartedNavigating";
    const sameDocument =
      mainFrameEvent && method === "Page.navigatedWithinDocument";
    if (
      mainNavigation ||
      mainNavigating ||
      sameDocument ||
      method === "Runtime.executionContextsCleared" ||
      (method === "Runtime.executionContextDestroyed" &&
        params.executionContextId === get(contextId$))
    ) {
      set(
        transitionInput$,
        mainNavigating
          ? "navigation-started"
          : sameDocument
            ? "same-document"
            : "document-lost",
      );
    }
  });

  return { event$ };
}

function createPointerFallback(graph: SessionObservations) {
  const { lifecycle, queue } = graph;
  return command(({ set }, job: InputJob) => {
    const { type, details } = job.data as PointerJob;
    if (type === "mouseReleased" && details.button) {
      const pressed = set(lifecycle.pressedButton$, job.owner, details.button);
      if (pressed) {
        set(
          queue.dispatch$,
          job,
          {
            method: "Input.dispatchMouseEvent",
            params: {
              type,
              ...pressed,
              button: details.button,
              buttons: details.buttons ?? 0,
            },
          },
          { kind: "button", button: details.button, pressed },
        );
      }
    }
  });
}

function createSessionPointer(graph: SessionObservations) {
  const releaseFallback$ = createPointerFallback(graph);
  const {
    accepting$,
    geometry,
    internalError$,
    invalidateCaret$,
    invalidateClipboard$,
    lifecycle,
    queue,
    refreshCaret$,
  } = graph;
  const pointerRun$ = command(
    async ({ get, set }, job: InputJob, signal: AbortSignal) => {
      const { type, point, details } = job.data as PointerJob;
      let inputGeometry: InputGeometry | null = get(geometry.input$);
      if (!inputGeometry && get(geometry.available$)) {
        const revision = get(geometry.revision$);
        const metrics = await set(queue.layout$, job);
        signal.throwIfAborted();
        inputGeometry = set(geometry.read$, metrics, revision);
      }
      if (
        !inputGeometry ||
        inputGeometry.revision !== get(geometry.revision$)
      ) {
        set(releaseFallback$, job);
        return;
      }
      const position = inputGeometry.position(point);
      if (type === "mousePressed") {
        set(invalidateCaret$);
      }
      set(
        lifecycle.pointer$,
        job.owner,
        position,
        type === "mousePressed" ? details.button : undefined,
      );
      const button = type === "mouseReleased" ? details.button : undefined;
      const pressed = button
        ? set(lifecycle.pressedButton$, job.owner, button)
        : undefined;
      set(internalError$, null);
      set(
        queue.dispatch$,
        job,
        {
          method: "Input.dispatchMouseEvent",
          params: {
            type,
            ...position,
            ...details,
            ...(job.wheel
              ? inputGeometry.wheel(job.wheel.deltaX, job.wheel.deltaY)
              : {}),
          },
        },
        button ? { kind: "button", button, pressed } : undefined,
      );
      if (type === "mouseReleased" && details.button) {
        set(refreshCaret$, job);
      }
    },
  );
  const pointer$ = command(
    (
      { get, set },
      type: Mouse["type"],
      point: Point,
      details: PointerDetails,
      owner: InputOwner = get(lifecycle.owner$),
    ) => {
      if (
        !get(accepting$) ||
        !set(lifecycle.owns$, owner) ||
        (!get(geometry.available$) && type !== "mouseReleased")
      ) {
        return;
      }
      if (type === "mousePressed") {
        set(invalidateClipboard$);
      }
      const data: PointerJob = { type, point, details };
      if (type === "mouseWheel") {
        set(
          queue.wheel$,
          owner,
          {
            point,
            button: details.button ?? "none",
            buttons: details.buttons ?? 0,
            modifiers: details.modifiers ?? 0,
            deltaX: details.deltaX ?? 0,
            deltaY: details.deltaY ?? 0,
          },
          pointerRun$,
          undefined,
          data,
        );
      } else {
        set(
          queue.enqueue$,
          owner,
          pointerRun$,
          type === "mouseMoved" ? details : undefined,
          undefined,
          data,
        );
      }
    },
  );
  return { pointer$ };
}

// Metadata is optional; native input follows remote focus under the current owner.
function createSessionComposition(graph: SessionActions) {
  const {
    accepting$,
    cancelComposition$,
    internalError$,
    invalidateClipboard$,
    lifecycle,
    preeditSupported$,
    queue,
    refreshCaret$,
  } = graph;
  const textRun$ = command(({ set }, job: InputJob) => {
    set(internalError$, null);
    const token = set(lifecycle.composition$, job.owner);
    set(
      queue.dispatch$,
      job,
      { method: "Input.insertText", params: { text: job.text! } },
      { kind: "composition", token },
    );
    set(refreshCaret$, job);
  });
  const text$ = command(
    ({ get, set }, text: string, owner: InputOwner = get(lifecycle.owner$)) => {
      if (!get(accepting$) || !set(lifecycle.owns$, owner)) {
        return;
      }
      set(invalidateClipboard$);
      set(queue.text$, owner, text, textRun$);
    },
  );
  const preeditRun$ = command(
    async ({ get, set }, job: InputJob, signal: AbortSignal) => {
      if (!get(preeditSupported$)) {
        return;
      }
      const value = job.preedit!;
      const token = value.text
        ? set(lifecycle.compose$, job.owner)
        : set(lifecycle.composition$, job.owner);
      using _preedit = {
        [Symbol.dispose]: () => {
          // A late preedit must be cancelled only in its original document.
          if (
            !signal.aborted &&
            !set(lifecycle.owns$, job.owner) &&
            set(lifecycle.retainsDocument$, job.owner)
          ) {
            set(cancelComposition$);
          }
        },
      };
      const fault = await set(queue.write$, job, {
        method: "Input.imeSetComposition",
        params: value,
      });
      signal.throwIfAborted();
      if (fault) {
        if (fault.code !== -32_601) {
          set(graph.failed$, fault);
          return;
        }
        set(preeditSupported$, false);
      }
      if (!value.text || !get(preeditSupported$)) {
        set(lifecycle.finishComposition$, job.owner, token);
      }
      if (get(preeditSupported$)) {
        set(refreshCaret$, job);
      }
    },
  );
  const preedit$ = command(
    (
      { get, set },
      text: string,
      owner: InputOwner,
      selectionStart: number = text.length,
      selectionEnd: number = selectionStart,
    ) => {
      if (
        !get(accepting$) ||
        !get(preeditSupported$) ||
        !set(lifecycle.owns$, owner)
      ) {
        return;
      }
      set(invalidateClipboard$);
      set(
        queue.preedit$,
        owner,
        { text, selectionStart, selectionEnd },
        preeditRun$,
      );
    },
  );
  const cancelCommitRun$ = command(
    async ({ set }, job: InputJob, signal: AbortSignal) => {
      const token = set(lifecycle.composition$, job.owner);
      if (!token) {
        return;
      }
      const fault = await set(queue.write$, job, {
        method: "Input.imeSetComposition",
        params: { text: "", selectionStart: 0, selectionEnd: 0 },
      });
      signal.throwIfAborted();
      if (fault) {
        set(graph.failed$, fault);
        return;
      }
      set(lifecycle.finishComposition$, job.owner, token);
    },
  );
  const commitComposition$ = command(
    ({ get, set }, text: string, owner: InputOwner) => {
      if (!get(accepting$) || !set(lifecycle.owns$, owner)) {
        return;
      }
      set(queue.discardPreedit$);
      if (text) {
        set(text$, text, owner);
      } else {
        set(queue.enqueue$, owner, cancelCommitRun$);
      }
    },
  );
  return { text$, preedit$, commitComposition$ };
}

function createSessionKeyboard(graph: SessionObservations) {
  const {
    accepting$,
    clipboardVersion$,
    internalError$,
    invalidateClipboard$,
    lifecycle,
    queue,
    refreshCaret$,
    selectionReader,
  } = graph;
  const keyRun$ = command(({ set }, job: InputJob) => {
    const key = job.data as Key;
    if (key.type !== "keyUp") {
      set(internalError$, null);
    }
    const pressed = set(lifecycle.pressedKey$, job.owner, key);
    if (key.type !== "keyUp") {
      set(lifecycle.pressKey$, job.owner, key);
    }
    set(
      queue.dispatch$,
      job,
      { method: "Input.dispatchKeyEvent", params: key },
      key.type === "keyUp" ? { kind: "key", key, pressed } : undefined,
    );
    if (
      key.type !== "keyUp" &&
      !["Shift", "Control", "Alt", "Meta"].includes(key.key ?? "")
    ) {
      set(refreshCaret$, job);
    }
  });
  const key$ = command(
    ({ get, set }, key: Key, owner: InputOwner = get(lifecycle.owner$)) => {
      if (!get(accepting$) || !set(lifecycle.owns$, owner)) {
        return;
      }
      if (
        key.type !== "keyUp" &&
        !["Shift", "Control", "Alt", "Meta"].includes(key.key ?? "")
      ) {
        set(invalidateClipboard$);
      }
      set(queue.enqueue$, owner, keyRun$, undefined, undefined, key);
    },
  );
  const selection$ = command(
    ({ get, set }, owner: InputOwner): Promise<SelectionResult> => {
      if (!get(accepting$) || !set(lifecycle.owns$, owner)) {
        throw new DOMException("Selection cancelled", "AbortError");
      }
      set(clipboardVersion$, (value) => {
        return value + 1;
      });
      return set(selectionReader.read$, owner);
    },
  );
  const clipboardError$ = command(
    (
      { get, set },
      message: string,
      owner: InputOwner = get(lifecycle.owner$),
    ) => {
      if (get(accepting$) && set(lifecycle.owns$, owner)) {
        set(internalError$, new CdpFault("input", message));
      }
    },
  );
  return { key$, selection$, clipboardError$ };
}

function createNavigationAdmission(graph: SessionActions) {
  const {
    navigationGate$,
    admitted$,
    retiring$,
    available$,
    lifetime$,
    lifecycle,
  } = graph;
  return command(
    ({ get, set }, gate: object, lifetime: object, owner?: InputOwner) => {
      if (
        get(navigationGate$) !== gate ||
        !get(admitted$) ||
        get(retiring$) ||
        !get(available$) ||
        get(lifetime$) !== lifetime
      ) {
        throw new DOMException("Navigation cancelled", "AbortError");
      }
      if (owner && !set(lifecycle.owns$, owner)) {
        throw new DOMException("Navigation cancelled", "AbortError");
      }
    },
  );
}

function navigationReceipt(
  scope: object,
  action: NavigationAction,
  result: unknown,
): NavigationReceipt {
  if (result instanceof CdpFault) {
    throw new NavigationFault(scope, result);
  }
  if (isRecord(result) && result.errorText) {
    throw new NavigationFault(
      scope,
      new NativeNavigationFault(result.errorText),
    );
  }
  if (typeof action === "string") {
    return { kind: "ack" };
  }
  if (!isRecord(result) || typeof result.frameId !== "string") {
    throw new NavigationFault(
      scope,
      new CdpFault("protocol", "The navigation receipt is invalid."),
    );
  }
  const identity = {
    frameId: result.frameId,
    ...(typeof result.loaderId === "string"
      ? { loaderId: result.loaderId }
      : {}),
  };
  return result.isDownload === true
    ? { kind: "download", ...identity }
    : { kind: "ack", ...identity };
}

function createSessionNavigation(graph: SessionActions) {
  const checkNavigation$ = createNavigationAdmission(graph);
  const {
    accepting$,
    effects,
    lifetime$,
    navigation,
    nativeHost,
    navigationGate$,
    queue,
    transitionInput$,
  } = graph;
  const navigate$ = command(
    async (
      { get, set },
      action: NavigationAction,
      signal: AbortSignal,
    ): Promise<NavigationReceipt> => {
      signal.throwIfAborted();
      if (!get(accepting$)) {
        throw new NavigationFault(
          navigation.scope,
          new CdpFault("input", "Input is unavailable."),
        );
      }
      const url =
        typeof action === "string" ? "" : navigationAddress(action.url);
      if (typeof action !== "string" && !url) {
        throw new NavigationFault(
          navigation.scope,
          new CdpFault(
            "input",
            "Enter a page address, such as example.com or about:blank.",
          ),
        );
      }
      const lifetime = get(lifetime$);
      if (!lifetime) {
        throw new DOMException("Navigation cancelled", "AbortError");
      }
      const owner = set(transitionInput$, "navigation-started");
      if (!owner) {
        throw new DOMException("Navigation cancelled", "AbortError");
      }
      const gate = {};
      set(navigationGate$, gate);
      set(nativeHost.synchronize$);
      using _navigation = {
        [Symbol.dispose]: () => {
          if (get(navigationGate$) === gate) {
            set(navigationGate$, null);
            set(nativeHost.synchronize$);
          }
        },
      };
      // The fence joins preceding sends and their cleanup, but never owns the
      // document replacement caused by the navigation protocol request itself.
      await set(queue.completion$, owner);
      signal.throwIfAborted();
      set(checkNavigation$, gate, lifetime, owner);
      let operation: Promise<unknown>;
      if (action === "reload") {
        operation = set(effects.request$, {
          method: "Page.reload",
          params: undefined,
        });
      } else if (action === "back" || action === "forward") {
        const history = await set(navigation.readHistory$, signal);
        signal.throwIfAborted();
        set(checkNavigation$, gate, lifetime, owner);
        if (history instanceof CdpFault) {
          throw new NavigationFault(navigation.scope, history);
        }
        const entry =
          history.entries[history.currentIndex + (action === "back" ? -1 : 1)];
        if (!entry) {
          return { kind: "unavailable" };
        }
        operation = set(effects.request$, {
          method: "Page.navigateToHistoryEntry",
          params: { entryId: entry.id },
        });
      } else {
        operation = set(effects.request$, {
          method: "Page.navigate",
          params: { url: url! },
        });
      }
      const result = await operation;
      signal.throwIfAborted();
      // Document events caused by this navigation replace the input owner, not
      // this protocol receipt. Authority/scope revocation still cancels it.
      set(checkNavigation$, gate, lifetime);
      return navigationReceipt(navigation.scope, action, result);
    },
  );

  return { navigate$ };
}

/** A stable, store-isolated input graph for one native CDP session. */
export function createInputSession(
  connection: SessionConnection,
  admitted$: Computed<boolean>,
  geometry: DisplayViewport,
  nativeHost: NativeInputHost,
  navigation: NavigationData,
) {
  const { client, sessionId } = connection;
  const context: SessionContext = {
    client,
    sessionId,
    admitted$,
    geometry,
    nativeHost,
    navigation,
    lifecycle: createInputLifecycle(sessionId),
    effects: createInputEffects(client, sessionId),
    lifetime$: state(null),
    resetScope$: resetSignal(),
    retiring$: state(false),
    navigationGate$: state(null),
    internalError$: state(null),
    internalCaret$: state(null),
    internalEditing$: state(null),
    internalTransition$: state(null),
    clipboardVersion$: state(0),
    frameId$: navigation.frameId$,
    contextId$: state(null),
    preeditSupported$: state(true),
    caretJob$: state(null),
    caretReading$: state(false),
    caretVersion$: state(0),
  };
  const values = createSessionSelectors(context);
  const failed$ = command(({ set }, error?: unknown) => {
    set(transitions.failed$, error);
  });
  const queue = createInputQueue(
    client,
    context.lifecycle,
    context.effects,
    admitted$,
    failed$,
  );
  const selectionReader = createSelectionReader(
    client,
    sessionId,
    queue,
    context.lifecycle,
    computed((get) => {
      return get(context.frameId$);
    }),
    values.clipboardEpoch$,
  );
  const base = { ...context, ...values, queue, selectionReader };
  const observations = {
    ...base,
    ...createSessionInvalidation(base),
  };
  const observed = {
    ...observations,
    ...createCaretObservation(observations),
  };
  const transitions = createSessionTransitions(observed);
  const actions = { ...observed, ...transitions };
  const cleanup = createSessionCleanup(actions);
  const readiness = createSessionReadiness({ ...actions, ...cleanup });
  return {
    sessionId,
    geometry,
    available$: values.available$,
    owner$: values.owner$,
    error$: values.error$,
    caret$: values.caret$,
    editing$: values.editing$,
    transition$: values.transition$,
    clipboardEpoch$: values.clipboardEpoch$,
    ...cleanup,
    ...readiness,
    ...createSessionEvents(actions),
    ...createSessionPointer(observed),
    ...createSessionComposition(actions),
    ...createSessionKeyboard(observed),
    ...createSessionNavigation(actions),
  };
}
