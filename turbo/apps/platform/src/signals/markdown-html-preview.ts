import {
  command,
  computed,
  state,
  type Command,
  type Computed,
  type State,
} from "ccstate";
import { delay } from "signal-timers";
import { visit } from "unist-util-visit";
import type { Root } from "hast";

import {
  type CssTreeRuntime,
  type HtmlPreviewBlock,
  createHtmlPreviewTemplate,
  htmlPreviewImageData,
  htmlPreviewWithBridge,
  loadCssTreeRuntime,
} from "../lib/markdown/html-preview.ts";
import { HtmlPreviewWheelEvent } from "../lib/markdown/html-preview-bridge.ts";
import { monotonicNow } from "../lib/time.ts";
import { theme$ } from "./theme.ts";
import { createAttachmentResourceUrl$ } from "./attachment-resource-url.ts";
import {
  currentLeftThread$,
  currentRightThread$,
} from "./chat-page/chat-thread-pane-state.ts";
import {
  createDeferredPromise,
  isNonArrayRecord,
  onRef,
  resetSignal,
  onDomEventFn,
} from "./utils.ts";

export interface MarkdownHtmlPreviewSignals {
  readonly block$: Computed<HtmlPreviewBlock>;
  readonly chatTheme$: Computed<"light" | "dark" | undefined>;
  readonly update$: Command<void, [HtmlPreviewBlock]>;
  readonly ready$: Computed<Promise<boolean>>;
  readonly painting$: Computed<Promise<void> | null>;
  readonly frameRef$: Command<
    (() => void) | undefined,
    [HTMLIFrameElement | null]
  >;
}

declare module "hast" {
  interface Data {
    htmlPreviewSignals?: MarkdownHtmlPreviewSignals;
  }
}

// Share dynamic import across HTML preview renders and PDF exports until reload.
export const cssTreeRuntime$ = computed(loadCssTreeRuntime);

function createPreviewPreparation(
  block$: State<HtmlPreviewBlock>,
  chatTheme$: MarkdownHtmlPreviewSignals["chatTheme$"],
  baseUrl: string,
) {
  const documentUrl = new URL(baseUrl, location.href).href;
  const template$ = computed(async (get) => {
    const cssTree: CssTreeRuntime = await get(cssTreeRuntime$);
    return createHtmlPreviewTemplate(
      get(block$),
      documentUrl,
      cssTree,
      undefined,
      get(chatTheme$),
    );
  });
  return command(
    async ({ get }, block: HtmlPreviewBlock, signal: AbortSignal) => {
      const template = await get(template$);
      signal.throwIfAborted();
      if (block.streaming || !template.images.length) {
        // Never resolve an unfinished image reference. The final pass loads
        // the authorized bytes once, even when more prose follows the fence.
        return template;
      }
      const cssTree = await get(cssTreeRuntime$);
      signal.throwIfAborted();
      const replacements = new Map<string, string>();
      for (const image of template.images) {
        const url = image.startsWith("data:")
          ? image
          : await get(createAttachmentResourceUrl$(image, signal));
        signal.throwIfAborted();
        if (!url) {
          throw new Error("HTML preview image is unavailable");
        }
        replacements.set(image, await htmlPreviewImageData(url, signal));
        signal.throwIfAborted();
      }
      return createHtmlPreviewTemplate(
        block,
        documentUrl,
        cssTree,
        replacements,
        get(chatTheme$),
      );
    },
  );
}

function mountHtmlPreviewFrame(
  frame: HTMLIFrameElement,
  signal: AbortSignal,
  onHeight: (height: number) => void,
  fail: () => void,
) {
  const session = crypto.randomUUID();
  let initialized = false;
  let port: MessagePort | undefined;
  let queued: { html: string; streaming: boolean } | undefined;
  window.addEventListener(
    "message",
    (event: MessageEvent<unknown>) => {
      const data = event.data;
      // Opaque frames all report origin "null": source and a fresh per-mount
      // token bind the receipt to this document, including after srcdoc changes.
      if (
        event.origin !== "null" ||
        event.source !== frame.contentWindow ||
        !isNonArrayRecord(data) ||
        data.session !== session
      ) {
        return;
      }
      if (data.type === "markdown-html-port" && !port && event.ports[0]) {
        port = event.ports[0];
        if (queued) {
          port.postMessage(queued);
          queued = undefined;
        }
        return;
      }
      if (data.type === "markdown-html-wheel") {
        if (
          (data.direction === -1 || data.direction === 1) &&
          typeof data.startedAt === "number" &&
          Number.isFinite(data.startedAt)
        ) {
          frame.dispatchEvent(
            new HtmlPreviewWheelEvent(data.direction, data.startedAt),
          );
        }
        return;
      }
      if (data.type === "markdown-html-error") {
        fail();
        return;
      }
      if (data.type !== "markdown-html-height") {
        return;
      }
      if (
        typeof data.height !== "number" ||
        !Number.isInteger(data.height) ||
        data.height < 1 ||
        data.height > 16_000
      ) {
        fail();
        return;
      }
      onHeight(data.height);
    },
    { signal },
  );
  signal.addEventListener(
    "abort",
    () => {
      port?.close();
    },
    { once: true },
  );
  return (block: HtmlPreviewBlock, html: string) => {
    if (!initialized) {
      initialized = true;
      frame.srcdoc = htmlPreviewWithBridge(
        html,
        session,
        location.origin,
        block,
      );
    } else {
      const patch = { html, streaming: block.streaming };
      if (port) {
        port.postMessage(patch);
      } else {
        queued = patch;
      }
    }
  };
}

// The sandbox can report its size after the iframe load event. Restore the
// owning pane's current reading anchor or tail once the new height applies.
const restorePreviewScroll$ = command(
  async ({ get, set }, frame: HTMLIFrameElement, signal: AbortSignal) => {
    const transition = frame.getAnimations?.().find((animation) => {
      return (
        "transitionProperty" in animation &&
        animation.transitionProperty === "height"
      );
    });
    if (transition) {
      // A replacement transition owns the next scroll restoration.
      await transition.finished;
      signal.throwIfAborted();
    }
    for (const thread$ of [currentLeftThread$, currentRightThread$]) {
      const thread = get(thread$);
      if (thread && get(thread.scrollContainer$)?.contains(frame)) {
        await set(thread.restoreScrollPosition$, signal);
        return;
      }
    }
  },
);

interface MountedFrame {
  readonly signal: AbortSignal;
  readonly send: ReturnType<typeof mountHtmlPreviewFrame>;
  nextPaint: number;
}

function createMarkdownHtmlPreviewSignals(
  initial: HtmlPreviewBlock,
  baseUrl: string,
): MarkdownHtmlPreviewSignals {
  const block$ = state(initial);
  const chatTheme$ = computed((get) => {
    return get(block$).surface === "chat" ? get(theme$) : undefined;
  });
  const prepare$ = createPreviewPreparation(block$, chatTheme$, baseUrl);
  const latestPaint$ = state<Promise<void> | null>(null);
  const painting$ = computed((get) => {
    return get(latestPaint$);
  });
  // The first height belongs to the frame. Paints have shorter lifetimes
  // and can replace one another without hiding a previously laid-out frame.
  const operation$ = state<Promise<void> | null>(null);
  const ready$ = computed(async (get) => {
    const operation = get(operation$);
    await operation;
    return operation !== null;
  });
  const mounted$ = state<MountedFrame | null>(null);
  const paint$ = command(
    async (
      { set },
      mount: MountedFrame,
      block: HtmlPreviewBlock,
      revision: AbortSignal,
    ) => {
      if (block.streaming) {
        // The deadline belongs to the last paint, not the last token.
        const remaining = mount.nextPaint - monotonicNow();
        if (remaining > 0) {
          await delay(remaining, { signal: revision });
        }
        revision.throwIfAborted();
        mount.nextPaint = monotonicNow() + 300;
      }
      const prepared = await set(prepare$, block, revision);
      revision.throwIfAborted();
      if (block.streaming && !prepared.hasContent) {
        return;
      }
      mount.send(block, prepared.html);
    },
  );
  const nextRevision$ = resetSignal();
  const refresh$ = command(({ get, set }, block: HtmlPreviewBlock) => {
    const mount = get(mounted$);
    if (!mount) {
      return;
    }
    const revision = set(nextRevision$, mount.signal);
    // The ref can attach before useLoadable subscribes. Observe even an
    // immediate rejection and retain only the result for the error fallback.
    const paint = createDeferredPromise<void>({ rejection: "owner" }, revision);
    paint.resolve(set(paint$, mount, block, revision));
    set(latestPaint$, paint.promise);
  });
  const update$ = command(({ set }, next: HtmlPreviewBlock) => {
    set(block$, next);
    set(refresh$, next);
  });
  const frameRef$ = onRef(
    command(({ get, set }, frame: HTMLIFrameElement, signal: AbortSignal) => {
      const loaded = createDeferredPromise<void>(
        { rejection: "owner" },
        signal,
      );
      const fail = () => {
        const error = new Error("HTML preview could not be laid out");
        if (!loaded.settled()) {
          loaded.reject(error);
        } else {
          const failed = createDeferredPromise<void>(
            { rejection: "owner" },
            signal,
          );
          set(operation$, failed.promise);
          failed.reject(error);
        }
      };
      const send = mountHtmlPreviewFrame(
        frame,
        signal,
        onDomEventFn<number>(async (measured) => {
          const block = get(block$);
          const height = String(
            block.streaming ? Math.min(360, Math.max(96, measured)) : measured,
          );
          if (!loaded.settled()) {
            loaded.resolve();
          }
          if (frame.height === height) {
            return;
          }
          frame.height = height;
          if (block.surface !== "chat") {
            return;
          }
          await set(restorePreviewScroll$, frame, signal);
        }),
        fail,
      );
      set(operation$, loaded.promise);
      const mount = { signal, send, nextPaint: 0 };
      set(mounted$, mount);
      signal.addEventListener(
        "abort",
        () => {
          if (get(mounted$) === mount) {
            set(mounted$, null);
          }
        },
        { once: true },
      );
      set(refresh$, get(block$));
    }),
  );
  return {
    block$: computed((get) => {
      return get(block$);
    }),
    chatTheme$,
    update$,
    ready$,
    painting$,
    frameRef$,
  };
}

export function embedMarkdownHtmlPreviews(
  tree: Root,
  baseUrl: string,
  reuse?: (
    block: HtmlPreviewBlock,
    index: number,
  ) => MarkdownHtmlPreviewSignals | undefined,
): MarkdownHtmlPreviewSignals[] {
  const previews: MarkdownHtmlPreviewSignals[] = [];
  visit(tree, "element", (node) => {
    const block = node.data?.htmlPreview;
    if (block) {
      // A streaming message grows by appending text. Match fences by their
      // ordinal in this one event, never by the HTML or a global cache key.
      const signals =
        reuse?.(block, previews.length) ??
        createMarkdownHtmlPreviewSignals(block, baseUrl);
      node.data = { ...node.data, htmlPreviewSignals: signals };
      previews.push(signals);
    }
  });
  return previews;
}
