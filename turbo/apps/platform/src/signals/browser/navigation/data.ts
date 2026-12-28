import { command, computed, state, type Computed, type State } from "ccstate";
import type { Protocol } from "devtools-protocol";
import type { CdpClient, CdpEvent } from "../cdp/client.ts";
import { CdpFault, isRecord } from "../cdp/errors.ts";
import type { ViewerHistory, ViewerNavigation } from "../viewer/types.ts";

function cancelled(): DOMException {
  return new DOMException(
    "The navigation attachment was retired.",
    "AbortError",
  );
}

function createAttachment(
  client: CdpClient,
  sessionId: string,
  signal: AbortSignal,
) {
  return {
    async readHistory(requestSignal?: AbortSignal) {
      const owner = requestSignal
        ? AbortSignal.any([signal, requestSignal])
        : signal;
      const history = await client.exchange(
        "Page.getNavigationHistory",
        undefined,
        sessionId,
        undefined,
        owner,
      );
      owner.throwIfAborted();
      return history;
    },
  };
}

interface NavigationState {
  readonly sessionId: string;
  readonly admitted$: Computed<boolean>;
  readonly document$: State<ViewerNavigation | null>;
  readonly initialRevision$: State<number>;
  readonly attachment$: State<ReturnType<typeof createAttachment> | null>;
  readonly historyVersion$: State<number>;
}

function createNavigationReads(graph: NavigationState) {
  const { admitted$, document$, attachment$, historyVersion$ } = graph;
  const navigation$ = computed((get) => {
    return get(admitted$) ? get(document$) : null;
  });
  const history$ = computed(async (get): Promise<ViewerHistory | null> => {
    const attachment = get(attachment$);
    get(historyVersion$);
    if (!attachment || !get(admitted$) || !get(document$)) {
      return null;
    }
    const history = await attachment.readHistory();
    if (history instanceof CdpFault) {
      throw history;
    }
    if (!get(admitted$)) {
      throw cancelled();
    }
    return {
      url: history.entries[history.currentIndex]?.url ?? null,
      canGoBack: history.currentIndex > 0,
      canGoForward: history.currentIndex < history.entries.length - 1,
    };
  });
  const readHistory$ = command(async ({ get }, signal: AbortSignal) => {
    const attachment = get(attachment$);
    if (!attachment || !get(admitted$)) {
      throw cancelled();
    }
    const history = await attachment.readHistory(signal);
    signal.throwIfAborted();
    if (!get(admitted$)) {
      throw cancelled();
    }
    return history;
  });
  return { navigation$, history$, readHistory$ };
}

function createNavigationObservation(graph: NavigationState) {
  const { document$, attachment$, historyVersion$ } = graph;
  const observe$ = command(({ get, set }, frame: Protocol.Page.Frame) => {
    if (!get(attachment$) || get(document$) !== null) {
      return;
    }
    set(
      document$,
      Object.freeze({
        url: frame.url + (frame.urlFragment ?? ""),
        frameId: frame.id,
        loaderId: frame.loaderId,
      }),
    );
  });
  const event$ = command(({ get, set }, event: CdpEvent) => {
    // Retained attachments still receive document facts while admission is gated.
    if (event.sessionId !== graph.sessionId || !get(attachment$)) {
      return;
    }
    const { method, params } = event;
    if (
      method === "Page.frameNavigated" &&
      isRecord(params.frame) &&
      !params.frame.parentId &&
      typeof params.frame.id === "string" &&
      typeof params.frame.loaderId === "string" &&
      typeof params.frame.url === "string"
    ) {
      const fragment =
        typeof params.frame.urlFragment === "string"
          ? params.frame.urlFragment
          : "";
      set(
        document$,
        Object.freeze({
          url: params.frame.url + fragment,
          frameId: params.frame.id,
          loaderId: params.frame.loaderId,
        }),
      );
    } else if (
      method === "Page.navigatedWithinDocument" &&
      typeof params.frameId === "string" &&
      typeof params.url === "string"
    ) {
      const document = get(document$);
      if (!document) {
        // The first tree may precede this event. Re-read its native snapshot
        // instead of guessing whether this unknown frame is the main frame.
        set(graph.initialRevision$, (value) => {
          return value + 1;
        });
      } else if (params.frameId === document.frameId) {
        set(document$, Object.freeze({ ...document, url: params.url }));
      }
    } else if (
      method === "Page.loadEventFired" ||
      (method === "Page.frameStoppedLoading" &&
        params.frameId === get(document$)?.frameId)
    ) {
      set(historyVersion$, (value) => {
        return value + 1;
      });
    }
  });
  return { observe$, event$ };
}

/** One real graph per attachment; input blur never owns document/history reads. */
export function createNavigationData(
  client: CdpClient,
  sessionId: string,
  admitted$: Computed<boolean>,
) {
  const graph: NavigationState = {
    sessionId,
    admitted$,
    document$: state(null),
    initialRevision$: state(0),
    attachment$: state(null),
    historyVersion$: state(0),
  };
  const { observe$, ...observation } = createNavigationObservation(graph);
  const frameId$ = computed((get) => {
    return get(graph.document$)?.frameId ?? null;
  });
  const start$ = command(
    async ({ get, set }, signal: AbortSignal): Promise<void> => {
      signal.throwIfAborted();
      const attachment = createAttachment(client, sessionId, signal);
      set(graph.attachment$, attachment);
      let observed = false;
      while (!observed) {
        const revision = get(graph.initialRevision$);
        const tree = await client.request(
          "Page.getFrameTree",
          undefined,
          sessionId,
          undefined,
          signal,
        );
        signal.throwIfAborted();
        if (get(graph.attachment$) !== attachment) {
          throw cancelled();
        }
        if (get(graph.document$)) {
          return;
        }
        if (revision !== get(graph.initialRevision$)) {
          continue;
        }
        set(observe$, tree.frameTree.frame);
        observed = true;
      }
    },
  );
  const dispose$ = command(({ set }) => {
    set(graph.attachment$, null);
    set(graph.document$, null);
  });
  return {
    scope: Object.freeze({}),
    frameId$,
    start$,
    dispose$,
    ...createNavigationReads(graph),
    ...observation,
  };
}
export type NavigationData = ReturnType<typeof createNavigationData>;
